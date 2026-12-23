use std::{fs::File, io::Read, path::Path};

use anyhow::{ensure, Context, Result};
use koel_connect::SecretKey;

use crate::stt::vocabulary::Term;

pub const SAMPLE_RATE: u32 = 16_000;
pub const MAX_WAV_SECONDS: usize = 30;
pub const MAX_PCM_BYTES: usize = SAMPLE_RATE as usize * 2 * MAX_WAV_SECONDS;
pub const WAV_HEADER_BYTES: usize = 44;
const DICTIONARY_CHUNK: &[u8] = b"kdic";
const MAX_DICTIONARY_BYTES: usize = 8192;
const MAX_DICTIONARY_WORDS: usize = 200;
const _: () = assert!(
    WAV_HEADER_BYTES + MAX_PCM_BYTES + 8 + MAX_DICTIONARY_BYTES <= koel_connect::MAX_PAYLOAD_BYTES
);
// WAVE, 16-byte fmt chunk, PCM mono, 16 kHz, 32 kB/s, 2 bytes/frame, 16 bits, data.
const WAV_FORMAT: &[u8] = b"WAVEfmt \x10\0\0\0\x01\0\x01\0\x80\x3e\0\0\0\x7d\0\0\x02\0\x10\0data";

pub fn read_identity(path: &Path) -> Result<SecretKey> {
    let mut file = File::open(path).with_context(|| format!("open identity {}", path.display()))?;
    let metadata = file.metadata()?;
    ensure!(
        metadata.is_file() && metadata.len() == 32,
        "expected a 32-byte identity file"
    );
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        ensure!(
            metadata.permissions().mode() & 0o077 == 0,
            "identity file must be owner-only (chmod 600)"
        );
    }
    let mut secret = [0; 32];
    file.read_exact(&mut secret)?;
    Ok(SecretKey::from_bytes(&secret))
}

pub fn canonical_pcm(wav: &[u8]) -> Option<&[u8]> {
    pcm_before(wav, wav.len())
}

/// The samples of a canonical header whose audio ends at `end`. The RIFF size covers all of `wav`.
fn pcm_before(wav: &[u8], end: usize) -> Option<&[u8]> {
    let pcm = wav.get(WAV_HEADER_BYTES..end)?;
    if pcm.is_empty() || pcm.len() > MAX_PCM_BYTES || pcm.len() % 2 != 0 {
        return None;
    }
    (wav[..4] == *b"RIFF"
        && wav[4..8] == (wav.len() as u32 - 8).to_le_bytes()
        && &wav[8..40] == WAV_FORMAT
        && wav[40..44] == (pcm.len() as u32).to_le_bytes())
    .then_some(pcm)
}

/// The samples of a speech request, and the words sent after them ([`with_dictionary`]).
pub fn speech_request(wav: &[u8]) -> Option<(&[u8], Vec<Term>)> {
    #[derive(serde::Deserialize)]
    #[serde(deny_unknown_fields)]
    struct Dictionary {
        words: Vec<Term>,
    }
    let size = |at: usize| -> Option<usize> {
        let bytes = wav.get(at..at + 4)?;
        Some(u32::from_le_bytes(bytes.try_into().ok()?) as usize)
    };
    let end = WAV_HEADER_BYTES.checked_add(size(40)?)?;
    if end >= wav.len() {
        return canonical_pcm(wav).map(|pcm| (pcm, Vec::new()));
    }
    let pcm = pcm_before(wav, end)?;
    let length = size(end + 4)?;
    let start = end + 8;
    if &wav[end..end + 4] != DICTIONARY_CHUNK
        || length > MAX_DICTIONARY_BYTES
        || wav.len() != start + length.next_multiple_of(2)
    {
        return None;
    }
    let dictionary: Dictionary = serde_json::from_slice(&wav[start..start + length]).ok()?;
    (dictionary.words.len() <= MAX_DICTIONARY_WORDS).then_some((pcm, dictionary.words))
}

/// Adds the words to expect after the audio, as one `kdic` RIFF chunk of UTF-8 JSON. They go in the
/// body because request headers can end up in logs. Only for hosts that advertise
/// `speech_dictionary`: others accept the canonical WAV alone.
pub fn with_dictionary(mut wav: Vec<u8>, terms: &[Term]) -> Vec<u8> {
    let terms = crate::stt::vocabulary::bounded(terms);
    let json = serde_json::json!({ "words": terms }).to_string();
    wav.extend_from_slice(DICTIONARY_CHUNK);
    wav.extend_from_slice(&(json.len() as u32).to_le_bytes());
    wav.extend_from_slice(json.as_bytes());
    // RIFF pads an odd-sized chunk with one byte.
    wav.resize(wav.len().next_multiple_of(2), 0);
    let size = (wav.len() - 8) as u32;
    wav[4..8].copy_from_slice(&size.to_le_bytes());
    wav
}

/// A real speech burst padded to the requested chunk duration. A sine wave fails mVAD.
#[cfg(test)]
pub(crate) fn speech_fixture(seconds: u32) -> Vec<u8> {
    let (samples, rate) = crate::stt::mvad::parse_wav_pcm16_mono(include_bytes!(
        "../tests/fixtures/mvad/speech_en.wav"
    ))
    .unwrap();
    assert_eq!(rate, SAMPLE_RATE);
    let mut pcm = vec![0; SAMPLE_RATE as usize * 2];
    pcm.extend(samples);
    pcm.resize((seconds * SAMPLE_RATE * 2) as usize, 0);
    pcm
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::stt::whisper_compat::WhisperCompatProvider;

    #[test]
    fn accepts_munia_wav_up_to_exactly_thirty_seconds() {
        let pcm = vec![17; MAX_PCM_BYTES];
        let wav = WhisperCompatProvider::build_wav(&pcm, SAMPLE_RATE);
        assert_eq!(canonical_pcm(&wav), Some(pcm.as_slice()));
        for invalid_len in [0, 1, MAX_PCM_BYTES + 2] {
            let wav = WhisperCompatProvider::build_wav(&vec![0; invalid_len], SAMPLE_RATE);
            assert!(canonical_pcm(&wav).is_none());
        }
    }

    #[test]
    fn a_speech_request_returns_the_audio_and_the_words_after_it() {
        let wav = WhisperCompatProvider::build_wav(&[3; 12], SAMPLE_RATE);
        assert_eq!(speech_request(&wav), Some((&[3; 12][..], vec![])));
        let claude = |hint: &str| Term {
            pronunciation: Some(hint.into()),
            ..Term::from("Claude")
        };
        // One JSON length is odd and gets a padding byte.
        for terms in [
            vec![claude("claw-ed"), "詞".into()],
            vec![claude("claw-edd")],
        ] {
            let sent = with_dictionary(wav.clone(), &terms);
            assert!(canonical_pcm(&sent).is_none());
            assert_eq!(speech_request(&sent), Some((&[3; 12][..], terms)));
            for index in [0, 4, 8, 40, 56, 60, 64] {
                let mut damaged = sent.clone();
                damaged[index] ^= 1;
                assert!(speech_request(&damaged).is_none(), "byte {index}");
            }
            for cut in [44, 58, sent.len() - 2] {
                assert!(speech_request(&sent[..cut]).is_none());
            }
        }
        let raw = |json: &str| {
            let mut sent = wav.clone();
            sent.extend_from_slice(b"kdic");
            sent.extend_from_slice(&(json.len() as u32).to_le_bytes());
            sent.extend_from_slice(json.as_bytes());
            sent.resize(sent.len().next_multiple_of(2), 0);
            let size = (sent.len() - 8) as u32;
            sent[4..8].copy_from_slice(&size.to_le_bytes());
            sent
        };
        assert!(speech_request(&raw(r#"{"words":[]}"#)).is_some());
        assert!(speech_request(&raw(r#"{"words":[],"x":1}"#)).is_none());
        let many = format!(
            r#"{{"words":[{}{{"word":"a"}}]}}"#,
            r#"{"word":"a"},"#.repeat(200)
        );
        assert!(speech_request(&raw(&many)).is_none());
        let large = format!(r#"{{"words":[{{"word":"{}"}}]}}"#, "a".repeat(8192));
        assert!(speech_request(&raw(&large)).is_none());
    }

    #[test]
    fn rejects_bad_sizes_and_noncanonical_format() {
        let wav = WhisperCompatProvider::build_wav(&[0; 12], SAMPLE_RATE);
        for index in [0, 4, 16, 20, 22, 24, 28, 32, 34, 36, 40] {
            let mut damaged = wav.clone();
            damaged[index] ^= 1;
            assert!(canonical_pcm(&damaged).is_none());
        }
        assert!(canonical_pcm(&wav[..43]).is_none());
        assert!(canonical_pcm(&wav[..wav.len() - 2]).is_none());
        let mut trailing = wav;
        trailing.extend([0, 0]);
        assert!(canonical_pcm(&trailing).is_none());
    }
}
