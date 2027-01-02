//! Session-scoped 16 kHz PCM16 WAV recorder and export helper for Meeting Notes.
//!
//! Captured audio is streamed to a temporary WAV file inside the app's temp directory:
//! - Stereo (Left = Microphone, Right = System audio) when mic capture is enabled.
//! - Mono (System audio) when mic capture is disabled.
//! The OS reclaims the scratch file when its last handle closes, even on process exit.

use std::collections::VecDeque;
use std::fs::{self, File};
use std::io::{BufWriter, Seek, SeekFrom, Write};
use std::path::{Path, PathBuf};

const SAMPLE_RATE: u32 = 16_000;
const SAMPLES_PER_MS: u64 = 16;
const WAV_HEADER_BYTES: usize = 44;
/// Gaps larger than 100 ms are zero-padded so paused sources stay aligned on the wall clock.
const GAP_ALIGN_FRAMES: u64 = 1_600;
/// Cap how far one channel can run ahead before flushing zeros for the quiet channel (2 s).
const MAX_CHANNEL_LEAD_FRAMES: usize = 32_000;

/// Unlinked on Unix and delete-on-close on Windows. Serialize exports because
/// duplicate handles share the same file offset.
pub(super) struct TempRecording(std::sync::Mutex<File>);

pub(super) struct WavRecorder {
    writer: BufWriter<File>,
    stereo: bool,
    written_frames: u64,
    mic_buf: VecDeque<i16>,
    sys_buf: VecDeque<i16>,
    failed: bool,
}

impl WavRecorder {
    pub(super) fn create(dir: &Path, stereo: bool) -> Result<Self, String> {
        fs::create_dir_all(dir).map_err(|e| format!("create temp dir: {e}"))?;
        let mut file = tempfile::tempfile_in(dir).map_err(|e| format!("create wav: {e}"))?;
        let header = build_wav_header(if stereo { 2 } else { 1 }, 0);
        file.write_all(&header)
            .map_err(|e| format!("write wav header: {e}"))?;
        Ok(Self {
            writer: BufWriter::with_capacity(64 * 1024, file),
            stereo,
            written_frames: 0,
            mic_buf: VecDeque::new(),
            sys_buf: VecDeque::new(),
            failed: false,
        })
    }

    pub(super) fn push(&mut self, mic: bool, at_ms: u64, pcm: &[f32]) {
        if self.failed || pcm.is_empty() || (mic && !self.stereo) {
            return;
        }
        let buf = if mic {
            &mut self.mic_buf
        } else {
            &mut self.sys_buf
        };
        let expected_frame = self.written_frames + buf.len() as u64;
        let target_frame = at_ms.saturating_mul(SAMPLES_PER_MS);
        let mut slice = pcm;
        if target_frame > expected_frame + GAP_ALIGN_FRAMES {
            let pad = (target_frame - expected_frame) as usize;
            // Avoid giant allocations if a clock jump happens; flush in bounded steps via push.
            let clamped = pad.min(SAMPLE_RATE as usize * 300);
            buf.reserve(clamped + slice.len());
            for _ in 0..clamped {
                buf.push_back(0);
            }
        } else if target_frame + GAP_ALIGN_FRAMES < expected_frame {
            let overlap = (expected_frame - target_frame) as usize;
            if overlap >= slice.len() {
                return;
            }
            slice = &slice[overlap..];
        }
        buf.reserve(slice.len());
        for &s in slice {
            let sample = if s.is_finite() {
                (s.clamp(-1.0, 1.0) * 32767.0).round() as i16
            } else {
                0
            };
            buf.push_back(sample);
        }
        self.flush_ready();
    }

    fn flush_ready(&mut self) {
        if self.failed {
            return;
        }
        if !self.stereo {
            let count = self.sys_buf.len();
            if count > 0 {
                self.write_frames(count);
            }
            return;
        }
        let common = self.mic_buf.len().min(self.sys_buf.len());
        if common > 0 {
            self.write_frames(common);
        }
        let excess = self
            .mic_buf
            .len()
            .max(self.sys_buf.len())
            .saturating_sub(MAX_CHANNEL_LEAD_FRAMES);
        if excess > 0 {
            self.write_frames(excess);
        }
    }

    fn write_frames(&mut self, count: usize) {
        if self.failed || count == 0 {
            return;
        }
        let channels = if self.stereo { 2 } else { 1 };
        let mut bytes = Vec::with_capacity(count * channels * 2);
        if self.stereo {
            for _ in 0..count {
                let left = self.mic_buf.pop_front().unwrap_or(0);
                let right = self.sys_buf.pop_front().unwrap_or(0);
                bytes.extend_from_slice(&left.to_le_bytes());
                bytes.extend_from_slice(&right.to_le_bytes());
            }
        } else {
            for _ in 0..count {
                let sample = self.sys_buf.pop_front().unwrap_or(0);
                bytes.extend_from_slice(&sample.to_le_bytes());
            }
        }
        if let Err(err) = self.writer.write_all(&bytes) {
            tracing::warn!("Meeting recording write failed: {err}");
            self.failed = true;
            return;
        }
        self.written_frames += count as u64;
    }

    /// Finalizes the RIFF/WAVE header and returns the RAII [`TempRecording`], or `None` if
    /// no audio was recorded or a disk error occurred.
    pub(super) fn finish(mut self) -> Option<TempRecording> {
        if !self.failed {
            let remaining = if self.stereo {
                self.mic_buf.len().max(self.sys_buf.len())
            } else {
                self.sys_buf.len()
            };
            if remaining > 0 {
                self.write_frames(remaining);
            }
        }
        if self.failed || self.written_frames == 0 {
            return None;
        }
        let channels: u16 = if self.stereo { 2 } else { 1 };
        let data_bytes = self
            .written_frames
            .saturating_mul(u64::from(channels))
            .saturating_mul(2);
        let Ok(data_bytes_u32) = u32::try_from(data_bytes) else {
            return None;
        };
        let header = build_wav_header(channels, data_bytes_u32);
        let finalize_res = (|| -> std::io::Result<File> {
            self.writer.flush()?;
            let mut file = self.writer.into_inner().map_err(|e| e.into_error())?;
            file.seek(SeekFrom::Start(0))?;
            file.write_all(&header)?;
            file.flush()?;
            Ok(file)
        })();
        match finalize_res {
            Ok(file) => Some(TempRecording(std::sync::Mutex::new(file))),
            Err(err) => {
                tracing::warn!("Meeting recording finalize failed: {err}");
                None
            }
        }
    }
}

fn build_wav_header(channels: u16, data_bytes: u32) -> [u8; WAV_HEADER_BYTES] {
    let byte_rate = SAMPLE_RATE * u32::from(channels) * 2;
    let block_align = channels * 2;
    let riff_size = 36u32.saturating_add(data_bytes);
    let mut header = [0u8; WAV_HEADER_BYTES];
    header[0..4].copy_from_slice(b"RIFF");
    header[4..8].copy_from_slice(&riff_size.to_le_bytes());
    header[8..12].copy_from_slice(b"WAVE");
    header[12..16].copy_from_slice(b"fmt ");
    header[16..20].copy_from_slice(&16u32.to_le_bytes());
    header[20..22].copy_from_slice(&1u16.to_le_bytes()); // PCM
    header[22..24].copy_from_slice(&channels.to_le_bytes());
    header[24..28].copy_from_slice(&SAMPLE_RATE.to_le_bytes());
    header[28..32].copy_from_slice(&byte_rate.to_le_bytes());
    header[32..34].copy_from_slice(&block_align.to_le_bytes());
    header[34..36].copy_from_slice(&16u16.to_le_bytes()); // bits per sample
    header[36..40].copy_from_slice(b"data");
    header[40..44].copy_from_slice(&data_bytes.to_le_bytes());
    header
}

/// Exports the temporary WAV recording to `dest`.
///
/// On macOS, `.m4a` targets are converted with `/usr/bin/afconvert -f m4af -d aac`. If
/// `afconvert` fails, this falls back to copying a `.wav` file alongside the requested name.
/// Returns the actual path written.
pub(super) fn export_to_path(recording: &TempRecording, dest: &Path) -> Result<PathBuf, String> {
    let mut src = recording.0.lock().map_err(|_| "recording busy")?;
    src.rewind().map_err(|e| e.to_string())?;
    // Never truncate a previous export if encoding or copying fails.
    let dir = dest.parent().ok_or("missing export directory")?;
    let mut tmp = tempfile::NamedTempFile::new_in(dir).map_err(|e| e.to_string())?;
    #[cfg(target_os = "macos")]
    if dest
        .extension()
        .is_some_and(|ext| ext.eq_ignore_ascii_case(std::ffi::OsStr::new("m4a")))
    {
        let status = std::process::Command::new("/usr/bin/afconvert")
            .args(["-f", "m4af", "-d", "aac", "/dev/stdin"])
            .stdin(src.try_clone().map_err(|e| e.to_string())?)
            .arg(tmp.path())
            .status();
        if status.is_ok_and(|s| s.success()) && fs::metadata(tmp.path()).is_ok_and(|m| m.len() > 0)
        {
            tmp.persist(dest).map_err(|e| e.error.to_string())?;
            return Ok(dest.to_owned());
        }
        tracing::warn!("Meeting audio conversion failed, exporting WAV instead");
        let fallback = dest.with_extension("wav");
        src.rewind().map_err(|e| e.to_string())?;
        let mut wav = tempfile::NamedTempFile::new_in(dir).map_err(|e| e.to_string())?;
        std::io::copy(&mut *src, &mut wav).map_err(|e| e.to_string())?;
        // The fallback name wasn't selected in the dialog.
        wav.persist_noclobber(&fallback)
            .map_err(|e| e.error.to_string())?;
        return Ok(fallback);
    }
    std::io::copy(&mut *src, &mut tmp).map_err(|e| e.to_string())?;
    tmp.persist(dest).map_err(|e| e.error.to_string())?;
    Ok(dest.to_owned())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn read_recording(recording: &TempRecording) -> Vec<u8> {
        use std::io::Read;
        let mut file = recording.0.lock().unwrap();
        file.rewind().unwrap();
        let mut bytes = Vec::new();
        file.read_to_end(&mut bytes).unwrap();
        bytes
    }

    #[test]
    fn interrupted_and_finished_recordings_leave_no_scratch_files() {
        let dir = tempfile::tempdir().unwrap();
        for finish in [false, true] {
            let mut rec = WavRecorder::create(dir.path(), false).unwrap();
            rec.push(false, 0, &[0.25; 1600]);
            #[cfg(unix)]
            assert_eq!(fs::read_dir(dir.path()).unwrap().count(), 0);
            if finish {
                drop(rec.finish().unwrap());
            } else {
                drop(rec);
            }
            assert_eq!(fs::read_dir(dir.path()).unwrap().count(), 0);
        }
    }

    fn parse_wav_frames(bytes: &[u8]) -> (u16, u32, Vec<i16>) {
        assert!(bytes.len() >= WAV_HEADER_BYTES);
        assert_eq!(&bytes[0..4], b"RIFF");
        assert_eq!(&bytes[8..12], b"WAVE");
        let channels = u16::from_le_bytes([bytes[22], bytes[23]]);
        let rate = u32::from_le_bytes([bytes[24], bytes[25], bytes[26], bytes[27]]);
        let data_bytes = u32::from_le_bytes([bytes[40], bytes[41], bytes[42], bytes[43]]) as usize;
        assert_eq!(bytes.len(), WAV_HEADER_BYTES + data_bytes);
        let samples = bytes[WAV_HEADER_BYTES..]
            .chunks_exact(2)
            .map(|c| i16::from_le_bytes([c[0], c[1]]))
            .collect();
        (channels, rate, samples)
    }

    #[test]
    fn stereo_wav_keeps_mic_left_and_system_right_aligned_across_gaps_and_deletes_on_drop() {
        let dir = tempfile::tempdir().unwrap();
        let mut rec = WavRecorder::create(dir.path(), true).unwrap();
        // Mic speaks at 0..100 ms; system is silent until 300..400 ms (gap > 100 ms).
        rec.push(true, 0, &vec![0.5; 1600]);
        rec.push(false, 300, &vec![-0.25; 1600]);
        let temp = rec.finish().unwrap();
        let bytes = read_recording(&temp);
        let (channels, rate, samples) = parse_wav_frames(&bytes);
        assert_eq!(channels, 2);
        assert_eq!(rate, 16_000);
        // 400 ms total = 6400 stereo frames = 12800 samples.
        assert_eq!(samples.len(), 6400 * 2);
        // Frame 0: Left (mic) = ~16384, Right (sys) = 0.
        assert!((samples[0] - 16384).abs() <= 1);
        assert_eq!(samples[1], 0);
        // Frame 3200 (200 ms): both channels silent.
        assert_eq!(samples[3200 * 2], 0);
        assert_eq!(samples[3200 * 2 + 1], 0);
        // Frame 4800 (300 ms): Left (mic) = 0, Right (sys) = ~-8192.
        assert_eq!(samples[4800 * 2], 0);
        assert!((samples[4800 * 2 + 1] + 8192).abs() <= 1);

        // Export to WAV works on all platforms.
        let wav_dest = dir.path().join("exported.wav");
        let saved_wav = export_to_path(&temp, &wav_dest).unwrap();
        assert_eq!(saved_wav, wav_dest);
        assert_eq!(fs::read(&wav_dest).unwrap(), bytes);

        // On macOS, export to M4A via afconvert produces a non-empty file.
        #[cfg(target_os = "macos")]
        {
            let m4a_dest = dir.path().join("exported.m4a");
            let saved_m4a = export_to_path(&temp, &m4a_dest).unwrap();
            assert_eq!(saved_m4a, m4a_dest);
            assert!(fs::metadata(&m4a_dest).unwrap().len() > 0);
        }

        drop(temp);
        assert_eq!(fs::read(&wav_dest).unwrap(), bytes);
    }

    #[test]
    fn mono_wav_records_system_only_when_mic_is_off() {
        let dir = tempfile::tempdir().unwrap();
        let mut rec = WavRecorder::create(dir.path(), false).unwrap();
        rec.push(true, 0, &vec![0.9; 1600]); // ignored in mono mode
        rec.push(false, 0, &vec![0.25; 1600]);
        let temp = rec.finish().unwrap();
        let bytes = read_recording(&temp);
        let (channels, rate, samples) = parse_wav_frames(&bytes);
        assert_eq!(channels, 1);
        assert_eq!(rate, 16_000);
        assert_eq!(samples.len(), 1600);
        assert!((samples[0] - 8192).abs() <= 1);
    }
}
