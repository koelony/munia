use crate::app_detector::types::{BrowserAccessStatus, BrowserTarget};
use crate::app_detector::ContextDetectorHandle;
use crate::hotkey::{
    HotkeySupervisor, HotkeySupervisorSnapshot, HotkeySupervisorState, NativeHotkeyBinding,
    NativeHotkeyRuntime,
};
use crate::pipeline;
use crate::platform;
use crate::shortcut_gate::{ShortcutGate, ShortcutGateRequest, ShortcutGateState};
use crate::storage;
use crate::tray;
use crate::AskHotkeyCache;
use crate::HotkeyRegistrationError;
use crate::HotkeyRoleCache;
use serde::Serialize;
use std::sync::Arc;
use tauri::{Emitter, Manager};
use tauri_plugin_global_shortcut::GlobalShortcutExt;

#[tauri::command]
pub fn request_browser_access(
    detector: tauri::State<'_, ContextDetectorHandle>,
    target: BrowserTarget,
) -> BrowserAccessStatus {
    let status = crate::app_detector::platform::request_browser_access(target);
    detector.notify_focus_changed();
    status
}

#[derive(Debug, Clone, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub enum DiagnosticStatus {
    Ok,
    Warning,
    Error,
    NotApplicable,
    Checking,
}

#[derive(Debug, Clone, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct DiagnosticRow {
    pub id: String,
    pub status: DiagnosticStatus,
    pub message: String,
    pub action: Option<String>,
    pub last_checked_at: String,
}

#[derive(Debug, Clone, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct SystemDiagnosticsReport {
    pub checked_at: String,
    pub rows: Vec<DiagnosticRow>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
struct ProbeResult {
    ok: bool,
    message: String,
}

impl ProbeResult {
    fn ok(message: impl Into<String>) -> Self {
        Self {
            ok: true,
            message: message.into(),
        }
    }

    fn err(message: impl Into<String>) -> Self {
        Self {
            ok: false,
            message: message.into(),
        }
    }
}

#[derive(Debug, Clone, Serialize, PartialEq, Eq)]
pub struct HotkeyBindingStatus {
    pub value: String,
    pub valid: bool,
}

#[derive(Debug, Clone, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct HotkeyStatusError {
    pub code: String,
    pub message: String,
}

#[derive(Debug, Clone, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct HotkeyConflictRef {
    pub role: String,
    pub index: usize,
}

#[derive(Debug, Clone, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct HotkeyRoleStatus {
    pub role: String,
    pub index: usize,
    pub display: String,
    pub backend: String,
    pub valid: bool,
    pub conflict_with: Option<HotkeyConflictRef>,
    pub adapter: String,
    pub state: String,
    pub message: Option<String>,
    pub last_error: Option<HotkeyStatusError>,
}

#[derive(Debug, Clone, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct HotkeyCapability {
    pub platform: String,
    pub session_type: String,
    pub supports_global_hotkey: bool,
    pub supports_hold_mode: bool,
    pub supports_released_edge: bool,
    pub supports_side_specific_modifiers: bool,
    pub requires_accessibility_permission: bool,
    pub status_hint: Option<String>,
}

#[derive(Debug, Clone, Serialize, PartialEq, Eq)]
pub struct HotkeyStatus {
    pub dictation: HotkeyBindingStatus,
    pub ask: HotkeyBindingStatus,
    pub conflict: bool,
    pub registration_error: Option<String>,
    pub roles: Vec<HotkeyRoleStatus>,
    pub capability: HotkeyCapability,
}

pub(crate) const HOTKEY_REGISTRATION_SUPERSEDED_ERROR: &str = "hotkey registration superseded";

pub(crate) fn run_if_hotkey_generation_current<F>(
    supervisor: &HotkeySupervisor,
    generation: u64,
    register: F,
) -> Result<(), String>
where
    F: FnOnce() -> Result<(), String>,
{
    supervisor
        .run_if_current_generation(generation, register)
        .unwrap_or_else(|| Err(HOTKEY_REGISTRATION_SUPERSEDED_ERROR.to_string()))
}

pub(crate) fn register_configured_shortcuts(
    app: &tauri::AppHandle,
    config: &storage::AppConfig,
) -> Result<(), String> {
    register_configured_shortcuts_guarded(app, config)
}

pub(crate) fn register_configured_shortcuts_for_generation(
    app: &tauri::AppHandle,
    config: &storage::AppConfig,
    supervisor: &HotkeySupervisor,
    generation: u64,
) -> Result<(), String> {
    run_if_hotkey_generation_current(supervisor, generation, || {
        register_configured_shortcuts_guarded(app, config)
    })
}

fn register_configured_shortcuts_guarded(
    app: &tauri::AppHandle,
    config: &storage::AppConfig,
) -> Result<(), String> {
    let hotkeys = effective_hotkey_config(config);
    let plan =
        crate::hotkey::hotkey_registration_plan_from_config(&hotkeys).map_err(|e| e.to_string())?;

    crate::meeting::paused(app);
    app.global_shortcut()
        .unregister_all()
        .map_err(|e| e.to_string())?;

    // Plan `onboarding-shortcut-gate`: a registered global shortcut is swallowed by the OS, so
    // only the roles the gate allows are registered; the others reach the focused app.
    for registered in plan
        .global
        .iter()
        .filter(|registered| gate_allows_role(app, registered.role))
    {
        app.global_shortcut()
            .register(registered.shortcut)
            .map_err(|error| {
                format!(
                    "{} hotkey at index {} failed to register: {error}",
                    registered.role.as_str(),
                    registered.index
                )
            })?;
    }

    crate::meeting::reregister(app);
    if let Some(native_runtime) = app.try_state::<NativeHotkeyRuntime>() {
        // The Translate stop keys (plan `translate-pill-and-keys`) go to the same listener.
        let native_bindings: Vec<NativeHotkeyBinding> = plan
            .native
            .iter()
            .chain(plan.translate_stop.iter())
            .map(|registered| NativeHotkeyBinding {
                role: registered.role,
                index: registered.index,
                chord: registered.chord.clone(),
                release_on_key_up: crate::hotkey::windows_release_trigger(
                    registered.role,
                    &hotkeys.dictation_mode,
                ),
            })
            .collect();
        let handle = app.clone();
        let gate_handle = app.clone();
        let cancel_handle = app.clone();
        let role_gate_handle = app.clone();
        // True when no configured shortcut needs the key listener (none, or only Switch
        // language); the listener then only serves Switch language and Escape to cancel.
        let only_switch_language = plan
            .native
            .iter()
            .all(|registered| registered.role == crate::hotkey::HotkeyRole::SwitchLanguage);
        let recording_handle = app.clone();
        let matcher = crate::hotkey::listener::ChordMatcher::new(native_bindings)
            .with_recording_gate(Arc::new(move |role| {
                crate::hotkey::role_is_recording(&recording_handle, role)
            }));
        #[cfg(target_os = "windows")]
        let matcher = {
            let cards = app.clone();
            matcher
                .with_escape_card_gate(Arc::new(move || crate::hotkey::escape_card_visible(&cards)))
        };
        let gestures = crate::pipeline::hold::Gestures::default();
        #[cfg(any(feature = "dev-build", feature = "cloud-staging"))]
        let first_hold = std::sync::atomic::AtomicBool::new(true);
        let installed = native_runtime.install(
            matcher,
            // Switch language and the Translate stop keys only listen while a Translate
            // recording runs.
            Arc::new(move || {
                gate_handle
                    .try_state::<crate::pipeline::PipelineHandle>()
                    .is_some_and(|pipeline| pipeline.is_translate_recording())
            }),
            // Escape cancels only while a run is active; otherwise it is left alone.
            Some(Arc::new(move || crate::hotkey::escape_gate(&cancel_handle))),
            // During onboarding only the page's roles are live; the rest pass through.
            Some(Arc::new(move |role| {
                gate_allows_role(&role_gate_handle, role)
            })),
            // Plan `typing-speed-and-nudge`: typed keystrokes count towards typing speed.
            app.try_state::<crate::speed_stats::SpeedStats>()
                .map(|stats| crate::speed_stats::keystroke_observer(stats.inner().clone())),
            Arc::new(move |event| {
                if let Some(edge) = event.hold {
                    // Report routing once per installation, off the event tap thread.
                    #[cfg(any(feature = "dev-build", feature = "cloud-staging"))]
                    if first_hold.swap(false, std::sync::atomic::Ordering::Relaxed) {
                        tauri::async_runtime::spawn(async {
                            tracing::info!(target: "munia_lib::pipeline::hold", "Native listener routed its first hold");
                        });
                    }
                    gestures.edge(&handle, event.index, edge);
                } else if event.stop_only {
                    crate::hotkey::stop_ordered_recording(&handle, event.role);
                } else {
                    crate::hotkey::handle_hotkey_role_event(
                        handle.clone(),
                        event.role,
                        event.state,
                    );
                }
            }),
        );
        #[cfg(any(feature = "dev-build", feature = "cloud-staging"))]
        if hotkeys
            .hold_shortcuts
            .iter()
            .any(|slot| slot.binding.is_some())
        {
            tracing::info!(
                target: "munia_lib::pipeline::hold",
                installed = installed.is_ok(),
                allowed = gate_allows_role(app, crate::hotkey::HotkeyRole::Hold),
                raw = hotkeys.hold_shortcuts[0].binding.is_some(),
                polished = hotkeys.hold_shortcuts[1].binding.is_some(),
                "Native hold listener registration"
            );
        }
        match installed {
            Ok(()) => {
                for registered in &plan.native {
                    tracing::info!(
                        "registered native chord {} for {} hotkey at index {}",
                        registered.display,
                        registered.role.as_str(),
                        registered.index
                    );
                }
                if !plan.translate_stop.is_empty() {
                    tracing::info!(
                        "registered {} Translate stop key chord(s)",
                        plan.translate_stop.len()
                    );
                }
            }
            // When only Switch language and Escape need the key listener, a failed listener
            // (no Accessibility permission yet) must not take the other shortcuts down.
            Err(error) if only_switch_language => {
                tracing::warn!(
                    "Switch language shortcut and Escape to cancel are not active: {}",
                    error
                );
            }
            Err(error) => return Err(error),
        }
    }

    if let Some(role_cache) = app.try_state::<HotkeyRoleCache>() {
        *role_cache.0.lock().unwrap_or_else(|e| e.into_inner()) = plan;
    }

    Ok(())
}

/// The gate check without logging (registration asks for every binding, not for a press).
fn gate_allows_role(app: &tauri::AppHandle, role: crate::hotkey::HotkeyRole) -> bool {
    app.try_state::<ShortcutGateState>()
        .is_none_or(|gate| gate.allows(role))
}

/// Registers the global shortcuts again so only the roles the gate allows are registered.
/// Skipped while shortcuts are paused (recording a shortcut) or not installed: the next
/// registration applies the gate anyway. Runs under the supervisor's generation guard, so it
/// cannot race a pause.
fn sync_global_shortcuts_with_gate(app: &tauri::AppHandle) {
    let (Some(supervisor), Some(role_cache)) = (
        app.try_state::<HotkeySupervisor>(),
        app.try_state::<HotkeyRoleCache>(),
    ) else {
        return;
    };
    let snapshot = supervisor.snapshot();
    if snapshot.state != HotkeySupervisorState::Installed {
        return;
    }
    let plan = role_cache
        .0
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .clone();
    let _ = supervisor.run_if_current_generation(snapshot.generation, || {
        if let Err(error) = app.global_shortcut().unregister_all() {
            tracing::warn!("Shortcut gate: could not unregister global shortcuts: {error}");
            return;
        }
        for registered in plan
            .global
            .iter()
            .filter(|registered| gate_allows_role(app, registered.role))
        {
            if let Err(error) = app.global_shortcut().register(registered.shortcut) {
                tracing::warn!(
                    "Shortcut gate: {} hotkey at index {} failed to register: {error}",
                    registered.role.as_str(),
                    registered.index
                );
            }
        }
        crate::meeting::reregister(app);
    });
}

/// Plan `onboarding-shortcut-gate`: the onboarding page says which shortcut roles may run
/// (`"all"` once onboarding is finished, or a list such as `["translate", "switchLanguage"]`).
/// A run whose role the new gate refuses is cancelled like Escape cancels it.
#[tauri::command]
pub fn set_shortcut_gate(
    app: tauri::AppHandle,
    gate_state: tauri::State<'_, ShortcutGateState>,
    allowed: ShortcutGateRequest,
) -> Result<(), String> {
    let gate = ShortcutGate::from_request(allowed)?;
    let previous = gate_state.set(gate.clone());
    if previous == gate {
        return Ok(());
    }
    #[cfg(target_os = "windows")]
    if let Some(runtime) = app.try_state::<NativeHotkeyRuntime>() {
        runtime.refresh_navigation_prefixes();
    }
    if let Some(pipeline) = app.try_state::<crate::pipeline::PipelineHandle>() {
        pipeline.dismiss_tutorial_selection();
    }
    tracing::info!("Shortcut gate: {}", gate.describe());
    if let Some(role) =
        crate::shortcut_gate::run_to_cancel(&gate, crate::hotkey::active_run_role(&app))
    {
        tracing::info!(
            "Shortcut gate: cancelling the active {} run (its page was left)",
            role.as_str()
        );
        // Stopping audio capture may take a moment, so not on the calling thread.
        let handle = app.clone();
        tauri::async_runtime::spawn_blocking(move || crate::hotkey::cancel_run(&handle, role));
    }
    sync_global_shortcuts_with_gate(&app);
    Ok(())
}

fn effective_hotkey_config(config: &storage::AppConfig) -> storage::HotkeyConfig {
    let typed_dictation = config.hotkeys.dictation.to_hotkey_string();
    let typed_ask = config
        .hotkeys
        .ask
        .as_ref()
        .and_then(storage::ShortcutBinding::to_hotkey_string);
    let ask_matches = typed_ask
        .as_deref()
        .map(|value| value == config.ask_hotkey)
        .unwrap_or_else(|| config.ask_hotkey.is_empty());

    if typed_dictation.as_deref() != Some(config.hotkey.as_str())
        || !ask_matches
        || config.hotkeys.dictation_mode != config.hotkey_mode
    {
        let mut hotkeys = storage::HotkeyConfig::from_legacy(
            &config.hotkey,
            &config.ask_hotkey,
            &config.hotkey_mode,
        );
        hotkeys.switch_language = config.hotkeys.switch_language.clone();
        return hotkeys;
    }

    let mut hotkeys = config.hotkeys.clone();
    replace_effective_primary(
        &mut hotkeys.dictation_bindings,
        Some(hotkeys.dictation.clone()),
    );
    replace_effective_primary(&mut hotkeys.ask_bindings, hotkeys.ask.clone());
    replace_effective_primary(&mut hotkeys.translate_bindings, hotkeys.translate.clone());
    hotkeys
}

fn replace_effective_primary(
    bindings: &mut Vec<storage::ShortcutBinding>,
    primary: Option<storage::ShortcutBinding>,
) {
    let current = bindings.first();
    if current == primary.as_ref() {
        return;
    }
    match (bindings.first_mut(), primary) {
        (Some(current), Some(primary)) => *current = primary,
        (None, Some(primary)) => bindings.push(primary),
        (_, None) => bindings.clear(),
    }
}

#[cfg(test)]
fn hotkey_status_for(
    config: &storage::AppConfig,
    registration_error: Option<String>,
) -> HotkeyStatus {
    hotkey_status_for_with_capability(config, registration_error, platform::capabilities())
}

fn hotkey_capability_for(caps: &platform::PlatformCapabilities) -> HotkeyCapability {
    let is_linux_wayland = caps.os == "linux" && caps.session_type == "wayland";
    let supports_native_single_key = matches!(caps.os.as_str(), "macos" | "windows");
    HotkeyCapability {
        platform: caps.os.clone(),
        session_type: caps.session_type.clone(),
        supports_global_hotkey: !is_linux_wayland,
        supports_hold_mode: !is_linux_wayland,
        supports_released_edge: !is_linux_wayland || supports_native_single_key,
        supports_side_specific_modifiers: supports_native_single_key,
        requires_accessibility_permission: caps.os == "macos",
        status_hint: is_linux_wayland.then(|| "linuxWaylandLimited".to_string()),
    }
}

struct HotkeyRoleStatusContext<'a> {
    validation_error: Option<&'a crate::hotkey::HotkeyPairError>,
    registration_error: Option<&'a str>,
    supervisor: Option<&'a HotkeySupervisorSnapshot>,
    capability: &'a HotkeyCapability,
}

fn hotkey_role_status(
    role: &str,
    index: usize,
    binding: Option<&storage::ShortcutBinding>,
    conflict_with: Option<HotkeyConflictRef>,
    context: &HotkeyRoleStatusContext<'_>,
) -> HotkeyRoleStatus {
    let Some(binding) = binding else {
        return HotkeyRoleStatus {
            role: role.to_string(),
            index,
            display: String::new(),
            backend: "unavailable".to_string(),
            valid: true,
            conflict_with: None,
            adapter: "unavailable".to_string(),
            state: "disabled".to_string(),
            message: None,
            last_error: None,
        };
    };
    let adapter = if crate::hotkey::native_chord_from_binding(binding, &context.capability.platform)
        .is_some()
    {
        "nativeHook"
    } else {
        "tauriGlobalShortcut"
    };
    let display = binding
        .to_hotkey_string()
        .unwrap_or_else(|| binding.primary.clone());
    let valid = crate::hotkey::binding_is_valid_for_platform(binding, &context.capability.platform)
        && conflict_with.is_none();
    let status = |adapter: &str,
                  state: &str,
                  message: Option<String>,
                  last_error: Option<HotkeyStatusError>| HotkeyRoleStatus {
        role: role.to_string(),
        index,
        display: display.clone(),
        backend: adapter.to_string(),
        valid,
        conflict_with: conflict_with.clone(),
        adapter: adapter.to_string(),
        state: state.to_string(),
        message,
        last_error,
    };

    if let Some(error) = context.validation_error {
        return status(
            adapter,
            "failed",
            Some(error.to_string()),
            Some(HotkeyStatusError {
                code: if error.is_conflict() {
                    "conflict".to_string()
                } else {
                    "invalidBinding".to_string()
                },
                message: error.to_string(),
            }),
        );
    }

    if !valid {
        return status(
            adapter,
            "failed",
            Some("Invalid shortcut binding".to_string()),
            Some(HotkeyStatusError {
                code: "invalidBinding".to_string(),
                message: "Invalid shortcut binding".to_string(),
            }),
        );
    }

    if let Some(snapshot) = context.supervisor {
        if snapshot.state == HotkeySupervisorState::Starting {
            return status(
                adapter,
                "starting",
                snapshot.last_error.clone(),
                snapshot.last_error.as_ref().map(|error| HotkeyStatusError {
                    code: "registrationFailed".to_string(),
                    message: error.clone(),
                }),
            );
        }

        if snapshot.state == HotkeySupervisorState::Disabled {
            return status("unavailable", "disabled", None, None);
        }
    }

    if let Some(error) = context.registration_error {
        return status(
            adapter,
            "failed",
            Some(error.to_string()),
            Some(HotkeyStatusError {
                code: "registrationFailed".to_string(),
                message: error.to_string(),
            }),
        );
    }

    status(
        adapter,
        "installed",
        context.capability.status_hint.clone(),
        None,
    )
}

#[cfg(test)]
fn hotkey_status_for_with_capability(
    config: &storage::AppConfig,
    registration_error: Option<String>,
    caps: platform::PlatformCapabilities,
) -> HotkeyStatus {
    hotkey_status_for_with_capability_and_supervisor(config, registration_error, caps, None)
}

fn hotkey_status_for_with_capability_and_supervisor(
    config: &storage::AppConfig,
    registration_error: Option<String>,
    caps: platform::PlatformCapabilities,
    supervisor: Option<HotkeySupervisorSnapshot>,
) -> HotkeyStatus {
    let hotkeys = effective_hotkey_config(config);
    let dictation_value = hotkeys
        .dictation
        .to_hotkey_string()
        .unwrap_or_else(|| config.hotkey.clone());
    let ask_value = hotkeys
        .ask
        .as_ref()
        .and_then(storage::ShortcutBinding::to_hotkey_string)
        .unwrap_or_else(|| config.ask_hotkey.clone());
    let validation_result = crate::hotkey::validate_hotkey_config_for_platform(&hotkeys, &caps.os);
    let validation_error = validation_result.as_ref().err();
    let capability = hotkey_capability_for(&caps);
    let supervisor_error = supervisor
        .as_ref()
        .and_then(|state| state.last_error.clone());
    let effective_registration_error = registration_error.or(supervisor_error);
    let registration_error_ref = effective_registration_error.as_deref();
    let supervisor_ref = supervisor.as_ref();
    let role_context = HotkeyRoleStatusContext {
        validation_error,
        registration_error: registration_error_ref,
        supervisor: supervisor_ref,
        capability: &capability,
    };
    let mut role_bindings: Vec<(&str, usize, Option<&storage::ShortcutBinding>)> = Vec::new();
    role_bindings.extend(
        hotkeys
            .dictation_bindings
            .iter()
            .enumerate()
            .map(|(index, binding)| {
                (
                    crate::hotkey::HotkeyRole::Dictation.as_str(),
                    index,
                    Some(binding),
                )
            }),
    );
    if hotkeys.ask_bindings.is_empty() {
        role_bindings.push((crate::hotkey::HotkeyRole::Ask.as_str(), 0, None));
    } else {
        role_bindings.extend(
            hotkeys
                .ask_bindings
                .iter()
                .enumerate()
                .map(|(index, binding)| {
                    (
                        crate::hotkey::HotkeyRole::Ask.as_str(),
                        index,
                        Some(binding),
                    )
                }),
        );
    }
    if hotkeys.translate_bindings.is_empty() {
        role_bindings.push((
            crate::hotkey::HotkeyRole::TranslateSelection.as_str(),
            0,
            None,
        ));
    } else {
        role_bindings.extend(hotkeys.translate_bindings.iter().enumerate().map(
            |(index, binding)| {
                (
                    crate::hotkey::HotkeyRole::TranslateSelection.as_str(),
                    index,
                    Some(binding),
                )
            },
        ));
    }
    role_bindings.extend([
        (
            crate::hotkey::HotkeyRole::EditSelection.as_str(),
            0,
            hotkeys.edit_selection.as_ref(),
        ),
        (
            crate::hotkey::HotkeyRole::SwitchScene.as_str(),
            0,
            hotkeys.switch_scene.as_ref(),
        ),
        (
            crate::hotkey::HotkeyRole::OpenApp.as_str(),
            0,
            hotkeys.open_app.as_ref(),
        ),
    ]);
    let roles = role_bindings
        .iter()
        .enumerate()
        .map(|(position, (role, index, binding))| {
            let conflict_with = binding.and_then(|binding| {
                let value = binding.to_hotkey_string()?;
                role_bindings.iter().enumerate().find_map(
                    |(other_position, (other_role, other_index, other_binding))| {
                        if position == other_position {
                            return None;
                        }
                        let other_value = other_binding.as_ref().copied()?.to_hotkey_string()?;
                        crate::hotkey::hotkeys_conflict(&value, &other_value).then(|| {
                            HotkeyConflictRef {
                                role: (*other_role).to_string(),
                                index: *other_index,
                            }
                        })
                    },
                )
            });
            hotkey_role_status(role, *index, *binding, conflict_with, &role_context)
        })
        .collect();

    HotkeyStatus {
        dictation: HotkeyBindingStatus {
            value: dictation_value,
            valid: crate::hotkey::binding_is_valid_for_platform(&hotkeys.dictation, &caps.os),
        },
        ask: HotkeyBindingStatus {
            value: ask_value,
            valid: hotkeys.ask.is_none()
                || hotkeys.ask.as_ref().is_some_and(|binding| {
                    crate::hotkey::binding_is_valid_for_platform(binding, &caps.os)
                }),
        },
        conflict: validation_result
            .as_ref()
            .err()
            .is_some_and(|error| error.is_conflict()),
        registration_error: effective_registration_error,
        roles,
        capability,
    }
}

fn diagnostic_row(
    id: &str,
    status: DiagnosticStatus,
    message: impl Into<String>,
    action: Option<&str>,
    checked_at: &str,
) -> DiagnosticRow {
    DiagnosticRow {
        id: id.to_string(),
        status,
        message: message.into(),
        action: action.map(str::to_string),
        last_checked_at: checked_at.to_string(),
    }
}

fn microphone_diagnostic_row(probe: ProbeResult, checked_at: &str) -> DiagnosticRow {
    let (status, action) = if probe.ok {
        (DiagnosticStatus::Ok, None)
    } else {
        (DiagnosticStatus::Error, Some("openSystemSoundSettings"))
    };
    diagnostic_row("microphone", status, probe.message, action, checked_at)
}

fn accessibility_diagnostic_row(
    config: &storage::AppConfig,
    caps: &platform::PlatformCapabilities,
    trusted: bool,
    checked_at: &str,
) -> DiagnosticRow {
    if !config_requires_accessibility_permission(config, caps) {
        return diagnostic_row(
            "accessibility",
            DiagnosticStatus::NotApplicable,
            "Not required for the current output mode",
            None,
            checked_at,
        );
    }

    if trusted {
        diagnostic_row(
            "accessibility",
            DiagnosticStatus::Ok,
            "Accessibility permission is granted",
            None,
            checked_at,
        )
    } else {
        diagnostic_row(
            "accessibility",
            DiagnosticStatus::Error,
            "Accessibility permission is required for the Fn shortcut or keyboard output",
            Some("openAccessibilitySettings"),
            checked_at,
        )
    }
}

fn config_requires_accessibility_permission(
    config: &storage::AppConfig,
    caps: &platform::PlatformCapabilities,
) -> bool {
    if caps.os != "macos" {
        return false;
    }

    config.output_mode == "keyboard" || config_uses_macos_native_hotkey(config)
}

/// Any binding that goes through the macOS event tap needs Accessibility permission.
fn config_uses_macos_native_hotkey(config: &storage::AppConfig) -> bool {
    let hotkeys = effective_hotkey_config(config);
    crate::hotkey::hotkey_registration_plan_from_config_for_platform(&hotkeys, "macos")
        .map(|plan| !plan.native.is_empty())
        .unwrap_or(false)
}

fn hotkey_diagnostic_row(
    status: HotkeyStatus,
    caps: &platform::PlatformCapabilities,
    checked_at: &str,
) -> DiagnosticRow {
    if status.roles.iter().any(|role| role.state == "starting") {
        return diagnostic_row(
            "hotkey",
            DiagnosticStatus::Checking,
            "Global hotkeys are being registered",
            None,
            checked_at,
        );
    }

    if let Some(error) = status.registration_error {
        return diagnostic_row(
            "hotkey",
            DiagnosticStatus::Error,
            error,
            Some("reviewHotkeys"),
            checked_at,
        );
    }

    if status.conflict {
        return diagnostic_row(
            "hotkey",
            DiagnosticStatus::Error,
            "Dictation and Ask hotkeys conflict",
            Some("reviewHotkeys"),
            checked_at,
        );
    }

    if !status.dictation.valid || !status.ask.valid {
        return diagnostic_row(
            "hotkey",
            DiagnosticStatus::Error,
            "One or more hotkeys are invalid",
            Some("reviewHotkeys"),
            checked_at,
        );
    }

    if !caps.global_hotkey_reliable {
        return diagnostic_row(
            "hotkey",
            DiagnosticStatus::Warning,
            "Global hotkeys may be limited in this desktop session",
            None,
            checked_at,
        );
    }

    diagnostic_row(
        "hotkey",
        DiagnosticStatus::Ok,
        "Global hotkeys are configured",
        None,
        checked_at,
    )
}

fn clipboard_diagnostic_row(probe: ProbeResult, checked_at: &str) -> DiagnosticRow {
    let (status, action) = if probe.ok {
        (DiagnosticStatus::Ok, None)
    } else {
        (DiagnosticStatus::Error, Some("retryDiagnostics"))
    };
    let message = if probe.ok {
        format!("{} (text-only restore)", probe.message)
    } else {
        probe.message
    };
    diagnostic_row("clipboard", status, message, action, checked_at)
}

fn insertion_diagnostic_row(
    config: &storage::AppConfig,
    caps: &platform::PlatformCapabilities,
    checked_at: &str,
) -> DiagnosticRow {
    let uses_clipboard_paste = config.insertion_strategy == "clipboardPaste"
        || (config.insertion_strategy == "auto" && config.output_mode == "clipboard");
    let uses_keyboard = config.insertion_strategy == "keyboard"
        || config.insertion_strategy == "windowsSendInput"
        || (config.insertion_strategy == "auto" && config.output_mode == "keyboard");

    if uses_clipboard_paste && !caps.clipboard_auto_paste_reliable {
        return diagnostic_row(
            "insertion",
            DiagnosticStatus::Warning,
            "Clipboard paste automation may fall back to copy-only",
            None,
            checked_at,
        );
    }

    if uses_keyboard && !caps.keyboard_output_reliable {
        return diagnostic_row(
            "insertion",
            DiagnosticStatus::Warning,
            "Keyboard output may be limited in this desktop session",
            None,
            checked_at,
        );
    }

    diagnostic_row(
        "insertion",
        DiagnosticStatus::Ok,
        "Text insertion mode is compatible",
        None,
        checked_at,
    )
}

fn platform_diagnostic_row(
    caps: &platform::PlatformCapabilities,
    checked_at: &str,
) -> DiagnosticRow {
    if caps.os == "linux" && caps.session_type == "wayland" {
        return diagnostic_row(
            "platform",
            DiagnosticStatus::Warning,
            "Linux Wayland can restrict global shortcuts and input automation",
            None,
            checked_at,
        );
    }

    diagnostic_row(
        "platform",
        DiagnosticStatus::Ok,
        format!("{} / {}", caps.os, caps.session_type),
        None,
        checked_at,
    )
}

fn build_system_diagnostics_report(
    config: &storage::AppConfig,
    caps: platform::PlatformCapabilities,
    hotkey_status: HotkeyStatus,
    accessibility_trusted: bool,
    microphone_probe: ProbeResult,
    clipboard_probe: ProbeResult,
    checked_at: &str,
) -> SystemDiagnosticsReport {
    let rows = vec![
        microphone_diagnostic_row(microphone_probe, checked_at),
        accessibility_diagnostic_row(config, &caps, accessibility_trusted, checked_at),
        hotkey_diagnostic_row(hotkey_status, &caps, checked_at),
        clipboard_diagnostic_row(clipboard_probe, checked_at),
        insertion_diagnostic_row(config, &caps, checked_at),
        platform_diagnostic_row(&caps, checked_at),
    ];

    SystemDiagnosticsReport {
        checked_at: checked_at.to_string(),
        rows,
    }
}

/// Check that the microphone chosen in Settings (or the system default) can be opened.
/// `requested` is the saved `input_device`; a missing device falls back to the default,
/// the same way recording does.
fn probe_microphone_input(requested: Option<&str>) -> ProbeResult {
    use cpal::traits::DeviceTrait;

    let host = cpal::default_host();
    let resolved = match crate::audio::resolve_input_device(&host, requested) {
        Ok(resolved) => resolved,
        Err(_) => return ProbeResult::err("No default microphone input was found"),
    };

    match resolved.device.default_input_config() {
        Ok(config) => {
            let mut message = format!("{} / {} Hz", resolved.name, config.sample_rate().0);
            if resolved.requested_device_missing {
                message.push_str(&format!(
                    " (selected microphone \"{}\" not found, using system default)",
                    requested.unwrap_or_default().trim()
                ));
            }
            ProbeResult::ok(message)
        }
        Err(error) => ProbeResult::err(format!("Microphone input is unavailable: {error}")),
    }
}

fn probe_clipboard_write_restore() -> ProbeResult {
    let mut clipboard = match arboard::Clipboard::new() {
        Ok(clipboard) => clipboard,
        Err(error) => return ProbeResult::err(format!("Clipboard is unavailable: {error}")),
    };

    let Ok(original_text) = clipboard.get_text() else {
        return ProbeResult::ok("Clipboard is available");
    };

    let sentinel = format!(
        "munia-diagnostic-{}",
        chrono::Utc::now().timestamp_nanos_opt().unwrap_or_default()
    );
    if let Err(error) = clipboard.set_text(sentinel.clone()) {
        return ProbeResult::err(format!("Clipboard write failed: {error}"));
    }

    let read_back = clipboard.get_text().unwrap_or_default();
    let restore_result = clipboard.set_text(original_text);

    if let Err(error) = restore_result {
        return ProbeResult::err(format!("Clipboard restore failed: {error}"));
    }

    if read_back == sentinel {
        ProbeResult::ok("Clipboard write and text restore succeeded")
    } else {
        ProbeResult::err("Clipboard write verification failed")
    }
}

fn current_diagnostics_timestamp() -> String {
    chrono::Local::now().format("%Y-%m-%dT%H:%M:%S").to_string()
}

#[tauri::command]
pub fn refresh_tray_labels(app: tauri::AppHandle) -> Result<(), String> {
    tray::refresh_tray(&app);
    Ok(())
}

#[tauri::command]
pub fn check_accessibility_permission() -> bool {
    pipeline::is_accessibility_trusted()
}

#[tauri::command]
pub fn request_accessibility_permission() -> bool {
    pipeline::request_accessibility_permission()
}

#[derive(serde::Serialize)]
#[serde(rename_all = "camelCase")]
pub struct DesktopCapabilities {
    #[serde(flatten)]
    platform: platform::PlatformCapabilities,
    #[cfg(feature = "cloud-integration")]
    relay_dev: bool,
    #[cfg(feature = "cloud-integration")]
    account_dev: bool,
    #[cfg(feature = "cloud-integration")]
    default_device_name: Option<String>,
}

#[cfg(feature = "cloud-integration")]
fn default_device_name() -> Option<String> {
    #[cfg(target_os = "macos")]
    let name = std::process::Command::new("/usr/sbin/scutil")
        .args(["--get", "ComputerName"])
        .output()
        .ok()
        .filter(|output| output.status.success())
        .and_then(|output| String::from_utf8(output.stdout).ok());

    #[cfg(target_os = "windows")]
    let name = std::env::var("COMPUTERNAME").ok();

    #[cfg(target_os = "linux")]
    let name = std::fs::read_to_string("/proc/sys/kernel/hostname").ok();

    #[cfg(not(any(target_os = "macos", target_os = "windows", target_os = "linux")))]
    let name: Option<String> = None;

    name.map(|value| value.trim().to_owned())
        .filter(|value| !value.is_empty())
}

#[tauri::command]
pub fn get_platform_capabilities() -> DesktopCapabilities {
    DesktopCapabilities {
        platform: platform::capabilities(),
        #[cfg(feature = "cloud-integration")]
        relay_dev: true,
        #[cfg(feature = "cloud-integration")]
        account_dev: true,
        #[cfg(feature = "cloud-integration")]
        default_device_name: default_device_name(),
    }
}

#[tauri::command]
pub fn get_hotkey_registration_error(
    state: tauri::State<'_, HotkeyRegistrationError>,
) -> Option<String> {
    state.0.lock().unwrap_or_else(|e| e.into_inner()).clone()
}

#[tauri::command]
pub async fn get_hotkey_status(
    config_state: tauri::State<'_, storage::ConfigManager>,
    hotkey_error: tauri::State<'_, HotkeyRegistrationError>,
    hotkey_supervisor: tauri::State<'_, HotkeySupervisor>,
) -> Result<HotkeyStatus, String> {
    let config = config_state.load().await.map_err(|e| e.to_string())?;
    let registration_error = hotkey_error
        .0
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .clone();
    Ok(hotkey_status_for_with_capability_and_supervisor(
        &config,
        registration_error,
        platform::capabilities(),
        Some(hotkey_supervisor.snapshot()),
    ))
}

#[tauri::command]
pub async fn get_system_diagnostics(
    config_state: tauri::State<'_, storage::ConfigManager>,
    hotkey_error: tauri::State<'_, HotkeyRegistrationError>,
    hotkey_supervisor: tauri::State<'_, HotkeySupervisor>,
) -> Result<SystemDiagnosticsReport, String> {
    let config = config_state.load().await.map_err(|e| e.to_string())?;
    let registration_error = hotkey_error
        .0
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .clone();
    let caps = platform::capabilities();
    let hotkey_status = hotkey_status_for_with_capability_and_supervisor(
        &config,
        registration_error,
        caps.clone(),
        Some(hotkey_supervisor.snapshot()),
    );
    let accessibility_trusted = pipeline::is_accessibility_trusted();
    let checked_at = current_diagnostics_timestamp();

    Ok(build_system_diagnostics_report(
        &config,
        caps,
        hotkey_status,
        accessibility_trusted,
        probe_microphone_input(Some(config.input_device.as_str())),
        probe_clipboard_write_restore(),
        &checked_at,
    ))
}

#[tauri::command]
pub async fn update_hotkey(
    app: tauri::AppHandle,
    config_state: tauri::State<'_, storage::ConfigManager>,
    hotkey_error: tauri::State<'_, HotkeyRegistrationError>,
    hotkey_supervisor: tauri::State<'_, HotkeySupervisor>,
    hotkey: String,
) -> Result<(), String> {
    let previous = config_state.load().await.map_err(|e| e.to_string())?;
    let mut config = previous.clone();
    let binding = storage::ShortcutBinding::from_hotkey(&hotkey)
        .ok_or_else(|| format!("Invalid hotkey: {hotkey}"))?;
    if let Some(primary) = config.hotkeys.dictation_bindings.first_mut() {
        *primary = binding.clone();
    } else {
        config.hotkeys.dictation_bindings.push(binding.clone());
    }
    config.hotkeys.dictation = binding;
    config.hotkey = hotkey;
    config.normalize_values();

    let generation = hotkey_supervisor.wake_for_settings_change();
    if let Err(error) = crate::commands::config::refresh_hotkey_runtime_with_rollback(
        &previous,
        &config,
        |candidate| register_configured_shortcuts(&app, candidate),
    ) {
        if let Some(rollback_error) = error.rollback_error {
            hotkey_supervisor.record_registration_failure(generation, rollback_error.clone());
            *hotkey_error.0.lock().unwrap_or_else(|e| e.into_inner()) = Some(rollback_error);
        } else {
            hotkey_supervisor.record_registration_success(generation);
            *hotkey_error.0.lock().unwrap_or_else(|e| e.into_inner()) = None;
        }
        return Err(error.registration_error);
    }
    hotkey_supervisor.record_registration_success(generation);
    *hotkey_error.0.lock().unwrap_or_else(|e| e.into_inner()) = None;

    if let Err(error) = config_state.save(&config).await.map_err(|e| e.to_string()) {
        let rollback_generation = hotkey_supervisor.wake_for_settings_change();
        if let Err(rollback_error) = register_configured_shortcuts(&app, &previous) {
            hotkey_supervisor
                .record_registration_failure(rollback_generation, rollback_error.clone());
            *hotkey_error.0.lock().unwrap_or_else(|e| e.into_inner()) = Some(rollback_error);
        } else {
            hotkey_supervisor.record_registration_success(rollback_generation);
            *hotkey_error.0.lock().unwrap_or_else(|e| e.into_inner()) = None;
        }
        return Err(error);
    }

    Ok(())
}

#[tauri::command]
pub async fn update_ask_hotkey(
    app: tauri::AppHandle,
    config_state: tauri::State<'_, storage::ConfigManager>,
    hotkey_error: tauri::State<'_, HotkeyRegistrationError>,
    hotkey_supervisor: tauri::State<'_, HotkeySupervisor>,
    ask_cache: tauri::State<'_, AskHotkeyCache>,
    hotkey: String,
) -> Result<(), String> {
    let previous = config_state.load().await.map_err(|e| e.to_string())?;
    let mut config = previous.clone();
    if hotkey.trim().is_empty() {
        config.hotkeys.ask_bindings.clear();
        config.hotkeys.ask = None;
    } else {
        let binding = storage::ShortcutBinding::from_hotkey(&hotkey)
            .ok_or_else(|| format!("Invalid Ask hotkey: {hotkey}"))?;
        if let Some(primary) = config.hotkeys.ask_bindings.first_mut() {
            *primary = binding.clone();
        } else {
            config.hotkeys.ask_bindings.push(binding.clone());
        }
        config.hotkeys.ask = Some(binding);
    }
    config.ask_hotkey = hotkey;
    config.normalize_values();

    let generation = hotkey_supervisor.wake_for_settings_change();
    if let Err(error) = crate::commands::config::refresh_hotkey_runtime_with_rollback(
        &previous,
        &config,
        |candidate| register_configured_shortcuts(&app, candidate),
    ) {
        if let Some(rollback_error) = error.rollback_error {
            hotkey_supervisor.record_registration_failure(generation, rollback_error.clone());
            *hotkey_error.0.lock().unwrap_or_else(|e| e.into_inner()) = Some(rollback_error);
        } else {
            hotkey_supervisor.record_registration_success(generation);
            *hotkey_error.0.lock().unwrap_or_else(|e| e.into_inner()) = None;
        }
        return Err(error.registration_error);
    }
    hotkey_supervisor.record_registration_success(generation);
    *hotkey_error.0.lock().unwrap_or_else(|e| e.into_inner()) = None;
    *ask_cache.0.lock().unwrap_or_else(|e| e.into_inner()) = config.ask_hotkey.clone();

    if let Err(error) = config_state.save(&config).await.map_err(|e| e.to_string()) {
        let rollback_generation = hotkey_supervisor.wake_for_settings_change();
        if let Err(rollback_error) = register_configured_shortcuts(&app, &previous) {
            hotkey_supervisor
                .record_registration_failure(rollback_generation, rollback_error.clone());
            *hotkey_error.0.lock().unwrap_or_else(|e| e.into_inner()) = Some(rollback_error);
        } else {
            hotkey_supervisor.record_registration_success(rollback_generation);
            *hotkey_error.0.lock().unwrap_or_else(|e| e.into_inner()) = None;
        }
        *ask_cache.0.lock().unwrap_or_else(|e| e.into_inner()) = previous.ask_hotkey;
        return Err(error);
    }

    Ok(())
}

/// Temporarily unregister all global shortcuts so the webview can capture key events.
#[tauri::command]
pub fn pause_hotkey(app: tauri::AppHandle) -> Result<(), String> {
    if let Some(hotkey_supervisor) = app.try_state::<HotkeySupervisor>() {
        hotkey_supervisor.disable();
    }

    crate::meeting::paused(&app);
    let result = app
        .global_shortcut()
        .unregister_all()
        .map_err(|e| e.to_string());

    if let Some(native_runtime) = app.try_state::<NativeHotkeyRuntime>() {
        native_runtime.pause();
    }

    result
}

/// Event sent to the settings window for every key edge while a shortcut field is recording.
/// Payload: `ShortcutCaptureEvent` (`{ held, finished, cancelled }`).
pub const SHORTCUT_CAPTURE_EVENT: &str = "hotkey:capture";

/// Start recording a shortcut with the native key listener (macOS). Normal shortcuts are
/// paused, and every key edge is sent to the `main` window as `hotkey:capture`. Returns the
/// tap error (for example missing Accessibility permission) so the UI can show it inline.
/// Always pair with `stop_shortcut_capture`.
#[tauri::command]
pub fn start_shortcut_capture(app: tauri::AppHandle) -> Result<(), String> {
    pause_hotkey(app.clone())?;
    let runtime = app
        .try_state::<NativeHotkeyRuntime>()
        .ok_or_else(|| "Native hotkey runtime is not available".to_string())?;
    let handle = app.clone();
    // Runs on the event-tap thread: `emit_to` only queues the message, so it does not block.
    runtime.start_capture(Arc::new(move |event| {
        let _ = handle.emit_to("main", SHORTCUT_CAPTURE_EVENT, event);
    }))
}

/// Stop recording and register the configured shortcuts again (same as `resume_hotkey`).
#[tauri::command]
pub async fn stop_shortcut_capture(
    app: tauri::AppHandle,
    config_state: tauri::State<'_, storage::ConfigManager>,
    hotkey_error: tauri::State<'_, HotkeyRegistrationError>,
    hotkey_supervisor: tauri::State<'_, HotkeySupervisor>,
) -> Result<(), String> {
    if let Some(native_runtime) = app.try_state::<NativeHotkeyRuntime>() {
        native_runtime.pause();
    }
    resume_hotkey(app, config_state, hotkey_error, hotkey_supervisor).await
}

/// Re-register the current hotkey from config after recording is done.
#[tauri::command]
pub async fn resume_hotkey(
    app: tauri::AppHandle,
    config_state: tauri::State<'_, storage::ConfigManager>,
    hotkey_error: tauri::State<'_, HotkeyRegistrationError>,
    hotkey_supervisor: tauri::State<'_, HotkeySupervisor>,
) -> Result<(), String> {
    let config = config_state.load().await.map_err(|e| e.to_string())?;
    let generation = hotkey_supervisor.begin_registration_attempt();
    match register_configured_shortcuts(&app, &config) {
        Ok(()) => {
            hotkey_supervisor.record_registration_success(generation);
            *hotkey_error.0.lock().unwrap_or_else(|e| e.into_inner()) = None;
            Ok(())
        }
        Err(error) => {
            hotkey_supervisor.record_registration_failure(generation, error.clone());
            *hotkey_error.0.lock().unwrap_or_else(|e| e.into_inner()) = Some(error.clone());
            Err(error)
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn hotkey_status_marks_valid_distinct_bindings() {
        let config = storage::AppConfig {
            hotkey: "Ctrl+/".to_string(),
            ask_hotkey: "Ctrl+.".to_string(),
            hotkeys: storage::HotkeyConfig::from_legacy("Ctrl+/", "Ctrl+.", "hold"),
            ..storage::AppConfig::default()
        };

        let status = hotkey_status_for(&config, None);

        assert!(status.dictation.valid);
        assert!(status.ask.valid);
        assert!(!status.conflict);
        assert_eq!(status.registration_error, None);
    }

    #[test]
    fn hotkey_status_marks_conflicting_bindings() {
        let config = storage::AppConfig {
            hotkey: "Ctrl+/".to_string(),
            ask_hotkey: "Control+Slash".to_string(),
            ..storage::AppConfig::default()
        };

        let status = hotkey_status_for(&config, Some("already registered".to_string()));

        assert!(status.dictation.valid);
        assert!(status.ask.valid);
        assert!(status.conflict);
        assert_eq!(
            status.registration_error,
            Some("already registered".to_string())
        );
    }

    #[test]
    fn hotkey_status_reports_installed_roles_and_capability() {
        let config = storage::AppConfig {
            hotkey: "Ctrl+/".to_string(),
            ask_hotkey: "Ctrl+.".to_string(),
            hotkeys: storage::HotkeyConfig::from_legacy("Ctrl+/", "Ctrl+.", "hold"),
            ..storage::AppConfig::default()
        };
        let caps = platform::PlatformCapabilities {
            os: "linux".to_string(),
            session_type: "x11".to_string(),
            global_hotkey_reliable: true,
            keyboard_output_reliable: true,
            clipboard_auto_paste_reliable: true,
        };

        let status = hotkey_status_for_with_capability(&config, None, caps);

        assert!(status.capability.supports_global_hotkey);
        assert!(status.capability.supports_hold_mode);
        assert!(status.capability.supports_released_edge);
        assert_eq!(status.roles.len(), 6);
        assert_eq!(status.roles[0].role, "dictation");
        assert_eq!(status.roles[0].adapter, "tauriGlobalShortcut");
        assert_eq!(status.roles[0].state, "installed");
        assert_eq!(status.roles[0].last_error, None);
        assert_eq!(status.roles[1].role, "ask");
        assert_eq!(status.roles[1].state, "installed");
        assert_eq!(status.roles[2].role, "translate");
        assert_eq!(status.roles[2].state, "disabled");
        assert_eq!(status.roles[5].role, "openApp");
        assert_eq!(status.roles[5].state, "disabled");
    }

    #[test]
    fn hotkey_status_capability_reports_native_support_on_macos_and_windows() {
        let macos = platform::PlatformCapabilities {
            os: "macos".to_string(),
            session_type: "unknown".to_string(),
            global_hotkey_reliable: true,
            keyboard_output_reliable: true,
            clipboard_auto_paste_reliable: true,
        };
        let windows = platform::PlatformCapabilities {
            os: "windows".to_string(),
            session_type: "unknown".to_string(),
            global_hotkey_reliable: true,
            keyboard_output_reliable: true,
            clipboard_auto_paste_reliable: true,
        };

        let macos_capability = hotkey_capability_for(&macos);
        let windows_capability = hotkey_capability_for(&windows);

        assert!(macos_capability.supports_side_specific_modifiers);
        assert!(macos_capability.requires_accessibility_permission);
        assert!(windows_capability.supports_side_specific_modifiers);
        assert!(!windows_capability.requires_accessibility_permission);
    }

    #[test]
    fn hotkey_status_includes_configured_advanced_roles() {
        let mut config = storage::AppConfig::default();
        config.hotkeys.dictation = storage::ShortcutBinding::from_hotkey("Ctrl+/").unwrap();
        config.hotkeys.dictation_bindings = vec![config.hotkeys.dictation.clone()];
        config.hotkeys.ask = storage::ShortcutBinding::from_hotkey("Ctrl+.");
        config.hotkeys.ask_bindings = config.hotkeys.ask.clone().into_iter().collect();
        config.hotkeys.translate = storage::ShortcutBinding::from_hotkey("Ctrl+Shift+T");
        config.hotkeys.edit_selection = storage::ShortcutBinding::from_hotkey("Ctrl+Shift+E");
        config.hotkeys.switch_scene = storage::ShortcutBinding::from_hotkey("Ctrl+Shift+S");
        config.hotkeys.open_app = storage::ShortcutBinding::from_hotkey("Ctrl+Shift+O");
        config.hotkey = config.hotkeys.dictation.to_hotkey_string().unwrap();
        config.ask_hotkey = "Ctrl+.".to_string();
        let caps = platform::PlatformCapabilities {
            os: "linux".to_string(),
            session_type: "x11".to_string(),
            global_hotkey_reliable: true,
            keyboard_output_reliable: true,
            clipboard_auto_paste_reliable: true,
        };

        let status = hotkey_status_for_with_capability(&config, None, caps);
        let roles: Vec<&str> = status.roles.iter().map(|role| role.role.as_str()).collect();

        assert_eq!(
            roles,
            vec![
                "dictation",
                "ask",
                "translate",
                "editSelection",
                "switchScene",
                "openApp",
            ]
        );
        assert!(status.roles.iter().all(|role| role.state == "installed"));
    }

    #[test]
    fn hotkey_status_reports_indexed_core_binding_entries() {
        let mut config = storage::AppConfig {
            hotkeys: storage::HotkeyConfig::from_legacy("Ctrl+/", "Ctrl+.", "hold"),
            ..Default::default()
        };
        config
            .hotkeys
            .dictation_bindings
            .push(storage::ShortcutBinding::from_hotkey("F8").unwrap());
        config.hotkey = "Ctrl+/".to_string();
        config.ask_hotkey = "Ctrl+.".to_string();
        config.hotkey_mode = "hold".to_string();
        let caps = platform::PlatformCapabilities {
            os: "linux".to_string(),
            session_type: "x11".to_string(),
            global_hotkey_reliable: true,
            keyboard_output_reliable: true,
            clipboard_auto_paste_reliable: true,
        };

        let status = hotkey_status_for_with_capability(&config, None, caps);
        let dictation: Vec<&HotkeyRoleStatus> = status
            .roles
            .iter()
            .filter(|entry| entry.role == "dictation")
            .collect();

        assert_eq!(dictation.len(), 2);
        assert_eq!(dictation[0].index, 0);
        assert_eq!(dictation[0].display, "Ctrl+/");
        assert_eq!(dictation[0].backend, "tauriGlobalShortcut");
        assert!(dictation[0].valid);
        assert_eq!(dictation[0].conflict_with, None);
        assert_eq!(dictation[1].index, 1);
        assert_eq!(dictation[1].display, "F8");
    }

    #[test]
    fn hotkey_status_reports_native_hook_for_native_dictation() {
        let config = storage::AppConfig {
            hotkey: "RightAlt".to_string(),
            ask_hotkey: "Ctrl+.".to_string(),
            hotkey_mode: "toggle".to_string(),
            hotkeys: storage::HotkeyConfig::from_legacy("RightAlt", "Ctrl+.", "toggle"),
            ..storage::AppConfig::default()
        };
        let caps = platform::PlatformCapabilities {
            os: "windows".to_string(),
            session_type: "unknown".to_string(),
            global_hotkey_reliable: true,
            keyboard_output_reliable: true,
            clipboard_auto_paste_reliable: true,
        };

        let status = hotkey_status_for_with_capability(&config, None, caps);
        assert!(status.dictation.valid);
        assert_eq!(status.roles[0].role, "dictation");
        assert_eq!(status.roles[0].adapter, "nativeHook");
        assert_eq!(status.roles[0].state, "installed");
    }

    #[test]
    fn hotkey_supervisor_generation_guard_skips_register_closure_when_superseded() {
        let supervisor = HotkeySupervisor::default();
        let stale_generation = supervisor.snapshot().generation;
        supervisor.wake_for_settings_change();
        let mut called = false;

        let result = run_if_hotkey_generation_current(&supervisor, stale_generation, || {
            called = true;
            Ok(())
        });

        assert_eq!(result.unwrap_err(), HOTKEY_REGISTRATION_SUPERSEDED_ERROR);
        assert!(!called);
    }

    #[test]
    fn hotkey_status_reports_failed_roles_for_registration_error() {
        let config = storage::AppConfig {
            hotkey: "Ctrl+/".to_string(),
            ask_hotkey: "Ctrl+.".to_string(),
            ..storage::AppConfig::default()
        };
        let caps = platform::PlatformCapabilities {
            os: "linux".to_string(),
            session_type: "x11".to_string(),
            global_hotkey_reliable: true,
            keyboard_output_reliable: true,
            clipboard_auto_paste_reliable: true,
        };

        let status = hotkey_status_for_with_capability(
            &config,
            Some("already registered".to_string()),
            caps,
        );

        assert_eq!(status.roles[0].state, "failed");
        assert_eq!(
            status.roles[0]
                .last_error
                .as_ref()
                .map(|error| error.code.as_str()),
            Some("registrationFailed")
        );
        assert_eq!(status.roles[1].state, "failed");
    }

    #[test]
    fn hotkey_status_reports_starting_roles_while_supervisor_retries() {
        let config = storage::AppConfig {
            hotkey: "Ctrl+/".to_string(),
            ask_hotkey: "Ctrl+.".to_string(),
            ..storage::AppConfig::default()
        };
        let supervisor = HotkeySupervisor::default();
        let generation = supervisor.snapshot().generation;
        supervisor.record_registration_failure(generation, "already registered".to_string());
        supervisor.begin_registration_attempt();
        let caps = platform::PlatformCapabilities {
            os: "macos".to_string(),
            session_type: "unknown".to_string(),
            keyboard_output_reliable: true,
            clipboard_auto_paste_reliable: true,
            global_hotkey_reliable: true,
        };

        let status = hotkey_status_for_with_capability_and_supervisor(
            &config,
            Some("already registered".to_string()),
            caps,
            Some(supervisor.snapshot()),
        );

        assert_eq!(status.roles[0].state, "starting");
        assert_eq!(
            status.roles[0]
                .last_error
                .as_ref()
                .map(|error| error.code.as_str()),
            Some("registrationFailed")
        );
        assert_eq!(status.roles[1].state, "starting");
    }

    #[test]
    fn hotkey_diagnostics_report_checking_while_supervisor_is_starting() {
        let config = storage::AppConfig {
            hotkey: "Ctrl+/".to_string(),
            ask_hotkey: "Ctrl+.".to_string(),
            ..storage::AppConfig::default()
        };
        let supervisor = HotkeySupervisor::default();
        let caps = platform::PlatformCapabilities {
            os: "macos".to_string(),
            session_type: "unknown".to_string(),
            keyboard_output_reliable: true,
            clipboard_auto_paste_reliable: true,
            global_hotkey_reliable: true,
        };
        let status = hotkey_status_for_with_capability_and_supervisor(
            &config,
            None,
            caps.clone(),
            Some(supervisor.snapshot()),
        );

        let row = hotkey_diagnostic_row(status, &caps, "2026-07-06T00:00:00");

        assert_eq!(row.status, DiagnosticStatus::Checking);
        assert_eq!(row.action, None);
    }

    #[test]
    fn diagnostics_rows_cover_core_runtime_health_for_configured_native_hook() {
        let config = storage::AppConfig {
            hotkey: "RightAlt".to_string(),
            ask_hotkey: "Ctrl+.".to_string(),
            hotkey_mode: "toggle".to_string(),
            hotkeys: storage::HotkeyConfig::from_legacy("RightAlt", "Ctrl+.", "toggle"),
            ..storage::AppConfig::default()
        };
        let caps = platform::PlatformCapabilities {
            os: "windows".to_string(),
            session_type: "unknown".to_string(),
            global_hotkey_reliable: true,
            keyboard_output_reliable: true,
            clipboard_auto_paste_reliable: true,
        };
        let status = hotkey_status_for_with_capability(&config, None, caps.clone());

        let row = hotkey_diagnostic_row(status, &caps, "2026-07-06T00:00:00");

        assert_eq!(row.status, DiagnosticStatus::Ok);
        assert_eq!(row.action, None);
    }

    #[test]
    fn diagnostics_rows_cover_core_runtime_health_does_not_treat_native_hook_disabled_as_pending() {
        let caps = platform::PlatformCapabilities {
            os: "windows".to_string(),
            session_type: "unknown".to_string(),
            global_hotkey_reliable: true,
            keyboard_output_reliable: true,
            clipboard_auto_paste_reliable: true,
        };
        let status = HotkeyStatus {
            dictation: HotkeyBindingStatus {
                value: "RightAlt".to_string(),
                valid: true,
            },
            ask: HotkeyBindingStatus {
                value: "Ctrl+.".to_string(),
                valid: true,
            },
            conflict: false,
            registration_error: None,
            roles: vec![HotkeyRoleStatus {
                role: "dictation".to_string(),
                index: 0,
                display: "RightAlt".to_string(),
                backend: "nativeHook".to_string(),
                valid: true,
                conflict_with: None,
                adapter: "nativeHook".to_string(),
                state: "disabled".to_string(),
                message: None,
                last_error: None,
            }],
            capability: hotkey_capability_for(&caps),
        };

        let row = hotkey_diagnostic_row(status, &caps, "2026-07-06T00:00:00");

        assert_eq!(row.status, DiagnosticStatus::Ok);
        assert_ne!(
            row.message,
            "Native hotkey runtime is not installed yet".to_string()
        );
    }

    #[test]
    fn hotkey_status_reports_disabled_optional_ask_role() {
        let mut config = storage::AppConfig::default();
        config.hotkeys.dictation = storage::ShortcutBinding::from_hotkey("Ctrl+/").unwrap();
        config.hotkeys.dictation_bindings = vec![config.hotkeys.dictation.clone()];
        config.hotkey = "Ctrl+/".to_string();
        config.hotkeys.ask = None;
        config.hotkeys.ask_bindings.clear();
        config.ask_hotkey = String::new();
        config.hotkeys.translate = None;
        config.hotkeys.translate_bindings.clear();
        let caps = platform::PlatformCapabilities {
            os: "linux".to_string(),
            session_type: "wayland".to_string(),
            global_hotkey_reliable: false,
            keyboard_output_reliable: false,
            clipboard_auto_paste_reliable: false,
        };

        let status = hotkey_status_for_with_capability(&config, None, caps);

        assert!(!status.capability.supports_global_hotkey);
        assert!(!status.capability.supports_released_edge);
        assert_eq!(
            status.capability.status_hint.as_deref(),
            Some("linuxWaylandLimited")
        );
        assert!(status.ask.valid);
        assert_eq!(status.roles[0].role, "dictation");
        assert_eq!(status.roles[0].state, "installed");
        assert_eq!(
            status.roles[0].message.as_deref(),
            Some("linuxWaylandLimited")
        );
        assert_eq!(status.roles[1].role, "ask");
        assert_eq!(status.roles[1].adapter, "unavailable");
        assert_eq!(status.roles[1].state, "disabled");
    }

    #[test]
    fn diagnostics_rows_cover_core_runtime_health() {
        let config = storage::AppConfig {
            insertion_strategy: "clipboardPaste".to_string(),
            output_mode: "clipboard".to_string(),
            ..storage::AppConfig::default()
        };
        let caps = platform::PlatformCapabilities {
            os: "linux".to_string(),
            session_type: "wayland".to_string(),
            global_hotkey_reliable: false,
            keyboard_output_reliable: false,
            clipboard_auto_paste_reliable: false,
        };
        let hotkey_status = hotkey_status_for(&config, Some("already registered".to_string()));

        let report = build_system_diagnostics_report(
            &config,
            caps,
            hotkey_status,
            false,
            ProbeResult::ok("Built-in microphone"),
            ProbeResult::ok("Clipboard write restored"),
            "2026-07-06T00:00:00",
        );

        let ids: Vec<&str> = report.rows.iter().map(|row| row.id.as_str()).collect();
        assert_eq!(
            ids,
            vec![
                "microphone",
                "accessibility",
                "hotkey",
                "clipboard",
                "insertion",
                "platform"
            ]
        );
        assert_eq!(report.rows[0].status, DiagnosticStatus::Ok);
        assert_eq!(report.rows[1].status, DiagnosticStatus::NotApplicable);
        assert_eq!(report.rows[2].status, DiagnosticStatus::Error);
        assert_eq!(report.rows[4].status, DiagnosticStatus::Warning);
    }

    #[test]
    fn diagnostics_marks_macos_accessibility_as_error_when_missing() {
        let config = storage::AppConfig::default();
        let caps = platform::PlatformCapabilities {
            os: "macos".to_string(),
            session_type: "unknown".to_string(),
            global_hotkey_reliable: true,
            keyboard_output_reliable: true,
            clipboard_auto_paste_reliable: true,
        };
        let hotkey_status = hotkey_status_for(&config, None);

        let report = build_system_diagnostics_report(
            &config,
            caps,
            hotkey_status,
            false,
            ProbeResult::ok("Built-in microphone"),
            ProbeResult::ok("Clipboard write restored"),
            "2026-07-06T00:00:00",
        );

        let accessibility = report
            .rows
            .iter()
            .find(|row| row.id == "accessibility")
            .unwrap();
        assert_eq!(accessibility.status, DiagnosticStatus::Error);
        assert_eq!(
            accessibility.action.as_deref(),
            Some("openAccessibilitySettings")
        );
    }

    #[test]
    fn diagnostics_marks_macos_fn_hotkey_accessibility_as_error_even_for_clipboard_output() {
        let mut config = storage::AppConfig {
            output_mode: "clipboard".to_string(),
            insertion_strategy: "clipboardPaste".to_string(),
            hotkey: "Fn".to_string(),
            hotkey_mode: "toggle".to_string(),
            ask_hotkey: "Command+.".to_string(),
            ..storage::AppConfig::default()
        };
        config.hotkeys = storage::HotkeyConfig::from_legacy("Fn", "Command+.", "toggle");
        let caps = platform::PlatformCapabilities {
            os: "macos".to_string(),
            session_type: "unknown".to_string(),
            global_hotkey_reliable: true,
            keyboard_output_reliable: true,
            clipboard_auto_paste_reliable: true,
        };
        let hotkey_status = hotkey_status_for_with_capability(&config, None, caps.clone());

        let report = build_system_diagnostics_report(
            &config,
            caps,
            hotkey_status,
            false,
            ProbeResult::ok("Built-in microphone"),
            ProbeResult::ok("Clipboard write restored"),
            "2026-07-06T00:00:00",
        );

        let accessibility = report
            .rows
            .iter()
            .find(|row| row.id == "accessibility")
            .unwrap();
        assert_eq!(accessibility.status, DiagnosticStatus::Error);
        assert_eq!(
            accessibility.action.as_deref(),
            Some("openAccessibilitySettings")
        );
    }

    #[test]
    fn clipboard_diagnostics_disclose_text_only_restore_scope() {
        let row = clipboard_diagnostic_row(
            ProbeResult::ok("Clipboard write and restore succeeded"),
            "2026-07-06T00:00:00",
        );

        assert_eq!(row.status, DiagnosticStatus::Ok);
        assert!(row.message.contains("text-only"));
    }
}
