//! A v1 text request carries spellings and active corrections only. No IDs, pronunciation,
//! preset names or sync metadata leave the device through it. Koelony Cloud speech requests
//! carry words and pronunciations ([`crate::relay_wav::with_dictionary`]).
use crate::llm::{CorrectionRule, PolishRequest};
use serde::{Deserialize, Serialize};
use serde_json::value::RawValue;

const MAX_BYTES: usize = 8192;
const MAX_WORDS: usize = 200;
const MAX_CORRECTIONS: usize = 100;

#[derive(Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
struct Correction {
    from: String,
    to: String,
}

#[derive(Default, Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct Dictionary {
    words: Vec<String>,
    corrections: Vec<Correction>,
}

/// Measure the *original* object, including whitespace, escape sequences and UTF-8.
/// The internally tagged message deserializer would lose this information.
pub(crate) fn raw_size(payload: &[u8]) -> Option<usize> {
    #[derive(Deserialize)]
    struct Envelope<'a> {
        #[serde(borrow)]
        dictionary: &'a RawValue,
    }
    serde_json::from_slice::<Envelope<'_>>(payload)
        .ok()
        .map(|v| v.dictionary.get().len())
}

impl Dictionary {
    pub fn valid(&self, bytes: Option<usize>) -> bool {
        bytes.unwrap_or_default() <= MAX_BYTES
            && self.words.len() <= MAX_WORDS
            && self.corrections.len() <= MAX_CORRECTIONS
    }

    pub fn into_parts(self) -> (Vec<String>, Vec<CorrectionRule>) {
        let rules = self
            .corrections
            .into_iter()
            .enumerate()
            .map(|(i, c)| CorrectionRule {
                id: i as i64,
                enabled: true,
                pattern: c.from,
                replacement: c.to,
            })
            .collect();
        (self.words, rules)
    }

    /// The two vectors already follow preset order. Interleave their ranges so later
    /// words cannot crowd out Personal corrections under the shared byte budget.
    pub fn bounded(req: &PolishRequest, ranges: &[(usize, usize)]) -> Self {
        let mut out = Self::default();
        let mut remaining = MAX_BYTES - serde_json::to_vec(&out).unwrap().len();
        let mut words = req.dictionary.iter().take(MAX_WORDS);
        let mut rules = req
            .correction_rules
            .iter()
            .filter(|rule| rule.enabled)
            .take(MAX_CORRECTIONS);
        for (nw, nr) in ranges.iter().copied().chain([(MAX_WORDS, MAX_CORRECTIONS)]) {
            for word in words.by_ref().take(nw) {
                let size =
                    serde_json::to_vec(word).unwrap().len() + usize::from(!out.words.is_empty());
                if size > remaining {
                    return out;
                }
                out.words.push(word.clone());
                remaining -= size;
            }
            for rule in rules.by_ref().take(nr) {
                let correction = Correction {
                    from: rule.pattern.clone(),
                    to: rule.replacement.clone(),
                };
                let size = serde_json::to_vec(&correction).unwrap().len()
                    + usize::from(!out.corrections.is_empty());
                if size > remaining {
                    return out;
                }
                out.corrections.push(correction);
                remaining -= size;
            }
        }
        out
    }
}
