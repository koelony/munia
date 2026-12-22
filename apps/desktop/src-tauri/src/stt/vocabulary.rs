//! Plan `dictionary-to-speech`: the personal dictionary, given to the speech recognizer.
//!
//! Polish has always seen the dictionary, but by then a name the recognizer misheard ("Senate"
//! for "Sennett", "sea brin" for "Seabryn") is already wrong and polish can only guess. Each
//! engine can be told which words to expect:
//!
//! - an OpenAI-compatible transcription upload sends them as the `prompt` field. Whisper servers
//!   read it as earlier text; `llama-server` (Qwen3-ASR) uses it as the instruction before the
//!   audio, and Qwen3-ASR then spells those words as given;
//! - built-in whisper.cpp gets them as its initial prompt.
//!
//! The words go as a plain comma-separated list, capped so a long dictionary neither slows every
//! run nor pushes Whisper's prompt past what it reads (224 tokens). Qwen3-ASR also gets how the
//! user says a word, as "Claude (claw-ed)". Whisper copies its prompt's style, so it gets the
//! words alone.

use serde::{Deserialize, Serialize};

/// A dictionary word, and how the user says it when they filled that in.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct Term {
    pub word: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub pronunciation: Option<String>,
}

impl From<&str> for Term {
    fn from(word: &str) -> Self {
        Self {
            word: word.into(),
            pronunciation: None,
        }
    }
}

/// At most this many words are sent.
pub const MAX_WORDS: usize = 40;
/// And at most this many characters in total.
pub const MAX_CHARS: usize = 400;
/// A dictionary entry longer than this is a phrase or a note, not a word to listen for.
const MAX_WORD_CHARS: usize = 40;

fn clean(text: &str) -> Option<String> {
    let text = text.split_whitespace().collect::<Vec<_>>().join(" ");
    (!text.is_empty()
        && text.chars().count() <= MAX_WORD_CHARS
        && !text.chars().any(char::is_control))
    .then_some(text)
}

/// The entries worth sending. Blank and over-long ones are skipped, repeats (any case) are sent
/// once, and the list stops at [`MAX_WORDS`] words or [`MAX_CHARS`] characters, in dictionary
/// order. Pronunciations have their own [`MAX_CHARS`], so a hint never pushes out a word.
pub fn bounded(terms: &[Term]) -> Vec<Term> {
    let mut kept: Vec<Term> = Vec::new();
    let mut chars = 0;
    let mut hint_chars = 0;
    for term in terms {
        let Some(word) = clean(&term.word) else {
            continue;
        };
        let lower = word.to_lowercase();
        if kept.iter().any(|seen| seen.word.to_lowercase() == lower) {
            continue;
        }
        let length = word.chars().count();
        let added = if kept.is_empty() { length } else { length + 2 };
        if kept.len() == MAX_WORDS || chars + added > MAX_CHARS {
            break;
        }
        chars += added;
        let pronunciation = term
            .pronunciation
            .as_deref()
            .and_then(clean)
            .filter(|hint| {
                let added = hint.chars().count() + 3;
                let fits = hint.to_lowercase() != lower && hint_chars + added <= MAX_CHARS;
                hint_chars += if fits { added } else { 0 };
                fits
            });
        kept.push(Term {
            word,
            pronunciation,
        });
    }
    kept
}

/// The words as the recognizer gets them, "Claude (claw-ed), Sennett", or `None` when there is
/// nothing to send.
pub fn speech_prompt(terms: &[Term]) -> Option<String> {
    let items: Vec<String> = bounded(terms)
        .into_iter()
        .map(|term| match term.pronunciation {
            Some(hint) => format!("{} ({hint})", term.word),
            None => term.word,
        })
        .collect();
    (!items.is_empty()).then(|| items.join(", "))
}

/// Every list item a recognizer could read back: each word, alone and with its pronunciation.
fn known_items(terms: &[Term]) -> Vec<String> {
    terms
        .iter()
        .flat_map(|term| {
            let word = super::hallucination::normalise(&term.word);
            let hint = term.pronunciation.as_deref().unwrap_or_default();
            [
                format!("{word}{}", super::hallucination::normalise(hint)),
                word,
            ]
        })
        .filter(|item| !item.is_empty())
        .collect()
}

/// Minimum normalised characters for a punctuation-free contiguous prompt-prefix match.
const MIN_CONTIGUOUS_PREFIX_ECHO_CHARS: usize = 12;

/// True when a transcript is the word list read back rather than speech: two or more items,
/// split at commas, each one of the dictionary's words. Whisper can repeat its prompt when the
/// audio has little to say; a person rarely dictates only a list of their dictionary words.
pub fn is_prompt_echo(text: &str, words: &[Term]) -> bool {
    let known = known_items(words);
    let items: Vec<String> = text
        .split([',', '，', '、'])
        .map(super::hallucination::normalise)
        .filter(|item| !item.is_empty())
        .collect();
    items.len() >= 2 && items.iter().all(|item| known.contains(item))
}

/// Prefix-aware variant of [`is_prompt_echo`] for the built-in `llama-server` provider.
///
/// When `max_tokens` cuts off a prompt-echo response mid-word, the trailing item is only a prefix
/// of a dictionary entry (or the entire transcript is a truncated prefix of the formatted prompt),
/// so strict [`is_prompt_echo`] misses it. High specificity is preserved by keeping strict
/// single-word/short-address guards intact so genuine Cantonese dictation is never dropped.
pub fn is_prompt_echo_prefix_aware(text: &str, words: &[Term]) -> bool {
    if is_prompt_echo(text, words) {
        return true;
    }
    let Some(prompt) = speech_prompt(words) else {
        return false;
    };
    let known = known_items(words);
    let sent_words: Vec<String> = prompt
        .split([',', '，', '、'])
        .map(super::hallucination::normalise)
        .filter(|w| !w.is_empty())
        .collect();
    if sent_words.len() < 2 {
        return false;
    }

    let items: Vec<String> = text
        .split([',', '，', '、'])
        .map(super::hallucination::normalise)
        .filter(|item| !item.is_empty())
        .collect();
    if let Some((last, prefix_items)) = items.split_last() {
        if prefix_items.len() >= 2
            && prefix_items.iter().all(|item| known.contains(item))
            && known.iter().any(|w| w.starts_with(last))
        {
            return true;
        }
        if prefix_items.len() == 1
            && last.chars().count() >= 2
            && sent_words
                .windows(2)
                .any(|pair| pair[0] == prefix_items[0] && pair[1].starts_with(last))
        {
            return true;
        }
    }

    if sent_words.len() >= 3 {
        let norm_text = super::hallucination::normalise(text);
        let norm_prompt: String = sent_words.concat();
        if !norm_text.is_empty() && norm_prompt.starts_with(&norm_text) {
            let text_chars = norm_text.chars().count();
            let first_two_chars = sent_words[0].chars().count() + sent_words[1].chars().count();
            if text_chars >= MIN_CONTIGUOUS_PREFIX_ECHO_CHARS && text_chars > first_two_chars {
                return true;
            }
        }
    }

    false
}

pub(super) fn is_transcript_prompt_echo(text: &str, words: &[Term], prefix_aware: bool) -> bool {
    if prefix_aware {
        is_prompt_echo_prefix_aware(text, words)
    } else {
        is_prompt_echo(text, words)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn words(list: &[&str]) -> Vec<Term> {
        list.iter().map(|w| Term::from(*w)).collect()
    }

    fn said(word: &str, pronunciation: &str) -> Term {
        Term {
            word: word.into(),
            pronunciation: Some(pronunciation.into()),
        }
    }

    #[test]
    fn adds_how_a_word_is_said() {
        let terms = [
            said("Claude", " claw-ed "),
            said("claude", "other"),
            said("Tauri", "tauri"),
            said("鰂魚涌", &"x".repeat(MAX_WORD_CHARS + 1)),
            said("Sennett", " "),
        ];
        assert_eq!(
            speech_prompt(&terms).as_deref(),
            Some("Claude (claw-ed), Tauri, 鰂魚涌, Sennett")
        );
        for echo in ["Claude (claw-ed), Tauri", "Claude, Sennett."] {
            assert!(is_prompt_echo(echo, &terms), "{echo}");
        }
        assert!(is_prompt_echo_prefix_aware("Claude (claw-ed), Tau", &terms));
        for speech in ["Claude", "claw-ed, claw-ed", "Ask Claude, Sennett"] {
            assert!(!is_prompt_echo_prefix_aware(speech, &terms), "{speech}");
        }
    }

    #[test]
    fn a_pronunciation_never_pushes_out_a_word() {
        let many: Vec<Term> = (0..100)
            .map(|i| said(&format!("w{i}"), &"p".repeat(37)))
            .collect();
        let kept = bounded(&many);
        assert_eq!(kept.len(), MAX_WORDS);
        assert_eq!(
            kept.iter().filter(|t| t.pronunciation.is_some()).count(),
            10
        );
    }

    #[test]
    fn joins_the_words_with_commas() {
        assert_eq!(
            speech_prompt(&words(&["Seabryn", "Sennett", "鰂魚涌"])).as_deref(),
            Some("Seabryn, Sennett, 鰂魚涌")
        );
        assert_eq!(speech_prompt(&[]), None);
        assert_eq!(speech_prompt(&words(&["  ", ""])), None);
    }

    #[test]
    fn cleans_and_skips_entries() {
        let long = "a".repeat(MAX_WORD_CHARS + 1);
        assert_eq!(
            speech_prompt(&words(&[
                " Grey   Son ",
                "seabryn",
                "GREY SON",
                &long,
                "a\u{7}b",
                "Tauri"
            ]))
            .as_deref(),
            Some("Grey Son, seabryn, Tauri")
        );
    }

    #[test]
    fn stops_at_the_word_and_character_caps() {
        let many: Vec<Term> = (0..100).map(|i| format!("w{i}").as_str().into()).collect();
        let prompt = speech_prompt(&many).unwrap();
        assert_eq!(prompt.split(", ").count(), MAX_WORDS);
        assert!(prompt.starts_with("w0, w1, "));

        let wide: Vec<Term> = (0..30)
            .map(|i| format!("{i:0>30}").as_str().into())
            .collect();
        let prompt = speech_prompt(&wide).unwrap();
        assert!(prompt.chars().count() <= MAX_CHARS);
        assert_eq!(prompt.split(", ").count(), 12);
    }

    #[test]
    fn a_list_of_dictionary_words_is_an_echo() {
        let dictionary = words(&["Seabryn", "Sennett", "Tauri"]);
        assert!(is_prompt_echo("Seabryn, Sennett, Tauri.", &dictionary));
        assert!(is_prompt_echo("Sennett，Tauri", &dictionary));
        assert!(!is_prompt_echo("Seabryn", &dictionary));
        assert!(!is_prompt_echo("Ask Sennett about Seabryn.", &dictionary));
        assert!(!is_prompt_echo("Seabryn, and the rest", &dictionary));
        assert!(!is_prompt_echo("Seabryn, Sennett", &[]));
    }

    #[test]
    fn prefix_aware_echo_catches_truncated_prompt_tails_without_false_positives() {
        let dictionary = words(&[
            "Seabryn",
            "Sennett",
            "鰂魚涌",
            "太古坊",
            "Hong Kong Observatory",
            "港鐵",
            "我哋",
            "今日",
        ]);

        // Truncated comma-delimited prompt echoes are caught by prefix-aware check,
        // while strict `is_prompt_echo` stays false (preserving external behavior).
        for truncated in [
            "Seabryn, Sennett, 鰂魚",
            "Seabryn, Sennett, 鰂",
            "Seabryn, Senn",
            "鰂魚涌，太古",
            "Seabryn, Sennett, Hong Kong Obser",
            "Seabryn, Sennett, Seabryn, Senn",
            "Seabryn, Sennett, 鰂魚涌, 太古坊, 港",
            "Seabryn Sennett 鰂魚涌 太古",
        ] {
            assert!(
                !is_prompt_echo(truncated, &dictionary),
                "strict check must not match truncated {truncated:?}"
            );
            assert!(
                is_prompt_echo_prefix_aware(truncated, &dictionary),
                "prefix-aware check must catch {truncated:?}"
            );
        }

        // Real short Cantonese dictation & hotword-bearing speech must never be dropped.
        let hk_dict = words(&[
            "香港",
            "今日",
            "Seabryn",
            "Sennett",
            "鰂魚涌",
            "太古坊",
            "港鐵",
            "中環站",
            "我哋",
        ]);
        for genuine in [
            "Seabryn",
            "Sea",
            "Seabryn，我",
            "香港，今",
            "鰂魚涌太古坊",
            "港鐵中環站",
            "我陣間用 Seabryn 寫完份報告就去鰂魚涌食飯。",
            "Seabryn, Sennett，聽日見",
            "港鐵、八達通都好方便",
            "去鰂魚涌，太古坊嗰邊開會",
        ] {
            assert!(
                !is_prompt_echo_prefix_aware(genuine, &hk_dict),
                "must not drop real speech {genuine:?}"
            );
        }

        // Single-word and empty dictionaries never trigger prefix-aware suppression.
        let single = words(&["Seabryn"]);
        assert!(!is_prompt_echo_prefix_aware("Seabryn", &single));
        assert!(!is_prompt_echo_prefix_aware("Seabr", &single));
        assert!(!is_prompt_echo_prefix_aware("Seabryn, Sennett", &[]));
    }
}
