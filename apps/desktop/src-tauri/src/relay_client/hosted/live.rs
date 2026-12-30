//! Hosted holds. Drafts may be discarded at any time. A pause submits a real WAV
//! on the original take, so neither its samples nor its receipt can be used twice.
use super::*;
use crate::relay_client::join_transcript_chunks;
use crate::relay_wav::{MAX_PCM_BYTES, SAMPLE_RATE};
use crate::stt::silence::{SpeechProfile, VoiceActivity};
use crate::stt::whisper_compat::WhisperCompatProvider;
use crate::timing::UploadProbe;
use tokio::sync::{mpsc, oneshot, watch};
use tokio::task::JoinSet;

mod phrase;
use phrase::Phrase;

// Live passes last at most five minutes.
const LIMIT: usize = 10 * MAX_PCM_BYTES;
// Leave enough of the 128 receipts for the remaining ordinary 30-second pieces.
const MAX_EARLY_FINALS: usize = 90;

pub(super) struct Finals {
    hold: String,
    next: usize,
    last: Option<usize>,
}

impl Finals {
    pub(super) fn next_header(&mut self) -> String {
        let index = self.next;
        self.next += 1;
        let suffix = if self.last == Some(index) {
            ".last"
        } else {
            ""
        };
        format!("{}.{index}{suffix}", self.hold)
    }
}

type Answer = Result<(Take, Option<String>), HostedError>;

pub(crate) struct Live {
    drafts: Drafts,
    // Exactly one owner. During a final the worker has the take. Dropping the
    // provider aborts that worker, including when release is itself cancelled.
    take: Option<Take>,
    pending: JoinSet<Answer>,
    phrase: Phrase,
    settled: String,
}

impl Live {
    pub(crate) fn start(take: Take) -> Self {
        Self {
            drafts: Drafts::start(&take),
            take: Some(take),
            pending: JoinSet::new(),
            phrase: Phrase::default(),
            settled: String::new(),
        }
    }

    pub(crate) fn push(&mut self, pcm: &[u8]) {
        let Some(take) = self.take.as_mut() else {
            return;
        };
        self.drafts.check_open(take);
        let Some(hold) = &take.live_final else { return };
        if pcm.len() > LIMIT || hold.next >= MAX_EARLY_FINALS || self.drafts.audio.is_closed() {
            return;
        }
        let start = self.phrase.start;
        let end = self.phrase.cut(pcm);
        if start != self.phrase.start {
            self.drafts.cut.send_replace(self.phrase.start);
        }
        if let Some(end) = end {
            // Freeze the boundary before issuing the request. A slow reply
            // never changes which samples are in this final.
            let part = pcm[start..end].to_vec();
            let mut take = self.take.take().unwrap();
            self.pending.spawn(async move {
                let text = take.transcribe(&part, None).await?;
                Ok((take, text))
            });
        } else if let Ok(slot) = self.drafts.audio.try_reserve() {
            if let Some(audio) = self.phrase.draft(pcm) {
                slot.send((self.phrase.start, audio.to_vec()));
            }
        }
    }

    async fn settle(&mut self) -> Result<(), HostedError> {
        let (take, text) = self
            .pending
            .join_next()
            .await
            .ok_or(Code::HandlerFailed)?
            .map_err(|_| Code::HandlerFailed)??;
        take.ensure_current()?;
        self.take = Some(take);
        if let Some(text) = text {
            self.settled = join_transcript_chunks(&[std::mem::take(&mut self.settled), text]);
        }
        tracing::info!(target: "munia_lib::pipeline::hold", "Hold cloud phrase settled");
        Ok(())
    }

    pub(crate) async fn recv(
        &mut self,
        pcm: &[u8],
    ) -> Result<Option<(String, String)>, HostedError> {
        // Negotiation can finish after audio is already buffered.
        if self
            .take
            .as_ref()
            .is_some_and(|take| take.live_final.is_none())
        {
            if self.drafts.opened.wait_for(|open| *open).await.is_err() {
                return Ok(None);
            }
            self.push(pcm);
        }
        if !self.pending.is_empty() {
            self.settle().await?;
            self.push(pcm);
            return Ok(Some((self.settled.clone(), String::new())));
        }
        while let Some((start, text)) = self.drafts.results.recv().await {
            // An old draft can finish after its phrase was submitted.
            if start == self.phrase.start {
                self.take
                    .as_ref()
                    .ok_or(Code::HandlerFailed)?
                    .ensure_current()?;
                return Ok(Some((self.settled.clone(), text)));
            }
        }
        Ok(None)
    }

    pub(crate) async fn finalize(mut self, pcm: &[u8], probe: Option<&UploadProbe>) -> Answer {
        // Await exactly the same billable request even if release raced its reply.
        // A network error is not permission to send the recording again.
        if !self.pending.is_empty() {
            self.settle().await?;
        }
        let mut take = self.take.take().ok_or(Code::HandlerFailed)?;
        take.ensure_current()?;
        self.drafts.check_open(&mut take);
        let tail = &pcm[self.phrase.start..(pcm.len() & !1)];
        let speech = VoiceActivity::measure_with_profile(tail, SAMPLE_RATE, SpeechProfile::Relay);
        if speech.has_speech_with_profile(SpeechProfile::Relay)
            || (take.live_final.as_ref().is_some_and(|hold| hold.next > 0)
                && phrase::short_ending(tail, &speech))
        {
            if let Some(hold) = &mut take.live_final {
                hold.last = Some(hold.next + tail.len().div_ceil(MAX_PCM_BYTES) - 1);
                let _ = self.drafts.finish.send(());
            } else {
                // Release won the negotiation race. Stop opening before uploading normally.
                drop(self.drafts);
            }
            if let Some(text) = take.transcribe(tail, probe).await? {
                self.settled = join_transcript_chunks(&[self.settled, text]);
            }
        }
        // Without a tail the draft worker closes the pass with "end" on drop.
        Ok((take, (!self.settled.is_empty()).then_some(self.settled)))
    }
}

struct Drafts {
    hold: String,
    audio: mpsc::Sender<(usize, Vec<u8>)>,
    results: mpsc::Receiver<(usize, String)>,
    cut: watch::Sender<usize>,
    finish: oneshot::Sender<()>,
    opened: watch::Receiver<bool>,
}

impl Drafts {
    fn check_open(&self, take: &mut Take) {
        if take.live_final.is_none() && *self.opened.borrow() {
            take.live_final = Some(Finals {
                hold: self.hold.clone(),
                next: 0,
                last: None,
            });
        }
    }

    fn start(take: &Take) -> Self {
        let mut draft =
            HostedTransport::in_session(take.client, take.token.clone(), take.ended.clone());
        let hold = uuid::Uuid::new_v4().to_string();
        let (audio, mut input) = mpsc::channel::<(usize, Vec<u8>)>(1);
        let (output, results) = mpsc::channel(1);
        let (cut, mut current) = watch::channel(0);
        let (finish, mut stopped) = oneshot::channel();
        let (ready, opened) = watch::channel(false);
        let message = json!({"v":1,"kind":"live","mode":"requests","hold":hold}).to_string();
        tokio::spawn(async move {
            let mut opening = false;
            let work = async {
                if !draft.supports_drafts().await {
                    tracing::info!(target: "munia_lib::pipeline::hold", "Hold cloud drafts unavailable");
                    return;
                }
                opening = true;
                let Some((mut pass, mut renew)) = draft.open_pass(&message).await else {
                    return;
                };
                let _ = ready.send(true);
                while let Some((offset, pcm)) = input.recv().await {
                    if offset != *current.borrow_and_update() {
                        continue;
                    }
                    // Silence can last longer than a pass. Check after the wait.
                    if Instant::now() >= renew {
                        let Some(ticket) = draft.open_pass(&message).await else {
                            return;
                        };
                        (pass, renew) = ticket;
                    }
                    let wav = WhisperCompatProvider::build_wav(&pcm, SAMPLE_RATE);
                    let start = Instant::now();
                    let reply = tokio::select! {
                        biased;
                        _ = current.changed() => continue,
                        response = draft.live_request(&pass, &wav) => response,
                    };
                    let Some(reply) = reply else { break };
                    if reply.is_null() {
                        tokio::time::sleep(Duration::from_secs(1)).await;
                        continue;
                    }
                    if let Some(text) = reply["text"].as_str().filter(|t| !t.trim().is_empty()) {
                        if output.send((offset, text.to_owned())).await.is_err() {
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
            hold,
            audio,
            results,
            cut,
            finish,
            opened,
        }
    }
}

impl HostedTransport<'_> {
    async fn open_pass(&self, message: &str) -> Option<(String, Instant)> {
        let ticket = self.live_request("open", message.as_bytes()).await?;
        let key = ticket["pass"]
            .as_str()
            .filter(|v| v.contains('.') && v.len() <= 1024)?;
        let seconds = ticket["seconds"].as_u64().unwrap_or(60).clamp(5, 60);
        Some((
            key.to_owned(),
            Instant::now() + Duration::from_secs(seconds - 3),
        ))
    }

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
        matchers::{body_bytes, body_json, header, headers, path},
        Mock, MockServer, ResponseTemplate,
    };

    fn speech(seconds: f64) -> Vec<u8> {
        let mut pcm = vec![0; 300 * 32];
        pcm.extend(crate::stt::silence::pcm_tone(0.3, seconds, SAMPLE_RATE));
        pcm
    }

    #[tokio::test]
    async fn only_negotiated_drafts_can_send_audio_and_final_keeps_its_receipt() {
        for enabled in [false, true] {
            let server = MockServer::start().await;
            let client = Box::leak(Box::new(HostedClient::new(&server.uri()).unwrap()));
            let take = HostedTransport::new(client, "fixture-session".into());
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
            let mut live = Live::start(take);
            let pcm = speech(0.8);
            live.push(&pcm);
            let result = tokio::time::timeout(Duration::from_secs(3), live.recv(&pcm))
                .await
                .unwrap();
            assert_eq!(
                result.unwrap(),
                enabled.then(|| (String::new(), "draft".to_owned()))
            );
            assert!(live.take.as_ref().unwrap().receipt().is_none());
            let requests = server.received_requests().await.unwrap();
            assert_eq!(requests.len(), if enabled { 3 } else { 1 });
            if !enabled {
                Mock::given(header("content-type", "audio/wav"))
                    .respond_with(ResponseTemplate::new(200).set_body_string("fallback"))
                    .expect(1)
                    .mount(&server)
                    .await;
                let (take, result) = live.finalize(&pcm, None).await.unwrap();
                assert!(take.live_final.is_none());
                assert_eq!(result.as_deref(), Some("fallback"));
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
            let (mut take, result) = live.finalize(&pcm, None).await.unwrap();
            assert_eq!(result.as_deref(), Some(raw));
            Mock::given(header(
                DICTATION_HEADER,
                format!("{}:proof", raw.encode_utf16().count()),
            ))
            .and(body_json(json!({"v":1,"kind":"polish","text":raw})))
            .respond_with(ResponseTemplate::new(200).set_body_json(json!({"text":raw})))
            .expect(1)
            .mount(&server)
            .await;
            let req = super::super::tests::text_request(raw);
            assert_eq!(take.process(&req, &[]).await.unwrap(), "我哋7點先開個會。");
        }
    }

    async fn opened_hold() -> (MockServer, Live) {
        let server = MockServer::start().await;
        let client = Box::leak(Box::new(HostedClient::new(&server.uri()).unwrap()));
        let take = HostedTransport::new(client, "fixture-hold".into());
        Mock::given(body_json(json!({"v":1,"kind":"capabilities"})))
            .respond_with(ResponseTemplate::new(200).set_body_json(json!({"live":["requests"]})))
            .expect(1)
            .mount(&server)
            .await;
        Mock::given(header("x-koel-live", "open"))
            .respond_with(
                ResponseTemplate::new(200).set_body_json(json!({"pass":"test.pass","seconds":60})),
            )
            .expect(1)
            .mount(&server)
            .await;
        let mut live = Live::start(take);
        drop(
            tokio::time::timeout(
                Duration::from_secs(3),
                live.drafts.opened.wait_for(|open| *open),
            )
            .await
            .unwrap()
            .unwrap(),
        );
        (server, live)
    }

    fn final_wav(live: &Live, index: &str, pcm: &[u8]) -> wiremock::MockBuilder {
        Mock::given(header(
            "x-koel-hold",
            format!("{}.{index}", live.drafts.hold),
        ))
        .and(header("authorization", "Bearer fixture-hold"))
        .and(body_bytes(WhisperCompatProvider::build_wav(
            pcm,
            SAMPLE_RATE,
        )))
    }

    fn paused_speech() -> Vec<u8> {
        let mut pcm = speech(0.4);
        pcm.resize(pcm.len() + 800 * 32, 0);
        pcm
    }

    #[tokio::test]
    async fn release_waits_for_the_same_final_and_polishes_only_the_receipted_join() {
        let (server, mut live) = opened_hold().await;
        let mut pcm = paused_speech();
        let cut = pcm.len() - 300 * 32;
        final_wav(&live, "0", &pcm[..cut])
            .respond_with(
                ResponseTemplate::new(200)
                    .set_body_string("𠵱家")
                    .insert_header(DICTATION_HEADER, "first")
                    .set_delay(Duration::from_millis(60)),
            )
            .expect(1)
            .mount(&server)
            .await;
        live.push(&pcm);
        // A last short word arrives before the first request has finished.
        pcm.extend(crate::stt::silence::pcm_tone(0.3, 0.14, SAMPLE_RATE));
        live.push(&pcm);
        final_wav(&live, "1.last", &pcm[cut..])
            .respond_with(
                ResponseTemplate::new(200)
                    .set_body_string("走")
                    .insert_header(DICTATION_HEADER, "last"),
            )
            .expect(1)
            .mount(&server)
            .await;
        let (mut take, result) = live.finalize(&pcm, None).await.unwrap();
        assert_eq!(result.as_deref(), Some("𠵱家走"));
        assert_eq!(take.receipt().as_deref(), Some("3:first,1:last"));
        assert_eq!(
            take.process(&super::super::tests::text_request("𠵱家，走"), &[])
                .await
                .unwrap_err()
                .code,
            Code::HandlerFailed
        );
        Mock::given(headers(DICTATION_HEADER, vec!["3:first", "1:last"]))
            .and(body_json(json!({"v":1,"kind":"polish","text":"𠵱家走"})))
            .respond_with(ResponseTemplate::new(200).set_body_json(json!({"text":"𠵱家走。"})))
            .expect(1)
            .mount(&server)
            .await;
        assert_eq!(
            take.process(&super::super::tests::text_request("𠵱家走"), &[])
                .await
                .unwrap(),
            "𠵱家走。"
        );
        assert_eq!(server.received_requests().await.unwrap().len(), 5);
    }

    #[tokio::test]
    async fn drafts_are_for_the_open_phrase_only_and_silent_release_sends_no_wav() {
        let (server, mut live) = opened_hold().await;
        let mut pcm = paused_speech();
        let cut = pcm.len() - 300 * 32;
        final_wav(&live, "0", &pcm[..cut])
            .respond_with(
                ResponseTemplate::new(200)
                    .set_body_string("first")
                    .insert_header(DICTATION_HEADER, "a"),
            )
            .expect(1)
            .mount(&server)
            .await;
        live.push(&pcm);
        assert_eq!(
            live.recv(&pcm).await.unwrap(),
            Some(("first".into(), String::new()))
        );
        pcm.extend(crate::stt::silence::pcm_tone(0.3, 0.8, SAMPLE_RATE));
        Mock::given(header("x-koel-live", "test.pass"))
            .and(body_bytes(WhisperCompatProvider::build_wav(
                &pcm[cut..],
                SAMPLE_RATE,
            )))
            .respond_with(ResponseTemplate::new(200).set_body_json(json!({"text":"tentative"})))
            .expect(1)
            .mount(&server)
            .await;
        live.push(&pcm);
        let update = tokio::time::timeout(Duration::from_secs(3), live.recv(&pcm))
            .await
            .unwrap()
            .unwrap();
        assert_eq!(update, Some(("first".into(), "tentative".into())));
        pcm.resize(pcm.len() + 800 * 32, 0);
        final_wav(&live, "1", &pcm[cut..pcm.len() - 300 * 32])
            .respond_with(
                ResponseTemplate::new(200)
                    .set_body_string("second")
                    .insert_header(DICTATION_HEADER, "b"),
            )
            .expect(1)
            .mount(&server)
            .await;
        live.push(&pcm);
        assert_eq!(
            live.recv(&pcm).await.unwrap(),
            Some(("first second".into(), String::new()))
        );
        let end = std::sync::Arc::new(tokio::sync::Notify::new());
        let signal = end.clone();
        Mock::given(header("x-koel-live", "end"))
            .respond_with(move |_: &wiremock::Request| {
                signal.notify_one();
                ResponseTemplate::new(204)
            })
            .expect(1)
            .mount(&server)
            .await;
        let (take, text) = live.finalize(&pcm, None).await.unwrap();
        assert_eq!(text.as_deref(), Some("first second"));
        assert_eq!(take.receipt().as_deref(), Some("5:a,6:b"));
        tokio::time::timeout(Duration::from_secs(3), end.notified())
            .await
            .unwrap();
        assert_eq!(server.received_requests().await.unwrap().len(), 6);
    }

    #[tokio::test]
    async fn a_failed_final_is_never_replaced_by_another_upload_or_a_draft() {
        let (server, mut live) = opened_hold().await;
        let pcm = paused_speech();
        final_wav(&live, "0", &pcm[..pcm.len() - 300 * 32])
            .respond_with(ResponseTemplate::new(503))
            .expect(1)
            .mount(&server)
            .await;
        live.push(&pcm);
        let error = live.finalize(&pcm, None).await.err().unwrap();
        assert_eq!(error.code, Code::Unavailable);
        let requests = server.received_requests().await.unwrap();
        assert_eq!(
            requests
                .iter()
                .filter(|r| r.body.starts_with(b"RIFF"))
                .count(),
            1
        );
    }

    #[tokio::test]
    async fn sign_out_invalidates_even_a_settled_take_with_no_tail() {
        let (server, mut live) = opened_hold().await;
        let pcm = paused_speech();
        final_wav(&live, "0", &pcm[..pcm.len() - 300 * 32])
            .respond_with(
                ResponseTemplate::new(200)
                    .set_body_string("first")
                    .insert_header(DICTATION_HEADER, "a"),
            )
            .expect(1)
            .mount(&server)
            .await;
        live.push(&pcm);
        assert!(live.recv(&pcm).await.unwrap().is_some());
        account::end_hosted_session(&server.uri());
        let error = live.finalize(&pcm, None).await.err().unwrap();
        assert_eq!(error.code, Code::Unauthenticated);
    }

    #[tokio::test]
    async fn cancelling_a_pending_final_closes_the_pass_without_uploading_the_tail() {
        let (server, mut live) = opened_hold().await;
        let mut pcm = paused_speech();
        let started = std::sync::Arc::new(tokio::sync::Notify::new());
        let signal = started.clone();
        final_wav(&live, "0", &pcm[..pcm.len() - 300 * 32])
            .respond_with(move |_: &wiremock::Request| {
                signal.notify_one();
                ResponseTemplate::new(200).set_delay(Duration::from_secs(10))
            })
            .expect(1)
            .mount(&server)
            .await;
        let ended = std::sync::Arc::new(tokio::sync::Notify::new());
        let signal = ended.clone();
        Mock::given(header("x-koel-live", "end"))
            .respond_with(move |_: &wiremock::Request| {
                signal.notify_one();
                ResponseTemplate::new(204)
            })
            .expect(1)
            .mount(&server)
            .await;
        live.push(&pcm);
        tokio::time::timeout(Duration::from_secs(3), started.notified())
            .await
            .unwrap();
        pcm.extend(speech(0.8));
        live.push(&pcm);
        drop(live);
        tokio::time::timeout(Duration::from_secs(3), ended.notified())
            .await
            .unwrap();
        assert_eq!(server.received_requests().await.unwrap().len(), 4);
    }
}
