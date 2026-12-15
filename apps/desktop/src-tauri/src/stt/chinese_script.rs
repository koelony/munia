//! Plan `qwen3-asr-support`: writes a transcript in the Chinese characters of the language the
//! language router picked for it. Qwen3-ASR, for example, writes Cantonese in Simplified
//! characters; a user whose language is Cantonese (Hong Kong) gets Hong Kong Traditional ones.
//!
//! OpenCC and yaocc share Hong Kong conversion by source character. OpenCC supplies the Taiwan and Simplified
//! conversions and the script detector.
//!
//! For Hong Kong input the ferrous script detector protects shared Traditional forms
//! while allowing isolated Simplified characters in a mixed transcript to convert.

use std::sync::OnceLock;

use ferrous_opencc::config::BuiltinConfig;
use ferrous_opencc::OpenCC;

/// The characters a Chinese language is written in.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ChineseScript {
    /// Hong Kong Traditional, for Cantonese (Hong Kong).
    HongKong,
    /// Taiwan Traditional.
    Taiwan,
    Simplified,
}

impl ChineseScript {
    /// The script of a language code from the user's language list, or `None` for a language
    /// that is not Chinese or does not fix a script (plain `zh`).
    pub fn for_language(code: &str) -> Option<Self> {
        let lower = code.trim().to_ascii_lowercase();
        let mut parts = lower.split(['-', '_']);
        let language = parts.next()?;
        let rest: Vec<&str> = parts.collect();
        let has = |tag: &str| rest.contains(&tag);
        match language {
            "yue" => Some(if has("hans") {
                Self::Simplified
            } else {
                Self::HongKong
            }),
            "zh" if has("hans") || has("cn") || has("sg") => Some(Self::Simplified),
            "zh" if has("hk") || has("mo") => Some(Self::HongKong),
            "zh" if has("tw") || has("hant") => Some(Self::Taiwan),
            _ => None,
        }
    }

    fn converter(self) -> &'static OpenCC {
        static HONG_KONG: OnceLock<OpenCC> = OnceLock::new();
        static TAIWAN: OnceLock<OpenCC> = OnceLock::new();
        static SIMPLIFIED: OnceLock<OpenCC> = OnceLock::new();
        let (cell, config) = match self {
            Self::HongKong => (&HONG_KONG, BuiltinConfig::S2hk),
            Self::Taiwan => (&TAIWAN, BuiltinConfig::S2tw),
            Self::Simplified => (&SIMPLIFIED, BuiltinConfig::T2s),
        };
        cell.get_or_init(|| OpenCC::from_config(config).expect("built-in OpenCC config loads"))
    }
}

/// Words in which 系 or 繫 really is 系 or 繫. Everywhere else, Cantonese means 係 ("is").
/// Character slices avoid rebuilding these fixed words for every 系/繫 in a transcript.
const KEEP_XI: &[&[char]] = &[
    &['系', '統'],
    &['系', '列'],
    &['系', '數'],
    &['體', '系'],
    &['派', '系'],
    &['科', '系'],
    &['學', '系'],
    &['聯', '繫'],
    &['維', '繫'],
    &['關', '係'],
    &['直', '系'],
    &['星', '系'],
    &['太', '陽', '系'],
];
/// These compounds retain 復, even before a reply object such as 你 or 返.
const KEEP_FU: &[&[char]] = &[
    &['恢', '復'],
    &['康', '復'],
    &['報', '復'],
    &['修', '復'],
    &['光', '復'],
    &['收', '復'],
    &['平', '復'],
    &['重', '復'],
    &['反', '復'],
    &['復', '原'],
    &['復', '康'],
];
/// 復 before these means 覆, "reply" (覆你, 覆返個email).
const REPLY_AFTER: &[char] = &['你', '佢', '我', '返', '個'];

/// `text` in the characters of `script`. Text without Chinese characters comes back as it is.
pub fn convert(text: &str, script: ChineseScript) -> String {
    if !text.chars().any(is_han) {
        return text.to_string();
    }
    match script {
        ChineseScript::HongKong => hong_kong(text),
        ChineseScript::Taiwan if mostly_traditional(text) => text.to_string(),
        _ => script.converter().convert(text),
    }
}

// Positive net raw-converter wins on the two tune halves. See docs/testing/yaocc-hk-eval.md.
const NEURAL_SOURCE: &str = "个仆余借克冲准几出卫厘发只台叹吃合启周咸哄哗喂回娴尽局岩峰巨布干床恒悦户扎折挨斗晒杯松注温游税签系群脱致范荡蒙表证说谷赞郁酸钟链阅面";

// STCharacters entries that include their own input as a Traditional candidate.
// In predominantly Traditional text these forms can be deliberate.
const SHARED_FORMS: &str = "㐹万丑丰了于云亘仆仇价仿伙余佛佣俊修借僵克党冬准凌几凶出划刮制千升卜占卷厂厘只台叶吁吃合吊同后向周咨咸咽哄唇喂噪回困夫夸奸姜娘它家尸局岩岳巨布帘席干幸广庵弦彩征御志念恤愈愿戚才扎托扣折抵拐挂挨挽据搜斗旋昆暗曲朱朴杆杠杯杰松板极柜栗核梁欲沈沾泛注涂涌淀游漓熏玩璇症皂矩确私秋种筑系胄背胜胡腊腌膻致舍芸苔苹范荐蒙蔑虫蚝蜡蝎表谷跖辟适郁酸采里雕面";

fn hong_kong(text: &str) -> String {
    static HK: OnceLock<yaocc::Converter<'static>> = OnceLock::new();
    let opencc = ChineseScript::HongKong.converter().convert(text);
    let simplified = ChineseScript::Simplified.converter().convert(text);
    let neural = HK.get_or_init(yaocc::Converter::bundled).s2hk(text);
    merge_hk(text, &opencc, &simplified, &neural)
}

fn merge_hk(text: &str, opencc: &str, simplified: &str, neural: &str) -> String {
    let source: Vec<_> = text.chars().collect();
    let open: Vec<_> = opencc.chars().collect();
    let simple: Vec<_> = simplified.chars().collect();
    let nn: Vec<_> = neural.chars().collect();
    if [open.len(), simple.len(), nn.len()]
        .iter()
        .any(|&n| n != source.len())
    {
        return opencc.to_owned();
    }
    let changes = |other: &[char]| source.iter().zip(other).filter(|(a, b)| a != b).count();
    let traditional = changes(&simple);
    let preserve_shared = traditional > changes(&open);
    let mut result = String::with_capacity(opencc.len());
    for (i, &c) in source.iter().enumerate() {
        let converted = if c == '系' {
            if in_word(&open, i, KEEP_XI) {
                open[i]
            } else if preserve_shared {
                '係'
            } else {
                nn[i]
            }
        } else if c == '繫' && preserve_shared && !in_word(&source, i, KEEP_XI) {
            '係'
        } else if c == '係'
            || c == '坐'
            || c == '綫'
            || simple[i] != c
            || (traditional > 0 && "裏裡綫線衞衛啓啟着著爲為峯峰揾搵麪麵絃弦".contains(c))
            || (preserve_shared && (SHARED_FORMS.contains(c) || c == '晒'))
        {
            c
        } else {
            let chosen = if NEURAL_SOURCE.contains(c) {
                nn[i]
            } else {
                open[i]
            };
            hk_style(c, chosen, &open, i)
        };
        result.push(converted);
    }
    reply_fixes(&result)
}

fn after_word(chars: &[char], end: usize, words: &[&str]) -> bool {
    words.iter().any(|word| {
        let mut before = chars[..end].iter().rev();
        word.chars().rev().all(|c| before.next() == Some(&c))
    })
}

fn hk_style(source: char, chosen: char, open: &[char], i: usize) -> char {
    let prev = i.checked_sub(1).map(|p| open[p]);
    let next = open.get(i + 1).copied();
    match (source, prev, next) {
        ('涌', _, _) if after_word(open, i, &["鰂魚", "馬頭", "葉子", "葵", "東", "深"]) => {
            '涌'
        }
        ('吓', Some('睇' | '試' | '問' | '諗' | '等' | '聽'), _) => '吓',
        ('晒', Some('用' | '食' | '做'), _) => '晒',
        ('面', Some('食'), _) => '麵',
        ('台', _, Some('布' | '底')) => '檯',
        ('台', Some('搭'), Some('唱')) => '臺',
        ('签', Some('竹' | '抽' | '求'), _) => '籤',
        ('签', _, Some('好' | '收' | '約' | '署' | '名' | '字')) => '簽',
        ('复', Some('重'), _) => '複',
        ('复', Some('反' | '回' | '答'), _) | ('复', _, Some('診')) => '覆',
        ('苏', Some('復'), _) | ('苏', _, Some('醒')) => '甦',
        ('台', _, Some('北')) | ('台', Some('月'), _) => '台',
        ('尽', _, Some('量' | '管')) => '儘',
        ('折', _, Some('衫' | '凳')) => '摺',
        ('坛', Some('酒'), _) | ('坛', _, Some('酒')) => '罈',
        ('恶', _, Some('心')) => '噁',
        ('志', Some('標'), _) => '誌',
        ('着', _, Some('衫' | '緊' | '鞋')) | ('着', Some('瞓'), _) => '着',
        ('线', _, _)
            if after_word(
                open,
                i,
                &[
                    "東鐵",
                    "屯馬",
                    "觀塘",
                    "港島",
                    "荃灣",
                    "將軍澳",
                    "南港島",
                    "東涌",
                    "東湧",
                    "迪士尼",
                    "機場快",
                ],
            ) =>
        {
            '綫'
        }
        _ => match chosen {
            '枱' => '檯',
            '裡' => '裏',
            '衛' => '衞',
            '綫' => '線',
            '爲' => '為',
            '啓' => '啟',
            '峯' => '峰',
            '揾' => '搵',
            '麪' => '麵',
            '絃' => '弦',
            _ => chosen,
        },
    }
}

fn in_word(chars: &[char], index: usize, words: &[&[char]]) -> bool {
    words.iter().any(|word| {
        word.iter().enumerate().any(|(offset, &c)| {
            c == chars[index]
                && index
                    .checked_sub(offset)
                    .is_some_and(|start| chars[start..].starts_with(word))
        })
    })
}

fn reply_fixes(text: &str) -> String {
    let chars: Vec<_> = text.chars().collect();
    chars
        .iter()
        .enumerate()
        .map(|(i, &c)| {
            if c == '復'
                && chars
                    .get(i + 1)
                    .is_some_and(|next| REPLY_AFTER.contains(next))
                && !in_word(&chars, i, KEEP_FU)
            {
                '覆'
            } else {
                c
            }
        })
        .collect()
}

/// True when more characters of `text` are Traditional-only (changed by OpenCC's Traditional to
/// Simplified) than Simplified-only (changed by its Simplified to Hong Kong Traditional).
fn mostly_traditional(text: &str) -> bool {
    script_balance(text).is_gt()
}

/// Compare script-specific forms across the full OpenCC vocabulary. A tie
/// includes text made up entirely of characters shared by both scripts.
pub(crate) fn script_balance(text: &str) -> std::cmp::Ordering {
    let changed = |converted: String| {
        text.chars()
            .zip(converted.chars())
            .filter(|(a, b)| a != b)
            .count()
    };
    let traditional = changed(ChineseScript::Simplified.converter().convert(text));
    let simplified = changed(ChineseScript::HongKong.converter().convert(text));
    traditional.cmp(&simplified)
}

pub(crate) fn is_han(c: char) -> bool {
    matches!(c as u32, 0x3400..=0x4DBF | 0x4E00..=0x9FFF | 0xF900..=0xFAFF | 0x20000..=0x2FA1F)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn languages_map_to_their_scripts() {
        assert_eq!(
            ChineseScript::for_language("zh-Hant-HK"),
            Some(ChineseScript::HongKong)
        );
        assert_eq!(
            ChineseScript::for_language("yue-Hant-HK"),
            Some(ChineseScript::HongKong)
        );
        assert_eq!(
            ChineseScript::for_language("yue"),
            Some(ChineseScript::HongKong)
        );
        assert_eq!(
            ChineseScript::for_language("zh-Hant-TW"),
            Some(ChineseScript::Taiwan)
        );
        assert_eq!(
            ChineseScript::for_language("zh-Hant"),
            Some(ChineseScript::Taiwan)
        );
        assert_eq!(
            ChineseScript::for_language("zh-Hans"),
            Some(ChineseScript::Simplified)
        );
        assert_eq!(
            ChineseScript::for_language("zh-CN"),
            Some(ChineseScript::Simplified)
        );
        assert_eq!(ChineseScript::for_language("zh"), None);
        assert_eq!(ChineseScript::for_language("en"), None);
        assert_eq!(ChineseScript::for_language("ja"), None);
    }

    #[test]
    fn qwen3_asr_cantonese_becomes_hong_kong_cantonese() {
        assert_eq!(
            convert(
                "我一直都keep住试紧广东话，但出嚟嘅效果好似唔系咁好咯。",
                ChineseScript::HongKong
            ),
            "我一直都keep住試緊廣東話，但出嚟嘅效果好似唔係咁好咯。"
        );
        assert_eq!(
            convert(
                "我仲未睇到你send嚟嘅file，等阵再复你。",
                ChineseScript::HongKong
            ),
            "我仲未睇到你send嚟嘅file，等陣再覆你。"
        );
        assert_eq!(
            convert("佢成日都迟到，真系好烦。", ChineseScript::HongKong),
            "佢成日都遲到，真係好煩。"
        );
    }

    #[test]
    fn traditional_transcripts_keep_their_characters() {
        // Plan `hk-cantonese-asr`: Qwen3-ASR-1.7B-HK-Cantonese writes Hong Kong Traditional.
        assert_eq!(
            convert("我哋聽日喺鰂魚涌同葉子涌開會", ChineseScript::HongKong),
            "我哋聽日喺鰂魚涌同葉子涌開會"
        );
        assert_eq!(
            convert(
                "他剛才說，這份報告明天才可以給我們。",
                ChineseScript::HongKong
            ),
            "他剛才說，這份報告明天才可以給我們。"
        );
        assert_eq!(
            convert(
                "佢剛才說，這份報告明天才可以給我們。",
                ChineseScript::Taiwan
            ),
            "佢剛才說，這份報告明天才可以給我們。"
        );
        // Mostly Simplified: converted as before, the Traditional part included.
        assert_eq!(
            convert(
                "明天下午三点我们在会议室开会，請大家準時參加。",
                ChineseScript::HongKong
            ),
            "明天下午三點我們在會議室開會，請大家準時參加。"
        );
        // To Simplified, Traditional text is converted as before.
        assert_eq!(
            convert(
                "我們把向量數據從Pinecone搬到了Qdrant",
                ChineseScript::Simplified
            ),
            "我们把向量数据从Pinecone搬到了Qdrant"
        );
    }

    #[test]
    fn real_xi_words_keep_their_character() {
        assert_eq!(
            convert("呢个系统同佢哋嘅关系系咁嘅", ChineseScript::HongKong),
            "呢個系統同佢哋嘅關係係咁嘅"
        );
        assert_eq!(convert("恢复系列", ChineseScript::HongKong), "恢復系列");
    }

    #[test]
    fn protected_words_keep_their_characters_next_to_mixed_text() {
        assert_eq!(
            convert("🙂系：系統、系列、系數、體系、派系、科系、學系、聯繫、維繫、關係、直系、星系、太陽系。復你個email，系🙂", ChineseScript::HongKong),
            "🙂係：系統、系列、系數、體系、派系、科系、學系、聯繫、維繫、關係、直系、星系、太陽系。覆你個email，係🙂"
        );
    }

    #[test]
    fn taiwan_and_simplified_have_no_cantonese_fixes() {
        assert_eq!(
            convert("我们明天开会", ChineseScript::Taiwan),
            "我們明天開會"
        );
        assert_eq!(
            convert("我們明天開會，聽日見", ChineseScript::Simplified),
            "我们明天开会，听日见"
        );
        assert_eq!(convert("这是系统", ChineseScript::Taiwan), "這是系統");
    }

    #[test]
    fn hk_conversion_regressions() {
        for (input, expected) in [
            ("冲唔冲凉", "沖唔沖涼"),
            ("干唔干净", "乾唔乾淨"),
            ("做晒功课", "做晒功課"),
            ("好钟意", "好鍾意"),
            ("食面", "食麵"),
            ("牛仔裤好松", "牛仔褲好鬆"),
            ("鰂鱼涌同马头涌", "鰂魚涌同馬頭涌"),
            ("恢复返正常", "恢復返正常"),
            ("恢復返正常", "恢復返正常"),
            ("佢康復返好快", "佢康復返好快"),
            ("我要報復你", "我要報復你"),
            ("复返个email", "覆返個email"),
            ("记得复返个email", "記得覆返個email"),
            ("复佢未", "覆佢未"),
            ("等陣再復你", "等陣再覆你"),
            ("“食面”‘好钟意’", "“食麵”‘好鍾意’"),
            ("呢個系統同佢哋嘅關係系咁嘅", "呢個系統同佢哋嘅關係係咁嘅"),
            ("請聯繫鰂魚涌同葉子涌", "請聯繫鰂魚涌同葉子涌"),
        ] {
            assert_eq!(convert(input, ChineseScript::HongKong), expected, "{input}");
        }
    }

    #[test]
    fn script_detection_preserves_traditional_input_and_converts_ties() {
        assert!(mostly_traditional("鰂魚涌同葉子涌"));
        assert!(mostly_traditional("呢個系統同佢哋嘅關係系咁嘅"));
        assert!(!mostly_traditional("鰂鱼涌同马头涌"));
        assert!(!mostly_traditional("食面"));
    }

    #[test]
    fn mixed_script_converts_isolated_simplified_characters() {
        assert_eq!(convert("車门", ChineseScript::HongKong), "車門");
        assert_eq!(convert("车门開", ChineseScript::HongKong), "車門開");
        assert_eq!(convert("車門开", ChineseScript::HongKong), "車門開");
    }

    #[test]
    fn traditional_hong_kong_names_retain_their_spelling() {
        for name in [
            "鰂魚涌",
            "葵涌",
            "將軍澳",
            "荃灣",
            "屯門",
            "西營盤",
            "旺角",
            "尖沙咀",
            "鯉魚門",
            "余文樂",
            "八達通",
            "港鐵",
            "國泰航空",
        ] {
            assert_eq!(convert(name, ChineseScript::HongKong), name);
        }
    }

    #[test]
    fn hk_alignment_falls_back_to_the_whole_opencc_result() {
        assert_eq!(merge_hk("晒🙂", "曬🙂", "晒🙂", "晒"), "曬🙂");
        assert_eq!(merge_hk("晒🙂", "曬", "晒🙂", "晒🙂"), "曬");
        assert_eq!(merge_hk("晒🙂", "曬🙂", "", "晒🙂"), "曬🙂");
    }

    #[test]
    fn hybrid_protects_lexicon_phrases_and_explicit_spellings() {
        for (input, expected) in [
            ("坐国泰返香港", "坐國泰返香港"),
            ("古人有云", "古人有云"),
            ("联系同维系", "聯繫同維繫"),
            ("合约签好", "合約簽好"),
            ("我係想坐车", "我係想坐車"),
            ("啓動東鐵綫", "啓動東鐵綫"),
            ("衛生署爲咗開門", "衛生署爲咗開門"),
            ("卫生署启动东铁线", "衞生署啟動東鐵綫"),
            ("去揾工", "去搵工"),
            ("头绪涌上嚟", "頭緒湧上嚟"),
        ] {
            assert_eq!(convert(input, ChineseScript::HongKong), expected, "{input}");
        }
    }

    #[test]
    fn curated_conversion_contracts() {
        let cases = include_str!("../../tests/fixtures/hk_script_cases.tsv");
        for row in cases.lines().skip(1) {
            let fields: Vec<_> = row.split('\t').collect();
            let [id, _, script, input, expected, status, _, repeats] = fields.as_slice() else {
                panic!("invalid fixture row {row}");
            };
            let script = match *script {
                "hk" => ChineseScript::HongKong,
                "taiwan" => ChineseScript::Taiwan,
                "simplified" => ChineseScript::Simplified,
                _ => panic!("invalid script for {id}"),
            };
            let repeats: usize = repeats.parse().unwrap();
            let input = serde_json::from_str::<String>(input)
                .unwrap()
                .repeat(repeats);
            let expected = serde_json::from_str::<String>(expected)
                .unwrap()
                .repeat(repeats);
            let actual = convert(&input, script);
            match *status {
                "scored" => assert_eq!(actual, expected, "{id}"),
                "known-limit" => {
                    assert_eq!(actual.chars().count(), expected.chars().count(), "{id}")
                }
                _ => panic!("invalid status for {id}"),
            }
        }
    }

    #[test]
    fn text_without_chinese_is_unchanged() {
        assert_eq!(
            convert("Hello there.", ChineseScript::HongKong),
            "Hello there."
        );
        assert_eq!(convert("", ChineseScript::Simplified), "");
    }
}
