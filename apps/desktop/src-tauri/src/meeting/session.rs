use super::{
    capture, changed,
    chunks::{self, Chunk, Track},
    inference::Engine,
    recording::WavRecorder,
    Line, Packet, Phase, State, CANCEL, RUN,
};
use std::sync::{
    atomic::{AtomicU8, Ordering},
    mpsc, Arc,
};
use std::time::{Duration, Instant};
use tauri::{AppHandle, Emitter, Manager};

const LIMIT: Duration = Duration::from_secs(2 * 3600);
const MAX_MERGE_GAP_MS: u64 = 10_000;
type Outcome = Result<(), &'static str>;

// Retain the original eight full-length chunks of headroom. Short replies
// share that space, with a five-second minimum to also bound the request count.
const QUEUED_SECONDS: usize = 200;
const MIN_JOB_SECONDS: usize = 5;
struct PendingAudio {
    budget: Arc<tokio::sync::Semaphore>,
    jobs: mpsc::SyncSender<(Chunk, tokio::sync::OwnedSemaphorePermit)>,
}

fn audio_queue() -> (PendingAudio, impl Iterator<Item = Chunk>) {
    let (jobs, rx) = mpsc::sync_channel(QUEUED_SECONDS / MIN_JOB_SECONDS);
    let budget = Arc::new(tokio::sync::Semaphore::new(QUEUED_SECONDS));
    // Release the reservation when the worker takes the chunk, or on disconnect.
    (
        PendingAudio { budget, jobs },
        rx.into_iter().map(|(chunk, _)| chunk),
    )
}

impl PendingAudio {
    // Never block capture. Only the final drain may wait for space.
    fn enqueue(&self, chunk: Chunk, drain: Option<&AtomicU8>) -> bool {
        let seconds = chunk.pcm.len().div_ceil(16_000).max(MIN_JOB_SECONDS);
        if seconds > QUEUED_SECONDS {
            return false;
        }
        let budget = self.budget.clone();
        let permit = match drain {
            Some(signal) => {
                cancellable(signal, budget.acquire_many_owned(seconds as u32)).and_then(Result::ok)
            }
            None => budget.try_acquire_many_owned(seconds as u32).ok(),
        };
        permit.is_some_and(|p| self.jobs.try_send((chunk, p)).is_ok())
    }
}

#[test]
fn queue_shares_the_same_audio_budget_between_short_and_long_turns() {
    let chunk = |seconds: usize| Chunk {
        mic: false,
        start_ms: 0,
        pcm: vec![0.; seconds * 16_000],
    };
    let (queue, mut work) = audio_queue();
    for _ in 0..7 {
        assert!(queue.enqueue(chunk(25), None));
    }
    for _ in 0..5 {
        assert!(queue.enqueue(chunk(1), None));
    }
    assert!(!queue.enqueue(chunk(1), None));
    assert_eq!(work.next().unwrap().pcm.len(), 25 * 16_000);
    assert!(queue.enqueue(chunk(25), None));
    assert!(!queue.enqueue(chunk(1), Some(&AtomicU8::new(CANCEL))));
    drop(work);
    assert_eq!(queue.budget.available_permits(), QUEUED_SECONDS);
    assert!(!queue.enqueue(chunk(1), None));
}

// A separate, high-contrast tray dot stays visible when the main window is hidden.
// Dropping the handle removes it as soon as both recording devices stop.
// Tauri creates the native status item on the main thread and retains it in
// its resource table. Never keep a second native owner on the capture worker:
// the last drop removes an NSStatusItem, even on early capture failure.
const STOP_ID: &str = "meeting-stop";
struct Indicator(AppHandle);
impl Drop for Indicator {
    fn drop(&mut self) {
        let app = self.0.clone();
        if self
            .0
            .run_on_main_thread(move || {
                drop(app.remove_tray_by_id(STOP_ID));
                tracing::info!("Meeting indicator removed");
            })
            .is_err()
        {
            tracing::warn!("Could not schedule meeting indicator removal");
        }
    }
}
fn indicator(app: &AppHandle) -> Result<Indicator, &'static str> {
    use tauri::tray::{MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent};
    let pixels = (0..32 * 32)
        .flat_map(|i: i32| {
            let r = (i % 32 - 16).pow(2) + (i / 32 - 16).pow(2);
            if r < 54 {
                [255, 255, 255, 255]
            } else if r < 225 {
                [220, 38, 50, 255]
            } else {
                [0, 0, 0, 0]
            }
        })
        .collect();
    TrayIconBuilder::with_id(STOP_ID)
        .icon(tauri::image::Image::new_owned(pixels, 32, 32))
        .tooltip("Munia • Stop meeting recording")
        .on_tray_icon_event(|tray, event| {
            if matches!(
                event,
                TrayIconEvent::Click {
                    button: MouseButton::Left,
                    button_state: MouseButtonState::Up,
                    ..
                }
            ) {
                let _ = super::control(tray.app_handle(), "stop");
            }
        })
        .build(app)
        .map(|_| Indicator(app.clone()))
        .map_err(|_| "capture")
}

pub(super) fn run(app: &AppHandle, mic: bool, signal: &AtomicU8) -> Outcome {
    #[cfg(target_os = "macos")]
    capture::system_permission(false)?;
    let engine = Engine::new(app).map_err(|reason| match reason.as_str() {
        super::inference::CLOUD_SETUP => "cloud",
        super::inference::REMOTE => "remote",
        super::inference::SPEECH_SETUP => "setup",
        _ => "speech",
    })?;
    if signal.load(Ordering::Acquire) != RUN {
        return Ok(());
    }
    let (tx, rx) = mpsc::sync_channel::<Packet>(512);
    let dot = indicator(app)?;
    tracing::info!("Meeting indicator ready, starting capture");
    let capture = capture::start(mic, &engine.input_device, tx).map_err(|_| "capture")?;
    tracing::info!(mic, "Meeting sources opened");
    tracing::info!("Meeting capture started");
    let start = Instant::now();
    let s = app.state::<State>();
    {
        let mut inner = s.lock();
        if signal.load(Ordering::Acquire) != RUN {
            return Ok(());
        }
        inner.started = Some(start);
        inner.view.phase = Phase::Recording;
    }
    changed(app);
    let (jobs, work) = audio_queue();
    let (failure, failed) = mpsc::channel();
    let outcome = std::thread::scope(|scope| {
        let worker = scope.spawn(move || {
            let result = transcribe(
                &app.state::<State>(),
                || changed(app),
                &engine,
                signal,
                work,
            );
            if let Err(error) = result {
                let _ = failure.send(error);
            }
            result
        });
        let mut peaks = [0u8; 2];
        let mut packets = [0u64; 2];
        let mut audible = [false; 2];
        let mut meter = Instant::now();
        let mut tracks = [Track::new(false), Track::new(true)];
        let temp_dir = app
            .path()
            .temp_dir()
            .unwrap_or_else(|_| std::env::temp_dir());
        let mut recorder = match WavRecorder::create(&temp_dir, mic) {
            Ok(rec) => Some(rec),
            Err(err) => {
                tracing::warn!("Could not open temporary meeting recording: {err}");
                None
            }
        };
        let mut outcome = Ok(());
        let mut full = false;
        while signal.load(Ordering::Acquire) == RUN {
            if start.elapsed() >= LIMIT {
                outcome = Err("limit");
                break;
            }
            if capture.failed() {
                outcome = Err("capture");
                break;
            }
            if let Ok(error) = failed.try_recv() {
                outcome = Err(error);
                break;
            }
            // Send only levels between snapshots. Timeouts must decay to silence too.
            if meter.elapsed() >= Duration::from_millis(120) {
                let levels = std::mem::take(&mut peaks);
                s.lock().view.levels = levels;
                let _ = app.emit_to("main", "meeting-levels", levels);
                meter = Instant::now();
            }
            match rx.recv_timeout(Duration::from_millis(50)) {
                Ok(p) => {
                    if let Packet::Samples { mic, pcm, at_ms } = &p {
                        let index = usize::from(*mic);
                        packets[index] += 1;
                        peaks[index] = peaks[index].max(level(pcm));
                        audible[index] |= peaks[index] > 0;
                        if let Some(rec) = recorder.as_mut() {
                            rec.push(*mic, *at_ms, pcm);
                        }
                    }
                    if !chunks::accept(&mut tracks, p, &mut |chunk| {
                        full |= !jobs.enqueue(chunk, None)
                    }) {
                        outcome = Err("capture");
                        break;
                    }
                    if full {
                        outcome = Err("backlog");
                        break;
                    }
                }
                Err(mpsc::RecvTimeoutError::Disconnected) => {
                    outcome = Err("capture");
                    break;
                }
                Err(mpsc::RecvTimeoutError::Timeout) => {}
            }
        }
        if capture.stop().is_err() && outcome.is_ok() {
            outcome = Err("capture");
        }
        tracing::info!(
            system_packets = packets[0],
            mic_packets = packets[1],
            system_signal = audible[0],
            mic_signal = audible[1],
            "Meeting capture ended"
        );
        drop(dot);
        {
            let mut inner = s.lock();
            inner.view.elapsed_ms = start.elapsed().as_millis() as u64;
            inner.started = None;
            inner.view.phase = Phase::Processing;
        }
        changed(app);
        if signal.load(Ordering::Acquire) != CANCEL && !full {
            let mut send = |chunk| {
                if signal.load(Ordering::Acquire) != CANCEL {
                    let _ = jobs.enqueue(chunk, Some(signal));
                }
            };
            for packet in rx.try_iter() {
                if let Packet::Samples { mic, pcm, at_ms } = &packet {
                    if let Some(rec) = recorder.as_mut() {
                        rec.push(*mic, *at_ms, pcm);
                    }
                }
                if !chunks::accept(&mut tracks, packet, &mut send) {
                    outcome = Err("capture");
                }
            }
            for track in &mut tracks {
                track.finish(&mut send);
            }
        }
        let finished_recording = recorder.and_then(WavRecorder::finish);
        if signal.load(Ordering::Acquire) != CANCEL {
            if let Some(rec) = finished_recording {
                s.lock().recording = Some(Arc::new(rec));
            }
        }
        drop(jobs);
        worker.join().map_err(|_| "interrupted")??;
        outcome
    });
    outcome
}

// Peak RMS across each meter interval, scaled from -60 dBFS to full scale.
fn level(pcm: &[f32]) -> u8 {
    let power = pcm.iter().map(|s| s * s).sum::<f32>() / pcm.len().max(1) as f32;
    ((10.0 * power.log10() + 60.0) * (100.0 / 60.0)).clamp(0.0, 100.0) as u8
}

#[test]
fn meters_distinguish_silence_and_quiet_input() {
    assert_eq!(level(&[]), 0);
    assert_eq!(level(&[0.0; 160]), 0);
    assert!(level(&[0.01; 160]) > 0);
    assert_eq!(level(&[1.0; 160]), 100);
}

fn stamp(ms: u64) -> String {
    let sec = ms / 1000;
    format!("{:02}:{:02}:{:02}", sec / 3600, sec / 60 % 60, sec % 60)
}
// Keep the original transcript intact. Suppress only adjacent, verbatim
// multi-character Han loops in the summary input and generated minutes.
fn clean_loops(text: &str) -> String {
    let chars: Vec<_> = text.chars().collect();
    let mut output = String::with_capacity(text.len());
    let mut rest = chars.as_slice();
    while let Some(&first) = rest.first() {
        if ('\u{3400}'..='\u{9fff}').contains(&first) {
            for n in 2..=12.min(rest.len() / 3) {
                let phrase = &rest[..n];
                if phrase
                    .iter()
                    .any(|c| !('\u{3400}'..='\u{9fff}').contains(c))
                {
                    break;
                }
                if phrase.iter().all(|c| *c == first) {
                    continue;
                }
                if rest[n..].starts_with(phrase) && rest[2 * n..].starts_with(phrase) {
                    while rest[n..].starts_with(phrase) {
                        rest = &rest[n..];
                    }
                    break;
                }
            }
        }
        output.push(first);
        rest = &rest[1..];
    }
    output
}

#[test]
fn summarize_repeated_phrases_once_without_changing_emphasis_or_numbers() {
    assert_eq!(
        clean_loops("團隊團隊團隊開會，討論討論，哈哈哈 333。"),
        "團隊開會，討論討論，哈哈哈 333。"
    );
    assert_eq!(clean_loops("計劃計劃計劃計劃"), "計劃");
}

fn space_between_turns(left: char, right: char) -> bool {
    let cjk = |c: char| {
        crate::stt::chinese_script::is_han(c)
            || matches!(c as u32, 0x3000..=0x30ff | 0xac00..=0xd7af | 0xff00..=0xffef)
    };
    !(cjk(left) && cjk(right))
        && !"([{“‘「『（【《".contains(left)
        && !".,!?;:%)]}”’。，、！？；：％」』）】》…".contains(right)
}

pub(super) fn merge_consecutive_turns(lines: &mut Vec<Line>) {
    let mut merged: Vec<Line> = Vec::with_capacity(lines.len());
    let mut last_spoken: Option<usize> = None;
    for mut line in std::mem::take(lines) {
        if line.echo {
            merged.push(line);
            continue;
        }
        let part = line.text.trim();
        if part.is_empty() {
            continue;
        }
        if part.len() != line.text.len() {
            line.text = part.to_owned();
        }
        let can_merge = last_spoken.is_some_and(|idx| {
            let prev = &merged[idx];
            let within_gap = line.start_ms.saturating_sub(prev.end_ms) <= MAX_MERGE_GAP_MS;
            let same_speaker = if prev.mic {
                match (prev.speaker, line.speaker) {
                    (Some(a), Some(b)) => a == b,
                    _ => true,
                }
            } else {
                prev.speaker.is_some_and(|id| id > 0) && line.speaker == prev.speaker
            };
            line.mic == prev.mic && within_gap && same_speaker
        });
        if can_merge {
            let prev = &mut merged[last_spoken.unwrap()];
            if let (Some(left), Some(right)) =
                (prev.text.chars().next_back(), line.text.chars().next())
            {
                if space_between_turns(left, right) {
                    prev.text.push(' ');
                }
            }
            prev.text.push_str(&line.text);
            prev.end_ms = prev.end_ms.max(line.end_ms);
            prev.speaker = prev.speaker.or(line.speaker);
        } else {
            last_spoken = Some(merged.len());
            merged.push(line);
        }
    }
    *lines = merged;
}

pub(super) fn transcript(lines: &[Line]) -> String {
    // Bound joined paragraphs so long monologues keep labelled breaks for
    // the summarizer. Leave unusually long individual turns intact.
    let mut turns = lines.iter().filter(|l| !l.echo).peekable();
    let mut paragraphs = Vec::new();
    while let Some(first) = turns.next() {
        let label = match (first.mic, first.speaker) {
            (true, Some(id)) => format!("Microphone {id}"),
            (true, None) => "Microphone".to_owned(),
            (false, Some(id)) => format!("Speaker {id}"),
            (false, None) => "System audio".to_owned(),
        };
        let mut end_ms = first.end_ms;
        let mut text = clean_loops(&first.text);
        while let Some(next) = turns.next_if(|line| {
            first.speaker.is_some_and(|id| id > 0)
                && line.speaker == first.speaker
                && line.mic == first.mic
                && text.len() + 1 + line.text.len() <= super::inference::JOINED_TURN_BYTES
        }) {
            // Clean each turn separately so repetition across turns survives.
            let part = clean_loops(&next.text);
            if let (Some(left), Some(right)) = (text.chars().next_back(), part.chars().next()) {
                if space_between_turns(left, right) {
                    text.push(' ');
                }
            }
            text.push_str(&part);
            end_ms = end_ms.max(next.end_ms);
        }
        paragraphs.push(format!(
            "[{} - {}] {label}: {text}",
            stamp(first.start_ms),
            stamp(end_ms)
        ));
    }
    paragraphs.join("\n")
}

fn cancellable<T>(signal: &AtomicU8, future: impl std::future::Future<Output = T>) -> Option<T> {
    tauri::async_runtime::block_on(async {
        tokio::select! {
            biased;
            _=async {while signal.load(Ordering::Acquire)!=CANCEL {tokio::time::sleep(Duration::from_millis(80)).await;}}=>None,
            result=future=>Some(result),
        }
    })
}

fn split_turn(mut chunk: Chunk, cuts: Vec<usize>) -> Vec<Chunk> {
    let mut turns = Vec::with_capacity(cuts.len() + 1);
    for at in cuts.into_iter().rev() {
        turns.push(Chunk {
            mic: chunk.mic,
            start_ms: chunk.start_ms + at as u64 / 16,
            pcm: chunk.pcm.split_off(at),
        });
    }
    turns.push(chunk);
    turns.reverse();
    turns
}

#[test]
fn cuts_keep_the_clock_and_every_sample() {
    let samples: Vec<_> = (0..48000).map(|i| i as f32).collect();
    let turns = split_turn(
        Chunk {
            mic: true,
            start_ms: 300,
            pcm: samples.clone(),
        },
        vec![16000, 32000],
    );
    assert_eq!(
        turns.iter().map(|c| c.start_ms).collect::<Vec<_>>(),
        [300, 1300, 2300]
    );
    assert!(turns.iter().all(|t| t.mic));
    assert_eq!(
        turns.into_iter().flat_map(|t| t.pcm).collect::<Vec<_>>(),
        samples
    );
}

pub(super) fn transcribe(
    state: &State,
    notify: impl Fn(),
    engine: &Engine,
    signal: &AtomicU8,
    work: impl IntoIterator<Item = Chunk>,
) -> Outcome {
    let mut chars = 0;
    let mut speakers = super::speakers::Speakers::from_env();
    for chunk in work {
        if signal.load(Ordering::Acquire) == CANCEL {
            return Ok(());
        }
        let cuts = if chunk.mic {
            // Single-speaker mic default: never split the local user's microphone track.
            Vec::new()
        } else {
            speakers
                .as_mut()
                .map(|model| model.split(&chunk.pcm))
                .unwrap_or_default()
        };
        for Chunk { mic, pcm, start_ms } in split_turn(chunk, cuts) {
            if signal.load(Ordering::Acquire) == CANCEL {
                return Ok(());
            }
            let end_ms = start_ms + pcm.len() as u64 / 16;
            let vector = if mic {
                None
            } else {
                speakers.as_mut().and_then(|s| s.embed(&pcm))
            };
            let Some(result) = cancellable(signal, engine.transcribe(pcm)) else {
                return Ok(());
            };
            let text = result.map_err(|e| {
                if e == super::inference::CLOUD_SETUP {
                    "cloud"
                } else {
                    "speech"
                }
            })?;
            let text = text.trim();
            tracing::info!(
                mic,
                duration_ms = end_ms - start_ms,
                recognized = !text.is_empty(),
                "Meeting segment processed"
            );
            if text.is_empty() {
                continue;
            }
            chars += text.len();
            if chars > 1_000_000 {
                return Err("limit");
            }
            let mut inner = state.lock();
            if signal.load(Ordering::Acquire) == CANCEL {
                return Ok(());
            }
            let embedding = vector.clone();
            let speaker = if mic {
                Some(1)
            } else {
                vector.and_then(|v| speakers.as_mut()?.assign(v, false))
            };
            let idx = super::echo::insert(
                &mut inner.view.lines,
                Line {
                    echo: false,
                    speaker,
                    mic,
                    start_ms,
                    end_ms,
                    text: text.into(),
                },
            );
            inner.embeddings.insert(idx, embedding);
            drop(inner);
            notify();
        }
    }
    if signal.load(Ordering::Acquire) == CANCEL {
        return Ok(());
    }
    let (mut lines, embeddings) = {
        let mut inner = state.lock();
        (
            inner.view.lines.clone(),
            std::mem::take(&mut inner.embeddings),
        )
    };
    super::echo::finish(&mut lines);
    super::speakers::recluster_system_turns(&mut lines, &embeddings);
    let text = transcript(&lines);
    merge_consecutive_turns(&mut lines);
    {
        let mut inner = state.lock();
        if signal.load(Ordering::Acquire) == CANCEL {
            return Ok(());
        }
        inner.view.lines = lines;
    }
    notify();
    if text.is_empty() {
        return Err("empty");
    }
    let Some(result) = cancellable(signal, engine.minutes(&text)) else {
        return Ok(());
    };
    let notes = result.map_err(|_| "summary")?;
    if notes.trim().is_empty() {
        return Err("summary");
    }
    let mut inner = state.lock();
    if signal.load(Ordering::Acquire) != CANCEL {
        inner.view.minutes = clean_loops(&notes);
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn cancellation_prevents_starting_a_new_provider_request() {
        let signal = AtomicU8::new(CANCEL);
        let result = cancellable(&signal, async { panic!("cancelled request ran") });
        assert!(result.is_none());
    }

    #[test]
    fn minutes_group_numbered_voices_after_echo_filtering() {
        let turn = |mic, speaker, start_ms, text: &str| Line {
            mic,
            speaker,
            start_ms,
            end_ms: start_ms + 1000,
            text: text.into(),
            echo: false,
        };
        let lines = [
            turn(false, Some(1), 1100, "聽日"),
            Line {
                echo: true,
                ..turn(true, Some(1), 1300, "echo")
            },
            turn(false, Some(1), 2200, "試下試下試下"),
            turn(false, Some(1), 3400, "the"),
            turn(false, Some(1), 4500, "new model"),
            turn(false, Some(1), 5600, "。"),
            turn(true, Some(1), 6700, "Yes"),
            turn(true, Some(1), 7800, "please."),
            turn(true, None, 8900, "One"),
            turn(true, None, 10_000, "Two"),
            turn(true, Some(1), 11_000, "Three"),
            turn(true, Some(2), 12_000, "Four"),
        ];
        assert_eq!(
            transcript(&lines),
            "[00:00:01 - 00:00:06] Speaker 1: 聽日試下 the new model。\n\
             [00:00:06 - 00:00:08] Microphone 1: Yes please.\n\
             [00:00:08 - 00:00:09] Microphone: One\n\
             [00:00:10 - 00:00:11] Microphone: Two\n\
             [00:00:11 - 00:00:12] Microphone 1: Three\n\
             [00:00:12 - 00:00:13] Microphone 2: Four"
        );
        assert_eq!(lines[2].text, "試下試下試下");
        assert_eq!(lines[0].end_ms, 2100);
    }

    #[test]
    fn finish_merges_consecutive_same_speaker_turns_and_preserves_echoes() {
        let turn = |mic, speaker, start_ms, text: &str| Line {
            mic,
            speaker,
            start_ms,
            end_ms: start_ms + 1000,
            text: text.into(),
            echo: false,
        };
        let mut lines = vec![
            turn(false, Some(1), 1100, "聽日 "),
            Line {
                echo: true,
                ..turn(true, Some(1), 1300, "echo")
            },
            turn(false, Some(1), 2200, " 試下"),
            turn(false, Some(1), 3400, "the"),
            turn(false, Some(1), 4500, "new model"),
            turn(false, Some(1), 5600, "。"),
            // Gap > 10,000 ms (6600 -> 17_000 = 10_400 ms) starts a new row for Speaker 1.
            turn(false, Some(1), 17_000, "Later."),
            // Unlabeled system turns must stay separate.
            turn(false, None, 18_500, "Sys A"),
            turn(false, None, 20_000, "Sys B"),
            // Consecutive mic turns merge even when speaker is None (within 10s gap).
            turn(true, Some(1), 21_500, "Yes"),
            turn(true, None, 22_800, "please."),
            turn(true, None, 24_000, "One"),
            turn(true, Some(1), 25_200, "Two"),
            // Distinct mic speaker ID stays separate.
            turn(true, Some(2), 26_500, "Four"),
            // Mic turn after > 10,000 ms gap stays separate.
            turn(true, Some(2), 38_000, "After pause."),
        ];
        merge_consecutive_turns(&mut lines);
        assert_eq!(lines.len(), 8);
        assert_eq!(lines[0].start_ms, 1100);
        assert_eq!(lines[0].end_ms, 6600);
        assert_eq!(lines[0].text, "聽日試下 the new model。");
        assert!(!lines[0].echo);
        assert!(lines[1].echo);
        assert_eq!(lines[1].text, "echo");
        assert_eq!(lines[2].start_ms, 17_000);
        assert_eq!(lines[2].text, "Later.");
        assert_eq!(lines[3].text, "Sys A");
        assert_eq!(lines[4].text, "Sys B");
        assert_eq!(lines[5].start_ms, 21_500);
        assert_eq!(lines[5].end_ms, 26_200);
        assert_eq!(lines[5].speaker, Some(1));
        assert_eq!(lines[5].text, "Yes please. One Two");
        assert_eq!(lines[6].speaker, Some(2));
        assert_eq!(lines[6].text, "Four");
        assert_eq!(lines[7].start_ms, 38_000);
        assert_eq!(lines[7].text, "After pause.");
    }

    #[test]
    fn finish_recluster_then_merge_converges_split_speakers_into_single_turn() {
        let mut lines = vec![
            Line {
                echo: false,
                speaker: Some(1),
                mic: false,
                start_ms: 1000,
                end_ms: 3000,
                text: "今日講下".into(),
            },
            Line {
                echo: false,
                speaker: Some(3),
                mic: false,
                start_ms: 3500,
                end_ms: 5500,
                text: "會議記錄功能。".into(),
            },
            Line {
                echo: false,
                speaker: Some(2),
                mic: false,
                start_ms: 6000,
                end_ms: 8000,
                text: "好呀。".into(),
            },
        ];
        // Speaker 1 and 3 are close (cos > 0.42), Speaker 2 is orthogonal.
        let embeddings = vec![
            Some(vec![0.9, 0.4359, 0.0]),
            Some(vec![0.95, 0.3122, 0.0]),
            Some(vec![0.0, 0.0, 1.0]),
        ];
        super::super::speakers::recluster_system_turns(&mut lines, &embeddings);
        merge_consecutive_turns(&mut lines);
        assert_eq!(lines.len(), 2);
        assert_eq!(lines[0].speaker, Some(1));
        assert_eq!(lines[0].text, "今日講下會議記錄功能。");
        assert_eq!(lines[1].speaker, Some(2));
        assert_eq!(lines[1].text, "好呀。");
    }

    #[test]
    fn overlapping_sources_are_distinct_even_after_one_hour() {
        let lines = [
            Line {
                echo: false,
                speaker: None,
                mic: false,
                start_ms: 3601000,
                end_ms: 3603000,
                text: "Ready?".into(),
            },
            Line {
                echo: false,
                speaker: None,
                mic: true,
                start_ms: 3602000,
                end_ms: 3604000,
                text: "好".into(),
            },
        ];
        assert_eq!(
            transcript(&lines),
            "[01:00:01 - 01:00:03] System audio: Ready?\n[01:00:02 - 01:00:04] Microphone: 好"
        );
    }
}
