//! A recording must close its microphone, however it ends. Otherwise the microphone stays on (and
//! macOS shows its orange dot) until Munia quits, and every recording leaves another stream behind.
//!
//! The real capture code and the real `cpal` run here on the fake CoreAudio in `core_audio.rs`,
//! so no microphone is opened and macOS asks for no permission.
#![cfg(target_os = "macos")]

mod core_audio;

use core_audio::{CoreAudio, BUILT_IN_MIC, DESK_MIC};
use munia_lib::audio::{AudioCaptureHandle, AudioConfig};

fn config(microphone: Option<&str>) -> AudioConfig {
    AudioConfig {
        input_device: microphone.map(str::to_string),
        ..AudioConfig::default()
    }
}

fn record(microphone: Option<&str>) -> AudioCaptureHandle {
    let (mut recording, _audio) = AudioCaptureHandle::start(config(microphone)).unwrap();
    tauri::async_runtime::block_on(recording.wait_until_ready()).unwrap();
    recording
}

#[test]
fn every_recording_closes_its_microphone() {
    let core_audio = CoreAudio::lock();
    for microphone in [
        None,
        Some(BUILT_IN_MIC),
        Some(DESK_MIC),
        Some("Unplugged mic"),
    ] {
        for round in 0..3 {
            let mut stopped = record(microphone);
            assert_eq!(core_audio.running(), 1, "{microphone:?}");
            stopped.stop();
            core_audio.assert_all_closed(&format!("{microphone:?} stopped, round {round}"));

            drop(record(microphone));
            core_audio.assert_all_closed(&format!("{microphone:?} dropped, round {round}"));

            // Cancelled before the microphone was ready.
            let opened = core_audio.opened();
            let (mut cancelled, _audio) = AudioCaptureHandle::start(config(microphone)).unwrap();
            cancelled.stop();
            core_audio.wait_until_opened(opened + 1);
            core_audio.assert_all_closed(&format!("{microphone:?} cancelled, round {round}"));
        }
    }
}

#[test]
fn a_microphone_that_cannot_start_is_closed() {
    let core_audio = CoreAudio::lock();
    core_audio.refuse_to_start(true);
    for microphone in [None, Some(DESK_MIC)] {
        let (mut recording, _audio) = AudioCaptureHandle::start(config(microphone)).unwrap();
        tauri::async_runtime::block_on(recording.wait_until_ready()).unwrap_err();
        core_audio.assert_all_closed(&format!("{microphone:?}"));
    }
}

#[test]
fn a_microphone_unplugged_while_recording_is_closed() {
    let core_audio = CoreAudio::lock();
    let mut recording = record(Some(DESK_MIC));
    core_audio.unplug(DESK_MIC);
    assert_eq!(core_audio.running(), 0);
    recording.stop();
    core_audio.assert_all_closed("unplugged");
}
