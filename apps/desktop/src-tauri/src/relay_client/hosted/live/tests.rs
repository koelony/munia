//! A hold against a service on this computer that takes live audio and ordinary requests.
use super::*;
use crate::relay_wav::canonical_pcm;
use crate::stt::silence::pcm_tone;
use futures_util::{future::join_all, FutureExt, SinkExt, StreamExt};
use tokio::io::{copy_bidirectional, AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};
use tokio_websockets::{Message, ServerBuilder, WebSocketStream};
use wiremock::{
    matchers::{body_json, header, headers},
    Mock, MockServer, Request, ResponseTemplate,
};

const WAIT: Duration = Duration::from_secs(10);

/// What the service does with a request for a WebSocket.
#[derive(Clone, Copy, Debug)]
enum Door {
    Opens,
    Refuses(&'static str),
    NeverAnswers,
}

struct Service {
    client: &'static HostedClient,
    http: MockServer,
    sockets: mpsc::UnboundedReceiver<Socket>,
}

struct Socket {
    head: String,
    link: WebSocketStream<TcpStream>,
}

impl Service {
    async fn start(door: Door, capabilities: Value) -> Self {
        let http = MockServer::start().await;
        Mock::given(body_json(json!({"v":1,"kind":"capabilities"})))
            .respond_with(ResponseTemplate::new(200).set_body_json(capabilities))
            .expect(0..=1)
            .mount(&http)
            .await;
        // Says which chunk it got, by the name of the request.
        Mock::given(header("content-type", "audio/wav"))
            .respond_with(|request: &Request| {
                let name = chunk_name(request).unwrap_or("plain".into());
                ResponseTemplate::new(200)
                    .set_body_string(format!("said {name}"))
                    .insert_header(DICTATION_HEADER, format!("r{name}"))
            })
            .with_priority(200)
            .mount(&http)
            .await;
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let origin = format!("http://{}", listener.local_addr().unwrap());
        let (opened, sockets) = mpsc::unbounded_channel();
        let address = *http.address();
        tokio::spawn(async move {
            while let Ok((stream, _)) = listener.accept().await {
                tokio::spawn(answer(stream, address, door, opened.clone()));
            }
        });
        Self {
            client: Box::leak(Box::new(HostedClient::new(&origin).unwrap())),
            http,
            sockets,
        }
    }

    async fn live() -> Self {
        Self::start(Door::Opens, json!({"live":["socket"]})).await
    }

    fn take(&self) -> Take {
        // Ports can be used again, and a session is known by its origin and token.
        HostedTransport::new(self.client, uuid::Uuid::new_v4().to_string())
    }

    /// A hold whose connection is ready.
    async fn hold(&mut self) -> (Live, Socket) {
        let mut live = Live::start(self.take());
        let mut socket = self.socket().await;
        socket.say(json!({"t":"ready"})).await;
        socket
            .say(json!({"t":"draft","chunk":0,"ms":1,"model_ms":1,"text":"hm"}))
            .await;
        assert_eq!(news(&mut live, &[]).await, ("".into(), "hm".into()));
        (live, socket)
    }

    async fn socket(&mut self) -> Socket {
        tokio::time::timeout(WAIT, self.sockets.recv())
            .await
            .expect("no connection")
            .unwrap()
    }

    /// The ordinary requests with audio were these, by name.
    async fn got(&self, expected: &[(Option<&str>, &[u8])]) {
        let mut wavs = self.http.received_requests().await.unwrap();
        wavs.retain(|request| request.body.starts_with(b"RIFF"));
        let names: Vec<_> = wavs.iter().map(chunk_name).collect();
        let expected_names: Vec<_> = expected
            .iter()
            .map(|(name, _)| name.map(String::from))
            .collect();
        assert_eq!(names, expected_names);
        for (request, (_, audio)) in wavs.iter().zip(expected) {
            same(canonical_pcm(&request.body).unwrap(), audio);
        }
    }
}

/// The name of a request without its hold, such as `0` or `1.last`.
fn chunk_name(request: &Request) -> Option<String> {
    let name = request.headers.get(HOLD_HEADER)?.to_str().unwrap();
    Some(name.split_once('.').unwrap().1.to_owned())
}

async fn answer(
    mut stream: TcpStream,
    http: std::net::SocketAddr,
    door: Door,
    opened: mpsc::UnboundedSender<Socket>,
) {
    let mut start = [0; 4];
    while stream.peek(&mut start).await.is_ok_and(|n| n > 0 && n < 4) {
        tokio::task::yield_now().await;
    }
    if &start != b"GET " {
        let mut http = TcpStream::connect(http).await.unwrap();
        let _ = copy_bidirectional(&mut stream, &mut http).await;
        return;
    }
    let mut head = Vec::new();
    while !head.ends_with(b"\r\n\r\n") {
        head.push(stream.read_u8().await.unwrap());
    }
    let head = String::from_utf8(head).unwrap();
    match door {
        Door::NeverAnswers => {
            let _ = stream.read_u8().await;
        }
        Door::Refuses(answer) => stream.write_all(answer.as_bytes()).await.unwrap(),
        Door::Opens => {
            let key = value(&head, "sec-websocket-key");
            let accept =
                sha1_smol::Sha1::from(format!("{key}258EAFA5-E914-47DA-95CA-C5AB0DC85B11"));
            let accept = base64::Engine::encode(
                &base64::engine::general_purpose::STANDARD,
                accept.digest().bytes(),
            );
            let answer = format!("HTTP/1.1 101 Switching Protocols\r\nConnection: Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Accept: {accept}\r\n\r\n");
            stream.write_all(answer.as_bytes()).await.unwrap();
            let link = ServerBuilder::new().serve(stream);
            let _ = opened.send(Socket { head, link });
        }
    }
}

fn value<'a>(head: &'a str, name: &str) -> &'a str {
    let mut lines = head.lines().filter_map(|line| line.split_once(": "));
    lines
        .find(|(key, _)| key.eq_ignore_ascii_case(name))
        .unwrap()
        .1
}

impl Socket {
    async fn say(&mut self, message: Value) {
        self.link
            .send(Message::text(message.to_string()))
            .await
            .unwrap();
    }

    /// The final words of a chunk, with a receipt.
    async fn settle(&mut self, chunk: usize, text: &str) {
        self.say(
            json!({"t":"final","chunk":chunk,"ms":1,"text":text,"receipt":format!("live{chunk}")}),
        )
        .await;
    }

    /// The audio messages up to the next text message, and that message.
    async fn hear(&mut self) -> (Vec<Vec<u8>>, String) {
        let mut audio = Vec::new();
        loop {
            let message = tokio::time::timeout(WAIT, self.link.next()).await;
            match message.expect("nothing more came") {
                Some(Ok(message)) if message.is_binary() => {
                    audio.push(message.into_payload().to_vec());
                }
                Some(Ok(message)) if message.is_text() => {
                    return (audio, message.as_text().unwrap().to_owned());
                }
                _ => return (audio, "closed".into()),
            }
        }
    }
}

async fn news(live: &mut Live, pcm: &[u8]) -> (String, String) {
    let news = tokio::time::timeout(WAIT, live.recv(pcm)).await;
    news.expect("no news").unwrap().expect("no more news")
}

fn quiet(ms: usize) -> Vec<u8> {
    vec![0; ms * BYTES_PER_MS]
}

fn tone(ms: usize) -> Vec<u8> {
    pcm_tone(0.3, ms as f64 / 1000.0, SAMPLE_RATE)
}

/// Words and the shortest pause that settles them.
fn phrase() -> Vec<u8> {
    [quiet(300), tone(1_500), quiet(860)].concat()
}

/// Without printing the audio.
#[track_caller]
fn same(heard: &[u8], spoken: &[u8]) {
    assert!(
        heard == spoken,
        "{} and {} bytes",
        heard.len(),
        spoken.len()
    );
}

/// The polish step takes the words with their receipts, once.
async fn polish(service: &Service, take: &mut Take, text: &str, receipts: &str) {
    assert_eq!(take.receipt().as_deref(), Some(receipts));
    Mock::given(body_json(json!({"v":1,"kind":"polish","text":text})))
        .and(headers(DICTATION_HEADER, receipts.split(',').collect()))
        .respond_with(ResponseTemplate::new(200).set_body_json(json!({"text":"Polished."})))
        .expect(1)
        .mount(&service.http)
        .await;
    let request = super::super::tests::text_request(text);
    assert_eq!(take.process(&request, &[]).await.unwrap(), "Polished.");
}

#[tokio::test]
async fn one_connection_shows_drafts_and_uses_each_final_once() {
    let offer = json!({"live":["socket"],"speech_dictionary":true});
    let mut service = Service::start(Door::Opens, offer).await;
    let mut take = service.take();
    let token = take.token.clone();
    take.set_vocabulary(&["Munia".into()]);
    let mut live = Live::start(take);
    // What is said before the connection is open goes first, but after the words to expect.
    let mut pcm = phrase()[..1_500 * BYTES_PER_MS].to_vec();
    live.push(&pcm);
    let mut socket = service.socket().await;
    assert_eq!(
        value(&socket.head, "authorization"),
        format!("Bearer {token}")
    );
    let hold = value(&socket.head, HOLD_HEADER);
    assert!(uuid::Uuid::parse_str(hold).is_ok());
    let (audio, start) = socket.hear().await;
    assert!(audio.is_empty());
    assert_eq!(start, r#"{"t":"start","words":[{"word":"Munia"}]}"#);

    socket.say(json!({"t":"ready"})).await;
    socket
        .say(json!({"t":"from a later version","chunk":0}))
        .await;
    socket
        .say(json!({"t":"draft","chunk":0,"ms":900,"model_ms":80,"text":"𠵱"}))
        .await;
    assert_eq!(news(&mut live, &pcm).await, ("".into(), "𠵱".into()));
    let first = phrase();
    pcm = first.clone();
    live.push(&pcm);
    let (audio, cut) = socket.hear().await;
    assert_eq!(cut, socket::CUT);
    same(&audio.concat(), &first);
    let sizes: Vec<_> = audio.iter().map(Vec::len).collect();
    assert_eq!(
        sizes,
        [6_400, 6_400, 6_400, 6_400, 6_400, 12_800, 12_800, 12_800, 12_800, 1_920]
    );

    // Nothing of the rest goes out until somebody speaks again.
    pcm.extend(quiet(3_000));
    live.push(&pcm);
    pcm.extend(tone(700));
    live.push(&pcm);
    // The final replaces the drafts of its chunk, and nothing brings them back.
    socket.settle(0, "𠵱家").await;
    socket.settle(0, "again").await;
    socket
        .say(json!({"t":"draft","chunk":0,"ms":2600,"model_ms":90,"text":"late"}))
        .await;
    socket
        .say(json!({"t":"draft","chunk":1,"ms":400,"model_ms":70,"text":"走啦"}))
        .await;
    assert_eq!(news(&mut live, &pcm).await, ("𠵱家".into(), "".into()));
    assert_eq!(news(&mut live, &pcm).await, ("𠵱家".into(), "走啦".into()));

    let released = async {
        let (audio, cut) = socket.hear().await;
        assert_eq!(cut, socket::CUT);
        // It starts a little before the first sound.
        same(&audio.concat(), &pcm[pcm.len() - 1_140 * BYTES_PER_MS..]);
        assert_eq!(socket.hear().await, (vec![], socket::END.into()));
        socket.settle(1, "走").await;
        socket.say(json!({"t":"done"})).await;
        // The connection says goodbye without throwing the hold away.
        assert_eq!(socket.hear().await, (vec![], "closed".into()));
    };
    let (done, ()) = tokio::join!(live.finalize(&pcm, None), released);
    let (mut take, text) = done.unwrap();
    assert_eq!(text.as_deref(), Some("𠵱家走"));
    polish(&service, &mut take, "𠵱家走", "3:live0,1:live1").await;
    service.got(&[]).await;
    assert!(service.sockets.try_recv().is_err());
}

#[tokio::test]
async fn without_a_live_answer_the_release_sends_the_recording_once() {
    fn refusal(status: &'static str, body: &str) -> Door {
        let answer = format!("HTTP/1.1 {status}\r\nContent-Length: {}\r\nRetry-After: 60\r\nLocation: /elsewhere\r\nConnection: close\r\n\r\n{body}", body.len());
        Door::Refuses(Box::leak(answer.into_boxed_str()))
    }
    let offer = || json!({"live":["socket"]});
    let cases = [
        // The service has no live text, or only a kind that this version doesn't know.
        (Door::Opens, json!({}), 500, UNSUPPORTED),
        (Door::Opens, json!({"live":["requests"]}), 500, UNSUPPORTED),
        (Door::Opens, json!({"live":true}), 500, UNSUPPORTED),
        (Door::Opens, json!("not capabilities"), 500, UNSUPPORTED),
        (
            refusal("403 Forbidden", r#"{"error":"live_text_paused"}"#),
            offer(),
            500,
            "live_text_paused",
        ),
        (
            refusal("409 Conflict", r#"{"error":"expired"}"#),
            offer(),
            500,
            "expired",
        ),
        // It neither signs out nor holds back the ordinary request.
        (
            refusal("401 Unauthorized", r#"{"error":"unauthenticated"}"#),
            offer(),
            500,
            "unauthenticated",
        ),
        (
            refusal("503 Service Unavailable", r#"{"error":"busy"}"#),
            offer(),
            500,
            "busy",
        ),
        (
            refusal("307 Temporary Redirect", "elsewhere"),
            offer(),
            500,
            "refused",
        ),
        (
            refusal("403 Forbidden", r#"{"error":"Not a code, 1.2.3.4"}"#),
            offer(),
            500,
            "protocol",
        ),
        (
            refusal("101 Switching Protocols", ""),
            offer(),
            500,
            "protocol",
        ),
        (Door::Refuses(""), offer(), 500, "network"),
        (Door::NeverAnswers, offer(), 500, "timeout"),
        // More speech than the service takes at once.
        (Door::NeverAnswers, offer(), 10_000, "timeout"),
    ];
    join_all(cases.map(|(door, offer, ms, why)| async move {
        let mut service = Service::start(door, offer).await;
        let mut live = Live::start(service.take());
        let pcm = [quiet(200 + ms / 5), tone(ms)].concat();
        live.push(&pcm);
        if ms > 1_000 {
            // It gives up while the key is still down.
            let early = tokio::time::timeout(Duration::from_millis(500), live.recv(&pcm)).await;
            assert_eq!(early.unwrap().unwrap(), None);
            assert_eq!(live.trace.outcome.as_deref(), Some(why));
        }
        let start = Instant::now();
        let probe = UploadProbe::default();
        let (mut take, text) = live.finalize(&pcm, Some(&probe)).await.unwrap();
        assert!(start.elapsed() < Duration::from_secs(4), "{why}");
        assert!(probe.snapshot().finished_at.is_some());
        let name = (why != UNSUPPORTED).then_some("0.last");
        let said = format!("said {}", name.unwrap_or("plain"));
        assert_eq!(text.as_ref(), Some(&said), "{why}");
        service.got(&[(name, &pcm)]).await;
        let receipt = format!("{}:r{}", said.len(), name.unwrap_or("plain"));
        polish(&service, &mut take, &said, &receipt).await;
        assert!(service.sockets.try_recv().is_err());
    }))
    .await;
}

#[tokio::test]
async fn a_failed_check_for_live_text_does_not_touch_the_recording() {
    for status in [401, 429, 503] {
        let service = Service::live().await;
        Mock::given(body_json(json!({"v":1,"kind":"capabilities"})))
            .respond_with(ResponseTemplate::new(status).insert_header("Retry-After", "60"))
            .with_priority(1)
            .mount(&service.http)
            .await;
        let live = Live::start(service.take());
        let pcm = [quiet(300), tone(500)].concat();
        let (_, text) = live.finalize(&pcm, None).await.unwrap();
        assert_eq!(text.as_deref(), Some("said plain"));
        service.got(&[(None, &pcm)]).await;
    }
}

#[tokio::test]
async fn a_connection_that_ends_early_costs_no_words() {
    // What the service says once it has the whole recording.
    let cases = [
        (Some(r#"{"t":"failed","chunk":0,"error":"busy"}"#), "ok"),
        (
            Some(r#"{"t":"error","error":"session_ended"}"#),
            "session_ended",
        ),
        (Some(r#"{"t":"error","error":"Some address"}"#), "protocol"),
        (Some(r#"{"t":"done"}"#), "ok"),
        (Some("not JSON"), "protocol"),
        (None, "lost"),
    ];
    join_all(cases.map(|(answer, why)| async move {
        let mut service = Service::live().await;
        let (live, mut socket) = service.hold().await;
        let pcm = [quiet(300), tone(800)].concat();
        let released = async {
            let (audio, _) = socket.hear().await;
            same(&audio.concat(), &pcm);
            assert_eq!(socket.hear().await.1, socket::END);
            if let Some(answer) = answer {
                socket.link.send(Message::text(answer)).await.unwrap();
                // A lost connection doesn't cancel what the service has heard.
                assert_eq!(socket.hear().await, (vec![], "closed".into()), "{why}");
            } else {
                drop(socket);
            }
        };
        let (done, ()) = tokio::join!(live.finalize(&pcm, None), released);
        let (mut take, text) = done.unwrap();
        // A draft is never the answer.
        assert_eq!(text.as_deref(), Some("said 0.last"), "{why}");
        service.got(&[(Some("0.last"), &pcm)]).await;
        polish(&service, &mut take, "said 0.last", "11:r0.last").await;
    }))
    .await;
}

#[tokio::test]
async fn after_a_drop_the_rest_of_the_hold_goes_out_under_its_own_names() {
    let mut service = Service::live().await;
    let (mut live, mut socket) = service.hold().await;
    let mut pcm = phrase();
    live.push(&pcm);
    assert_eq!(socket.hear().await.1, socket::CUT);
    socket.settle(0, "first").await;
    assert_eq!(news(&mut live, &pcm).await.0, "first");
    let second = pcm.len();
    pcm.extend(&phrase()[300 * BYTES_PER_MS..]);
    live.push(&pcm);
    let (audio, _) = socket.hear().await;
    drop(socket);
    // The words of a finished chunk still come while the key is down.
    assert_eq!(
        news(&mut live, &pcm).await,
        ("first said 1".into(), "".into())
    );
    let start = second - 300 * BYTES_PER_MS;
    service.got(&[(Some("1"), &pcm[start..])]).await;
    same(&audio.concat(), &pcm[start..]);

    // From now on a pause would cost a request of its own.
    let third = pcm.len();
    for _ in 0..13 {
        pcm.extend(&phrase()[300 * BYTES_PER_MS..]);
    }
    live.push(&pcm);
    assert_eq!(live.recv(&pcm).await.unwrap(), None);
    let (mut take, text) = live.finalize(&pcm, None).await.unwrap();
    assert_eq!(text.as_deref(), Some("first said 1 said 2 said 3.last"));
    let rest = &pcm[third - 300 * BYTES_PER_MS..];
    let (long, last) = rest.split_at(MAX_PCM_BYTES);
    let second = &pcm[start..third];
    service
        .got(&[
            (Some("1"), second),
            (Some("2"), long),
            (Some("3.last"), last),
        ])
        .await;
    assert!(service.sockets.try_recv().is_err());
    let receipts = "5:live0,6:r1,6:r2,11:r3.last";
    polish(
        &service,
        &mut take,
        "first said 1 said 2 said 3.last",
        receipts,
    )
    .await;
}

#[tokio::test]
async fn a_failed_request_is_tried_again_at_the_release_and_then_reported() {
    for recovers in [true, false] {
        let mut service = Service::live().await;
        let (mut live, mut socket) = service.hold().await;
        let broken = Mock::given(header("content-type", "audio/wav"))
            .respond_with(ResponseTemplate::new(502))
            .up_to_n_times(if recovers { 1 } else { 9 })
            .with_priority(1);
        broken.mount(&service.http).await;
        let mut pcm = phrase();
        let first = pcm.clone();
        live.push(&pcm);
        socket.hear().await;
        socket
            .say(json!({"t":"failed","chunk":0,"error":"busy"}))
            .await;
        let _ = tokio::time::timeout(Duration::from_millis(300), live.recv(&pcm)).await;
        service.got(&[(Some("0"), &first)]).await;
        // The connection itself is fine, and the next chunk uses it.
        pcm.extend(tone(600));
        let released = async {
            assert_eq!(socket.hear().await.1, socket::CUT);
            socket.settle(1, "second").await;
            socket
        };
        let (done, _socket) = tokio::join!(live.finalize(&pcm, None), released);
        service
            .got(&[(Some("0"), &first), (Some("0"), &first)])
            .await;
        match done {
            Ok((mut take, text)) => {
                assert!(recovers);
                assert_eq!(text.as_deref(), Some("said 0 second"));
                polish(&service, &mut take, "said 0 second", "6:r0,6:live1").await;
            }
            Err(error) => {
                assert!(!recovers);
                assert_eq!(error.code, Code::Unavailable);
            }
        }
    }
}

#[tokio::test]
async fn cancelling_throws_the_hold_away_and_sends_nothing_else() {
    for released in [false, true] {
        let mut service = Service::live().await;
        let (mut live, mut socket) = service.hold().await;
        let pcm = [quiet(300), tone(800)].concat();
        live.push(&pcm);
        if released {
            // Esc while the last words are on their way.
            let end = async { while socket.hear().await.1 != socket::END {} };
            tokio::select! {
                _ = live.finalize(&pcm, None) => panic!("nobody answered"),
                () = end => {}
            }
        } else {
            drop(live);
        }
        assert_eq!(socket.hear().await.1, r#"{"t":"cancel"}"#);
        assert_eq!(socket.hear().await.1, "closed");
        service.got(&[]).await;
    }
    // Before the connection is open there is nobody to tell.
    let service = Service::start(Door::NeverAnswers, json!({"live":["socket"]})).await;
    let mut live = Live::start(service.take());
    live.push(&tone(800));
    let (out, mut events) = (
        live.out.clone().unwrap(),
        std::mem::replace(&mut live.events, mpsc::unbounded_channel().1),
    );
    drop((live, out));
    let over = tokio::time::timeout(WAIT, events.recv()).await.unwrap();
    assert!(matches!(over, Some(Event::Over(why)) if why == "cancelled"));
    service.got(&[]).await;
}

#[tokio::test]
async fn signing_out_or_switching_accounts_ends_the_hold() {
    for (switches, outstanding) in [(false, true), (true, true), (false, false)] {
        let mut service = Service::live().await;
        let (mut live, mut socket) = service.hold().await;
        let pcm = phrase();
        live.push(&pcm);
        assert_eq!(socket.hear().await.1, socket::CUT);
        if !outstanding {
            socket.settle(0, "first").await;
            assert_eq!(news(&mut live, &pcm).await.0, "first");
        }
        if switches {
            let _other = service.take();
        } else {
            account::end_hosted_session(&service.client.origin);
        }
        assert_eq!(socket.hear().await.1, "closed");
        if outstanding {
            let ended = tokio::time::timeout(WAIT, live.recv(&pcm)).await.unwrap();
            assert_eq!(ended.unwrap_err().code, Code::Unauthenticated);
        }
        let error = live.finalize(&pcm, None).await.err().unwrap();
        assert_eq!(error.code, Code::Unauthenticated);
        service.got(&[]).await;
    }
}

#[tokio::test]
async fn a_recording_without_a_hold_is_an_ordinary_request_even_with_live_text() {
    let mut service = Service::live().await;
    let mut take = service.take();
    take.set_vocabulary(&["Munia".into()]);
    let pcm = phrase();
    let text = take.transcribe(&pcm, None).await.unwrap();
    assert_eq!(text.as_deref(), Some("said plain"));
    service.got(&[(None, &pcm)]).await;
    assert!(service.sockets.try_recv().is_err());
}

/// A hold with the test at the other end of its connection.
async fn linked() -> (
    Live,
    mpsc::UnboundedSender<Event>,
    mpsc::UnboundedReceiver<Out>,
) {
    let client = Box::leak(Box::new(HostedClient::new("http://127.0.0.1:9").unwrap()));
    let take = HostedTransport::new(client, uuid::Uuid::new_v4().to_string());
    let ((out, heard), (say, events)) = (mpsc::unbounded_channel(), mpsc::unbounded_channel());
    (Live::over(take, "hold".into(), (out, events)), say, heard)
}

#[tokio::test(start_paused = true)]
async fn the_release_waits_only_as_long_as_an_ordinary_request_would_take() {
    // Too soft for words, so nothing has to go out after the wait.
    let pcm = pcm_tone(0.0005, 2.0, SAMPLE_RATE);
    for (ready, wait) in [(false, 1_500), (true, 4_200)] {
        let (live, say, _heard) = linked().await;
        if ready {
            say.send(Event::Said(Reply::Ready))
                .unwrap_or_else(|_| panic!());
        }
        let start = Instant::now();
        let (_, text) = live.finalize(&pcm, None).await.unwrap();
        assert_eq!(text, None);
        let waited = start.elapsed().as_millis();
        assert!((wait..wait + 5).contains(&waited), "{waited}");
    }
    // Nobody waits for a muted microphone.
    let (live, _say, _heard) = linked().await;
    let start = Instant::now();
    assert_eq!(live.finalize(&quiet(2_000), None).await.unwrap().1, None);
    assert_eq!(start.elapsed(), Duration::ZERO);
}

#[tokio::test]
async fn a_long_rest_keeps_the_connection_open_without_audio() {
    let (mut live, say, mut heard) = linked().await;
    say.send(Event::Said(Reply::Ready))
        .unwrap_or_else(|_| panic!());
    assert!(!live.news(&[]).now_or_never().is_some());
    let mut pcm = phrase();
    live.push(&pcm);
    pcm.extend(quiet(17_000));
    // Capture hands over a little at a time.
    for end in (phrase().len()..=pcm.len()).step_by(640) {
        live.push(&pcm[..end]);
    }
    let rest = pcm.len();
    pcm.extend(tone(400));
    live.push(&pcm);
    let mut said = Vec::new();
    let mut audio = Vec::new();
    while let Ok(item) = heard.try_recv() {
        match item {
            Out::Audio(pcm) => audio.extend(pcm),
            Out::Say(text) => {
                said.push(text);
                same(&audio, &phrase());
            }
            Out::Leave => panic!("the hold goes on"),
        }
    }
    assert_eq!(said, [socket::CUT, socket::PING, socket::PING]);
    // The next chunk starts a little before the first sound.
    let next = &audio[phrase().len()..];
    let lead = rest - 440 * BYTES_PER_MS;
    same(next, &pcm[lead..lead + next.len()]);
    assert!(next.len() >= 400 * BYTES_PER_MS);
}
