//! One optional preview request at a time. Only an answer for a complete
//! phrase can remove audio from the final request. A failed preview loses nothing.
use super::*;
use crate::storage::{SpeechPreset, SpeechProviderKind};
use crate::stt::silence::{window_level_db, VoiceActivity};
use std::time::{Duration, Instant};

const BYTES_PER_MS: usize = 32;
const WINDOW: usize = 20 * BYTES_PER_MS;
const PAUSE: usize = 800 / 20;

pub(super) fn available(preset: &SpeechPreset) -> bool {
    match preset.kind {
        SpeechProviderKind::Builtin => true,
        SpeechProviderKind::OpenaiCompatible => url::Url::parse(&preset.base_url)
            .ok()
            .and_then(|url| {
                url.host().map(|host| match host {
                    url::Host::Ipv4(ip) => ip.is_loopback(),
                    url::Host::Ipv6(ip) => ip.is_loopback(),
                    url::Host::Domain(name) => name == "localhost",
                })
            })
            .unwrap_or(false),
        #[cfg(feature = "cloud-integration")]
        SpeechProviderKind::Relay => !preset.is_cloud_host(),
        _ => false,
    }
}

#[derive(Default)]
struct Phrase {
    pcm: Vec<u8>,
    levels: Vec<f64>,
    sent: usize,
    checked: usize,
}

impl Phrase {
    fn push(&mut self, audio: &[u8]) {
        self.pcm.extend_from_slice(audio);
        self.levels.extend(
            self.pcm[self.levels.len() * WINDOW..]
                .chunks_exact(WINDOW)
                .map(window_level_db),
        );
    }

    // Measure the floor on levels, never rescan all the samples on the capture thread.
    fn request(&self) -> Option<bool> {
        let n = self.levels.len();
        if n < 35 {
            return None;
        }
        let mut levels = self.levels[4..n - 4].to_vec();
        let rank = levels.len() / 10;
        let floor = *levels.select_nth_unstable_by(rank, f64::total_cmp).1;
        let threshold = (floor + 12.0).max(if cfg!(target_os = "windows") {
            -58.0
        } else {
            -45.0
        });
        let voiced = |from: usize| {
            self.levels[from.max(4)..n - 4]
                .iter()
                .filter(|&&db| db >= threshold)
                .count()
        };
        if n >= PAUSE && voiced(0) >= 15 {
            let quiet = (floor + 8.0).max(threshold.min(-38.0));
            let tail = &self.levels[n - PAUSE..];
            if tail[0] < quiet
                && tail.iter().filter(|&&db| db >= quiet).count() <= 2
                && tail[PAUSE - 5..].iter().all(|&db| db < quiet)
            {
                return Some(true);
            }
        }
        (n >= self.sent + 10 && voiced(self.sent) >= if self.sent == 0 { 15 } else { 10 })
            .then_some(false)
    }
}

struct Answer {
    text: String,
    language: Option<String>,
    qwen: bool,
}

struct Request {
    started: Instant,
    cut: Option<usize>,
    job: tokio::task::JoinHandle<Option<Answer>>,
}

impl Drop for Request {
    fn drop(&mut self) {
        self.job.abort();
    }
}

pub(super) struct Quick {
    preset: SpeechPreset,
    config: SttConfig,
    client: reqwest::Client,
    phrase: Phrase,
    settled: String,
    request: Option<Request>,
    next: Instant,
    failures: u8,
    total: usize,
    first: bool,
    language: Option<String>,
    qwen: bool,
}

fn join(left: &str, right: &str) -> String {
    let right = right.trim();
    let gap = if !left.is_empty()
        && !right.is_empty()
        && left.ends_with(|c: char| c.is_ascii())
        && right.starts_with(|c: char| c.is_ascii())
    {
        " "
    } else {
        ""
    };
    format!("{left}{gap}{right}")
}

impl Quick {
    pub(super) fn new(preset: &SpeechPreset, config: SttConfig, client: reqwest::Client) -> Self {
        Self {
            preset: preset.clone(),
            config,
            client,
            phrase: Phrase::default(),
            settled: String::new(),
            request: None,
            next: Instant::now(),
            failures: 0,
            total: 0,
            first: true,
            language: None,
            qwen: false,
        }
    }

    pub(super) async fn push(&mut self, audio: &[u8]) -> Option<(String, String)> {
        self.phrase.push(audio);
        self.total += audio.len();
        if self.request.as_ref().is_some_and(|r| r.job.is_finished()) {
            let mut request = self.request.take().unwrap();
            let answer = (&mut request.job).await.ok().flatten();
            let took = request.started.elapsed();
            self.next = request.started
                + (took * 2)
                    .max(Duration::from_millis(500))
                    .max(Duration::from_millis(
                        (self.phrase.pcm.len() / BYTES_PER_MS / 16) as u64,
                    ));
            let Some(answer) = answer else {
                self.failures += 1;
                self.next = Instant::now() + Duration::from_secs(2);
                return None;
            };
            self.failures = 0;
            if answer.text.trim().is_empty() {
                return None;
            }
            let draft = if let Some(cut) = request.cut {
                self.accept_phrase(cut, answer);
                String::new()
            } else {
                answer
                    .text
                    .trim_end_matches(['。', '，', '.', ','])
                    .to_owned()
            };
            return Some((self.settled.clone(), draft));
        }
        if self.request.as_ref().is_some_and(|r| r.cut.is_some())
            || self.failures >= 3
            || self.phrase.levels.len() < self.phrase.checked + 5
        {
            return None;
        }
        // Capture packets can straddle a 100 ms boundary.
        self.phrase.checked = self.phrase.levels.len();
        let Some(settle) = self.phrase.request() else {
            return None;
        };
        if !settle && (self.request.is_some() || Instant::now() < self.next) {
            return None;
        }
        // A slow draft must not hide the pause until speech resumes. Only
        // speculative jobs can be superseded, never a submitted phrase.
        self.request.take();
        self.phrase.sent = self.phrase.levels.len();
        let cut = settle.then(|| self.phrase.sent - 15); // keep 300 ms of quiet before the next word
        let pcm = self.phrase.pcm.clone();
        let preset = self.preset.clone();
        let config = self.config.clone();
        let client = self.client.clone();
        let started = Instant::now();
        let job = tokio::spawn(async move {
            let recognize = async {
                let mut worker = stt::provider_for_preset(&preset, Some(client)).ok()?;
                worker.connect(&config).await.ok()?;
                worker.send_audio(&pcm).await.ok()?;
                let text = worker.disconnect().await.ok()?.unwrap_or_default();
                Some(Answer {
                    text,
                    language: worker.detected_language(),
                    qwen: worker.answered_as_qwen3_asr(),
                })
            };
            tokio::time::timeout(Duration::from_secs(6), recognize)
                .await
                .ok()
                .flatten()
        });
        self.request = Some(Request { started, cut, job });
        None
    }

    fn accept_phrase(&mut self, cut: usize, answer: Answer) {
        self.settled = join(&self.settled, &answer.text);
        self.language = answer.language;
        self.qwen = answer.qwen;
        self.phrase.pcm.drain(..cut * WINDOW);
        self.phrase.levels.drain(..cut);
        self.phrase.sent = 0;
        self.phrase.checked = 0;
        tracing::info!(target: "munia_lib::pipeline::hold", "Hold phrase settled");
    }

    pub(super) fn first_update(&mut self) -> bool {
        std::mem::take(&mut self.first)
    }

    pub(super) async fn finish(
        &mut self,
        provider: &mut dyn stt::SttProvider,
        probe: &crate::timing::UploadProbe,
    ) -> Result<Option<String>, crate::error::AppError> {
        // A pause may have already sent the final phrase just before release.
        // Reuse its answer, including any new audio that arrived after the cut.
        if let Some(mut request) = self.request.take() {
            if let Some(cut) = request.cut {
                if let Ok(Ok(Some(answer))) =
                    tokio::time::timeout(Duration::from_millis(650), &mut request.job).await
                {
                    if !answer.text.trim().is_empty() {
                        self.accept_phrase(cut, answer);
                    }
                }
            }
        }
        let tail = &self.phrase.pcm;
        let text = if !self.settled.is_empty() && !VoiceActivity::measure(tail, 16000).has_speech()
        {
            None
        } else {
            provider.send_audio(tail).await?;
            provider.disconnect().await?
        };
        probe.note_audio(self.total, 16000);
        let result = join(&self.settled, text.as_deref().unwrap_or_default());
        Ok((!result.is_empty()).then_some(result))
    }

    pub(super) fn language(&self) -> Option<String> {
        self.language.clone()
    }
    pub(super) fn qwen(&self) -> bool {
        self.qwen
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_local_uploads_are_repeated() {
        for (url, expected) in [
            ("http://localhost:8000", true),
            ("http://127.0.0.1:8000/v1", true),
            ("https://localhost.example.org", false),
            ("https://speech.example.org", false),
        ] {
            assert_eq!(
                available(&SpeechPreset::server("test", "Test", url, "model")),
                expected
            );
        }
    }

    #[test]
    fn a_short_word_settles_after_800ms_but_a_click_does_not() {
        let mut phrase = Phrase::default();
        phrase.push(&[0; WINDOW * 15]);
        phrase.push(&stt::silence::pcm_tone(0.3, 0.5, 16000));
        assert_eq!(phrase.request(), Some(false));
        phrase.push(&vec![0; WINDOW * PAUSE]);
        assert_eq!(phrase.request(), Some(true));
        let mut click = Phrase::default();
        click.push(&[0; WINDOW * 15]);
        click.push(&stt::silence::pcm_tone(0.3, 0.08, 16000));
        click.push(&vec![0; WINDOW * PAUSE]);
        assert_ne!(click.request(), Some(true));
        let mut phrase = Phrase::default();
        phrase.push(&stt::silence::pcm_tone(0.3, 2.0, 16000));
        phrase.push(&vec![0; WINDOW * (PAUSE - 1)]);
        assert_ne!(phrase.request(), Some(true));
        phrase.push(&[0; WINDOW]);
        assert_eq!(phrase.request(), Some(true));
    }
}
