//! The current capsule presentation. WebKit can recreate the page while a native run continues.
use crate::{copy_pill::CopyOffer, pipeline::PipelineState};
use serde::Serialize;
use serde_json::Value;
use std::{
    sync::Mutex,
    time::{Duration, Instant},
};
use tauri::{AppHandle, Emitter, Manager, WebviewWindow};

#[derive(Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Snapshot {
    revision: u64,
    #[serde(skip)]
    run_generation: u64,
    state: PipelineState,
    voice_mode: Option<crate::voice_intent::VoiceMode>,
    review_revision: u64,
    review: Option<CopyOffer>,
    error_revision: u64,
    error: Option<Value>,
    #[serde(skip)]
    error_until: Option<Instant>,
}

impl Default for Snapshot {
    fn default() -> Self {
        Self {
            revision: 0,
            run_generation: 0,
            state: PipelineState::Idle,
            voice_mode: None,
            review_revision: 0,
            review: None,
            error_revision: 0,
            error: None,
            error_until: None,
        }
    }
}

impl Snapshot {
    fn clear_error(&mut self) {
        self.error = None;
        self.error_until = None;
        self.error_revision = self.revision;
    }

    fn set_state(&mut self, state: PipelineState) {
        if self.state != state
            && matches!(
                state,
                PipelineState::Preparing | PipelineState::AskRecording
            )
        {
            self.run_generation += 1;
        }
        tracing::info!(target: crate::capsule_diagnostics::LOG_TARGET,
            at_ms = crate::capsule_diagnostics::elapsed_ms(),
            revision = self.revision,
            run = self.run_generation,
            ?state,
            "Capsule run state"
        );
        self.state = state;
        if state == PipelineState::Idle {
            self.voice_mode = None;
        }
        if matches!(
            state,
            PipelineState::Preparing | PipelineState::Recording | PipelineState::AskRecording
        ) {
            self.clear_error();
        }
    }

    fn since(&mut self, known: Option<u64>, now: Instant) -> Option<Self> {
        if self.error_until.is_some_and(|expiry| now >= expiry) {
            self.revision += 1;
            self.clear_error();
        }
        (known != Some(self.revision)).then(|| self.clone())
    }
}

#[derive(Default)]
pub(crate) struct CapsuleState(Mutex<Snapshot>);

fn update(app: &AppHandle, change: impl FnOnce(&mut Snapshot)) {
    let state = app.state::<CapsuleState>();
    let next = {
        let mut s = state.0.lock().unwrap_or_else(|e| e.into_inner());
        s.revision += 1;
        if s.error_until.is_some_and(|expiry| Instant::now() >= expiry) {
            s.clear_error();
        }
        change(&mut s);
        s.clone()
    };
    let _ = app.emit_to("capsule", "capsule:snapshot", next);
}

pub(crate) fn publish_state(app: &AppHandle, state: PipelineState) -> tauri::Result<()> {
    update(app, |s| s.set_state(state));
    app.emit("pipeline:state", state)
}

pub(crate) fn publish_voice_mode(
    app: &AppHandle,
    mode: crate::voice_intent::VoiceMode,
) -> tauri::Result<()> {
    update(app, |s| s.voice_mode = Some(mode));
    app.emit("pipeline:voice_mode", mode)
}

/// What the capsule gets of an error, and how long it stays. An error that tells the user what to
/// do stays longer.
fn capsule_error(error: Value) -> (Value, Duration) {
    let Some(code) = error.get("code").and_then(Value::as_str) else {
        return (error, Duration::from_millis(2500));
    };
    // The capsule only needs the code, except from Koelony Cloud: its details say why, such as no
    // words left, and hold no text from the user.
    let details = error
        .get("details")
        .and_then(Value::as_str)
        .filter(|_| code == "hosted_inference");
    let has_advice = matches!(
        code,
        "speech_not_ready" | "ai_not_ready" | crate::audio::MICROPHONE_NOT_RESPONDING_CODE
    ) || details.is_some_and(|details| details.contains("quota_exhausted"));
    let value = match details {
        Some(details) => serde_json::json!({ "code": code, "details": details }),
        None => serde_json::json!({ "code": code }),
    };
    (
        value,
        Duration::from_millis(if has_advice { 6000 } else { 2500 }),
    )
}

pub(crate) fn publish_error(app: &AppHandle, error: impl Serialize + Clone) -> tauri::Result<()> {
    let (value, shown_for) = capsule_error(serde_json::to_value(&error)?);
    update(app, |s| {
        s.error_until = Some(Instant::now() + shown_for);
        s.error = Some(value);
        s.error_revision = s.revision;
    });
    app.emit("pipeline:error", error)
}

pub(crate) fn has_review(app: &AppHandle) -> bool {
    app.try_state::<CapsuleState>().is_some_and(|state| {
        state
            .0
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .review
            .is_some()
    })
}

pub(crate) fn publish_review(app: &AppHandle, offer: Option<CopyOffer>) -> tauri::Result<()> {
    update(app, |s| {
        s.review.clone_from(&offer);
        s.review_revision = s.revision;
        tracing::info!(target: crate::capsule_diagnostics::LOG_TARGET,
            at_ms = crate::capsule_diagnostics::elapsed_ms(),
            revision = s.revision,
            run = s.run_generation,
            open = s.review.is_some(),
            "Capsule review"
        );
    });
    match offer {
        Some(offer) => app.emit_to("capsule", "translation:selection_preview", offer),
        None => app.emit(
            crate::copy_pill::COPY_OFFER_EVENT,
            Option::<CopyOffer>::None,
        ),
    }
}

pub(crate) fn clear_error(app: &AppHandle, expected: Option<u64>) {
    let state = app.state::<CapsuleState>();
    let next = {
        let mut s = state.0.lock().unwrap_or_else(|e| e.into_inner());
        if s.error.is_none() || expected.is_some_and(|id| id != s.error_revision) {
            return;
        }
        s.revision += 1;
        s.clear_error();
        s.clone()
    };
    let _ = app.emit_to("capsule", "capsule:snapshot", next);
}

#[tauri::command]
pub fn dismiss_snapshot_error(window: WebviewWindow, revision: u64) {
    if window.label() == "capsule" {
        clear_error(window.app_handle(), Some(revision));
    }
}

#[tauri::command]
pub fn get_capsule_snapshot(
    window: WebviewWindow,
    known: Option<u64>,
    page: Option<bool>,
) -> Option<Snapshot> {
    if window.label() != "capsule" {
        return None;
    }
    let state = window.state::<CapsuleState>();
    let mut snapshot = state.0.lock().unwrap_or_else(|e| e.into_inner());
    static LAST_ACK: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(u64::MAX);
    if let Some(reload) = page {
        tracing::info!(target: crate::capsule_diagnostics::LOG_TARGET,
            at_ms = crate::capsule_diagnostics::elapsed_ms(),
            reload,
            revision = snapshot.revision,
            "Capsule page ready"
        );
    }
    if let Some(ack) = known {
        if LAST_ACK.swap(ack, std::sync::atomic::Ordering::Relaxed) != ack {
            tracing::info!(target: crate::capsule_diagnostics::LOG_TARGET,
                at_ms = crate::capsule_diagnostics::elapsed_ms(),
                ack,
                "Capsule snapshot acknowledged"
            );
        }
    }
    snapshot.since(known, Instant::now())
}

#[tauri::command]
pub fn report_capsule_show_failure(window: WebviewWindow) {
    if window.label() == "capsule" {
        tracing::warn!(target: crate::capsule_diagnostics::LOG_TARGET, "Capsule show failed; retrying while requested");
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_capsule_learns_why_koelony_cloud_refused_and_nothing_else() {
        use serde_json::json;
        let quota = r#"{"code":"quota_exhausted","resetsAtMs":1}"#;
        for (error, shown, millis) in [
            (
                json!({"code":"hosted_inference","details":quota,"retry_count":0}),
                json!({"code":"hosted_inference","details":quota}),
                6000,
            ),
            (
                json!({"code":"hosted_inference","details":"{\"code\":\"network\"}"}),
                json!({"code":"hosted_inference","details":"{\"code\":\"network\"}"}),
                2500,
            ),
            (
                json!({"code":"ai_not_ready","details":"private"}),
                json!({"code":"ai_not_ready"}),
                6000,
            ),
            (
                json!(crate::audio::microphone_not_responding_error()),
                json!({"code":"microphone_not_responding"}),
                6000,
            ),
            (
                json!({"code":"other","details":quota}),
                json!({"code":"other"}),
                2500,
            ),
            (json!("plain"), json!("plain"), 2500),
        ] {
            assert_eq!(capsule_error(error), (shown, Duration::from_millis(millis)));
        }
    }

    #[test]
    fn reload_gets_current_run_and_expired_errors_advance_revision_once() {
        let now = Instant::now();
        let mut state = Snapshot {
            revision: 4,
            state: PipelineState::Recording,
            error_revision: 3,
            error: Some(Value::Null),
            error_until: Some(now),
            ..Default::default()
        };
        let restored = state.since(Some(4), now).unwrap();
        assert_eq!(restored.state, PipelineState::Recording);
        assert!(restored.error.is_none());
        assert_eq!(restored.revision, 5);
        assert!(state.since(Some(5), now).is_none());
        assert!(state.since(None, now).is_some());
    }
}
