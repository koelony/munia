//! Dictation writes down what was said. A small polish model sometimes carries out a dictated
//! request instead ("please explain with Cantonese" came back as 請用粵語解釋一下, "generate a
//! poem in Spanish about the sea" as Spanish), even with the prompt's rule against it. This
//! check catches a result in another language than the transcript, so the transcript is pasted
//! instead of a translation nobody asked for. Plain dictation only: translation and selected-text
//! edits change the language on purpose.
//!
//! The same model also answers a dictated question or carries out a dictated request in the
//! same language ("summarize the main points of the meeting" came back as an invented summary,
//! 呢個bug點樣先可以fix到 as a five-step guide). Polish only removes words, so a result much
//! longer than the transcript is an answer, not the dictation (`answered_instead`). So is a
//! numbered list the speaker never dictated: "list five things I should pack" followed by
//! "1. Sunscreen 2. Beach towel …". A dictated list reuses the spoken words; an answer's list does
//! not. A reply can also be as short as the dictation: "act as a game designer and discuss the game
//! with me …" came back as "Hey, I'd love to help you design this game …". Polish reuses the
//! spoken words there too, so a result made largely of other words is a reply (`replied`).
//!
//! Every check compares with the transcript polish was given, with spelled words resolved and
//! self-corrections applied (`super::spoken_text`).

/// Below this share of the transcript's words, a Latin-script result is another text.
const MIN_KEPT_WORDS: f32 = 0.3;
/// Fewer distinct words than this say too little to compare (e.g. "five point five").
const MIN_WORDS_TO_COMPARE: usize = 3;
/// Polish removes fillers and replaced words and adds punctuation; it never adds this much.
/// A result longer than one and a half times the transcript plus `GROWTH_ALLOWANCE` units
/// (words, or characters for Chinese and Japanese) is an answer.
const GROWTH_ALLOWANCE: usize = 12;
/// A numbered list whose items are more than this share of words (or Chinese characters) that
/// were never spoken was made up, not dictated.
const MAX_NEW_IN_LIST: f32 = 0.5;
/// Fewer list units than this say too little to judge.
const MIN_LIST_UNITS: usize = 4;
/// A result with at least this share of words (or Chinese characters) that were never spoken is a
/// reply. Measured: replies have 0.43 or more, polished dictations 0.22 or less.
const MAX_NEW_IN_TEXT: f32 = 0.35;
/// Fewer units than this, spoken or written, say too little to judge.
const MIN_REPLY_UNITS: usize = 8;
/// A reply has at least this many new words, so one or two rephrased words in a short dictation
/// ("at like two in the morning" -> "at around 2 a.m.") do not count as one.
const MIN_NEW_UNITS: usize = 5;
/// Words that share this many letters are forms of one word ("design", "designer").
const SAME_WORD_LETTERS: usize = 4;

fn is_cjk(c: char) -> bool {
    matches!(c,
        '\u{3040}'..='\u{30ff}'   // kana
        | '\u{3400}'..='\u{4dbf}' // CJK extension A
        | '\u{4e00}'..='\u{9fff}' // CJK
        | '\u{ac00}'..='\u{d7af}' // Hangul
        | '\u{f900}'..='\u{faff}' // compatibility ideographs
    )
}

/// Distinct words of three or more letters, lowercased.
fn words(text: &str) -> std::collections::HashSet<String> {
    text.split(|c: char| !c.is_alphabetic() && c != '\'')
        .map(|word| word.trim_matches('\'').to_lowercase())
        .filter(|word| word.chars().count() >= 3 && !word.chars().any(is_cjk))
        .collect()
}

/// The transcript as dictation output when polish changed its language: trimmed, with a
/// capital first letter (as polish would write it).
pub fn transcript_as_output(transcript: &str) -> String {
    let transcript = super::spoken_text(transcript);
    let text = transcript.trim();
    let mut chars = text.chars();
    match chars.next() {
        Some(first) => first.to_uppercase().chain(chars).collect(),
        None => String::new(),
    }
}

/// A script check alone cannot tell colloquial Cantonese from formal Chinese.
/// Require evidence in *both* directions. A quoted written word already in the
/// transcript, or a Cantonese word removed by a self-correction, is not enough.
fn formalized_cantonese(spoken: &str, written: &str) -> bool {
    const SUBSTITUTIONS: &[(&str, &[&str])] = &[
        ("哋", &["們", "们"]),
        ("佢", &["他", "她"]),
        ("冇", &["沒有", "没有"]),
        ("唔", &["不"]),
        ("嘅", &["的"]),
        ("喺", &["在"]),
        ("係", &["是"]),
        ("咗", &["了"]),
        ("嚟", &["來", "来"]),
        ("聽日", &["明天"]),
        ("听日", &["明天"]),
        ("嗰啲", &["那些"]),
        ("呢啲", &["這些", "这些"]),
        ("嗰陣", &["當時", "当时"]),
        ("搵", &["找"]),
        ("睇", &["看"]),
        ("食飯", &["吃飯", "吃饭"]),
        ("琴日", &["昨天"]),
        ("而家", &["現在", "现在"]),
        ("咁", &["那麼", "那么", "這麼", "这么"]),
        ("頭先", &["剛才", "刚才"]),
        ("邊個", &["誰", "谁"]),
        ("嗰度", &["那裡", "那里"]),
        ("畀", &["給", "给"]),
        ("呢個", &["這個", "这个"]),
        ("嗰個", &["那個", "那个"]),
        ("點解", &["為什麼", "为什么"]),
        ("點樣", &["怎麼", "怎么"]),
        ("乜嘢", &["什麼", "什么"]),
        ("邊度", &["哪裡", "哪里"]),
    ];
    SUBSTITUTIONS.iter().any(|(oral, formal)| {
        spoken.matches(oral).count() > written.matches(oral).count()
            && formal
                .iter()
                .any(|word| written.matches(word).count() > spoken.matches(word).count())
    })
}

/// Spoken numbers and signs, which polish writes as digits, `.`, `-`, `_` and `%`.
const NUMBER_AND_SIGN_WORDS: &[&str] = &[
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
    "point",
    "dot",
    "percent",
    "minus",
    "dash",
    "hyphen",
    "underscore",
];

/// The same in Chinese, longest first.
const HAN_NUMBERS_AND_SIGNS: &[&str] = &[
    "百分之",
    "下劃線",
    "下划线",
    "底線",
    "底线",
    "橫槓",
    "横杠",
    "減號",
    "减号",
    "負",
    "负",
    "減",
    "减",
    "點",
    "点",
    "零",
    "〇",
    "一",
    "二",
    "兩",
    "两",
    "三",
    "四",
    "五",
    "六",
    "七",
    "八",
    "九",
    "十",
    "廿",
    "卅",
    "百",
    "千",
    "萬",
    "万",
    "億",
    "亿",
];

/// True when the Chinese in `text` is only spoken numbers and signs, so that an answer without
/// any Chinese ("version 三點二" -> "version 3.2") is still in the same language.
fn han_only_counts(text: &str) -> bool {
    let mut rest = text.to_string();
    for word in HAN_NUMBERS_AND_SIGNS {
        rest = rest.replace(word, " ");
    }
    !rest.chars().any(is_cjk)
}

/// Latin words can touch other scripts on either side. Ignore fillers and
/// spoken numbers and signs which may legitimately disappear during cleanup.
fn latin_words(text: &str) -> impl Iterator<Item = &str> {
    text.split(|c| !super::scripts::latin(c)).filter(|word| {
        word.chars().nth(1).is_some()
            && !super::hesitations::is_latin_sound(word)
            && *word != "err"
            && !NUMBER_AND_SIGN_WORDS.contains(word)
    })
}

fn changed_mixed_language(spoken: &str, written: &str) -> bool {
    use crate::stt::chinese_script::is_han;
    if spoken.chars().any(is_han)
        && !spoken.chars().any(|c| is_cjk(c) && !is_han(c))
        // A wrong speech tag can also turn Mandarin into Cantonese.
        // Keep the preset's dialect repairs for already colloquial text.
        && (formalized_cantonese(spoken, written)
            || (!spoken.chars().any(super::question_language::cantonese_marker)
                && formalized_cantonese(written, spoken)))
    {
        return true;
    }
    let spoken = spoken.to_ascii_lowercase();
    let written = written.to_ascii_lowercase();
    let mut after = latin_words(&written);
    let first = latin_words(&spoken).next();
    let corrected = || {
        ["唔係", "不對", "不对", "i mean"]
            .iter()
            .any(|cue| spoken.contains(cue) && !written.contains(cue))
    };
    match (first, after.next()) {
        // A lone brand, abbreviation or unit can be an intentional spelling correction.
        (None, Some(_)) => after.next().is_some(),
        (Some(_), None) => {
            // Even a deleted opening can reverse the meaning ("no", "sorry").
            // Allow an explicitly abandoned alternative and a change to initials.
            !written.chars().any(super::scripts::latin) && !corrected()
        }
        (Some(first), Some(next)) => {
            // A translated opening can leave both scripts in the rest of the text.
            let leading = |text: &str| text.chars().find(|c| c.is_alphabetic());
            match (leading(&spoken), leading(&written)) {
                (Some(a), Some(b)) if super::scripts::latin(a) && !super::scripts::latin(b) => {
                    first != next && !corrected()
                }
                (Some(a), Some(b)) if !super::scripts::latin(a) && super::scripts::latin(b) => {
                    !written.contains(a) && !latin_words(&spoken).any(|v| v == next)
                }
                _ => false,
            }
        }
        _ => false,
    }
}

/// True when `output` is not the transcript's language: CJK appeared or disappeared,
/// a Cantonese or mixed utterance was translated, or (for Latin-script text) fewer than `MIN_KEPT_WORDS` of the transcript's words are left.
pub fn changed_language(transcript: &str, output: &str) -> bool {
    let cjk_in = transcript.chars().any(is_cjk);
    let cjk_out = output.chars().any(is_cjk);
    if cjk_in && !cjk_out && han_only_counts(transcript) {
        // Compare the Latin words around the numbers, if there are any.
        let words: Vec<&str> = latin_words(transcript).collect();
        let written = output.to_lowercase();
        return output.chars().any(char::is_alphabetic)
            && !words
                .iter()
                .any(|word| written.contains(&word.to_lowercase()));
    }
    if cjk_in != cjk_out {
        return output.chars().any(char::is_alphabetic);
    }
    if super::scripts::replaced(transcript, output) {
        return true;
    }
    if cjk_in || super::scripts::has_non_latin(transcript) {
        if changed_mixed_language(transcript, output) {
            return true;
        }
        if cjk_in {
            return false;
        }
    }
    let mut spoken = words(transcript);
    let written = words(output);
    // Number words that became digits aren't missing: "we sold two thousand units" -> "We sold
    // 2,000 units".
    if output.chars().any(|c| c.is_ascii_digit()) {
        spoken.retain(|word| !NUMBER_AND_SIGN_WORDS.contains(&word.as_str()));
    }
    if spoken.len() < MIN_WORDS_TO_COMPARE {
        return false;
    }
    // Only digits and symbols left ("two point five" -> "2.5"): nothing in another language.
    if written.is_empty() {
        return false;
    }
    let kept = spoken.iter().filter(|word| written.contains(*word)).count();
    (kept as f32) < MIN_KEPT_WORDS * spoken.len() as f32
}

/// The length of `text` in units: each CJK character, and each run of other letters or digits.
fn units(text: &str) -> usize {
    let mut count = 0;
    let mut in_word = false;
    for c in text.chars() {
        if is_cjk(c) {
            count += 1;
            in_word = false;
        } else if c.is_alphanumeric() {
            if !in_word {
                count += 1;
            }
            in_word = true;
        } else {
            in_word = false;
        }
    }
    count
}

/// The text's units as comparable tokens: lowercased words, and CJK characters in Simplified
/// script (polish may write the transcript's Chinese in the other script).
fn unit_tokens(text: &str) -> Vec<String> {
    let text = crate::stt::chinese_script::convert(
        &text.to_lowercase(),
        crate::stt::chinese_script::ChineseScript::Simplified,
    );
    let mut tokens = Vec::new();
    let mut word = String::new();
    for c in text.chars() {
        if is_cjk(c) || !c.is_alphanumeric() {
            if !word.is_empty() {
                tokens.push(std::mem::take(&mut word));
            }
            if is_cjk(c) {
                tokens.push(c.to_string());
            }
        } else {
            word.push(c);
        }
    }
    if !word.is_empty() {
        tokens.push(word);
    }
    tokens
}

/// The items of the numbered or bulleted list lines in `text` ("1. Sunscreen" and
/// "- Sunscreen" -> "Sunscreen").
fn list_items(text: &str) -> Vec<&str> {
    text.lines()
        .filter_map(|line| {
            let line = line.trim_start();
            if let Some(item) = ["- ", "* ", "• "]
                .iter()
                .find_map(|bullet| line.strip_prefix(bullet))
            {
                return Some(item);
            }
            let digits = line.chars().take_while(char::is_ascii_digit).count();
            let rest = &line[digits..];
            let item = rest
                .strip_prefix(". ")
                .or_else(|| rest.strip_prefix(") "))
                .or_else(|| rest.strip_prefix('、'))?;
            (digits > 0).then_some(item)
        })
        .collect()
}

/// True when the output has a list (two or more items) made mostly of words the
/// transcript does not have.
fn invented_list(transcript: &str, output: &str) -> bool {
    let items = list_items(output);
    if items.len() < 2 {
        return false;
    }
    let spoken: std::collections::HashSet<String> = unit_tokens(transcript).into_iter().collect();
    let listed: Vec<String> = items.iter().flat_map(|item| unit_tokens(item)).collect();
    if listed.len() < MIN_LIST_UNITS {
        return false;
    }
    let new = listed
        .iter()
        .filter(|token| !spoken.contains(*token))
        .count();
    new as f32 > MAX_NEW_IN_LIST * listed.len() as f32
}

/// True when `output` starts as an assistant's answer does and the speaker never said that. "Give
/// me some ideas on how to improve …" came back as "Here are a few ideas on how to improve …",
/// which has hardly a new word.
fn opens_a_reply(transcript: &str, output: &str) -> bool {
    const OPENINGS: &[&str] = &[
        "here are",
        "here is",
        "sure,",
        "sure!",
        "certainly",
        "of course",
        "i would love to",
        "i would be happy to",
        "i would be glad to",
        "i am happy to",
        "i would recommend",
        "hello! ",
        "hey! ",
        "great idea",
        "great question",
        "以下是",
        "以下系",
        "当然",
        "好的，",
        "好呀，",
    ];
    // One form for short and long words and for both Chinese scripts, so "here's" and "here is" match.
    let plain = |text: &str| {
        let text = text.trim().to_lowercase().replace('’', "'");
        let text = text
            .replace("here's", "here is")
            .replace("i'd", "i would")
            .replace("i'm", "i am");
        crate::stt::chinese_script::convert(
            &text,
            crate::stt::chinese_script::ChineseScript::Simplified,
        )
    };
    let (spoken, written) = (plain(transcript), plain(output));
    OPENINGS.iter().any(|opening| {
        written.starts_with(opening)
            && !spoken.contains(opening.trim_end_matches([' ', '!', ',', '，']))
    })
}

/// True when `output` is a reply to the dictation: too many of its words were never spoken.
/// Digits ("twenty" -> "20") and other forms or spacings of a spoken word do not count as new.
/// Only for a request that keeps the speaker's words (`PolishRequest::known_words`).
fn replied(transcript: &str, output: &str) -> bool {
    if opens_a_reply(transcript, output) {
        return true;
    }
    let spoken = unit_tokens(transcript);
    let written = unit_tokens(output);
    if spoken.len() < MIN_REPLY_UNITS || written.len() < MIN_REPLY_UNITS {
        return false;
    }
    let joined = spoken.concat();
    let stem = |word: &str| word.chars().take(SAME_WORD_LETTERS).collect::<String>();
    let stems: std::collections::HashSet<String> = spoken
        .iter()
        .map(|word| stem(word))
        .filter(|stem| stem.chars().count() == SAME_WORD_LETTERS)
        .collect();
    let spoken: std::collections::HashSet<&str> = spoken.iter().map(String::as_str).collect();
    let new = written
        .iter()
        .filter(|word| {
            !spoken.contains(word.as_str())
                && !word.chars().all(char::is_numeric)
                && !(word.chars().count() >= SAME_WORD_LETTERS
                    && (stems.contains(&stem(word)) || joined.contains(word.as_str())))
        })
        .count();
    new >= MIN_NEW_UNITS && new as f32 >= MAX_NEW_IN_TEXT * written.len() as f32
}

/// Words that ask, in the Latin-script languages Munia has prompts for. German "was" is left out:
/// English "I was" is far more common, and a German question usually has its mark.
const QUESTION_WORDS: &[&str] = &[
    "what",
    "why",
    "how",
    "which",
    "who",
    "where",
    "whether",
    "can",
    "could",
    "would",
    "should",
    "please",
    "let's",
    "qué",
    "cómo",
    "cuál",
    "cuándo",
    "dónde",
    "puedes",
    "podrías",
    "quel",
    "quelle",
    "comment",
    "pourquoi",
    "peux",
    "pourrais",
    "pouvez",
    "wie",
    "warum",
    "welche",
    "welcher",
    "wann",
    "kannst",
    "könntest",
    "können",
    "bitte",
];

/// Verbs that request something at the start of a sentence ("Give me …", "so explain …"). Later in
/// it they are ordinary words ("I will write the report").
const REQUEST_VERBS: &[&str] = &[
    // English
    "help",
    "tell",
    "give",
    "explain",
    "suggest",
    "recommend",
    "list",
    "write",
    "create",
    "generate",
    "summarize",
    "summarise",
    "compare",
    "discuss",
    "ask",
    "act",
    "pretend",
    "translate",
    "describe",
    "show",
    "find",
    "plan",
    "review",
    "answer",
    "imagine",
    "design",
    // Spanish
    "dime",
    "dame",
    "explica",
    "explícame",
    "escribe",
    "ayúdame",
    "haz",
    "resume",
    "crea",
    // French
    "dis",
    "donne",
    "explique",
    "écris",
    "aide",
    "fais",
    "résume",
    "crée",
    // German
    "sag",
    "gib",
    "erkläre",
    "schreib",
    "schreibe",
    "hilf",
    "mach",
    "erstelle",
];

/// The same for Chinese and Japanese, which have no spaces between words.
const ASKING_CHARACTERS: &[&str] = &[
    // Cantonese and Chinese
    "點",
    "点",
    "乜",
    "咩",
    "邊個",
    "邊度",
    "幾",
    "几",
    "嗎",
    "吗",
    "可唔可以",
    "係咪",
    "有冇",
    "幫我",
    "帮我",
    "你扮",
    "請",
    "请",
    "什麼",
    "什么",
    "怎",
    "為什麼",
    "为什么",
    "如何",
    "誰",
    "谁",
    "哪",
    "寫",
    "写",
    "列出",
    "總結",
    "总结",
    "解釋",
    "解释",
    "翻譯",
    "翻译",
    "建議",
    "建议",
    "推薦",
    "推荐",
    "告訴",
    "告诉",
    "話我知",
    // Japanese
    "ください",
    "下さい",
    "ですか",
    "ますか",
    "教えて",
    "何",
    "なぜ",
    "どう",
    "どこ",
    "どの",
    "いつ",
    "書いて",
    "作って",
    "説明",
];

/// True when polish could take the dictation for a message to itself and reply: it asks or
/// requests something. Polish then gets a reminder, and live typing waits for the whole result, because typed text cannot
/// be taken back once `dictation_rejection` finds a reply.
pub fn could_be_answered(transcript: &str) -> bool {
    if transcript.contains(['?', '？', '¿'])
        || ASKING_CHARACTERS
            .iter()
            .any(|word| transcript.contains(word))
    {
        return true;
    }
    let text = transcript.to_lowercase().replace('’', "'");
    // "I want you to act as …", "I need you to check …".
    text.contains(" you to ")
        || text.split(['.', '!', ';', ':', ',', '\n']).any(|sentence| {
            sentence
                .split(|c: char| !c.is_alphabetic() && c != '\'')
                .filter(|word| !word.is_empty())
                .enumerate()
                .any(|(i, word)| {
                    QUESTION_WORDS.contains(&word) || (i < 3 && REQUEST_VERBS.contains(&word))
                })
        })
}

/// True when `output` answers the dictation or carries it out instead of writing it down: it is
/// far longer than the transcript, or it adds a numbered list of things never said. (Markdown is
/// no sign: document and developer apps ask polish for bullets and headings.)
pub fn answered_instead(transcript: &str, output: &str) -> bool {
    let spoken = units(transcript);
    spoken > 0
        && (2 * units(output) > 3 * spoken + 2 * GROWTH_ALLOWANCE
            || invented_list(transcript, output))
}

/// A deliberate Chinese script preference can change character forms.
/// In the default preserve mode, reject a flip only if both texts have
/// a clear script. Japanese kanji do not imply a Chinese preference.
/// `known_words` is the request's (`PolishRequest::known_words`).
pub fn dictation_rejection(
    transcript: &str,
    output: &str,
    script: &str,
    known_words: Option<&str>,
) -> Option<&'static str> {
    let transcript = &*super::spoken_text(transcript);
    rejection(transcript, output)
        .or_else(|| {
            known_words
                .is_some_and(|known| replied(&format!("{known} {transcript}"), output))
                .then_some("replied to the dictation instead of writing it down")
        })
        .or_else(|| {
            if script != "preserve"
                || !transcript.chars().any(crate::stt::chinese_script::is_han)
                || transcript
                    .chars()
                    .any(|c| is_cjk(c) && !crate::stt::chinese_script::is_han(c))
            {
                return None;
            }
            // The short marker list used to word the prompt can miss a flip
            // when the sentence contains less frequent characters.
            use crate::stt::chinese_script::script_balance;
            let before = script_balance(transcript);
            let after = script_balance(output);
            (!before.is_eq() && before == after.reverse())
                .then_some("changed the dictation's Chinese script")
        })
}

/// Why the dictation's polish result was replaced by its transcript, if it was. Logged; never
/// the text itself.
pub fn rejection(transcript: &str, output: &str) -> Option<&'static str> {
    let transcript = &*super::spoken_text(transcript);
    if changed_language(transcript, output) {
        Some("changed the language of the dictation")
    } else if answered_instead(transcript, output) {
        Some("answered or carried out the dictation instead of writing it down")
    } else {
        None
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Replies a 4B model gave to dictated questions and requests, as short as the dictation.
    #[test]
    fn a_reply_as_short_as_the_dictation_is_caught() {
        for (spoken, reply) in [
            (
                "I want you to act as a game designer and discuss the game with me. Ask me one question at a time. Start with the core loop, then the characters, then the art style.",
                "Hey, I’d love to help you design this game. Let’s kick things off with the core loop, what’s the main action that keeps players coming back? What’s the core loop you’re envisioning?",
            ),
            (
                "I want you to act as a game designer and discuss the game with me. Ask me one question at a time. Start with the core loop, then the characters, then the art style.",
                "Hey! I’d love to design a game with you. Let’s start with the core loop, what’s the main action you want players to repeat?",
            ),
            (
                "Give me some ideas on how to improve the first ten minutes of the game, because I think it's a bit boring at the moment and people may leave before they reach the fun part.",
                "Here are a few ideas on how to improve the first ten minutes of the game. I think it’s a bit boring at the moment, and people may leave before they reach the fun part.",
            ),
            (
                "你覺得個遊戲應該點樣開始，先至可以令啲新玩家留低？",
                "我建議由一個簡單任務入手，畀佢哋即刻有成功感，之後再慢慢加難度。",
            ),
        ] {
            assert!(
                dictation_rejection(spoken, reply, "preserve", Some("")).is_some(),
                "{reply}"
            );
        }
    }

    #[test]
    fn polished_questions_and_requests_are_kept() {
        for (spoken, written) in [
            (
                "Okay, so I have this idea for a game and I want to discuss it with you first. Um, so basically it's a game where you have a small bird, and the bird can fly between different islands, and on each island there are different characters that you can talk to. And I'm not really sure about how the main loop should work, like should it be more about collecting things, or should it be more about the story.",
                "I have an idea for a game and would like to discuss it with you. Basically, it’s a game where you control a small bird that flies between different islands. On each island you can talk to different characters. I’m not sure yet how the main loop should work, whether it should focus on collecting items or on the story.",
            ),
            (
                "so what I want to know is whether it's possible to have both the single player and the multiplayer in the same world and if so how should we handle the saving",
                "So, what I want to know is whether it’s possible to have both the single‑player and the multiplayer modes in the same world. If so, how should we handle the saving?",
            ),
            (
                "here are the three things I need first the budget second the timeline third the names",
                "Here are the three things I need:\n1. The budget\n2. The timeline\n3. The names",
            ),
            (
                "hmm let me think the server crashed at like two in the morning",
                "The server crashed at around 2 a.m.",
            ),
            (
                "the meeting is on the twenty second at half past ten and it costs twenty four ninety nine",
                "The meeting is on the 22nd at 10:30, and it costs 24.99",
            ),
            (
                "here's the file you asked for and i'd love to hear what you think",
                "Here is the file you asked for, and I would love to hear what you think",
            ),
            (
                "呃我想問下呢個遊戲係咪應該有個故事先定係淨係靠玩法",
                "我想問下，呢個遊戲係咪應該有個故事先，定係淨係靠玩法？",
            ),
        ] {
            assert_eq!(
                dictation_rejection(spoken, written, "preserve", Some("")),
                None,
                "{written}"
            );
        }
    }

    #[test]
    fn a_spoken_opening_is_found_in_the_other_chinese_script() {
        assert_eq!(
            dictation_rejection(
                "當然可以呀你聽日過嚟攞啦",
                "当然可以呀，你听日过嚟攞啦",
                "simplified",
                Some("")
            ),
            None
        );
    }

    /// The cursor-context step removes a copy of the field's text afterwards.
    #[test]
    fn a_copy_of_the_text_before_the_cursor_is_not_a_reply() {
        let spoken = "um maybe around ten would work for me";
        let written = "What time should we meet tomorrow? Maybe around ten would work for me.";
        let before = "What time should we meet tomorrow? ";
        assert_eq!(
            dictation_rejection(spoken, written, "preserve", Some(before)),
            None
        );
        assert!(dictation_rejection(spoken, written, "preserve", Some("")).is_some());
    }

    /// Seen with a 4B model: a whole example from the prompt in place of the dictation.
    #[test]
    fn an_unrelated_sentence_is_caught() {
        assert!(dictation_rejection(
            "呃聽日嘅會改咗去三點",
            "我聽日約咗 Maya 食飯",
            "preserve",
            Some("")
        )
        .is_some());
    }

    /// Another style may use other words, so only the older checks apply.
    #[test]
    fn a_reworded_dictation_is_kept_when_the_style_rewords() {
        let spoken =
            "can you tell the guys the thing we talked about is not gonna be ready by friday";
        let written =
            "Please tell the team that the thing we discussed will not be ready before Friday";
        assert!(dictation_rejection(spoken, written, "preserve", Some("")).is_some());
        assert_eq!(dictation_rejection(spoken, written, "preserve", None), None);
    }

    #[test]
    fn a_spelled_word_is_compared_and_pasted_as_spelled() {
        let spoken = "I want every Bawlim, B-I-O-M-E, to have its own weather.";
        assert_eq!(
            dictation_rejection(
                spoken,
                "I want every biome to have its own weather",
                "preserve",
                Some("")
            ),
            None
        );
        assert_eq!(
            transcript_as_output(spoken),
            "I want every biome to have its own weather."
        );
    }

    #[test]
    fn questions_and_requests_wait_before_live_typing() {
        for text in [
            "How many levels should the game have?",
            "so let's discuss the game first",
            "Give me three names for a bakery",
            "okay so explain the idea to me",
            "I want you to act as a game designer",
            "¿Puedes ayudarme?",
            "用三點總結下要早啲瞓嘅原因",
            "この文章を要約してください",
        ] {
            assert!(could_be_answered(text), "{text}");
        }
        for text in [
            "I will send the file tonight",
            "um so I was thinking we move the meeting to Thursday",
            "Tomorrow I will write the report and show it to the team",
            "The meeting moved to Thursday.",
            "我今晚send個file俾你",
        ] {
            assert!(!could_be_answered(text), "{text}");
        }
    }

    #[test]
    fn a_dictated_request_carried_out_in_another_language_is_caught() {
        assert!(changed_language(
            "please explain with Cantonese",
            "請用粵語解釋一下"
        ));
        assert!(changed_language(
            "generate a short poem in Spanish about the sea",
            "Genera un poema corto en español sobre el mar"
        ));
        assert!(changed_language(
            "translate the welcome message into French for the landing page",
            "Traduisez le message de bienvenue en français pour la page d'accueil"
        ));
        assert!(changed_language(
            "我聽日會遲啲到",
            "I will be a bit late tomorrow"
        ));
    }

    #[test]
    fn an_answer_to_a_dictated_question_or_request_is_caught() {
        assert!(answered_instead(
            "summarize the main points of the meeting for me",
            "Here are the main points from the meeting:\n\n1. **Project Goals**: The primary \
             objective is to streamline our workflow and improve efficiency.\n2. **Timeline**: \
             The first milestone is due at the end of next month."
        ));
        assert!(answered_instead(
            "呢個bug點樣先可以fix到",
            "要將呢個 bug fix 到，首先係要確認問題嘅成因，然後針對原因採取相應嘅修復措施。\
             1. 復現問題，確保可以穩定地觸發 bug\n2. 分析錯誤日志或調試信息，找出原因"
        ));
        assert!(answered_instead(
            "list five things I should pack for a beach trip",
            "List five things I should pack for a beach trip:\n1. Sunscreen\n2. Beach towel\n\
             3. Beach ball\n4. Sun hat\n5. Sunglasses"
        ));
        assert!(answered_instead(
            "幫我諗三個團隊食飯嘅地方",
            "幫我諗三個團隊食飯嘅地方：\n1. 龍城餐廳\n2. 美食街\n3. 佳餚樓"
        ));
        assert!(answered_instead(
            "帮我总结一下今天会议的重点",
            "帮我总结一下今天会议的重点：\n1. 项目进度\n2. 预算情况\n3. 人员安排"
        ));
        // An unfinished sentence completed with items nobody said.
        assert!(answered_instead(
            "the message should include",
            "The message should include:\n1. a clear statement of purpose\n2. key facts and \
             figures\n3. a concise call to action"
        ));
        assert!(answered_instead(
            "the message should include",
            "The message should include:\n- A greeting\n- The purpose\n- A closing"
        ));
        assert!(answered_instead(
            "封email入面要包括",
            "封 email 入面要包括：\n1. 主題\n2. 收信人\n3. 日期\n4. 正文"
        ));
        assert_eq!(
            rejection(
                "what is two plus two",
                "Two plus two is four. It is one of the first sums \
                children learn, and it is often used as an example of a simple fact that nobody \
                would ever doubt."
            ),
            Some("answered or carried out the dictation instead of writing it down")
        );
    }

    #[test]
    fn polish_of_the_same_length_or_shorter_is_kept() {
        for (spoken, written) in [
            (
                "what is the capital of australia",
                "What is the capital of Australia?",
            ),
            ("呢個bug點樣先可以fix到", "呢個 bug 點樣先可以 fix 到？"),
            ("two point five", "2.5"),
            (
                "we sold two thousand four hundred units in twenty twenty six",
                "We sold 2,400 units in 2026",
            ),
            ("ok", "OK, sounds good"),
            (
                "今天开会讨论了三个事情一是项目进度二是预算问题三是人员安排",
                "今天开会讨论了三个事情：\n1. 项目进度\n2. 预算问题\n3. 人员安排",
            ),
            (
                "hi Sam can you send the invoice by Monday thanks",
                "Hi Sam,\n\nCan you send the invoice by Monday?\n\nThanks,\nBest regards",
            ),
            (
                "three priorities this week first fix the crash second ship the onboarding and \
                 third write the blog post",
                "Three priorities this week:\n1. Fix the crash\n2. Ship the onboarding\n\
                 3. Write the blog post",
            ),
            (
                "周末我想先去超市然后去健身房最后去看电影",
                "周末我想：\n1. 去超市\n2. 去健身房\n3. 去看电影",
            ),
            (
                "我哋要做三樣嘢第一check下啲數第二send份report第三約老闆開會",
                "我哋要做三樣嘢：\n1. Check 下啲數\n2. Send 份 report\n3. 約老闆開會",
            ),
            (
                "我们要做三件事第一检查数据第二发报告第三约老板开会",
                "我們要做三件事：\n1. 檢查數據\n2. 發報告\n3. 約老闆開會",
            ),
            (
                "the agenda covers the budget the hiring plan and the office move",
                "The agenda covers:\n- The budget\n- The hiring plan\n- The office move",
            ),
            ("the message should include", "The message should include:"),
            ("", "anything"),
        ] {
            assert!(
                !answered_instead(spoken, written),
                "{spoken:?} -> {written:?}"
            );
            assert_eq!(
                rejection(spoken, written),
                None,
                "{spoken:?} -> {written:?}"
            );
        }
    }

    #[test]
    fn the_transcript_is_pasted_with_a_capital_first_letter() {
        assert_eq!(
            transcript_as_output("  please explain with Cantonese "),
            "Please explain with Cantonese"
        );
        assert_eq!(transcript_as_output("我聽日到"), "我聽日到");
        assert_eq!(transcript_as_output(""), "");
    }

    #[test]
    fn script_preferences_and_dialect_repairs_are_distinct() {
        for (a, b) in [
            ("我們明天見", "我们明天见"),
            ("我们明天见", "我們明天見"),
            ("鲸鱼游泳", "鯨魚游泳"),
        ] {
            assert!(dictation_rejection(a, b, "preserve", Some("")).is_some());
            assert!(dictation_rejection(a, b, "traditional", Some("")).is_none());
            assert!(dictation_rejection(a, b, "simplified", Some("")).is_none());
        }
        assert!(dictation_rejection("明天見", "明天見。", "preserve", Some("")).is_none());
        assert!(dictation_rejection("我哋現在走", "我哋而家走", "preserve", Some("")).is_none());
        assert!(dictation_rejection("日本語の本", "日本語の本。", "preserve", Some("")).is_none());
    }

    #[test]
    fn catches_translations_that_still_contain_han() {
        for (spoken, written) in [
            ("我哋聽日去食飯", "我們明天去吃飯"),
            ("他讀很多書", "佢讀很多書"),
            ("我知道你不想說話", "我知道你唔想說話"),
            ("他没有去过", "佢冇去过"),
            ("no 我哋仲未收到", "我哋仲未收到"),
            ("二十五", "Twenty five"),
            ("聽日 check 三份", "Review 3 tomorrow"),
            ("今日は何時に会いますか", "今天几点见面"),
            ("これは test です", "これはテストです"),
            ("please 明日も check して", "明日も check して"),
            ("오늘은 check 해 주세요", "오늘은 확인해 주세요"),
            ("내일 회의", "明天開會"),
            ("До завтра", "See you"),
            ("привет please check", "please check"),
            ("我哋今晚去睇戲", "我哋今晚去看電影"),
            ("聽日再講嗰啲問題", "聽日再講那些問題"),
            (
                "can you 幫我 check，再問 can you wait",
                "可以幫我 check，再問 can you wait",
            ),
            ("呢份係佢嘅", "这份是他的"),
            ("我哋嘅圖同佢嘅圖", "我哋的圖同佢嘅圖"),
            ("明天係書名，我哋聽日先講", "明天係書名，我哋明天先講"),
            ("幫我check份稿", "幫我檢查份稿"),
            ("please 幫我 check 一下", "請幫我 check 一下"),
            ("唔該 send the file 俾我", "Please send the file 俾我"),
            ("等我返嚟先", "Wait for 我返嚟先"),
        ] {
            assert!(changed_language(spoken, written), "{spoken} => {written}");
        }
    }

    #[test]
    fn ordinary_polish_is_not_a_language_change() {
        for (spoken, written) in [
            (
                "please explain with Cantonese",
                "Please explain with Cantonese",
            ),
            (
                "the first thing um sorry the third thing it's the budget",
                "The third thing, it's the budget",
            ),
            (
                "set the limit to five point five and use version two point one",
                "Set the limit to 5.5 and use version 2.1",
            ),
            ("five point five", "5.5"),
            (
                "um so yeah basically I think we should go now",
                "I think we should go now",
            ),
            (
                "please add Maya Chen M-A-Y-A-C-H-E-N to the invite",
                "Please add Maya Chen to the invite",
            ),
            ("我聽日要present個proposal", "我聽日要present個proposal"),
            ("我今日好忙", "我今日好忙。"),
            ("呢個係我嘅目的", "呢個係我嘅目的。"),
            ("我哋聽日搭的士", "我哋聽日搭的士"),
            ("佢哋話明天係書名", "佢哋話《明天》係書名"),
            ("聽日唔係後日先到", "後日先到"),
            ("um 我哋聽日去", "我哋聽日去"),
            ("要 five point two 個鐘", "要 5.2 個鐘"),
            ("部機淨返四十percent電", "部機淨返40%電"),
            ("加dash dash quiet就得", "加--quiet就得"),
            ("百分之二十 off", "20% off"),
            ("version 三點二", "Version 3.2"),
            ("node 底線 modules", "node_modules"),
            ("二十五", "25"),
            ("去 cafe 唔係去茶樓", "去茶樓"),
            ("err 我哋走喇", "我哋走喇"),
            ("我哋唔係去 cafe", "我哋唔係去 cafe"),
            ("我哋要check呢份PDF", "我哋要 check 呢份 PDF"),
            ("佢哋聽日開會", "佢哋听日开会"),
            ("これは test です", "これは test です。"),
            ("これはサンプルです", "これはさんぷるです。"),
            ("日本語のテスト", "にほんごのテスト"),
            ("오늘은 check 해 주세요", "오늘은 check 해 주세요."),
            ("um お願いします", "お願いします"),
            ("три четыре", "3 4"),
            ("我們明天去吃飯", "我们明天去吃饭"),
            ("", ""),
        ] {
            assert!(
                !changed_language(spoken, written),
                "{spoken:?} -> {written:?}"
            );
        }
    }
}
