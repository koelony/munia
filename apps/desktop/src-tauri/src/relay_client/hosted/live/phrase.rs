//! Inspect each PCM window once, even when the capture packets split a sample.
use super::{VoiceActivity, MAX_PCM_BYTES, SAMPLE_RATE};
use crate::stt::silence::{
    window_level_db, ABOVE_NOISE_DB, ABSOLUTE_FLOOR_DB, EDGE_IGNORE_MS, MIN_VOICED_MS, WINDOW_MS,
};

const WINDOW: usize = SAMPLE_RATE as usize * 2 * WINDOW_MS as usize / 1000;
const PAUSE: usize = 800 / WINDOW_MS as usize;
const LEAD: usize = 300 / WINDOW_MS as usize;
const EDGE: usize = (EDGE_IGNORE_MS / WINDOW_MS) as usize;
const MIN_VOICE: usize = (MIN_VOICED_MS / WINDOW_MS) as usize;
const STEP: usize = 500 / WINDOW_MS as usize;

#[derive(Default)]
pub(super) struct Phrase {
    pub(super) start: usize,
    levels: Vec<f64>,
    sent: usize,
    checked: usize,
}

impl Phrase {
    /// Returns the exclusive end of a finished piece in the original PCM buffer.
    /// Keep 300 ms of the pause for the next word, without repeating those samples.
    pub(super) fn cut(&mut self, pcm: &[u8]) -> Option<usize> {
        let from = self.start + self.levels.len() * WINDOW;
        let until = pcm.len().min(self.start + MAX_PCM_BYTES);
        for window in pcm[from..until].chunks_exact(WINDOW) {
            self.levels.push(window_level_db(window));
            let n = self.levels.len();
            if n < PAUSE + MIN_VOICE + EDGE || n % 5 != 0 {
                continue;
            }
            // A long rest must not fill the 30-second window and prevent all
            // later phrases from settling. Retain the lead-in to the next word.
            if n * WINDOW == MAX_PCM_BYTES && self.levels.iter().all(|&db| db < -60.0) {
                self.advance(n - LEAD);
                return None;
            }
            let (floor, voice) = self.threshold();
            let quiet = (floor + 8.0).max(voice.min(-38.0));
            let tail = &self.levels[n - PAUSE..];
            // Allow two clicks, but never cut into a new sound.
            let paused = tail[0] < quiet
                && tail.iter().filter(|&&db| db >= quiet).count() <= 2
                && tail[PAUSE - 5..].iter().all(|&db| db < quiet);
            if !paused && n * WINDOW < MAX_PCM_BYTES {
                continue;
            }
            let end = if paused { n - LEAD } else { n };
            if self.levels[EDGE..end - EDGE]
                .iter()
                .filter(|&&db| db >= voice)
                .count()
                < MIN_VOICE
            {
                continue;
            }
            self.advance(end);
            return Some(self.start);
        }
        None
    }

    fn advance(&mut self, windows: usize) {
        self.start += windows * WINDOW;
        self.levels.clear();
        self.sent = 0;
        self.checked = 0;
    }

    fn threshold(&self) -> (f64, f64) {
        let mut levels = self.levels[EDGE..self.levels.len() - EDGE].to_vec();
        let rank = levels.len() / 10;
        let floor = *levels.select_nth_unstable_by(rank, f64::total_cmp).1;
        (floor, (floor + ABOVE_NOISE_DB).max(ABSOLUTE_FLOOR_DB))
    }

    pub(super) fn draft<'a>(&mut self, pcm: &'a [u8]) -> Option<&'a [u8]> {
        let n = self.levels.len();
        if n < STEP * 2 || n < self.sent + STEP || n < self.checked + 5 {
            return None;
        }
        self.checked = n;
        let (_, voice) = self.threshold();
        let new_voice = self.levels[self.sent.max(EDGE)..n - EDGE]
            .iter()
            .filter(|&&db| db >= voice)
            .count();
        if new_voice < MIN_VOICE {
            return None;
        }
        self.sent = n;
        Some(&pcm[self.start..self.start + n * WINDOW])
    }
}

/// After an earlier phrase has passed the voice check, the last word may be
/// shorter than a complete utterance, especially on immediate key release.
pub(super) fn short_ending(tail: &[u8], activity: &VoiceActivity) -> bool {
    let sound = (activity.noise_floor_db + 6.0).max(-60.0);
    tail.chunks_exact(WINDOW)
        .filter(|w| window_level_db(w) >= sound)
        .nth(2)
        .is_some()
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::stt::silence::pcm_tone;

    #[test]
    fn pauses_settle_short_and_normal_speech_but_not_clicks_or_an_interrupted_pause() {
        for duration in [0.08, 0.3, 2.0] {
            let mut pcm = vec![0; LEAD * WINDOW];
            pcm.extend(pcm_tone(0.3, duration, SAMPLE_RATE));
            let spoken = pcm.len();
            pcm.resize(spoken + PAUSE * WINDOW, 0);
            let mut phrase = Phrase::default();
            for stop in (1..pcm.len()).step_by(933) {
                assert_eq!(phrase.cut(&pcm[..stop]), None);
            }
            assert_eq!(phrase.cut(&pcm[..pcm.len() - 1]), None);
            assert_eq!(
                phrase.cut(&pcm),
                (duration > 0.08).then_some(pcm.len() - LEAD * WINDOW)
            );
            assert_eq!(phrase.cut(&pcm), None);
            // The last 100 ms must be quiet, even with only one loud window.
            let end = pcm.len();
            pcm[end - WINDOW..].fill(32);
            assert_eq!(Phrase::default().cut(&pcm), None);
        }
    }

    #[test]
    fn a_long_rest_keeps_the_next_word_in_range() {
        let mut phrase = Phrase::default();
        let mut pcm = vec![0; MAX_PCM_BYTES];
        assert_eq!(phrase.cut(&pcm), None);
        assert_eq!(phrase.start, MAX_PCM_BYTES - LEAD * WINDOW);
        pcm.extend(pcm_tone(0.3, 0.4, SAMPLE_RATE));
        pcm.resize(pcm.len() + PAUSE * WINDOW, 0);
        assert_eq!(phrase.cut(&pcm), Some(pcm.len() - LEAD * WINDOW));
    }

    #[test]
    fn a_continuous_phrase_never_exceeds_one_wav() {
        let mut pcm = vec![0; 4 * SAMPLE_RATE as usize * 2];
        pcm.extend(pcm_tone(0.3, 28.0, SAMPLE_RATE));
        let mut phrase = Phrase::default();
        assert_eq!(phrase.cut(&pcm), Some(MAX_PCM_BYTES));
        assert_eq!(phrase.cut(&pcm), None);
    }
}
