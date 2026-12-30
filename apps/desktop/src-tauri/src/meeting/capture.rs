//! Meeting audio never goes through dictation's output mute or a file.
//! The caller owns this handle on its recording thread.
use super::Packet;
use std::sync::{
    atomic::{AtomicBool, Ordering},
    mpsc::SyncSender,
    Arc, Mutex,
};
#[cfg(any(target_os = "macos", target_os = "windows", test))]
use std::{sync::OnceLock, time::Instant};

#[cfg(any(target_os = "macos", target_os = "windows"))]
mod microphone;
#[cfg(any(target_os = "macos", target_os = "windows", test))]
mod pcm;
#[cfg(target_os = "macos")]
#[path = "capture/macos.rs"]
mod system;
#[cfg(target_os = "windows")]
#[path = "capture/windows.rs"]
mod system;
#[cfg(any(target_os = "macos", target_os = "windows"))]
mod worker;

#[cfg(target_os = "macos")]
pub(super) fn system_permission(request: bool) -> Result<(), &'static str> {
    extern "C" {
        fn munia_meeting_permission(request: bool) -> i32;
    }
    // SAFETY: synchronous value-only bridge, no pointers or callbacks.
    match unsafe { munia_meeting_permission(request) } {
        0 => Ok(()),
        1 => Err("unsupported"),
        _ => Err("access"),
    }
}

pub struct Capture {
    session: Arc<Session>,
    #[cfg(any(target_os = "macos", target_os = "windows"))]
    _system: system::Output,
    #[cfg(any(target_os = "macos", target_os = "windows"))]
    mic: Option<worker::Worker>,
}

impl Capture {
    /// A full queue has no space for Packet::Failed. Check this even on timeouts.
    pub fn failed(&self) -> bool {
        self.session.failed.load(Ordering::Acquire)
    }

    /// Close before checking the flag so a full queue at stop cannot hide
    /// a final write failure. The reader can now drain the remaining packets.
    pub fn stop(self) -> Result<(), String> {
        self.session.close();
        if self.failed() {
            Err("Meeting audio was interrupted.".into())
        } else {
            Ok(())
        }
    }
}

impl Drop for Capture {
    fn drop(&mut self) {
        // CoreAudio may keep a callback alive beyond stream teardown. Revoke
        // its sender *before* dropping either stream, outside the OS callbacks.
        self.session.close();
    }
}

#[cfg(not(any(target_os = "macos", target_os = "windows")))]
pub fn start(_mic: bool, _input_device: &str, _tx: SyncSender<Packet>) -> Result<Capture, String> {
    Err("Meeting audio capture requires macOS or Windows.".into())
}

#[cfg(any(target_os = "macos", target_os = "windows"))]
pub fn start(mic: bool, input_device: &str, tx: SyncSender<Packet>) -> Result<Capture, String> {
    if mic {
        microphone::check_permission()?;
    }
    let session = Arc::new(Session::new(tx));
    let mut capture = Capture {
        _system: system::start(session.clone())?,
        session,
        mic: None,
    };
    if mic {
        capture.mic = Some(microphone::start(
            capture.session.clone(),
            input_device.to_owned(),
        )?);
    }
    if capture.failed() {
        return Err("Meeting audio stopped during setup. Check your audio devices.".into());
    }
    // Device setup and permission prompts are outside the recorded timeline.
    capture.session.start.get_or_init(Instant::now);
    Ok(capture)
}

struct Session {
    tx: Mutex<Option<SyncSender<Packet>>>,
    failed: AtomicBool,
    #[cfg(any(target_os = "macos", target_os = "windows", test))]
    start: OnceLock<Instant>,
}

impl Session {
    fn close(&self) {
        self.tx.lock().unwrap_or_else(|e| e.into_inner()).take();
    }
}

#[cfg(any(target_os = "macos", target_os = "windows", test))]
impl Session {
    fn new(tx: SyncSender<Packet>) -> Self {
        Self {
            tx: Mutex::new(Some(tx)),
            failed: AtomicBool::new(false),
            start: OnceLock::new(),
        }
    }

    fn samples(&self, mic: bool, mut pcm: Vec<f32>, first: Instant) {
        let Some(&start) = self.start.get() else {
            return;
        };
        if first < start {
            // Each 16 kHz sample spans 62,500 ns. Discard setup audio even
            // when the device buffered it until after start returned.
            let skip = start
                .duration_since(first)
                .as_nanos()
                .div_ceil(62_500)
                .min(pcm.len() as u128);
            pcm.drain(..skip as usize);
        }
        if pcm.is_empty() {
            return;
        }
        let at_ms = first.saturating_duration_since(start).as_millis() as u64;
        self.send(Packet::Samples { mic, pcm, at_ms });
    }

    fn fail(&self) {
        self.send(Packet::Failed);
    }

    // The only shared lock covers one nonblocking send. Never wait for ASR
    // capacity on an audio callback or continue after losing part of a turn.
    fn send(&self, packet: Packet) {
        let mut slot = self.tx.lock().unwrap_or_else(|e| e.into_inner());
        if let Some(tx) = slot.as_ref() {
            let failure = matches!(packet, Packet::Failed);
            if tx.try_send(packet).is_err() || failure {
                self.failed.store(true, Ordering::Release);
                slot.take();
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::mpsc::{sync_channel, TryRecvError};
    use std::time::Duration;

    #[test]
    fn setup_audio_is_trimmed_even_when_delivered_after_start() {
        let (tx, rx) = sync_channel(1);
        let session = Session::new(tx);
        let first = Instant::now();
        session.samples(false, vec![1.0], first);
        session.start.set(first + Duration::from_millis(1)).unwrap();
        let mut data = vec![1.0; 16];
        data.push(0.25);
        session.samples(false, data, first);
        assert!(matches!(
            rx.try_recv(),
            Ok(Packet::Samples { at_ms: 0, pcm, .. }) if pcm == [0.25]
        ));
        assert!(!session.failed.load(Ordering::Acquire));
    }

    #[test]
    fn both_sources_share_an_origin_and_late_callbacks_cannot_send() {
        let (tx, rx) = sync_channel(2);
        let session = Session::new(tx);
        let start = *session.start.get_or_init(Instant::now);
        session.samples(true, vec![0.2], start + Duration::from_millis(35));
        session.samples(false, vec![0.3], start + Duration::from_millis(7));
        session.close();
        session.fail();
        session.samples(false, vec![0.1], start);
        assert!(matches!(
            rx.try_recv(),
            Ok(Packet::Samples {
                mic: true,
                at_ms: 35,
                ..
            })
        ));
        assert!(matches!(
            rx.try_recv(),
            Ok(Packet::Samples {
                mic: false,
                at_ms: 7,
                ..
            })
        ));
        assert!(matches!(rx.try_recv(), Err(TryRecvError::Disconnected)));
        assert!(!session.failed.load(Ordering::Acquire));
    }

    #[test]
    fn overflow_is_terminal_even_when_the_failure_packet_cannot_fit() {
        let (tx, rx) = sync_channel(1);
        let session = Session::new(tx);
        let start = *session.start.get_or_init(Instant::now);
        session.samples(false, vec![0.2], start);
        session.samples(true, vec![0.1], start);
        assert!(session.failed.load(Ordering::Acquire));
        assert!(matches!(
            rx.try_recv(),
            Ok(Packet::Samples { mic: false, .. })
        ));
        session.samples(true, vec![0.2], start);
        assert!(matches!(rx.try_recv(), Err(TryRecvError::Disconnected)));
    }

    #[test]
    fn a_device_error_wakes_the_reader_once() {
        let (tx, rx) = sync_channel(2);
        let session = Session::new(tx);
        session.fail();
        session.fail();
        assert!(session.failed.load(Ordering::Acquire));
        assert!(matches!(rx.try_recv(), Ok(Packet::Failed)));
        assert!(matches!(rx.try_recv(), Err(TryRecvError::Disconnected)));
    }

    #[cfg(not(any(target_os = "macos", target_os = "windows")))]
    #[test]
    fn unsupported_platform_never_opens_the_microphone() {
        let (tx, _rx) = sync_channel(1);
        assert!(start(true, "", tx).is_err());
    }
}
