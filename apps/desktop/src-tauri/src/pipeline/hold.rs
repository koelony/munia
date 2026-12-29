//! Plan `desktop-hold-to-talk`. The listener never waits for audio or recognition.
//! A release belongs to a particular press, including while its microphone is opening.
use super::*;
use crate::hotkey::{listener::HoldEdge, HotkeyRole};
use crate::shortcut_gate::{ShortcutGate, ShortcutGateState};
use std::time::{Duration, Instant, SystemTime};
use tokio::sync::oneshot;

const THRESHOLD: Duration = Duration::from_millis(300);
type End = Option<Instant>;

#[derive(Default)]
pub(crate) struct Gestures(Mutex<Option<oneshot::Sender<End>>>);

impl Gestures {
    pub(crate) fn edge(&self, app: &tauri::AppHandle, slot: usize, edge: HoldEdge) {
        let mut pending = self.0.lock().unwrap_or_else(|e| e.into_inner());
        if let Some(sender) = pending.take() {
            let _ = sender.send((edge == HoldEdge::Up).then(Instant::now));
        }
        if let HoldEdge::Down { tap, keys } = edge {
            let (send, recv) = oneshot::channel();
            *pending = Some(send);
            let pipeline = app.state::<PipelineHandle>().inner().clone();
            let down = Instant::now();
            tauri::async_runtime::spawn(async move {
                if pipeline.gesture(slot, tap, keys, down, recv).await.is_err() {
                    tracing::warn!("Hold gesture failed");
                }
            });
        }
    }
}

#[derive(Clone)]
pub(super) struct HoldRun {
    pub(super) practice: bool,
    pub(super) down: Instant,
    target: TargetAppGuard,
}

pub(super) struct EarlyInput {
    pub(super) capture: Result<(AudioCaptureHandle, mpsc::Receiver<Vec<u8>>)>,
    pub(super) run: Option<HoldRun>,
    pub(super) config: storage::AppConfig,
}

#[derive(Debug, PartialEq)]
enum Gesture {
    Discard,
    Toggle(HotkeyRole),
    Hold,
}

fn resolve(tap: Option<HotkeyRole>, elapsed: Option<Duration>) -> Gesture {
    match elapsed {
        None => Gesture::Discard,
        Some(t) if t < THRESHOLD => tap.map_or(Gesture::Discard, Gesture::Toggle),
        Some(_) => Gesture::Hold,
    }
}

fn key_down(code: u16) -> bool {
    #[cfg(target_os = "macos")]
    {
        #[link(name = "CoreGraphics", kind = "framework")]
        extern "C" {
            fn CGEventSourceKeyState(state: i32, code: u16) -> bool;
        }
        // Combined session state includes external keyboards.
        unsafe { CGEventSourceKeyState(0, code) }
    }
    #[cfg(target_os = "windows")]
    {
        use windows_sys::Win32::UI::Input::KeyboardAndMouse::GetAsyncKeyState;
        unsafe { GetAsyncKeyState(i32::from(code)) < 0 }
    }
    #[cfg(not(any(target_os = "windows", target_os = "macos")))]
    {
        let _ = code;
        false
    }
}

impl PipelineHandle {
    pub(crate) fn is_hold(&self) -> bool {
        self.holding.load(Ordering::Acquire)
    }

    fn hold_gate(&self) -> ShortcutGate {
        self.app_handle.state::<ShortcutGateState>().get()
    }

    async fn gesture(
        &self,
        slot: usize,
        tap: Option<HotkeyRole>,
        keys: [Option<u16>; 3],
        down: Instant,
        mut end: oneshot::Receiver<End>,
    ) -> Result<()> {
        if self
            .app_handle
            .state::<crate::commands::ask::AskDictationState>()
            .is_busy()
        {
            return Ok(());
        }
        if crate::meeting::busy(&self.app_handle) {
            return Ok(());
        }
        let gate = self.hold_gate();
        if !gate.allows(HotkeyRole::Hold) {
            return Ok(());
        }
        let state = self.current_state();
        // Start buffering immediately even when the previous result is still
        // being inserted. Recheck ownership before starting the next pipeline.
        let finishing = self.is_hold()
            && matches!(
                state,
                PipelineState::Transcribing | PipelineState::Polishing | PipelineState::Outputting
            );
        if state != PipelineState::Idle && !finishing {
            // A shared key remains the stop key of its tap. Typing Shift + a
            // letter while a toggle is running must not stop it.
            if tap.is_some() && !self.is_hold() && self.current_state() == PipelineState::Recording
            {
                let id = self.active_stt_session_id.load(Ordering::Acquire);
                if let Ok(Some(_)) = end.await {
                    if self.active_stt_session_id.load(Ordering::Acquire) == id {
                        self.stop().await?;
                    }
                }
            }
            return Ok(());
        }
        let mut config = self.load_config().await;
        let capture = AudioCaptureHandle::start(AudioConfig {
            input_device: crate::audio::input_device_from_config(&config.input_device),
            ..AudioConfig::default()
        });
        let target = self
            .context_detector
            .snapshot_for_recording_enabled(false)
            .target_guard;
        let mut released = tokio::select! {
            biased;
            result = &mut end => Some(result.unwrap_or(None)),
            _ = tokio::time::sleep_until((down+THRESHOLD).into()) => None,
        };
        if gate != self.hold_gate() {
            return Ok(());
        }
        let elapsed = released
            .unwrap_or_else(|| Some(Instant::now()))
            .map(|at| at.saturating_duration_since(down));
        let (run, force_translate) = match resolve(tap, elapsed) {
            Gesture::Discard => return Ok(()),
            Gesture::Toggle(role) if gate.allows(role) => {
                (None, role == HotkeyRole::TranslateSelection)
            }
            Gesture::Toggle(_) => return Ok(()),
            Gesture::Hold => {
                config.polish_enabled = config.hotkeys.hold_shortcuts[slot].polish;
                config.streaming_insert_enabled = false;
                config.translate_enabled = false;
                let practice = matches!(gate, ShortcutGate::Only(_));
                if !practice && !self.context_detector.target_still_matches_now(&target) {
                    return Ok(());
                }
                (
                    Some(HoldRun {
                        practice,
                        down,
                        target,
                    }),
                    false,
                )
            }
        };
        let holding = run.is_some();
        // Only mute once this is a recording, never for ordinary capitals.
        let mute = config.mute_output_while_recording;
        let watched: Vec<_> = keys
            .into_iter()
            .flatten()
            .filter(|key| key_down(*key))
            .collect();
        // A slow provider must never collect speech after key-up. Stop the
        // audio independently while setup finishes draining this take.
        let mut cutoff = capture
            .as_ref()
            .ok()
            .map(|(handle, _)| handle.input_cutoff());
        if holding && released.is_some() {
            if let Some(close) = cutoff.take() {
                close();
            }
        }
        if finishing {
            let limit = down + Duration::from_secs(1);
            while self.current_state() != PipelineState::Idle {
                if !self.is_hold() || Instant::now() >= limit || self.hold_gate() != gate {
                    return Ok(());
                }
                tokio::select! {
                    result = &mut end, if released.is_none() => {
                        let Ok(Some(up)) = result else { return Ok(()) };
                        released = Some(Some(up));
                        if let Some(close) = cutoff.take() {
                            close();
                        }
                    }
                    _ = tokio::time::sleep(Duration::from_millis(10)) => {}
                }
            }
        }
        let start = self.start_input(
            PipelineStartOptions { force_translate },
            Some(EarlyInput {
                capture,
                run,
                config,
            }),
            mute,
        );
        if !holding {
            drop(cutoff);
            return start.await;
        }
        tokio::pin!(start);
        tokio::select! {
            result = &mut end, if released.is_none() => {
                released = Some(result.unwrap_or(None));
                if let Some(close) = cutoff.take() {
                    close();
                }
                start.await?;
            }
            result = &mut start => result?,
        };
        drop(cutoff);
        let id = self
            .stt_session
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .as_ref()
            .filter(|session| session.hold.as_ref().is_some_and(|run| run.down == down))
            .map(|session| session.id);
        let Some(id) = id else { return Ok(()) };
        if self.current_state() != PipelineState::Recording {
            return Ok(());
        }
        let mut last = SystemTime::now();
        let mut missing = false;
        let release = if let Some(done) = released {
            done
        } else {
            loop {
                tokio::select! {
                    biased;
                    result = &mut end => break result.unwrap_or(None),
                    _ = tokio::time::sleep(Duration::from_millis(150)) => {
                        if self.active_stt_session_id.load(Ordering::Acquire) != id || !self.is_hold() {return Ok(())}
                        let lost = watched.iter().any(|key| !key_down(*key));
                        if (lost && missing) || last.elapsed().map_or(true, |gap| gap > Duration::from_secs(3)) || self.hold_gate() != gate {
                            break None;
                        }
                        missing = lost;
                        last = SystemTime::now();
                    }
                }
            }
        };
        if self.active_stt_session_id.load(Ordering::Acquire) != id || !self.is_hold() {
            return Ok(());
        }
        if let Some(up) = release.filter(|_| self.hold_gate() == gate) {
            self.stop().await?;
            tracing::info!("Hold finished release_ms={}", up.elapsed().as_millis());
        } else {
            self.abort();
        }
        Ok(())
    }

    pub(super) async fn deliver_hold(
        &self,
        hold: &HoldRun,
        id: u64,
        text: &str,
        config: &storage::AppConfig,
        ctx: &RecordingContext,
    ) {
        if !should_finalize_stt_task(&self.abort_flag, &self.active_stt_session_id, id) {
            return;
        }
        if hold.practice {
            if matches!(self.hold_gate(), ShortcutGate::Only(roles) if roles.contains(&HotkeyRole::Hold))
            {
                let _ = self.app_handle.emit_to("main", "hold:result", text);
            }
            return;
        }
        let offer = crate::copy_pill::CopyPillRun::default();
        #[cfg(target_os = "windows")]
        let unchanged = output::windows_focus::recording_window_matches();
        #[cfg(not(target_os = "windows"))]
        let unchanged = true;
        if !unchanged
            || hold.target.is_empty()
            || !self.context_detector.target_still_matches_now(&hold.target)
        {
            self.hold_for_copy_pill(text, &offer, crate::copy_pill::HoldReason::NoTextField);
            return;
        }
        if let Err(error) = self
            .output_text(
                text,
                &ctx.profile.app_label,
                &hold.target,
                config,
                Some(&offer),
            )
            .await
        {
            let _ =
                crate::capsule_state::publish_error(&self.app_handle, output_user_error(&error));
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn boundary_belongs_to_hold_and_escape_never_toggles() {
        for tap in [
            None,
            Some(HotkeyRole::Dictation),
            Some(HotkeyRole::TranslateSelection),
        ] {
            assert_eq!(resolve(tap, None), Gesture::Discard);
            assert_eq!(
                resolve(tap, Some(Duration::from_millis(299))),
                tap.map_or(Gesture::Discard, Gesture::Toggle)
            );
            assert_eq!(resolve(tap, Some(THRESHOLD)), Gesture::Hold);
        }
    }
}
