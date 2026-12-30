//! A speaker who corrects themselves wants only the correction: "let's meet at six, sorry, I mean
//! at four" is "let's meet at four", and 「我哋六點喺樓下等，唔好意思，我意思係四點」 is
//! 「我哋四點喺樓下等」. The prompt asks for this too, but a small model often keeps both
//! versions, most of all in Chinese, Japanese and Spanish, so the transcript sent to polish has
//! the correction applied.
//!
//! A correction has three parts: the words given up, a cue ("I mean", "no wait", 唔係, 不对,
//! いや, "perdón"), and the words that replace them. The cue alone is not enough: "I mean it",
//! "sorry for the delay", 「我唔係好鍾意」 and 「这不是我的问题」 are not corrections. The two sides
//! must also line up, in one of three ways:
//!
//! - the correction starts with the same words: "to Tom, sorry, to Jerry";
//! - it ends with the same words: 「月曜日に送ります、いや、火曜日に送ります」;
//! - it replaces a number, day, month, time of day or name with another of the same kind:
//!   "Friday, no, Monday", 「兩張飛，唔係唔係，三張飛」.
//!
//! A weak cue (an apology, a bare "no", いや) needs the last kind of match, or one that also
//! changes such a word. A negation (唔係, 不是) corrects only before a pause, when repeated
//! (唔係唔係) or before 係/是: 「我要兩個唔係三個」 can mean "two, not three". Text after a colon
//! or inside quotation marks is left alone, since it may be an example of a correction.
//!
//! What is not matched stays for the polish model.

use std::borrow::Cow;

/// How far back, in words or Chinese characters, the replaced words may start.
const MAX_BACK: usize = 12;
/// The longest repeated start ("send it to") and the longest replaced start of a Japanese or
/// Chinese correction that repeats its end.
const MAX_HEAD: usize = 4;
/// A repeated end must be at least this long to align two Chinese or Japanese clauses.
const MIN_TAIL: usize = 2;
/// The most corrections applied to one dictation.
const MAX_CORRECTIONS: usize = 8;

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
enum Kind {
    /// A Latin, Cyrillic or other spaced word, or a number such as 3:30 or 24.99.
    Word,
    /// One Chinese character, kana or Hangul syllable.
    Cjk,
    Pause,
    End,
    Colon,
    Quote,
}

#[derive(Debug)]
struct Token {
    start: usize,
    end: usize,
    kind: Kind,
    /// Lowercase, with curly apostrophes made straight.
    norm: String,
}

fn is_cjk(c: char) -> bool {
    matches!(c,
        '\u{3040}'..='\u{30ff}'
        | '\u{3400}'..='\u{4dbf}'
        | '\u{4e00}'..='\u{9fff}'
        | '\u{ac00}'..='\u{d7af}'
        | '\u{f900}'..='\u{faff}'
    )
}

fn is_word_char(c: char) -> bool {
    (c.is_alphanumeric() && !is_cjk(c)) || c == '_'
}

fn tokens(text: &str) -> Vec<Token> {
    let chars: Vec<(usize, char)> = text.char_indices().collect();
    let end_of = |i: usize| chars.get(i).map_or(text.len(), |(at, _)| *at);
    let mut out = Vec::new();
    let mut i = 0;
    while let Some(&(start, c)) = chars.get(i) {
        let kind = if is_cjk(c) {
            Some(Kind::Cjk)
        } else if is_word_char(c) {
            let mut j = i + 1;
            while let Some(&(_, d)) = chars.get(j) {
                if is_word_char(d) {
                    j += 1;
                    continue;
                }
                let next = chars.get(j + 1).map(|(_, n)| *n);
                let joins = match d {
                    '\'' | '’' | '-' | '\u{2010}' => next.is_some_and(is_word_char),
                    '.' | ':' | ',' => {
                        chars[j - 1].1.is_ascii_digit() && next.is_some_and(|n| n.is_ascii_digit())
                    }
                    _ => false,
                };
                if !joins {
                    break;
                }
                j += 2;
            }
            out.push(Token {
                start,
                end: end_of(j),
                kind: Kind::Word,
                norm: text[start..end_of(j)].to_lowercase().replace('’', "'"),
            });
            i = j;
            continue;
        } else {
            match c {
                ',' | '，' | '、' | ';' | '；' | '…' | '–' | '—' | '(' | ')' | '（' | '）' => {
                    Some(Kind::Pause)
                }
                '.' | '!' | '?' | '。' | '！' | '？' | '\n' => Some(Kind::End),
                ':' | '：' => Some(Kind::Colon),
                '"' | '“' | '”' | '「' | '」' | '『' | '』' => Some(Kind::Quote),
                _ => None,
            }
        };
        if let Some(kind) = kind {
            out.push(Token {
                start,
                end: end_of(i + 1),
                kind,
                norm: c.to_lowercase().collect(),
            });
        }
        i += 1;
    }
    out
}

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
enum Strength {
    /// Says the speaker is correcting: "I mean", "no wait", 講錯, 不对.
    Strong,
    /// Often a correction, often not: an apology, a bare "no", いや.
    Weak,
    /// 唔係 and 不是: a correction only before a pause, when repeated or before 係/是.
    Negation,
}

use Strength::{Negation, Strong, Weak};

/// The cues, lowercase. Latin cues are words; Chinese and Japanese ones are characters.
const CUES: &[(&str, Strength)] = &[
    // English
    ("i mean", Strong),
    ("i meant", Strong),
    ("no wait", Strong),
    ("wait no", Strong),
    ("scratch that", Strong),
    ("make that", Strong),
    ("make it", Strong),
    ("or rather", Strong),
    ("actually no", Strong),
    ("no actually", Strong),
    ("oh no", Strong),
    ("my bad", Strong),
    ("let me rephrase", Strong),
    ("correction", Strong),
    ("oops", Strong),
    ("i'm sorry", Weak),
    ("sorry", Weak),
    ("wait", Weak),
    ("no", Weak),
    ("nope", Weak),
    // Spanish
    ("quiero decir", Strong),
    ("mejor dicho", Strong),
    ("no espera", Strong),
    ("corrijo", Strong),
    ("digo", Strong),
    ("perdón", Weak),
    ("perdon", Weak),
    ("espera", Weak),
    ("mejor", Weak),
    // French
    ("je veux dire", Strong),
    ("je voulais dire", Strong),
    ("ou plutôt", Strong),
    ("non attends", Strong),
    ("pardon", Weak),
    ("attends", Weak),
    ("non", Weak),
    ("plutôt", Weak),
    // German
    ("ich meine", Strong),
    ("ich wollte sagen", Strong),
    ("besser gesagt", Strong),
    ("nein warte", Strong),
    ("entschuldigung", Weak),
    ("warte", Weak),
    ("nein", Weak),
    ("lieber", Weak),
    // Cantonese
    ("講錯咗", Strong),
    ("講錯", Strong),
    ("讲错", Strong),
    ("我意思係", Strong),
    ("我係話", Strong),
    ("應該係", Strong),
    ("唔好意思", Weak),
    ("唔係", Negation),
    // Mandarin
    ("我的意思是", Strong),
    ("說錯了", Strong),
    ("说错了", Strong),
    ("說錯", Strong),
    ("说错", Strong),
    ("我是說", Strong),
    ("我是说", Strong),
    ("應該是", Strong),
    ("应该是", Strong),
    ("不對", Strong),
    ("不对", Strong),
    ("不好意思", Weak),
    ("不是", Negation),
    // Japanese
    ("間違えた", Strong),
    ("まちがえた", Strong),
    ("訂正", Strong),
    ("すみません", Weak),
    ("ごめん", Weak),
    ("失礼", Weak),
    ("違う", Weak),
    ("ちがう", Weak),
    ("いや", Weak),
    ("やっぱり", Weak),
    ("やっぱ", Weak),
];

/// Cues that correct only before a pause or another cue: "wait for me" and "the correction is"
/// are ordinary words.
const NEEDS_PAUSE: &[&str] = &["wait", "espera", "attends", "warte", "correction"];
/// Apologies that are apologies: "sorry for the delay".
const APOLOGIES: &[&str] = &[
    "i'm sorry",
    "sorry",
    "perdón",
    "perdon",
    "pardon",
    "entschuldigung",
];
const AFTER_AN_APOLOGY: &[&str] = &[
    "for", "about", "if", "that", "but", "i", "we", "you", "it", "this", "por", "pour", "de",
    "für", "dass", "que",
];
/// "no one", "no longer", "no problem": "no" as a word.
const AFTER_A_PLAIN_NO: &[&str] = &[
    "one", "longer", "more", "matter", "problem", "problems", "idea", "way", "doubt", "need",
    "thanks", "worries", "less", "sooner", "body", "es", "está", "hay", "puedo", "sé", "lo", "la",
    "le",
];
const BEFORE_A_PLAIN_NO: &[&str] = &["or", "and", "yes", "o", "y", "ou", "et", "oder", "und"];
/// Before a cue, these quote it: "he said sorry", "what I mean is".
const QUOTING: &[&str] = &[
    "say", "said", "says", "saying", "tell", "told", "what", "you", "know", "dice", "dijo", "dit",
    "sagt", "sagte",
];
/// Spanish "te digo que": "digo" is "I tell".
const BEFORE_A_PLAIN_DIGO: &[&str] = &["te", "le", "les", "lo", "se", "me", "nos", "os", "ya"];
/// Sounds and words that may sit between cues: "sorry, um, I mean", "oh no", 「唔係，係」.
const JOINERS: &[&str] = &[
    "oh", "ah", "ach", "uh", "哦", "噢", "喔", "嗯", "呃", "係", "是",
];
/// Interjections just before a cue go with it: "ah no", 「哦不对」.
const INTERJECTIONS: &[&str] = &[
    "oh", "ah", "ach", "uh", "哦", "噢", "喔", "嗯", "呃", "あ", "え",
];
/// Words a correction may start with before its number or day: "no, it's Monday".
const SKIPPABLE: &[&str] = &[
    "it's", "it", "is", "that's", "es", "son", "c'est", "ist", "係", "是", "改", "成", "就", "做",
];
/// What may follow the new number or day without adding to it: a particle, or "make it" in
/// Japanese (「2時にしよう」).
const ENDINGS: &[&str] = &[
    "",
    "please",
    "instead",
    "then",
    "にしよう",
    "にしましょう",
    "にして",
    "にしてください",
    "にします",
    "でお願いします",
    "でお願い",
    "です",
    "でした",
    "だ",
];
/// Chinese and Japanese particles, any number of which may end a correction.
const PARTICLES: &str = "啊呀喇啦嘅㗎呢吧了的嘛囉喔よねな";

/// The cues, split into units once.
fn cue_units() -> &'static [(Vec<String>, Strength)] {
    static CUE_UNITS: std::sync::LazyLock<Vec<(Vec<String>, Strength)>> =
        std::sync::LazyLock::new(|| {
            let mut cues: Vec<(Vec<String>, Strength)> = CUES
                .iter()
                .map(|(cue, strength)| {
                    let units = if cue.chars().any(is_cjk) {
                        cue.chars().map(String::from).collect()
                    } else {
                        cue.split_whitespace().map(String::from).collect()
                    };
                    (units, *strength)
                })
                .collect();
            // Longest first, so "no wait" wins over "no".
            cues.sort_by_key(|(units, _)| std::cmp::Reverse(units.len()));
            cues
        });
    &CUE_UNITS
}

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
enum Category {
    Number,
    Day,
    Month,
    TimeOfDay,
    Name,
}

const NUMBER_WORDS: &[&str] = &[
    "zero",
    "one",
    "two",
    "three",
    "four",
    "five",
    "six",
    "seven",
    "eight",
    "nine",
    "ten",
    "eleven",
    "twelve",
    "thirteen",
    "fourteen",
    "fifteen",
    "sixteen",
    "seventeen",
    "eighteen",
    "nineteen",
    "twenty",
    "thirty",
    "forty",
    "fifty",
    "sixty",
    "seventy",
    "eighty",
    "ninety",
    "hundred",
    "thousand",
    "million",
    "half",
    "dozen",
    "first",
    "second",
    "third",
    "fourth",
    "fifth",
    "sixth",
    "seventh",
    "eighth",
    "ninth",
    "tenth",
    "eleventh",
    "twelfth",
    "twentieth",
    "thirtieth",
    "point",
    "dos",
    "tres",
    "cuatro",
    "cinco",
    "seis",
    "siete",
    "ocho",
    "nueve",
    "diez",
    "trece",
    "catorce",
    "quince",
    "dieciséis",
    "diecisiete",
    "dieciocho",
    "diecinueve",
    "uno",
    "una",
    "once",
    "doce",
    "veinte",
    "treinta",
    "cuarenta",
    "cincuenta",
    "cien",
    "mil",
    "deux",
    "trois",
    "quatre",
    "cinq",
    "sept",
    "huit",
    "neuf",
    "dix",
    "treize",
    "quatorze",
    "quinze",
    "seize",
    "un",
    "une",
    "onze",
    "douze",
    "vingt",
    "trente",
    "quarante",
    "cinquante",
    "cent",
    "mille",
    "zwei",
    "drei",
    "vier",
    "fünf",
    "sechs",
    "sieben",
    "acht",
    "neun",
    "zehn",
    "dreizehn",
    "vierzehn",
    "fünfzehn",
    "sechzehn",
    "siebzehn",
    "achtzehn",
    "neunzehn",
    "ein",
    "eine",
    "elf",
    "zwölf",
    "zwanzig",
    "dreißig",
    "vierzig",
    "fünfzig",
    "hundert",
    "tausend",
];
const DAY_WORDS: &[&str] = &[
    "monday",
    "tuesday",
    "wednesday",
    "thursday",
    "friday",
    "saturday",
    "sunday",
    "today",
    "tomorrow",
    "tonight",
    "yesterday",
    "lunes",
    "martes",
    "miércoles",
    "jueves",
    "viernes",
    "sábado",
    "domingo",
    "hoy",
    "ayer",
    "lundi",
    "mardi",
    "mercredi",
    "jeudi",
    "vendredi",
    "samedi",
    "dimanche",
    "demain",
    "aujourd'hui",
    "hier",
    "montag",
    "dienstag",
    "mittwoch",
    "donnerstag",
    "freitag",
    "samstag",
    "sonntag",
    "heute",
    "gestern",
];
const MONTH_WORDS: &[&str] = &[
    "january",
    "february",
    "april",
    "june",
    "july",
    "august",
    "september",
    "october",
    "november",
    "december",
    "enero",
    "febrero",
    "marzo",
    "abril",
    "mayo",
    "junio",
    "julio",
    "agosto",
    "septiembre",
    "octubre",
    "noviembre",
    "diciembre",
    "janvier",
    "février",
    "mars",
    "avril",
    "juin",
    "juillet",
    "août",
    "septembre",
    "octobre",
    "novembre",
    "décembre",
    "januar",
    "februar",
    "märz",
    "juni",
    "juli",
    "oktober",
    "dezember",
];
const TIME_OF_DAY_WORDS: &[&str] = &[
    "morning",
    "afternoon",
    "evening",
    "night",
    "noon",
    "midnight",
    "tarde",
    "noche",
    "matin",
    "soir",
    "après-midi",
    "abend",
    "nachmittag",
];
const CJK_NUMERALS: &str = "〇零一二三四五六七八九十百千萬万兩两半";
/// Measure words and units after a Chinese or Japanese number: 六點, 三張, 二十號, 四時.
const CJK_UNITS: &str =
    "點点時时號号個个位張张蚊元塊块歲岁分秒月日年本隻只件條条次度杯碗份間间層层樓楼人週周";
const CJK_DAY_PREFIXES: &str = "下上今呢這这本";
const CJK_DAYS: &[&str] = &[
    "今日", "明日", "聽日", "听日", "今天", "明天", "後日", "后天", "後天", "昨天", "尋日",
];
const CJK_WEEK: &[&str] = &["星期", "禮拜", "礼拜", "周", "週"];
const CJK_TIMES_OF_DAY: &[&str] = &[
    "上午", "下午", "中午", "晚上", "早上", "朝早", "下晝", "晏晝", "夜晚", "今晚", "朝",
];

/// The text's words and characters, with what separates them.
struct Units<'a> {
    text: &'a str,
    tokens: Vec<Token>,
    /// Indices of the words and characters in `tokens`.
    units: Vec<usize>,
}

impl<'a> Units<'a> {
    fn new(text: &'a str) -> Self {
        let tokens = tokens(text);
        let units = tokens
            .iter()
            .enumerate()
            .filter(|(_, t)| matches!(t.kind, Kind::Word | Kind::Cjk))
            .map(|(i, _)| i)
            .collect();
        Self {
            text,
            tokens,
            units,
        }
    }

    fn len(&self) -> usize {
        self.units.len()
    }

    fn unit(&self, i: usize) -> &Token {
        &self.tokens[self.units[i]]
    }

    fn norm(&self, i: usize) -> &str {
        &self.unit(i).norm
    }

    /// The marks between unit `i` and the next one.
    fn marks_after(&self, i: usize) -> impl Iterator<Item = Kind> + '_ {
        let to = self.units.get(i + 1).copied().unwrap_or(self.tokens.len());
        self.tokens[self.units[i] + 1..to].iter().map(|t| t.kind)
    }

    fn ends_sentence_after(&self, i: usize) -> bool {
        self.marks_after(i).any(|k| k == Kind::End)
    }

    fn pause_after(&self, i: usize) -> bool {
        i + 1 >= self.len() || self.marks_after(i).any(|k| k != Kind::Quote)
    }

    fn touches_cjk(&self, i: usize) -> bool {
        let neighbour = |j: usize| self.unit(j).kind == Kind::Cjk;
        (i > 0 && neighbour(i - 1) && self.marks_after(i - 1).next().is_none())
            || (i + 1 < self.len() && neighbour(i + 1) && self.marks_after(i).next().is_none())
    }

    fn starts_sentence(&self, i: usize) -> bool {
        i == 0 || self.ends_sentence_after(i - 1)
    }

    /// Units `from..to` as one string, for comparing: "下周二".
    fn joined(&self, from: usize, to: usize) -> String {
        (from..to)
            .map(|i| self.norm(i))
            .collect::<Vec<_>>()
            .join(" ")
    }

    fn cjk_run(&self, from: usize, max: usize) -> String {
        (from..self.len().min(from + max))
            .take_while(|&i| self.unit(i).kind == Kind::Cjk)
            .map(|i| self.norm(i))
            .collect()
    }

    /// The cue's length and strength at unit `i`, if one starts there.
    fn cue_at(&self, i: usize) -> Option<(usize, Strength)> {
        cue_units().iter().find_map(|(cue, strength)| {
            let n = cue.len();
            let matches = i + n <= self.len()
                && (0..n).all(|k| self.norm(i + k) == cue[k])
                && (0..n - 1).all(|k| !self.ends_sentence_after(i + k));
            matches.then_some((n, *strength))
        })
    }

    /// The units of a correction's cues from unit `i`: where they end, and how strong they are.
    fn cue_run(&self, i: usize) -> Option<(usize, Strength)> {
        let (n, first) = self.cue_at(i)?;
        let cue = self.joined(i, i + n);
        let before = i.checked_sub(1).map(|b| self.norm(b));
        let after = self.units.get(i + n).map(|_| self.norm(i + n));
        if before.is_some_and(|b| QUOTING.contains(&b) && !self.pause_after(i - 1)) {
            return None;
        }
        // 係唔係, 是不是, 对不对: a question, not a cue.
        if self.unit(i).kind == Kind::Cjk
            && before.is_some_and(|b| cue.ends_with(b) && cue.chars().count() > 1)
        {
            return None;
        }
        if cue == "no"
            && (before.is_some_and(|b| BEFORE_A_PLAIN_NO.contains(&b))
                || after.is_some_and(|a| AFTER_A_PLAIN_NO.contains(&a)))
        {
            return None;
        }
        if cue == "digo"
            && (before.is_some_and(|b| BEFORE_A_PLAIN_DIGO.contains(&b)) || after == Some("que"))
        {
            return None;
        }

        let mut end = i + n;
        let mut strength = first;
        let mut cues = 1;
        let mut negation_ok = first != Negation || self.pause_after(end - 1);
        let mut needs_pause_ok = !NEEDS_PAUSE.contains(&cue.as_str()) || self.pause_after(end - 1);
        let mut last_cue = cue;
        loop {
            let mut next = end;
            while next < self.len() && JOINERS.contains(&self.norm(next)) {
                if matches!(self.norm(next), "係" | "是") && first == Negation {
                    negation_ok = true;
                }
                next += 1;
            }
            let Some((n, more)) = (next < self.len()).then(|| self.cue_at(next)).flatten() else {
                break;
            };
            cues += 1;
            negation_ok = true;
            needs_pause_ok = true;
            strength = match (strength, more) {
                (Strong, _) | (_, Strong) => Strong,
                _ => Weak,
            };
            last_cue = self.joined(next, next + n);
            end = next + n;
        }
        // Joiners after the last cue ("唔係，係 Paul") belong to the run.
        while end < self.len() && JOINERS.contains(&self.norm(end)) {
            if matches!(self.norm(end), "係" | "是") && first == Negation {
                negation_ok = true;
            }
            end += 1;
        }
        if !negation_ok || !needs_pause_ok {
            return None;
        }
        if strength == Negation {
            strength = Weak;
        }
        let next = self.units.get(end).map(|_| self.norm(end));
        if cues == 1
            && APOLOGIES.contains(&last_cue.as_str())
            && next.is_some_and(|n| AFTER_AN_APOLOGY.contains(&n))
        {
            return None;
        }
        Some((end, strength))
    }

    /// The category of the words starting at unit `i`, and how many units they take.
    fn category_at(&self, i: usize) -> Option<(Category, usize)> {
        let token = self.unit(i);
        let norm = token.norm.as_str();
        if token.kind == Kind::Word {
            let numeric =
                |w: &str| w.chars().any(|c| c.is_ascii_digit()) || NUMBER_WORDS.contains(&w);
            if numeric(norm) {
                let mut n = 1;
                while i + n < self.len()
                    && !self.pause_after(i + n - 1)
                    && self.unit(i + n).kind == Kind::Word
                    && numeric(self.norm(i + n))
                {
                    n += 1;
                }
                // "4點": a digit with a Chinese unit.
                if i + n < self.len()
                    && self.unit(i + n).kind == Kind::Cjk
                    && !self.pause_after(i + n - 1)
                    && CJK_UNITS.contains(self.norm(i + n))
                {
                    n += 1;
                }
                return Some((Category::Number, n));
            }
            if DAY_WORDS.contains(&norm) {
                return Some((Category::Day, 1));
            }
            let capital = self.text[token.start..].starts_with(char::is_uppercase);
            if MONTH_WORDS.contains(&norm) || (capital && matches!(norm, "may" | "march")) {
                return Some((Category::Month, 1));
            }
            if TIME_OF_DAY_WORDS.contains(&norm) {
                return Some((Category::TimeOfDay, 1));
            }
            let name =
                (capital && !self.starts_sentence(i) && !norm.starts_with("i'") && norm != "i")
                    || self.touches_cjk(i);
            return name.then_some((Category::Name, 1));
        }

        let run = self.cjk_run(i, 6);
        let chars: Vec<char> = run.chars().collect();
        let numerals = chars
            .iter()
            .take_while(|c| CJK_NUMERALS.contains(**c))
            .count();
        if numerals > 0 {
            let mut n = numerals;
            if chars.get(n).is_some_and(|c| CJK_UNITS.contains(*c)) {
                n += 1;
                if chars
                    .get(n)
                    .is_some_and(|c| matches!(c, '鐘' | '钟' | '半'))
                {
                    n += 1;
                }
            }
            return Some((Category::Number, n));
        }
        let skip = usize::from(chars.first().is_some_and(|c| CJK_DAY_PREFIXES.contains(*c)));
        let rest: String = chars[skip..].iter().collect();
        if let Some(day) = CJK_DAYS.iter().find(|d| rest.starts_with(**d)) {
            return Some((Category::Day, skip + day.chars().count()));
        }
        for week in CJK_WEEK {
            if let Some(after) = rest.strip_prefix(week) {
                if after.starts_with(|c: char| "一二三四五六日天".contains(c)) {
                    return Some((Category::Day, skip + week.chars().count() + 1));
                }
            }
        }
        // 月曜日 … 日曜日
        if chars.len() >= 3
            && "月火水木金土日".contains(chars[0])
            && chars[1] == '曜'
            && chars[2] == '日'
        {
            return Some((Category::Day, 3));
        }
        CJK_TIMES_OF_DAY
            .iter()
            .find(|t| run.starts_with(**t))
            .map(|t| (Category::TimeOfDay, t.chars().count()))
    }

    /// The unit that ends a Chinese or Japanese number (六點 → 點), to tell 六點 from 六個.
    fn measure(&self, at: usize, len: usize) -> Option<&str> {
        let last = self.norm(at + len - 1);
        (self.unit(at + len - 1).kind == Kind::Cjk && CJK_UNITS.contains(last)).then_some(last)
    }

    fn same_kind(&self, a: usize, b: usize) -> bool {
        match (self.category_at(a), self.category_at(b)) {
            (Some((ca, la)), Some((cb, lb))) => {
                ca == cb
                    && (ca != Category::Number || self.measure(a, la) == self.measure(b, lb))
                    && self.joined(a, a + la) != self.joined(b, b + lb)
            }
            _ => false,
        }
    }

    fn class(&self, i: usize) -> u8 {
        let c = self.norm(i).chars().next().unwrap_or(' ');
        match c {
            '\u{3040}'..='\u{30ff}' => 1,
            _ if is_cjk(c) => 2,
            _ => 3,
        }
    }
}

/// One correction: `text[start..end]` becomes `with`.
struct Edit {
    start: usize,
    end: usize,
    with: String,
}

/// The first correction in the text, if any.
fn first_correction(text: &str) -> Option<Edit> {
    let u = Units::new(text);
    let mut i = 0;
    while i < u.len() {
        let Some((run_end, strength)) = u.cue_run(i) else {
            i += 1;
            continue;
        };
        if let Some(edit) = correction(&u, i, run_end, strength) {
            return Some(edit);
        }
        i = run_end.max(i + 1);
    }
    None
}

fn correction(u: &Units, cue: usize, run_end: usize, strength: Strength) -> Option<Edit> {
    let mut cue = cue;
    while cue > 0
        && !u.ends_sentence_after(cue - 1)
        && (INTERJECTIONS.contains(&u.norm(cue - 1))
            || super::hesitations::is_latin_sound(u.norm(cue - 1)))
    {
        cue -= 1;
    }
    // The words before the cue: this sentence and the one before it ("at six. Sorry, at four").
    let mut back = cue;
    let mut ends = 0;
    while back > 0 && cue - back < MAX_BACK {
        if u.marks_after(back - 1).any(|k| k == Kind::Colon) {
            return None;
        }
        if u.ends_sentence_after(back - 1) {
            ends += 1;
            if ends > 1 {
                break;
            }
        }
        back -= 1;
    }
    let quotes = u.tokens[..u.units.get(cue).copied()?]
        .iter()
        .filter(|t| t.kind == Kind::Quote)
        .count();
    if quotes % 2 == 1 || cue == back {
        return None;
    }
    // The correction: the rest of the sentence.
    let mut fix_end = run_end;
    while fix_end < u.len() {
        fix_end += 1;
        if u.ends_sentence_after(fix_end - 1)
            || u.marks_after(fix_end - 1).any(|k| k == Kind::Colon)
        {
            break;
        }
    }
    if fix_end == run_end {
        return None;
    }
    let (l, r) = ((back, cue), (run_end, fix_end));
    head(u, l, r, strength)
        .or_else(|| category(u, l, r))
        .or_else(|| tail(u, l, r, strength))
}

fn same(u: &Units, a: usize, b: usize, n: usize) -> bool {
    (0..n).all(|k| u.norm(a + k) == u.norm(b + k))
}

fn capitalised_if_first(u: &Units, at: usize, text: &str) -> String {
    let opens = u.text[..u.unit(at).start].trim_end().is_empty()
        || u.text[..u.unit(at).start]
            .trim_end()
            .ends_with(['.', '!', '?', '\n']);
    if !opens {
        return text.to_string();
    }
    let mut chars = text.chars();
    chars
        .next()
        .map(|c| c.to_uppercase().chain(chars).collect())
        .unwrap_or_default()
}

/// Start again from `from`: the words from there to the cue give way to the correction.
fn restart(u: &Units, from: usize, fix: usize) -> Edit {
    Edit {
        start: u.unit(from).start,
        end: u.unit(fix).start,
        with: String::new(),
    }
    .capitalised(u, from, fix)
}

impl Edit {
    fn capitalised(mut self, u: &Units, from: usize, fix: usize) -> Self {
        if self.with.is_empty() {
            let first: String = u.text[u.unit(fix).start..]
                .chars()
                .next()
                .map(String::from)
                .unwrap_or_default();
            let upper = capitalised_if_first(u, from, &first);
            if upper != first {
                self.with = upper;
                self.end = u.unit(fix).start + first.len();
            }
        }
        self
    }
}

/// Put `fix_from..fix_to` in place of `from..to`, keeping the words after it up to the cue, and
/// drop the cue and the correction.
fn substitute(
    u: &Units,
    (from, to): (usize, usize),
    (fix_from, fix_to): (usize, usize),
    (cue, fix_end): (usize, usize),
) -> Edit {
    let fix = &u.text[u.unit(fix_from).start..u.unit(fix_to - 1).end];
    let kept = &u.text[u.unit(to - 1).end..u.unit(cue - 1).end];
    Edit {
        start: u.unit(from).start,
        end: u.unit(fix_end - 1).end,
        with: format!("{}{kept}", capitalised_if_first(u, from, fix)),
    }
}

/// The correction repeats the start of the words it replaces: "to Tom, sorry, to Jerry".
fn head(
    u: &Units,
    (back, cue): (usize, usize),
    (fix, fix_end): (usize, usize),
    strength: Strength,
) -> Option<Edit> {
    let fix_len = fix_end - fix;
    for h in (1..=MAX_HEAD.min(fix_len.saturating_sub(1))).rev() {
        for s in (back..cue.saturating_sub(h)).rev() {
            if !same(u, s, fix, h) || u.norm(s + h) == u.norm(fix + h) {
                continue;
            }
            let changes_a_kind = u.same_kind(s + h, fix + h);
            if strength != Strong && !changes_a_kind {
                continue;
            }
            let given_up = cue - s;
            // "to Tom on Monday, sorry, to Jerry": only Tom gives way.
            if fix_len < given_up && changes_a_kind && u.unit(s).kind == Kind::Word {
                let differing = (h..fix_len)
                    .filter(|&k| u.norm(s + k) != u.norm(fix + k))
                    .count();
                if differing <= 2 {
                    return Some(substitute(
                        u,
                        (s, s + fix_len),
                        (fix, fix_end),
                        (cue, fix_end),
                    ));
                }
            }
            return Some(restart(u, s, fix));
        }
    }
    None
}

/// A Chinese or Japanese correction that repeats the end of the words it replaces:
/// 「月曜日に送ります、いや、火曜日に送ります」.
fn tail(
    u: &Units,
    (back, cue): (usize, usize),
    (fix, fix_end): (usize, usize),
    strength: Strength,
) -> Option<Edit> {
    if u.unit(cue - 1).kind != Kind::Cjk || u.unit(fix).kind != Kind::Cjk {
        return None;
    }
    for k in 1..=MAX_HEAD.min(fix_end - fix) {
        let longest = (fix_end - fix - k).min(cue - back);
        for t in (MIN_TAIL..=longest).rev() {
            if !same(u, cue - t, fix + k, t) {
                continue;
            }
            // The replaced words: as many units as the correction's new start, of the same script.
            let class = u.class(fix);
            let mut from = cue - t;
            while from > back
                && cue - t - from < k
                && u.class(from - 1) == class
                && u.unit(from - 1).kind == Kind::Cjk
            {
                from -= 1;
            }
            let given_up = cue - t - from;
            if given_up == 0 || (given_up == k && same(u, from, fix, k)) {
                continue;
            }
            if strength != Strong && t < MIN_TAIL + 1 && !u.same_kind(from, fix) {
                continue;
            }
            return Some(restart(u, from, fix));
        }
    }
    None
}

/// The correction replaces a number, day, month, time of day or name: "Friday, no, Monday".
fn category(
    u: &Units,
    (back, cue): (usize, usize),
    (fix, fix_end): (usize, usize),
) -> Option<Edit> {
    for p in 0..=2.min(fix_end - fix - 1) {
        let b = fix + p;
        let Some((kind, b_len)) = u.category_at(b) else {
            continue;
        };
        if b + b_len > fix_end {
            continue;
        }
        for a in (back..cue).rev() {
            if cue - a > MAX_BACK {
                break;
            }
            let Some((a_kind, a_len)) = u.category_at(a) else {
                continue;
            };
            // Inside a longer number ("twenty four"): only its start counts.
            if a > back
                && u.category_at(a - 1)
                    .is_some_and(|(k, n)| k == a_kind && a - 1 + n > a)
            {
                continue;
            }
            if a_kind != kind || a + a_len > cue || !u.same_kind(a, b) {
                continue;
            }
            if kind == Category::Name && cue - (a + a_len) > 3 {
                continue;
            }
            // Cantonese often repeats just the verb, leaving its object implicit:
            // 六點開個會？唔係，都係七點先開。 Keep the object from the first clause.
            if u.measure(b, b_len)
                .is_some_and(|m| matches!(m, "點" | "点"))
                && u.joined(fix, b) == "都 係"
                && a + a_len < cue
                && !(a..cue - 1).any(|i| u.pause_after(i))
                && !(b..fix_end - 1).any(|i| u.pause_after(i))
                && (a == 0 || !matches!(u.norm(a - 1), "至" | "到"))
            {
                let verb = a + a_len;
                let suffix = u.joined(b + b_len, fix_end).replace(' ', "");
                let action = u.norm(verb);
                if matches!(
                    action,
                    "開" | "开" | "食" | "去" | "見" | "见" | "出" | "走" | "返"
                ) && (verb..cue).all(|i| u.category_at(i).is_none())
                    && (suffix.is_empty()
                        || suffix
                            .strip_prefix("先至")
                            .or_else(|| suffix.strip_prefix("先"))
                            == Some(action))
                {
                    let keep_from = verb + usize::from(!suffix.is_empty());
                    return Some(substitute(u, (a, keep_from), (b, fix_end), (cue, fix_end)));
                }
            }
            // The words before the number: repeated ("at four"), or a plain "it's".
            let (from, fix_from) = if p == 0 {
                (a, fix)
            } else if a >= back + p && (0..p).all(|k| alike(u.norm(a - p + k), u.norm(fix + k))) {
                (a - p, fix)
            } else if (fix..b).all(|k| SKIPPABLE.contains(&u.norm(k))) {
                (a, b)
            } else {
                continue;
            };
            let rest_fix: Vec<&str> = (b + b_len..fix_end).map(|k| u.norm(k)).collect();
            let rest_given: Vec<&str> = (a + a_len..cue).map(|k| u.norm(k)).collect();
            // The correction repeats all that followed the old number, if anything did: it replaces
            // both.
            if rest_fix.starts_with(&rest_given) {
                return Some(restart(u, from, fix_from));
            }
            if ends_a_correction(&rest_fix) {
                return Some(substitute(
                    u,
                    (from, a + a_len),
                    (fix_from, b + b_len),
                    (cue, fix_end),
                ));
            }
            if rest_given.starts_with(&rest_fix) {
                let n = rest_fix.len();
                return Some(substitute(
                    u,
                    (from, a + a_len + n),
                    (fix_from, b + b_len + n),
                    (cue, fix_end),
                ));
            }
        }
    }
    None
}

/// The same word, or two short words of one kind ("a la" and "a las").
fn alike(a: &str, b: &str) -> bool {
    a == b
        || (a.chars().count() <= 3
            && b.chars().count() <= 3
            && a.chars().next() == b.chars().next())
}

/// True when the rest of a correction after its new number or day adds nothing.
fn ends_a_correction(rest: &[&str]) -> bool {
    let joined = if rest.iter().any(|w| w.chars().any(is_cjk)) {
        rest.concat()
    } else {
        rest.join(" ")
    };
    let particles = |text: &str| text.chars().all(|c| PARTICLES.contains(c));
    ENDINGS.contains(&joined.as_str())
        || (rest.iter().all(|w| w.chars().count() == 1) && particles(&joined))
        || ENDINGS
            .iter()
            .any(|e| !e.is_empty() && joined.strip_prefix(e).is_some_and(particles))
}

/// The transcript with each self-correction applied: only the corrected words remain.
pub fn resolve_self_corrections(transcript: &str) -> Cow<'_, str> {
    let mut text = Cow::Borrowed(transcript);
    for _ in 0..MAX_CORRECTIONS {
        let Some(edit) = first_correction(&text) else {
            break;
        };
        let mut next = String::with_capacity(text.len());
        next.push_str(&text[..edit.start]);
        next.push_str(&edit.with);
        next.push_str(&text[edit.end..]);
        text = Cow::Owned(next);
    }
    text
}

#[cfg(test)]
mod tests {
    use super::resolve_self_corrections as fix;

    #[test]
    fn cantonese_time_repair_preserves_the_object() {
        assert_eq!(
            fix("我哋6點開個會？唔係，都係7點先開。"),
            "我哋7點先開個會。"
        );
        assert_eq!(fix("六點食飯，唔係，都係七點先至食。"), "七點先至食飯。");
        assert_eq!(fix("六點開會，唔係，都係七點。"), "七點開會。");
        for text in [
            "6點開會，唔係，都係7點先食。",
            "6點開會，7點先開。",
            "5點到6點開會，唔係，都係7點先開。",
            "6點開會，唔係都係7點先開？",
        ] {
            assert_eq!(fix(text), text);
        }
    }

    #[test]
    fn applies_corrections_in_many_languages() {
        for (said, meant) in [
            (
                "Let's get to a meeting at six. I'm sorry, I mean at four.",
                "Let's get to a meeting at four.",
            ),
            (
                "let's get to a meeting at six I'm sorry I mean at four",
                "let's get to a meeting at four",
            ),
            (
                "Can you send the report to Tom, sorry, to Jerry by tomorrow?",
                "Can you send the report to Jerry by tomorrow?",
            ),
            (
                "We need two servers, no wait, three servers for the launch.",
                "We need three servers for the launch.",
            ),
            (
                "The flight leaves on Tuesday, actually no, on Wednesday morning.",
                "The flight leaves on Wednesday morning.",
            ),
            (
                "Order five boxes. Oh no, make that six boxes.",
                "Order six boxes.",
            ),
            (
                "The password expires in thirty days, sorry, sixty days.",
                "The password expires in sixty days.",
            ),
            (
                "Tell Anna that the party is on Saturday, no, Sunday, and bring snacks.",
                "Tell Anna that the party is on Sunday, and bring snacks.",
            ),
            (
                "the deadline is Friday no wait Monday",
                "the deadline is Monday",
            ),
            (
                "Send it to Tom on Monday, sorry, to Jerry.",
                "Send it to Jerry on Monday.",
            ),
            (
                "我哋六點喺樓下等，唔好意思，我意思係四點。",
                "我哋四點喺樓下等。",
            ),
            (
                "你send份report俾Tom，唔係，俾Jerry啊。",
                "你send份report俾Jerry啊。",
            ),
            (
                "聽日開會改咗去星期三，講錯，星期四下晝。",
                "聽日開會改咗去星期四下晝。",
            ),
            ("我要訂兩張飛，唔係唔係，三張飛。", "我要訂三張飛。"),
            ("個價錢係九十九蚊唔係唔係八十九蚊", "個價錢係八十九蚊"),
            (
                "我哋約咗Peter唔係係Paul喺中環食lunch",
                "我哋約咗Paul喺中環食lunch",
            ),
            ("把合同发给张经理，不对，发给李经理。", "把合同发给李经理。"),
            (
                "这个功能下周一上线，说错了，下周二上线。",
                "这个功能下周二上线。",
            ),
            (
                "会議は六時から、すみません、四時からです。",
                "会議は四時からです。",
            ),
            (
                "資料は月曜日に送ります、いや、火曜日に送ります。",
                "資料は火曜日に送ります。",
            ),
            (
                "資料は田中さんに送ってください違う佐藤さんに送ってください",
                "資料は佐藤さんに送ってください",
            ),
            (
                "Nos vemos a las seis, perdón, quiero decir a las cuatro.",
                "Nos vemos a las cuatro.",
            ),
            (
                "Envoie le fichier à Pierre, non, à Marie.",
                "Envoie le fichier à Marie.",
            ),
            (
                "Wir treffen uns um sechs, Entschuldigung, ich meine um vier.",
                "Wir treffen uns um vier.",
            ),
            // The onboarding exercise in each language, as a recognizer writes it.
            (
                "Let's have lunch at 1… oh no, let's do it at 2.",
                "Let's do it at 2.",
            ),
            (
                "Lass uns um 1 zu Mittag essen… ach nein, lieber um 2.",
                "Lass uns um 2 zu Mittag essen.",
            ),
            (
                "Comamos a la una… ah no, mejor a las dos.",
                "Comamos a las dos.",
            ),
            (
                "Déjeunons à treize heures… ah non, plutôt à quatorze heures.",
                "Déjeunons à quatorze heures.",
            ),
            (
                "1時にランチに行こう…いや、やっぱり2時にしよう。",
                "2時にランチに行こう。",
            ),
            (
                "我們一點去吃午飯吧……哦不對，改成兩點吧。",
                "我們兩點去吃午飯吧。",
            ),
            (
                "我们一点去吃午饭吧……哦不对，改成两点吧。",
                "我们两点去吃午饭吧。",
            ),
        ] {
            assert_eq!(fix(said), meant, "{said}");
        }
    }

    #[test]
    fn leaves_words_that_are_not_corrections() {
        for said in [
            "I mean it, this is the best pizza I've ever had.",
            "Sorry for the late reply, I was out at four.",
            "No, I don't think we should meet at six.",
            "The meeting is at three, not four.",
            "He said sorry to Tom and then to Jerry.",
            "What I mean is that the six o'clock slot is too early.",
            "The example in the guide is: let's meet at six, I mean at four.",
            "She wrote \"let's meet at six, I mean at four\" on the board.",
            "I'm sorry, I can't make it on Friday.",
            "Thanks for the file, sorry for the delay.",
            "I mean, we could go at four or at five.",
            "Choose red, no, blue, no, green: it's a game where you shout colours.",
            "Wait for me at six, I'll be there.",
            "我唔係好鍾意呢個設計，不過可以先用住。",
            "呢個唔係我嘅電話，係阿明嘅。",
            "这不是我的问题，是服务器的问题。",
            "我想要红色的衣服，不是蓝色的衣服。",
            "你係唔係三點到？",
            "不好意思，我明天来不了。",
            "いや、それはいい考えだと思います。",
            "No, no quiero ir a las seis.",
            "Te digo que nos vemos a las seis.",
            "Non, je ne veux pas partir à six heures.",
            "There's no one at the door at six, sorry.",
        ] {
            assert_eq!(fix(said), said);
        }
    }

    /// In the repository's polish cases, only the self-corrections change.
    #[test]
    fn changes_only_the_evaluation_cases_that_correct_themselves() {
        let root = std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("../../../evals/polish");
        let mut changed = Vec::new();
        for language in std::fs::read_dir(root).unwrap() {
            for file in std::fs::read_dir(language.unwrap().path()).unwrap() {
                let text = std::fs::read_to_string(file.unwrap().path()).unwrap();
                for line in text.lines().filter(|l| !l.trim().is_empty()) {
                    let case: serde_json::Value = serde_json::from_str(line).unwrap();
                    let input = case["input"].as_str().unwrap();
                    let corrects = case["tags"]
                        .as_array()
                        .unwrap()
                        .iter()
                        .any(|t| t == "self-correction");
                    if !corrects && fix(input) != input {
                        changed.push(format!("{}: {}", case["id"], fix(input)));
                    }
                }
            }
        }
        assert!(changed.is_empty(), "{changed:#?}");
    }

    /// Cues anywhere in any of the repository's sentences never break the text apart.
    #[test]
    fn survives_cues_in_every_position() {
        let root = std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("../../../evals/polish");
        for language in std::fs::read_dir(root).unwrap() {
            for file in std::fs::read_dir(language.unwrap().path()).unwrap() {
                let text = std::fs::read_to_string(file.unwrap().path()).unwrap();
                for line in text.lines().filter(|l| !l.trim().is_empty()) {
                    let case: serde_json::Value = serde_json::from_str(line).unwrap();
                    let input = case["input"].as_str().unwrap();
                    let cuts: Vec<usize> = input
                        .char_indices()
                        .map(|(i, _)| i)
                        .chain([input.len()])
                        .collect();
                    for cue in [
                        ", sorry, I mean ",
                        " no ",
                        "，唔係，",
                        "不对",
                        "、いや、",
                        ": ",
                    ] {
                        for &at in &cuts {
                            let said = format!("{}{cue}{}", &input[..at], &input[at..]);
                            let meant = fix(&said);
                            assert!(meant.len() <= said.len() + 4, "{said} -> {meant}");
                        }
                    }
                }
            }
        }
    }
}
