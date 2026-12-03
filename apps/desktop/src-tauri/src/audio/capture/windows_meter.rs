use super::*;
use crate::commands::permissions::{MicrophoneAccess, PermissionStatus::*};

#[tokio::test]
async fn ready_meter_stream_is_evidence_before_the_first_registry_entry() {
    let access = MicrophoneAccess::new();
    let (mut startup, waiter) = capture_startup_channel();
    let state = Mutex::new(CaptureState::Starting);
    startup
        .start_stream(|| Ok(()), &state, "Test input".into(), false, &access)
        .unwrap();
    assert_eq!(waiter.wait().await.unwrap().device_name, "Test input");
    assert_eq!(*state.lock().unwrap(), CaptureState::Recording);
    assert_eq!(access.status(NotDetermined), Granted);
    assert_eq!(access.status(Denied), Denied);
}

#[test]
fn failed_play_cannot_confirm_the_meter_or_grant_consent() {
    let access = MicrophoneAccess::new();
    let (mut startup, mut waiter) = capture_startup_channel();
    let state = Mutex::new(CaptureState::Starting);
    let result = startup.start_stream(
        || Err(cpal::PlayStreamError::DeviceNotAvailable),
        &state,
        "Test input".into(),
        false,
        &access,
    );
    assert!(result.is_err());
    assert_eq!(
        waiter.receiver.try_recv(),
        Err(oneshot::error::TryRecvError::Empty)
    );
    assert_eq!(*state.lock().unwrap(), CaptureState::Starting);
    assert_eq!(access.status(NotDetermined), NotDetermined);
}
