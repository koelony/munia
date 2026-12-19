//! Plan `language-evals`: runs dataset cases through the app's real polish and speech code and
//! writes the raw answers. Scoring, summaries and baselines are in `scripts/evals/` (Node), which
//! starts this program; run it through `npm run eval`, not directly.
//!
//! ```sh
//! cargo run --release --example eval_run -- polish --in cases.jsonl --out answers.jsonl
//! cargo run --release --example eval_run -- speech --in clips.jsonl --out answers.jsonl
//! ```
//!
//! Polish input lines: `{"id", "input", "sample"}`. It builds the same request as a plain
//! dictation with the default settings (General app, "clean" style, Chinese script "preserve"),
//! routes the transcript to a language the way the pipeline does (`MUNIA_EVAL_LANGUAGES`, a
//! comma list, stands in for the user's languages; default: the app's default list), calls
//! `LlmProvider::polish` (which applies the app's clean-up of the answer) and then the dictation
//! guard (`llm::output_guard`; `guarded` gives its reason, `rejected` the model's text it replaced). `MUNIA_EVAL_CONTEXT` sets the app
//! dictated into (a built-in profile id such as `prompt.chatgpt`).
//!
//! Speech input lines: `{"id", "audio", "dictionary"}` with a 16 kHz mono 16-bit WAV path and
//! the personal dictionary's words (optional; plan `dictionary-to-speech`). The audio is
//! streamed in 100 ms chunks through the provider the app uses (voice check, recognition and
//! hallucination filters included).
//!
//! Environment:
//! - AI: `MUNIA_EVAL_LLAMA_MODEL` (a GGUF file: start the built-in llama-server, which needs
//!   `src-tauri/binaries/llama-server-<triple>`), or `MUNIA_EVAL_AI_URL`,
//!   `MUNIA_EVAL_AI_MODEL`, `MUNIA_EVAL_AI_KEY` for any OpenAI-compatible server.
//! - Speech: `MUNIA_EVAL_WHISPER_MODEL` (a ggml model file: built-in whisper.cpp), or
//!   `MUNIA_EVAL_SPEECH_URL`, `MUNIA_EVAL_SPEECH_MODEL` for an OpenAI-compatible server.
//!
//! Nothing is sent anywhere except the configured server.
use std::io::{BufRead, BufReader, Write};
use std::path::{Path, PathBuf};
use std::time::Instant;

use munia_lib::app_detector::registry::AppRegistry;
use munia_lib::app_detector::types::ContextProfile;
use munia_lib::llm::{self, LlmConfig, PolishLanguageNotes, PolishRequest};
use munia_lib::storage::{AiPreset, AppConfig, SpeechPreset};
use munia_lib::stt::chinese_script::{convert, ChineseScript};
use munia_lib::stt::{self, config::build_whisper_config, SttConfig};
use munia_lib::voice_intent::{VoiceIntent, VoiceIntentKind, VoiceOutputPlacement};
use serde_json::{json, Value};

const SAMPLE_RATE: u32 = 16_000;
/// Same chunk size the recorder sends (100 ms of 16-bit mono audio).
const CHUNK_BYTES: usize = (SAMPLE_RATE as usize / 10) * 2;

type BoxError = Box<dyn std::error::Error>;

fn env(key: &str) -> Option<String> {
    std::env::var(key).ok().filter(|v| !v.trim().is_empty())
}

fn arg(args: &[String], name: &str) -> Result<PathBuf, BoxError> {
    let at = args
        .iter()
        .position(|a| a == name)
        .ok_or(format!("missing {name}"))?;
    Ok(PathBuf::from(
        args.get(at + 1).ok_or(format!("{name} needs a value"))?,
    ))
}

fn read_lines(path: &Path) -> Result<Vec<Value>, BoxError> {
    let file = std::fs::File::open(path)?;
    let mut out = Vec::new();
    for line in BufReader::new(file).lines() {
        let line = line?;
        if !line.trim().is_empty() {
            out.push(serde_json::from_str(&line)?);
        }
    }
    Ok(out)
}

#[tokio::main(flavor = "multi_thread")]
async fn main() -> Result<(), BoxError> {
    let args: Vec<String> = std::env::args().skip(1).collect();
    let mode = args.first().cloned().unwrap_or_default();
    let input = read_lines(&arg(&args, "--in")?)?;
    let mut out = std::fs::File::create(arg(&args, "--out")?)?;
    match mode.as_str() {
        "polish" => run_polish(&input, &mut out).await,
        "speech" => run_speech(&input, &mut out).await,
        _ => Err("usage: eval_run polish|speech --in <jsonl> --out <jsonl>".into()),
    }
}

/// The AI settings, starting the built-in llama-server when a GGUF file is given.
async fn ai_config() -> Result<(LlmConfig, bool), BoxError> {
    if let Some(model) = env("MUNIA_EVAL_LLAMA_MODEL") {
        use munia_lib::llm::builtin;
        let model = PathBuf::from(model);
        let pid_file = std::env::temp_dir().join(format!("munia-eval-{}.pid", std::process::id()));
        builtin::server().set_paths(model.parent().ok_or("model path")?.to_path_buf(), pid_file);
        if !builtin::server().binary_available() {
            return Err("build llama-server first: bash scripts/build-llama-server.sh".into());
        }
        let file = model
            .file_name()
            .and_then(|f| f.to_str())
            .ok_or("model file")?;
        let preset = AiPreset::builtin_llama("eval", file);
        let started = Instant::now();
        let config = builtin::llm_config(&preset, String::new()).await?;
        eprintln!(
            "eval: built-in llama-server ready in {:?}",
            started.elapsed()
        );
        return Ok((config, true));
    }
    let preset = AiPreset {
        id: "eval-ai".into(),
        name: "Eval AI".into(),
        base_url: env("MUNIA_EVAL_AI_URL")
            .ok_or("set MUNIA_EVAL_LLAMA_MODEL (built-in) or MUNIA_EVAL_AI_URL (a server)")?,
        model: env("MUNIA_EVAL_AI_MODEL").unwrap_or_default(),
        ..Default::default()
    };
    Ok((
        LlmConfig::from_preset(&preset, env("MUNIA_EVAL_AI_KEY").unwrap_or_default()),
        false,
    ))
}

/// The user's language list: `MUNIA_EVAL_LANGUAGES` or the app's default. With
/// `MUNIA_EVAL_PRESETS=1` each language uses its preset from `presets/languages/`, as in an
/// app that downloaded it from the library (its instructions and routing hints), instead of the
/// built-in instructions.
fn app_config() -> AppConfig {
    let mut config = AppConfig::default();
    if let Some(list) = env("MUNIA_EVAL_LANGUAGES") {
        config.your_languages = Some(
            list.split(',')
                .map(|code| code.trim().to_string())
                .filter(|code| !code.is_empty())
                .collect(),
        );
    }
    if env("MUNIA_EVAL_PRESETS").is_some() {
        use_library_presets(&mut config);
    }
    config
}

/// The preset store [`use_library_presets`] filled, for routing.
static PRESET_STORE: std::sync::OnceLock<munia_lib::llm::language_library::store::LibraryStore> =
    std::sync::OnceLock::new();

fn use_library_presets(config: &mut AppConfig) {
    use munia_lib::llm::language_library::{find_presets_for, parse_index, store::LibraryStore};
    use munia_lib::storage::{LibraryPresetRef, TranslationLanguageSettings};
    let root = Path::new(env!("CARGO_MANIFEST_DIR")).join("../../../presets/languages");
    let index = std::fs::read(root.join("index.json"))
        .map_err(|error| error.to_string())
        .and_then(|bytes| parse_index(&bytes))
        .expect("presets/languages/index.json");
    let dir = std::env::temp_dir().join(format!("munia-eval-presets-{}", std::process::id()));
    let store = LibraryStore::new(dir);
    for code in config.your_languages.iter().flatten().cloned() {
        let (matches, _) = find_presets_for(&index.presets, &code);
        let Some(entry) = matches.first().and_then(|m| index.entry(&m.id)) else {
            continue;
        };
        let bytes = std::fs::read(root.join(&entry.id).join("preset.md")).expect("preset.md");
        let sha256 = store
            .store_preset(&entry.id, &bytes)
            .expect("store the preset");
        eprintln!("eval: {code} uses preset {} v{}", entry.id, entry.version);
        config.translation.languages.insert(
            code,
            TranslationLanguageSettings {
                library_preset: Some(LibraryPresetRef {
                    id: entry.id.clone(),
                    version: entry.version,
                    sha256,
                }),
                ..TranslationLanguageSettings::default()
            },
        );
    }
    let _ = PRESET_STORE.set(store);
}

/// The app the dictation goes into: `MUNIA_EVAL_CONTEXT`, a built-in profile id such as
/// `prompt.chatgpt` or `code.vscode`, or a general native app.
fn eval_context() -> ContextProfile {
    let Some(id) = env("MUNIA_EVAL_CONTEXT") else {
        return ContextProfile::general_native();
    };
    AppRegistry::builtin()
        .ok()
        .and_then(|registry| registry.profile(&id))
        .unwrap_or_else(|| panic!("MUNIA_EVAL_CONTEXT: no built-in profile {id}"))
}

/// A plain dictation with default settings, as `pipeline.rs` builds it.
fn dictation_request(
    config: &AppConfig,
    raw_text: &str,
    detected: Option<&str>,
) -> (PolishRequest, Option<String>) {
    use munia_lib::llm::language_router::{language_profiles, route};
    let mut profiles = language_profiles(config, PRESET_STORE.get());
    let routed = route(&profiles, raw_text, detected)
        .index()
        .map(|index| profiles.swap_remove(index));
    let route_code = routed.as_ref().map(|p| p.code.clone());
    let context = eval_context();
    // The app's writing mode for this kind of app, as the pipeline adds it.
    let mapped_scene_prompt =
        munia_lib::storage::automatic_scene_prompt(config, context.family, None)
            .unwrap_or_default();
    let req = PolishRequest {
        raw_text: raw_text.into(),
        context: context.summary(),
        dictionary: Vec::new(),
        correction_rules: Vec::new(),
        polish_style: config.polish_style.clone(),
        mapped_scene_prompt,
        active_scene_prompt: String::new(),
        polish_custom_prompt: config.polish_custom_prompt.clone(),
        polish_chinese_script: config.polish_chinese_script.clone(),
        translate_enabled: false,
        target_lang: "en".into(),
        translation_instructions: String::new(),
        polish_language_notes: routed.and_then(|profile| {
            profile
                .dictation_notes(raw_text)
                .map(|text| PolishLanguageNotes {
                    code: profile.code.clone(),
                    text: text.to_string(),
                })
        }),
        selected_text: None,
        text_before_cursor: None,
        text_after_cursor: None,
        voice_intent: VoiceIntent::from_parts(
            VoiceIntentKind::DictateInsert,
            VoiceOutputPlacement::InsertAtCursor,
            1.0,
            None,
            None,
            None,
            None,
        )
        .expect("valid dictation intent"),
    };
    (req, route_code)
}

async fn run_polish(cases: &[Value], out: &mut std::fs::File) -> Result<(), BoxError> {
    let (llm_config, builtin) = ai_config().await?;
    let config = app_config();
    let provider = llm::create_provider(None);
    let mut result = Ok(());
    // Compare the same local presets with and without input-based selection.
    let mode = env("MUNIA_EVAL_DICTIONARY_PRESETS");
    let mut snapshot = munia_lib::storage::dictionaries::Snapshot::default();
    if mode.is_some() {
        let store = munia_lib::storage::DictionaryStore::new(":memory:".into())?;
        for set in store.presets()? {
            store.set_preset_enabled(&set.id, true)?;
        }
        snapshot = store.snapshot()?;
    }
    for (done, case) in cases.iter().enumerate() {
        let id = case["id"].as_str().unwrap_or_default();
        let raw = case["input"].as_str().unwrap_or_default();
        let (mut req, route) = dictation_request(&config, raw, case["detected"].as_str());
        req.dictionary = match mode.as_deref() {
            None => Vec::new(),
            Some("all") => snapshot.words.clone(),
            Some("matched") => snapshot.for_polish(raw),
            _ => return Err("expected all or matched for MUNIA_EVAL_DICTIONARY_PRESETS".into()),
        };
        // Plan `cursor-context`: the field's text before the cursor, when the case has one.
        req.text_before_cursor = case["before_cursor"].as_str().map(str::to_string);
        req.text_after_cursor = case["after_cursor"].as_str().map(str::to_string);
        let started = Instant::now();
        let line = match provider.polish(&llm_config, &req, None).await {
            Ok(response) => {
                let mut text = response.polished_text;
                let guarded = llm::output_guard::dictation_rejection(
                    raw,
                    &text,
                    &config.polish_chinese_script,
                    req.known_words(),
                );
                let mut rejected = None;
                if guarded.is_some() {
                    rejected = Some(text);
                    text = llm::output_guard::transcript_as_output(raw);
                }
                // Plan `cursor-context`: fitted between the field's texts, as the pipeline does.
                if req.text_before_cursor.is_some() || req.text_after_cursor.is_some() {
                    text = munia_lib::cursor_context::fit(
                        req.text_before_cursor.as_deref().unwrap_or_default(),
                        req.text_after_cursor.as_deref().unwrap_or_default(),
                        &text,
                    );
                }
                json!({"id": id, "sample": case["sample"], "output": text, "guarded": guarded,
                       "rejected": rejected,
                       "route": route, "ms": started.elapsed().as_millis() as u64})
            }
            Err(error) => json!({"id": id, "sample": case["sample"], "error": error.to_string(),
                                 "ms": started.elapsed().as_millis() as u64}),
        };
        if let Err(error) = writeln!(out, "{line}") {
            result = Err(error.into());
            break;
        }
        eprint!("\reval: polish {}/{}", done + 1, cases.len());
    }
    eprintln!();
    if builtin {
        munia_lib::llm::builtin::server().stop();
    }
    result
}

/// Return the PCM bytes of a 16 kHz mono 16-bit WAV file.
fn pcm_from_wav(wav: &[u8]) -> Result<Vec<u8>, BoxError> {
    if wav.len() < 12 || &wav[0..4] != b"RIFF" || &wav[8..12] != b"WAVE" {
        return Err("not a WAV file".into());
    }
    let mut i = 12;
    let mut format_ok = false;
    while i + 8 <= wav.len() {
        let id = &wav[i..i + 4];
        let size = u32::from_le_bytes(wav[i + 4..i + 8].try_into()?) as usize;
        let body = &wav[i + 8..(i + 8 + size).min(wav.len())];
        if id == b"fmt " && body.len() >= 16 {
            let channels = u16::from_le_bytes([body[2], body[3]]);
            let rate = u32::from_le_bytes(body[4..8].try_into()?);
            let bits = u16::from_le_bytes([body[14], body[15]]);
            format_ok = channels == 1 && rate == SAMPLE_RATE && bits == 16;
        }
        if id == b"data" {
            if !format_ok {
                return Err("WAV must be 16 kHz mono 16-bit".into());
            }
            return Ok(body.to_vec());
        }
        i += 8 + size + (size & 1);
    }
    Err("no data chunk in WAV".into())
}

async fn run_speech(clips: &[Value], out: &mut std::fs::File) -> Result<(), BoxError> {
    let builtin_model = env("MUNIA_EVAL_WHISPER_MODEL").map(PathBuf::from);
    let preset = match &builtin_model {
        Some(model) => {
            stt::builtin::engine()
                .set_models_dir(model.parent().ok_or("model path")?.to_path_buf());
            let file = model
                .file_name()
                .and_then(|f| f.to_str())
                .ok_or("model file")?;
            SpeechPreset::builtin_whisper("eval", file)
        }
        None => SpeechPreset {
            id: "eval-speech".into(),
            name: "Eval speech".into(),
            base_url: env("MUNIA_EVAL_SPEECH_URL").ok_or(
                "set MUNIA_EVAL_WHISPER_MODEL (built-in) or MUNIA_EVAL_SPEECH_URL (a server)",
            )?,
            model: env("MUNIA_EVAL_SPEECH_MODEL").unwrap_or_else(|| "whisper-1".into()),
            language: "auto".into(),
            ..Default::default()
        },
    };
    for (done, clip) in clips.iter().enumerate() {
        let stt_config = SttConfig {
            api_key: String::new(),
            language: None,
            sample_rate: SAMPLE_RATE,
            vocabulary: clip["dictionary"]
                .as_array()
                .map(|words| {
                    words
                        .iter()
                        .filter_map(|w| w.as_str().map(str::to_string))
                        .collect()
                })
                .unwrap_or_default(),
            mvad_enabled: true,
            ..SttConfig::default()
        };
        let id = clip["id"].as_str().unwrap_or_default();
        let audio = clip["audio"].as_str().unwrap_or_default();
        let pcm =
            pcm_from_wav(&std::fs::read(audio)?).map_err(|error| format!("{audio}: {error}"))?;
        let mut provider = if builtin_model.is_some() {
            stt::provider_for_preset(&preset, None).map_err(|e| e.to_string())?
        } else {
            stt::create_provider(
                build_whisper_config(&preset).map_err(|e| e.to_string())?,
                None,
            )
        };
        provider.connect(&stt_config).await?;
        for chunk in pcm.chunks(CHUNK_BYTES) {
            provider.send_audio(chunk).await?;
        }
        let started = Instant::now();
        let line = match provider.disconnect().await {
            Ok(text) => {
                let text = text.unwrap_or_default();
                // Script-converted copies, so a scorer can separate wrong characters from
                // the wrong script (the app leaves Whisper's script to polish).
                json!({"id": id, "output": text,
                       "as_simplified": convert(&text, ChineseScript::Simplified),
                       "as_hong_kong": convert(&text, ChineseScript::HongKong),
                       "as_taiwan": convert(&text, ChineseScript::Taiwan),
                       "ms": started.elapsed().as_millis() as u64})
            }
            Err(error) => json!({"id": id, "error": error.to_string()}),
        };
        writeln!(out, "{line}")?;
        eprint!("\reval: speech {}/{}", done + 1, clips.len());
    }
    eprintln!();
    if builtin_model.is_some() {
        // GGML's Metal backend aborts at exit if a model is still loaded.
        stt::builtin::engine().unload();
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn routes_by_spoken_language_without_adding_generic_translation_instructions() {
        let mut config = AppConfig::default();
        config.your_languages = Some(vec!["en".into(), "zh-Hant-HK".into()]);
        config.translation.targets = vec!["ja".into()];
        let (request, route) = dictation_request(&config, "please call back", Some("en"));
        assert_eq!(route.as_deref(), Some("en"));
        assert!(request.polish_language_notes.is_none());
        let (request, route) = dictation_request(&config, "聽日去邊", Some("yue"));
        assert_eq!(route.as_deref(), Some("zh-Hant-HK"));
        assert_eq!(request.polish_language_notes.unwrap().code, "zh-Hant-HK");
        assert!(dictation_request(&config, "你好", None).1.is_none());
    }
}
