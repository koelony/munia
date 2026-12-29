use super::{pcm::Mono16k, worker::Worker, Session};
use crate::commands::permissions::{get_microphone_permission, PermissionStatus};
use cpal::traits::{DeviceTrait, HostTrait, StreamTrait};
use cpal::{SampleFormat, Stream};
use std::sync::Arc;
use std::time::Instant;

const MIC_ERROR: &str = "Could not start the default microphone. Check microphone access or turn off the microphone for meeting notes.";

pub(super) fn check_permission() -> Result<(), String> {
    // CoreAudio may return silence when access is denied. Use Munia's
    // permission flow before capture. Windows can report unknown until use.
    match get_microphone_permission() {
        PermissionStatus::Granted => Ok(()),
        #[cfg(target_os = "windows")]
        PermissionStatus::NotDetermined => Ok(()),
        _ => Err(MIC_ERROR.into()),
    }
}

pub(super) fn start(session: Arc<Session>) -> Result<Worker, String> {
    Worker::start(session, "meeting-mic", MIC_ERROR, |session, ready, stop| {
        let _stream = open(session)?;
        if ready.try_send(()).is_ok() {
            let _ = stop.recv();
        }
        Ok::<(), String>(())
    })
}

fn open(session: Arc<Session>) -> Result<Stream, String> {
    let device = cpal::default_host()
        .default_input_device()
        .ok_or(MIC_ERROR)?;
    let input = device.default_input_config().map_err(|_| MIC_ERROR)?;
    let mut mono = Mono16k::new(input.sample_rate().0, input.channels()).ok_or(MIC_ERROR)?;
    let error_session = session.clone();
    let stream = device
        .build_input_stream_raw(
            &input.config(),
            input.sample_format(),
            move |data, info| {
                let now = Instant::now();
                let timestamp = info.timestamp();
                let delay = timestamp
                    .callback
                    .duration_since(&timestamp.capture)
                    .unwrap_or_default();
                let first = now.checked_sub(delay).unwrap_or(now);
                let pcm = match data.sample_format() {
                    SampleFormat::F32 => data.as_slice::<f32>().and_then(|v| mono.convert(v)),
                    SampleFormat::I16 => data.as_slice::<i16>().and_then(|v| mono.convert(v)),
                    SampleFormat::I32 => data.as_slice::<i32>().and_then(|v| mono.convert(v)),
                    SampleFormat::U8 => data.as_slice::<u8>().and_then(|v| mono.convert(v)),
                    _ => None,
                };
                match pcm {
                    Some(pcm) => session.samples(true, pcm, first),
                    None => session.fail(),
                }
            },
            move |_| error_session.fail(),
            None,
        )
        .map_err(|_| MIC_ERROR)?;
    stream.play().map_err(|_| MIC_ERROR)?;
    Ok(stream)
}
