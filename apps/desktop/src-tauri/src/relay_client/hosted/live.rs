//! One hold on Koelony Cloud. Its audio goes out over one WebSocket while the person speaks, and the
//! service answers with drafts and with the final words of each chunk. A chunk without final words
//! goes out as an ordinary request under the same name, so it is counted once whichever way it
//! arrives. Android's `LiveStream` does the same.
use super::*;
use crate::relay_client::join_transcript_chunks;
use crate::relay_wav::{MAX_PCM_BYTES, SAMPLE_RATE, WAV_HEADER_BYTES};
use crate::stt::silence::{window_level_db, SpeechProfile, VoiceActivity};
use crate::timing::UploadProbe;
use std::collections::{BTreeMap, VecDeque};
use std::ops::Range;
use tokio::sync::mpsc;
use tokio::task::JoinSet;

mod phrase;
mod socket;
use phrase::{Phrase, Step, WINDOW};
use socket::{Event, Out, Reply};

/// Names a chunk of a hold as `hold.chunk`, with `.last` when nothing follows. A socket names
/// just the hold.
pub(super) const HOLD_HEADER: &str = "x-koel-hold";
const UNSUPPORTED: &str = "unsupported";

const BYTES_PER_MS: usize = SAMPLE_RATE as usize * 2 / 1000;
/// 200 ms at a time for the first second, so the first words come soon. Then 400 ms, the shortest
/// time between two drafts. Each message costs the service some work.
const QUICK_FRAME: usize = 200 * BYTES_PER_MS;
const QUICK_FRAMES: usize = 5;
/// The service ends a connection that is silent for 20 seconds.
const QUIET: usize = 8_000 * BYTES_PER_MS;
/// An ordinary request takes about as long as this, so waiting longer for the live answer to a
/// chunk gains nothing. A tenth of the chunk's length comes on top.
const FINAL_WAIT: Duration = Duration::from_secs(4);
const READY_WAIT: Duration = Duration::from_millis(1_500);

/// Names the ordinary requests of a hold.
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

type Text = Result<Option<String>, HostedError>;

/// A finished chunk that waits for its words.
struct Chunk {
    audio: Range<usize>,
    /// The final words and their receipt.
    heard: Option<(String, Option<String>)>,
    /// The service has no words for it.
    failed: bool,
    /// Its ordinary request failed too. The release tries once more.
    tried: bool,
}

pub(crate) struct Live {
    /// Exactly one owner. An ordinary request borrows the take, and dropping the hold aborts it.
    take: Option<Take>,
    /// At most one ordinary request, and whether it started after the release.
    upload: JoinSet<(Take, Text, bool)>,
    /// `None` once the connection is over.
    out: Option<socket::Sender>,
    events: socket::Events,
    /// The service takes the audio as it is spoken, so a finished chunk is no request of its own.
    streaming: bool,
    /// When to stop waiting for the first of `chunks`.
    deadline: Instant,

    phrase: Phrase,
    /// How much of the recording went out, or was passed over in a rest.
    sent: usize,
    frames: usize,
    /// Finished chunks without final words, in order. `next` is the number of the first.
    chunks: VecDeque<Chunk>,
    next: usize,
    settled: String,
    drafts: BTreeMap<usize, String>,
    released: bool,
    trace: Trace,
}

/// What the log says about a hold: times, counts and short codes.
struct Trace {
    started: Instant,
    ready_ms: Option<u128>,
    over_ms: Option<u128>,
    outcome: Option<String>,
    drafts_model_ms: Vec<u64>,
    finals: usize,
    fallbacks: usize,
}

impl Drop for Trace {
    fn drop(&mut self) {
        self.drafts_model_ms.sort_unstable();
        tracing::info!(
            target: "munia_lib::pipeline::hold",
            outcome = self.outcome.as_deref().unwrap_or("cancelled"),
            ready_ms = self.ready_ms,
            over_ms = self.over_ms,
            drafts = self.drafts_model_ms.len(),
            draft_model_ms = self.drafts_model_ms.get(self.drafts_model_ms.len() / 2),
            finals = self.finals,
            fallbacks = self.fallbacks,
            "Hold live text"
        );
    }
}

impl Live {
    pub(crate) fn start(take: Take) -> Self {
        let hold = uuid::Uuid::new_v4().to_string();
        let mut line = Take::in_session(take.client, take.token.clone(), take.ended.clone());
        line.vocabulary = take.vocabulary.clone();
        let link = socket::open(line, hold.clone());
        Self::over(take, hold, link)
    }

    fn over(mut take: Take, hold: String, (out, events): (socket::Sender, socket::Events)) -> Self {
        take.live_final = Some(Finals {
            hold,
            next: 0,
            last: None,
        });
        let now = Instant::now();
        Self {
            take: Some(take),
            upload: JoinSet::new(),
            out: Some(out),
            events,
            streaming: false,
            deadline: now,
            phrase: Phrase::default(),
            sent: 0,
            frames: 0,
            chunks: VecDeque::new(),
            next: 0,
            settled: String::new(),
            drafts: BTreeMap::new(),
            released: false,
            trace: Trace {
                started: now,
                ready_ms: None,
                over_ms: None,
                outcome: None,
                drafts_model_ms: Vec::new(),
                finals: 0,
                fallbacks: 0,
            },
        }
    }

    /// Sends what is new in the recording.
    pub(crate) fn push(&mut self, pcm: &[u8]) {
        loop {
            // One phrase settles at a time. Without live text each would be a request of its own.
            let settle = self.streaming && self.chunks.is_empty();
            match self.phrase.next(pcm, self.out.is_some(), settle) {
                Some(Step::Cut(chunk)) => self.cut(pcm, chunk),
                Some(Step::Speech(start)) => self.sent = start,
                None => break,
            }
        }
        if !self.phrase.resting {
            self.stream(pcm, self.phrase.seen);
        } else if self.phrase.seen - self.sent >= QUIET {
            self.sent = self.phrase.seen;
            self.say(Out::Say(socket::PING));
        }
    }

    fn stream(&mut self, pcm: &[u8], until: usize) {
        loop {
            let quick = self.frames < QUICK_FRAMES;
            let frame = if quick { QUICK_FRAME } else { 2 * QUICK_FRAME };
            if self.sent + frame > until {
                return;
            }
            self.send_until(pcm, self.sent + frame);
        }
    }

    fn send_until(&mut self, pcm: &[u8], until: usize) {
        if until > self.sent {
            self.say(Out::Audio(pcm[self.sent..until].to_vec()));
            self.sent = until;
            self.frames += 1;
        }
    }

    fn say(&mut self, item: Out) {
        // A closed channel has its reason among the events.
        let _ = self.out.as_ref().map(|out| out.send(item));
    }

    fn cut(&mut self, pcm: &[u8], audio: Range<usize>) {
        self.stream(pcm, audio.end);
        self.send_until(pcm, audio.end);
        self.say(Out::Say(socket::CUT));
        // Only a muted microphone is certain here. Otherwise the service decides: it has heard the
        // same audio, and a soft voice in a noisy place can fail any other check.
        let muted = levels(&pcm[audio.clone()]).all(|level| level <= -90.0);
        self.chunks.push_back(Chunk {
            audio,
            heard: muted.then(Default::default),
            failed: false,
            tried: false,
        });
        if self.chunks.len() == 1 {
            self.expect();
        }
    }

    fn expect(&mut self) {
        let Some(chunk) = self.chunks.front() else {
            return;
        };
        let audio = Duration::from_millis((chunk.audio.len() / BYTES_PER_MS) as u64);
        self.deadline = Instant::now()
            + if self.streaming {
                FINAL_WAIT + audio / 10
            } else {
                READY_WAIT
            };
    }

    /// Notes what the service said. True when there is something new to show.
    fn hear(&mut self, event: Option<Event>) -> bool {
        let reply = match event {
            Some(Event::Said(reply)) => reply,
            Some(Event::Over(why)) => {
                self.lose(why);
                return false;
            }
            None => {
                self.lose("lost".into());
                return false;
            }
        };
        let waiting = |chunk: usize| chunk.checked_sub(self.next);
        match reply {
            Reply::Ready => {
                self.streaming = true;
                self.trace.ready_ms = Some(self.trace.started.elapsed().as_millis());
                self.expect();
            }
            Reply::Draft {
                chunk,
                text,
                model_ms,
            } => {
                self.trace.drafts_model_ms.push(model_ms);
                if chunk >= self.next && !text.trim().is_empty() {
                    self.drafts.insert(chunk, text);
                    return true;
                }
            }
            Reply::Final {
                chunk,
                text,
                receipt,
            } => {
                if let Some(chunk) = waiting(chunk).and_then(|i| self.chunks.get_mut(i)) {
                    self.trace.finals += 1;
                    chunk.heard = Some((text, receipt));
                }
            }
            Reply::Failed { chunk } => {
                if let Some(chunk) = waiting(chunk).and_then(|i| self.chunks.get_mut(i)) {
                    chunk.failed = true;
                }
            }
            Reply::Done => self.lose("ok".into()),
            Reply::Error { error } => self.lose(socket::code(error)),
            Reply::Other => {}
        }
        false
    }

    /// The connection is over. Final words that arrived still count, and nothing more is cut
    /// before the release. There is no second connection: it would have to send the open chunk again.
    fn lose(&mut self, why: String) {
        let Some(out) = self.out.take() else {
            return;
        };
        let _ = out.send(Out::Leave);
        self.streaming = false;
        self.trace.over_ms = Some(self.trace.started.elapsed().as_millis());
        if why == UNSUPPORTED {
            // Then this is a recording like any other.
            if let Some(take) = &mut self.take {
                take.live_final = None;
            }
        }
        self.trace.outcome = Some(why);
    }

    /// Takes the final words that are here, in the order they were spoken, and sends the first
    /// chunk that will get none as an ordinary request. True when more words are settled.
    fn collect(&mut self, pcm: &[u8]) -> Result<bool, HostedError> {
        let mut more = false;
        while let Some(take) = &mut self.take {
            // Signing out ends the hold, whatever has arrived.
            take.ensure_current()?;
            let Some(chunk) = self.chunks.front_mut() else {
                break;
            };
            if let Some((text, receipt)) = chunk.heard.take() {
                take.note_speech(&text, receipt.as_deref());
                self.settle(&text);
                more = true;
            } else if (chunk.failed || self.out.is_none()) && (self.released || !chunk.tried) {
                self.request(pcm);
            } else {
                break;
            }
        }
        Ok(more)
    }

    fn settle(&mut self, text: &str) {
        self.chunks.pop_front();
        self.drafts.remove(&self.next);
        self.next += 1;
        self.settled =
            join_transcript_chunks(&[std::mem::take(&mut self.settled), text.to_owned()]);
        self.expect();
    }

    /// Sends the first chunk again, sample for sample.
    fn request(&mut self, pcm: &[u8]) {
        let (Some(chunk), Some(mut take)) = (self.chunks.front_mut(), self.take.take()) else {
            return;
        };
        chunk.tried = true;
        let audio = &pcm[chunk.audio.clone()];
        let speech = VoiceActivity::measure_with_profile(audio, SAMPLE_RATE, SpeechProfile::Relay);
        // After other words, the last one may be shorter than a complete utterance.
        if !speech.has_speech_with_profile(SpeechProfile::Relay)
            && (self.next == 0 || !short_ending(audio, &speech))
        {
            chunk.heard = Some(Default::default());
            self.take = Some(take);
            return;
        }
        if let Some(finals) = &mut take.live_final {
            let pieces = audio.len().div_ceil(MAX_PCM_BYTES);
            finals.next = self.next;
            finals.last =
                (self.released && self.chunks.len() == 1).then_some(self.next + pieces - 1);
        }
        self.trace.fallbacks += 1;
        let audio = audio.to_vec();
        let released = self.released;
        self.upload.spawn(async move {
            let text = take.transcribe(&audio, None).await;
            (take, text, released)
        });
    }

    /// Waits until there are more words to show. False when none can come before the next audio.
    /// It can be dropped while it waits.
    async fn news(&mut self, pcm: &[u8]) -> Result<bool, HostedError> {
        loop {
            if self.collect(pcm)? {
                return Ok(true);
            }
            // An ordinary request has its own time limit.
            let expecting = self.out.is_some() && !self.chunks.is_empty() && self.upload.is_empty();
            tokio::select! {
                biased;
                Some(done) = self.upload.join_next() => {
                    let (take, text, last_try) = done.map_err(|_| Code::HandlerFailed)?;
                    self.take = Some(take);
                    match text {
                        Ok(text) => {
                            self.settle(&text.unwrap_or_default());
                            return Ok(true);
                        }
                        Err(error) if last_try => return Err(error),
                        // The release tries again.
                        Err(_) => {}
                    }
                }
                event = self.events.recv(), if self.out.is_some() => {
                    if self.hear(event) {
                        return Ok(true);
                    }
                }
                _ = tokio::time::sleep_until(self.deadline), if expecting => {
                    self.lose("timeout".into());
                }
                else => return Ok(false),
            }
        }
    }

    /// The settled words, and the drafts of what follows them.
    pub(crate) async fn recv(
        &mut self,
        pcm: &[u8],
    ) -> Result<Option<(String, String)>, HostedError> {
        Ok(self.news(pcm).await?.then(|| {
            let drafts: Vec<_> = self.drafts.values().cloned().collect();
            (self.settled.clone(), join_transcript_chunks(&drafts))
        }))
    }

    /// Sends the rest of the recording and waits for the words that are still missing.
    pub(crate) async fn finalize(
        mut self,
        pcm: &[u8],
        probe: Option<&UploadProbe>,
    ) -> Result<(Take, Option<String>), HostedError> {
        let pcm = &pcm[..pcm.len() & !1];
        self.push(pcm);
        self.released = true;
        if !self.phrase.resting && self.phrase.start() < pcm.len() {
            self.cut(pcm, self.phrase.start()..pcm.len());
        }
        self.say(Out::Say(socket::END));
        let missing: usize = self.chunks.iter().map(|chunk| chunk.audio.len()).sum();
        let probe = probe.filter(|_| missing > 0);
        if let Some(probe) = probe {
            probe.mark_started(missing + WAV_HEADER_BYTES);
        }
        while !self.chunks.is_empty() && self.news(pcm).await? {}
        if let Some(probe) = probe {
            probe.mark_finished();
        }
        let take = self.take.take().ok_or(Code::HandlerFailed)?;
        take.ensure_current()?;
        self.lose("ok".into());
        Ok((take, (!self.settled.is_empty()).then_some(self.settled)))
    }
}

/// More than a click, in a recording that already has words.
fn short_ending(audio: &[u8], speech: &VoiceActivity) -> bool {
    let sound = (speech.noise_floor_db + 6.0).max(-60.0);
    levels(audio)
        .filter(|&level| level >= sound)
        .nth(2)
        .is_some()
}

fn levels(audio: &[u8]) -> impl Iterator<Item = f64> + '_ {
    let windows = audio.as_chunks::<WINDOW>().0;
    windows.iter().map(|window| window_level_db(window))
}

#[cfg(test)]
mod tests;
