//! The WebSocket of one hold. It sends what the hold gives it and reports what the service says.
//! Nothing here retries: whatever goes wrong, the recording goes out as an ordinary request.
use super::*;
use base64::{engine::general_purpose::STANDARD, Engine};
use futures_util::{SinkExt, StreamExt};
use reqwest::header::{
    CONNECTION, SEC_WEBSOCKET_ACCEPT, SEC_WEBSOCKET_KEY, SEC_WEBSOCKET_VERSION, UPGRADE,
};
use tokio_websockets::{ClientBuilder, Limits, Message, WebSocketStream};

pub(super) const CUT: &str = r#"{"t":"cut"}"#;
pub(super) const END: &str = r#"{"t":"end"}"#;
pub(super) const PING: &str = r#"{"t":"ping"}"#;
const CANCEL: &str = r#"{"t":"cancel"}"#;

/// The service allows for ten seconds of speech before a connection is open.
const MAX_EARLY: usize = 26;
/// A transcript has at most 16,384 characters.
const MAX_REPLY: usize = 256 * 1024;
const SEND_WAIT: Duration = Duration::from_secs(10);
const CLOSE_WAIT: Duration = Duration::from_secs(2);

pub(super) enum Out {
    Audio(Vec<u8>),
    Say(&'static str),
    /// Nothing more to say. Unlike a cancelled hold, what the service heard still counts.
    Leave,
}

pub(super) enum Event {
    Said(Reply),
    /// The connection is over, with a short code for the log.
    Over(String),
}

#[derive(Deserialize)]
#[serde(tag = "t", rename_all = "lowercase")]
pub(super) enum Reply {
    Ready,
    Draft {
        chunk: usize,
        text: String,
        #[serde(default)]
        model_ms: u64,
    },
    Final {
        chunk: usize,
        text: String,
        receipt: Option<String>,
    },
    Failed {
        chunk: usize,
    },
    Done,
    Error {
        error: String,
    },
    #[serde(other)]
    Other,
}

pub(super) type Sender = mpsc::UnboundedSender<Out>;
pub(super) type Events = mpsc::UnboundedReceiver<Event>;

/// Opens the connection in the background. Dropping the sender without [`Out::Leave`] cancels the
/// hold.
pub(super) fn open(mut take: Take, hold: String) -> (Sender, Events) {
    let (out, mut input) = mpsc::unbounded_channel();
    let (output, events) = mpsc::unbounded_channel();
    tokio::spawn(async move {
        let mut ended = take.ended.clone();
        let why = tokio::select! {
            biased;
            _ = ended.changed() => "signed_out".into(),
            why = serve(&mut take, &hold, &mut input, &output) => why,
        };
        let _ = output.send(Event::Over(why));
    });
    (out, events)
}

async fn serve(
    take: &mut Take,
    hold: &str,
    input: &mut mpsc::UnboundedReceiver<Out>,
    output: &mpsc::UnboundedSender<Event>,
) -> String {
    let mut early = Vec::new();
    let socket = {
        let connecting = connect(take, hold);
        tokio::pin!(connecting);
        loop {
            tokio::select! {
                biased;
                opened = &mut connecting => match opened {
                    Ok(socket) => break socket,
                    Err(why) => return why,
                },
                item = input.recv() => match item {
                    None | Some(Out::Leave) => return "cancelled".into(),
                    Some(_) if early.len() == MAX_EARLY => return "timeout".into(),
                    Some(item) => early.push(item),
                },
            }
        }
    };
    let words = take
        .takes_words()
        .await
        .then(|| json!({"t":"start","words":take.vocabulary}).to_string());

    let (mut sink, mut stream) = socket.split();
    let sending = async {
        let mut send = async |message: Message| {
            let sent = tokio::time::timeout(SEND_WAIT, sink.send(message)).await;
            matches!(sent, Ok(Ok(())))
        };
        if let Some(words) = words {
            if !send(Message::text(words)).await {
                return "lost";
            }
        }
        let mut early = early.into_iter();
        loop {
            let item = match early.next() {
                Some(item) => Some(item),
                None => input.recv().await,
            };
            let message = match item {
                Some(Out::Audio(pcm)) => Message::binary(pcm),
                Some(Out::Say(text)) => Message::text(text),
                Some(Out::Leave) => break,
                None => {
                    send(Message::text(CANCEL)).await;
                    break;
                }
            };
            if !send(message).await {
                return "lost";
            }
        }
        let _ = tokio::time::timeout(CLOSE_WAIT, sink.close()).await;
        "closed"
    };
    let hearing = async {
        while let Some(Ok(message)) = stream.next().await {
            let Some(text) = message.as_text() else {
                continue;
            };
            let Ok(reply) = serde_json::from_str(text) else {
                return "protocol";
            };
            if output.send(Event::Said(reply)).is_err() {
                // Nobody listens any more. The other half says goodbye.
                return std::future::pending().await;
            }
        }
        "lost"
    };
    tokio::select! {
        why = sending => why.into(),
        why = hearing => why.into(),
    }
}

async fn connect(
    take: &mut Take,
    hold: &str,
) -> Result<WebSocketStream<reqwest::Upgraded>, String> {
    if !take.offer().await.is_some_and(|offer| offer.live) {
        return Err(UNSUPPORTED.into());
    }
    take.ensure_current().map_err(|_| "signed_out")?;
    let key = STANDARD.encode(uuid::Uuid::new_v4().as_bytes());
    let response = take
        .client
        .live
        .get(format!("{}/inference/v1/host", take.client.origin))
        .bearer_auth(&take.token)
        .header(HOLD_HEADER, hold)
        .header(CONNECTION, "Upgrade")
        .header(UPGRADE, "websocket")
        .header(SEC_WEBSOCKET_VERSION, "13")
        .header(SEC_WEBSOCKET_KEY, &key)
        .send()
        .await
        .map_err(|_| "network")?;
    if response.status() != 101 {
        return Err(refusal(response).await);
    }
    let accepted = sha1_smol::Sha1::from(format!("{key}258EAFA5-E914-47DA-95CA-C5AB0DC85B11"));
    if response
        .headers()
        .get(SEC_WEBSOCKET_ACCEPT)
        .is_none_or(|value| value != STANDARD.encode(accepted.digest().bytes()).as_str())
    {
        return Err("protocol".into());
    }
    let stream = response.upgrade().await.map_err(|_| "network")?;
    Ok(ClientBuilder::new()
        .limits(Limits::default().max_payload_len(Some(MAX_REPLY)))
        .take_over(stream))
}

/// Why the service refused the hold. It says nothing about the account's sign-in or about
/// ordinary requests, which get their own answer.
async fn refusal(mut response: reqwest::Response) -> String {
    #[derive(Deserialize)]
    struct Failure {
        error: String,
    }
    let body = response.chunk().await.ok().flatten().unwrap_or_default();
    serde_json::from_slice::<Failure>(&body)
        .ok()
        .map(|failure| code(failure.error))
        .unwrap_or_else(|| "refused".into())
}

/// Only a short code may reach the log, never the rest of an answer.
pub(super) fn code(error: String) -> String {
    let short = (1..=40).contains(&error.len());
    if short && error.bytes().all(|b| b == b'_' || b.is_ascii_lowercase()) {
        error
    } else {
        "protocol".into()
    }
}
