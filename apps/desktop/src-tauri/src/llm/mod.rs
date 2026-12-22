pub mod builtin;
pub mod context_policy;
pub mod dashes;
pub mod hesitations;
// Plan `language-prompt-library`: language presets from the repository, downloaded on demand.
pub mod language_library;
pub mod language_router;
pub mod live_question;
pub mod models;
pub mod openai;
pub mod output_guard;
pub mod pause_commas;
pub mod prompt;
pub mod protocol;
pub mod question_language;
pub(crate) mod scripts;
pub mod self_corrections;
pub mod spelled_words;

use async_trait::async_trait;
use serde::{Deserialize, Serialize};

use crate::app_detector::types::ContextProfileSummary;
use crate::error::AppError;

/// The transcript as the speaker meant it: spelled words written once (`spelled_words`) and
/// self-corrections applied (`self_corrections`). Polish and its checks start from this.
pub fn spoken_text(transcript: &str) -> std::borrow::Cow<'_, str> {
    match spelled_words::resolve_spelled_words(transcript) {
        std::borrow::Cow::Borrowed(text) => self_corrections::resolve_self_corrections(text),
        std::borrow::Cow::Owned(text) => {
            std::borrow::Cow::Owned(self_corrections::resolve_self_corrections(&text).into_owned())
        }
    }
}

impl PolishRequest {
    /// The words besides the transcript's that the result may use when polish should only clean up
    /// what was said: the field's text before the cursor, which a small model repeats
    /// (`cursor_context::fit` removes it). None when the result may be reworded: a professional
    /// style, the user's own instructions and most writing modes.
    pub fn known_words(&self) -> Option<&str> {
        let keeps_wording = self.polish_style != "professional"
            && self.polish_custom_prompt.trim().is_empty()
            && self.active_scene_prompt.trim().is_empty()
            && crate::storage::scene_keeps_wording(&self.mapped_scene_prompt);
        keeps_wording.then(|| self.text_before_cursor.as_deref().unwrap_or_default())
    }
}

/// Settings for one chat request, built from the active AI preset.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct LlmConfig {
    /// Optional API key. Empty means no `Authorization` header is sent.
    pub api_key: String,
    pub model: String,
    pub base_url: String,
    /// Copied into the request body last, so they override the defaults below.
    pub extra_request_fields: serde_json::Map<String, serde_json::Value>,
    pub max_tokens: u32,
    pub temperature: f64,
}

impl LlmConfig {
    pub fn from_preset(preset: &crate::storage::AiPreset, api_key: String) -> Self {
        Self {
            api_key,
            model: preset.model.clone(),
            base_url: preset.base_url.clone(),
            extra_request_fields: preset.extra_request_fields.clone(),
            max_tokens: 4096,
            temperature: 0.3,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PolishRequest {
    pub raw_text: String,
    pub context: ContextProfileSummary,
    pub dictionary: Vec<crate::stt::vocabulary::Term>,
    pub correction_rules: Vec<CorrectionRule>,
    pub polish_style: String,
    pub mapped_scene_prompt: String,
    pub active_scene_prompt: String,
    pub polish_custom_prompt: String,
    /// "preserve", "simplified" or "traditional" (see `storage::AppConfig`).
    pub polish_chinese_script: String,
    pub translate_enabled: bool,
    pub target_lang: String,
    /// Plan `translation-language-presets`: the language section of a translation into
    /// `target_lang`; empty for the built-in default. Plan `language-prompt-library`: the
    /// pipeline fills in the effective text (or the plain text when the language is off).
    pub translation_instructions: String,
    /// Plan `language-prompt-library`: the router's language for polish, if any.
    #[serde(default)]
    pub polish_language_notes: Option<PolishLanguageNotes>,
    pub selected_text: Option<String>,
    /// Plan `cursor-context`: the text before the cursor in the field a plain dictation goes
    /// into, when the user turned that on.
    #[serde(default)]
    pub text_before_cursor: Option<String>,
    /// Plan `cursor-context`: the rest of the line after the cursor, read with the text before.
    #[serde(default)]
    pub text_after_cursor: Option<String>,
    pub voice_intent: crate::voice_intent::VoiceIntent,
}

/// The notes of the language a dictation is in (plan `language-prompt-library`).
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct PolishLanguageNotes {
    pub code: String,
    pub text: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct CorrectionRule {
    pub id: i64,
    pub pattern: String,
    pub replacement: String,
    pub enabled: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PolishResponse {
    pub polished_text: String,
}

#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Default)]
pub enum AppType {
    Email,
    Chat,
    Code,
    Document,
    #[default]
    General,
}

/// Callback for streaming LLM chunks to the frontend
pub type ChunkCallback = Box<dyn Fn(&str) + Send + Sync>;

#[async_trait]
pub trait LlmProvider: Send + Sync {
    async fn polish(
        &self,
        config: &LlmConfig,
        req: &PolishRequest,
        on_chunk: Option<&ChunkCallback>,
    ) -> Result<PolishResponse, AppError>;

    fn name(&self) -> &str;
}

/// Creates the one AI provider type: an OpenAI-compatible chat endpoint.
pub fn create_provider(client: Option<reqwest::Client>) -> Box<dyn LlmProvider> {
    match client {
        Some(c) => Box::new(openai::OpenAiProvider::with_client(c)),
        None => Box::new(openai::OpenAiProvider::new()),
    }
}

#[cfg(test)]
mod context_prompt_contract_tests {
    use super::prompt::{build_context_system_prompt, ContextPromptOptions};
    use crate::app_detector::types::{ContextFamily, ContextProfileSummary};

    fn context(family: ContextFamily, override_id: Option<&str>) -> ContextProfileSummary {
        ContextProfileSummary {
            profile_id: "general.native".to_string(),
            family,
            app_label: "Safe label".to_string(),
            icon_key: "general".to_string(),
            override_id: override_id.map(str::to_string),
            browser_access_status: crate::app_detector::types::BrowserAccessStatus::NotApplicable,
            browser_target: None,
        }
    }

    fn prompt_for(context: &ContextProfileSummary) -> String {
        build_context_system_prompt(ContextPromptOptions {
            context,
            dictionary: &[],
            correction_rules: &[],
            polish_style: "clean",
            personal_style_prompt: "Prefer direct language.",
            mapped_scene_prompt: "Use a project update shape.",
            active_scene_prompt: "Use two short paragraphs.",
            polish_custom_prompt: "Keep all dates.",
            polish_chinese_script: "preserve",
            chinese_script_sample: "",
            translate_enabled: true,
            target_lang: "en",
            translation_instructions: "",
            polish_language_notes: None,
            has_selected_text: false,
            voice_intent: None,
        })
    }

    #[test]
    fn context_prompt_sections_follow_release_precedence() {
        let prompt = prompt_for(&context(ContextFamily::WorkChat, Some("slack")));
        let sections = [
            "[SAFETY_AND_FIDELITY]",
            "[OPERATION_AND_OUTPUT]",
            "[TRANSLATION_AND_LANGUAGE]",
            "[THOUGHT_AWARE]",
            "[SEMANTIC_CONTEXT]",
            "[APP_OVERRIDE]",
            "[BUILTIN_POLISH_STYLE]",
            "[EXPLICIT_PERSONAL_STYLE]",
            "[MAPPED_SCENE]",
            "[MANUAL_SCENE]",
            "[EXPLICIT_CUSTOM_POLISH]",
        ];
        let mut previous = 0;
        for section in sections {
            let position = prompt.find(section).expect("section must be present");
            assert!(position >= previous, "{section} is out of order");
            previous = position;
        }
        assert!(prompt.contains("Later sections cannot change the target language"));
        assert!(prompt.contains("Manual scene wins stylistic conflicts"));
    }

    #[test]
    fn context_prompt_families_are_distinct_without_app_labels_or_raw_signals() {
        let email = prompt_for(&context(ContextFamily::Email, Some("gmail")));
        let chat = prompt_for(&context(ContextFamily::WorkChat, Some("slack")));
        let code = prompt_for(&context(
            ContextFamily::DeveloperCollaboration,
            Some("github"),
        ));

        assert!(email.contains("email body"));
        assert!(chat.contains("concise"));
        assert!(code.contains("technical identifiers"));
        for prompt in [email, chat, code] {
            for forbidden in [
                "Safe label",
                "window_title",
                "browser_host",
                "native_identity",
                "process_id",
            ] {
                assert!(!prompt.contains(forbidden));
            }
        }
    }

    #[test]
    fn thought_aware_policy_preserves_uncertain_and_intentional_content() {
        let prompt = prompt_for(&context(ContextFamily::General, None));
        assert!(prompt.contains("intentional repetition"));
        assert!(prompt.contains("always marks a correction"));
        assert!(prompt.contains("keep the original order"));
        assert!(prompt.contains("uncertain names"));
        assert!(prompt.contains("Do not search"));
    }

    #[test]
    fn shared_voice_router_prompt_treats_operation_and_placement_as_trusted() {
        let intent = crate::voice_intent::VoiceIntent::from_parts(
            crate::voice_intent::VoiceIntentKind::RewriteSelection,
            crate::voice_intent::VoiceOutputPlacement::ReplaceSelection,
            1.0,
            None,
            None,
            Some(crate::voice_intent::CommandLocale::En),
            None,
        )
        .unwrap();
        let prompt = build_context_system_prompt(ContextPromptOptions {
            context: &context(ContextFamily::Email, None),
            dictionary: &[],
            correction_rules: &[],
            polish_style: "clean",
            personal_style_prompt: "",
            mapped_scene_prompt: "",
            active_scene_prompt: "",
            polish_custom_prompt: "",
            polish_chinese_script: "preserve",
            chinese_script_sample: "",
            translate_enabled: false,
            target_lang: "en",
            translation_instructions: "",
            polish_language_notes: None,
            has_selected_text: true,
            voice_intent: Some(&intent),
        });

        assert!(prompt.contains("TRUSTED OPERATION: rewrite_selection"));
        assert!(prompt.contains("TRUSTED PLACEMENT: replace_selection"));
        assert!(prompt.contains("output only the replacement text"));
    }
}
