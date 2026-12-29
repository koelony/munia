use crate::commands;
use crate::native_keys;
use crate::pipeline;
use crate::storage;
use crate::AskHotkeyCache;
use crate::HotkeyModeCache;
use crate::HotkeyRoleCache;
use std::collections::BTreeSet;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;
use tauri::Emitter;
use tauri::Manager;
use tauri_plugin_global_shortcut::{Code, Modifiers, Shortcut, ShortcutState};

pub(crate) mod listener;

use listener::NativeChord;
#[cfg(target_os = "macos")]
pub(crate) use listener::OwnKeystroke;
pub(crate) use listener::{
    KeystrokeObserver, MacEventKind, MacKeyEvent, NativeHotkeyBinding, NativeHotkeyRuntime,
};

/// After a failed registration the supervisor tries again, first after this wait, doubling it
/// after every failure up to [`HOTKEY_RETRY_MAX_DELAY`], until registration works. The usual
/// cause is the key listener: its event tap cannot start while the Accessibility grant is
/// missing, or stale after a rebuild, and starts as soon as the grant is fixed.
pub const HOTKEY_RETRY_FIRST_DELAY: Duration = Duration::from_secs(1);
/// The longest wait between two attempts.
pub const HOTKEY_RETRY_MAX_DELAY: Duration = Duration::from_secs(10);
/// How often the supervisor looks at its state while nothing needs a retry.
pub const HOTKEY_SUPERVISOR_IDLE_POLL: Duration = Duration::from_secs(3);

/// The wait before the next attempt after `failures` failed attempts in a row: 1 s, 2 s, 4 s,
/// 8 s, then 10 s for as long as it keeps failing.
pub fn hotkey_retry_delay(failures: u32) -> Duration {
    let doublings = failures.saturating_sub(1).min(31);
    HOTKEY_RETRY_FIRST_DELAY
        .saturating_mul(1 << doublings)
        .min(HOTKEY_RETRY_MAX_DELAY)
}

/// Whether failure number `failures` is the first one at its wait step (1 s, 2 s, 4 s, 8 s,
/// 10 s). Only those are logged as warnings, so hours without Accessibility do not flood the
/// log; the later failures at 10 s go to debug.
pub fn hotkey_retry_failure_is_new_step(failures: u32) -> bool {
    failures <= 1 || hotkey_retry_delay(failures) != hotkey_retry_delay(failures - 1)
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum HotkeySupervisorState {
    Starting,
    Installed,
    Failed,
    Disabled,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct HotkeySupervisorSnapshot {
    pub generation: u64,
    pub state: HotkeySupervisorState,
    /// Failed attempts in a row; sets the wait before the next retry.
    pub retry_attempts: u32,
    pub last_error: Option<String>,
}

#[derive(Debug)]
struct HotkeySupervisorInner {
    generation: u64,
    state: HotkeySupervisorState,
    retry_attempts: u32,
    last_error: Option<String>,
}

#[derive(Clone, Debug)]
pub struct HotkeySupervisor {
    inner: Arc<Mutex<HotkeySupervisorInner>>,
    /// The app is quitting: no more retries. Outside the mutex, so stopping never waits for an
    /// attempt in progress.
    stopped: Arc<AtomicBool>,
}

impl Default for HotkeySupervisor {
    fn default() -> Self {
        Self {
            inner: Arc::new(Mutex::new(HotkeySupervisorInner {
                generation: 1,
                state: HotkeySupervisorState::Starting,
                retry_attempts: 0,
                last_error: None,
            })),
            stopped: Arc::new(AtomicBool::new(false)),
        }
    }
}

impl HotkeySupervisor {
    pub fn snapshot(&self) -> HotkeySupervisorSnapshot {
        let guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        HotkeySupervisorSnapshot {
            generation: guard.generation,
            state: guard.state,
            retry_attempts: guard.retry_attempts,
            last_error: guard.last_error.clone(),
        }
    }

    pub fn begin_registration_attempt(&self) -> u64 {
        let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        guard.state = HotkeySupervisorState::Starting;
        guard.generation
    }

    /// Starts a retry after a failed registration; `None` when nothing failed or the app is
    /// quitting. There is no attempt limit: it keeps failing only while the cause lasts.
    pub fn begin_retry_registration_attempt(&self) -> Option<u64> {
        if self.is_stopped() {
            return None;
        }
        let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        if guard.state != HotkeySupervisorState::Failed {
            return None;
        }
        guard.state = HotkeySupervisorState::Starting;
        Some(guard.generation)
    }

    pub fn wake_for_settings_change(&self) -> u64 {
        let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        guard.generation = guard.generation.saturating_add(1);
        guard.state = HotkeySupervisorState::Starting;
        guard.retry_attempts = 0;
        guard.last_error = None;
        guard.generation
    }

    pub fn is_current_generation(&self, generation: u64) -> bool {
        let guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        guard.generation == generation
    }

    pub fn run_if_current_generation<R>(
        &self,
        generation: u64,
        f: impl FnOnce() -> R,
    ) -> Option<R> {
        let guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        if guard.generation != generation {
            return None;
        }
        Some(f())
    }

    pub fn record_registration_success(&self, generation: u64) {
        let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        if guard.generation != generation {
            return;
        }
        guard.state = HotkeySupervisorState::Installed;
        guard.retry_attempts = 0;
        guard.last_error = None;
    }

    pub fn record_registration_failure(&self, generation: u64, message: String) {
        let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        if guard.generation != generation {
            return;
        }
        guard.state = HotkeySupervisorState::Failed;
        guard.retry_attempts = guard.retry_attempts.saturating_add(1);
        guard.last_error = Some(message);
    }

    pub fn record_disabled(&self, generation: u64) {
        let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        if guard.generation != generation {
            return;
        }
        guard.state = HotkeySupervisorState::Disabled;
        guard.last_error = None;
    }

    pub fn disable(&self) -> u64 {
        let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        guard.generation = guard.generation.saturating_add(1);
        guard.state = HotkeySupervisorState::Disabled;
        guard.retry_attempts = 0;
        guard.last_error = None;
        guard.generation
    }

    /// The wait before the next retry ([`hotkey_retry_delay`] of the failures so far); `None`
    /// when nothing needs a retry.
    pub fn next_retry_delay(&self) -> Option<Duration> {
        if self.is_stopped() {
            return None;
        }
        let guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        (guard.state == HotkeySupervisorState::Failed)
            .then(|| hotkey_retry_delay(guard.retry_attempts))
    }

    /// The app is quitting: no new retries, and the retry loop ends at its next wake-up.
    pub fn stop(&self) {
        self.stopped.store(true, Ordering::SeqCst);
    }

    pub fn is_stopped(&self) -> bool {
        self.stopped.load(Ordering::SeqCst)
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum HotkeyPairError {
    InvalidDictationHotkey(String),
    InvalidAskHotkey(String),
    InvalidRoleHotkey {
        role: &'static str,
        value: String,
    },
    InvalidIndexedHotkey {
        role: HotkeyRole,
        index: usize,
        value: String,
    },
    UnsupportedNativeHotkey {
        role: HotkeyRole,
        index: usize,
        value: String,
        platform: String,
    },
    ConflictingHotkeys,
    OrderedHoldPrefix {
        short: String,
        long: String,
    },
    ConflictingRoleHotkeys {
        role: HotkeyRole,
        index: usize,
        conflict_role: HotkeyRole,
        conflict_index: usize,
    },
}

impl std::fmt::Display for HotkeyPairError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::InvalidDictationHotkey(value) => write!(f, "Invalid hotkey: {value}"),
            Self::InvalidAskHotkey(value) => write!(f, "Invalid Ask hotkey: {value}"),
            Self::InvalidRoleHotkey { role, value } => {
                write!(f, "Invalid {role} hotkey: {value}")
            }
            Self::InvalidIndexedHotkey { role, index, value } => {
                write!(
                    f,
                    "Invalid {} hotkey at index {index}: {value}",
                    role.as_str()
                )
            }
            Self::UnsupportedNativeHotkey {
                role,
                index,
                value,
                platform,
            } => write!(
                f,
                "Unsupported {} hotkey at index {index} on {platform}: {value}",
                role.as_str()
            ),
            Self::ConflictingHotkeys => {
                write!(f, "Dictation and Ask hotkeys must use different shortcuts")
            }
            Self::OrderedHoldPrefix { short, long } => write!(
                f,
                "Hold shortcut {short} starts before {long} can be recognised. Use Toggle or change one of the shortcuts."
            ),
            Self::ConflictingRoleHotkeys {
                role,
                index,
                conflict_role,
                conflict_index,
            } => write!(
                f,
                "{} hotkey at index {index} conflicts with {} hotkey at index {conflict_index}",
                role.as_str(),
                conflict_role.as_str()
            ),
        }
    }
}

impl HotkeyPairError {
    pub fn is_conflict(&self) -> bool {
        matches!(
            self,
            Self::ConflictingHotkeys | Self::ConflictingRoleHotkeys { .. }
        )
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, PartialOrd, Ord)]
pub enum HotkeyRole {
    Dictation,
    Hold,
    Ask,
    TranslateSelection,
    EditSelection,
    SwitchScene,
    OpenApp,
    /// Moves a running Translate recording to its next language. Only active while a
    /// Translate recording runs (see `listener::ChordMatcher`).
    SwitchLanguage,
    /// Stops a running Translate recording: the Translate shortcut's first key on its own
    /// (plan `translate-pill-and-keys`). Only active while a Translate recording runs, like
    /// Switch language; registered from the Translate bindings, not configured by itself.
    StopTranslate,
    /// Escape while a run is active: cancels it like the pill's cancel button. Not a
    /// configurable shortcut; the native key listener fires it (see
    /// `listener::ChordMatcher::with_cancel_key`).
    Cancel,
}

impl HotkeyRole {
    pub fn as_str(self) -> &'static str {
        match self {
            Self::Dictation => "dictation",
            Self::Hold => "hold",
            Self::Ask => "ask",
            Self::TranslateSelection => "translate",
            Self::EditSelection => "editSelection",
            Self::SwitchScene => "switchScene",
            Self::OpenApp => "openApp",
            Self::SwitchLanguage => "switchLanguage",
            Self::StopTranslate => "stopTranslate",
            Self::Cancel => "cancel",
        }
    }

    /// The role named `name` as [`HotkeyRole::as_str`] writes it.
    pub fn from_name(name: &str) -> Option<Self> {
        [
            Self::Dictation,
            Self::Hold,
            Self::Ask,
            Self::TranslateSelection,
            Self::EditSelection,
            Self::SwitchScene,
            Self::OpenApp,
            Self::SwitchLanguage,
            Self::StopTranslate,
            Self::Cancel,
        ]
        .into_iter()
        .find(|role| role.as_str() == name)
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RegisteredGlobalHotkey {
    pub role: HotkeyRole,
    pub index: usize,
    pub shortcut: Shortcut,
}

pub type RegisteredHotkey = RegisteredGlobalHotkey;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RegisteredNativeHotkey {
    pub role: HotkeyRole,
    pub index: usize,
    pub chord: NativeChord,
    /// The binding as text (`End+RightShift`), for logs and error messages.
    pub display: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct HotkeyRegistrationPlan {
    pub global: Vec<RegisteredGlobalHotkey>,
    pub native: Vec<RegisteredNativeHotkey>,
    /// Keys that stop a running Translate recording (plan `translate-pill-and-keys`), for the
    /// native key listener only. Kept apart from `native` because they may share keys with
    /// other shortcuts (End is also Dictate) and never count as a conflict.
    pub translate_stop: Vec<RegisteredNativeHotkey>,
}

fn binding_display(binding: &storage::ShortcutBinding) -> String {
    if !binding.press_order.is_empty() {
        return binding.press_order.join(" → ");
    }
    binding
        .to_hotkey_string()
        .unwrap_or_else(|| binding.primary.clone())
}

fn invalid_binding_error(
    role: HotkeyRole,
    index: usize,
    binding: &storage::ShortcutBinding,
) -> HotkeyPairError {
    if index > 0 {
        return HotkeyPairError::InvalidIndexedHotkey {
            role,
            index,
            value: binding_display(binding),
        };
    }
    match role {
        HotkeyRole::Dictation => HotkeyPairError::InvalidDictationHotkey(binding_display(binding)),
        HotkeyRole::Ask => HotkeyPairError::InvalidAskHotkey(binding_display(binding)),
        role => HotkeyPairError::InvalidRoleHotkey {
            role: role.as_str(),
            value: binding_display(binding),
        },
    }
}

/// Native bindings conflict when they use the same set of keys, whatever the order.
fn native_conflict<'a>(
    plan: &'a HotkeyRegistrationPlan,
    chord: &NativeChord,
) -> Option<&'a RegisteredNativeHotkey> {
    plan.native
        .iter()
        .find(|registered| registered.chord.conflicts_with(chord))
}

fn global_conflict<'a>(
    plan: &'a HotkeyRegistrationPlan,
    shortcut: &Shortcut,
) -> Option<&'a RegisteredGlobalHotkey> {
    plan.global
        .iter()
        .find(|registered| shortcuts_match(&registered.shortcut, shortcut))
}

fn conflict_error(
    role: HotkeyRole,
    index: usize,
    conflict_role: HotkeyRole,
    conflict_index: usize,
) -> HotkeyPairError {
    if index == 0
        && conflict_index == 0
        && matches!(
            (role, conflict_role),
            (HotkeyRole::Ask, HotkeyRole::Dictation) | (HotkeyRole::Dictation, HotkeyRole::Ask)
        )
    {
        HotkeyPairError::ConflictingHotkeys
    } else {
        HotkeyPairError::ConflictingRoleHotkeys {
            role,
            index,
            conflict_role,
            conflict_index,
        }
    }
}

fn push_registered_hotkey(
    plan: &mut HotkeyRegistrationPlan,
    role: HotkeyRole,
    index: usize,
    binding: &storage::ShortcutBinding,
    platform: &str,
    windows_ordered_family: bool,
) -> Result<(), HotkeyPairError> {
    let native_chords = if windows_ordered_family
        && (!binding.press_order.is_empty() || shortcut_from_binding(binding).is_some())
    {
        ordered_windows_chords(binding)
            .ok_or_else(|| invalid_binding_error(role, index, binding))?
    } else {
        native_chord_from_binding(binding, platform)
            .into_iter()
            .collect()
    };
    if !native_chords.is_empty() {
        for chord in native_chords {
            if let Some(conflict) = native_conflict(plan, &chord) {
                return Err(conflict_error(role, index, conflict.role, conflict.index));
            }
            plan.native.push(RegisteredNativeHotkey {
                role,
                index,
                chord,
                display: binding_display(binding),
            });
        }
        return Ok(());
    }

    let Some(shortcut) = shortcut_from_binding(binding) else {
        if is_native_binding_elsewhere(binding) {
            return Err(HotkeyPairError::UnsupportedNativeHotkey {
                role,
                index,
                value: binding_display(binding),
                platform: platform.to_string(),
            });
        }
        return Err(invalid_binding_error(role, index, binding));
    };
    if let Some(conflict) = global_conflict(plan, &shortcut) {
        return Err(conflict_error(role, index, conflict.role, conflict.index));
    }
    plan.global.push(RegisteredGlobalHotkey {
        role,
        index,
        shortcut,
    });
    Ok(())
}

/// True when the binding would be a native binding on some platform, so an error on this
/// platform should say "unsupported here" rather than "invalid".
fn is_native_binding_elsewhere(binding: &storage::ShortcutBinding) -> bool {
    ["macos", "windows"]
        .iter()
        .any(|platform| native_chord_from_binding(binding, platform).is_some())
}

/// All key names of a binding (modifiers first, then the primary), normalised.
fn binding_key_names(binding: &storage::ShortcutBinding) -> Option<Vec<String>> {
    let mut binding = binding.clone();
    if !binding.normalize() {
        return None;
    }
    let mut names = binding.modifiers;
    names.push(binding.primary);
    Some(names)
}

/// Decide whether a binding must go through the native listener, and if so which keys it
/// watches.
///
/// macOS: native when every key is in the `native_keys` table and at least one key is
/// native-only (Fn, End, Home, PageUp/PageDown, F13–F20, a side-specific modifier) or all keys
/// are modifiers. Bindings with generic modifiers (`Ctrl`, `Shift`, `Option`, `Command`) are
/// left to `tauri-plugin-global-shortcut`, which handles "either side" modifiers itself.
///
/// Windows: native when every key is in `WINDOWS_KEYS` (`WH_KEYBOARD_LL`) and at least one
/// key is native-only (side-specific modifier, RightAlt, End/Home/PageUp/PageDown/Insert,
/// F13–F20) or all keys are modifiers. Generic modifiers (`Ctrl`, `Shift`, `Alt`, `Super`) stay
/// on `tauri-plugin-global-shortcut`, and `Fn` is unsupported (`None`).
///
/// Returns `None` when the binding should use the global-shortcut plugin instead.
pub fn native_chord_from_binding(
    binding: &storage::ShortcutBinding,
    platform: &str,
) -> Option<NativeChord> {
    let names = binding_key_names(binding)?;
    match platform {
        "macos" => macos_native_chord(&names),
        "windows" => windows_native_chord(&names),
        _ => None,
    }
}

fn macos_native_chord(names: &[String]) -> Option<NativeChord> {
    let mut codes = Vec::with_capacity(names.len());
    let mut any_native_only = false;
    let mut all_modifiers = true;
    for name in names {
        let key = native_keys::key_by_name(name)?;
        any_native_only |= native_keys::is_native_only(key);
        all_modifiers &= key.is_modifier;
        codes.push(key.code);
    }
    if any_native_only || all_modifiers {
        NativeChord::new(codes)
    } else {
        None
    }
}

fn windows_native_chord(names: &[String]) -> Option<NativeChord> {
    let mut codes = Vec::with_capacity(names.len());
    let mut any_native_only = false;
    let mut all_modifiers = true;
    for name in names {
        let key = native_keys::windows_key_by_name(name)?;
        any_native_only |= native_keys::is_windows_native_only(key);
        all_modifiers &= key.is_modifier;
        codes.push(key.code);
    }
    if any_native_only || all_modifiers {
        NativeChord::new(codes)
    } else {
        None
    }
}

fn ordered_windows_chords(binding: &storage::ShortcutBinding) -> Option<Vec<NativeChord>> {
    let mut binding = binding.clone();
    if !binding.normalize() {
        return None;
    }
    let legacy = binding.press_order.is_empty();
    let names = if legacy {
        binding_key_names(&binding)?
    } else {
        binding.press_order
    };
    // A typing key can't be reserved until its shortcut is complete.
    if !legacy
        && names
            .first()
            .and_then(|name| native_keys::windows_key_by_name(name))
            .is_some_and(|key| !key.is_modifier && !key.standalone)
    {
        return None;
    }
    if names.len() > listener::MAX_CHORD_KEYS {
        return None;
    }
    let mut variants = vec![Vec::new()];
    for name in names {
        let codes: &[u16] = match name.as_str() {
            "Shift" => &[0xA0, 0xA1],
            "Ctrl" => &[0xA2, 0xA3],
            // Right Alt also serves AltGr. Keep its old behavior on legacy chords.
            "Alt" | "Option" if legacy => &[0xA4, 0xA5],
            "Alt" | "Option" => &[0xA4],
            "Command" | "Super" => &[0x5B, 0x5C],
            _ => std::slice::from_ref(&native_keys::windows_key_by_name(&name)?.code),
        };
        variants = variants
            .into_iter()
            .flat_map(|prior| {
                codes.iter().map(move |code| {
                    let mut keys = prior.clone();
                    keys.push(*code);
                    keys
                })
            })
            .collect();
    }
    variants
        .into_iter()
        .map(|keys| NativeChord::ordered(keys, legacy))
        .collect()
}

pub fn hotkey_registration_plan_from_config(
    config: &storage::HotkeyConfig,
) -> Result<HotkeyRegistrationPlan, HotkeyPairError> {
    hotkey_registration_plan_from_config_for_platform(config, std::env::consts::OS)
}

pub(crate) fn hotkey_registration_plan_from_config_for_platform(
    config: &storage::HotkeyConfig,
    platform: &str,
) -> Result<HotkeyRegistrationPlan, HotkeyPairError> {
    let mut plan = HotkeyRegistrationPlan::default();

    let dictation_bindings = if config.dictation_bindings.is_empty() {
        std::slice::from_ref(&config.dictation)
    } else {
        config.dictation_bindings.as_slice()
    };
    let ask_bindings = if config.ask_bindings.is_empty() {
        config.ask.as_slice()
    } else {
        config.ask_bindings.as_slice()
    };
    let translate_bindings = if config.translate_bindings.is_empty() {
        config.translate.as_slice()
    } else {
        config.translate_bindings.as_slice()
    };

    let bindings = [
        (HotkeyRole::Dictation, dictation_bindings),
        (HotkeyRole::Ask, ask_bindings),
        (HotkeyRole::TranslateSelection, translate_bindings),
        (HotkeyRole::EditSelection, config.edit_selection.as_slice()),
        (HotkeyRole::SwitchScene, config.switch_scene.as_slice()),
        (HotkeyRole::OpenApp, config.open_app.as_slice()),
    ];
    let ordered_primaries: BTreeSet<_> = bindings
        .iter()
        .flat_map(|(_, bindings)| *bindings)
        .filter(|binding| platform == "windows" && !binding.press_order.is_empty())
        .map(|binding| binding.primary.as_str())
        .collect();
    for (role, bindings) in bindings {
        for (index, binding) in bindings.iter().enumerate() {
            push_registered_hotkey(
                &mut plan,
                role,
                index,
                binding,
                platform,
                ordered_primaries.contains(binding.primary.as_str()),
            )?;
        }
    }
    // A hold and its tap must use the same listener, even for generic Ctrl+/ style
    // shortcuts normally registered by the OS. Expand either-side modifiers here.
    for (index, slot) in config.hold_shortcuts.iter().enumerate() {
        let Some(binding) = &slot.binding else {
            continue;
        };
        let role = HotkeyRole::Hold;
        let variants = |b: &storage::ShortcutBinding| match platform {
            "macos" => either_side_chords(&binding_key_names(b)?),
            // Legacy native shortcuts have no required press order. Keep it
            // that way for both halves of a shared End + Right Shift.
            "windows" if b.press_order.is_empty() => native_chord_from_binding(b, platform)
                .map(|chord| vec![chord])
                .or_else(|| ordered_windows_chords(b)),
            "windows" => ordered_windows_chords(b),
            _ => None,
        };
        let chords =
            variants(binding).ok_or_else(|| invalid_binding_error(role, index, binding))?;
        for (other, list) in bindings {
            for (i, b) in list.iter().enumerate() {
                let Some(pos) = plan
                    .global
                    .iter()
                    .position(|entry| entry.role == other && entry.index == i)
                else {
                    continue;
                };
                let Some(keys) = variants(b) else { continue };
                if keys.iter().any(|key| {
                    chords.iter().any(|hold| {
                        hold.conflicts_with(key)
                            || hold.is_strict_subset_of(key)
                            || key.is_strict_subset_of(hold)
                    })
                }) {
                    plan.global.remove(pos);
                    for chord in keys {
                        plan.native.push(RegisteredNativeHotkey {
                            role: other,
                            index: i,
                            chord,
                            display: binding_display(b),
                        });
                    }
                }
            }
        }
        for chord in chords {
            if let Some(conflict) = plan.native.iter().find(|entry| {
                entry.chord.conflicts_with(&chord)
                    && !matches!(
                        entry.role,
                        HotkeyRole::Dictation | HotkeyRole::TranslateSelection
                    )
            }) {
                return Err(conflict_error(role, index, conflict.role, conflict.index));
            }
            plan.native.push(RegisteredNativeHotkey {
                role,
                index,
                chord,
                display: binding_display(binding),
            });
        }
    }
    if let Some(binding) = config.switch_language.as_ref() {
        push_switch_language_hotkey(&mut plan, binding, platform)?;
    }
    push_translate_stop_keys(&mut plan, translate_bindings, platform);

    if !ordered_primaries.is_empty() && config.dictation_mode == "hold" {
        for short in plan.native.iter().filter(|entry| {
            matches!(
                entry.role,
                HotkeyRole::Dictation | HotkeyRole::TranslateSelection
            )
        }) {
            if let Some(long) = plan
                .native
                .iter()
                .find(|entry| entry.chord.has_ordered_prefix(&short.chord))
            {
                return Err(HotkeyPairError::OrderedHoldPrefix {
                    short: short.display.clone(),
                    long: long.display.clone(),
                });
            }
        }
    }
    // Windows can register bare End directly. Keep it in the native matcher when another
    // native chord uses End, so the matcher can still prefer the longer chord.
    if platform == "windows" {
        let mut end_chords = plan
            .native
            .iter()
            .enumerate()
            .filter(|(_, entry)| entry.chord.contains(native_keys::WIN_VK_END));
        if let Some((index, entry)) = end_chords.next() {
            if entry.chord.keys == [native_keys::WIN_VK_END]
                && !matches!(entry.role, HotkeyRole::SwitchLanguage | HotkeyRole::Hold)
                && end_chords.next().is_none()
            {
                let entry = plan.native.remove(index);
                plan.global.push(RegisteredGlobalHotkey {
                    role: entry.role,
                    index: entry.index,
                    shortcut: Shortcut::new(None, Code::End),
                });
            }
        }
    }

    Ok(plan)
}

/// Plan `translate-pill-and-keys`: the keys that stop a running Translate recording. For each
/// Translate binding that is its first key on its own ("End" of `End+RightShift`, "Ctrl" of
/// `Ctrl+Option+T`; generic modifiers on either side). When the binding itself goes through
/// the global-shortcut plugin, the whole binding is added too, so the first key waits for its
/// release while the rest of the shortcut may still follow (as it does for a native binding).
/// Only macOS has the native listener. A stop key with the same keys as a Switch language key
/// is left out: that key switches, and the whole Translate shortcut still stops.
fn push_translate_stop_keys(
    plan: &mut HotkeyRegistrationPlan,
    translate_bindings: &[storage::ShortcutBinding],
    platform: &str,
) {
    if platform != "macos" {
        // TODO(windows): generate Windows VK `translate_stop` chords alongside Windows `SwitchLanguage` support.
        return;
    }
    for (index, binding) in translate_bindings.iter().enumerate() {
        let Some(names) = binding_key_names(binding) else {
            continue;
        };
        let mut chords = names
            .first()
            .and_then(|first| either_side_chords(std::slice::from_ref(first)))
            .unwrap_or_default();
        if native_chord_from_binding(binding, platform).is_none() {
            chords.extend(either_side_chords(&names).unwrap_or_default());
        }
        for chord in chords {
            let switches = plan.native.iter().any(|registered| {
                registered.role == HotkeyRole::SwitchLanguage && registered.chord == chord
            });
            let known = plan
                .translate_stop
                .iter()
                .any(|registered| registered.chord == chord);
            if switches || known {
                continue;
            }
            plan.translate_stop.push(RegisteredNativeHotkey {
                role: HotkeyRole::StopTranslate,
                index,
                chord,
                display: binding_display(binding),
            });
        }
    }
}

/// Adds the Switch language shortcut. It always goes through the native listener, because
/// that listener can ignore it until a Translate recording runs; a global shortcut would take
/// the key away from every app all the time. Generic modifiers mean either side, so `Shift`
/// becomes two chords, Left Shift and Right Shift. Only macOS has this listener; elsewhere the
/// shortcut is left out.
fn push_switch_language_hotkey(
    plan: &mut HotkeyRegistrationPlan,
    binding: &storage::ShortcutBinding,
    platform: &str,
) -> Result<(), HotkeyPairError> {
    let role = HotkeyRole::SwitchLanguage;
    let chords = match platform {
        "macos" => binding_key_names(binding).and_then(|names| either_side_chords(&names)),
        "windows" => ordered_windows_chords(binding),
        _ => return Ok(()),
    }
    .ok_or_else(|| invalid_binding_error(role, 0, binding))?;
    for chord in chords {
        if let Some(conflict) = native_conflict(plan, &chord) {
            if conflict.role == role {
                continue;
            }
            // A shared Shift can still switch languages during a Translate run.
            if !plan
                .native
                .iter()
                .any(|entry| entry.role == HotkeyRole::Hold && entry.chord.conflicts_with(&chord))
            {
                return Err(conflict_error(role, 0, conflict.role, conflict.index));
            }
        }
        plan.native.push(RegisteredNativeHotkey {
            role,
            index: 0,
            chord,
            display: binding_display(binding),
        });
    }
    Ok(())
}

/// All macOS chords a binding stands for when generic modifiers (`Shift`, `Ctrl`, `Option`,
/// `Command`) may be pressed on either side. `None` when a key is not in the native table.
fn either_side_chords(names: &[String]) -> Option<Vec<NativeChord>> {
    let mut combinations: Vec<Vec<u16>> = vec![Vec::new()];
    for name in names {
        let sides: Vec<&str> = match name.as_str() {
            "Shift" => vec!["LeftShift", "RightShift"],
            "Ctrl" => vec!["LeftControl", "RightControl"],
            "Option" | "Alt" => vec!["LeftOption", "RightOption"],
            "Command" | "Super" => vec!["LeftCommand", "RightCommand"],
            other => vec![other],
        };
        let codes = sides
            .iter()
            .map(|side| native_keys::key_by_name(side).map(|key| key.code))
            .collect::<Option<Vec<u16>>>()?;
        combinations = combinations
            .iter()
            .flat_map(|prefix| {
                codes.iter().map(move |code| {
                    let mut next = prefix.clone();
                    next.push(*code);
                    next
                })
            })
            .collect();
    }
    combinations.into_iter().map(NativeChord::new).collect()
}

pub fn registered_hotkeys_from_config(
    config: &storage::HotkeyConfig,
) -> Result<Vec<RegisteredHotkey>, HotkeyPairError> {
    Ok(hotkey_registration_plan_from_config(config)?.global)
}

pub fn role_for_shortcut(plan: &[RegisteredHotkey], shortcut: &Shortcut) -> Option<HotkeyRole> {
    plan.iter()
        .find(|registered| shortcuts_match(&registered.shortcut, shortcut))
        .map(|registered| registered.role)
}

pub fn role_for_global_shortcut(
    plan: &HotkeyRegistrationPlan,
    shortcut: &Shortcut,
) -> Option<HotkeyRole> {
    plan.global
        .iter()
        .find(|registered| shortcuts_match(&registered.shortcut, shortcut))
        .map(|registered| registered.role)
}

pub fn default_shortcut() -> Shortcut {
    let default_hotkey = storage::AppConfig::default().hotkey;
    let fallback = {
        #[cfg(target_os = "macos")]
        {
            Shortcut::new(Some(Modifiers::ALT), Code::Slash)
        }
        #[cfg(not(target_os = "macos"))]
        {
            Shortcut::new(Some(Modifiers::CONTROL), Code::Slash)
        }
    };
    parse_hotkey(&default_hotkey).unwrap_or(fallback)
}

pub fn default_ask_shortcut() -> Shortcut {
    let default_hotkey = storage::AppConfig::default().ask_hotkey;
    let fallback = {
        #[cfg(target_os = "macos")]
        {
            Shortcut::new(Some(Modifiers::SUPER), Code::Period)
        }
        #[cfg(not(target_os = "macos"))]
        {
            Shortcut::new(Some(Modifiers::CONTROL), Code::Period)
        }
    };
    parse_hotkey(&default_hotkey).unwrap_or(fallback)
}

fn shortcuts_match(a: &Shortcut, b: &Shortcut) -> bool {
    a.mods == b.mods && a.key == b.key
}

pub fn hotkeys_conflict(left: &str, right: &str) -> bool {
    if let (Some(left), Some(right)) = (
        storage::ShortcutBinding::from_hotkey(left),
        storage::ShortcutBinding::from_hotkey(right),
    ) {
        if storage::shortcut_binding_identity(&left) == storage::shortcut_binding_identity(&right) {
            return true;
        }
    }

    match (parse_hotkey(left), parse_hotkey(right)) {
        (Some(left), Some(right)) => shortcuts_match(&left, &right),
        _ => false,
    }
}

pub fn shortcut_from_binding(binding: &storage::ShortcutBinding) -> Option<Shortcut> {
    binding.to_hotkey_string().as_deref().and_then(parse_hotkey)
}

pub fn binding_is_valid_for_registration(binding: &storage::ShortcutBinding) -> bool {
    binding_is_valid_for_platform(binding, std::env::consts::OS)
}

pub fn binding_is_valid_for_platform(binding: &storage::ShortcutBinding, platform: &str) -> bool {
    native_chord_from_binding(binding, platform).is_some()
        || shortcut_from_binding(binding).is_some()
}

pub fn validate_hotkey_pair(
    dictation_hotkey: &str,
    ask_hotkey: &str,
) -> Result<(), HotkeyPairError> {
    let dictation = storage::ShortcutBinding::from_hotkey(dictation_hotkey)
        .ok_or_else(|| HotkeyPairError::InvalidDictationHotkey(dictation_hotkey.to_string()))?;
    let ask = storage::ShortcutBinding::from_hotkey(ask_hotkey)
        .ok_or_else(|| HotkeyPairError::InvalidAskHotkey(ask_hotkey.to_string()))?;
    let config = storage::HotkeyConfig {
        dictation_bindings: vec![dictation.clone()],
        ask_bindings: vec![ask.clone()],
        translate_bindings: Vec::new(),
        dictation,
        ask: Some(ask),
        translate: None,
        edit_selection: None,
        switch_scene: None,
        open_app: None,
        dictation_mode: "hold".to_string(),
        switch_language: None,
        hold_shortcuts: crate::storage::default_hold_shortcuts(),
    };

    hotkey_registration_plan_from_config(&config).map(|_| ())
}

pub fn validate_hotkey_config(config: &storage::HotkeyConfig) -> Result<(), HotkeyPairError> {
    hotkey_registration_plan_from_config(config).map(|_| ())
}

pub(crate) fn validate_hotkey_config_for_platform(
    config: &storage::HotkeyConfig,
    platform: &str,
) -> Result<(), HotkeyPairError> {
    hotkey_registration_plan_from_config_for_platform(config, platform).map(|_| ())
}

fn is_ask_shortcut(handle: &tauri::AppHandle, shortcut: &Shortcut) -> bool {
    let ask_hotkey = handle
        .state::<AskHotkeyCache>()
        .0
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .clone();
    parse_hotkey(&ask_hotkey)
        .map(|configured| shortcuts_match(&configured, shortcut))
        .unwrap_or(false)
}

fn hotkey_role_for_shortcut(handle: &tauri::AppHandle, shortcut: &Shortcut) -> HotkeyRole {
    if let Some(role_cache) = handle.try_state::<HotkeyRoleCache>() {
        let plan = role_cache
            .0
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .clone();
        if let Some(role) = role_for_global_shortcut(&plan, shortcut) {
            return role;
        }
    }

    if is_ask_shortcut(handle, shortcut) {
        HotkeyRole::Ask
    } else {
        HotkeyRole::Dictation
    }
}

fn show_ask_result_window(handle: &tauri::AppHandle, result: &commands::ask::AskDictationResult) {
    // The shared path also keeps the answer's source links (plan `ask-web-search`), so the
    // panel can open them; a shortcut-driven answer skipped that before.
    if let Err(error) = commands::ask::show_answer_window(handle, result.clone()) {
        tracing::error!("Failed to show Ask result window: {}", error);
    }
}

fn show_ask_error_window(handle: &tauri::AppHandle, message: String) {
    handle
        .state::<commands::ask::AskDictationState>()
        .set_pending_error(message.clone());
    match crate::show_ask_popup_window(handle) {
        Ok(window) => {
            let _ = window.emit("ask:error", message);
        }
        Err(error) => {
            tracing::error!("Failed to show Ask error window: {}", error);
        }
    }
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
enum AskShortcutAction {
    Start,
    Stop,
    StopAfterStart,
    Ignore,
}

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
enum RecordingShortcutAction {
    Start {
        options: pipeline::PipelineStartOptions,
    },
    Stop,
    Ignore,
}

fn ask_shortcut_action(
    event_state: ShortcutState,
    is_recording: bool,
    is_starting: bool,
    is_busy: bool,
) -> AskShortcutAction {
    if event_state == ShortcutState::Released {
        return AskShortcutAction::Ignore;
    }

    if is_recording {
        return AskShortcutAction::Stop;
    }

    if is_starting {
        return AskShortcutAction::StopAfterStart;
    }

    if is_busy {
        return AskShortcutAction::Ignore;
    }

    AskShortcutAction::Start
}

fn recording_shortcut_action(
    hotkey_mode: &str,
    event_state: ShortcutState,
    pipeline_state: pipeline::PipelineState,
    options: pipeline::PipelineStartOptions,
) -> RecordingShortcutAction {
    let is_toggle_mode = hotkey_mode == "toggle";

    match (is_toggle_mode, event_state, pipeline_state) {
        (true, ShortcutState::Released, _) => RecordingShortcutAction::Ignore,
        (true, ShortcutState::Pressed, pipeline::PipelineState::Idle) => {
            RecordingShortcutAction::Start { options }
        }
        (true, ShortcutState::Pressed, _) => RecordingShortcutAction::Stop,
        (false, ShortcutState::Pressed, pipeline::PipelineState::Idle) => {
            RecordingShortcutAction::Start { options }
        }
        (false, ShortcutState::Pressed, _) => RecordingShortcutAction::Ignore,
        (false, ShortcutState::Released, _) => RecordingShortcutAction::Stop,
    }
}

pub(crate) async fn stop_ask_shortcut(handle: tauri::AppHandle) {
    if !handle
        .state::<commands::ask::AskDictationState>()
        .is_recording()
    {
        return;
    }

    let ask_state = handle.state::<commands::ask::AskDictationState>();
    let config_state = handle.state::<storage::ConfigManager>();
    let client = handle.state::<reqwest::Client>();

    match commands::ask::stop_ask_dictation(handle.clone(), ask_state, config_state, client).await {
        Ok(result) if result.should_show_window() => show_ask_result_window(&handle, &result),
        Ok(_) => {}
        Err(message) if message == "Ask dictation is not recording" => {}
        Err(message) if message == commands::ask::ASK_CANCELLED_ERROR => {}
        Err(message) if message == commands::ask::ASK_NO_SPEECH_ERROR => {
            commands::ask::show_no_speech(&handle)
        }
        Err(message) => show_ask_error_window(&handle, message),
    }
}

fn start_ask_shortcut(handle: tauri::AppHandle) {
    start_ask(handle, false);
}

/// Plan `hands-free-mode`: starts Ask after the wake phrase, exactly like the Ask shortcut, but
/// marked so the request is routed by meaning (`hands_free::routing`) when it stops.
pub(crate) fn start_ask_hands_free(handle: tauri::AppHandle) {
    start_ask(handle, true);
}

fn start_ask(handle: tauri::AppHandle, hands_free: bool) {
    let did_reserve_start = {
        let ask_state = handle.state::<commands::ask::AskDictationState>();
        let reserved = ask_state.try_begin_starting();
        if reserved && hands_free {
            ask_state.mark_hands_free();
        }
        reserved
    };
    if !did_reserve_start {
        return;
    }

    tauri::async_runtime::spawn(async move {
        let ask_state = handle.state::<commands::ask::AskDictationState>();
        let config_state = handle.state::<storage::ConfigManager>();
        let client = handle.state::<reqwest::Client>();

        if let Err(message) = commands::ask::start_reserved_ask_dictation(
            handle.clone(),
            ask_state,
            config_state,
            client,
            true,
        )
        .await
        {
            show_ask_error_window(&handle, message);
            return;
        }

        if handle
            .state::<commands::ask::AskDictationState>()
            .take_stop_after_start()
        {
            stop_ask_shortcut(handle).await;
        }
    });
}

fn handle_ask_shortcut(handle: tauri::AppHandle, action: AskShortcutAction) {
    match action {
        AskShortcutAction::Start => start_ask_shortcut(handle),
        AskShortcutAction::Stop => {
            tauri::async_runtime::spawn(stop_ask_shortcut(handle));
        }
        AskShortcutAction::StopAfterStart => {
            let _ = handle
                .state::<commands::ask::AskDictationState>()
                .request_stop_after_start();
        }
        AskShortcutAction::Ignore => {}
    }
}

fn handle_recording_shortcut(handle: tauri::AppHandle, action: RecordingShortcutAction) {
    match action {
        RecordingShortcutAction::Start { options } => {
            tauri::async_runtime::spawn(async move {
                if handle.state::<commands::ask::AskDictationState>().is_busy() {
                    return;
                }

                let pipeline = handle.state::<pipeline::PipelineHandle>();
                if let Err(e) = pipeline.start_with_options(options).await {
                    tracing::error!("Failed to start recording: {}", e);
                    let _ = crate::capsule_state::publish_error(&handle, e.to_string());
                }
            });
        }
        RecordingShortcutAction::Stop => {
            tauri::async_runtime::spawn(async move {
                if handle.state::<commands::ask::AskDictationState>().is_busy() {
                    return;
                }

                let pipeline = handle.state::<pipeline::PipelineHandle>();
                if let Err(e) = pipeline.stop().await {
                    tracing::error!("Failed to stop recording: {}", e);
                    let _ = crate::capsule_state::publish_error(&handle, e.to_string());
                }
            });
        }
        RecordingShortcutAction::Ignore => {}
    }
}

fn handle_advanced_role_shortcut(
    handle: tauri::AppHandle,
    role: HotkeyRole,
    event_state: ShortcutState,
) {
    if event_state != ShortcutState::Pressed {
        return;
    }
    let _ = handle.emit("hotkey:role", role.as_str());
}

/// What Escape does right now (plans `pill-follows-cursor-and-escape`, `copy-when-no-field` and
/// `ask-panel-above-pill`).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum EscapeAction {
    /// Nothing of Munia's is up: Escape goes to the focused app as usual.
    PassThrough,
    /// An Ask is starting, recording or thinking: cancel it.
    CancelAsk,
    /// A dictation or Translate run is active (preparing, recording, transcribing, polishing,
    /// pasting): abort it.
    AbortRun,
    /// The Copy pill is up after a run: close it.
    CloseCopyPill,
    /// The Ask answer panel is open above the pill: close it.
    CloseAskPanel,
    CloseCapsuleError,
}

/// Decides what Escape does. A run wins over the Copy pill and the Ask panel (a new run closes
/// them anyway). Escape is Munia's only while one of these is up; otherwise it reaches the
/// focused app.
pub fn escape_action(
    pipeline_state: pipeline::PipelineState,
    ask_busy: bool,
    copy_pill_up: bool,
    ask_panel_open: bool,
    capsule_error_visible: bool,
) -> EscapeAction {
    if ask_busy {
        EscapeAction::CancelAsk
    } else if pipeline_state != pipeline::PipelineState::Idle {
        EscapeAction::AbortRun
    } else if copy_pill_up {
        EscapeAction::CloseCopyPill
    } else if ask_panel_open {
        EscapeAction::CloseAskPanel
    } else if capsule_error_visible {
        EscapeAction::CloseCapsuleError
    } else {
        EscapeAction::PassThrough
    }
}

#[cfg(target_os = "windows")]
pub(crate) fn escape_card_visible(handle: &tauri::AppHandle) -> bool {
    crate::ask_panel::is_open(handle)
        || crate::overlay_window::capsule_error_visible(handle)
        || handle
            .try_state::<pipeline::PipelineHandle>()
            .is_some_and(|run| run.has_copy_offer())
}

fn current_escape_action(handle: &tauri::AppHandle) -> EscapeAction {
    let ask_busy = handle
        .try_state::<commands::ask::AskDictationState>()
        .is_some_and(|ask| ask.is_busy());
    let pipeline = handle.try_state::<pipeline::PipelineHandle>();
    let pipeline_state = pipeline
        .as_ref()
        .map_or(pipeline::PipelineState::Idle, |pipeline| {
            pipeline.current_state()
        });
    let copy_pill_up = pipeline
        .as_ref()
        .is_some_and(|pipeline| pipeline.has_copy_offer());
    escape_action(
        pipeline_state,
        ask_busy,
        copy_pill_up,
        crate::ask_panel::is_open(handle),
        crate::overlay_window::capsule_error_visible(handle),
    )
}

/// The Escape gate for the native key listener: true when Escape is Munia's (it is then
/// swallowed). Runs on the listener thread for each Escape press, so it only reads state.
pub fn escape_gate(handle: &tauri::AppHandle) -> bool {
    let action = current_escape_action(handle);
    crate::capsule_diagnostics::key_event(crate::capsule_diagnostics::KeyDiagnostic::Gate(action));
    action != EscapeAction::PassThrough
}

/// Escape was pressed while it is Munia's: cancel the run exactly like the pill's cancel
/// button (Ask cancel for an Ask run, abort for dictation and Translate), or close the Copy
/// pill or the Ask panel. Runs off the listener thread, because stopping audio capture may take
/// a moment.
fn cancel_active_run(handle: tauri::AppHandle) {
    tauri::async_runtime::spawn_blocking(move || {
        let action = current_escape_action(&handle);
        tracing::info!(target: crate::capsule_diagnostics::LOG_TARGET,
            at_ms = crate::capsule_diagnostics::elapsed_ms(),
            ?action,
            "Capsule Escape dispatch"
        );
        match action {
            EscapeAction::CancelAsk => {
                tracing::info!("Escape: cancelling Ask");
                commands::ask::cancel_ask_run(&handle);
            }
            EscapeAction::AbortRun => {
                tracing::info!("Escape: cancelling the current run");
                handle.state::<pipeline::PipelineHandle>().abort();
            }
            EscapeAction::CloseCopyPill => {
                tracing::info!("Escape: closing the Copy pill");
                handle
                    .state::<pipeline::PipelineHandle>()
                    .dismiss_copy_offer();
            }
            EscapeAction::CloseAskPanel => {
                tracing::info!("Escape: closing the Ask panel");
                crate::ask_panel::close(&handle);
            }
            EscapeAction::CloseCapsuleError => {
                crate::overlay_window::dismiss_capsule_error(&handle)
            }
            EscapeAction::PassThrough => {}
        }
    });
}

/// The role of the run that is active now (Ask, Translate or dictation), if any. Used to
/// cancel a run when the onboarding shortcut gate stops allowing it.
pub fn active_run_role(handle: &tauri::AppHandle) -> Option<HotkeyRole> {
    if handle
        .try_state::<commands::ask::AskDictationState>()
        .is_some_and(|ask| ask.is_busy())
    {
        return Some(HotkeyRole::Ask);
    }
    let pipeline = handle.try_state::<pipeline::PipelineHandle>()?;
    if pipeline.current_state() == pipeline::PipelineState::Idle {
        None
    } else if pipeline.is_hold() {
        Some(HotkeyRole::Hold)
    } else if pipeline.is_translate_run() {
        Some(HotkeyRole::TranslateSelection)
    } else {
        Some(HotkeyRole::Dictation)
    }
}

/// Plan `onboarding-shortcut-gate`: cancel a run exactly like Escape does (Ask cancel, or
/// abort for dictation and Translate): nothing is pasted and the pill hides.
pub fn cancel_run(handle: &tauri::AppHandle, role: HotkeyRole) {
    if role == HotkeyRole::Ask {
        commands::ask::cancel_ask_run(handle);
    } else if let Some(pipeline) = handle.try_state::<pipeline::PipelineHandle>() {
        pipeline.abort();
    }
}

pub(crate) fn role_is_recording(handle: &tauri::AppHandle, role: HotkeyRole) -> bool {
    match role {
        HotkeyRole::Ask => handle
            .try_state::<commands::ask::AskDictationState>()
            .is_some_and(|ask| ask.is_recording()),
        HotkeyRole::TranslateSelection | HotkeyRole::Dictation => handle
            .try_state::<pipeline::PipelineHandle>()
            .is_some_and(|pipeline| {
                pipeline.current_state() == pipeline::PipelineState::Recording
                    && pipeline.is_translate_run() == (role == HotkeyRole::TranslateSelection)
            }),
        _ => false,
    }
}

pub(crate) fn stop_ordered_recording(handle: &tauri::AppHandle, role: HotkeyRole) {
    if crate::shortcut_gate::allows(handle, role) && role_is_recording(handle, role) {
        if role == HotkeyRole::Ask {
            handle_ask_shortcut(handle.clone(), AskShortcutAction::Stop);
        } else {
            handle_recording_shortcut(handle.clone(), RecordingShortcutAction::Stop);
        }
    }
}

pub fn handle_hotkey_role_event(
    handle: tauri::AppHandle,
    role: HotkeyRole,
    event_state: ShortcutState,
) {
    // Plan `onboarding-shortcut-gate`: during onboarding only the page's roles run.
    if !crate::shortcut_gate::allows(&handle, role) {
        return;
    }
    match role {
        HotkeyRole::Ask => {
            let ask_state = handle.state::<commands::ask::AskDictationState>();
            let action = ask_shortcut_action(
                event_state,
                ask_state.is_recording(),
                ask_state.is_starting(),
                ask_state.is_busy(),
            );
            handle_ask_shortcut(handle, action);
        }
        HotkeyRole::TranslateSelection => {
            let hotkey_mode = handle
                .state::<HotkeyModeCache>()
                .0
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .clone();
            // Pressing Translate again (or Dictate) while a Translate recording runs stops it
            // and pastes; the Switch language shortcut changes the language.
            let pipeline_state = handle.state::<pipeline::PipelineHandle>().current_state();
            let action = recording_shortcut_action(
                &hotkey_mode,
                event_state,
                pipeline_state,
                pipeline::PipelineStartOptions {
                    force_translate: true,
                },
            );
            handle_recording_shortcut(handle, action);
        }
        HotkeyRole::Dictation => {
            let ask_action = {
                let ask_state = handle.state::<commands::ask::AskDictationState>();
                let is_recording = ask_state.is_recording();
                let is_starting = ask_state.is_starting();
                if is_recording || is_starting {
                    Some(ask_shortcut_action(
                        event_state,
                        is_recording,
                        is_starting,
                        ask_state.is_busy(),
                    ))
                } else {
                    None
                }
            };
            if let Some(action) = ask_action {
                handle_ask_shortcut(handle, action);
                return;
            }

            let hotkey_mode = handle
                .state::<HotkeyModeCache>()
                .0
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .clone();
            let pipeline_state = handle.state::<pipeline::PipelineHandle>().current_state();
            let action = recording_shortcut_action(
                &hotkey_mode,
                event_state,
                pipeline_state,
                pipeline::PipelineStartOptions::default(),
            );
            handle_recording_shortcut(handle, action);
        }
        HotkeyRole::SwitchLanguage => {
            let pipeline = handle.state::<pipeline::PipelineHandle>();
            if commands::translation::switch_language_press_cycles_target(
                event_state,
                pipeline.current_state(),
                pipeline.is_translate_run(),
            ) {
                commands::translation::cycle_translation_target_from_shortcut(handle.clone());
            }
        }
        HotkeyRole::StopTranslate => {
            // The Translate shortcut's first key stops a running Translate recording (plan
            // `translate-pill-and-keys`); a late event after the recording ended does nothing.
            let pipeline = handle.state::<pipeline::PipelineHandle>();
            if commands::translation::stop_key_press_stops_recording(
                event_state,
                pipeline.current_state(),
                pipeline.is_translate_run(),
            ) {
                handle_recording_shortcut(handle.clone(), RecordingShortcutAction::Stop);
            }
        }
        HotkeyRole::Cancel => {
            if event_state == ShortcutState::Pressed {
                cancel_active_run(handle);
            }
        }
        role => handle_advanced_role_shortcut(handle, role, event_state),
    }
}

pub fn build_shortcut_handler(
    app_handle: tauri::AppHandle,
) -> impl Fn(&tauri::AppHandle, &Shortcut, tauri_plugin_global_shortcut::ShortcutEvent)
       + Send
       + Sync
       + 'static {
    move |_app, shortcut, event| {
        let handle = app_handle.clone();
        if crate::meeting::handle(&handle, shortcut, event.state) {
            return;
        }
        let role = hotkey_role_for_shortcut(&handle, shortcut);
        let state = if cfg!(target_os = "windows")
            && windows_release_trigger(
                role,
                &handle
                    .state::<HotkeyModeCache>()
                    .0
                    .lock()
                    .unwrap_or_else(|e| e.into_inner()),
            ) {
            if event.state == ShortcutState::Pressed {
                return;
            }
            ShortcutState::Pressed
        } else {
            event.state
        };
        handle_hotkey_role_event(handle, role, state);
    }
}

pub(crate) fn windows_release_trigger(role: HotkeyRole, mode: &str) -> bool {
    cfg!(target_os = "windows")
        && (role == HotkeyRole::SwitchLanguage
            || role == HotkeyRole::Ask
            || mode == "toggle"
                && matches!(role, HotkeyRole::Dictation | HotkeyRole::TranslateSelection))
}

pub fn parse_hotkey(s: &str) -> Option<Shortcut> {
    let parts: Vec<&str> = s.split('+').map(|p| p.trim()).collect();
    if parts.is_empty() {
        return None;
    }

    let mut modifiers = Modifiers::empty();
    let key_str = parts.last()?;

    for &part in &parts[..parts.len() - 1] {
        match part.to_lowercase().as_str() {
            "alt" | "option" => modifiers |= Modifiers::ALT,
            "ctrl" | "control" => modifiers |= Modifiers::CONTROL,
            "shift" => modifiers |= Modifiers::SHIFT,
            "meta" | "super" | "win" | "cmd" | "command" => modifiers |= Modifiers::SUPER,
            _ => return None,
        }
    }

    let code = match key_str.to_lowercase().as_str() {
        "space" => Code::Space,
        "tab" => Code::Tab,
        "enter" | "return" => Code::Enter,
        "backspace" => Code::Backspace,
        "escape" | "esc" => Code::Escape,
        "delete" => Code::Delete,
        "insert" => Code::Insert,
        "home" => Code::Home,
        "end" => Code::End,
        "pageup" => Code::PageUp,
        "pagedown" => Code::PageDown,
        "arrowup" | "up" => Code::ArrowUp,
        "arrowdown" | "down" => Code::ArrowDown,
        "arrowleft" | "left" => Code::ArrowLeft,
        "arrowright" | "right" => Code::ArrowRight,
        "f1" => Code::F1,
        "f2" => Code::F2,
        "f3" => Code::F3,
        "f4" => Code::F4,
        "f5" => Code::F5,
        "f6" => Code::F6,
        "f7" => Code::F7,
        "f8" => Code::F8,
        "f9" => Code::F9,
        "f10" => Code::F10,
        "f11" => Code::F11,
        "f12" => Code::F12,
        "a" => Code::KeyA,
        "b" => Code::KeyB,
        "c" => Code::KeyC,
        "d" => Code::KeyD,
        "e" => Code::KeyE,
        "f" => Code::KeyF,
        "g" => Code::KeyG,
        "h" => Code::KeyH,
        "i" => Code::KeyI,
        "j" => Code::KeyJ,
        "k" => Code::KeyK,
        "l" => Code::KeyL,
        "m" => Code::KeyM,
        "n" => Code::KeyN,
        "o" => Code::KeyO,
        "p" => Code::KeyP,
        "q" => Code::KeyQ,
        "r" => Code::KeyR,
        "s" => Code::KeyS,
        "t" => Code::KeyT,
        "u" => Code::KeyU,
        "v" => Code::KeyV,
        "w" => Code::KeyW,
        "x" => Code::KeyX,
        "y" => Code::KeyY,
        "z" => Code::KeyZ,
        "0" => Code::Digit0,
        "1" => Code::Digit1,
        "2" => Code::Digit2,
        "3" => Code::Digit3,
        "4" => Code::Digit4,
        "5" => Code::Digit5,
        "6" => Code::Digit6,
        "7" => Code::Digit7,
        "8" => Code::Digit8,
        "9" => Code::Digit9,
        "/" | "slash" => Code::Slash,
        "\\" | "backslash" => Code::Backslash,
        "." | "period" | "。" => Code::Period,
        "," | "comma" => Code::Comma,
        ";" | "semicolon" => Code::Semicolon,
        "'" | "quote" => Code::Quote,
        "`" | "backquote" => Code::Backquote,
        "-" | "minus" => Code::Minus,
        "=" | "equal" => Code::Equal,
        "[" | "bracketleft" => Code::BracketLeft,
        "]" | "bracketright" => Code::BracketRight,
        _ => return None,
    };

    let mods = if modifiers.is_empty() {
        None
    } else {
        Some(modifiers)
    };
    Some(Shortcut::new(mods, code))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_parse_hotkey_ctrl_slash() {
        let s = parse_hotkey("Ctrl+/");
        assert!(s.is_some());
        let s = s.unwrap();
        assert_eq!(s.mods, Modifiers::CONTROL);
        assert_eq!(s.key, Code::Slash);
    }

    #[test]
    fn test_parse_hotkey_ctrl_shift_a() {
        let s = parse_hotkey("Ctrl+Shift+A");
        assert!(s.is_some());
        let s = s.unwrap();
        assert_eq!(s.mods, Modifiers::CONTROL | Modifiers::SHIFT);
        assert_eq!(s.key, Code::KeyA);
    }

    #[test]
    fn test_parse_hotkey_case_insensitive() {
        let s = parse_hotkey("cTrL+/");
        assert!(s.is_some());
        let s = s.unwrap();
        assert_eq!(s.mods, Modifiers::CONTROL);
        assert_eq!(s.key, Code::Slash);
    }

    #[test]
    fn test_parse_hotkey_option_slash() {
        let s = parse_hotkey("Option+/");
        assert!(s.is_some());
        let s = s.unwrap();
        assert_eq!(s.mods, Modifiers::ALT);
        assert_eq!(s.key, Code::Slash);
    }

    #[test]
    fn test_parse_hotkey_command_period() {
        for hotkey in ["Command+.", "Command+。"] {
            let s = parse_hotkey(hotkey);
            assert!(s.is_some(), "Failed to parse {hotkey}");
            let s = s.unwrap();
            assert_eq!(s.mods, Modifiers::SUPER);
            assert_eq!(s.key, Code::Period);
        }
    }

    #[test]
    fn test_parse_hotkey_ctrl_period() {
        let s = parse_hotkey("Ctrl+.");
        assert!(s.is_some());
        let s = s.unwrap();
        assert_eq!(s.mods, Modifiers::CONTROL);
        assert_eq!(s.key, Code::Period);
    }

    #[test]
    fn validates_distinct_hotkey_pair() {
        assert!(validate_hotkey_pair("Ctrl+/", "Ctrl+.").is_ok());
    }

    #[test]
    fn rejects_conflicting_hotkey_pair() {
        assert_eq!(
            validate_hotkey_pair("Ctrl+/", "Control+Slash").unwrap_err(),
            HotkeyPairError::ConflictingHotkeys
        );
    }

    #[test]
    fn rejects_invalid_dictation_hotkey() {
        assert_eq!(
            validate_hotkey_pair("Ctrl+Nope", "Ctrl+.").unwrap_err(),
            HotkeyPairError::InvalidDictationHotkey("Ctrl+Nope".to_string())
        );
    }

    #[test]
    fn rejects_invalid_ask_hotkey() {
        assert_eq!(
            validate_hotkey_pair("Ctrl+/", "Ctrl+Nope").unwrap_err(),
            HotkeyPairError::InvalidAskHotkey("Ctrl+Nope".to_string())
        );
    }

    #[test]
    fn invalid_advanced_role_hotkey_is_not_reported_as_ask_hotkey() {
        let mut config = storage::HotkeyConfig::from_legacy("Ctrl+/", "Ctrl+.", "hold");
        config.translate = Some(storage::ShortcutBinding {
            primary: "Nope".to_string(),
            modifiers: vec!["Ctrl".to_string()],
            press_order: Vec::new(),
        });

        assert_eq!(
            validate_hotkey_config(&config).unwrap_err(),
            HotkeyPairError::InvalidRoleHotkey {
                role: "translate",
                value: "Nope".to_string(),
            }
        );
    }

    #[test]
    fn validates_typed_hotkey_config_and_rejects_role_collisions() {
        let mut config = storage::HotkeyConfig::from_legacy("Ctrl+/", "Ctrl+.", "hold");

        assert!(validate_hotkey_config(&config).is_ok());

        config.ask = Some(storage::ShortcutBinding {
            primary: "/".to_string(),
            modifiers: vec!["Control".to_string()],
            press_order: Vec::new(),
        });
        config.ask_bindings = config.ask.clone().into_iter().collect();

        assert_eq!(
            validate_hotkey_config(&config).unwrap_err(),
            HotkeyPairError::ConflictingHotkeys
        );
    }

    #[test]
    fn native_single_key_dictation_uses_native_adapter_plan() {
        let dictation = storage::ShortcutBinding {
            primary: "RightAlt".to_string(),
            modifiers: vec![],
            press_order: Vec::new(),
        };
        let ask = storage::ShortcutBinding::from_hotkey("Ctrl+.");
        let config = storage::HotkeyConfig {
            dictation_bindings: vec![dictation.clone()],
            ask_bindings: ask.clone().into_iter().collect(),
            translate_bindings: Vec::new(),
            dictation,
            ask,
            translate: None,
            edit_selection: None,
            switch_scene: None,
            open_app: None,
            dictation_mode: "toggle".to_string(),
            switch_language: None,
            hold_shortcuts: crate::storage::default_hold_shortcuts(),
        };

        let plan = hotkey_registration_plan_from_config_for_platform(&config, "windows").unwrap();

        assert_eq!(plan.native.len(), 1);
        assert_eq!(plan.native[0].role, HotkeyRole::Dictation);
        assert_eq!(plan.native[0].chord, NativeChord::new([0xA5]).unwrap());
        assert_eq!(plan.global.len(), 1);
        assert_eq!(plan.global[0].role, HotkeyRole::Ask);
    }

    #[test]
    fn native_typeless_mode_shortcuts_use_native_adapter_plan() {
        let dictation = storage::ShortcutBinding::from_hotkey("Fn").unwrap();
        let ask = storage::ShortcutBinding::from_hotkey("Fn+Space");
        let translate = storage::ShortcutBinding::from_hotkey("Fn+LeftShift");
        let config = storage::HotkeyConfig {
            dictation_bindings: vec![dictation.clone()],
            ask_bindings: ask.clone().into_iter().collect(),
            translate_bindings: translate.clone().into_iter().collect(),
            dictation,
            ask,
            translate,
            edit_selection: None,
            switch_scene: None,
            open_app: None,
            dictation_mode: "toggle".to_string(),
            switch_language: None,
            hold_shortcuts: crate::storage::default_hold_shortcuts(),
        };

        let plan = hotkey_registration_plan_from_config_for_platform(&config, "macos").unwrap();

        assert!(plan.global.is_empty());
        assert!(plan.native.iter().any(|entry| {
            entry.role == HotkeyRole::Dictation && entry.chord == mac_chord(&["Fn"])
        }));
        assert!(plan.native.iter().any(|entry| {
            entry.role == HotkeyRole::Ask && entry.chord == mac_chord(&["Fn", "Space"])
        }));
        assert!(plan.native.iter().any(|entry| {
            entry.role == HotkeyRole::TranslateSelection
                && entry.chord == mac_chord(&["Fn", "LeftShift"])
        }));
    }

    fn end_hotkey_config() -> storage::HotkeyConfig {
        let dictation = storage::ShortcutBinding::from_hotkey("End").unwrap();
        let ask = storage::ShortcutBinding::from_hotkey("End+RightShift").unwrap();
        let translate = storage::ShortcutBinding::from_hotkey("End+RightControl").unwrap();
        storage::HotkeyConfig {
            dictation_bindings: vec![dictation.clone()],
            ask_bindings: vec![ask.clone()],
            translate_bindings: vec![translate.clone()],
            dictation,
            ask: Some(ask),
            translate: Some(translate),
            edit_selection: None,
            switch_scene: None,
            open_app: None,
            dictation_mode: "hold".to_string(),
            switch_language: None,
            hold_shortcuts: crate::storage::default_hold_shortcuts(),
        }
    }

    #[test]
    fn end_family_bindings_register_as_native_on_macos() {
        let plan = hotkey_registration_plan_from_config_for_platform(&end_hotkey_config(), "macos")
            .unwrap();

        assert!(plan.global.is_empty());
        let chords: Vec<_> = plan
            .native
            .iter()
            .map(|entry| entry.chord.clone())
            .collect();
        assert_eq!(
            chords,
            vec![
                mac_chord(&["End"]),
                mac_chord(&["End", "RightShift"]),
                mac_chord(&["End", "RightControl"]),
            ]
        );
    }

    #[test]
    fn bare_end_registers_globally_on_windows_and_linux() {
        let binding = storage::ShortcutBinding::from_hotkey("End").unwrap();
        let chord = storage::ShortcutBinding::from_hotkey("End+RightShift").unwrap();

        assert!(binding_is_valid_for_platform(&binding, "linux"));
        assert!(!binding_is_valid_for_platform(&chord, "linux"));
        assert!(binding_is_valid_for_platform(&binding, "windows"));
        assert!(binding_is_valid_for_platform(&chord, "windows"));

        let config = storage::HotkeyConfig::from_legacy("End", "Ctrl+.", "hold");
        let plan = hotkey_registration_plan_from_config_for_platform(&config, "windows").unwrap();
        assert!(plan.global.iter().any(|entry| {
            entry.role == HotkeyRole::Dictation && entry.shortcut == Shortcut::new(None, Code::End)
        }));
        assert!(!plan
            .native
            .iter()
            .any(|entry| entry.role == HotkeyRole::Dictation));
    }

    #[test]
    fn end_family_shares_the_native_matcher_on_windows() {
        let plan =
            hotkey_registration_plan_from_config_for_platform(&end_hotkey_config(), "windows")
                .unwrap();

        assert!(plan.global.is_empty());
        assert_eq!(plan.native.len(), 3);
        assert!(plan.native.iter().any(|entry| {
            entry.role == HotkeyRole::Dictation && entry.chord.keys == [native_keys::WIN_VK_END]
        }));
    }

    #[test]
    fn windows_distinguishes_ordered_and_legacy_end_shortcuts() {
        let mut config = storage::HotkeyConfig::from_legacy("End", "Shift+End", "toggle");
        let mut translate = storage::ShortcutBinding::from_hotkey("Shift+End").unwrap();
        translate.press_order = vec!["End".into(), "Shift".into()];
        config.translate = Some(translate.clone());
        config.translate_bindings = vec![translate.clone()];
        let plan = hotkey_registration_plan_from_config_for_platform(&config, "windows").unwrap();
        assert!(plan.global.is_empty());
        assert_eq!(
            plan.native
                .iter()
                .filter(|entry| entry.role != HotkeyRole::SwitchLanguage)
                .count(),
            5
        );

        config.dictation_mode = "hold".into();
        assert!(matches!(
            hotkey_registration_plan_from_config_for_platform(&config, "windows"),
            Err(HotkeyPairError::OrderedHoldPrefix { .. })
        ));
        config.dictation_mode = "toggle".into();
        translate.press_order.reverse();
        config.translate_bindings = vec![translate];
        assert!(matches!(
            hotkey_registration_plan_from_config_for_platform(&config, "windows"),
            Err(HotkeyPairError::ConflictingRoleHotkeys { .. })
        ));
    }

    #[test]
    fn fn_dictation_conflicts_with_fn_ask_binding() {
        let dictation = storage::ShortcutBinding {
            primary: "Fn".to_string(),
            modifiers: vec![],
            press_order: Vec::new(),
        };
        let ask = storage::ShortcutBinding {
            primary: "Fn".to_string(),
            modifiers: vec![],
            press_order: Vec::new(),
        };
        let config = storage::HotkeyConfig {
            dictation_bindings: vec![dictation.clone()],
            ask_bindings: vec![ask.clone()],
            translate_bindings: Vec::new(),
            dictation,
            ask: Some(ask),
            translate: None,
            edit_selection: None,
            switch_scene: None,
            open_app: None,
            dictation_mode: "toggle".to_string(),
            switch_language: None,
            hold_shortcuts: crate::storage::default_hold_shortcuts(),
        };

        assert_eq!(
            hotkey_registration_plan_from_config_for_platform(&config, "macos").unwrap_err(),
            HotkeyPairError::ConflictingHotkeys
        );
    }

    #[test]
    fn new_install_default_hotkeys_have_platform_registration_plan() {
        let config = storage::AppConfig::new_install_default();
        let plan = crate::hotkey::hotkey_registration_plan_from_config(&config.hotkeys).unwrap();

        #[cfg(target_os = "macos")]
        {
            assert!(plan.native.iter().any(|entry| {
                entry.role == HotkeyRole::Dictation && entry.chord == mac_chord(&["Fn"])
            }));
            assert!(plan.native.iter().any(|entry| {
                entry.role == HotkeyRole::Ask && entry.chord == mac_chord(&["Fn", "Space"])
            }));
            assert!(plan.native.iter().any(|entry| {
                entry.role == HotkeyRole::TranslateSelection
                    && entry.chord == mac_chord(&["Fn", "LeftShift"])
            }));
            assert!(!plan
                .global
                .iter()
                .any(|entry| entry.role == HotkeyRole::Dictation));
        }

        #[cfg(target_os = "windows")]
        {
            assert!(plan
                .global
                .iter()
                .any(|entry| entry.role == HotkeyRole::Dictation));
            assert!(plan
                .global
                .iter()
                .any(|entry| entry.role == HotkeyRole::Ask));
            assert!(plan
                .global
                .iter()
                .any(|entry| entry.role == HotkeyRole::TranslateSelection));
            assert!(plan
                .native
                .iter()
                .all(|entry| entry.role == HotkeyRole::SwitchLanguage));
        }

        #[cfg(all(not(target_os = "macos"), not(target_os = "windows")))]
        {
            assert!(plan
                .global
                .iter()
                .any(|entry| entry.role == HotkeyRole::Dictation));
            assert!(!plan
                .native
                .iter()
                .any(|entry| entry.role == HotkeyRole::Dictation));
        }
    }

    #[test]
    fn hotkey_registration_plan_includes_all_configured_roles() {
        let mut config = storage::HotkeyConfig::from_legacy("Ctrl+/", "Ctrl+.", "hold");
        config.translate = storage::ShortcutBinding::from_hotkey("Ctrl+Shift+T");
        config.edit_selection = storage::ShortcutBinding::from_hotkey("Ctrl+Shift+E");
        config.switch_scene = storage::ShortcutBinding::from_hotkey("Ctrl+Shift+S");
        config.open_app = storage::ShortcutBinding::from_hotkey("Ctrl+Shift+O");

        let plan = registered_hotkeys_from_config(&config).unwrap();
        let roles: Vec<HotkeyRole> = plan.iter().map(|entry| entry.role).collect();

        assert_eq!(
            roles,
            vec![
                HotkeyRole::Dictation,
                HotkeyRole::Ask,
                HotkeyRole::TranslateSelection,
                HotkeyRole::EditSelection,
                HotkeyRole::SwitchScene,
                HotkeyRole::OpenApp,
            ]
        );
    }

    #[test]
    fn hotkey_binding_lists_register_every_core_binding_with_stable_indices() {
        let mut config = storage::HotkeyConfig::from_legacy("Ctrl+/", "Ctrl+.", "hold");
        config.dictation_bindings = vec![
            storage::ShortcutBinding::from_hotkey("Ctrl+/").unwrap(),
            storage::ShortcutBinding::from_hotkey("F8").unwrap(),
        ];
        config.ask_bindings = vec![
            storage::ShortcutBinding::from_hotkey("Ctrl+.").unwrap(),
            storage::ShortcutBinding::from_hotkey("F9").unwrap(),
        ];
        config.translate_bindings =
            vec![storage::ShortcutBinding::from_hotkey("Ctrl+Shift+T").unwrap()];

        let plan = hotkey_registration_plan_from_config(&config).unwrap();
        let core: Vec<(HotkeyRole, usize)> = plan
            .global
            .iter()
            .map(|entry| (entry.role, entry.index))
            .collect();

        assert_eq!(
            core,
            vec![
                (HotkeyRole::Dictation, 0),
                (HotkeyRole::Dictation, 1),
                (HotkeyRole::Ask, 0),
                (HotkeyRole::Ask, 1),
                (HotkeyRole::TranslateSelection, 0),
            ]
        );
    }

    #[test]
    fn hotkey_binding_lists_reject_secondary_cross_role_conflicts() {
        let mut config = storage::HotkeyConfig::from_legacy("Ctrl+/", "Ctrl+.", "hold");
        config
            .dictation_bindings
            .push(storage::ShortcutBinding::from_hotkey("Ctrl+Shift+E").unwrap());
        config.edit_selection = storage::ShortcutBinding::from_hotkey("Ctrl+Shift+E");

        assert_eq!(
            hotkey_registration_plan_from_config(&config).unwrap_err(),
            HotkeyPairError::ConflictingRoleHotkeys {
                role: HotkeyRole::EditSelection,
                index: 0,
                conflict_role: HotkeyRole::Dictation,
                conflict_index: 1,
            }
        );
    }

    #[test]
    fn hotkey_binding_lists_reject_duplicate_normalized_triggers() {
        let mut config = storage::HotkeyConfig::from_legacy("Ctrl+/", "", "hold");
        config.dictation_bindings = vec![
            storage::ShortcutBinding {
                primary: "/".to_string(),
                modifiers: vec!["Control".to_string()],
                press_order: Vec::new(),
            },
            storage::ShortcutBinding {
                primary: "/".to_string(),
                modifiers: vec!["Ctrl".to_string()],
                press_order: Vec::new(),
            },
        ];

        assert!(matches!(
            hotkey_registration_plan_from_config(&config),
            Err(HotkeyPairError::ConflictingRoleHotkeys {
                role: HotkeyRole::Dictation,
                index: 1,
                conflict_role: HotkeyRole::Dictation,
                conflict_index: 0,
            })
        ));
    }

    #[test]
    fn hotkey_binding_lists_validate_native_triggers_for_target_platform() {
        let binding = |value: &str| storage::ShortcutBinding::from_hotkey(value).unwrap();
        assert!(native_chord_from_binding(&binding("Fn+Space"), "macos").is_some());
        assert!(native_chord_from_binding(&binding("RightAlt+LeftShift"), "windows").is_some());
        assert!(native_chord_from_binding(&binding("Fn"), "windows").is_none());
        assert!(native_chord_from_binding(&binding("Fn"), "linux").is_none());
        // RightAlt is the Windows name of Right Option.
        assert_eq!(
            native_chord_from_binding(&binding("RightAlt"), "macos"),
            Some(mac_chord(&["RightOption"]))
        );
        assert_eq!(
            validate_hotkey_config_for_platform(
                &storage::HotkeyConfig::from_legacy("Fn", "Ctrl+.", "toggle"),
                "windows"
            )
            .unwrap_err(),
            HotkeyPairError::UnsupportedNativeHotkey {
                role: HotkeyRole::Dictation,
                index: 0,
                value: "Fn".to_string(),
                platform: "windows".to_string(),
            }
        );
    }

    #[test]
    fn windows_native_routing_covers_native_keys_while_keeping_generic_combos_global() {
        let binding = |value: &str| storage::ShortcutBinding::from_hotkey(value).unwrap();
        assert!(native_chord_from_binding(&binding("End"), "windows").is_some());
        assert!(native_chord_from_binding(&binding("End+RightShift"), "windows").is_some());
        assert!(native_chord_from_binding(&binding("RightAlt+Space"), "windows").is_some());
        assert!(native_chord_from_binding(&binding("F13"), "windows").is_some());
        assert!(native_chord_from_binding(&binding("Home"), "windows").is_some());
        assert!(native_chord_from_binding(&binding("Insert"), "windows").is_some());
        assert!(native_chord_from_binding(&binding("Ctrl+/"), "windows").is_none());
        assert!(native_chord_from_binding(&binding("Ctrl+Shift+/"), "windows").is_none());
    }

    fn mac_chord(names: &[&str]) -> NativeChord {
        NativeChord::new(
            names
                .iter()
                .map(|name| native_keys::key_by_name(name).unwrap().code),
        )
        .unwrap()
    }

    fn binding(primary: &str, modifiers: &[&str]) -> storage::ShortcutBinding {
        storage::ShortcutBinding {
            primary: primary.to_string(),
            modifiers: modifiers.iter().map(|m| m.to_string()).collect(),
            press_order: Vec::new(),
        }
    }

    /// The bindings exactly as the user's settings store them today.
    fn users_stored_config() -> storage::HotkeyConfig {
        let dictation = binding("End", &[]);
        let ask = binding("RightControl", &["End"]);
        let translate = binding("RightShift", &["End"]);
        storage::HotkeyConfig {
            dictation_bindings: vec![dictation.clone()],
            ask_bindings: vec![ask.clone()],
            translate_bindings: vec![translate.clone()],
            dictation,
            ask: Some(ask),
            translate: Some(translate),
            edit_selection: None,
            switch_scene: None,
            open_app: None,
            dictation_mode: "toggle".to_string(),
            switch_language: None,
            hold_shortcuts: crate::storage::default_hold_shortcuts(),
        }
    }

    #[test]
    fn holds_share_only_dictate_or_translate_and_unset_slots_preserve_legacy_settings() {
        let mut config: storage::HotkeyConfig = serde_json::from_str("{}").unwrap();
        assert_eq!(config.hold_shortcuts, storage::default_hold_shortcuts());
        for platform in ["macos", "windows"] {
            config = translate_keys_config("Ctrl+/", "Ctrl+Shift+/", Some("Shift"));
            config.hold_shortcuts[0].binding = Some(config.dictation.clone());
            config.hold_shortcuts[1].binding = config.translate.clone();
            let plan =
                hotkey_registration_plan_from_config_for_platform(&config, platform).unwrap();
            assert!(plan
                .global
                .iter()
                .all(|entry| entry.role == HotkeyRole::Ask));
            assert!(plan
                .native
                .iter()
                .any(|entry| entry.role == HotkeyRole::Hold && entry.index == 1));
            config.hold_shortcuts[1].binding = Some(config.dictation.clone());
            assert!(hotkey_registration_plan_from_config_for_platform(&config, platform).is_err());
            config.ask = storage::ShortcutBinding::from_hotkey("End");
            config.ask_bindings = config.ask.clone().into_iter().collect();
            config.hold_shortcuts[1].binding = config.ask.clone();
            assert!(hotkey_registration_plan_from_config_for_platform(&config, platform).is_err());
        }
    }

    #[test]
    fn legacy_windows_hold_has_the_same_order_as_its_translate_tap() {
        let mut config = translate_keys_config("RightShift", "RightShift+End", None);
        config.hold_shortcuts[0].binding = Some(config.dictation.clone());
        config.hold_shortcuts[1].binding = config.translate.clone();
        let plan = hotkey_registration_plan_from_config_for_platform(&config, "windows").unwrap();
        let chord = |role| {
            &plan
                .native
                .iter()
                .find(|entry| entry.role == role && entry.chord.contains(native_keys::WIN_VK_END))
                .unwrap()
                .chord
        };
        assert_eq!(
            chord(HotkeyRole::Hold),
            chord(HotkeyRole::TranslateSelection)
        );
        assert_eq!(
            chord(HotkeyRole::Hold),
            &NativeChord::new([native_keys::WIN_VK_END, 0xA1]).unwrap()
        );
    }

    #[test]
    fn users_stored_bindings_map_to_native_chords_on_macos() {
        let plan =
            hotkey_registration_plan_from_config_for_platform(&users_stored_config(), "macos")
                .unwrap();
        assert!(plan.global.is_empty());
        let entries: Vec<_> = plan
            .native
            .iter()
            .map(|entry| (entry.role, entry.chord.clone(), entry.display.as_str()))
            .collect();
        assert_eq!(
            entries,
            vec![
                (
                    HotkeyRole::Dictation,
                    NativeChord::new([119]).unwrap(),
                    "End"
                ),
                (
                    HotkeyRole::Ask,
                    NativeChord::new([119, 62]).unwrap(),
                    "End+RightControl"
                ),
                (
                    HotkeyRole::TranslateSelection,
                    NativeChord::new([119, 60]).unwrap(),
                    "End+RightShift"
                ),
            ]
        );
    }

    #[test]
    fn native_chord_identity_ignores_key_order() {
        let stored = binding("RightShift", &["End"]);
        let captured = binding("End", &["RightShift"]);
        assert_eq!(
            native_chord_from_binding(&stored, "macos"),
            native_chord_from_binding(&captured, "macos")
        );
        assert!(hotkeys_conflict("End+RightShift", "RightShift+End"));

        let mut config = users_stored_config();
        config.dictation_bindings.push(captured);
        assert!(matches!(
            hotkey_registration_plan_from_config_for_platform(&config, "macos"),
            Err(HotkeyPairError::ConflictingRoleHotkeys {
                role: HotkeyRole::TranslateSelection,
                conflict_role: HotkeyRole::Dictation,
                conflict_index: 1,
                ..
            })
        ));
    }

    #[test]
    fn native_routing_covers_new_key_shapes() {
        let chord = |primary: &str, modifiers: &[&str]| {
            native_chord_from_binding(&binding(primary, modifiers), "macos")
        };
        // Native-only keys.
        assert_eq!(chord("F13", &[]), Some(mac_chord(&["F13"])));
        assert_eq!(chord("Home", &[]), Some(mac_chord(&["Home"])));
        assert_eq!(
            chord("K", &["RightCommand"]),
            Some(mac_chord(&["RightCommand", "K"]))
        );
        // Only modifiers.
        assert_eq!(
            chord("RightShift", &["RightControl"]),
            Some(mac_chord(&["RightShift", "RightControl"]))
        );
        // Three keys, any order.
        assert_eq!(
            chord("End", &["RightShift", "RightControl"]),
            Some(mac_chord(&["End", "RightShift", "RightControl"]))
        );
        // Plain shortcuts stay with the global-shortcut plugin.
        assert_eq!(chord("/", &["Ctrl"]), None);
        assert_eq!(chord("End", &["Ctrl"]), None);
        assert_eq!(chord("F5", &[]), None);
        assert!(binding_is_valid_for_platform(&binding("F13", &[]), "macos"));
        assert!(!binding_is_valid_for_platform(
            &binding("F13", &[]),
            "linux"
        ));
    }

    #[test]
    fn typed_binding_parser_rejects_duplicate_modifiers() {
        let binding = storage::ShortcutBinding {
            primary: "/".to_string(),
            modifiers: vec!["Ctrl".to_string(), "Control".to_string()],
            press_order: Vec::new(),
        };

        assert!(shortcut_from_binding(&binding).is_none());
    }

    #[test]
    fn ask_shortcut_is_toggle_only_and_ignores_release() {
        assert_eq!(
            ask_shortcut_action(ShortcutState::Pressed, false, false, false),
            AskShortcutAction::Start
        );
        assert_eq!(
            ask_shortcut_action(ShortcutState::Pressed, true, false, true),
            AskShortcutAction::Stop
        );
        assert_eq!(
            ask_shortcut_action(ShortcutState::Pressed, false, true, true),
            AskShortcutAction::StopAfterStart
        );
        assert_eq!(
            ask_shortcut_action(ShortcutState::Released, true, false, true),
            AskShortcutAction::Ignore
        );
        assert_eq!(
            ask_shortcut_action(ShortcutState::Pressed, false, false, true),
            AskShortcutAction::Ignore
        );
    }

    #[test]
    fn translation_shortcut_starts_recording_with_translate_override() {
        assert_eq!(
            recording_shortcut_action(
                "hold",
                ShortcutState::Pressed,
                pipeline::PipelineState::Idle,
                pipeline::PipelineStartOptions {
                    force_translate: true,
                },
            ),
            RecordingShortcutAction::Start {
                options: pipeline::PipelineStartOptions {
                    force_translate: true,
                },
            }
        );

        assert_eq!(
            recording_shortcut_action(
                "hold",
                ShortcutState::Released,
                pipeline::PipelineState::Recording,
                pipeline::PipelineStartOptions {
                    force_translate: true,
                },
            ),
            RecordingShortcutAction::Stop
        );
    }

    #[test]
    fn translate_or_dictate_press_finishes_a_translate_recording_in_toggle_mode() {
        let translate = pipeline::PipelineStartOptions {
            force_translate: true,
        };
        // Pressing Translate again stops and pastes (it no longer switches language).
        assert_eq!(
            recording_shortcut_action(
                "toggle",
                ShortcutState::Pressed,
                pipeline::PipelineState::Recording,
                translate,
            ),
            RecordingShortcutAction::Stop
        );
        // So does the Dictate shortcut.
        assert_eq!(
            recording_shortcut_action(
                "toggle",
                ShortcutState::Pressed,
                pipeline::PipelineState::Recording,
                pipeline::PipelineStartOptions::default(),
            ),
            RecordingShortcutAction::Stop
        );
        // Hold mode: releasing either one finishes.
        assert_eq!(
            recording_shortcut_action(
                "hold",
                ShortcutState::Released,
                pipeline::PipelineState::Recording,
                pipeline::PipelineStartOptions::default(),
            ),
            RecordingShortcutAction::Stop
        );
    }

    #[test]
    fn switch_language_registers_either_shift_natively_on_macos_only() {
        let config = storage::AppConfig::new_install_default().hotkeys;
        let plan = hotkey_registration_plan_for_platform(&config, "macos");
        let switch: Vec<&NativeChord> = plan
            .native
            .iter()
            .filter(|entry| entry.role == HotkeyRole::SwitchLanguage)
            .map(|entry| &entry.chord)
            .collect();
        assert_eq!(
            switch,
            vec![&mac_chord(&["LeftShift"]), &mac_chord(&["RightShift"])]
        );
        assert!(!plan
            .global
            .iter()
            .any(|entry| entry.role == HotkeyRole::SwitchLanguage));

        let mut windows = storage::HotkeyConfig::from_legacy("Ctrl+/", "Ctrl+.", "hold");
        windows.switch_language = storage::default_switch_language_binding();
        let plan = hotkey_registration_plan_from_config_for_platform(&windows, "windows").unwrap();
        assert!(plan
            .native
            .iter()
            .any(|entry| entry.role == HotkeyRole::SwitchLanguage));
    }

    fn hotkey_registration_plan_for_platform(
        config: &storage::HotkeyConfig,
        platform: &str,
    ) -> HotkeyRegistrationPlan {
        hotkey_registration_plan_from_config_for_platform(config, platform).unwrap()
    }

    #[test]
    fn switch_language_expands_generic_modifiers_and_keeps_side_specific_keys() {
        let mut config = users_stored_config();
        config.switch_language = storage::ShortcutBinding::from_hotkey("RightOption");
        let plan = hotkey_registration_plan_for_platform(&config, "macos");
        let switch: Vec<&NativeChord> = plan
            .native
            .iter()
            .filter(|entry| entry.role == HotkeyRole::SwitchLanguage)
            .map(|entry| &entry.chord)
            .collect();
        assert_eq!(switch, vec![&mac_chord(&["RightOption"])]);

        config.switch_language = storage::ShortcutBinding::from_hotkey("Ctrl+Shift");
        let plan = hotkey_registration_plan_for_platform(&config, "macos");
        assert_eq!(
            plan.native
                .iter()
                .filter(|entry| entry.role == HotkeyRole::SwitchLanguage)
                .count(),
            4
        );
    }

    #[test]
    fn switch_language_may_share_keys_with_translate_but_not_repeat_a_shortcut() {
        // The user's Translate chord (End + Right Shift) contains Right Shift: allowed.
        let mut config = users_stored_config();
        config.switch_language = storage::default_switch_language_binding();
        assert!(hotkey_registration_plan_from_config_for_platform(&config, "macos").is_ok());

        // The same key as Dictate is rejected.
        config.switch_language = storage::ShortcutBinding::from_hotkey("End");
        assert_eq!(
            hotkey_registration_plan_from_config_for_platform(&config, "macos").unwrap_err(),
            HotkeyPairError::ConflictingRoleHotkeys {
                role: HotkeyRole::SwitchLanguage,
                index: 0,
                conflict_role: HotkeyRole::Dictation,
                conflict_index: 0,
            }
        );
    }

    /// Dictate, Translate and Switch language bindings as the user would type them.
    fn translate_keys_config(
        dictation: &str,
        translate: &str,
        switch_language: Option<&str>,
    ) -> storage::HotkeyConfig {
        let binding = |value: &str| storage::ShortcutBinding::from_hotkey(value).unwrap();
        storage::HotkeyConfig {
            dictation: binding(dictation),
            ask: None,
            translate: Some(binding(translate)),
            dictation_bindings: vec![binding(dictation)],
            ask_bindings: Vec::new(),
            translate_bindings: vec![binding(translate)],
            edit_selection: None,
            switch_scene: None,
            open_app: None,
            dictation_mode: "toggle".to_string(),
            switch_language: switch_language.map(binding),
            hold_shortcuts: crate::storage::default_hold_shortcuts(),
        }
    }

    fn translate_stop_chords(config: &storage::HotkeyConfig, platform: &str) -> Vec<NativeChord> {
        let plan = hotkey_registration_plan_from_config_for_platform(config, platform).unwrap();
        assert!(plan
            .translate_stop
            .iter()
            .all(|entry| entry.role == HotkeyRole::StopTranslate && entry.index == 0));
        plan.translate_stop
            .into_iter()
            .map(|entry| entry.chord)
            .collect()
    }

    #[test]
    fn translate_stop_key_is_the_first_key_of_a_native_translate_shortcut() {
        // The user's bindings: End stops; End + Right Shift is already a native binding.
        let mut config = users_stored_config();
        config.switch_language = storage::default_switch_language_binding();
        assert_eq!(
            translate_stop_chords(&config, "macos"),
            vec![mac_chord(&["End"])]
        );
        // The defaults: Fn of Fn + Left Shift.
        let config = translate_keys_config("Fn", "Fn+LeftShift", Some("Shift"));
        assert_eq!(
            translate_stop_chords(&config, "macos"),
            vec![mac_chord(&["Fn"])]
        );
    }

    #[test]
    fn translate_stop_keys_share_keys_without_conflicts_or_changing_other_shortcuts() {
        // End stops a Translate recording and is also Dictate; neither is a conflict, and the
        // configured shortcuts are registered exactly as before.
        let mut config = users_stored_config();
        config.switch_language = storage::default_switch_language_binding();
        let plan = hotkey_registration_plan_from_config_for_platform(&config, "macos").unwrap();
        assert!(plan
            .native
            .iter()
            .all(|entry| entry.role != HotkeyRole::StopTranslate));
        assert_eq!(
            plan.native
                .iter()
                .filter(|entry| entry.role == HotkeyRole::Dictation)
                .map(|entry| entry.chord.clone())
                .collect::<Vec<_>>(),
            vec![mac_chord(&["End"])]
        );
    }

    #[test]
    fn translate_stop_keys_cover_a_global_translate_shortcut_on_either_side() {
        // Ctrl + Option + T goes through the global-shortcut plugin; its first key (Ctrl, either
        // side) stops, and the whole shortcut is watched too so Ctrl waits for its release.
        let config = translate_keys_config("Fn", "Ctrl+Option+T", Some("Shift"));
        let plan = hotkey_registration_plan_from_config_for_platform(&config, "macos").unwrap();
        assert!(plan
            .global
            .iter()
            .any(|entry| entry.role == HotkeyRole::TranslateSelection));
        assert_eq!(
            translate_stop_chords(&config, "macos"),
            vec![
                mac_chord(&["LeftControl"]),
                mac_chord(&["RightControl"]),
                mac_chord(&["LeftControl", "LeftOption", "T"]),
                mac_chord(&["LeftControl", "RightOption", "T"]),
                mac_chord(&["RightControl", "LeftOption", "T"]),
                mac_chord(&["RightControl", "RightOption", "T"]),
            ]
        );
    }

    #[test]
    fn translate_first_key_that_is_the_switch_key_keeps_switching() {
        // Shift + K: Shift comes first but is the Switch language key, so only the whole
        // shortcut stops.
        let config = translate_keys_config("Fn", "Shift+K", Some("Shift"));
        assert_eq!(
            translate_stop_chords(&config, "macos"),
            vec![
                mac_chord(&["LeftShift", "K"]),
                mac_chord(&["RightShift", "K"]),
            ]
        );
    }

    #[test]
    fn translate_stop_keys_exist_only_where_the_native_listener_runs() {
        let config = translate_keys_config("Ctrl+/", "Ctrl+Shift+/", None);
        assert!(translate_stop_chords(&config, "windows").is_empty());
        assert!(translate_stop_chords(&config, "linux").is_empty());
    }

    #[test]
    fn escape_cancels_only_while_a_run_is_active() {
        use pipeline::PipelineState::*;
        assert_eq!(
            escape_action(Idle, false, false, false, false),
            EscapeAction::PassThrough,
            "idle Escape passes through"
        );
        for state in [
            Preparing,
            Recording,
            Transcribing,
            Polishing,
            Outputting,
            AskRecording,
            AskThinking,
        ] {
            assert_eq!(
                escape_action(state, false, false, false, false),
                EscapeAction::AbortRun,
                "{state:?}"
            );
        }
        assert_eq!(
            escape_action(Idle, true, false, false, false),
            EscapeAction::CancelAsk,
            "Ask starting, recording or thinking"
        );
    }

    #[test]
    fn escape_closes_the_copy_pill_only_when_no_run_is_active() {
        use pipeline::PipelineState::*;
        assert_eq!(
            escape_action(Idle, false, true, false, false),
            EscapeAction::CloseCopyPill
        );
        assert_eq!(
            escape_action(Recording, false, true, false, false),
            EscapeAction::AbortRun
        );
        assert_eq!(
            escape_action(Idle, true, true, false, false),
            EscapeAction::CancelAsk
        );
    }

    #[test]
    fn escape_closes_the_ask_panel_only_while_it_is_open() {
        use pipeline::PipelineState::*;
        // Plan `ask-panel-above-pill`: swallowed only while the panel is open.
        assert_eq!(
            escape_action(Idle, false, false, true, false),
            EscapeAction::CloseAskPanel
        );
        assert_eq!(
            escape_action(Idle, false, false, false, false),
            EscapeAction::PassThrough
        );
        // A run or the Copy pill comes first.
        assert_eq!(
            escape_action(Recording, false, false, true, false),
            EscapeAction::AbortRun
        );
        assert_eq!(
            escape_action(Idle, true, false, true, false),
            EscapeAction::CancelAsk
        );
        assert_eq!(
            escape_action(Idle, false, true, true, false),
            EscapeAction::CloseCopyPill
        );
    }

    #[test]
    fn escape_closes_visible_error_without_preempting_recording_or_other_cards() {
        use pipeline::PipelineState::*;
        assert_eq!(
            escape_action(Idle, false, false, false, true),
            EscapeAction::CloseCapsuleError
        );
        assert_eq!(
            escape_action(Idle, false, false, true, true),
            EscapeAction::CloseAskPanel
        );
        assert_eq!(
            escape_action(Idle, false, true, false, true),
            EscapeAction::CloseCopyPill
        );
        assert_eq!(
            escape_action(Recording, false, false, false, true),
            EscapeAction::AbortRun
        );
        assert_eq!(
            escape_action(Idle, true, false, false, true),
            EscapeAction::CancelAsk
        );
        assert_eq!(
            escape_action(Idle, false, false, false, false),
            EscapeAction::PassThrough
        );
    }

    #[test]
    fn after_escape_or_a_new_run_closes_the_panel_escape_passes_through_again() {
        use crate::ask_panel::{anchor_on_screen, AskPanelState, LogicalRect};
        use pipeline::PipelineState::*;
        let panel = AskPanelState::default();
        let screen = LogicalRect {
            x: 0.0,
            y: 0.0,
            width: 1512.0,
            height: 982.0,
        };
        panel.open(Some(anchor_on_screen(screen, 36.0)));

        // Escape closes the open panel; the next Escape reaches the app.
        assert_eq!(
            escape_action(Idle, false, false, panel.is_open(), false),
            EscapeAction::CloseAskPanel
        );
        assert!(panel.close());
        assert_eq!(
            escape_action(Idle, false, false, panel.is_open(), false),
            EscapeAction::PassThrough
        );

        // A new run closes the panel when it starts: Escape then cancels the run, and once the
        // run is over it passes through (the panel does not come back).
        panel.open(Some(anchor_on_screen(screen, 36.0)));
        assert!(panel.close(), "a new run closes the open panel");
        assert_eq!(
            escape_action(Recording, false, false, panel.is_open(), false),
            EscapeAction::AbortRun
        );
        assert_eq!(
            escape_action(Idle, false, false, panel.is_open(), false),
            EscapeAction::PassThrough
        );
    }

    #[test]
    fn hold_release_queues_stop_even_when_start_is_still_pending() {
        assert_eq!(
            recording_shortcut_action(
                "hold",
                ShortcutState::Released,
                pipeline::PipelineState::Idle,
                pipeline::PipelineStartOptions::default(),
            ),
            RecordingShortcutAction::Stop
        );
    }

    #[test]
    fn test_parse_hotkey_f_keys() {
        for (key, expected) in [("F1", Code::F1), ("F12", Code::F12)] {
            let s = parse_hotkey(&format!("Ctrl+{}", key));
            assert!(s.is_some(), "Failed to parse Ctrl+{}", key);
            assert_eq!(s.unwrap().key, expected);
        }
    }

    #[test]
    fn test_parse_hotkey_meta_modifier() {
        for name in ["Meta", "Super", "Win", "Cmd", "Command"] {
            let s = parse_hotkey(&format!("{}+A", name));
            assert!(s.is_some(), "Failed to parse {}+A", name);
            assert_eq!(s.unwrap().mods, Modifiers::SUPER);
        }
    }

    #[test]
    fn test_parse_hotkey_no_modifier() {
        let s = parse_hotkey("A");
        assert!(s.is_some());
        assert_eq!(s.unwrap().mods, Modifiers::empty());
    }

    #[test]
    fn test_parse_hotkey_invalid_key() {
        let s = parse_hotkey("Alt+InvalidKey");
        assert!(s.is_none());
    }

    #[test]
    fn test_parse_hotkey_empty_string() {
        let s = parse_hotkey("");
        assert!(s.is_none());
    }

    #[test]
    fn test_parse_hotkey_digits() {
        let s = parse_hotkey("Ctrl+0");
        assert!(s.is_some());
        assert_eq!(s.unwrap().key, Code::Digit0);

        let s = parse_hotkey("Ctrl+9");
        assert!(s.is_some());
        assert_eq!(s.unwrap().key, Code::Digit9);
    }

    #[test]
    fn test_parse_hotkey_navigation_keys() {
        for (key, expected) in [
            ("Enter", Code::Enter),
            ("Tab", Code::Tab),
            ("Escape", Code::Escape),
            ("Backspace", Code::Backspace),
            ("Delete", Code::Delete),
            ("Up", Code::ArrowUp),
            ("Down", Code::ArrowDown),
        ] {
            let s = parse_hotkey(&format!("Alt+{}", key));
            assert!(s.is_some(), "Failed to parse Alt+{}", key);
            assert_eq!(s.unwrap().key, expected);
        }
    }

    #[test]
    fn hotkey_supervisor_starts_in_starting_and_keeps_failed_retry_state() {
        let supervisor = HotkeySupervisor::default();
        let generation = supervisor.snapshot().generation;

        assert_eq!(supervisor.snapshot().state, HotkeySupervisorState::Starting);

        supervisor.record_registration_failure(generation, "shortcut is occupied".to_string());

        let snapshot = supervisor.snapshot();
        assert_eq!(snapshot.state, HotkeySupervisorState::Failed);
        assert_eq!(snapshot.last_error.as_deref(), Some("shortcut is occupied"));
        assert_eq!(snapshot.retry_attempts, 1);
        assert_eq!(
            supervisor.next_retry_delay(),
            Some(HOTKEY_RETRY_FIRST_DELAY)
        );
    }

    #[test]
    fn hotkey_retry_delay_doubles_from_one_second_up_to_ten() {
        let delays: Vec<u64> = (1..=8)
            .map(|failures| hotkey_retry_delay(failures).as_secs())
            .collect();
        assert_eq!(delays, [1, 2, 4, 8, 10, 10, 10, 10]);
        assert_eq!(hotkey_retry_delay(0), HOTKEY_RETRY_FIRST_DELAY);
        assert_eq!(hotkey_retry_delay(u32::MAX), HOTKEY_RETRY_MAX_DELAY);
    }

    #[test]
    fn hotkey_retry_failures_warn_once_per_delay_step() {
        let warned: Vec<bool> = (1..=8).map(hotkey_retry_failure_is_new_step).collect();
        assert_eq!(warned, [true, true, true, true, true, false, false, false]);
        assert!(!hotkey_retry_failure_is_new_step(u32::MAX));
    }

    #[test]
    fn hotkey_supervisor_keeps_retrying_with_a_growing_delay() {
        // For example the key listener while the Accessibility grant is stale: it fails for
        // hours, and the supervisor must still try again once the grant is fixed.
        let supervisor = HotkeySupervisor::default();
        let generation = supervisor.begin_registration_attempt();
        supervisor.record_registration_failure(generation, "tap failed".to_string());

        let mut delays = Vec::new();
        for _ in 0..20 {
            delays.push(supervisor.next_retry_delay().expect("a retry").as_secs());
            let generation = supervisor
                .begin_retry_registration_attempt()
                .expect("retries never give up");
            assert_eq!(supervisor.snapshot().state, HotkeySupervisorState::Starting);
            supervisor.record_registration_failure(generation, "tap failed".to_string());
        }

        assert_eq!(delays[..6], [1, 2, 4, 8, 10, 10]);
        assert!(delays[6..].iter().all(|&delay| delay == 10));
        assert_eq!(supervisor.snapshot().retry_attempts, 21);

        // A retry that works resets the wait for the next failure.
        let generation = supervisor.begin_retry_registration_attempt().unwrap();
        supervisor.record_registration_success(generation);
        assert_eq!(supervisor.next_retry_delay(), None);
        assert_eq!(supervisor.begin_retry_registration_attempt(), None);
        supervisor.record_registration_failure(generation, "tap failed".to_string());
        assert_eq!(
            supervisor.next_retry_delay(),
            Some(HOTKEY_RETRY_FIRST_DELAY)
        );
    }

    #[test]
    fn hotkey_supervisor_stop_ends_retries() {
        let supervisor = HotkeySupervisor::default();
        let generation = supervisor.snapshot().generation;
        supervisor.record_registration_failure(generation, "tap failed".to_string());
        assert!(!supervisor.is_stopped());

        supervisor.stop();

        assert!(supervisor.is_stopped());
        assert_eq!(supervisor.next_retry_delay(), None);
        assert_eq!(supervisor.begin_retry_registration_attempt(), None);
        // Clones share the flag (Tauri state and the retry loop hold clones).
        assert!(supervisor.clone().is_stopped());
    }

    #[test]
    fn hotkey_supervisor_settings_change_resets_retry_window() {
        let supervisor = HotkeySupervisor::default();
        let first_generation = supervisor.snapshot().generation;
        supervisor.record_registration_failure(first_generation, "occupied".to_string());

        let next_generation = supervisor.wake_for_settings_change();
        let snapshot = supervisor.snapshot();

        assert!(next_generation > first_generation);
        assert_eq!(snapshot.state, HotkeySupervisorState::Starting);
        assert_eq!(snapshot.retry_attempts, 0);
        assert_eq!(snapshot.last_error, None);
        assert_eq!(supervisor.next_retry_delay(), None);
    }

    #[test]
    fn hotkey_supervisor_generation_guard_rejects_old_generation() {
        let supervisor = HotkeySupervisor::default();
        let old_generation = supervisor.snapshot().generation;

        assert!(supervisor.is_current_generation(old_generation));

        let next_generation = supervisor.wake_for_settings_change();

        assert!(!supervisor.is_current_generation(old_generation));
        assert!(supervisor.is_current_generation(next_generation));
    }

    #[test]
    fn hotkey_supervisor_run_if_current_generation_runs_matching_closure() {
        let supervisor = HotkeySupervisor::default();
        let generation = supervisor.snapshot().generation;

        let result = supervisor.run_if_current_generation(generation, || "registered");

        assert_eq!(result, Some("registered"));
    }

    #[test]
    fn hotkey_supervisor_run_if_current_generation_skips_superseded_closure() {
        let supervisor = HotkeySupervisor::default();
        let stale_generation = supervisor.snapshot().generation;
        supervisor.wake_for_settings_change();
        let mut called = false;

        let result = supervisor.run_if_current_generation(stale_generation, || {
            called = true;
        });

        assert_eq!(result, None);
        assert!(!called);
    }

    #[test]
    fn hotkey_supervisor_disable_invalidates_in_flight_generation() {
        let supervisor = HotkeySupervisor::default();
        let in_flight_generation = supervisor.snapshot().generation;

        let disabled_generation = supervisor.disable();

        assert!(!supervisor.is_current_generation(in_flight_generation));
        assert!(supervisor.is_current_generation(disabled_generation));
        assert_eq!(supervisor.snapshot().state, HotkeySupervisorState::Disabled);
        assert_eq!(supervisor.next_retry_delay(), None);
    }

    #[test]
    fn hotkey_supervisor_success_clears_last_error() {
        let supervisor = HotkeySupervisor::default();
        let generation = supervisor.snapshot().generation;
        supervisor.record_registration_failure(generation, "occupied".to_string());
        let retry_generation = supervisor.begin_registration_attempt();

        supervisor.record_registration_success(retry_generation);

        let snapshot = supervisor.snapshot();
        assert_eq!(snapshot.state, HotkeySupervisorState::Installed);
        assert_eq!(snapshot.retry_attempts, 0);
        assert_eq!(snapshot.last_error, None);
    }
}
