//! Keep each source on its own clock. A callback gap must not splice unrelated speech.
use super::Packet;

const RATE: usize = 16;
const FRAME: usize = 20 * RATE;
const MAX: usize = 25_000 * RATE;
const LOOK_BACK: usize = 5_000 * RATE;
const QUIET_FRAMES: usize = 5;
const PAD: usize = 150 * RATE;
const PAUSE: usize = 760 * RATE;

fn active(frame: &[f32]) -> bool {
    frame.iter().map(|x| x * x).sum::<f32>() > FRAME as f32 * 0.002 * 0.002
}

/// Prefer a brief pause to cutting through a word. Keep a second on the
/// right so the remainder is not just a few frames when capture stops.
fn pause_before_limit(pcm: &[f32]) -> Option<usize> {
    let start = MAX - LOOK_BACK;
    let mut quiet = 0;
    for (idx, frame) in pcm[start..MAX - 1000 * RATE]
        .rchunks_exact(FRAME)
        .enumerate()
    {
        quiet = if active(frame) { 0 } else { quiet + 1 };
        if quiet == QUIET_FRAMES {
            return Some(MAX - 1000 * RATE - (idx + 1 - QUIET_FRAMES / 2) * FRAME);
        }
    }
    None
}

pub(super) struct Chunk {
    pub mic: bool,
    pub pcm: Vec<f32>,
    pub start_ms: u64,
}

pub(super) struct Track {
    mic: bool,
    pcm: Vec<f32>,
    start: u64,
    first: Option<usize>,
    last: usize,
    scanned: usize,
}

impl Track {
    pub fn new(mic: bool) -> Self {
        Self {
            mic,
            pcm: Vec::new(),
            start: 0,
            first: None,
            last: 0,
            scanned: 0,
        }
    }

    fn cut(&mut self, hard: bool, send: &mut impl FnMut(Chunk)) {
        if let Some(first) = self.first {
            let from = first.saturating_sub(PAD);
            let to = if hard {
                self.pcm.len()
            } else {
                (self.last + PAD).min(self.pcm.len())
            };
            if self.last - first >= 300 * RATE {
                send(Chunk {
                    mic: self.mic,
                    start_ms: self.start + (from / RATE) as u64,
                    pcm: self.pcm[from..to].to_vec(),
                });
            }
        }
        self.start += (self.pcm.len() / RATE) as u64;
        self.pcm.clear();
        self.first = None;
        self.last = 0;
        self.scanned = 0;
    }

    pub fn feed(&mut self, at_ms: u64, mut pcm: &[f32], send: &mut impl FnMut(Chunk)) {
        let expected = self.start + (self.pcm.len() / RATE) as u64;
        if self.pcm.is_empty() || expected.abs_diff(at_ms) > 200 {
            self.cut(false, send);
            self.start = at_ms;
        }
        while !pcm.is_empty() {
            let n = (FRAME - (self.pcm.len() - self.scanned)).min(pcm.len());
            self.pcm.extend_from_slice(&pcm[..n]);
            pcm = &pcm[n..];
            if self.pcm.len() - self.scanned != FRAME {
                break;
            }
            // Cheap boundary detector only. The speech provider still filters non-speech.
            if active(&self.pcm[self.scanned..]) {
                self.first.get_or_insert(self.scanned);
                self.last = self.pcm.len();
            }
            self.scanned += FRAME;
            if self.scanned == MAX {
                if let Some(boundary) = pause_before_limit(&self.pcm) {
                    let tail = self.pcm.split_off(boundary);
                    self.cut(true, send);
                    // Process the retained frames on their original clock. The
                    // tail is shorter than MAX so this cannot recurse again.
                    self.feed(self.start, &tail, send);
                } else {
                    self.cut(true, send);
                }
            } else if self.first.is_some() && self.scanned - self.last >= PAUSE {
                self.cut(false, send);
            } else if self.first.is_none() && self.scanned >= 2000 * RATE {
                self.pcm.drain(..1800 * RATE);
                self.start += 1800;
                self.scanned -= 1800 * RATE;
            }
        }
    }
    pub fn finish(&mut self, send: &mut impl FnMut(Chunk)) {
        self.cut(false, send);
    }
}

pub(super) fn accept(
    tracks: &mut [Track; 2],
    packet: Packet,
    send: &mut impl FnMut(Chunk),
) -> bool {
    match packet {
        Packet::Failed => false,
        Packet::Samples { mic, pcm, at_ms } => {
            tracks[usize::from(mic)].feed(at_ms, &pcm, send);
            true
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn late_pause_splits_before_the_limit_and_keeps_the_tail_on_its_clock() {
        let mut pcm = vec![0.25; 28_000 * RATE];
        pcm[22_000 * RATE..22_120 * RATE].fill(0.);
        pcm[23_500 * RATE..23_540 * RATE].fill(0.); // too short
        pcm[24_000 * RATE..].fill(0.4);
        let mut track = Track::new(false);
        let mut out = Vec::new();
        for (i, part) in pcm.chunks(377).enumerate() {
            track.feed(500 + (i * 377 / RATE) as u64, part, &mut |c| out.push(c));
        }
        track.finish(&mut |c| out.push(c));
        assert_eq!(out.len(), 2);
        assert!((22_000 * RATE..22_120 * RATE).contains(&out[0].pcm.len()));
        assert_eq!(out[1].start_ms, 500 + (out[0].pcm.len() / RATE) as u64);
        assert_eq!([out[0].pcm.as_slice(), out[1].pcm.as_slice()].concat(), pcm);
    }

    #[test]
    fn long_speech_is_contiguous_and_bounded_on_uneven_callbacks() {
        let mut track = Track::new(false);
        let mut out = Vec::new();
        for (i, pcm) in vec![0.2; 51_000 * RATE].chunks(377).enumerate() {
            track.feed(100 + (i * 377 / RATE) as u64, pcm, &mut |c| out.push(c));
        }
        track.finish(&mut |c| out.push(c));
        assert_eq!(
            out.iter()
                .map(|c| (c.start_ms, c.pcm.len() / RATE))
                .collect::<Vec<_>>(),
            [(100, 25000), (25100, 25000), (50100, 1000)]
        );
    }
    #[test]
    fn short_noise_is_discarded_and_a_brief_pause_stays_inside_a_turn() {
        let mut t = Track::new(true);
        let mut out = Vec::new();
        let mut now = 0;
        for (ms, level) in [
            (100, 0.1),
            (5000, 0.),
            (400, 0.1),
            (500, 0.),
            (600, 0.1),
            (800, 0.),
        ] {
            t.feed(now, &vec![level; ms * RATE], &mut |c| out.push(c));
            now += ms as u64;
        }
        assert_eq!(out.len(), 1);
        assert_eq!(out[0].start_ms, 4950);
        assert_eq!(out[0].pcm.len(), 1800 * RATE);
        assert!(out[0].mic);
    }
    #[test]
    fn missing_callbacks_preserve_the_gap_and_flush_the_tail() {
        let mut t = Track::new(false);
        let mut out = Vec::new();
        for at in [0, 5400] {
            t.feed(at, &[0.1; 8000], &mut |c| out.push(c));
        }
        t.finish(&mut |c| out.push(c));
        assert_eq!(
            out.iter().map(|c| c.start_ms).collect::<Vec<_>>(),
            [0, 5400]
        );
    }
}
