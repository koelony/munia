//! Plan `cursor-context`: the text before the cursor as polish context.
//!
//! With "Use text before the cursor" on (off by default), a dictation reads the last few hundred
//! characters before the caret in the field it goes into, through Accessibility, when the
//! recording starts. Polish gets them as a separate message before the transcript, so it can
//! continue what is there: no capital letter in the middle of a sentence, the same language and
//! style. The text is never pasted, stored or logged (only its length). Password fields are never
//! read.

/// At most this many UTF-16 units before the caret are read: a paragraph or two.
pub const MAX_UNITS: usize = 300;

/// At most this many UTF-16 units after the caret are read: enough to tell whether the
/// dictation goes into the middle of a sentence.
pub const MAX_AFTER_UNITS: usize = 80;

/// The field's text around the caret, tidied: `None` on a side with nothing useful.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct Around {
    pub before: Option<String>,
    pub after: Option<String>,
}

/// Reads the text around the caret in the focused field, tidied. Blocking: a few
/// Accessibility messages, each capped at 150 ms, and up to a quarter of a second more the
/// first time a Chromium or Electron app is asked to turn its accessibility on. Logs the
/// lengths, the reason for a failed read and what was done to the app, never the text.
pub fn capture() -> Around {
    let started = std::time::Instant::now();
    // TODO(windows): `cursor_context::capture` relies on `output::focus::focused_text_around_cursor`, which currently returns `Unsupported` off macOS until COM `IUIAutomationTextPattern` is implemented.
    let read = crate::output::focus::focused_text_around_cursor(MAX_UNITS, MAX_AFTER_UNITS);
    let (around, outcome) = match &read.text {
        Ok(text) => (
            Around {
                before: tidy(&text.before),
                after: tidy_after(&text.after),
            },
            "read".to_string(),
        ),
        Err(miss) => (Around::default(), format!("{miss:?}")),
    };
    let count = |side: &Option<String>| side.as_deref().map_or(0, |t| t.chars().count());
    tracing::info!(
        "Text before cursor: {} chars, after: {} chars in {} ms ({}, app {:?})",
        count(&around.before),
        count(&around.after),
        started.elapsed().as_millis(),
        outcome,
        read.wake
    );
    around
}

/// The text as polish gets it. A read that filled [`MAX_UNITS`] probably starts inside a word,
/// so that first piece is dropped; text that is only whitespace is nothing. Trailing spaces and
/// line breaks are kept: whether the dictation starts a new word or line depends on them.
pub fn tidy(raw: &str) -> Option<String> {
    let mut text = raw.trim_start_matches('\u{FFFD}');
    let cut = raw.encode_utf16().count() >= MAX_UNITS;
    if cut {
        if let Some(space) = text.find(char::is_whitespace).filter(|at| *at <= 40) {
            text = text[space..].trim_start();
        }
    }
    (!text.trim().is_empty()).then(|| text.to_string())
}

/// The text after the caret as polish gets it: the rest of the line only (a line break right
/// after the caret means the dictation ends the line, so there is nothing), without a word the
/// read cut in two. Leading spaces are kept: whether the dictation needs one at its end
/// depends on them.
pub fn tidy_after(raw: &str) -> Option<String> {
    let raw = raw.trim_end_matches('\u{FFFD}');
    let line = raw.split(['\n', '\r']).next().unwrap_or_default();
    let mut text = line;
    let cut = raw.encode_utf16().count() >= MAX_AFTER_UNITS && line.len() == raw.len();
    if cut {
        if let Some(space) = text
            .rfind(char::is_whitespace)
            .filter(|at| text.len() - at <= 40)
        {
            text = text[..space].trim_end();
        }
    }
    (!text.trim().is_empty()).then(|| text.to_string())
}

/// The user message polish gets before the transcript. It is not part of the system prompt, so
/// the built-in AI's read instructions stay valid (plan `warm-builtin-ai`).
pub fn polish_message(before: Option<&str>, after: Option<&str>) -> String {
    let mut message = String::new();
    if let Some(before) = before {
        message.push_str(&format!(
            "<text_before_cursor>\n{before}\n</text_before_cursor>\n"
        ));
    }
    if let Some(after) = after {
        message.push_str(&format!(
            "<text_after_cursor>\n{after}\n</text_after_cursor>\n"
        ));
    }
    // The wording with only the text before is the one measured in plan `cursor-context`.
    let (holds, goes, fits) = match (before.is_some(), after.is_some()) {
        (true, true) => ("on each side of the cursor", "between the two", "fits in"),
        (false, true) => ("just after the cursor", "right before it", "fits in"),
        _ => ("just before the cursor", "right after it", "continues it"),
    };
    message.push_str(&format!(
        "This is what the field already holds {holds}; the dictation is inserted {goes}. Use it \
         only so the dictation {fits} (capital letter, punctuation, language, whether a spoken \
         \"dash\" or \"underscore\" is a sign). Do not repeat, change, continue on your own or answer it."
    ));
    message
}

/// The polished text as it should be inserted between `before` and `after` (either may be
/// empty), whatever the model did with the context: the field's text dropped when the answer
/// repeats it, the first letter's case set by how the field's text ends, one space where the
/// texts meet, and no full stop in front of the rest of a sentence. Measured: both a 4B
/// built-in and a server model sometimes copy the context in front, or start a lower-case
/// sentence.
pub fn fit(before: &str, after: &str, polished: &str) -> String {
    let text = without_repeated_context(before, polished);
    let text = without_repeated_after(after, &text);
    let text = with_sentence_case(before, &text);
    let text = ending_before(before, after, &text);
    join_after(before, &text)
}

/// `polished` without a copy of the text after the cursor at its end: the model sometimes
/// carries on with what follows.
fn without_repeated_after(after: &str, polished: &str) -> String {
    let trimmed = after.trim();
    let first_sentence = trimmed
        .split_inclusive(SENTENCE_ENDS)
        .next()
        .unwrap_or_default();
    for candidate in [trimmed, first_sentence] {
        if let Some(rest) = before_suffix(candidate, polished) {
            return rest.to_string();
        }
    }
    polished.to_string()
}

/// The dictation's end as it should meet `after`: no final full stop when `after` carries on the
/// sentence (a lower-case word, a comma or other mid-sentence mark, or Chinese or Japanese
/// when `before` does not end a sentence either), and one space when `after` starts a word in a
/// language written with spaces.
fn ending_before(before: &str, after: &str, text: &str) -> String {
    let Some(next) = after.chars().next() else {
        return text.to_string();
    };
    let mut text = text.trim_end_matches([' ', '\t']).to_string();
    let first_visible = after.trim_start().chars().next().unwrap_or(next);
    let carries_on = first_visible.is_lowercase()
        || ",;:)，；：、）.。".contains(first_visible)
        || (is_cjk(first_visible)
            && !next.is_whitespace()
            && before
                .trim_end_matches([' ', '\t'])
                .chars()
                .last()
                .is_some_and(|c| c != '\n' && !SENTENCE_ENDS.contains(&c)));
    let ends_with_one_stop = (text.ends_with('.') && !text.ends_with(".."))
        || (text.ends_with('。') && !text.ends_with("。。"));
    if carries_on && ends_with_one_stop {
        text.pop();
    }
    // A whole sentence between two: the small built-in model drops its full stop. The text
    // after starts a sentence when its capital is on a word that never starts a name.
    let next_word: String = after
        .trim_start()
        .chars()
        .take_while(|c| c.is_alphabetic() || *c == '\'')
        .collect();
    let next_starts_sentence = first_visible.is_uppercase()
        && MID_SENTENCE_WORDS.contains(&next_word.to_lowercase().as_str());
    let after_a_sentence = before
        .trim_end_matches([' ', '\t'])
        .chars()
        .last()
        .is_none_or(|c| c == '\n' || SENTENCE_ENDS.contains(&c));
    let first = text.chars().next();
    let last = text.chars().last();
    if after_a_sentence && first.is_some_and(char::is_uppercase) && next_starts_sentence {
        if last.is_some_and(|c| c.is_alphanumeric() && !is_cjk(c)) {
            text.push('.');
        }
    } else if after_a_sentence
        && !before.trim().is_empty()
        && first.is_some_and(is_cjk)
        && is_cjk(first_visible)
        && last.is_some_and(is_cjk)
    {
        text.push('。');
    }
    let last = text.chars().last();
    let ends_word =
        last.is_some_and(|c| (c.is_alphanumeric() && !is_cjk(c)) || ".,;:!?)\"'".contains(c));
    if ends_word && next.is_alphanumeric() && !is_cjk(next) {
        text.push(' ');
    }
    text
}

/// A character of a language written without spaces between words.
fn is_cjk(c: char) -> bool {
    matches!(c as u32,
        0x3040..=0x30FF | 0x3400..=0x4DBF | 0x4E00..=0x9FFF | 0xF900..=0xFAFF
        | 0xAC00..=0xD7AF | 0x20000..=0x2FFFF)
}

/// `polished` without a copy of the field's text at its start or its end: the whole text, its
/// last line or its last sentence, compared on letters and digits only (any case, spacing or
/// punctuation). A dictation into "Can you check why it failed?" came back as "It worked
/// yesterday. Can you check why it failed?" from the server model.
fn without_repeated_context(before: &str, polished: &str) -> String {
    let trimmed = before.trim();
    let last_line = trimmed.rsplit('\n').next().unwrap_or_default();
    let last_sentence = last_line
        .trim_end_matches(SENTENCE_ENDS)
        .rsplit(SENTENCE_ENDS)
        .next()
        .unwrap_or_default();
    let mut text = polished;
    for candidate in [trimmed, last_line, last_sentence] {
        if let Some(rest) = after_prefix(candidate, text) {
            text = rest;
            break;
        }
    }
    for candidate in [trimmed, last_line, last_sentence] {
        if let Some(rest) = before_suffix(candidate, text) {
            text = rest;
            break;
        }
    }
    text.to_string()
}

/// The letters and digits of `copy`, lower case, when it is long enough to call a copy: two
/// words, or four characters of a language without spaces ("Status: " then "Status update is
/// ready." is not a copy).
fn copy_key(copy: &str) -> Option<Vec<char>> {
    let wanted: Vec<char> = copy
        .chars()
        .filter(|c| c.is_alphanumeric())
        .flat_map(char::to_lowercase)
        .collect();
    let words = copy
        .split(|c: char| !c.is_alphanumeric())
        .filter(|word| !word.is_empty())
        .count();
    let unspaced = wanted.iter().any(|c| !c.is_ascii());
    (wanted.len() >= 4 && (words >= 2 || unspaced)).then_some(wanted)
}

/// What comes before `suffix` at the end of `text`, when `text` ends with it and something is
/// left. The text's own final punctuation stays; a comma or spaces before the copy go.
fn before_suffix<'a>(suffix: &str, text: &'a str) -> Option<&'a str> {
    let mut wanted = copy_key(suffix)?;
    wanted.reverse();
    let mut matched = 0;
    for (at, c) in text.char_indices().rev() {
        if !c.is_alphanumeric() {
            continue;
        }
        let lower: Vec<char> = c.to_lowercase().collect();
        for lower in lower.into_iter().rev() {
            if wanted.get(matched) != Some(&lower) {
                return None;
            }
            matched += 1;
        }
        if matched == wanted.len() {
            let rest =
                text[..at].trim_end_matches(|c: char| c.is_whitespace() || ",，;；、".contains(c));
            return (!rest.trim().is_empty()).then_some(rest);
        }
    }
    None
}

const SENTENCE_ENDS: &[char] = &['.', '!', '?', '。', '！', '？'];

/// What follows `prefix` at the start of `text`, when `text` starts with it (letters and digits
/// compared: at least two words, or four characters of a language without spaces) and something
/// is left.
fn after_prefix<'a>(prefix: &str, text: &'a str) -> Option<&'a str> {
    let wanted = copy_key(prefix)?;
    let mut matched = 0;
    for (at, c) in text.char_indices() {
        if !c.is_alphanumeric() {
            continue;
        }
        for lower in c.to_lowercase() {
            if wanted.get(matched) != Some(&lower) {
                return None;
            }
            matched += 1;
        }
        if matched == wanted.len() {
            let rest = text[at + c.len_utf8()..].trim_start_matches(|c: char| {
                c.is_whitespace() || ",，:：;；、.。!！?？".contains(c)
            });
            return (!rest.trim().is_empty()).then_some(rest);
        }
    }
    None
}

/// Words that never start a name: a capital on one of them in the middle of the field's
/// sentence is the model's, not the user's. Words that are also names or months ("will",
/// "may", "mark") are left out.
const MID_SENTENCE_WORDS: &[&str] = &[
    "a",
    "an",
    "the",
    "and",
    "but",
    "or",
    "nor",
    "so",
    "yet",
    "then",
    "which",
    "who",
    "whom",
    "whose",
    "that",
    "because",
    "since",
    "although",
    "though",
    "if",
    "unless",
    "when",
    "whenever",
    "while",
    "where",
    "whether",
    "as",
    "to",
    "for",
    "from",
    "of",
    "in",
    "on",
    "at",
    "by",
    "with",
    "without",
    "about",
    "after",
    "before",
    "until",
    "than",
    "plus",
    "including",
    "into",
    "onto",
    "over",
    "under",
    "between",
    "through",
    "during",
    "against",
    "like",
    "via",
    "we",
    "you",
    "he",
    "she",
    "it",
    "they",
    "me",
    "us",
    "him",
    "them",
    "my",
    "our",
    "your",
    "his",
    "its",
    "their",
    "this",
    "these",
    "those",
    "there",
    "here",
    "what",
    "why",
    "how",
    "is",
    "are",
    "was",
    "were",
    "be",
    "been",
    "being",
    "have",
    "has",
    "had",
    "do",
    "does",
    "did",
    "can",
    "could",
    "would",
    "should",
    "might",
    "must",
    "shall",
    "also",
    "just",
    "maybe",
    "perhaps",
    "please",
    "now",
    "still",
    "even",
    "only",
    "not",
    "really",
    "probably",
    "actually",
    "too",
    "very",
    "all",
    "some",
    "any",
    "every",
    "each",
    "no",
    "more",
    "most",
    "other",
    "such",
    "let's",
    "lets",
    "let",
    "it's",
    "next",
    "last",
    "another",
    "both",
    "either",
    "neither",
    "much",
    "many",
    "few",
    "several",
    "however",
    "therefore",
    "instead",
    "again",
    "already",
    "always",
    "never",
    "often",
    "sometimes",
    "soon",
    "today",
    "tomorrow",
    "yesterday",
    "tonight",
];

/// Words that keep their capital in the middle of a sentence even when the field has them in
/// lower case elsewhere: German's polite "you" against "she" and "they".
const ALWAYS_CAPITALISED: &[&str] = &["Sie", "Ihnen", "Ihr", "Ihre", "Ihrem", "Ihren", "Ihrer"];

/// A capital first letter after a finished sentence or a line break; a lower-case first word in
/// the middle of the field's sentence (after a letter, digit, comma or semicolon) when it is a
/// word that never starts a name, or one the field's own text has in lower case. "I", names,
/// acronyms and other words are left as the model wrote them.
fn with_sentence_case(before: &str, text: &str) -> String {
    let tail = before.trim_end_matches([' ', '\t']);
    let Some(last) = tail.chars().last() else {
        return text.to_string();
    };
    let Some(first) = text.chars().next() else {
        return text.to_string();
    };
    let rest = &text[first.len_utf8()..];
    let new_sentence = last == '\n' || SENTENCE_ENDS.contains(&last);
    if new_sentence && first.is_lowercase() {
        return format!("{}{rest}", first.to_uppercase());
    }
    let mid_sentence = (last.is_alphanumeric() && !is_cjk(last)) || matches!(last, ',' | ';');
    if !mid_sentence || !first.is_uppercase() {
        return text.to_string();
    }
    let word: String = text
        .chars()
        .take_while(|c| c.is_alphabetic() || *c == '\'')
        .collect();
    let word = word.trim_end_matches('\'');
    let lower = word.to_lowercase();
    let only_first_capital = word.chars().skip(1).all(|c| !c.is_uppercase());
    let ordinary = MID_SENTENCE_WORDS.contains(&lower.as_str())
        || (word.chars().count() > 1
            && !ALWAYS_CAPITALISED.contains(&word)
            && written_in_lower_case(before, &lower));
    if word != "I" && !word.starts_with("I'") && only_first_capital && ordinary {
        return format!("{}{rest}", first.to_lowercase());
    }
    text.to_string()
}

/// Whether `before` has the word `lower` in lower case, as a whole word.
fn written_in_lower_case(before: &str, lower: &str) -> bool {
    before
        .split(|c: char| !(c.is_alphabetic() || c == '\''))
        .any(|word| word.trim_matches('\'') == lower)
}

/// The polished text as it should be inserted after `before`: a space in front when `before`
/// ends a word or sentence in a language written with spaces and the dictation starts with a
/// letter or digit, and no doubled space when both have one.
pub fn join_after(before: &str, polished: &str) -> String {
    let Some(last) = before.chars().last() else {
        return polished.to_string();
    };
    if last.is_whitespace() {
        return polished.trim_start_matches([' ', '\t']).to_string();
    }
    let first = polished.chars().next();
    let ends_word = last.is_ascii_alphanumeric() || ".,;:!?)\"'".contains(last);
    if ends_word && first.is_some_and(|c| c.is_ascii_alphanumeric()) {
        return format!(" {polished}");
    }
    polished.to_string()
}

#[cfg(test)]
mod tests {
    use super::*;

    /// A dictation at the end of the field's text.
    fn fit_before(before: &str, polished: &str) -> String {
        fit(before, "", polished)
    }

    #[test]
    fn tidy_drops_a_cut_first_word_and_empty_text() {
        assert_eq!(tidy("Hi team, ").as_deref(), Some("Hi team, "));
        assert_eq!(tidy("  \n "), None);
        assert_eq!(tidy("\u{FFFD}ok").as_deref(), Some("ok"));
        let long = format!("ontinued {}", "word ".repeat(70));
        let tidied = tidy(&long).unwrap();
        assert!(tidied.starts_with("word "), "{tidied}");
        // Chinese has no spaces to cut at: kept whole.
        let chinese = "字".repeat(MAX_UNITS);
        assert_eq!(tidy(&chinese).unwrap().chars().count(), MAX_UNITS);
    }

    #[test]
    fn joins_with_one_space_where_words_meet() {
        assert_eq!(
            join_after("I'll finish today,", "and then ship it."),
            " and then ship it."
        );
        assert_eq!(join_after("Done.", "Next we test."), " Next we test.");
        assert_eq!(join_after("Hi ", "there."), "there.");
        assert_eq!(join_after("Hi ", " there."), "there.");
        assert_eq!(join_after("Line one\n", "Line two"), "Line two");
        assert_eq!(join_after("我今日", "好忙。"), "好忙。");
        assert_eq!(join_after("(", "note"), "note");
        assert_eq!(join_after("", "Hello."), "Hello.");
    }

    #[test]
    fn a_copy_of_the_context_is_dropped() {
        assert_eq!(
            fit_before(
                "Meeting notes for Monday: ",
                "Meeting notes for Monday: we agreed."
            ),
            "we agreed."
        );
        assert_eq!(
            fit_before("Hi Sarah,\n\n", "Hi Sarah,\n\nThanks for the reply."),
            "Thanks for the reply."
        );
        assert_eq!(
            fit_before("Hi Ken，\n\n", "Hi Ken, 多謝你嘅報告。"),
            "多謝你嘅報告。"
        );
        assert_eq!(
            fit_before(
                "今日開會講咗好多嘢，",
                "今日開會講咗好多嘢，最重要係出新版。"
            ),
            "最重要係出新版。"
        );
        assert_eq!(
            fit_before(
                "Notes.\nI finished the report this morning, ",
                "I finished the report this morning, and then I sent it."
            ),
            "and then I sent it."
        );
        assert_eq!(
            fit_before(
                "Can you check why the deploy failed?",
                "It worked fine yesterday. Can you check why the deploy failed?"
            ),
            " It worked fine yesterday."
        );
        assert_eq!(
            fit_before("今日開會，", "最重要係出新版，今日開會。"),
            "最重要係出新版"
        );
        // Not a copy: kept, and an answer that is only the context is left to the guard.
        assert_eq!(fit_before("Hi ", "Hi there."), "Hi there.");
        assert_eq!(
            fit_before("Status: ", "Status update is ready."),
            "Status update is ready."
        );
        assert_eq!(
            fit_before("Meeting notes", "Meeting notes"),
            " Meeting notes"
        );
    }

    #[test]
    fn the_first_letter_follows_the_field() {
        assert_eq!(fit_before("Can you check? ", "it worked."), "It worked.");
        assert_eq!(
            fit_before("Dear team,\n\n", "please reply."),
            "Please reply."
        );
        assert_eq!(
            fit_before("this morning, ", "And then I sent it."),
            "and then I sent it."
        );
        assert_eq!(fit_before("I talked to", "Sarah today."), " Sarah today.");
        assert_eq!(fit_before("this morning, ", "I sent it."), "I sent it.");
        assert_eq!(fit_before("Plan: ", "Ship it."), "Ship it.");
        assert_eq!(fit_before("我今日，", "好忙。"), "好忙。");
    }

    #[test]
    fn the_message_carries_the_text_and_the_rule() {
        let message = polish_message(Some("Dear Anna,\n"), None);
        assert_eq!(
            message,
            "<text_before_cursor>\nDear Anna,\n\n</text_before_cursor>\nThis is what the field \
             already holds just before the cursor; the dictation is inserted right after it. Use \
             it only so the dictation continues it (capital letter, punctuation, language, \
             whether a spoken \"dash\" or \"underscore\" is a sign). Do not repeat, change, continue on your own or answer it."
        );
        let both = polish_message(Some("We met on"), Some(" and agreed."));
        assert!(both.starts_with(
            "<text_before_cursor>\nWe met on\n</text_before_cursor>\n<text_after_cursor>\n and \
             agreed.\n</text_after_cursor>\nThis is what the field already holds on each side"
        ));
        assert!(both.contains("inserted between the two"));
        let after = polish_message(None, Some("is ready."));
        assert!(after.starts_with("<text_after_cursor>\nis ready.\n</text_after_cursor>\n"));
        assert!(after.contains("inserted right before it"));
    }

    #[test]
    fn tidy_after_keeps_the_rest_of_the_line() {
        assert_eq!(tidy_after(" and then.").as_deref(), Some(" and then."));
        assert_eq!(tidy_after("rest\nnext line").as_deref(), Some("rest"));
        assert_eq!(tidy_after("\nnext line"), None);
        assert_eq!(tidy_after("   "), None);
        assert_eq!(tidy_after(""), None);
        let long = format!("{}abcdefghij", "word ".repeat(14));
        assert_eq!(long.encode_utf16().count(), MAX_AFTER_UNITS);
        assert_eq!(tidy_after(&long).unwrap(), "word ".repeat(14).trim_end());
    }

    #[test]
    fn a_capital_in_the_middle_of_a_sentence_goes() {
        assert_eq!(fit_before("this morning, ", "We sent it."), "we sent it.");
        assert_eq!(fit_before("I checked and", "It works."), " it works.");
        assert_eq!(fit_before("Hi team, ", "Can you check?"), "can you check?");
        assert_eq!(
            fit_before("the report is late because", "Nobody reviewed it."),
            " Nobody reviewed it."
        );
        // A word the field already has in lower case is not a name.
        assert_eq!(
            fit_before("the deploy failed, nobody knows why, ", "Nobody saw it."),
            "nobody saw it."
        );
        // Names, "I", acronyms and German's polite "Sie" stay.
        assert_eq!(fit_before("I talked to", "Sarah today."), " Sarah today.");
        assert_eq!(fit_before("so yesterday,", "I left."), " I left.");
        assert_eq!(fit_before("so yesterday,", "I'm done."), " I'm done.");
        assert_eq!(fit_before("we use", "API keys."), " API keys.");
        assert_eq!(
            fit_before("sie kommt morgen, ", "Sie haben recht."),
            "Sie haben recht."
        );
        // Other alphabets too.
        assert_eq!(fit_before("ça marche, ", "Ça va."), "ça va.");
        assert_eq!(fit_before("Bonjour, ", "Élise arrive."), "Élise arrive.");
        assert_eq!(fit_before("Fertig. ", "über alles."), "Über alles.");
        // After a full stop or a line break a sentence starts.
        assert_eq!(fit_before("Done. ", "We ship."), "We ship.");
    }

    #[test]
    fn the_end_meets_the_text_after_the_cursor() {
        // Into the middle of a sentence: no full stop, one space.
        assert_eq!(fit("We met on ", "and agreed.", "Monday."), "Monday ");
        assert_eq!(fit("We met on ", " and agreed.", "Monday."), "Monday");
        assert_eq!(
            fit("The plan, ", ", is fine.", "as discussed."),
            "as discussed"
        );
        assert_eq!(fit("Ship it", ".", " today."), " today");
        // Before a new sentence: kept as is, with a space.
        assert_eq!(fit("Done. ", "Next we test.", "It works."), "It works. ");
        assert_eq!(fit("Done. ", " Next we test.", "It works."), "It works.");
        assert_eq!(fit("", "is ready.", "The build"), "The build ");
        // Chinese: no full stop when both sides carry the sentence on; no space ever.
        assert_eq!(fit("我今日", "做完份報告。", "好快咁。"), "好快咁");
        assert_eq!(
            fit("我今日好忙。", "聽日再講。", "做完報告。"),
            "做完報告。"
        );
        assert_eq!(fit("", "聽日再講。", "做完報告。"), "做完報告。");
        // A copy of the text after the cursor is dropped.
        assert_eq!(
            fit(
                "We met on ",
                "and agreed on the plan.",
                "Monday and agreed on the plan."
            ),
            "Monday "
        );
        // A whole sentence between two gets its full stop back.
        assert_eq!(
            fit("Done. ", " Next we test.", "We merged it"),
            "We merged it."
        );
        assert_eq!(fit("", "Next we test.", "We merged it"), "We merged it. ");
        assert_eq!(
            fit("Done.\n", "Next we test.", "We merged it!"),
            "We merged it! "
        );
        assert_eq!(
            fit("我做完咗。", "聽日再講。", "份報告交咗"),
            "份報告交咗。"
        );
        assert_eq!(
            fit("I talked to ", "Sarah today.", "my friend"),
            "my friend "
        );
        assert_eq!(fit("Done. ", "Sarah agreed.", "Then"), "Then ");
        assert_eq!(
            fit("Done. ", "The tests pass.", "We merged it"),
            "We merged it. "
        );
        // An ellipsis stays.
        assert_eq!(fit("I think ", "maybe not.", "so..."), "so... ");
    }
}
