//! Ending a recording while the microphone keeps delivering audio. No audio device is opened.

use super::*;
use std::ops::Range;
use std::sync::atomic::{AtomicBool, AtomicU32, Ordering};
use std::sync::mpsc::{channel, RecvTimeoutError};
use std::thread::{self, JoinHandle};
use std::time::Duration;

const SAMPLES_PER_CHUNK: usize = 4;

/// Runs `work` on a thread of its own, so a deadlock fails the test instead of hanging it.
fn must_finish<T: Send + 'static>(work: impl FnOnce() -> T + Send + 'static) -> T {
    let (done, result) = channel();
    thread::spawn(move || done.send(work()));
    match result.recv_timeout(Duration::from_secs(10)) {
        Ok(value) => value,
        Err(RecvTimeoutError::Timeout) => panic!("deadlock: the work did not finish"),
        Err(RecvTimeoutError::Disconnected) => panic!("the work panicked"),
    }
}

/// Microphone levels that arrive in the chunks as the numbers in `range`.
fn levels(range: Range<u32>) -> impl Iterator<Item = f32> {
    range.map(|n| ((n % 32_000) as f32 + 0.5) / 32_767.0)
}

/// Reads until the channel closes, as the speech task does. Returns how many samples arrived.
fn read_all_in_order(mut audio: mpsc::Receiver<Vec<u8>>) -> u32 {
    let mut count = 0;
    while let Some(chunk) = audio.blocking_recv() {
        for sample in chunk.chunks_exact(2) {
            let sample = i16::from_le_bytes([sample[0], sample[1]]);
            assert_eq!(sample as u32, count % 32_000, "sample {count}");
            count += 1;
        }
    }
    count
}

/// Before the fix, the callback held the pending samples and waited for the sender, while the
/// stop held the sender and waited for the pending samples.
#[test]
fn stopping_in_the_middle_of_a_callback_keeps_its_audio_and_closes_the_channel() {
    let received = must_finish(|| {
        let (sender, audio) = mpsc::channel(8);
        let chunks = CaptureChunks::new(sender, SAMPLES_PER_CHUNK);
        let (entered, callback_entered) = channel();
        let (resume, resumed) = channel::<()>();

        let callback_chunks = chunks.clone();
        let callback = thread::spawn(move || {
            callback_chunks.push(levels(0..10).inspect(move |_| {
                // The first sample waits here, inside the callback. Later ones pass.
                let _ = entered.send(());
                let _ = resumed.recv();
            }));
        });
        callback_entered.recv().unwrap();
        let stop = thread::spawn(move || chunks.close());
        // Long enough for the stop to reach the lock that the callback holds.
        thread::sleep(Duration::from_millis(200));
        drop(resume);

        callback.join().unwrap();
        stop.join().unwrap();
        read_all_in_order(audio)
    });
    assert_eq!(received, 10);
}

const SAMPLES_PER_CALLBACK: u32 = 701;
/// The fake microphone goes quiet after this many callbacks, so the channel never fills up.
const MAX_CALLBACKS: u32 = 1_000;

type Callback = Box<dyn FnMut() + Send>;

/// Like CoreAudio, one thread runs the callbacks of every stream on the device, a new stream
/// waits for a running callback, and callbacks go on after their recording has ended.
struct FakeDevice {
    streams: Arc<Mutex<Vec<Callback>>>,
    on: Arc<AtomicBool>,
    thread: Option<JoinHandle<()>>,
}

struct FakeRecording {
    handle: AudioCaptureHandle,
    audio: mpsc::Receiver<Vec<u8>>,
    /// Samples in the callbacks that have returned.
    delivered: Arc<AtomicU32>,
    capture_thread: JoinHandle<()>,
}

impl FakeDevice {
    fn start() -> Self {
        let streams = Arc::new(Mutex::new(Vec::<Callback>::new()));
        let on = Arc::new(AtomicBool::new(true));
        let (thread_streams, thread_on) = (streams.clone(), on.clone());
        let thread = thread::spawn(move || {
            while thread_on.load(Ordering::SeqCst) {
                for callback in thread_streams.lock().unwrap().iter_mut() {
                    callback();
                }
                thread::sleep(Duration::from_micros(10));
            }
        });
        Self {
            streams,
            on,
            thread: Some(thread),
        }
    }

    fn record(&self) -> FakeRecording {
        let capacity = (MAX_CALLBACKS * SAMPLES_PER_CALLBACK) as usize / SAMPLES_PER_CHUNK + 1;
        let (sender, audio) = mpsc::channel(capacity);
        let chunks = CaptureChunks::new(sender, SAMPLES_PER_CHUNK);
        let volume = Arc::new(Mutex::new(0.0));
        let delivered = Arc::new(AtomicU32::new(0));

        let (callback_chunks, callback_volume) = (chunks.clone(), volume.clone());
        let callback_delivered = delivered.clone();
        let mut next = 0;
        self.streams.lock().unwrap().push(Box::new(move || {
            if next == MAX_CALLBACKS * SAMPLES_PER_CALLBACK {
                return;
            }
            *callback_volume.lock().unwrap() = 0.5;
            callback_chunks.push(levels(next..next + SAMPLES_PER_CALLBACK));
            next += SAMPLES_PER_CALLBACK;
            callback_delivered.store(next, Ordering::SeqCst);
        }));

        let (stop_tx, stop_rx) = channel::<()>();
        let thread_chunks = chunks.clone();
        let capture_thread = thread::spawn(move || {
            let _ = stop_rx.recv();
            thread_chunks.close();
        });
        FakeRecording {
            handle: AudioCaptureHandle {
                stop_tx: Some(stop_tx),
                chunks,
                startup_waiter: None,
                volume,
                state: Arc::new(Mutex::new(CaptureState::Recording)),
            },
            audio,
            delivered,
            capture_thread,
        }
    }
}

impl Drop for FakeDevice {
    fn drop(&mut self) {
        self.on.store(false, Ordering::SeqCst);
        let _ = self.thread.take().unwrap().join();
    }
}

#[test]
fn a_busy_microphone_never_blocks_the_end_of_a_recording_or_the_next_start() {
    must_finish(|| {
        let device = FakeDevice::start();
        for round in 0..300 {
            let FakeRecording {
                mut handle,
                audio,
                delivered,
                capture_thread,
            } = device.record();
            while delivered.load(Ordering::SeqCst) < round % 4 * SAMPLES_PER_CALLBACK {
                handle.get_volume();
                thread::yield_now();
            }
            match round % 3 {
                0 => {
                    let before_stop = delivered.load(Ordering::SeqCst);
                    handle.stop();
                    let received = read_all_in_order(audio);
                    assert!(received >= before_stop, "{received} of {before_stop}");
                    assert_eq!(received % SAMPLES_PER_CALLBACK, 0, "a callback was cut off");
                }
                // Cancel: the speech task ends without reading the rest.
                1 => {
                    handle.stop();
                    drop(audio);
                }
                // The handle goes away without a stop, as when a start is given up.
                _ => {
                    drop(audio);
                    drop(handle);
                }
            }
            capture_thread.join().unwrap();
        }
    });
}

/// A recording whose capture thread hangs inside the audio system: it never reports that the
/// microphone runs, and never notices the stop.
fn stuck_recording() -> (AudioCaptureHandle, mpsc::Receiver<Vec<u8>>, impl Sized) {
    let (sender, audio) = mpsc::channel(8);
    let (stop_tx, stop_rx) = channel::<()>();
    let (startup_notifier, startup_waiter) = capture_startup_channel();
    let handle = AudioCaptureHandle {
        stop_tx: Some(stop_tx),
        chunks: CaptureChunks::new(sender, SAMPLES_PER_CHUNK),
        startup_waiter: Some(startup_waiter),
        volume: Arc::new(Mutex::new(0.0)),
        state: Arc::new(Mutex::new(CaptureState::Starting)),
    };
    let thread_chunks = handle.chunks.clone();
    (handle, audio, (thread_chunks, stop_rx, startup_notifier))
}

#[test]
fn a_microphone_that_never_closes_does_not_hold_back_the_recorded_audio() {
    let (mut handle, audio, _capture_thread) = stuck_recording();
    handle.chunks.push(levels(0..10));
    let received = must_finish(move || {
        handle.stop();
        read_all_in_order(audio)
    });
    assert_eq!(received, 10);
}

#[tokio::test]
async fn a_microphone_that_never_starts_is_reported_at_the_limit() {
    let (mut handle, _audio, _capture_thread) = stuck_recording();
    let limit = Duration::from_millis(20);
    let ready = tokio::time::timeout(
        Duration::from_secs(10),
        handle.wait_until_ready_within(limit),
    );
    assert_eq!(
        ready.await.expect("no limit"),
        Err("microphone_not_responding".to_string())
    );
}
