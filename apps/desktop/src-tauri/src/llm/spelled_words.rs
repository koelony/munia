//! A speaker spells a word the recognizer may not know: "a word called Bawlim, which spells
//! B-I-O-M-E". The letters are the word they want, so the transcript sent to polish says it once:
//! "a word called biome". The prompt asks for this too, but a small model keeps the heard word
//! and the letters nearly every time.
//!
//! The heard word is replaced only when it sounds like the letters (its consonants, roughly), or
//! when the speaker says they are spelling. Letters that are not a spelling ("plans A, B and C",
//! "the A P I") stay as they are.

use std::borrow::Cow;
use std::sync::LazyLock;

use regex::Regex;

/// Fewer letters than this are initials or options, not a spelled word.
const MIN_LETTERS: usize = 3;
/// How many heard words one spelled word may have become ("Cooper Netties" for Kubernetes).
const MAX_HEARD_WORDS: usize = 3;
/// How alike the heard word and the letters must sound (0 to 1), by what was said between them.
const ALIKE_WITHOUT_CUE: f32 = 0.6;
const ALIKE_AFTER_THATS: f32 = 0.5;
const ALIKE_AFTER_SPELLED: f32 = 0.3;

/// What joins a heard word to its letters, at the end of the text before them. `spell` is set
/// when the speaker says they are spelling, `thats` for a weaker "that's".
static CUE: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(
        r#"(?xi)
        [\s,.;:(（，。、："'“”‘’–—-]*
        (?:
            (?P<spell>
                (?:\b(?:and|which|that|it|you|we|i|is|was|are|can|the|word|its|it['’]s|that['’]s)\s+)*
                \b(?:spelled|spelt|spells|spelling|spell)\b
                (?:\s+(?:it|is|as|like|out|with|that|this|way|the|letters))*
              | (?:即係|就係|係|是)?(?:串法|串做|串作|串|拼法|拼寫|拼写|拼做|拼作|拼)(?:就?係|就?是|做|作|為|为)?
            )
          | (?P<thats>
                \b(?:that['’]s|that\s+is|as\s+in|it['’]s|i\s+mean)
              | (?:即係|就係|就是|即是)
            )
        )?
        [\s,.;:(（，。、："'“”‘’–—-]*$"#,
    )
    .expect("spelling cue pattern")
});

/// Nouns after these are ordinary words: "a Bawlim" is "a biome", while "called Shavon" keeps
/// its capital.
const BEFORE_A_NOUN: &[&str] = &[
    "a", "an", "the", "this", "that", "these", "those", "every", "each", "any", "some", "no", "my",
    "your", "our", "their", "new", "one", "another", "word",
];

#[derive(Clone, Copy, PartialEq)]
enum Style {
    /// B-I-O-M-E
    Dashes,
    /// B.I.O.M.E.
    Dots,
    /// B I O M E, or B, I, O, M, E
    Spaces,
}

fn is_dash(c: char) -> bool {
    matches!(c, '-' | '\u{2010}'..='\u{2014}' | '\u{2212}')
}

/// Letters spelled one by one: `text[start..end]` says `words`.
struct Spelled {
    start: usize,
    end: usize,
    /// More than one only when the pauses say so ("J-A-C-K-S-O-N W-O-O").
    words: Vec<String>,
    style: Style,
}

impl Spelled {
    fn letters(&self) -> String {
        self.words.concat()
    }
}

/// The separator at the start of `text`: its style and length, when a single letter follows it.
fn separator(text: &str) -> Option<(Style, usize)> {
    let mark = text.chars().next()?;
    let rest = text.trim_start_matches(|c: char| {
        c.is_whitespace() || is_dash(c) || matches!(c, '.' | ',' | '，' | '、')
    });
    let len = text.len() - rest.len();
    let gap = &text[..len];
    let marks = gap.chars().filter(|c| !c.is_whitespace()).count();
    if len == 0 || marks > 1 || gap.contains('\n') || !starts_with_lone_letter(rest) {
        return None;
    }
    let style = match mark {
        c if is_dash(c) => Style::Dashes,
        '.' if marks == 1 => Style::Dots,
        _ if gap.chars().any(is_dash) => Style::Dashes,
        _ => Style::Spaces,
    };
    Some((style, len))
}

fn starts_with_lone_letter(text: &str) -> bool {
    let mut chars = text.chars();
    chars.next().is_some_and(|c| c.is_ascii_alphabetic())
        && !chars
            .next()
            .is_some_and(|c| is_word_char(c) || matches!(c, '\'' | '’'))
}

/// Letters and digits of Latin words; Chinese may touch a spelled word directly.
fn is_word_char(c: char) -> bool {
    c.is_ascii_digit() || c == '_' || super::scripts::latin(c)
}

/// The spelled letters starting at `start`, if there are enough of them.
fn spelled_at(text: &str, start: usize) -> Option<Spelled> {
    if !starts_with_lone_letter(&text[start..]) {
        return None;
    }
    let mut words = vec![text[start..=start].to_string()];
    let mut end = start + 1;
    let mut style = None;
    while let Some((found, len)) = separator(&text[end..]) {
        let next = end + len;
        match style {
            None => style = Some(found),
            Some(current) if current == found => {}
            // "J-A-C-K-S-O-N W-O-O": the pause between two spelled words.
            Some(Style::Dashes)
                if found == Style::Spaces
                    && matches!(separator(&text[next + 1..]), Some((Style::Dashes, _))) =>
            {
                words.push(String::new());
            }
            Some(_) => break,
        }
        words.last_mut()?.push_str(&text[next..=next]);
        end = next + 1;
    }
    let style = style?;
    // The last dot of "B.I.O.M.E." belongs to the letters unless it ends the sentence.
    if style == Style::Dots && text[end..].starts_with('.') {
        let after = text[end + 1..].trim_start();
        if after.starts_with(|c: char| c.is_lowercase() || c == ',') {
            end += 1;
        }
    }
    let spelled = Spelled {
        start,
        end,
        words,
        style,
    };
    let letters = spelled.letters().to_ascii_lowercase();
    // "options A, B, C, D" and "W, X, Y": a row of the alphabet names things.
    let alphabet = letters.as_bytes().windows(2).all(|w| w[1] == w[0] + 1);
    (letters.len() >= MIN_LETTERS && !alphabet).then_some(spelled)
}

/// The consonants of a word by sound, without vowels and silent letters: Bawlim and Baulm are
/// "blm", Zastand and Zustand "sstnt". A recognizer that does not know a word mostly gets these right.
fn sounds(word: &str) -> Vec<char> {
    let letters: Vec<char> = word
        .to_lowercase()
        .chars()
        .filter(|c| c.is_ascii_alphabetic())
        .collect();
    let mut sounds: Vec<char> = Vec::new();
    for (i, &c) in letters.iter().enumerate() {
        let next = letters.get(i + 1).copied();
        let sound = match c {
            'b' | 'p' | 'f' | 'v' => 'b',
            'c' if matches!(next, Some('e' | 'i' | 'y')) => 's',
            'c' | 'k' | 'q' | 'g' => 'k',
            's' | 'z' => 's',
            'x' => {
                sounds.push('k');
                's'
            }
            'd' | 't' => 't',
            'j' | 'l' | 'm' | 'n' | 'r' => c,
            _ => continue,
        };
        let doubled = i > 0 && sounds.last() == Some(&sound) && !is_vowel(letters[i - 1]);
        if !doubled {
            sounds.push(sound);
        }
    }
    sounds
}

fn is_vowel(c: char) -> bool {
    matches!(c.to_ascii_lowercase(), 'a' | 'e' | 'i' | 'o' | 'u' | 'y')
}

fn edit_distance<T: PartialEq>(a: &[T], b: &[T]) -> usize {
    let mut row: Vec<usize> = (0..=b.len()).collect();
    for (i, x) in a.iter().enumerate() {
        let mut diagonal = row[0];
        row[0] = i + 1;
        for (j, y) in b.iter().enumerate() {
            let above = row[j + 1];
            row[j + 1] = (diagonal + usize::from(x != y))
                .min(above + 1)
                .min(row[j] + 1);
            diagonal = above;
        }
    }
    row[b.len()]
}

/// How alike two words sound, 0 to 1. Words that start differently are not alike.
fn alike(heard: &str, spelled: &str) -> f32 {
    let (heard, spelled) = (heard.to_lowercase(), spelled.to_lowercase());
    if heard == spelled {
        return 1.0;
    }
    let (a, b) = (sounds(&heard), sounds(&spelled));
    let starts_with_vowel = |word: &str| word.starts_with(is_vowel);
    let same_start = match (starts_with_vowel(&heard), starts_with_vowel(&spelled)) {
        (true, true) => true,
        (false, false) => a.first() == b.first(),
        _ => false,
    };
    let longest = a.len().max(b.len());
    if !same_start || longest == 0 {
        return 0.0;
    }
    // A hair under 1, so that an exact match always wins.
    0.99 * (1.0 - edit_distance(&a, &b) as f32 / longest as f32)
}

/// The last `MAX_HEARD_WORDS` words of `text`, which must end in one, as byte starts, last first.
fn last_words(text: &str) -> Vec<usize> {
    let mut starts = Vec::new();
    let mut end = text.len();
    while starts.len() < MAX_HEARD_WORDS {
        let word = text[..end]
            .char_indices()
            .rev()
            .take_while(|(_, c)| is_word_char(*c) || matches!(c, '\'' | '’'))
            .last()
            .map(|(i, _)| i);
        let Some(start) = word else { break };
        starts.push(start);
        let before = text[..start].trim_end_matches(' ');
        if before.len() == start {
            break;
        }
        end = before.len();
    }
    starts
}

fn capitalized(word: &str) -> String {
    let mut chars = word.chars();
    chars
        .next()
        .map(|first| first.to_uppercase().chain(chars).collect())
        .unwrap_or_default()
}

/// The spelled words as ordinary text in the heard word's place.
fn written(spelled: &Spelled, heard: &str, before: &str) -> String {
    let letters = spelled.letters();
    let plain: String = heard.chars().filter(|c| !c.is_whitespace()).collect();
    // Spelled as heard ("Maya Chen M-A-Y-A-C-H-E-N"): the heard text already has its capitals.
    if plain.eq_ignore_ascii_case(&letters) {
        return heard.to_string();
    }
    let mut words: Vec<String> = spelled.words.iter().map(|w| w.to_lowercase()).collect();
    // A full name spelled in one go splits where the heard words do.
    if let ([all], Some((first, _))) = (words.as_slice(), heard.split_once(' ')) {
        if let Some(rest) = all.strip_prefix(&first.to_lowercase()) {
            if rest.len() >= 2 {
                words = vec![first.to_lowercase(), rest.to_string()];
            }
        }
    }
    let before = before.trim_end();
    let starts_sentence =
        before.is_empty() || before.ends_with(['.', '!', '?', '。', '！', '？', '\n']);
    let recent: Vec<String> = before
        .split_whitespace()
        .rev()
        .take(3)
        .map(str::to_lowercase)
        .collect();
    let is_noun = recent
        .first()
        .is_some_and(|word| BEFORE_A_NOUN.contains(&word.as_str()))
        || recent.iter().any(|word| word == "word");
    let name = heard.starts_with(char::is_uppercase) && (starts_sentence || !is_noun);
    words
        .iter()
        .enumerate()
        .map(|(i, word)| {
            if name && (i == 0 || !starts_sentence || heard.contains(' ')) {
                capitalized(word)
            } else {
                word.clone()
            }
        })
        .collect::<Vec<_>>()
        .join(" ")
}

/// One replacement: `text[start..end]` becomes `word`.
struct Replacement {
    start: usize,
    end: usize,
    word: String,
}

fn replacement(text: &str, from: usize, spelled: &Spelled) -> Option<Replacement> {
    let before = &text[from..spelled.start];
    let cue = CUE.captures(before)?;
    let cue_start = from + cue.get(0)?.start();
    let says_spelled = cue.name("spell").is_some();
    let needed = if says_spelled {
        ALIKE_AFTER_SPELLED
    } else if cue.name("thats").is_some() {
        ALIKE_AFTER_THATS
    } else {
        ALIKE_WITHOUT_CUE
    };

    let letters = spelled.letters();
    let heard_end = cue_start;
    let mut best: Option<(f32, usize)> = None;
    for start in last_words(&text[from..heard_end]) {
        let start = from + start;
        let heard: String = text[start..heard_end].split(' ').collect();
        let heard = heard.trim_end_matches("'s").trim_end_matches("’s");
        let score = alike(heard, &letters);
        if best.is_none_or(|(top, _)| score > top) {
            best = Some((score, start));
        }
    }

    // A spoken "I" or "a" after spaced letters is the next word, if the word fits without it.
    let mut end = spelled.end;
    let mut words = spelled.words.clone();
    if spelled.style == Style::Spaces && letters.len() > MIN_LETTERS {
        let shorter = &letters[..letters.len() - 1];
        if let Some((score, start)) = best {
            let heard: String = text[start..heard_end].split(' ').collect();
            let last = letters.to_ascii_lowercase();
            if last.ends_with(['i', 'a']) && score < 1.0 && heard.eq_ignore_ascii_case(shorter) {
                end -= 1;
                end = text[..end].trim_end().len();
                words = vec![shorter.to_string()];
                best = Some((1.0, start));
            }
        }
    }
    let spelled = Spelled {
        start: spelled.start,
        end,
        words,
        style: spelled.style,
    };

    let Some((_, start)) = best.filter(|(score, _)| *score >= needed) else {
        // "a word spelled B-I-O-M-E": nothing heard to replace, but the letters are a word.
        return says_spelled.then(|| Replacement {
            start: spelled.start,
            end: spelled.end,
            word: spelled.words.join(" ").to_lowercase(),
        });
    };
    let heard = &text[start..heard_end];
    let word = written(&spelled, heard, &text[..start]);

    // The commas or brackets around the letters go with them.
    let opening = text[heard_end..spelled.start].trim_start().chars().next();
    let mut end = spelled.end;
    let mut after = text[end..].chars();
    match (opening, after.next()) {
        (_, Some(c)) if matches!(c, '"' | '”' | '’' | '\'') && after.as_str().is_empty() => {
            end = text.len();
        }
        (Some('(' | '（'), Some(c @ (')' | '）'))) => end += c.len_utf8(),
        // A Chinese comma also ends the clause, so it stays.
        (Some(','), Some(c @ ',')) => end += c.len_utf8(),
        _ => {}
    }
    Some(Replacement { start, end, word })
}

/// The transcript with each word the speaker spelled letter by letter written once, as spelled.
pub fn resolve_spelled_words(transcript: &str) -> Cow<'_, str> {
    let mut out = String::new();
    let mut copied = 0;
    let mut at = 0;
    while let Some(c) = transcript[at..].chars().next() {
        let inside_word = transcript[..at].ends_with(is_word_char);
        let spelled = (!inside_word).then(|| spelled_at(transcript, at)).flatten();
        let Some(spelled) = spelled else {
            at += c.len_utf8();
            continue;
        };
        at = spelled.end;
        if let Some(found) = replacement(transcript, copied, &spelled) {
            out.push_str(&transcript[copied..found.start]);
            out.push_str(&found.word);
            copied = found.end;
            at = at.max(copied);
        }
    }
    if copied == 0 {
        return Cow::Borrowed(transcript);
    }
    out.push_str(&transcript[copied..]);
    Cow::Owned(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[track_caller]
    fn check(cases: &[(&str, &str)]) {
        for (spoken, written) in cases {
            assert_eq!(&resolve_spelled_words(spoken), written, "{spoken}");
        }
    }

    #[test]
    fn a_misheard_word_is_replaced_by_its_spelling() {
        check(&[
            (
                "There's a word called Bawlim, which spells B-I-O-M-E.",
                "There's a word called biome.",
            ),
            (
                "there is a word called Bawlim B-I-O-M-E and I want it",
                "there is a word called biome and I want it",
            ),
            (
                "So the Bawlim, it spells B-I-O-M-E, should change.",
                "So the biome should change.",
            ),
            (
                "I want every Bawlim, B I O M E, to have weather.",
                "I want every biome to have weather.",
            ),
            (
                "The area is a Baulm. It's spelled B, I, O, M, E. Please add three.",
                "The area is a biome. Please add three.",
            ),
            (
                "Please add a Bylm, B.I.O.M.E., selector.",
                "Please add a biome selector.",
            ),
            (
                "The Bawlim (B\u{2011}I\u{2011}O\u{2011}M\u{2011}E) is big.",
                "The biome is big.",
            ),
            ("Bawlim, B-I-O-M-E.", "Biome."),
            ("I think it is biome, B-I-O-M-E.", "I think it is biome."),
        ]);
    }

    #[test]
    fn names_keep_their_capitals() {
        check(&[
            (
                "We use Zastand, Z-U-S-T-A-N-D, for the state.",
                "We use Zustand for the state.",
            ),
            (
                "Deploy it with Cooper Netties, that's K-U-B-E-R-N-E-T-E-S, today.",
                "Deploy it with Kubernetes today.",
            ),
            (
                "She is called Shavon, S-I-O-B-H-A-N, and joins on Monday.",
                "She is called Siobhan and joins on Monday.",
            ),
            (
                "Ask Jaxon Wu, J-A-C-K-S-O-N W-O-O, about it.",
                "Ask Jackson Woo about it.",
            ),
            (
                "Ask Maya Chen M-A-Y-A-C-H-E-N about it.",
                "Ask Maya Chen about it.",
            ),
            (
                "Ask Maya Chan M-A-Y-A-C-H-E-N about it.",
                "Ask Maya Chen about it.",
            ),
            ("It is NASA, N-A-S-A.", "It is NASA."),
            ("email Priya P R I Y A I think", "email Priya I think"),
        ]);
    }

    #[test]
    fn a_heard_word_touches_chinese() {
        check(&[
            (
                "我想加一個新嘅Bawlim，B-I-O-M-E，你覺得點？",
                "我想加一個新嘅Biome，你覺得點？",
            ),
            ("我聽日約咗Maya M-A-Y-A食飯", "我聽日約咗Maya食飯"),
            ("嗰個字叫Bawlim，串法係B-I-O-M-E。", "嗰個字叫Biome。"),
        ]);
    }

    #[test]
    fn a_word_given_only_by_its_letters_is_joined_after_a_cue() {
        check(&[(
            "Add a word spelled Z-O-R-B-L to the list",
            "Add a word spelled zorbl to the list",
        )]);
    }

    #[test]
    fn other_letters_stay() {
        for text in [
            "Plans A, B and C are fine",
            "Use options A, B, C, D for the quiz",
            "The vitamins A, B, C, D and E are in the box.",
            "fix the A P I and the U I",
            "open the U R L and the P D F",
            "I work with the U.S. team and the F.B.I. on this.",
            "Press Control-A, then Control-C",
            "Use W, A, S, D to move",
            "He got an A, a B and a C",
            "The HTTP API returns JSON, spelled in capital letters.",
            "a well-known X-ray and a T-shirt",
            "I spell it like that",
            "第一係A、B、C三個選擇",
            "",
        ] {
            assert!(
                matches!(resolve_spelled_words(text), Cow::Borrowed(same) if same == text),
                "{text} -> {}",
                resolve_spelled_words(text)
            );
        }
    }

    #[test]
    fn resolving_twice_changes_nothing() {
        let once =
            resolve_spelled_words("a Bawlim, B-I-O-M-E, and Zastand, Z-U-S-T-A-N-D").into_owned();
        assert_eq!(once, "a biome and Zustand");
        assert_eq!(resolve_spelled_words(&once), once);
    }
}
