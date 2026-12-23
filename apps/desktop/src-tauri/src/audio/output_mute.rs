//! "Mute other audio while recording" (Settings → General → Audio).
//!
//! While a recording runs, Munia silences the default sound output, and every output that
//! becomes the default meanwhile. Afterwards it puts back exactly what it changed, on exactly
//! those outputs. Sound the user muted stays muted.
//!
//! The rules are in [`state`], behind a small trait so they are tested with fake outputs.
//! [`macos`] and [`windows`] do the system calls. All of it runs on one thread of its own:
//! starting a recording only sends that thread a message, and a slow device cannot hold up the
//! microphone.
//!
//! Crash safety: before an output is changed, its previous state is written to `muted-by-munia`
//! in the app data folder. The file goes away once everything is restored, so the next start
//! repairs what a crash left behind.

use std::path::Path;
use std::sync::mpsc::{channel, Receiver, Sender};
use std::sync::OnceLock;
use std::time::Duration;

#[cfg(target_os = "macos")]
mod macos;
#[cfg(any(target_os = "macos", target_os = "windows", test))]
mod state;
#[cfg(test)]
mod tests;
#[cfg(target_os = "windows")]
mod windows;

#[cfg(target_os = "macos")]
use self::macos::SystemOutputs;
#[cfg(target_os = "windows")]
use self::windows::SystemOutputs;

/// How long the end of a recording waits for the sound to come back. The microphone closes after
/// that: closing it can switch a Bluetooth headset to another mode in the middle of the restore.
const RESTORE_WAIT: Duration = Duration::from_secs(1);
/// How long quitting waits for the same.
const QUIT_WAIT: Duration = Duration::from_secs(2);

enum Message {
    RecordingStarted,
    /// The sender is dropped once the outputs are restored.
    RecordingEnded(Sender<()>),
    /// The default output changed, or a device came or went.
    OutputsChanged,
    /// Restores everything and ends the thread, whatever is still recording.
    Quit(Sender<()>),
}

static WORKER: OnceLock<Sender<Message>> = OnceLock::new();

fn send(message: Message) {
    if let Some(worker) = WORKER.get() {
        let _ = worker.send(message);
    }
}

fn send_and_wait(message: impl FnOnce(Sender<()>) -> Message, limit: Duration) {
    let (done, wait) = channel();
    send(message(done));
    // Returns as soon as the worker drops `done`, and at once when there is no worker.
    let _ = wait.recv_timeout(limit);
}

/// Call once at startup with the app data folder. Repairs what a crash left muted.
/// `cannot_mute` is called when a recording uses an output Munia cannot silence.
#[cfg(any(target_os = "macos", target_os = "windows"))]
pub fn init(data_dir: &Path, cannot_mute: impl Fn() + Send + 'static) {
    let (sender, messages) = channel();
    if WORKER.set(sender.clone()).is_err() {
        return;
    }
    let store = state::FileStore::new(data_dir);
    let worker = std::thread::Builder::new().name("output-mute".into());
    let started = worker.spawn(move || match SystemOutputs::new() {
        Ok(outputs) => run(
            state::OutputMute::new(outputs, store),
            sender,
            messages,
            cannot_mute,
        ),
        Err(error) => tracing::warn!("Output mute: audio system unavailable ({error:?})"),
    });
    if let Err(error) = started {
        tracing::warn!("Output mute: could not start its thread: {error}");
    }
}

#[cfg(not(any(target_os = "macos", target_os = "windows")))]
pub fn init(_data_dir: &Path, _cannot_mute: impl Fn() + Send + 'static) {}

/// Call when the app quits: puts the sound back even if a recording is still running.
pub fn quit() {
    send_and_wait(Message::Quit, QUIT_WAIT);
}

#[cfg(any(target_os = "macos", target_os = "windows", test))]
fn run<O: state::Outputs, S: state::Store>(
    mut state: state::OutputMute<O, S>,
    sender: Sender<Message>,
    messages: Receiver<Message>,
    cannot_mute: impl Fn(),
) {
    state.load();
    let mut watching = false;
    let mut watch = |state: &mut state::OutputMute<O, S>| {
        if watching {
            return;
        }
        let sender = sender.clone();
        match state.watch(Box::new(move || {
            let _ = sender.send(Message::OutputsChanged);
        })) {
            Ok(()) => watching = true,
            Err(error) => tracing::warn!("Output mute: cannot follow device changes ({error:?})"),
        }
    };
    if state.has_changes() {
        // A crashed run left these. Watch too: an output may be disconnected now.
        watch(&mut state);
        state.outputs_changed();
    }
    for message in messages {
        let silent = match message {
            Message::RecordingStarted => {
                // Watch first, so a change right after the default was read is not missed.
                watch(&mut state);
                state.recording_started()
            }
            Message::RecordingEnded(_done) => {
                state.recording_ended();
                true
            }
            Message::OutputsChanged => state.outputs_changed(),
            Message::Quit(_done) => {
                state.quit();
                return;
            }
        };
        if !silent {
            cannot_mute();
        }
    }
}

/// Held by the audio capture thread for as long as the microphone records. Creating it asks for
/// silence without waiting; dropping it restores the sound, so every way a recording can end
/// (stop, cancel, error, pipeline reset) does.
pub struct RecordingMute {
    _private: (),
}

impl RecordingMute {
    pub fn begin() -> Self {
        send(Message::RecordingStarted);
        Self { _private: () }
    }
}

impl Drop for RecordingMute {
    fn drop(&mut self) {
        send_and_wait(Message::RecordingEnded, RESTORE_WAIT);
    }
}
