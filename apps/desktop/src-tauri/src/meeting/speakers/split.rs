//! Look for a change of voice at a quiet point inside a capture chunk.
//! Window overlap is only for analysis. Each cut belongs to the following turn.
use super::cosine;

// Durations below are in 10 ms frames of 16 kHz mono audio.
const FRAME: usize = 160;
const SECOND: usize = 100;
const WINDOW: usize = 180;
const MAX_PROBES: usize = 12;
const MAX_CUTS: usize = 5;

struct Gap {
    middle: usize,
    length: usize,
}

fn candidates(pcm: &[f32]) -> Vec<Gap> {
    let power: Vec<_> = pcm
        .chunks_exact(FRAME)
        .map(|frame| frame.iter().map(|x| x * x).sum::<f32>() / FRAME as f32)
        .collect();
    if power.iter().any(|p| !p.is_finite()) {
        return Vec::new();
    }

    // Match the capture floor, or a drop of 18 dB relative to the quieter
    // side. A loud voice alone shouldn't make the next voice look silent.
    let quiet: Vec<_> = power
        .iter()
        .enumerate()
        .map(|(i, &p)| {
            let before = power[i.saturating_sub(SECOND)..i].iter().sum::<f32>();
            let after = power[i + 1..(i + 1 + SECOND).min(power.len())]
                .iter()
                .sum::<f32>();
            p <= (0.002_f32 * 0.002).max(before.min(after) / SECOND as f32 / 64.)
        })
        .collect();

    let mut gaps = Vec::new();
    let mut end = 0;
    for run in quiet.chunk_by(|a, b| a == b) {
        let start = end;
        end += run.len();
        if !run[0] || run.len() < 4 || start == 0 || end == quiet.len() {
            continue;
        }
        let middle = start + run.len() / 2;
        if middle < SECOND || quiet.len() - middle < SECOND {
            continue;
        }
        // A few clicks or a mostly silent tail are poor speaker evidence.
        let active = |frames: &[bool]| frames.iter().filter(|&&q| !q).count();
        if active(&quiet[middle.saturating_sub(WINDOW)..middle]) >= SECOND / 2
            && active(&quiet[middle..(middle + WINDOW).min(quiet.len())]) >= SECOND / 2
        {
            gaps.push(Gap {
                middle,
                length: run.len(),
            });
        }
    }
    gaps
}

pub(super) fn detect(pcm: &[f32], mut embed: impl FnMut(&[f32]) -> Option<Vec<f32>>) -> Vec<usize> {
    if pcm.len() < 2 * SECOND * FRAME {
        return Vec::new();
    }
    // Spend the bounded model budget on distinct, well-separated pauses first.
    let mut gaps = candidates(pcm);
    gaps.sort_by_key(|gap| std::cmp::Reverse(gap.length));
    let mut probed = Vec::new();
    let mut changes = Vec::new();
    for gap in gaps {
        let at = gap.middle;
        if probed.iter().any(|&other| at.abs_diff(other) < 35) {
            continue;
        }
        if probed.len() == MAX_PROBES {
            break;
        }
        probed.push(at);
        let cut = at * FRAME;
        let Some(left) = embed(&pcm[cut.saturating_sub(WINDOW * FRAME)..cut]) else {
            continue;
        };
        let Some(right) = embed(&pcm[cut..(cut + WINDOW * FRAME).min(pcm.len())]) else {
            continue;
        };
        let similarity = cosine(&left, &right);
        // Stay below the new-speaker threshold. Require stronger separation
        // for brief dips that could just be the space between syllables.
        let threshold = if gap.length < 10 { 0.22 } else { 0.26 };
        if similarity < threshold {
            changes.push((at, similarity));
        }
    }

    // Overlapping probes can see the same change. Keep the strongest evidence
    // first, then return chronological sample offsets for contiguous slicing.
    changes.sort_by(|a, b| a.1.total_cmp(&b.1));
    let mut cuts = Vec::new();
    for (at, _) in changes {
        let cut = at * FRAME;
        if cuts.iter().all(|&other| cut.abs_diff(other) >= 120 * FRAME) {
            cuts.push(cut);
            if cuts.len() == MAX_CUTS {
                break;
            }
        }
    }
    cuts.sort_unstable();
    cuts
}
