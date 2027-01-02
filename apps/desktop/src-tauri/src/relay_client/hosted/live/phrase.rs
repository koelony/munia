//! Decides where a hold on Koelony Cloud is cut into chunks, one level per 20 ms of audio.
//! Keep the rules in sync with Android's `LivePhrase` and `ChunkPolicy`.
use super::SAMPLE_RATE;
use crate::stt::silence::{
    window_level_db, ABOVE_NOISE_DB, ABSOLUTE_FLOOR_DB, EDGE_IGNORE_MS, WINDOW_MS,
};
use std::ops::Range;

pub(super) const WINDOW: usize = (SAMPLE_RATE * 2 * WINDOW_MS / 1000) as usize;
const EDGE: usize = windows(EDGE_IGNORE_MS);
/// A pause this long completes what was said before it.
const PAUSE: usize = windows(900);
/// The end of a pause has to be quiet. A sound there can be the next word.
const CALM: usize = windows(100);
/// Enough voice for a short reply.
const VOICE: usize = windows(300);
/// More than a click or the key.
const SOUND: usize = 3;
/// From here on, any short pause ends a chunk, before it gets too long for one request.
const LONG: usize = windows(20_000);
const HARD: usize = windows(28_000);
const LEAD: usize = windows(300);
/// A rest ends when this much audio has [`SOUND`] in it.
const WAKE: usize = windows(200);
/// The service takes the receipts of 128 chunks. This leaves room for the long ones.
const MAX_SETTLED: usize = 90;

const SILENT_DB: f64 = -100.0;
/// The level of an RMS of 450.
const PAUSE_DB: f64 = -37.24;
/// How much the level of an empty room moves.
const EVEN_DB: f64 = 8.0;
/// This much above the room ends a rest, and in a very quiet room [`SOFTEST_DB`] does.
const WAKE_DB: f64 = 6.0;
const SOFTEST_DB: f64 = -60.0;

const fn windows(ms: u32) -> usize {
    (ms / WINDOW_MS) as usize
}

#[derive(Debug, PartialEq)]
pub(super) enum Step {
    /// This audio is a finished chunk. What follows is a rest.
    Cut(Range<usize>),
    /// Somebody speaks again. The next chunk starts here, a little before the first sound.
    Speech(usize),
}

/// What the levels of the open chunk say, without its edges.
struct Voice {
    floor: f64,
    voiced: usize,
    /// Anything under this is a pause.
    pause: f64,
}

pub(super) struct Phrase {
    /// How much of the recording has been looked at.
    pub(super) seen: usize,
    /// Nobody has spoken since the last chunk. This audio belongs to no chunk.
    pub(super) resting: bool,
    levels: Vec<f64>,
    /// While resting, anything louder than this is a sound.
    rest_db: f64,
    settled: usize,
}

impl Default for Phrase {
    fn default() -> Self {
        Self {
            seen: 0,
            resting: false,
            levels: Vec::new(),
            rest_db: SILENT_DB,
            settled: 0,
        }
    }
}

impl Phrase {
    /// Where the open chunk starts in the recording.
    pub(super) fn start(&self) -> usize {
        self.seen - self.levels.len() * WINDOW
    }

    /// Looks at new audio until something happens. Chunks end only while the hold is `live`, and at
    /// a pause in the middle of it only when this may `settle` the words before.
    pub(super) fn next(&mut self, pcm: &[u8], live: bool, settle: bool) -> Option<Step> {
        while let Some(window) = pcm.get(self.seen..self.seen + WINDOW) {
            self.levels.push(window_level_db(window));
            self.seen += WINDOW;
            if self.resting {
                if self.levels.len() > WAKE + LEAD {
                    self.levels.remove(0);
                }
                let recent = &self.levels[self.levels.len().saturating_sub(WAKE)..];
                if sounds(recent, self.rest_db) >= SOUND {
                    self.resting = false;
                    return Some(Step::Speech(self.start()));
                }
            } else if live {
                let voice = self.voice();
                if let Some(quiet) = self.ends(&voice, settle) {
                    let chunk = self.start()..self.seen;
                    self.rest(&voice, quiet);
                    return Some(Step::Cut(chunk));
                }
            }
        }
        None
    }

    /// The level of the pause that ends the chunk here, if one does.
    fn ends(&mut self, voice: &Voice, settle: bool) -> Option<f64> {
        let n = self.levels.len();
        if settle && self.settled < MAX_SETTLED && n >= PAUSE && voice.voiced >= VOICE {
            // In a loud room a pause is as loud as the room. Speech never stays this even for so long.
            let quiet = voice.pause.max(voice.floor + EVEN_DB);
            if sounds(&self.levels[n - PAUSE..], quiet) < SOUND
                && sounds(&self.levels[n - CALM..], quiet) == 0
            {
                self.settled += 1;
                return Some(quiet);
            }
        }
        let paused = n >= LONG && sounds(&self.levels[n - LEAD..], PAUSE_DB) == 0;
        (paused || n >= HARD).then_some(voice.pause)
    }

    /// Keeps the end of the pause for the next chunk: the first sound of a word is often soft.
    fn rest(&mut self, voice: &Voice, quiet: f64) {
        let lead = self.levels.iter().rev().take(LEAD);
        let lead = lead.take_while(|&&db| db < quiet).count();
        self.levels.drain(..self.levels.len() - lead);
        self.resting = true;
        // What comes next can be softer than what was said. Waking for a sound costs little.
        self.rest_db = quiet.min((voice.floor + WAKE_DB).max(SOFTEST_DB));
    }

    fn voice(&self) -> Voice {
        let n = self.levels.len();
        if n <= 2 * EDGE {
            return Voice {
                floor: SILENT_DB,
                voiced: 0,
                pause: ABSOLUTE_FLOOR_DB,
            };
        }
        let mut levels = self.levels[EDGE..n - EDGE].to_vec();
        let rank = levels.len() / 10;
        let floor = *levels.select_nth_unstable_by(rank, f64::total_cmp).1;
        let threshold = (floor + ABOVE_NOISE_DB).max(ABSOLUTE_FLOOR_DB);
        Voice {
            floor,
            voiced: sounds(&levels, threshold),
            // With hardly any quiet audio the floor is speech, which says nothing about the room.
            pause: if floor < PAUSE_DB {
                threshold.min(PAUSE_DB)
            } else {
                ABSOLUTE_FLOOR_DB
            },
        }
    }
}

fn sounds(levels: &[f64], from: f64) -> usize {
    levels.iter().filter(|&&db| db >= from).count()
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::stt::silence::pcm_tone;

    fn quiet(ms: usize) -> Vec<u8> {
        vec![0; ms * 32]
    }

    fn tone(ms: usize) -> Vec<u8> {
        pcm_tone(0.3, ms as f64 / 1000.0, SAMPLE_RATE)
    }

    /// Settles what was said. The last two loud windows may be part of the pause.
    fn pause() -> Vec<u8> {
        quiet(860)
    }

    #[test]
    fn a_pause_settles_a_short_reply_but_not_a_click_or_an_interrupted_pause() {
        for (spoken, settles) in [(80, false), (320, true), (2_000, true)] {
            let pcm = [quiet(300), tone(spoken), pause()].concat();
            // Capture packets can end anywhere, even within a sample.
            let mut phrase = Phrase::default();
            for stop in (1..pcm.len()).step_by(933) {
                assert_eq!(phrase.next(&pcm[..stop], true, true), None);
            }
            let cut = settles.then_some(Step::Cut(0..pcm.len()));
            assert_eq!(phrase.next(&pcm, true, true), cut);
            assert_eq!(phrase.resting, settles);
            assert_eq!(phrase.next(&pcm, true, true), None);
            assert_eq!(Phrase::default().next(&pcm, true, false), None);
            // A tap is no word, but the last 100 ms have to be quiet.
            let tap = [quiet(300), tone(spoken), quiet(840), tone(20), quiet(100)].concat();
            let mut phrase = Phrase::default();
            assert_eq!(phrase.next(&tap[..tap.len() - 1], true, true), None);
            let cut = settles.then_some(Step::Cut(0..tap.len()));
            assert_eq!(phrase.next(&tap, true, true), cut);
        }
    }

    #[test]
    fn a_rest_belongs_to_no_chunk_and_the_next_one_starts_before_its_first_sound() {
        let first = [quiet(300), tone(400), pause()].concat();
        for rest in [0, 60, 40_000] {
            let mut phrase = Phrase::default();
            let pcm = [first.clone(), quiet(rest), tone(400)].concat();
            assert_eq!(
                phrase.next(&pcm, true, true),
                Some(Step::Cut(0..first.len()))
            );
            let word = first.len() + rest * 32;
            assert_eq!(
                phrase.next(&pcm, true, false),
                Some(Step::Speech(if rest > 200 {
                    // 200 ms that end with 60 ms of sound, and 300 ms before them.
                    word - 440 * 32
                } else {
                    first.len() - 300 * 32
                }))
            );
            assert_eq!(phrase.next(&pcm, true, false), None);
            assert_eq!(phrase.seen, pcm.len());
        }
    }

    #[test]
    fn a_long_chunk_ends_at_a_short_pause_and_never_outgrows_one_request() {
        let long = [tone(21_000), quiet(300)].concat();
        let mut phrase = Phrase::default();
        assert_eq!(
            phrase.next(&long, true, false),
            Some(Step::Cut(0..long.len()))
        );
        let endless = tone(60_000);
        let mut phrase = Phrase::default();
        let hard = HARD * WINDOW;
        assert_eq!(phrase.next(&endless, true, true), Some(Step::Cut(0..hard)));
        // Nothing is lost or repeated in the middle of a word.
        assert_eq!(phrase.next(&endless, true, true), Some(Step::Speech(hard)));
        assert_eq!(
            phrase.next(&endless, true, true),
            Some(Step::Cut(hard..2 * hard))
        );
        // Without live text nothing is cut before the release.
        let mut phrase = Phrase::default();
        assert_eq!(phrase.next(&endless, false, true), None);
        assert_eq!((phrase.start(), phrase.seen), (0, endless.len()));
    }

    #[test]
    fn only_so_many_pauses_settle_that_the_receipts_fit() {
        let phrase_and_pause = [tone(400), quiet(1_500)].concat();
        let pcm = phrase_and_pause.repeat(MAX_SETTLED + 5);
        let mut phrase = Phrase::default();
        let mut cuts = 0;
        while let Some(step) = phrase.next(&pcm, true, true) {
            cuts += usize::from(matches!(step, Step::Cut(_)));
        }
        assert_eq!(cuts, MAX_SETTLED);
    }
}
