//! WASAPI loopback. Keep COM and all of its audio interfaces on one worker.
//! The microphone uses a separate CPAL input and never feeds this stream.
use super::{pcm::Mono16k, worker::Worker, Session};
use std::mem::{size_of, ManuallyDrop};
use std::sync::{
    atomic::Ordering,
    mpsc::{sync_channel, Receiver, RecvTimeoutError, SyncSender, TryRecvError},
    Arc,
};
use std::time::{Duration, Instant};
use windows::core::{implement, Interface, Ref, Result as WinResult};
use windows::Win32::Foundation::E_FAIL;
use windows::Win32::Media::Audio::*;
use windows::Win32::System::Com::{
    CoCreateInstance, CoInitializeEx, CoUninitialize, StructuredStorage::*, BLOB, CLSCTX_ALL,
    COINIT_MULTITHREADED,
};
use windows::Win32::System::Performance::{QueryPerformanceCounter, QueryPerformanceFrequency};
use windows::Win32::System::Variant::VT_BLOB;

const ERROR: &str =
    "Could not start Windows system audio. Check your playback device and try again.";
const RATE: u32 = 44_100;

pub(super) type Output = Worker;

pub(super) fn start(session: Arc<Session>) -> Result<Output, String> {
    Worker::start(session, "meeting-loopback", ERROR, run)
}

struct Com;

impl Drop for Com {
    fn drop(&mut self) {
        // SAFETY: created only after successful CoInitializeEx on this thread.
        unsafe { CoUninitialize() };
    }
}

fn run(session: Arc<Session>, ready: SyncSender<()>, stop: Receiver<()>) -> WinResult<()> {
    // SAFETY: fresh thread, with COM guard dropped after all client interfaces.
    unsafe { CoInitializeEx(None, COINIT_MULTITHREADED).ok()? };
    let _com = Com;
    let mut flags = AUDCLNT_STREAMFLAGS_LOOPBACK;
    let client: IAudioClient = match windows_version::OsVersion::current().build {
        20348.. => process_loopback()?,
        // Earlier Windows 10 only offers endpoint loopback. Record the default
        // render mix (including this app), never a capture device or Stereo Mix.
        10240.. => {
            flags |= AUDCLNT_STREAMFLAGS_AUTOCONVERTPCM | AUDCLNT_STREAMFLAGS_SRC_DEFAULT_QUALITY;
            // SAFETY: COM is initialized and all interfaces stay on this thread.
            unsafe {
                let devices: IMMDeviceEnumerator =
                    CoCreateInstance(&MMDeviceEnumerator, None, CLSCTX_ALL)?;
                devices
                    .GetDefaultAudioEndpoint(eRender, eMultimedia)?
                    .Activate(CLSCTX_ALL, None)?
            }
        }
        _ => return Err(E_FAIL.into()),
    };

    // Process loopback is a virtual device without a queryable mix format.
    // Request stereo PCM16 explicitly and downmix the two paths identically.
    let format = WAVEFORMATEX {
        wFormatTag: WAVE_FORMAT_PCM as u16,
        nChannels: 2,
        nSamplesPerSec: RATE,
        nAvgBytesPerSec: RATE * 4,
        nBlockAlign: 4,
        wBitsPerSample: 16,
        cbSize: 0,
    };
    let mut frequency = 0;
    // SAFETY: the format describes two packed little-endian i16s per frame.
    // Poll a 100 ms shared buffer so idle endpoints need no render keepalive.
    let reader: IAudioCaptureClient = unsafe {
        QueryPerformanceFrequency(&mut frequency)?;
        client.Initialize(AUDCLNT_SHAREMODE_SHARED, flags, 1_000_000, 0, &format, None)?;
        client.GetService()?
    };
    let mut mono = Mono16k::new(RATE, 2).ok_or(E_FAIL)?;
    let mut last_packet = None;
    if !matches!(stop.try_recv(), Err(TryRecvError::Empty)) {
        return Ok(());
    }
    // SAFETY: initialization succeeded and the capture service is ready.
    unsafe { client.Start()? };
    let result = (|| {
        ready.try_send(()).map_err(|_| E_FAIL)?;
        while !session.failed.load(Ordering::Acquire) {
            if !matches!(stop.try_recv(), Err(TryRecvError::Empty)) {
                break;
            }
            if !read_packet(&reader, &mut mono, &session, frequency, &mut last_packet)?
                && !matches!(
                    stop.recv_timeout(Duration::from_millis(8)),
                    Err(RecvTimeoutError::Timeout)
                )
            {
                break;
            }
        }
        Ok(())
    })();
    // SAFETY: pair Start even on an invalid buffer, disconnection or overflow.
    unsafe { client.Stop()? };
    result
}

fn read_packet(
    reader: &IAudioCaptureClient,
    mono: &mut Mono16k,
    session: &Session,
    frequency: i64,
    last_packet: &mut Option<Instant>,
) -> WinResult<bool> {
    let (mut data, mut frames, mut flags, mut qpc) = (std::ptr::null_mut(), 0, 0, 0);
    // SAFETY: single consumer. GetBuffer reports zero frames when empty.
    unsafe { reader.GetBuffer(&mut data, &mut frames, &mut flags, None, Some(&mut qpc))? };
    if frames == 0 {
        // A render endpoint may stop delivering packets when no app plays
        // sound. Only an observed empty buffer establishes an idle interval.
        if last_packet.is_some_and(|at| at.elapsed() >= Duration::from_millis(100)) {
            *last_packet = None;
        }
        return Ok(false);
    }

    let now = Instant::now();
    let first = first_sample(now, frames, qpc, frequency, flags);
    // The first packet after a start or idle interval can carry this flag.
    // A discontinuity during active capture can mean a WASAPI buffer overrun.
    let glitch =
        last_packet.is_some() && flags & AUDCLNT_BUFFERFLAGS_DATA_DISCONTINUITY.0 as u32 != 0;
    *last_packet = Some(now);
    let pcm = if glitch || frames > RATE {
        None
    } else if flags & AUDCLNT_BUFFERFLAGS_SILENT.0 as u32 != 0 {
        // WASAPI need not supply initialized sample memory for silence.
        mono.convert(&vec![0i16; frames as usize * 2])
    } else if data.is_null() || !data.cast::<i16>().is_aligned() {
        None
    } else {
        // SAFETY: GetBuffer supplies 'frames' stereo PCM16 pairs, valid until
        // the corresponding ReleaseBuffer on this same thread.
        let samples =
            unsafe { std::slice::from_raw_parts(data.cast::<i16>(), frames as usize * 2) };
        mono.convert(samples)
    };
    // SAFETY: every nonempty packet is released once, including malformed ones.
    unsafe { reader.ReleaseBuffer(frames)? };
    session.samples(false, pcm.ok_or(E_FAIL)?, first);
    Ok(true)
}

fn first_sample(now: Instant, frames: u32, qpc: u64, frequency: i64, flags: u32) -> Instant {
    // GetBuffer timestamps the first frame in 100 ns performance-counter
    // units. Keep real gaps when an idle endpoint resumes delivering audio.
    let mut ticks = 0;
    let fallback = Duration::from_secs_f64(frames as f64 / RATE as f64);
    let age = if qpc != 0 && flags & AUDCLNT_BUFFERFLAGS_TIMESTAMP_ERROR.0 as u32 == 0
        && frequency > 0
        // SAFETY: the counter writes one i64 into stack storage.
        && unsafe { QueryPerformanceCounter(&mut ticks) }.is_ok()
    {
        let current = ticks as u128 * 10_000_000 / frequency as u128;
        match (current as u64).checked_sub(qpc) {
            Some(delay) if delay < 100_000_000 => Duration::from_nanos(delay * 100),
            _ => fallback,
        }
    } else {
        fallback
    };
    now.checked_sub(age).unwrap_or(now)
}

#[implement(IActivateAudioInterfaceCompletionHandler)]
struct Activation {
    ready: SyncSender<()>,
}

impl IActivateAudioInterfaceCompletionHandler_Impl for Activation_Impl {
    fn ActivateCompleted(
        &self,
        _: Ref<'_, IActivateAudioInterfaceAsyncOperation>,
    ) -> WinResult<()> {
        let _ = self.ready.try_send(());
        Ok(())
    }
}

fn process_loopback() -> WinResult<IAudioClient> {
    // Exclude Munia and its webviews from every render endpoint, including
    // headsets used only for calls. Never widen this filter on an access error.
    let mut params = AUDIOCLIENT_ACTIVATION_PARAMS {
        ActivationType: AUDIOCLIENT_ACTIVATION_TYPE_PROCESS_LOOPBACK,
        Anonymous: AUDIOCLIENT_ACTIVATION_PARAMS_0 {
            ProcessLoopbackParams: AUDIOCLIENT_PROCESS_LOOPBACK_PARAMS {
                TargetProcessId: std::process::id(),
                ProcessLoopbackMode: PROCESS_LOOPBACK_MODE_EXCLUDE_TARGET_PROCESS_TREE,
            },
        },
    };
    // A borrowed VT_BLOB. PropVariantClear must not free stack memory.
    let variant = ManuallyDrop::new(PROPVARIANT {
        Anonymous: PROPVARIANT_0 {
            Anonymous: ManuallyDrop::new(PROPVARIANT_0_0 {
                vt: VT_BLOB,
                Anonymous: PROPVARIANT_0_0_0 {
                    blob: BLOB {
                        cbSize: size_of::<AUDIOCLIENT_ACTIVATION_PARAMS>() as u32,
                        pBlobData: std::ptr::from_mut(&mut params).cast(),
                    },
                },
                ..Default::default()
            }),
        },
    });
    let (ready, completed) = sync_channel(1);
    let callback: IActivateAudioInterfaceCompletionHandler = Activation { ready }.into();
    // SAFETY: Windows copies the input parameters and retains the callback.
    // Only the notification crosses apartments, never the COM audio client.
    let operation = unsafe {
        ActivateAudioInterfaceAsync(
            VIRTUAL_AUDIO_DEVICE_PROCESS_LOOPBACK,
            &IAudioClient::IID,
            Some(&*variant),
            &callback,
        )?
    };
    completed
        .recv_timeout(Duration::from_secs(5))
        .map_err(|_| E_FAIL)?;
    let mut status = E_FAIL;
    let mut object = None;
    // SAFETY: the completion notification precedes this single result read.
    unsafe { operation.GetActivateResult(&mut status, &mut object)? };
    status.ok()?;
    object.ok_or(E_FAIL)?.cast()
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::meeting::Packet;
    use std::sync::atomic::AtomicU32;

    #[implement(IAudioCaptureClient)]
    struct SilentEndpoint {
        released: Arc<AtomicU32>,
    }

    impl IAudioCaptureClient_Impl for SilentEndpoint_Impl {
        fn GetBuffer(
            &self,
            data: *mut *mut u8,
            frames: *mut u32,
            flags: *mut u32,
            _: *mut u64,
            _: *mut u64,
        ) -> WinResult<()> {
            // SAFETY: read_packet supplies all three required output pointers.
            unsafe {
                *data = std::ptr::null_mut();
                *frames = 441;
                *flags = (AUDCLNT_BUFFERFLAGS_SILENT.0 | AUDCLNT_BUFFERFLAGS_DATA_DISCONTINUITY.0)
                    as u32;
            }
            Ok(())
        }

        fn ReleaseBuffer(&self, frames: u32) -> WinResult<()> {
            self.released.fetch_add(frames, Ordering::Relaxed);
            Ok(())
        }

        fn GetNextPacketSize(&self) -> WinResult<u32> {
            Ok(441)
        }
    }

    #[test]
    fn silent_buffers_need_no_data_and_an_active_glitch_is_released_then_rejected() {
        let released = Arc::new(AtomicU32::new(0));
        let reader: IAudioCaptureClient = SilentEndpoint {
            released: released.clone(),
        }
        .into();
        let (tx, rx) = sync_channel(2);
        let session = Session::new(tx);
        session
            .start
            .set(Instant::now() - Duration::from_secs(1))
            .unwrap();
        let mut mono = Mono16k::new(RATE, 2).unwrap();
        let mut last = None;
        assert!(read_packet(&reader, &mut mono, &session, 0, &mut last).unwrap());
        assert!(matches!(
            rx.try_recv(),
            Ok(Packet::Samples { mic: false, pcm, .. }) if pcm == [0.0; 160]
        ));
        assert!(read_packet(&reader, &mut mono, &session, 0, &mut last).is_err());
        assert_eq!(released.load(Ordering::Relaxed), 882);
    }
}
