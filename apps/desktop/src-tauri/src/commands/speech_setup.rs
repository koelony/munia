//! Plan `quick-speech-setup`: Quick speech setup. Downloads a Whisper model, creates and selects
//! the "Built-in (on-device)" preset, tests it, and marks it ready.
//!
//! The work runs in a background task owned by the backend, so it keeps going when the user
//! leaves the onboarding step or Settings. Every change of the status is sent to all windows
//! as [`SPEECH_SETUP_EVENT`]; a window that opens later asks for the current status with
//! `get_speech_setup_status`.

use serde::Serialize;
use serde_json::json;
use tauri::{Emitter, Manager};

use super::model_setup::{self, ModelSetupState, SetupPhase, SetupStatus};
use crate::storage;
use crate::stt::models::{self, DownloadError, KnownModel};

/// Event with a [`SpeechSetupStatus`] payload.
pub const SPEECH_SETUP_EVENT: &str = "speech-setup:status";

/// What the Quick setup card shows (shared with Built-in AI, see `model_setup`).
pub type SpeechSetupStatus = SetupStatus;

/// Tauri state: the current status and the cancel switch of the running speech setup.
#[derive(Default)]
pub struct SpeechSetupState(pub ModelSetupState);

impl std::ops::Deref for SpeechSetupState {
    type Target = ModelSetupState;
    fn deref(&self) -> &ModelSetupState {
        &self.0
    }
}

const BUSY: &str = "A speech model download is already running";

fn emit(app: &tauri::AppHandle, status: &SpeechSetupStatus) {
    let _ = app.emit(SPEECH_SETUP_EVENT, status);
}

pub(crate) fn models_dir(app: &tauri::AppHandle) -> Result<std::path::PathBuf, String> {
    crate::data_location::app_data_dir(app)
        .map(|dir| models::models_dir_in(&dir))
        .map_err(|error| error.to_string())
}

/// Sets the models folder for the in-process engine and makes built-in presets match the
/// files on disk (called once at startup).
pub async fn init(app: &tauri::AppHandle) {
    let Ok(dir) = models_dir(app) else {
        return;
    };
    crate::stt::builtin::engine().set_models_dir(dir.clone());
    // Plan `language-model-suggestions`: the built-in speech server for Qwen3-ASR.
    let pid_file = dir
        .parent()
        .map(|data| data.join("llama-speech-server.pid"))
        .unwrap_or_else(|| dir.join("llama-speech-server.pid"));
    crate::llm::builtin::speech_server().set_paths(dir.clone(), pid_file);
    let installed = models::installed_pairs(&dir);
    let state = app.state::<storage::ConfigManager>();
    let Ok(mut config) = state.load().await else {
        return;
    };
    crate::stt::hardware::set_speech_backend_choice(&config.builtin_speech_backend);
    crate::llm::builtin::speech_server().set_backend_choice(&config.builtin_speech_backend);
    if config.reconcile_builtin_models(&installed) {
        tracing::info!("Built-in speech presets updated to match the installed models");
        if let Err(error) = state.save(&config).await {
            tracing::warn!("Failed to save the built-in speech presets: {error}");
        }
    }
    crate::stt::llama_asr::sync_with_config(&config);
}

#[tauri::command]
pub fn get_speech_setup_status(state: tauri::State<'_, SpeechSetupState>) -> SpeechSetupStatus {
    state.status()
}

/// One row of Settings → Speech → Built-in models.
#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SpeechModelInfo {
    pub id: String,
    /// The installed file when the model is installed, else the file a download gets.
    pub file_name: String,
    pub size_bytes: u64,
    pub installed: bool,
    /// Plan `faster-cantonese-models`: only an earlier version is installed; setting the model up
    /// again downloads the current one.
    pub update_available: bool,
}

impl SpeechModelInfo {
    /// The row of a catalog model: what is installed of it, or else what a download gets.
    pub fn new(
        id: &str,
        file_name: &str,
        size_bytes: u64,
        installed: &[models::InstalledModel],
    ) -> Self {
        match installed.iter().find(|model| model.id == id) {
            Some(model) => Self {
                id: id.to_string(),
                file_name: model.file_name.clone(),
                size_bytes: model.size_bytes,
                installed: true,
                update_available: model.update_available,
            },
            None => Self {
                id: id.to_string(),
                file_name: file_name.to_string(),
                size_bytes,
                installed: false,
                update_available: false,
            },
        }
    }
}

#[tauri::command]
pub fn list_speech_models(app: tauri::AppHandle) -> Result<Vec<SpeechModelInfo>, String> {
    let dir = models_dir(&app)?;
    let installed = models::installed_models(&dir);
    Ok(models::speech_catalog()
        .into_iter()
        .map(|model| SpeechModelInfo::new(model.id, model.file_name, model.size_bytes, &installed))
        .collect())
}

/// Plan `two-tab-speech`: the chip, memory and free disk space of this Mac, and the built-in models
/// the speech screens offer on it (see `stt::hardware::offer_models`).
#[tauri::command]
pub async fn get_speech_hardware(
    app: tauri::AppHandle,
) -> Result<crate::stt::hardware::HardwareCheck, String> {
    let dir = models_dir(&app)?;
    tauri::async_runtime::spawn_blocking(move || {
        let hardware = crate::stt::hardware::detect(&dir);
        let installed: Vec<String> = models::installed_models(&dir)
            .into_iter()
            .map(|model| model.id)
            .collect();
        let mut offer = crate::stt::hardware::offer_models(&hardware, &installed);
        // Plan `language-model-suggestions`: Qwen3-ASR runs in llama-server; a copy of Munia
        // built without it cannot offer it.
        if !crate::llm::builtin::speech_server().binary_available() {
            offer
                .models
                .retain(|model| !models::runs_in_llama_server(&model.id));
        }
        tracing::info!(
            "Speech hardware check: {:?} '{}' (gpu={:?}, vram={:?} MB), {} GB memory, {} MB free, offered {:?}",
            hardware.chip_kind,
            hardware.chip_name,
            hardware.gpu_name,
            hardware.vram_bytes.map(|bytes| bytes / (1024 * 1024)),
            hardware.memory_bytes / (1024 * 1024 * 1024),
            hardware.free_bytes / 1_000_000,
            offer
                .models
                .iter()
                .map(|m| m.id.as_str())
                .collect::<Vec<_>>()
        );
        crate::stt::hardware::HardwareCheck { hardware, offer }
    })
    .await
    .map_err(|error| error.to_string())
}

/// Deletes a model file. Built-in presets that used it move to another installed model or
/// are removed (see `AppConfig::reconcile_builtin_models`).
#[tauri::command]
pub async fn delete_speech_model(
    app: tauri::AppHandle,
    state: tauri::State<'_, storage::ConfigManager>,
    setup: tauri::State<'_, SpeechSetupState>,
    model_id: String,
) -> Result<(), String> {
    let status = setup.status();
    if status.running() && status.model_id.as_deref() == Some(model_id.as_str()) {
        return Err("This model is being set up right now".to_string());
    }
    let dir = models_dir(&app)?;
    state.with_models_editable(|| {
        if let Some(asr) = models::asr_model(&model_id) {
            // Plan `language-model-suggestions`: stop the speech server first, then delete both files
            // (and those of an earlier version, plan `faster-cantonese-models`).
            crate::llm::builtin::speech_server().stop();
            for file in asr.all_files() {
                models::delete_model(&dir, &file).map_err(|error| error.to_string())?;
            }
        } else {
            let model = models::known_model(&model_id).ok_or("Unknown speech model")?;
            crate::stt::builtin::engine().unload_path(&dir.join(model.file_name));
            models::delete_model(&dir, model).map_err(|error| error.to_string())?;
        }

        Ok(())
    })?;
    let mut config = state.load().await.map_err(|e| e.to_string())?;
    if config.reconcile_builtin_models(&models::installed_pairs(&dir)) {
        state.save(&config).await.map_err(|e| e.to_string())?;
        emit_speech_presets(&app, &config);
    }
    if status.model_id.as_deref() == Some(model_id.as_str()) && status.phase == SetupPhase::Ready {
        let cleared = setup.update(|status| *status = SpeechSetupStatus::default());
        emit(&app, &cleared);
    }
    Ok(())
}

fn emit_speech_presets(app: &tauri::AppHandle, config: &storage::AppConfig) {
    let _ = app.emit(
        "config:patch",
        json!({
            "speech_presets": config.speech_presets,
            "active_speech_preset_id": config.active_speech_preset_id,
        }),
    );
}

/// Starts Quick setup for a model (`large-v3-turbo` when `model_id` is empty). Returns at
/// once; progress arrives as [`SPEECH_SETUP_EVENT`].
#[tauri::command]
pub fn start_speech_setup(
    app: tauri::AppHandle,
    setup: tauri::State<'_, SpeechSetupState>,
    model_id: Option<String>,
) -> Result<(), String> {
    app.state::<storage::ConfigManager>()
        .with_models_editable(|| Ok(()))?;
    let model_id = model_id
        .filter(|id| !id.trim().is_empty())
        .unwrap_or_else(|| models::DEFAULT_MODEL_ID.to_string());
    let model = match models::asr_model(&model_id) {
        Some(asr) => SetupModel::LlamaServer(*asr),
        None => SetupModel::Whisper(*models::known_model(&model_id).ok_or("Unknown speech model")?),
    };
    let dir = models_dir(&app)?;
    let cancel = setup.begin_sized(model.id(), model.size_bytes(), BUSY)?;
    emit(&app, &setup.status());
    tracing::info!("Quick speech setup started for {}", model.id());

    tauri::async_runtime::spawn(async move {
        let result = run_setup(&app, &dir, model, cancel).await;
        let status = app.state::<SpeechSetupState>().finish(&result);
        match &result {
            Ok(_) => tracing::info!("Quick speech setup finished: {} is ready", model.id()),
            Err(error) => tracing::warn!("Quick speech setup for {} stopped: {error}", model.id()),
        }
        emit(&app, &status);
    });
    Ok(())
}

#[tauri::command]
pub fn cancel_speech_setup(setup: tauri::State<'_, SpeechSetupState>) -> bool {
    setup.cancel()
}

/// The model a setup installs: one Whisper file, or (plan `language-model-suggestions`) a
/// `llama-server` model with its audio projector.
#[derive(Debug, Clone, Copy)]
enum SetupModel {
    Whisper(KnownModel),
    LlamaServer(models::AsrModel),
}

impl SetupModel {
    fn id(&self) -> &'static str {
        match self {
            SetupModel::Whisper(model) => model.id,
            SetupModel::LlamaServer(model) => model.file.id,
        }
    }

    fn size_bytes(&self) -> u64 {
        match self {
            SetupModel::Whisper(model) => model.size_bytes,
            SetupModel::LlamaServer(model) => model.size_bytes(),
        }
    }

    /// The preset's `model_file`.
    fn file_name(&self) -> &'static str {
        match self {
            SetupModel::Whisper(model) => model.file_name,
            SetupModel::LlamaServer(model) => model.file.file_name,
        }
    }

    /// Every file with its URL, in download order.
    fn downloads(&self) -> Vec<(KnownModel, String)> {
        match self {
            SetupModel::Whisper(model) => vec![(
                *model,
                format!("{}/{}", models::MODEL_BASE_URL, model.file_name),
            )],
            SetupModel::LlamaServer(model) => model.downloads().to_vec(),
        }
    }
}

async fn run_setup(
    app: &tauri::AppHandle,
    dir: &std::path::Path,
    model: SetupModel,
    cancel: tokio::sync::watch::Receiver<bool>,
) -> Result<u32, DownloadError> {
    if matches!(model, SetupModel::LlamaServer(_))
        && !crate::llm::builtin::speech_server().binary_available()
    {
        // Nothing could run the model; say so before a download of gigabytes.
        return Err(DownloadError::ServerMissing);
    }
    let mut done_before = 0;
    for (file, url) in model.downloads() {
        model_setup::download_part_with_progress(
            app,
            |app| &app.state::<SpeechSetupState>().inner().0,
            SPEECH_SETUP_EVENT,
            dir,
            file,
            url,
            cancel.clone(),
            model_setup::ProgressSpan {
                done_before,
                total: model.size_bytes(),
            },
        )
        .await?;
        done_before += file.size_bytes;
    }

    let status = app
        .state::<SpeechSetupState>()
        .testing_sized(model.size_bytes());
    emit(app, &status);

    // Create the preset, then test it; select it only when the test passes.
    #[cfg(feature = "cloud-integration")]
    let hosting = app.try_state::<crate::relay_host::RelayHost>();
    #[cfg(feature = "cloud-integration")]
    let _transition = match hosting.as_ref() {
        Some(relay) => Some(relay.config_transition.lock().await),
        None => None,
    };
    let config_state = app.state::<storage::ConfigManager>();
    config_state
        .with_models_editable(|| Ok(()))
        .map_err(|reason| DownloadError::Io { reason })?;
    let mut config = config_state
        .load()
        .await
        .map_err(|error| DownloadError::Io {
            reason: error.to_string(),
        })?;
    let previous_active = config.active_speech_preset_id.clone();
    // Plan `faster-cantonese-models`: setting up a model with an earlier version on disk updates
    // it. The earlier files go once the current ones pass the test; when the test fails, the
    // presets stay on the earlier files that worked.
    let earlier = match model {
        SetupModel::LlamaServer(asr) => asr.installed_previous(dir),
        SetupModel::Whisper(_) => None,
    };
    let presets_before = config.speech_presets.clone();
    let preset = config.install_builtin_whisper(model.id(), model.file_name());
    let test = match model {
        SetupModel::Whisper(_) => crate::stt::builtin::self_test(&preset.model_file).await,
        SetupModel::LlamaServer(_) => match crate::stt::llama_asr::config_for(&preset) {
            Ok(asr) => crate::stt::llama_asr::self_test(&asr).await,
            Err(error) => Err(error),
        },
    };
    match &test {
        Ok(ms) => {
            tracing::info!("Built-in speech preset passed its test in {ms} ms");
            config.mark_speech_verified(&preset, storage::now_unix_ms());
            if let Some(earlier) = earlier {
                for file in [earlier.file, earlier.projector] {
                    if let Err(error) = models::delete_model(dir, &file) {
                        tracing::warn!("Could not delete the earlier {}: {error}", file.file_name);
                    }
                }
                tracing::info!("Updated {}; deleted its earlier files", model.id());
                config.reconcile_builtin_models(&models::installed_pairs(dir));
            }
        }
        Err(_) => {
            config.active_speech_preset_id = previous_active;
            if earlier.is_some() {
                config.speech_presets = presets_before;
            }
        }
    }
    config_state
        .save(&config)
        .await
        .map_err(|error| DownloadError::Io {
            reason: error.to_string(),
        })?;
    emit_speech_presets(app, &config);
    crate::stt::llama_asr::sync_with_config(&config);
    test.map_err(|reason| DownloadError::Load { reason })
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct BuiltinBackendInfo {
    pub platform: String,
    pub llama_engine: String,
    pub whisper_engine: String,
    pub devices: Vec<crate::llm::builtin::LlamaDevice>,
    pub auto_device_id: Option<String>,
    pub active_ai_device: String,
    pub active_speech_llama_device: String,
    pub active_whisper_device: String,
}

fn format_device_label(device: &crate::llm::builtin::LlamaDevice) -> String {
    let gb = ((device.total_mib as f64) / 1024.0).round().max(1.0) as u64;
    format!("{} · {} ({gb} GB)", device.id, device.description)
}

pub fn format_llama_backend_display(
    choice: &str,
    platform: &str,
    devices: &[crate::llm::builtin::LlamaDevice],
    auto_device_id: Option<&str>,
) -> String {
    let normalized = storage::normalize_builtin_backend(choice);
    if normalized == "cpu" {
        return "CPU".to_string();
    }
    if normalized == "auto" {
        return match platform {
            "windows" => match auto_device_id {
                Some(id) => devices
                    .iter()
                    .find(|d| d.id.eq_ignore_ascii_case(id))
                    .map(format_device_label)
                    .unwrap_or_else(|| id.to_string()),
                None => "CPU".to_string(),
            },
            "macos" => "Apple Metal GPU".to_string(),
            _ => "CPU".to_string(),
        };
    }
    devices
        .iter()
        .find(|d| d.id.eq_ignore_ascii_case(&normalized))
        .map(format_device_label)
        .unwrap_or(normalized)
}

pub fn format_whisper_backend_display(
    platform: &str,
    use_gpu: bool,
    gpu_device: i32,
    devices: &[crate::llm::builtin::LlamaDevice],
) -> String {
    if !use_gpu {
        return "CPU".to_string();
    }
    match platform {
        "macos" => "Apple Metal GPU".to_string(),
        "windows" => {
            let target = format!("Vulkan{gpu_device}");
            devices
                .iter()
                .find(|d| d.id.eq_ignore_ascii_case(&target))
                .map(format_device_label)
                .unwrap_or(target)
        }
        _ => "CPU".to_string(),
    }
}

pub fn build_builtin_backend_info(
    platform: &str,
    ai_choice: &str,
    speech_choice: &str,
    devices: Vec<crate::llm::builtin::LlamaDevice>,
    auto_device_id: Option<String>,
    whisper_use_gpu: bool,
    whisper_gpu_device: i32,
) -> BuiltinBackendInfo {
    let (llama_engine, whisper_engine) = match platform {
        "windows" => ("llama.cpp (Vulkan)", "whisper.cpp (Vulkan)"),
        "macos" => ("llama.cpp (Metal)", "whisper.cpp (Metal)"),
        _ => ("llama.cpp", "whisper.cpp (CPU)"),
    };
    let active_ai_device =
        format_llama_backend_display(ai_choice, platform, &devices, auto_device_id.as_deref());
    let active_speech_llama_device =
        format_llama_backend_display(speech_choice, platform, &devices, auto_device_id.as_deref());
    let active_whisper_device =
        format_whisper_backend_display(platform, whisper_use_gpu, whisper_gpu_device, &devices);
    BuiltinBackendInfo {
        platform: platform.to_string(),
        llama_engine: llama_engine.to_string(),
        whisper_engine: whisper_engine.to_string(),
        devices,
        auto_device_id,
        active_ai_device,
        active_speech_llama_device,
        active_whisper_device,
    }
}

#[tauri::command]
pub async fn get_builtin_backend_info(
    config_state: tauri::State<'_, storage::ConfigManager>,
) -> Result<BuiltinBackendInfo, String> {
    let config = config_state.load().await.map_err(|e| e.to_string())?;
    let devices = crate::llm::builtin::list_windows_vulkan_devices();
    #[cfg(target_os = "windows")]
    let auto_device_id = crate::llm::builtin::find_server_binary()
        .and_then(|binary| crate::llm::builtin::preferred_windows_vulkan_device(&binary));
    #[cfg(not(target_os = "windows"))]
    let auto_device_id: Option<String> = None;

    let platform = std::env::consts::OS;
    let normalized_speech = storage::normalize_builtin_backend(&config.builtin_speech_backend);
    crate::stt::hardware::set_speech_backend_choice(&normalized_speech);
    Ok(build_builtin_backend_info(
        platform,
        &config.builtin_ai_backend,
        &config.builtin_speech_backend,
        devices,
        auto_device_id,
        crate::stt::hardware::use_whisper_gpu(),
        crate::stt::hardware::whisper_gpu_device(),
    ))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn build_builtin_backend_info_formats_windows_auto_explicit_and_cpu() {
        let devices = vec![
            crate::llm::builtin::LlamaDevice {
                id: "Vulkan0".into(),
                description: "AMD Radeon(TM) Graphics".into(),
                total_mib: 512,
                free_mib: 450,
            },
            crate::llm::builtin::LlamaDevice {
                id: "Vulkan1".into(),
                description: "NVIDIA GeForce RTX 4090".into(),
                total_mib: 24_142,
                free_mib: 23_400,
            },
        ];

        let auto_info = build_builtin_backend_info(
            "windows",
            "auto",
            "auto",
            devices.clone(),
            Some("Vulkan1".into()),
            true,
            1,
        );
        assert_eq!(auto_info.llama_engine, "llama.cpp (Vulkan)");
        assert_eq!(auto_info.whisper_engine, "whisper.cpp (Vulkan)");
        assert_eq!(
            auto_info.active_ai_device,
            "Vulkan1 · NVIDIA GeForce RTX 4090 (24 GB)"
        );
        assert_eq!(
            auto_info.active_whisper_device,
            "Vulkan1 · NVIDIA GeForce RTX 4090 (24 GB)"
        );

        let cpu_info = build_builtin_backend_info(
            "windows",
            "cpu",
            "cpu",
            devices,
            Some("Vulkan1".into()),
            false,
            0,
        );
        assert_eq!(cpu_info.active_ai_device, "CPU");
        assert_eq!(cpu_info.active_speech_llama_device, "CPU");
        assert_eq!(cpu_info.active_whisper_device, "CPU");
    }
}
