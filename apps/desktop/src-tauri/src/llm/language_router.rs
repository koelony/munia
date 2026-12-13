//! Plan `language-prompt-library`: the user's chosen languages as the prompt sees them
//! (effective instructions and recognition data), and the polish router that picks at most one
//! of them for a dictation. Plan `languages-in-general`: the router picks from Your languages
//! (Settings → General), never from the Translate languages, whatever the AI service.
//!
//! A language without a preset still has speech codes, from its written code
//! (`default_detect_codes`), so every listed language can be recognised.
//!
//! Router steps, over the languages that are on and apply to polish, in list order:
//! 1. hints: the language with the most of its hints (preset + user) found in the transcript;
//! 2. else the first language whose speech codes include the detected language and that does
//!    not require a hint;
//! 3. else none: plain polish.

use crate::llm::language_library::{self, store::LibraryStore};
use crate::storage::AppConfig;

/// Where a language's instructions come from.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum InstructionsSource {
    /// The built-in default in `llm::prompt`.
    Builtin,
    /// A downloaded library preset, as rendered.
    Preset { id: String, version: i64 },
    /// The user's own text (maybe based on a preset).
    Edited,
}

/// One chosen language, resolved.
#[derive(Debug, Clone, PartialEq)]
pub struct LanguageProfile {
    pub code: String,
    /// Off: plain translation and no polish notes.
    pub enabled: bool,
    /// The effective instructions: the user's text, the rendered preset, or the built-in default.
    pub instructions: String,
    pub source: InstructionsSource,
    /// Speech codes from the preset, or, without one, from the written code
    /// (`default_detect_codes`).
    pub detect_codes: Vec<String>,
    /// The preset's hints, then the user's own.
    pub hints: Vec<String>,
    pub require_hint: bool,
    /// Takes part in polish routing (a preset meant only for translation does not, unless the
    /// user edited its text).
    pub polish: bool,
}

impl LanguageProfile {
    /// Plan `warm-builtin-ai`: whether [`route`] can ever pick this language. It must be on,
    /// take part in polish and have something to be recognised by: its preset's speech codes or
    /// hints. A language without a preset or hints is never picked; its dictations get plain
    /// polish.
    pub fn recognisable(&self) -> bool {
        self.enabled && self.polish && (!self.detect_codes.is_empty() || !self.hints.is_empty())
    }
}

/// Resolves Your languages (plan `languages-in-general`) in list order. The Translate languages
/// are not among them unless the user also speaks them. `store` is where downloaded presets
/// live; a missing or damaged preset falls back to the built-in default (and is logged).
pub fn language_profiles(config: &AppConfig, store: Option<&LibraryStore>) -> Vec<LanguageProfile> {
    config
        .your_languages
        .iter()
        .flatten()
        .map(|code| language_profile(config, store, code))
        .collect()
}

/// Resolves one language code (chosen or not).
pub fn language_profile(
    config: &AppConfig,
    store: Option<&LibraryStore>,
    code: &str,
) -> LanguageProfile {
    let settings = config
        .translation
        .language(code)
        .cloned()
        .unwrap_or_default();
    let preset = settings.library_preset.as_ref().and_then(|reference| {
        let store = store?;
        match store.load_preset(&reference.id, &reference.sha256) {
            Ok(preset) => Some(preset),
            Err(error) => {
                tracing::warn!(
                    "Language {code}: preset {} v{} is not usable ({error:?}); using the \
                     built-in instructions",
                    reference.id,
                    reference.version
                );
                None
            }
        }
    });
    let (instructions, source) = match (&settings.instructions, &preset) {
        (Some(text), _) => (text.clone(), InstructionsSource::Edited),
        (None, Some(preset)) => (
            language_library::render_for_code(preset, code),
            InstructionsSource::Preset {
                id: preset.id.clone(),
                version: preset.version,
            },
        ),
        (None, None) => (
            crate::llm::prompt::default_translation_instructions(code),
            InstructionsSource::Builtin,
        ),
    };
    let mut hints = preset
        .as_ref()
        .map(|preset| preset.hints.clone())
        .unwrap_or_default();
    for hint in &settings.user_hints {
        if !hints.contains(hint) {
            hints.push(hint.clone());
        }
    }
    LanguageProfile {
        code: code.to_string(),
        enabled: settings.enabled,
        instructions,
        source,
        detect_codes: preset
            .as_ref()
            .map(|preset| preset.detect_codes.clone())
            .unwrap_or_else(|| default_detect_codes(code)),
        hints,
        // Without a preset the code's own speech codes need no hint (Cantonese is `yue` only).
        require_hint: preset.as_ref().is_some_and(|preset| preset.require_hint),
        polish: preset
            .as_ref()
            .is_none_or(|preset| preset.applies_to_polish() || settings.instructions.is_some()),
    }
}

/// Plan `languages-in-general`: the speech codes of a language without a preset, from its
/// written code. Cantonese (Hong Kong) is `yue` only, so a Mandarin dictation (`zh`) is never
/// taken for it; the other Chinese codes are `zh`; any other language is its primary subtag
/// (`en`, `ja`, `pt-BR` → `pt`) when `language-codes.json` knows it.
pub fn default_detect_codes(code: &str) -> Vec<String> {
    let parts: Vec<String> = code
        .trim()
        .split(['-', '_'])
        .map(str::to_ascii_lowercase)
        .collect();
    let primary = parts.first().map(String::as_str).unwrap_or_default();
    let hong_kong = parts.iter().any(|part| part == "hk" || part == "mo");
    let speech = match primary {
        "yue" => "yue",
        "zh" if hong_kong => "yue",
        "zh" => "zh",
        other if language_library::is_known_language(other) => other,
        _ => return Vec::new(),
    };
    vec![speech.to_string()]
}

impl LanguageProfile {
    /// The HK recognizer can tag an entirely English transcript as Cantonese.
    /// Do not tell polish that Latin text is Cantonese, or show it translation
    /// examples. No need to guess which Latin-script language the speaker used.
    /// Explicit edits and user hints still win. Ask and Translate use their own paths.
    pub fn dictation_notes(&self, transcript: &str) -> Option<&str> {
        use crate::stt::chinese_script::{is_han, ChineseScript};
        if self.source != InstructionsSource::Edited
            && ChineseScript::for_language(&self.code) == Some(ChineseScript::HongKong)
            && transcript.chars().any(|c| c.is_ascii_alphabetic())
            && !transcript.chars().any(is_han)
            && count_hints(&self.hints, transcript) == 0
        {
            return None;
        }
        self.writing_notes()
    }

    /// Plan `languages-in-general`: the text polish and Ask get for this language: its
    /// instructions, except the generic built-in text of a language without a preset or an
    /// edit, which says how to translate into it, not how to write it. The Chinese built-in
    /// texts describe the writing, so they count.
    pub fn writing_notes(&self) -> Option<&str> {
        let generic = self.source == InstructionsSource::Builtin
            && self.instructions == crate::llm::prompt::plain_translation_instructions(&self.code);
        (!generic && !self.instructions.trim().is_empty()).then_some(self.instructions.as_str())
    }
}

/// The router's decision for one dictation.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Route {
    /// `index` into the profiles; `found` distinct hints matched.
    Hint { index: usize, found: usize },
    /// `index` into the profiles, picked by the detected speech code.
    Detected { index: usize, code: String },
    /// No language: the detected code belongs to a language that requires a hint.
    NeedsHint { detected: String, language: String },
    /// No language: the detected code is not one of the languages.
    NotChosen { detected: String },
    /// No language: nothing was detected and no hint matched.
    Nothing,
}

impl Route {
    /// The chosen profile index, if any.
    pub fn index(&self) -> Option<usize> {
        match self {
            Route::Hint { index, .. } | Route::Detected { index, .. } => Some(*index),
            _ => None,
        }
    }

    /// The log line: codes, names and counts only, never text.
    pub fn describe(&self, profiles: &[LanguageProfile]) -> String {
        let code = |index: &usize| {
            profiles
                .get(*index)
                .map(|profile| profile.code.as_str())
                .unwrap_or("?")
        };
        match self {
            Route::Hint { index, found } => format!("{} (hint, {found} found)", code(index)),
            Route::Detected {
                index,
                code: detected,
            } => {
                format!("{} (detected {detected})", code(index))
            }
            Route::NeedsHint { detected, language } => {
                format!("none (detected {detected}; {language} needs a hint)")
            }
            Route::NotChosen { detected } => {
                format!("none (detected {detected}; not one of the languages)")
            }
            Route::Nothing => "none (no language detected, no hint)".to_string(),
        }
    }
}

/// Picks the language of `transcript` among `profiles` (see the module docs). `detected` is the
/// speech code the recognizer reported, if any.
pub fn route(profiles: &[LanguageProfile], transcript: &str, detected: Option<&str>) -> Route {
    let candidates: Vec<(usize, &LanguageProfile)> = profiles
        .iter()
        .enumerate()
        .filter(|(_, profile)| profile.enabled && profile.polish)
        .collect();

    let mut best: Option<(usize, usize)> = None;
    for (index, profile) in &candidates {
        let found = count_hints(&profile.hints, transcript);
        if found > 0 && best.is_none_or(|(_, most)| found > most) {
            best = Some((*index, found));
        }
    }
    if let Some((index, found)) = best {
        return Route::Hint { index, found };
    }

    let Some(detected) = detected.map(str::trim).filter(|code| !code.is_empty()) else {
        return Route::Nothing;
    };
    let hears = |profile: &LanguageProfile| profile.detect_codes.iter().any(|c| c == detected);
    // A hint is needed only for a code shared by several written forms: `zh` is Mandarin or
    // Cantonese, but `yue` (Qwen3-ASR, ElevenLabs) is only Cantonese.
    let needs_hint = |profile: &LanguageProfile| profile.require_hint && is_macrolanguage(detected);
    if let Some((index, _)) = candidates
        .iter()
        .find(|(_, profile)| hears(profile) && !needs_hint(profile))
    {
        return Route::Detected {
            index: *index,
            code: detected.to_string(),
        };
    }
    match candidates.iter().find(|(_, profile)| hears(profile)) {
        Some((_, profile)) => Route::NeedsHint {
            detected: detected.to_string(),
            language: profile.code.clone(),
        },
        None => Route::NotChosen {
            detected: detected.to_string(),
        },
    }
}

/// Speech codes that cover several languages or written forms (ISO 639 macrolanguages whose
/// members Munia tells apart): whisper reports `zh` for Mandarin and for Cantonese.
const MACROLANGUAGES: &[&str] = &["zh"];

fn is_macrolanguage(code: &str) -> bool {
    MACROLANGUAGES.contains(&code)
}

/// Distinct hints found in `transcript`. Chinese hints also match the transcript in
/// Traditional characters: Qwen3-ASR writes Cantonese in Simplified (听日), while the preset's
/// hints are Traditional (聽日).
pub fn count_hints(hints: &[String], transcript: &str) -> usize {
    use crate::stt::chinese_script::{convert, ChineseScript};
    let lower = transcript.to_lowercase();
    let traditional = lower
        .chars()
        .any(|c| ('\u{4e00}'..='\u{9fff}').contains(&c))
        .then(|| convert(&lower, ChineseScript::HongKong));
    hints
        .iter()
        .filter(|hint| {
            let hint = hint.to_lowercase();
            !hint.is_empty()
                && (hint_matches(&hint, &lower)
                    || traditional
                        .as_deref()
                        .is_some_and(|text| hint_matches(&hint, text)))
        })
        .count()
}

/// Scripts written with spaces between words: a hint in one of them must match a whole word.
/// Chinese, Japanese, Thai and similar are matched anywhere.
fn is_spaced_letter(c: char) -> bool {
    let code = c as u32;
    c.is_alphanumeric()
        && code < 0x2E80
        && !(0x0E00..=0x109F).contains(&code)
        && !(0x1780..=0x17FF).contains(&code)
}

fn hint_matches(hint: &str, text: &str) -> bool {
    if !hint.chars().all(is_spaced_letter) {
        return text.contains(hint);
    }
    text.match_indices(hint).any(|(start, found)| {
        let before = text[..start].chars().next_back();
        let after = text[start + found.len()..].chars().next();
        !before.is_some_and(is_spaced_letter) && !after.is_some_and(is_spaced_letter)
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::llm::language_library::store::tests::temp_store;
    use crate::storage::{LibraryPresetRef, TranslationLanguageSettings};

    fn repository_preset(id: &str) -> Vec<u8> {
        std::fs::read(
            std::path::Path::new(env!("CARGO_MANIFEST_DIR"))
                .join(format!("../../../presets/languages/{id}/preset.md")),
        )
        .unwrap()
    }

    /// Your languages: Hong Kong Chinese with the Cantonese preset, then English with the
    /// English preset (the mock's setup), with the presets stored in a temp library. Translate
    /// has only Japanese.
    fn mock_setup(user_hints: &[&str]) -> (AppConfig, LibraryStore) {
        let store = temp_store("router");
        let mut config = AppConfig {
            your_languages: Some(vec!["zh-Hant-HK".to_string(), "en".to_string()]),
            ..AppConfig::default()
        };
        config.translation.targets = vec!["ja".to_string()];
        for (code, id) in [("zh-Hant-HK", "cantonese-hong-kong"), ("en", "english")] {
            let bytes = repository_preset(id);
            let sha256 = store.store_preset(id, &bytes).unwrap();
            let version = language_library::parse_preset(id, &bytes).unwrap().version;
            config.translation.languages.insert(
                code.to_string(),
                TranslationLanguageSettings {
                    library_preset: Some(LibraryPresetRef {
                        id: id.to_string(),
                        version,
                        sha256,
                    }),
                    user_hints: if code == "zh-Hant-HK" {
                        user_hints.iter().map(|h| h.to_string()).collect()
                    } else {
                        Vec::new()
                    },
                    ..TranslationLanguageSettings::default()
                },
            );
        }
        (config, store)
    }

    fn routed(config: &AppConfig, store: &LibraryStore, text: &str, heard: &str) -> Option<String> {
        let profiles = language_profiles(config, Some(store));
        route(&profiles, text, Some(heard))
            .index()
            .map(|index| profiles[index].code.clone())
    }

    /// Plan `language-routing-everywhere`: `yue` is only Cantonese, so it needs no hint; `zh`
    /// still does. Simplified Cantonese (Qwen3-ASR) matches the Traditional hints.
    #[test]
    fn cantonese_routes_on_yue_and_on_simplified_hints() {
        let (config, store) = mock_setup(&[]);
        assert_eq!(
            routed(&config, &store, "请你解释一下", "yue").as_deref(),
            Some("zh-Hant-HK")
        );
        assert_eq!(routed(&config, &store, "请你解释一下", "zh"), None);
        assert_eq!(
            routed(&config, &store, "我哋听日开会", "zh").as_deref(),
            Some("zh-Hant-HK")
        );
    }

    /// The mock's five cases.
    #[test]
    fn the_mock_cases_route_as_agreed() {
        let (config, store) = mock_setup(&[]);
        assert_eq!(
            routed(&config, &store, "我今日好忙，唔得閒食飯", "zh").as_deref(),
            Some("zh-Hant-HK")
        );
        // Mandarin: `zh`, no Cantonese hint, and Hong Kong requires one.
        assert_eq!(routed(&config, &store, "我今天很忙，没空吃饭", "zh"), None);
        assert_eq!(
            routed(
                &config,
                &store,
                "Can you check the deadline for the proposal?",
                "en"
            )
            .as_deref(),
            Some("en")
        );
        // 聽日 is a preset hint.
        assert_eq!(
            routed(&config, &store, "我聽日要present個proposal", "zh").as_deref(),
            Some("zh-Hant-HK")
        );
        assert_eq!(
            routed(
                &config,
                &store,
                "¿Podemos vernos mañana por la tarde?",
                "es"
            ),
            None
        );
    }

    #[test]
    fn route_reasons_are_logged_without_text() {
        let (config, store) = mock_setup(&[]);
        let profiles = language_profiles(&config, Some(&store));
        let text = "我今日好忙，唔得閒食飯";
        let hint = route(&profiles, text, Some("zh"));
        assert_eq!(hint, Route::Hint { index: 0, found: 2 });
        assert_eq!(hint.describe(&profiles), "zh-Hant-HK (hint, 2 found)");
        assert!(!hint.describe(&profiles).contains(text));
        let needs = route(&profiles, "我今天很忙", Some("zh"));
        assert_eq!(
            needs.describe(&profiles),
            "none (detected zh; zh-Hant-HK needs a hint)"
        );
        assert_eq!(
            route(&profiles, "hola", Some("es")).describe(&profiles),
            "none (detected es; not one of the languages)"
        );
        assert_eq!(route(&profiles, "hola", None), Route::Nothing);
        assert_eq!(
            route(&profiles, "hello", Some("en")),
            Route::Detected {
                index: 1,
                code: "en".into()
            }
        );
    }

    #[test]
    fn user_hints_count_and_off_languages_are_skipped() {
        let (mut config, store) = mock_setup(&["没空"]);
        // The user's own hint makes this Mandarin sentence route to Hong Kong.
        assert_eq!(
            routed(&config, &store, "我今天很忙，没空吃饭", "zh").as_deref(),
            Some("zh-Hant-HK")
        );
        // Off: no longer a candidate, by hint or by code.
        config
            .translation
            .languages
            .get_mut("zh-Hant-HK")
            .unwrap()
            .enabled = false;
        assert_eq!(routed(&config, &store, "我今天很忙，没空吃饭", "zh"), None);
        config.translation.languages.get_mut("en").unwrap().enabled = false;
        assert_eq!(routed(&config, &store, "hello", "en"), None);
    }

    #[test]
    fn most_hints_win_then_list_order() {
        let profile = |code: &str, hints: &[&str]| LanguageProfile {
            code: code.into(),
            enabled: true,
            instructions: String::new(),
            source: InstructionsSource::Builtin,
            detect_codes: vec!["zh".into()],
            hints: hints.iter().map(|h| h.to_string()).collect(),
            require_hint: false,
            polish: true,
        };
        let profiles = vec![profile("a", &["嘅"]), profile("b", &["嘅", "咗"])];
        assert_eq!(route(&profiles, "佢食咗嘅", None).index(), Some(1));
        assert_eq!(route(&profiles, "嘅", None).index(), Some(0));
        // Detected code: the first in list order that does not require a hint.
        assert_eq!(route(&profiles, "x", Some("zh")).index(), Some(0));
    }

    #[test]
    fn word_hints_match_whole_words_only() {
        let hints = vec!["arvo".to_string(), "嘅".to_string()];
        assert_eq!(count_hints(&hints, "See you this Arvo!"), 1);
        assert_eq!(count_hints(&hints, "carvolution"), 0);
        assert_eq!(count_hints(&hints, "佢嘅書"), 1);
        assert_eq!(count_hints(&hints, "arvo 嘅"), 2);
    }

    /// Plan `languages-in-general`: Your languages decide routing; the Translate languages do not,
    /// even with a preset, unless the user also speaks them.
    #[test]
    fn routing_uses_your_languages_not_the_translate_languages() {
        let (mut config, store) = mock_setup(&[]);
        assert_eq!(
            language_profiles(&config, Some(&store))
                .iter()
                .map(|profile| profile.code.as_str())
                .collect::<Vec<_>>(),
            ["zh-Hant-HK", "en"]
        );
        // Cantonese is spoken but not a Translate language: it routes.
        assert!(!config
            .translation
            .targets
            .contains(&"zh-Hant-HK".to_string()));
        assert_eq!(
            routed(&config, &store, "我哋听日开会", "yue").as_deref(),
            Some("zh-Hant-HK")
        );

        // Only a Translate language now: Cantonese no longer routes, English still does.
        config.your_languages = Some(vec!["en".to_string()]);
        config.translation.targets = vec!["zh-Hant-HK".to_string(), "en".to_string()];
        assert_eq!(routed(&config, &store, "我哋听日开会", "yue"), None);
        assert_eq!(
            routed(&config, &store, "hello", "en").as_deref(),
            Some("en")
        );

        // No languages chosen: nothing routes, whatever Translate holds.
        config.your_languages = None;
        assert!(language_profiles(&config, Some(&store)).is_empty());
        assert_eq!(routed(&config, &store, "hello", "en"), None);
    }

    /// Plan `languages-in-general`: without a preset a language is heard by its own code (it
    /// used to route only by the user's hints).
    #[test]
    fn languages_without_a_preset_route_by_their_own_code_and_user_hints() {
        let mut config = AppConfig {
            your_languages: Some(vec!["en".to_string(), "ja".to_string()]),
            ..AppConfig::default()
        };
        let profiles = language_profiles(&config, None);
        assert_eq!(profiles[0].source, InstructionsSource::Builtin);
        assert_eq!(profiles[0].detect_codes, ["en"]);
        assert!(!profiles[0].require_hint);
        assert_eq!(route(&profiles, "hello", Some("en")).index(), Some(0));
        assert_eq!(route(&profiles, "こんにちは", Some("ja")).index(), Some(1));

        config.translation.languages.insert(
            "ja".to_string(),
            TranslationLanguageSettings {
                user_hints: vec!["です".to_string()],
                instructions: Some("Polite Japanese.".to_string()),
                ..TranslationLanguageSettings::default()
            },
        );
        let profiles = language_profiles(&config, None);
        assert_eq!(profiles[1].source, InstructionsSource::Edited);
        assert_eq!(profiles[1].instructions, "Polite Japanese.");
        assert_eq!(route(&profiles, "そうです", Some("ja")).index(), Some(1));
    }

    #[test]
    fn a_missing_preset_file_falls_back_to_the_built_in_text() {
        let (config, _) = mock_setup(&[]);
        let empty = temp_store("router-empty");
        let profiles = language_profiles(&config, Some(&empty));
        assert_eq!(profiles[0].source, InstructionsSource::Builtin);
        assert_eq!(
            profiles[0].instructions,
            crate::llm::prompt::default_translation_instructions("zh-Hant-HK")
        );
        // The code's own speech code instead of the preset's.
        assert_eq!(profiles[0].detect_codes, ["yue"]);
        assert!(!profiles[0].require_hint);
    }

    #[test]
    fn default_speech_codes_come_from_the_written_code() {
        let codes = |code: &str| default_detect_codes(code);
        assert_eq!(codes("en"), ["en"]);
        assert_eq!(codes("zh-Hant-HK"), ["yue"]);
        assert_eq!(codes("zh-Hans"), ["zh"]);
        assert_eq!(codes("zh-Hant-TW"), ["zh"]);
        assert_eq!(codes("ja"), ["ja"]);
        assert_eq!(codes("fr"), ["fr"]);
        assert_eq!(codes("pt-BR"), ["pt"]);
        assert_eq!(codes("yue-Hant-HK"), ["yue"]);
        // Every supported language has one.
        for code in crate::storage::SUPPORTED_TRANSLATION_LANGUAGES {
            assert_eq!(codes(code).len(), 1, "{code}");
        }
        // Not a known language subtag: none.
        assert!(codes("xx").is_empty());
        assert!(codes("").is_empty());
    }

    /// Plan `languages-in-general`: with no presets at all, English and Cantonese still route,
    /// and Mandarin (`zh`) goes to Simplified Mandarin, never to Cantonese.
    #[test]
    fn languages_without_presets_route_by_their_default_codes() {
        let config = AppConfig {
            your_languages: Some(["en", "zh-Hant-HK", "zh-Hans"].map(str::to_string).to_vec()),
            ..AppConfig::default()
        };
        let profiles = language_profiles(&config, None);
        let picked = |text: &str, heard: &str| {
            route(&profiles, text, Some(heard))
                .index()
                .map(|index| profiles[index].code.as_str())
        };
        assert_eq!(picked("Can you check this?", "en"), Some("en"));
        assert_eq!(picked("我哋听日开会", "yue"), Some("zh-Hant-HK"));
        assert_eq!(picked("我今天很忙", "zh"), Some("zh-Hans"));
        assert_eq!(picked("¿Podemos vernos?", "es"), None);

        // With the Cantonese preset (`yue` and `zh`, a hint needed for `zh`), Mandarin still goes
        // to Simplified Mandarin, and a Cantonese hint still goes to Cantonese.
        let (mut with_preset, store) = mock_setup(&[]);
        with_preset.your_languages =
            Some(["zh-Hant-HK", "en", "zh-Hans"].map(str::to_string).to_vec());
        assert_eq!(
            routed(&with_preset, &store, "我今天很忙", "zh").as_deref(),
            Some("zh-Hans")
        );
        assert_eq!(
            routed(&with_preset, &store, "我今日好忙，唔得閒", "zh").as_deref(),
            Some("zh-Hant-HK")
        );
    }

    /// The generic built-in text says how to translate, so polish and Ask get no notes from it;
    /// the Chinese built-in texts, presets and edits count.
    #[test]
    fn only_writing_instructions_become_notes() {
        let mut config = AppConfig {
            your_languages: Some(["ja", "zh-Hans"].map(str::to_string).to_vec()),
            ..AppConfig::default()
        };
        let profiles = language_profiles(&config, None);
        assert_eq!(profiles[0].writing_notes(), None);
        assert!(profiles[1]
            .writing_notes()
            .is_some_and(|text| text.starts_with("Write natural Mandarin")));

        config.translation.languages.insert(
            "ja".to_string(),
            TranslationLanguageSettings {
                instructions: Some("Polite Japanese.".to_string()),
                ..TranslationLanguageSettings::default()
            },
        );
        let profiles = language_profiles(&config, None);
        assert_eq!(profiles[0].writing_notes(), Some("Polite Japanese."));

        let (config, store) = mock_setup(&[]);
        let profiles = language_profiles(&config, Some(&store));
        assert!(profiles[1]
            .writing_notes()
            .is_some_and(|text| !text.is_empty()));
    }

    #[test]
    fn a_preset_is_rendered_for_the_language() {
        let (config, store) = mock_setup(&["得閒"]);
        let profiles = language_profiles(&config, Some(&store));
        let hk = &profiles[0];
        assert_eq!(
            hk.source,
            InstructionsSource::Preset {
                id: "cantonese-hong-kong".into(),
                version: 4
            }
        );
        assert!(hk.instructions.starts_with("Written Cantonese"));
        assert_eq!(hk.detect_codes, ["yue", "zh"]);
        assert!(hk.require_hint);
        // The user's hint is already a preset hint: listed once.
        assert_eq!(hk.hints.iter().filter(|h| *h == "得閒").count(), 1);
    }
}
