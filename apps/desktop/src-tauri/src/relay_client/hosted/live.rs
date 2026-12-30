//! Optional drafts for hosted holds. Only a negotiated pass can send audio.
//! The recording stays in RelaySttProvider for the normal receipted final.
use super::*;
use crate::relay_wav::{MAX_PCM_BYTES, SAMPLE_RATE};
use crate::stt::whisper_compat::WhisperCompatProvider;
use tokio::sync::{mpsc, oneshot};

const STEP: usize = SAMPLE_RATE as usize; // 500 ms of mono PCM16
const LIMIT: usize = 10 * MAX_PCM_BYTES;

pub(crate) struct Live {
    audio: mpsc::Sender<(usize, Vec<u8>)>,
    results: mpsc::Receiver<String>,
    sent: usize,
    finish: oneshot::Sender<()>,
    opened: oneshot::Receiver<String>,
}

impl Live {
    pub(crate) fn start(take: &Take) -> Self {
        let mut draft = HostedTransport::new(take.client, take.token.clone());
        draft.ended = take.ended.clone();
        let (audio, mut input) = mpsc::channel::<(usize, Vec<u8>)>(1);
        let (output, results) = mpsc::channel(1);
        let (finish, mut stopped) = oneshot::channel();
        let (ready, opened) = oneshot::channel();
        tokio::spawn(async move {
            let hold = uuid::Uuid::new_v4().to_string();
            let message = json!({"v":1,"kind":"live","mode":"requests","hold":hold}).to_string();
            let mut opening = false;
            let work = async {
                if !draft.supports_drafts().await {
                    tracing::info!(target: "munia_lib::pipeline::hold", "Hold cloud drafts unavailable");
                    return;
                }
                opening = true;
                let mut ready = Some(ready);
                let mut pass = String::new();
                let mut renew = Instant::now();
                let mut last = 0;
                let mut prior = String::new();
                let mut current = String::new();
                loop {
                    if Instant::now() >= renew {
                        let Some(ticket) = draft.live_request("open", message.as_bytes()).await
                        else {
                            return;
                        };
                        let Some(key) = ticket["pass"]
                            .as_str()
                            .filter(|v| v.contains('.') && v.len() <= 1024)
                        else {
                            return;
                        };
                        pass = key.to_owned();
                        renew = Instant::now()
                            + Duration::from_secs(
                                ticket["seconds"].as_u64().unwrap_or(60).clamp(5, 60) - 3,
                            );
                        if let Some(tx) = ready.take() {
                            let _ = tx.send(hold.clone());
                        }
                    }
                    let Some((index, pcm)) = input.recv().await else {
                        return;
                    };
                    let wav = WhisperCompatProvider::build_wav(&pcm, SAMPLE_RATE);
                    let start = Instant::now();
                    let Some(reply) = draft.live_request(&pass, &wav).await else {
                        break;
                    };
                    if reply.is_null() {
                        tokio::time::sleep(Duration::from_secs(1)).await;
                        continue;
                    }
                    if index != last {
                        prior.push_str(&current);
                        current.clear();
                        last = index;
                    }
                    if let Some(text) = reply["text"].as_str().filter(|t| !t.trim().is_empty()) {
                        current = text.to_owned();
                        if output.send(format!("{prior}{current}")).await.is_err() {
                            return;
                        }
                    }
                    tokio::time::sleep(start.elapsed().max(Duration::from_millis(240))).await;
                }
            };
            let finalized = tokio::select! {
                biased;
                done = &mut stopped => done.is_ok(),
                _ = work => opening && stopped.await.is_ok(),
            };
            if opening && !finalized {
                let _ = draft.live_request("end", message.as_bytes()).await;
            }
        });
        Self {
            audio,
            results,
            sent: 0,
            finish,
            opened,
        }
    }

    pub(crate) fn push(&mut self, pcm: &[u8]) {
        let n = pcm.len() & !1;
        if n < self.sent + STEP || n > LIMIT {
            return;
        }
        let index = (n - 1) / MAX_PCM_BYTES;
        if n - index * MAX_PCM_BYTES < STEP * 2 {
            return;
        }
        if let Ok(slot) = self.audio.try_reserve() {
            slot.send((index, pcm[index * MAX_PCM_BYTES..n].to_vec()));
            self.sent = n;
        }
    }

    pub(crate) async fn recv(&mut self) -> Option<String> {
        self.results.recv().await
    }

    pub(crate) fn finalize(mut self, take: &mut Take, bytes: usize) {
        if bytes <= LIMIT {
            if let Ok(id) = self.opened.try_recv() {
                take.live_final = Some((id, 0, bytes.div_ceil(MAX_PCM_BYTES)));
                let _ = self.finish.send(());
            }
        }
    }
}

impl HostedTransport<'_> {
    async fn supports_drafts(&mut self) -> bool {
        let Some(reply) = self
            .live_request("", br#"{"v":1,"kind":"capabilities"}"#)
            .await
        else {
            return false;
        };
        reply["live"]
            .as_array()
            .is_some_and(|a| a.iter().any(|mode| mode == "requests"))
    }

    // Draft errors, pass expiry and backoff must never invalidate sign-in or block the final.
    async fn live_request(&self, header: &str, body: &[u8]) -> Option<Value> {
        self.ensure_current().ok()?;
        let mut ended = self.ended.clone();
        let work = async {
            let request = self
                .client
                .http
                .post(format!("{}/inference/v1/host", self.client.origin))
                .bearer_auth(&self.token);
            let request = if header.is_empty() {
                request
            } else {
                request.header("x-koel-live", header)
            };
            let mut response = request
                .header(
                    CONTENT_TYPE,
                    if body.starts_with(b"RIFF") {
                        "audio/wav"
                    } else {
                        "application/json"
                    },
                )
                .timeout(Duration::from_secs(4))
                .body(body.to_vec())
                .send()
                .await
                .ok()?;
            if matches!(response.status().as_u16(), 429 | 503) && body.starts_with(b"RIFF") {
                return Some(Value::Null);
            }
            if response.status() != 200 {
                return None;
            }
            let mut data = Vec::new();
            while let Some(chunk) = response.chunk().await.ok()? {
                if data.len() + chunk.len() > 64 * 1024 {
                    return None;
                }
                data.extend_from_slice(&chunk);
            }
            self.ensure_current().ok()?;
            serde_json::from_slice(&data).ok()
        };
        tokio::select! { biased; _=ended.changed()=>None, result=work=>result }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use wiremock::{
        matchers::{body_json, header, path},
        Mock, MockServer, ResponseTemplate,
    };

    #[tokio::test]
    async fn only_negotiated_drafts_can_send_audio_and_final_keeps_its_receipt() {
        for enabled in [false, true] {
            let server = MockServer::start().await;
            let client = Box::leak(Box::new(HostedClient::new(&server.uri()).unwrap()));
            let mut take = HostedTransport::new(client, "fixture-session".into());
            Mock::given(path("/inference/v1/host"))
                .and(body_json(json!({"v":1,"kind":"capabilities"})))
                .respond_with(ResponseTemplate::new(200).set_body_json(if enabled {
                    json!({"live":["requests"]})
                } else {
                    json!({})
                }))
                .expect(1)
                .mount(&server)
                .await;
            if enabled {
                Mock::given(header("x-koel-live", "open"))
                    .respond_with(
                        ResponseTemplate::new(200)
                            .set_body_json(json!({"pass":"test.pass","seconds":60})),
                    )
                    .expect(1)
                    .mount(&server)
                    .await;
                Mock::given(header("x-koel-live", "test.pass"))
                    .and(header("content-type", "audio/wav"))
                    .respond_with(ResponseTemplate::new(200).set_body_json(json!({"text":"draft"})))
                    .expect(1)
                    .mount(&server)
                    .await;
            }
            let mut live = Live::start(&take);
            let pcm = vec![1; STEP * 2];
            live.push(&pcm);
            let result = tokio::time::timeout(Duration::from_secs(3), live.recv())
                .await
                .unwrap();
            assert_eq!(result.as_deref(), enabled.then_some("draft"));
            assert!(take.receipt().is_none());
            live.finalize(&mut take, pcm.len());
            let requests = server.received_requests().await.unwrap();
            assert_eq!(requests.len(), if enabled { 3 } else { 1 });
            if !enabled {
                assert!(take.live_final.is_none());
                continue;
            }
            let id = requests[1].body_json::<Value>().unwrap()["hold"]
                .as_str()
                .unwrap()
                .to_owned();
            let raw = "我哋6點開個會？唔係，都係7點先開。";
            Mock::given(header("x-koel-hold", format!("{id}.0.last")))
                .respond_with(
                    ResponseTemplate::new(200)
                        .set_body_string(raw)
                        .insert_header(DICTATION_HEADER, "proof"),
                )
                .expect(1)
                .mount(&server)
                .await;
            assert_eq!(
                take.transcribe(&pcm, None).await.unwrap().as_deref(),
                Some(raw)
            );
            Mock::given(header(
                DICTATION_HEADER,
                format!("{}:proof", raw.encode_utf16().count()),
            ))
            .and(body_json(json!({"v":1,"kind":"polish","text":raw})))
            .respond_with(ResponseTemplate::new(200).set_body_json(json!({"text":raw})))
            .expect(1)
            .mount(&server)
            .await;
            let dir = tempfile::tempdir().unwrap();
            let req = crate::pipeline::relay_polish_request(
                &crate::storage::AppConfig::new_install_default(),
                &crate::llm::language_library::store::LibraryStore::new(dir.path().to_owned()),
                raw,
                Default::default(),
            );
            assert_eq!(take.process(&req, &[]).await.unwrap(), "我哋7點先開個會。");
        }
    }
}
