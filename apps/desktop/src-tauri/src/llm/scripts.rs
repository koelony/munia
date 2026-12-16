//! Writing systems are evidence about dictation, never a translation target.
//! Ignore punctuation, digits and inherited marks. Hiragana and katakana often
//! alternate during cleanup, and Japanese also uses Han characters.
use icu_properties::{props::Script, CodePointMapData};
use std::collections::BTreeMap;

fn script(c: char) -> Option<Script> {
    if !c.is_alphabetic() {
        return None;
    }
    match CodePointMapData::<Script>::new().get(c) {
        Script::Common | Script::Inherited | Script::Unknown => None,
        Script::Katakana => Some(Script::Hiragana),
        s => Some(s),
    }
}

pub(super) fn latin(c: char) -> bool {
    script(c) == Some(Script::Latin)
}

pub(crate) fn has_non_latin(text: &str) -> bool {
    text.chars().filter_map(script).any(|s| s != Script::Latin)
}

/// Only suppress a style note when none of the letters fit it. In particular,
/// never classify Latin words as English or infer a dialect from Han alone.
pub(crate) fn conflicts_with_note(code: &str, text: &str) -> bool {
    let fits = |s| match code.split(['-', '_']).next().unwrap_or_default() {
        "zh" | "cmn" | "yue" => s == Script::Han,
        "ja" => matches!(s, Script::Hiragana | Script::Han),
        "ko" => matches!(s, Script::Hangul | Script::Han),
        "en" => s == Script::Latin,
        _ => true,
    };
    let mut letters = text.chars().filter_map(script).peekable();
    letters.peek().is_some() && !letters.any(fits)
}

fn counts(text: &str) -> BTreeMap<Script, usize> {
    let mut counts = BTreeMap::new();
    for s in text.chars().filter_map(script) {
        *counts.entry(s).or_default() += 1;
    }
    counts
}

/// A script was replaced, or an entire non-Latin part of a mixed utterance
/// disappeared. The Latin part has separate filler and number checks.
pub(super) fn replaced(spoken: &str, written: &str) -> bool {
    let before = counts(spoken);
    let after = counts(written);
    if after.is_empty() || before.is_empty() {
        return false;
    }
    let japanese = before.contains_key(&Script::Hiragana);
    for (&s, &n) in &before {
        if after.contains_key(&s) {
            continue;
        }
        if s == Script::Latin {
            if before.len() == 1 {
                return true;
            }
            continue;
        }
        if japanese && s == Script::Han && after.contains_key(&Script::Hiragana) {
            continue;
        }
        // A short kana reading can legitimately become kanji during cleanup.
        if s == Script::Hiragana && n <= 2 && after.contains_key(&Script::Han) {
            continue;
        }
        if n >= 2 || before.len() == 1 {
            return true;
        }
    }
    false
}
