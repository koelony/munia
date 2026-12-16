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
//! not.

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

/// Latin words can touch other scripts on either side. Ignore fillers and
/// spoken digits which may legitimately disappear during cleanup.
fn latin_words(text: &str) -> impl Iterator<Item = &str> {
    text.split(|c| !super::scripts::latin(c)).filter(|word| {
        word.chars().nth(1).is_some()
            && !super::hesitations::is_latin_sound(word)
            && !matches!(
                *word,
                "err"
                    | "zero"
                    | "one"
                    | "two"
                    | "three"
                    | "four"
                    | "five"
                    | "six"
                    | "seven"
                    | "eight"
                    | "nine"
                    | "ten"
                    | "point"
            )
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
    let spoken = words(transcript);
    if spoken.len() < MIN_WORDS_TO_COMPARE {
        return false;
    }
    let written = words(output);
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
pub fn dictation_rejection(transcript: &str, output: &str, script: &str) -> Option<&'static str> {
    rejection(transcript, output).or_else(|| {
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
            assert!(dictation_rejection(a, b, "preserve").is_some());
            assert!(dictation_rejection(a, b, "traditional").is_none());
            assert!(dictation_rejection(a, b, "simplified").is_none());
        }
        assert!(dictation_rejection("明天見", "明天見。", "preserve").is_none());
        assert!(dictation_rejection("我哋現在走", "我哋而家走", "preserve").is_none());
        assert!(dictation_rejection("日本語の本", "日本語の本。", "preserve").is_none());
    }

    #[test]
    fn catches_translations_that_still_contain_han() {
        for (spoken, written) in [
            ("我哋聽日去食飯", "我們明天去吃飯"),
            ("他讀很多書", "佢讀很多書"),
            ("我知道你不想說話", "我知道你唔想說話"),
            ("他没有去过", "佢冇去过"),
            ("no 我哋仲未收到", "我哋仲未收到"),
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
