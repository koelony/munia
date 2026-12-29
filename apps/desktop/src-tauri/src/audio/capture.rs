//! Microphone capture through `cpal`.
//!
//! `cpal` is a cross-platform audio library. On macOS it wraps CoreAudio, Apple's low-level audio
//! API. A few CoreAudio facts that matter here:
//!
//! - Every microphone (built-in, USB, Bluetooth, virtual devices such as Zoom's) is an
//!   "input device" with a human-readable name, for example "MacBook Pro Microphone". cpal lists
//!   them with `host.input_devices()` and reports the one chosen in System Settings → Sound →
//!   Input with `host.default_input_device()`.
//! - Opening an input stream on any device is what makes macOS ask for the Microphone permission
//!   (the text comes from `NSMicrophoneUsageDescription` in `Info.plist`). Listing devices does
//!   not trigger the prompt.
//! - CoreAudio lets several streams read the same device at once, so a level meter and a
//!   recording do not break each other; we still avoid running both to save CPU.
//! - cpal exposes no stable device id, so the user's choice is stored by name.

use anyhow::Result;
use cpal::traits::{DeviceTrait, HostTrait, StreamTrait};
use std::sync::{Arc, Mutex};
use tokio::sync::{mpsc, oneshot};

/// What the capture thread reports once the input stream is running.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CaptureReady {
    /// When the stream started delivering audio; used for recording deadlines.
    pub ready_at: crate::recording_deadline::CaptureReadyAt,
    /// Name of the device actually opened.
    pub device_name: String,
    /// The user picked a device that is not connected, so the system default was used.
    pub requested_device_missing: bool,
}

type CaptureStartupResult = std::result::Result<CaptureReady, String>;

struct CaptureStartupNotifier {
    sender: Option<oneshot::Sender<CaptureStartupResult>>,
}

struct CaptureStartupWaiter {
    receiver: oneshot::Receiver<CaptureStartupResult>,
}

fn capture_startup_channel() -> (CaptureStartupNotifier, CaptureStartupWaiter) {
    let (sender, receiver) = oneshot::channel();
    (
        CaptureStartupNotifier {
            sender: Some(sender),
        },
        CaptureStartupWaiter { receiver },
    )
}

impl CaptureStartupNotifier {
    fn start_stream(
        &mut self,
        play: impl FnOnce() -> std::result::Result<(), cpal::PlayStreamError>,
        state: &Mutex<CaptureState>,
        device_name: String,
        requested_device_missing: bool,
        #[cfg(target_os = "windows")] access: &crate::commands::permissions::MicrophoneAccess,
    ) -> Result<()> {
        #[cfg(target_os = "windows")]
        access.start_stream(play)?;
        #[cfg(not(target_os = "windows"))]
        play()?;
        let ready_at = crate::recording_deadline::CaptureReadyAt::now();
        *state.lock().unwrap_or_else(|e| e.into_inner()) = CaptureState::Recording;
        self.ready(CaptureReady {
            ready_at,
            device_name,
            requested_device_missing,
        });
        Ok(())
    }

    fn ready(&mut self, ready: CaptureReady) {
        if let Some(sender) = self.sender.take() {
            let _ = sender.send(Ok(ready));
        }
    }

    fn failed(&mut self, message: String) {
        if let Some(sender) = self.sender.take() {
            let _ = sender.send(Err(message));
        }
    }
}

impl CaptureStartupWaiter {
    async fn wait(self) -> CaptureStartupResult {
        self.receiver.await.unwrap_or_else(|_| {
            Err("Audio capture thread ended before reporting readiness".to_string())
        })
    }
}

#[derive(Debug, Clone, Copy, PartialEq)]
pub enum CaptureState {
    Idle,
    Starting,
    Recording,
}

fn initial_capture_state() -> CaptureState {
    CaptureState::Starting
}

#[derive(Debug, Clone)]
pub struct AudioConfig {
    pub sample_rate: u32,
    pub channels: u16,
    pub chunk_duration_ms: u32,
    /// Name of the microphone to open. `None` means "follow the macOS system default".
    pub input_device: Option<String>,
    /// Mute the system output while this capture runs (see `audio::output_mute`). Only real
    /// recordings set this; the Settings level meter does not.
    pub mute_output_while_recording: bool,
}

impl Default for AudioConfig {
    fn default() -> Self {
        Self {
            sample_rate: 16000,
            channels: 1,
            chunk_duration_ms: 20,
            input_device: None,
            mute_output_while_recording: false,
        }
    }
}

const AUDIO_CHANNEL_BUFFER_DURATION_MS: u32 = 60_000;

fn audio_channel_capacity(config: &AudioConfig) -> usize {
    let chunk_duration_ms = config.chunk_duration_ms.max(1);
    AUDIO_CHANNEL_BUFFER_DURATION_MS.div_ceil(chunk_duration_ms) as usize
}

/// Handle to control audio capture running on a dedicated thread.
/// This is Send + Sync safe because it only holds channels and atomic state.
pub struct AudioCaptureHandle {
    stop_tx: Option<std::sync::mpsc::Sender<()>>,
    chunks: CaptureChunks,
    startup_waiter: Option<CaptureStartupWaiter>,
    volume: Arc<Mutex<f32>>,
    state: Arc<Mutex<CaptureState>>,
}

impl AudioCaptureHandle {
    /// Start audio capture on a dedicated thread. Returns a handle and a receiver for audio chunks.
    pub fn start(config: AudioConfig) -> Result<(Self, mpsc::Receiver<Vec<u8>>)> {
        let (audio_tx, audio_rx) = mpsc::channel::<Vec<u8>>(audio_channel_capacity(&config));
        let samples_per_chunk = (config.sample_rate * config.chunk_duration_ms / 1000) as usize;
        let chunks = CaptureChunks::new(audio_tx, samples_per_chunk);
        let (stop_tx, stop_rx) = std::sync::mpsc::channel::<()>();
        let volume = Arc::new(Mutex::new(0.0f32));
        let state = Arc::new(Mutex::new(initial_capture_state()));
        let (mut startup_notifier, startup_waiter) = capture_startup_channel();

        let thread_chunks = chunks.clone();
        let vol_clone = volume.clone();
        let state_clone = state.clone();
        let failed_state = state.clone();

        // Audio capture must run on a dedicated OS thread because cpal::Stream is !Send
        std::thread::spawn(move || {
            if let Err(e) = run_capture(
                config,
                &thread_chunks,
                stop_rx,
                vol_clone,
                state_clone,
                &mut startup_notifier,
            ) {
                thread_chunks.close();
                *failed_state
                    .lock()
                    .unwrap_or_else(|error| error.into_inner()) = CaptureState::Idle;
                let message = e.to_string();
                #[cfg(target_os = "windows")]
                crate::commands::permissions::MICROPHONE_ACCESS.note_error(&message);
                startup_notifier.failed(message);
                tracing::error!("Audio capture thread error: {}", e);
            }
        });

        Ok((
            Self {
                stop_tx: Some(stop_tx),
                chunks,
                startup_waiter: Some(startup_waiter),
                volume,
                state,
            },
            audio_rx,
        ))
    }

    /// Wait until the platform backend has opened the input stream and
    /// `play()` has succeeded. The CPAL boundary is shared by CoreAudio,
    /// WASAPI, ALSA and PipeWire, so callers do not need platform delays.
    pub async fn wait_until_ready(&mut self) -> Result<CaptureReady> {
        let waiter = self
            .startup_waiter
            .take()
            .ok_or_else(|| anyhow::anyhow!("Audio capture readiness was already consumed"))?;
        waiter.wait().await.map_err(anyhow::Error::msg)
    }

    /// Like [`Self::wait_until_ready`], but a microphone that takes longer than `limit` is an
    /// error: [`super::MICROPHONE_NOT_RESPONDING_CODE`].
    pub(crate) async fn wait_until_ready_within(
        &mut self,
        limit: std::time::Duration,
    ) -> std::result::Result<CaptureReady, String> {
        match tokio::time::timeout(limit, self.wait_until_ready()).await {
            Ok(ready) => ready.map_err(|error| error.to_string()),
            Err(_) => Err(super::MICROPHONE_NOT_RESPONDING_CODE.to_string()),
        }
    }

    /// A key release can arrive while the recorder is still waiting for the
    /// speech service. Close this input immediately without borrowing the handle.
    pub(crate) fn input_cutoff(&self) -> impl FnOnce() + Send + 'static {
        let chunks = self.chunks.clone();
        let stop = self.stop_tx.clone();
        move || {
            chunks.close();
            if let Some(tx) = stop {
                let _ = tx.send(());
            }
        }
    }

    /// Ends the recording. Its audio is complete at once, so a microphone that is stuck and never
    /// closes cannot hold back the transcript.
    pub fn stop(&mut self) {
        self.chunks.close();
        // Signal the capture thread to stop
        self.stop_tx = None;
        *self.volume.lock().unwrap_or_else(|e| e.into_inner()) = 0.0;
        *self.state.lock().unwrap_or_else(|e| e.into_inner()) = CaptureState::Idle;
    }

    pub fn get_volume(&self) -> f32 {
        *self.volume.lock().unwrap_or_else(|e| e.into_inner())
    }

    pub fn state(&self) -> CaptureState {
        *self.state.lock().unwrap_or_else(|e| e.into_inner())
    }
}

/// Downsample audio from `from_rate` to `to_rate` (simple linear interpolation, mono).
fn downsample(samples: &[f32], from_rate: u32, to_rate: u32) -> Vec<f32> {
    if from_rate == to_rate {
        return samples.to_vec();
    }
    let ratio = from_rate as f64 / to_rate as f64;
    let out_len = (samples.len() as f64 / ratio) as usize;
    let mut out = Vec::with_capacity(out_len);
    for i in 0..out_len {
        let src_idx = i as f64 * ratio;
        let idx = src_idx as usize;
        let frac = src_idx - idx as f64;
        let s = if idx + 1 < samples.len() {
            samples[idx] as f64 * (1.0 - frac) + samples[idx + 1] as f64 * frac
        } else {
            samples[idx.min(samples.len() - 1)] as f64
        };
        out.push(s as f32);
    }
    out
}

/// Mix multi-channel audio down to mono by averaging channels.
fn to_mono(samples: &[f32], channels: u16) -> Vec<f32> {
    if channels <= 1 {
        return samples.to_vec();
    }
    let ch = channels as usize;
    samples
        .chunks(ch)
        .map(|frame| frame.iter().sum::<f32>() / ch as f32)
        .collect()
}

/// Treat an empty or whitespace-only name as "system default".
pub(crate) fn normalize_requested_device(requested: Option<&str>) -> Option<&str> {
    requested.map(str::trim).filter(|name| !name.is_empty())
}

/// Outcome of [`select_input_device`].
#[derive(Debug, PartialEq, Eq)]
pub(crate) struct DeviceSelection<D> {
    pub device: D,
    pub requested_device_missing: bool,
}

/// Pick the device to record from.
///
/// - No request (or an empty one): the system default.
/// - A request that matches a connected device's name: that device.
/// - A request that matches nothing (for example an unplugged USB mic): the system default,
///   with `requested_device_missing` set so the caller can tell the user.
///
/// Returns `None` only when no device can be used at all. The logic is generic over the device
/// type so it can be tested without real audio hardware.
pub(crate) fn select_input_device<D>(
    requested: Option<&str>,
    candidates: impl IntoIterator<Item = (Option<String>, D)>,
    system_default: impl FnOnce() -> Option<D>,
) -> Option<DeviceSelection<D>> {
    let Some(requested) = normalize_requested_device(requested) else {
        return system_default().map(|device| DeviceSelection {
            device,
            requested_device_missing: false,
        });
    };
    let found = candidates
        .into_iter()
        .find(|(name, _)| name.as_deref().map(str::trim) == Some(requested))
        .map(|(_, device)| device);
    match found {
        Some(device) => Some(DeviceSelection {
            device,
            requested_device_missing: false,
        }),
        None => system_default().map(|device| DeviceSelection {
            device,
            requested_device_missing: true,
        }),
    }
}

/// A cpal input device plus how it was chosen.
pub struct ResolvedInputDevice {
    pub device: cpal::Device,
    pub name: String,
    pub requested_device_missing: bool,
}

/// Plan `mic-device-cache`: the device last found for a requested name. Listing every device
/// and reading its name took 266-286 ms on each recording start with a chosen microphone, time
/// in which the first words were lost; asking the remembered device for its name is one
/// CoreAudio property read.
static LAST_FOUND_DEVICE: Mutex<Option<(String, cpal::Device)>> = Mutex::new(None);

/// The remembered device when it was found for `requested` and still has that name. An unplugged
/// device fails the name read, and a different device that took its id has another name; either
/// way the caller lists the devices again.
fn reuse_if_same_name<D: Clone>(
    remembered: Option<&(String, D)>,
    requested: &str,
    current_name: impl FnOnce(&D) -> Option<String>,
) -> Option<D> {
    let (name, device) = remembered.filter(|(name, _)| name == requested)?;
    (current_name(device).as_deref().map(str::trim) == Some(name.as_str())).then(|| device.clone())
}

/// Find the requested microphone on `host`, falling back to the system default.
///
/// `host.input_devices()` asks CoreAudio for every device that has input channels, a few hundred
/// milliseconds, so the device found is remembered for the next call. Call this off the UI thread.
pub fn resolve_input_device(
    host: &cpal::Host,
    requested: Option<&str>,
) -> Result<ResolvedInputDevice> {
    let requested = normalize_requested_device(requested);
    if let Some(requested) = requested {
        let mut remembered = LAST_FOUND_DEVICE.lock().unwrap_or_else(|e| e.into_inner());
        match reuse_if_same_name(remembered.as_ref(), requested, |device| device.name().ok()) {
            Some(device) => {
                return Ok(ResolvedInputDevice {
                    device,
                    name: requested.to_string(),
                    requested_device_missing: false,
                })
            }
            None => *remembered = None,
        }
    }
    let candidates: Vec<(Option<String>, cpal::Device)> = match requested {
        Some(_) => match host.input_devices() {
            Ok(devices) => devices.map(|device| (device.name().ok(), device)).collect(),
            Err(error) => {
                tracing::warn!("Could not list input devices: {}", error);
                Vec::new()
            }
        },
        None => Vec::new(),
    };
    let selection = select_input_device(requested, candidates, || host.default_input_device())
        .ok_or_else(|| anyhow::anyhow!("No input device available"))?;
    if selection.requested_device_missing {
        tracing::warn!(
            "Input device {:?} not found; falling back to the system default",
            requested.unwrap_or_default()
        );
    }
    let name = selection
        .device
        .name()
        .unwrap_or_else(|_| "Unknown microphone".to_string());
    if let (Some(requested), false) = (requested, selection.requested_device_missing) {
        *LAST_FOUND_DEVICE.lock().unwrap_or_else(|e| e.into_inner()) =
            Some((requested.to_string(), selection.device.clone()));
    }
    Ok(ResolvedInputDevice {
        device: selection.device,
        name,
        requested_device_missing: selection.requested_device_missing,
    })
}

/// The audio of one recording on its way from the input callback to the speech task.
///
/// The sender and the samples that do not fill a chunk yet share one lock on purpose. The callback
/// and the stopping thread both need the two of them; with a lock each, taken in opposite order,
/// they could wait for each other forever. A callback that never returns also blocks CoreAudio's
/// only audio thread for that device, so no later recording could start until the app restarted.
#[derive(Clone)]
struct CaptureChunks(Arc<Mutex<Option<OpenChunks>>>);

struct OpenChunks {
    sender: mpsc::Sender<Vec<u8>>,
    pending: Vec<i16>,
    samples_per_chunk: usize,
}

impl CaptureChunks {
    fn new(sender: mpsc::Sender<Vec<u8>>, samples_per_chunk: usize) -> Self {
        Self(Arc::new(Mutex::new(Some(OpenChunks {
            sender,
            pending: Vec::with_capacity(samples_per_chunk),
            samples_per_chunk,
        }))))
    }

    /// Called by the input callback. Does nothing after [`Self::close`].
    fn push(&self, samples: impl IntoIterator<Item = f32>) {
        let mut open = self.0.lock().unwrap_or_else(|e| e.into_inner());
        let Some(open) = open.as_mut() else {
            return;
        };
        for sample in samples {
            let sample = (sample * 32767.0).clamp(-32768.0, 32767.0) as i16;
            open.pending.push(sample);
            if open.pending.len() >= open.samples_per_chunk {
                open.send_pending();
            }
        }
    }

    /// Sends the last partial chunk and closes the channel, which tells the speech task that the
    /// recording is complete. CoreAudio may keep the callback, and anything it owns, alive after
    /// the stream is dropped, so that drop cannot be relied on to close it.
    fn close(&self) {
        // Only this move happens under the lock, so a callback never waits for more than that.
        let open = self.0.lock().unwrap_or_else(|e| e.into_inner()).take();
        if let Some(mut open) = open {
            if !open.pending.is_empty() {
                open.send_pending();
            }
        }
    }
}

impl OpenChunks {
    fn send_pending(&mut self) {
        let bytes = self.pending.drain(..).flat_map(i16::to_le_bytes).collect();
        let _ = self.sender.try_send(bytes);
    }
}

fn run_capture(
    config: AudioConfig,
    chunks: &CaptureChunks,
    stop_rx: std::sync::mpsc::Receiver<()>,
    volume: Arc<Mutex<f32>>,
    state: Arc<Mutex<CaptureState>>,
    startup_notifier: &mut CaptureStartupNotifier,
) -> Result<()> {
    let host = cpal::default_host();
    let ResolvedInputDevice {
        device,
        name: device_name,
        requested_device_missing,
    } = resolve_input_device(&host, config.input_device.as_deref())?;

    tracing::info!("Using input device: {:?}", device_name);

    // Use the device's default config instead of forcing 16kHz mono
    let default_config = device.default_input_config()?;
    let device_sample_rate = default_config.sample_rate().0;
    let device_channels = default_config.channels();

    tracing::info!(
        "Device default config: {}Hz, {} channels, format: {:?}",
        device_sample_rate,
        device_channels,
        default_config.sample_format()
    );

    let stream_config = cpal::StreamConfig {
        channels: device_channels,
        sample_rate: cpal::SampleRate(device_sample_rate),
        buffer_size: cpal::BufferSize::Default,
    };

    let target_rate = config.sample_rate;
    let target_channels = config.channels;
    let callback_chunks = chunks.clone();

    let stream = device.build_input_stream(
        &stream_config,
        move |data: &[f32], _: &cpal::InputCallbackInfo| {
            // Calculate RMS volume from raw data
            let rms = (data.iter().map(|s| s * s).sum::<f32>() / data.len() as f32).sqrt();
            if let Ok(mut v) = volume.lock() {
                *v = rms.min(1.0);
            }

            // Convert to mono if needed
            let mono = if device_channels > target_channels {
                to_mono(data, device_channels)
            } else {
                data.to_vec()
            };

            // Downsample to target rate if needed
            let resampled = if device_sample_rate != target_rate {
                downsample(&mono, device_sample_rate, target_rate)
            } else {
                mono
            };

            callback_chunks.push(resampled);
        },
        |err| {
            #[cfg(target_os = "windows")]
            crate::commands::permissions::MICROPHONE_ACCESS.note_error(&err.to_string());
            tracing::error!("Audio capture error: {}", err);
        },
        None,
    )?;

    startup_notifier.start_stream(
        || stream.play(),
        &state,
        device_name,
        requested_device_missing,
        #[cfg(target_os = "windows")]
        &crate::commands::permissions::MICROPHONE_ACCESS,
    )?;
    tracing::info!(
        "Audio capture started (device: {}Hz {}ch -> target: {}Hz {}ch)",
        device_sample_rate,
        device_channels,
        target_rate,
        target_channels
    );

    // The stream is running: mute other audio if asked. The guard restores the sound when this
    // function returns, whatever ended the recording.
    let output_mute = config
        .mute_output_while_recording
        .then(super::output_mute::RecordingMute::begin);

    // Block until stop signal (sender dropped)
    let _ = stop_rx.recv();

    chunks.close();
    tracing::debug!("Audio chunk channel closed");

    // Restoring can take a moment, so the audio is handed over first. The stream closes last: a
    // Bluetooth headset may change mode when its microphone closes.
    drop(output_mute);
    drop(stream);
    *state.lock().unwrap_or_else(|e| e.into_inner()) = CaptureState::Idle;
    tracing::info!("Audio capture stopped");
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn key_release_closes_input_while_startup_still_owns_the_handle() {
        let (send, mut audio) = mpsc::channel(4);
        let (stop_tx, stop_rx) = std::sync::mpsc::channel();
        let chunks = CaptureChunks::new(send, 320);
        let mut handle = AudioCaptureHandle {
            stop_tx: Some(stop_tx),
            chunks: chunks.clone(),
            volume: Arc::new(Mutex::new(0.0)),
            state: Arc::new(Mutex::new(CaptureState::Starting)),
            startup_waiter: None,
        };
        let cutoff = handle.input_cutoff();
        chunks.push([0.5, 0.125]);
        cutoff();
        chunks.push([0.25]);
        handle.stop();
        assert_eq!(stop_rx.try_recv(), Ok(()));
        assert_eq!(audio.try_recv().unwrap().len(), 4);
        assert_eq!(
            audio.try_recv(),
            Err(mpsc::error::TryRecvError::Disconnected)
        );
    }

    #[test]
    fn remembered_device_is_reused_only_for_the_same_name() {
        let remembered = ("USB Mic".to_string(), 7);
        let name = |n: &'static str| move |_: &i32| Some(n.to_string());
        assert_eq!(
            reuse_if_same_name(Some(&remembered), "USB Mic", name("USB Mic")),
            Some(7)
        );
        assert_eq!(
            reuse_if_same_name(Some(&remembered), "USB Mic", name(" USB Mic ")),
            Some(7)
        );
        // Another microphone was chosen in Settings.
        assert_eq!(
            reuse_if_same_name(Some(&remembered), "Desk Mic", name("USB Mic")),
            None
        );
        // The device id now belongs to a different device.
        assert_eq!(
            reuse_if_same_name(Some(&remembered), "USB Mic", name("Other")),
            None
        );
        // Unplugged: the name cannot be read.
        assert_eq!(
            reuse_if_same_name(Some(&remembered), "USB Mic", |_: &i32| None),
            None
        );
        assert_eq!(
            reuse_if_same_name(None::<&(String, i32)>, "USB Mic", name("USB Mic")),
            None
        );
    }
    use std::time::Duration;

    #[test]
    fn capture_does_not_report_recording_before_the_backend_is_ready() {
        assert_eq!(initial_capture_state(), CaptureState::Starting);
    }

    #[test]
    fn audio_queue_preserves_a_minute_while_the_provider_connects() {
        assert_eq!(audio_channel_capacity(&AudioConfig::default()), 3_000);
    }

    #[tokio::test]
    async fn capture_startup_waits_for_the_backend_ready_signal() {
        let (_notifier, waiter) = capture_startup_channel();

        assert!(
            tokio::time::timeout(Duration::from_millis(20), waiter.wait())
                .await
                .is_err(),
            "capture startup completed before the backend reported readiness"
        );
    }

    #[tokio::test]
    async fn capture_startup_completes_after_the_backend_is_ready() {
        let (mut notifier, waiter) = capture_startup_channel();
        let ready_at = crate::recording_deadline::CaptureReadyAt::now();
        notifier.ready(CaptureReady {
            ready_at,
            device_name: "USB Mic".to_string(),
            requested_device_missing: true,
        });

        let observed = waiter.wait().await.unwrap();
        assert_eq!(observed.ready_at.unix_millis, ready_at.unix_millis);
        assert_eq!(observed.ready_at.monotonic, ready_at.monotonic);
        assert_eq!(observed.device_name, "USB Mic");
        assert!(observed.requested_device_missing);
    }

    #[tokio::test]
    async fn capture_startup_propagates_backend_failure() {
        let (mut notifier, waiter) = capture_startup_channel();
        notifier.failed("input device unavailable".to_string());

        assert_eq!(
            waiter.wait().await,
            Err("input device unavailable".to_string())
        );
    }

    #[cfg(target_os = "macos")]
    #[test]
    fn reconnecting_a_preferred_microphone_uses_its_new_device_handle() {
        let preferred = "Desk mic";
        let remembered = (preferred.to_string(), 1);
        assert_eq!(
            reuse_if_same_name(Some(&remembered), preferred, |_| None),
            None
        );
        let absent = select_input_device(Some(preferred), [], || Some(2)).unwrap();
        assert_eq!((absent.device, absent.requested_device_missing), (2, true));
        let connected =
            select_input_device(Some(preferred), [(Some(preferred.into()), 3)], || Some(2))
                .unwrap();
        assert_eq!(
            (connected.device, connected.requested_device_missing),
            (3, false)
        );
    }

    fn devices(names: &[&'static str]) -> Vec<(Option<String>, &'static str)> {
        names
            .iter()
            .map(|name| (Some(name.to_string()), *name))
            .collect()
    }

    #[test]
    fn no_requested_device_uses_the_system_default() {
        let selection = select_input_device(None, devices(&["USB Mic"]), || Some("Default"));
        assert_eq!(
            selection,
            Some(DeviceSelection {
                device: "Default",
                requested_device_missing: false
            })
        );
    }

    #[test]
    fn blank_requested_device_uses_the_system_default() {
        let selection = select_input_device(Some("   "), devices(&["USB Mic"]), || Some("Default"));
        assert_eq!(selection.unwrap().device, "Default");
    }

    #[test]
    fn connected_requested_device_is_used() {
        let selection = select_input_device(
            Some("USB Mic"),
            devices(&["MacBook Pro Microphone", "USB Mic"]),
            || Some("MacBook Pro Microphone"),
        );
        assert_eq!(
            selection,
            Some(DeviceSelection {
                device: "USB Mic",
                requested_device_missing: false
            })
        );
    }

    #[test]
    fn requested_device_name_is_trimmed_before_matching() {
        let selection =
            select_input_device(Some(" USB Mic "), devices(&["USB Mic"]), || Some("Default"));
        assert_eq!(selection.unwrap().device, "USB Mic");
    }

    #[test]
    fn missing_requested_device_falls_back_to_the_system_default() {
        let selection = select_input_device(
            Some("Unplugged Mic"),
            devices(&["MacBook Pro Microphone"]),
            || Some("MacBook Pro Microphone"),
        );
        assert_eq!(
            selection,
            Some(DeviceSelection {
                device: "MacBook Pro Microphone",
                requested_device_missing: true
            })
        );
    }

    #[test]
    fn devices_without_a_readable_name_never_match() {
        let candidates = vec![(None, "Nameless")];
        let selection = select_input_device(Some("USB Mic"), candidates, || Some("Default"));
        assert_eq!(selection.unwrap().device, "Default");
    }

    #[test]
    fn no_device_at_all_is_reported() {
        let selection = select_input_device(
            Some("USB Mic"),
            Vec::<(Option<String>, &str)>::new(),
            || None,
        );
        assert_eq!(selection, None);
        let selection =
            select_input_device(None, Vec::<(Option<String>, &str)>::new(), || None::<&str>);
        assert_eq!(selection, None);
    }

    #[test]
    fn default_audio_config_follows_the_system_default() {
        assert_eq!(AudioConfig::default().input_device, None);
    }
}

#[cfg(test)]
mod stop_tests;
#[cfg(all(test, target_os = "windows"))]
mod windows_meter;
