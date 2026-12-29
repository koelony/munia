//! Optional, session-local WeSpeaker clustering. We never download a voice model
//! or keep embeddings across meetings. An unrecognised model leaves source labels intact.
use crate::stt::mvad::{self, MvadGate};
use ort::{session::Session, value::TensorRef};
use sha2::{Digest, Sha256};

pub(super) struct Speakers {
    model: Session,
    clusters: Clusters,
}
#[derive(Default)]
struct Clusters(Vec<Vec<f32>>);

fn normalize(mut v: Vec<f32>) -> Option<Vec<f32>> {
    let norm = v.iter().map(|x| x * x).sum::<f32>().sqrt();
    if !norm.is_finite() || norm < 1e-6 {
        return None;
    }
    for x in &mut v {
        *x /= norm;
    }
    Some(v)
}

impl Clusters {
    fn assign(&mut self, v: Vec<f32>) -> Option<usize> {
        let (id, score) = self
            .0
            .iter()
            .enumerate()
            .map(|(i, c)| (i, c.iter().zip(&v).map(|(a, b)| a * b).sum::<f32>()))
            .max_by(|a, b| a.1.total_cmp(&b.1))
            .unwrap_or((0, -1.));
        if score >= 0.45 {
            let center = &mut self.0[id];
            let next = center
                .iter()
                .zip(v)
                .map(|(a, b)| 0.8 * a + 0.2 * b)
                .collect();
            *center = normalize(next)?;
            Some(id + 1)
        } else if score < 0.30 && self.0.len() < 8 {
            self.0.push(v);
            Some(self.0.len())
        } else {
            // Ambiguous or over capacity. Never force a label.
            None
        }
    }
}

impl Speakers {
    pub fn from_env() -> Option<Self> {
        let path = std::env::var_os("MUNIA_MEETING_WESPEAKER")?;
        let file = std::fs::File::open(path).ok()?;
        if !file.metadata().ok()?.is_file() || file.metadata().ok()?.len() != 26534127 {
            return None;
        }
        use std::io::Read;
        let mut bytes = Vec::new();
        file.take(26534128).read_to_end(&mut bytes).ok()?;
        if format!("{:x}", Sha256::digest(&bytes))
            != "9fea6516d7ad6bf0a76c7689f5a49b65d330fad6dde96c91bb4435ffbfe056a1"
        {
            return None;
        }
        let model = Session::builder(MvadGate::shared_env().ok()?)
            .ok()?
            .with_intra_threads(1)
            .ok()?
            .with_inter_threads(1)
            .ok()?
            .commit_from_memory(&bytes)
            .ok()?;
        Some(Self {
            model,
            clusters: Clusters::default(),
        })
    }
    pub fn embed(&mut self, pcm: &[f32]) -> Option<Vec<f32>> {
        if pcm.len() < 16_000 {
            return None;
        }
        let samples = mvad::float_pcm_to_int16_scale_16k(pcm, 16_000);
        let frames = mvad::extract_kaldi_fbank(&samples);
        let mut mean = [0.; 80];
        for frame in &frames {
            for (m, value) in mean.iter_mut().zip(frame) {
                *m += value / frames.len() as f64;
            }
        }
        let data = frames
            .iter()
            .flat_map(|frame| frame.iter().zip(mean).map(|(x, m)| (x - m) as f32))
            .collect::<Vec<_>>();
        let input =
            TensorRef::from_array_view(([1usize, frames.len(), 80], data.as_slice())).ok()?;
        let output = self.model.run(ort::inputs![input]).ok()?;
        let (_, vector) = output[0].try_extract_tensor::<f32>().ok()?;
        normalize(vector.to_vec())
    }
    pub fn assign(&mut self, v: Vec<f32>) -> Option<usize> {
        self.clusters.assign(v)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn separate_voices_rejoin_and_uncertain_matches_are_not_forced() {
        let mut speakers = Clusters::default();
        assert_eq!(speakers.assign(vec![1., 0., 0.]), Some(1));
        assert_eq!(speakers.assign(vec![0., 1., 0.]), Some(2));
        assert_eq!(speakers.assign(vec![1., 0., 0.]), Some(1));
        assert_eq!(speakers.assign(vec![0.36, 0., 0.933]), None);
        assert!(normalize(vec![0., 0.]).is_none());
        assert!(normalize(vec![f32::NAN]).is_none());
    }
    #[test]
    #[ignore = "requires the optional local WeSpeaker model"]
    fn onnx_turn_matches_itself() {
        let mut speakers = Speakers::from_env().unwrap();
        let wav =
            include_bytes!("../../../../../evals/speech/yue/audio/common-voice/sp-yue-cv-001.wav");
        let (bytes, rate) = mvad::parse_wav_pcm16_mono(wav).unwrap();
        let pcm = mvad::pcm_le_to_int16_scale_16k(&bytes, rate)
            .iter()
            .map(|s| (*s / 32768.) as f32)
            .collect::<Vec<_>>();
        for _ in 0..2 {
            let vector = speakers.embed(&pcm).unwrap();
            assert_eq!(speakers.assign(vector), Some(1));
        }
    }
}
