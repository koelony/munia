//! Optional, session-local WeSpeaker clustering. We never download a voice model
//! or keep embeddings across meetings. An unrecognised model leaves source labels intact.
use crate::stt::mvad::{self, MvadGate};
use ort::{session::Session, value::TensorRef};
use sha2::{Digest, Sha256};

mod split;

pub(super) struct Speakers {
    model: Session,
    // A label only has meaning together with its source.
    system: Clusters,
    microphone: Clusters,
}
#[derive(Default)]
struct Clusters(Vec<Vec<f32>>);

fn cosine(a: &[f32], b: &[f32]) -> f32 {
    // All embeddings and centroids are unit vectors.
    a.iter().zip(b).map(|(x, y)| x * y).sum()
}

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
            .map(|(i, c)| (i, cosine(c, &v)))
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
            system: Clusters::default(),
            microphone: Clusters::default(),
        })
    }

    /// Internal sample offsets only. Probing either source never trains its centroids.
    pub(super) fn split(&mut self, pcm: &[f32]) -> Vec<usize> {
        split::detect(pcm, |window| self.embed(window))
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

    pub fn assign(&mut self, v: Vec<f32>, mic: bool) -> Option<usize> {
        if mic {
            self.microphone.assign(v)
        } else {
            self.system.assign(v)
        }
    }
}

#[cfg(test)]
mod tests;
