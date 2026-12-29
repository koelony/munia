//! Convert interleaved input to mono 16 kHz without rounding every callback
//! down to a whole number of samples. At 44.1 kHz that would drift over time.
use cpal::{FromSample, Sample};

const RATE: u32 = 16_000;

pub(super) struct Mono16k {
    rate: u32,
    channels: usize,
    weight: u32,
    sum: f32,
}

impl Mono16k {
    pub(super) fn new(rate: u32, channels: u16) -> Option<Self> {
        if !(8_000..=384_000).contains(&rate) || !(1..=64).contains(&channels) {
            return None;
        }
        Some(Self {
            rate,
            channels: channels.into(),
            weight: 0,
            sum: 0.0,
        })
    }

    pub(super) fn convert<T: Sample>(&mut self, data: &[T]) -> Option<Vec<f32>>
    where
        f32: FromSample<T>,
    {
        let frames = data.len() / self.channels;
        if !data.len().is_multiple_of(self.channels) || frames > self.rate as usize {
            return None;
        }
        let mut pcm = Vec::with_capacity((frames * RATE as usize).div_ceil(self.rate as usize));
        for frame in data.chunks_exact(self.channels) {
            let value =
                frame.iter().map(|&s| s.to_sample::<f32>()).sum::<f32>() / self.channels as f32;
            if !value.is_finite() {
                return None;
            }
            // Integrate over one output sample. In these units each input
            // frame spans RATE ticks and each output spans self.rate ticks.
            let mut remaining = RATE;
            while remaining != 0 {
                let ticks = remaining.min(self.rate - self.weight);
                self.sum += value * ticks as f32;
                self.weight += ticks;
                remaining -= ticks;
                if self.weight == self.rate {
                    pcm.push((self.sum / self.rate as f32).clamp(-1.0, 1.0));
                    self.weight = 0;
                    self.sum = 0.0;
                }
            }
        }
        Some(pcm)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn uneven_stereo_callbacks_match_a_single_buffer() {
        let data: Vec<i16> = (0..44_100)
            .flat_map(|i| [(i % 4096) as i16, 16384])
            .collect();
        let expected = Mono16k::new(44_100, 2).unwrap().convert(&data).unwrap();
        let mut stream = Mono16k::new(44_100, 2).unwrap();
        let actual: Vec<f32> = data
            .chunks(512)
            .flat_map(|part| stream.convert(part).unwrap())
            .collect();
        assert_eq!(actual.len(), 16_000);
        assert_eq!(actual, expected);
        assert!((actual[0] - 0.25).abs() < 0.001);
    }

    #[test]
    fn supports_headsets_and_rejects_bad_buffers() {
        let mut stream = Mono16k::new(8000, 1).unwrap();
        assert_eq!(
            stream.convert(&[0.25f32, -0.5]).unwrap(),
            [0.25, 0.25, -0.5, -0.5]
        );
        assert!(stream.convert(&[f32::NAN]).is_none());
        assert!(stream.convert(&[0i16; 8001]).is_none());
        assert!(Mono16k::new(0, 1).is_none());
        assert!(Mono16k::new(48_000, 0).is_none());
        assert!(Mono16k::new(48_000, 2).unwrap().convert(&[0i16]).is_none());
    }
}
