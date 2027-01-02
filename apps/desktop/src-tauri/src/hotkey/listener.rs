//! Native keyboard listener for shortcuts that `tauri-plugin-global-shortcut` cannot handle:
//! Fn, End, F13–F20, side-specific modifiers (Right Shift …) and chords of them.
//!
//! # Structure
//!
//! Everything that decides *what happens* is plain Rust with unit tests:
//! - [`ChordMatcher`] turns key edges into `Pressed` / `Released` events for bindings.
//! - [`CaptureState`] turns key edges into `hotkey:capture` events while the settings window
//!   records a new shortcut.
//! - [`TapLogic::process_mac_event`] turns a raw macOS event (type, keycode, flags) into those
//!   calls and a swallow decision.
//!
//! The platform listeners call the matcher and capture logic.
//!
//! Munia's own ⌘C (reading a highlight) and ⌘V (pasting) go through System Events, so the
//! tap sees them like the user's keys. [`OwnKeystroke`] marks them, and while one is sent the
//! tap matches only key releases (plan `own-keystrokes`).
#![cfg_attr(not(any(target_os = "macos", target_os = "windows")), allow(dead_code))]

use crate::hotkey::HotkeyRole;
use crate::native_keys;
use serde::Serialize;
use std::collections::BTreeSet;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};
use tauri_plugin_global_shortcut::ShortcutState;

// The event decoder is platform-independent. Only the macOS event tap uses native APIs.
mod macos;
#[cfg(target_os = "windows")]
mod windows;
#[cfg(target_os = "macos")]
use macos as platform;
pub use macos::{mac_key_input, MacEventKind, MacKeyEvent, TapLogic, TapOutput};
#[cfg(target_os = "windows")]
use windows as platform;

/// Most keys a chord may have: a base key plus two extra keys.
pub const MAX_CHORD_KEYS: usize = 3;

/// A set of physical keys that must all be held at the same time, identified by platform
/// keycode (macOS virtual keycode, or a Windows virtual-key code on Windows). Kept sorted
/// and without duplicates, so two chords with the same keys are equal whatever order the
/// keys were written or pressed in.
#[derive(Debug, Clone, PartialEq, Eq, Hash)]
pub struct NativeChord {
    pub keys: Vec<u16>,
    order: ChordOrder,
}

#[derive(Debug, Clone, PartialEq, Eq, Hash)]
enum ChordOrder {
    Unordered,
    PressOrder(Vec<u16>),
    PrimaryLast(u16),
}

impl NativeChord {
    pub fn new(keys: impl IntoIterator<Item = u16>) -> Option<Self> {
        let keys: BTreeSet<u16> = keys.into_iter().collect();
        if keys.is_empty() {
            return None;
        }
        Some(Self {
            keys: keys.into_iter().collect(),
            order: ChordOrder::Unordered,
        })
    }

    pub fn ordered(keys: Vec<u16>, primary_last: bool) -> Option<Self> {
        let mut chord = Self::new(keys.iter().copied())?;
        if chord.keys.len() != keys.len() {
            return None;
        }
        chord.order = if primary_last {
            ChordOrder::PrimaryLast(*keys.last()?)
        } else {
            ChordOrder::PressOrder(keys)
        };
        Some(chord)
    }

    pub fn conflicts_with(&self, other: &Self) -> bool {
        if self.keys != other.keys {
            return false;
        }
        match (&self.order, &other.order) {
            (ChordOrder::PressOrder(a), ChordOrder::PressOrder(b)) => a == b,
            (ChordOrder::PressOrder(a), ChordOrder::PrimaryLast(b))
            | (ChordOrder::PrimaryLast(b), ChordOrder::PressOrder(a)) => a.last() == Some(b),
            (ChordOrder::PrimaryLast(a), ChordOrder::PrimaryLast(b)) => a == b,
            _ => true,
        }
    }

    pub fn contains(&self, code: u16) -> bool {
        self.keys.binary_search(&code).is_ok()
    }

    fn is_satisfied_by(&self, held: &BTreeSet<u16>, pressed: &[u16]) -> bool {
        if !self.keys.iter().all(|code| held.contains(code)) {
            return false;
        }
        if self.order != ChordOrder::Unordered
            && held.iter().any(|code| {
                !self.contains(*code)
                    && native_keys::windows_key_by_code(*code).is_some_and(|key| key.is_modifier)
            })
        {
            return false;
        }
        let mut in_chord = pressed.iter().filter(|code| self.contains(**code));
        match &self.order {
            ChordOrder::Unordered => true,
            ChordOrder::PressOrder(order) => in_chord.eq(order),
            ChordOrder::PrimaryLast(primary) => in_chord.next_back() == Some(primary),
        }
    }

    pub(super) fn is_strict_subset_of(&self, other: &NativeChord) -> bool {
        self.keys.len() < other.keys.len() && self.keys.iter().all(|code| other.contains(*code))
    }

    fn allows_prefix(&self, prefix: impl Iterator<Item = u16>) -> bool {
        match &self.order {
            ChordOrder::Unordered => true,
            ChordOrder::PressOrder(order) => prefix
                .enumerate()
                .all(|(index, code)| order.get(index) == Some(&code)),
            ChordOrder::PrimaryLast(primary) => !prefix.into_iter().any(|code| code == *primary),
        }
    }

    pub(super) fn has_ordered_prefix(&self, prefix: &Self) -> bool {
        if !prefix.is_strict_subset_of(self) {
            return false;
        }
        match &self.order {
            ChordOrder::PressOrder(order) => {
                let first = &order[..prefix.keys.len()];
                prefix.is_satisfied_by(&first.iter().copied().collect(), first)
            }
            ChordOrder::PrimaryLast(primary) => !prefix.contains(*primary),
            ChordOrder::Unordered => prefix.order != ChordOrder::Unordered,
        }
    }
}

/// How long after one of Munia's own keystrokes the tap still ignores key presses. The
/// keystroke's events reach the tap a little after the call that sent them returns.
const OWN_KEYSTROKE_TAIL: Duration = Duration::from_millis(250);

/// Keystrokes being sent now, and when the last one ended.
static OWN_KEYSTROKES: Mutex<(usize, Option<Instant>)> = Mutex::new((0, None));

/// Plan `own-keystrokes`: marks a keystroke Munia sends itself (the ⌘C that reads a
/// highlight, the ⌘V that pastes) for as long as this value lives.
///
/// System Events posts these keys like a keyboard would, so the tap sees the Command key go
/// down. A shortcut on a bare modifier (Dictate on Left Command) then fired on Munia's own
/// ⌘C: while Ask was starting, that "Dictate" press stopped Ask before it recorded anything.
/// While a keystroke is marked, and for [`OWN_KEYSTROKE_TAIL`] after, the tap matches only key
/// releases ([`TapLogic::process_mac_event_during`]).
pub struct OwnKeystroke(());

impl OwnKeystroke {
    pub fn begin() -> Self {
        OWN_KEYSTROKES.lock().unwrap_or_else(|e| e.into_inner()).0 += 1;
        Self(())
    }
}

impl Drop for OwnKeystroke {
    fn drop(&mut self) {
        let mut state = OWN_KEYSTROKES.lock().unwrap_or_else(|e| e.into_inner());
        state.0 = state.0.saturating_sub(1);
        state.1 = Some(Instant::now() + OWN_KEYSTROKE_TAIL);
    }
}

/// Whether one of Munia's own keystrokes is being sent, or was a moment ago.
pub fn own_keystroke_in_flight() -> bool {
    let (sending, until) = *OWN_KEYSTROKES.lock().unwrap_or_else(|e| e.into_inner());
    sending > 0 || until.is_some_and(|until| Instant::now() < until)
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct NativeHotkeyBinding {
    pub role: crate::hotkey::HotkeyRole,
    pub index: usize,
    pub chord: NativeChord,
    pub release_on_key_up: bool,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct NativeHotkeyEvent {
    pub role: crate::hotkey::HotkeyRole,
    pub index: usize,
    pub state: ShortcutState,
    pub stop_only: bool,
    pub hold: Option<HoldEdge>,
}

/// One gesture owns both the tentative tap and the hold. A cancelled gesture never
/// emits a release, even if its keys are still physically down.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum HoldEdge {
    Down {
        tap: Option<HotkeyRole>,
        keys: [Option<u16>; MAX_CHORD_KEYS],
    },
    Up,
    Cancel,
}

/// How a key behaves when it is part of a binding.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum KeyClass {
    /// Shift, Control, Option, Command, Fn. Never swallowed: dropping a modifier event can
    /// leave other apps thinking the modifier is still held.
    Modifier,
    /// Types or edits text (letters, Space, arrows …). Swallowed only when the press
    /// completes a bound chord, so normal typing keeps working.
    Typing,
    /// Useless on its own while typing (End, F13 …). Always swallowed while it is bound.
    Standalone,
}

/// One key edge, already decoded from the platform event.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct KeyInput {
    pub code: u16,
    pub pressed: bool,
    /// A repeated key-down produced by holding the key.
    pub autorepeat: bool,
    pub class: KeyClass,
}

/// Tells the matcher whether the recording-only bindings (Switch language and the Translate stop
/// keys) are live right now (a Translate recording is running). Called on the key listener thread for each key press, so it must be
/// quick and must not wait on anything that waits on the listener.
pub type SwitchGate = Arc<dyn Fn() -> bool + Send + Sync + 'static>;

/// Tells the matcher whether a run (recording or processing) is active right now, so the cancel
/// key (Escape) should stop it. Same rules as [`SwitchGate`]: quick, and never waits on the
/// listener.
pub type CancelGate = Arc<dyn Fn() -> bool + Send + Sync + 'static>;

/// Tells the matcher whether a role may run right now (plan `onboarding-shortcut-gate`). Same
/// rules as [`SwitchGate`]: quick, and never waits on the listener.
pub type RoleGate = Arc<dyn Fn(crate::hotkey::HotkeyRole) -> bool + Send + Sync + 'static>;

/// Told "one text keystroke now" for each key-down that typed text (plan
/// `typing-speed-and-nudge`). It never learns which key. Called on the key listener thread, so
/// it must be quick and must not wait on anything that waits on the listener.
pub type KeystrokeObserver = Arc<dyn Fn() + Send + Sync + 'static>;

/// Matches held keys against the configured chords.
///
/// Rules:
/// - A binding is *satisfied* when all its keys are held. After a key goes down, the
///   satisfied binding with the largest chord that contains that key wins.
/// - If the winner's chord is a strict subset of another binding's chord (bare `End` while
///   `End + Right Shift` is also bound), its `Pressed` is **deferred**: it fires, followed at
///   once by `Released`, when one of its keys goes up, unless a larger chord is satisfied
///   first. Then the smaller one is dropped, and it cannot fire again until its keys are
///   pressed again.
/// - Otherwise the winner fires `Pressed` at once, and `Released` when any of its keys goes up.
/// - Recording-only bindings (Switch language, and the Translate stop keys of plan
///   `translate-pill-and-keys`) count only while the [`SwitchGate`] says a Translate recording
///   runs. At other times they are ignored completely, so a bare key like Shift types as
///   usual. Only a key *press* seen while the gate is open can trigger them, so a key that was
///   already held when the recording started (part of the Translate chord) never counts.
///   While they are live they win a tie against another binding with the same keys (the stop
///   key End beats Dictate's End). A key press that Switch language wins is swallowed, even a
///   modifier; its release is swallowed too, so the focused app never sees half of the key. A
///   stop key follows the usual rules instead (a modifier passes through), and counts only
///   when pressed alone: another key going down before its release drops it.
/// - The cancel key (Escape, see [`ChordMatcher::with_cancel_key`]) counts only while the
///   [`CancelGate`] says a run is active. Then its press fires a `Cancel` event and is
///   swallowed together with its repeats and its release. At other times it is not touched.
/// - Bindings whose role the [`RoleGate`] refuses (onboarding, plan `onboarding-shortcut-gate`)
///   are treated as not bound: they fire nothing and their keys reach the focused app. The
///   cancel key is not a binding, so the role gate never blocks it.
pub struct ChordMatcher {
    bindings: Vec<NativeHotkeyBinding>,
    held: BTreeSet<u16>,
    press_order: Vec<u16>,
    active: Vec<usize>,
    hold: Option<usize>,
    deferred: Vec<usize>,
    swallowed: BTreeSet<u16>,
    switch_gate: Option<SwitchGate>,
    role_gate: Option<RoleGate>,
    recording_gate: Option<RoleGate>,
    // Only the ordered binding that actually started the current run supplies its stop key.
    ordered_start: Option<usize>,
    pending_stop: Option<(usize, u16)>,
    cancel_key: Option<(u16, CancelGate)>,
    #[cfg(target_os = "windows")]
    escape_card_gate: Option<CancelGate>,
    /// The cancel key's press was swallowed, so its repeats and release are swallowed too.
    cancel_key_down: bool,
    /// Plan `typing-speed-and-nudge`: counts typed keystrokes (macOS listener only).
    keystroke_observer: Option<KeystrokeObserver>,
}

fn is_switch_role(binding: &NativeHotkeyBinding) -> bool {
    binding.role == crate::hotkey::HotkeyRole::SwitchLanguage
}

/// Bindings that only listen while a Translate recording runs: Switch language and the
/// Translate stop keys.
fn is_recording_only(binding: &NativeHotkeyBinding) -> bool {
    matches!(
        binding.role,
        crate::hotkey::HotkeyRole::SwitchLanguage | crate::hotkey::HotkeyRole::StopTranslate
    )
}

impl ChordMatcher {
    pub fn new(bindings: Vec<NativeHotkeyBinding>) -> Self {
        Self {
            bindings,
            held: BTreeSet::new(),
            press_order: Vec::new(),
            active: Vec::new(),
            hold: None,
            deferred: Vec::new(),
            swallowed: BTreeSet::new(),
            switch_gate: None,
            role_gate: None,
            recording_gate: None,
            ordered_start: None,
            pending_stop: None,
            cancel_key: None,
            #[cfg(target_os = "windows")]
            escape_card_gate: None,
            cancel_key_down: false,
            keystroke_observer: None,
        }
    }

    /// Tell `observer` about every key-down that typed text and was not swallowed (plan
    /// `typing-speed-and-nudge`). Only the macOS listener calls it.
    pub fn with_keystroke_observer(mut self, observer: KeystrokeObserver) -> Self {
        self.keystroke_observer = Some(observer);
        self
    }

    /// The observer for typed keystrokes, if any.
    pub fn keystroke_observer(&self) -> Option<KeystrokeObserver> {
        self.keystroke_observer.clone()
    }

    /// Use `gate` to decide which roles are live (plan `onboarding-shortcut-gate`). A binding
    /// whose role the gate refuses is treated as not bound: it fires nothing and its keys pass
    /// through to the focused app. Without a gate every role is live.
    pub fn with_role_gate(mut self, gate: RoleGate) -> Self {
        self.role_gate = Some(gate);
        self
    }

    pub fn with_recording_gate(mut self, gate: RoleGate) -> Self {
        self.recording_gate = Some(gate);
        self
    }

    #[cfg(target_os = "windows")]
    pub fn with_escape_card_gate(mut self, gate: CancelGate) -> Self {
        self.escape_card_gate = Some(gate);
        self
    }

    fn recording(&self, index: usize) -> bool {
        self.recording_gate
            .as_ref()
            .is_some_and(|gate| gate(self.bindings[index].role))
    }

    fn ordered_stop_on_press(&self, code: u16) -> Option<usize> {
        let index = self.ordered_start?;
        let binding = &self.bindings[index];
        if !self.held.is_empty() {
            return None;
        }
        // Generic modifiers expand to several physical chords at registration. Either side
        // can stop a generic Shift binding; a recorded side-specific key still matches itself.
        let first_matches = self.bindings.iter().any(|variant| {
            variant.role == binding.role && variant.index == binding.index
                && matches!(&variant.chord.order, ChordOrder::PressOrder(keys) if keys.first() == Some(&code))
        });
        (first_matches
            && self
                .role_gate
                .as_ref()
                .is_none_or(|gate| gate(binding.role))
            && self.recording(index))
        .then_some(index)
    }

    /// Use `gate` to decide when the recording-only bindings (Switch language, Translate stop
    /// keys) are live. Without a gate they never are.
    pub fn with_switch_gate(mut self, gate: SwitchGate) -> Self {
        self.switch_gate = Some(gate);
        self
    }

    /// Make `code` the cancel key: while `gate` says a run is active, pressing it fires a
    /// [`crate::hotkey::HotkeyRole::Cancel`] event and the key is swallowed.
    pub fn with_cancel_key(mut self, code: u16, gate: CancelGate) -> Self {
        self.cancel_key = Some((code, gate));
        self
    }

    /// Handles the cancel key. Returns the swallow decision, or `None` when the key is not the
    /// cancel key or no run is active (then the event is handled as usual).
    fn handle_cancel_key(
        &mut self,
        input: KeyInput,
        events: &mut Vec<NativeHotkeyEvent>,
    ) -> Option<bool> {
        let (code, gate) = self.cancel_key.as_ref()?;
        if input.code != *code {
            return None;
        }
        if !input.pressed {
            return std::mem::take(&mut self.cancel_key_down).then_some(true);
        }
        if self.cancel_key_down {
            // Autorepeat (or a doubled key-down) of a press that already cancelled.
            return Some(true);
        }
        if input.autorepeat || (self.hold.is_none() && !gate()) {
            return None;
        }
        self.cancel_key_down = true;
        self.pending_stop = None;
        self.ordered_start = None;
        self.deferred
            .retain(|idx| !self.bindings[*idx].release_on_key_up);
        if self.end_hold(HoldEdge::Cancel, events) {
            return Some(true);
        }
        events.push(NativeHotkeyEvent {
            role: crate::hotkey::HotkeyRole::Cancel,
            index: 0,
            state: ShortcutState::Pressed,
            stop_only: false,
            hold: None,
        });
        Some(true)
    }

    fn switch_armed(&self) -> bool {
        self.bindings.iter().any(is_recording_only)
            && self.switch_gate.as_ref().is_some_and(|gate| gate())
    }

    /// Per binding: whether it takes part right now. Recording-only bindings (Switch language,
    /// Translate stop keys) only while a Translate recording runs; any binding only while the
    /// role gate allows its role.
    fn live_bindings(&self) -> Vec<bool> {
        let armed = self.switch_armed();
        self.bindings
            .iter()
            .map(|binding| {
                (armed || !is_recording_only(binding))
                    && self
                        .role_gate
                        .as_ref()
                        .is_none_or(|gate| gate(binding.role))
            })
            .collect()
    }

    /// Keys of the live bindings.
    fn bound_keys(&self, live: &[bool]) -> BTreeSet<u16> {
        self.bindings
            .iter()
            .zip(live)
            .filter(|(_, live)| **live)
            .flat_map(|(binding, _)| binding.chord.keys.iter().copied())
            .collect()
    }

    /// True when another live binding has a larger chord that contains binding `index`.
    fn has_live_superset(&self, index: usize, live: &[bool]) -> bool {
        let chord = &self.bindings[index].chord;
        self.bindings.iter().zip(live).any(|(other, live)| {
            *live
                && chord.is_strict_subset_of(&other.chord)
                && other.chord.allows_prefix(
                    self.press_order
                        .iter()
                        .copied()
                        .filter(|code| chord.contains(*code)),
                )
        })
    }

    /// Plan `onboarding-shortcut-gate`: log (debug, role only) when this press completes a
    /// binding that the role gate holds back.
    fn log_gated_press(&self, code: u16, live: &[bool]) {
        let Some(gate) = self.role_gate.as_ref() else {
            return;
        };
        let gated = self.bindings.iter().zip(live).find(|(binding, live)| {
            !**live
                && !is_recording_only(binding)
                && !gate(binding.role)
                && binding.chord.contains(code)
                && binding.chord.is_satisfied_by(&self.held, &self.press_order)
        });
        if let Some((binding, _)) = gated {
            tracing::debug!(
                role = binding.role.as_str(),
                "shortcut gated during onboarding"
            );
        }
    }

    /// Keys currently believed to be held.
    pub fn held_codes(&self) -> Vec<u16> {
        self.held.iter().copied().collect()
    }

    /// Feed one key edge. Pushes the resulting events and returns true when the platform
    /// event should be swallowed.
    pub fn handle(&mut self, input: KeyInput, events: &mut Vec<NativeHotkeyEvent>) -> bool {
        if let Some(swallow) = self.handle_cancel_key(input, events) {
            return swallow;
        }
        if input.pressed {
            self.press(input, events)
        } else {
            self.release(input.code, events)
        }
    }

    /// Forget all held keys (for example after the OS disabled the tap and events were lost),
    /// releasing any binding that is still active.
    pub fn reset(&mut self, events: &mut Vec<NativeHotkeyEvent>) {
        self.end_hold(HoldEdge::Cancel, events);
        for index in std::mem::take(&mut self.active) {
            events.push(self.event(index, ShortcutState::Released));
        }
        self.deferred.clear();
        self.held.clear();
        self.press_order.clear();
        self.swallowed.clear();
        self.cancel_key_down = false;
        self.pending_stop = None;
        self.ordered_start = None;
    }

    fn event(&self, index: usize, state: ShortcutState) -> NativeHotkeyEvent {
        let binding = &self.bindings[index];
        NativeHotkeyEvent {
            role: binding.role,
            index: binding.index,
            state,
            stop_only: false,
            hold: None,
        }
    }

    fn end_hold(&mut self, edge: HoldEdge, events: &mut Vec<NativeHotkeyEvent>) -> bool {
        let Some(index) = self.hold.take() else {
            return false;
        };
        events.push(NativeHotkeyEvent {
            hold: Some(edge),
            ..self.event(index, ShortcutState::Released)
        });
        true
    }

    fn press(&mut self, input: KeyInput, events: &mut Vec<NativeHotkeyEvent>) -> bool {
        let code = input.code;
        let live = self.live_bindings();
        let always_swallow =
            input.class == KeyClass::Standalone && self.bound_keys(&live).contains(&code);
        if input.autorepeat || self.held.contains(&code) {
            return always_swallow || self.swallowed.contains(&code);
        }
        self.pending_stop = self.ordered_stop_on_press(code).map(|index| (index, code));
        self.held.insert(code);
        self.press_order.push(code);
        // A stop key counts only when it is pressed alone: any other key going down while it
        // waits for its release (Ctrl + C during a recording) drops it.
        let bindings = &self.bindings;
        self.deferred.retain(|deferred| {
            let binding = &bindings[*deferred];
            !(binding.role == crate::hotkey::HotkeyRole::StopTranslate
                || (is_switch_role(binding) && binding.release_on_key_up))
                || binding.chord.contains(code)
        });

        if self.pending_stop.is_some() {
            let swallow = input.class != KeyClass::Modifier;
            if swallow {
                self.swallowed.insert(code);
            }
            return swallow;
        }
        let winner = self.newly_satisfied_largest(code, &live);
        // A longer chord takes over. An unrelated letter must pass through with
        // Shift intact, even if the person paused before typing it.
        if let Some(previous) = self.hold {
            let extends = winner.is_some_and(|next| {
                self.bindings[previous]
                    .chord
                    .is_strict_subset_of(&self.bindings[next].chord)
            });
            self.end_hold(HoldEdge::Cancel, events);
            if !extends {
                return false;
            }
        }
        if winner.is_none() {
            self.log_gated_press(code, &live);
        }
        let switch_won = winner.is_some_and(|index| is_switch_role(&self.bindings[index]));
        let swallow = match input.class {
            KeyClass::Modifier => {
                switch_won && winner.is_some_and(|i| !self.bindings[i].release_on_key_up)
            }
            KeyClass::Standalone => always_swallow,
            KeyClass::Typing => winner.is_some(),
        };
        if swallow {
            self.swallowed.insert(code);
        }

        let Some(index) = winner else {
            return swallow;
        };
        let chord = self.bindings[index].chord.clone();
        let bindings = &self.bindings;
        self.deferred
            .retain(|deferred| !bindings[*deferred].chord.is_strict_subset_of(&chord));
        if self.bindings[index].role == HotkeyRole::Hold {
            let tap = self
                .bindings
                .iter()
                .enumerate()
                .find(|(i, b)| {
                    live[*i]
                        && matches!(
                            b.role,
                            HotkeyRole::Dictation | HotkeyRole::TranslateSelection
                        )
                        && b.chord.conflicts_with(&chord)
                        && b.chord.is_satisfied_by(&self.held, &self.press_order)
                })
                .map(|(_, b)| b.role);
            self.hold = Some(index);
            self.ordered_start = None;
            let keys = std::array::from_fn(|i| chord.keys.get(i).copied());
            events.push(NativeHotkeyEvent {
                hold: Some(HoldEdge::Down { tap, keys }),
                ..self.event(index, ShortcutState::Pressed)
            });
        } else if self.bindings[index].release_on_key_up || self.has_live_superset(index, &live) {
            if !self.deferred.contains(&index) {
                self.deferred.push(index);
            }
        } else if !self.active.contains(&index) {
            self.ordered_start = None;
            self.active.push(index);
            events.push(self.event(index, ShortcutState::Pressed));
        }
        swallow
    }

    fn release(&mut self, code: u16, events: &mut Vec<NativeHotkeyEvent>) -> bool {
        let swallow = self.swallowed.remove(&code);
        if !self.held.remove(&code) {
            return swallow;
        }
        self.press_order.retain(|held| *held != code);
        if self
            .hold
            .is_some_and(|index| self.bindings[index].chord.contains(code))
        {
            self.end_hold(HoldEdge::Up, events);
        }

        if let Some((index, key)) = self.pending_stop {
            if key == code {
                self.pending_stop = None;
                self.ordered_start = None;
                if self.recording(index) {
                    events.push(NativeHotkeyEvent {
                        stop_only: true,
                        ..self.event(index, ShortcutState::Pressed)
                    });
                }
                return swallow;
            }
        }

        let (fire, keep): (Vec<usize>, Vec<usize>) = self
            .deferred
            .iter()
            .copied()
            .partition(|index| self.bindings[*index].chord.contains(code));
        self.deferred = keep;
        for index in fire {
            let binding = &self.bindings[index];
            if !is_switch_role(binding) {
                self.ordered_start = (binding.release_on_key_up
                && matches!(&binding.chord.order, ChordOrder::PressOrder(keys) if keys.len() > 1)
                && !self.recording(index))
            .then_some(index);
            }
            events.push(self.event(index, ShortcutState::Pressed));
            events.push(self.event(index, ShortcutState::Released));
        }

        let (release, keep): (Vec<usize>, Vec<usize>) = self
            .active
            .iter()
            .copied()
            .partition(|index| self.bindings[*index].chord.contains(code));
        self.active = keep;
        for index in release {
            events.push(self.event(index, ShortcutState::Released));
        }
        swallow
    }

    /// The largest binding that contains `code` and is satisfied now. Such a binding cannot
    /// have been satisfied before `code` went down. Only live bindings take part (see
    /// `live_bindings`). A recording-only binding (live only during a Translate recording) wins
    /// a tie against another binding with the same number of keys; other ties keep the first
    /// configured binding.
    fn newly_satisfied_largest(&self, code: u16, live: &[bool]) -> Option<usize> {
        let mut best: Option<usize> = None;
        for (index, binding) in self.bindings.iter().enumerate() {
            if binding.role == HotkeyRole::Hold && self.held.len() != binding.chord.keys.len() {
                continue;
            }
            if (is_switch_role(binding)
                && binding.release_on_key_up
                && self.held.len() != binding.chord.keys.len())
                || !live[index]
                || !binding.chord.contains(code)
                || !binding.chord.is_satisfied_by(&self.held, &self.press_order)
            {
                continue;
            }
            let better = best
                .map(|current| {
                    let current = &self.bindings[current];
                    let (size, current_size) = (binding.chord.keys.len(), current.chord.keys.len());
                    size > current_size
                        || (size == current_size
                            && binding.role == HotkeyRole::Hold
                            && !is_recording_only(current))
                        || (size == current_size
                            && is_recording_only(binding)
                            && !is_recording_only(current))
                })
                .unwrap_or(true);
            if better {
                best = Some(index);
            }
        }
        best
    }
}

/// Payload of the `hotkey:capture` event sent to the settings window.
///
/// - While keys are held: `held` lists their names in press order, `finished: false`.
/// - When the last key goes up: `finished: true` and `held` is the largest set that was held
///   at one time (the latest one if several had the same size).
/// - When Escape is pressed: `cancelled: true`.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct ShortcutCaptureEvent {
    pub held: Vec<String>,
    pub finished: bool,
    pub cancelled: bool,
}

/// Records the keys the user presses while a shortcut field is capturing.
#[derive(Debug, Default)]
pub struct CaptureState {
    held: Vec<u16>,
    peak: Vec<u16>,
    done: bool,
}

fn mac_key_name(code: u16) -> Option<&'static str> {
    native_keys::key_by_code(code).map(|key| key.name)
}

fn windows_key_name(code: u16) -> Option<&'static str> {
    native_keys::windows_key_by_code(code).map(|key| key.name)
}

fn key_names(codes: &[u16], key_name: fn(u16) -> Option<&'static str>) -> Vec<String> {
    codes
        .iter()
        .filter_map(|code| key_name(*code))
        .map(str::to_string)
        .collect()
}

impl CaptureState {
    pub fn held_codes(&self) -> Vec<u16> {
        self.held.clone()
    }

    /// Feed one macOS key edge.
    pub fn handle(&mut self, input: KeyInput) -> (Option<ShortcutCaptureEvent>, bool) {
        self.handle_with(input, native_keys::ESCAPE_KEYCODE, mac_key_name)
    }

    /// Feed one Windows virtual-key edge (`VK_*`, `0x1B` Escape cancels).
    pub fn handle_windows(&mut self, input: KeyInput) -> (Option<ShortcutCaptureEvent>, bool) {
        self.handle_with(input, native_keys::WIN_VK_ESCAPE, windows_key_name)
    }

    /// Feed one key edge using a platform key lookup table and cancel code. Returns the event
    /// to send (if any) and whether to swallow the platform event. Every non-modifier key is
    /// swallowed while capturing, so the keys do not also type into the settings window.
    fn handle_with(
        &mut self,
        input: KeyInput,
        cancel_code: u16,
        key_name: fn(u16) -> Option<&'static str>,
    ) -> (Option<ShortcutCaptureEvent>, bool) {
        let swallow = input.class != KeyClass::Modifier;
        if self.done {
            return (None, swallow);
        }

        if input.pressed {
            if input.code == cancel_code {
                self.done = true;
                return (
                    Some(ShortcutCaptureEvent {
                        held: key_names(&self.held, key_name),
                        finished: false,
                        cancelled: true,
                    }),
                    swallow,
                );
            }
            if input.autorepeat
                || self.held.contains(&input.code)
                || key_name(input.code).is_none()
                || self.held.len() >= MAX_CHORD_KEYS
            {
                return (None, swallow);
            }
            self.held.push(input.code);
            if self.held.len() >= self.peak.len() {
                self.peak = self.held.clone();
            }
            return (Some(self.progress_event(key_name)), swallow);
        }

        // Keys that went down before the capture started are not ours; ignore their release.
        let Some(position) = self.held.iter().position(|code| *code == input.code) else {
            return (None, swallow);
        };
        self.held.remove(position);
        if self.held.is_empty() {
            self.done = true;
            return (
                Some(ShortcutCaptureEvent {
                    held: key_names(&self.peak, key_name),
                    finished: true,
                    cancelled: false,
                }),
                swallow,
            );
        }
        (Some(self.progress_event(key_name)), swallow)
    }

    /// Start over after the OS disabled the tap (events may have been lost).
    pub fn reset(&mut self) {
        self.held.clear();
        self.peak.clear();
    }

    fn progress_event(&self, key_name: fn(u16) -> Option<&'static str>) -> ShortcutCaptureEvent {
        ShortcutCaptureEvent {
            held: key_names(&self.held, key_name),
            finished: false,
            cancelled: false,
        }
    }
}

pub type NativeHotkeyHandler = Arc<dyn Fn(NativeHotkeyEvent) + Send + Sync + 'static>;
pub type ShortcutCaptureHandler = Arc<dyn Fn(ShortcutCaptureEvent) + Send + Sync + 'static>;

#[derive(Clone, Default)]
pub struct NativeHotkeyRuntime {
    inner: Arc<Mutex<NativeHotkeyRuntimeInner>>,
}

#[derive(Default)]
struct NativeHotkeyRuntimeInner {
    monitor: Option<platform::PlatformNativeMonitor>,
}

fn platform_cancel_keycode() -> Option<u16> {
    #[cfg(target_os = "macos")]
    {
        Some(native_keys::ESCAPE_KEYCODE)
    }
    #[cfg(target_os = "windows")]
    {
        Some(native_keys::WIN_VK_ESCAPE)
    }
    #[cfg(all(not(target_os = "macos"), not(target_os = "windows")))]
    {
        None
    }
}

impl NativeHotkeyRuntime {
    #[cfg(target_os = "macos")]
    pub(crate) fn has_disabled_tap(&self) -> bool {
        // No monitor is valid when only optional bindings use the listener.
        self.inner
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .monitor
            .as_ref()
            .is_some_and(|monitor| !monitor.is_enabled())
    }

    #[cfg(target_os = "windows")]
    pub fn refresh_navigation_prefixes(&self) {
        if let Some(monitor) = &self.inner.lock().unwrap_or_else(|e| e.into_inner()).monitor {
            monitor.refresh_navigation_prefixes();
        }
    }

    /// Replace the running listener with one that matches `bindings`. `switch_gate` says when
    /// the Switch language bindings are live. `cancel_gate` says when Escape cancels the
    /// current run (macOS and Windows; with a gate the listener runs even without native bindings).
    /// `role_gate` says which roles may run now (plan `onboarding-shortcut-gate`).
    /// `keystrokes` counts typed keystrokes for typing speed (plan `typing-speed-and-nudge`).
    pub fn install(
        &self,
        mut matcher: ChordMatcher,
        switch_gate: SwitchGate,
        cancel_gate: Option<CancelGate>,
        role_gate: Option<RoleGate>,
        keystrokes: Option<KeystrokeObserver>,
        handler: NativeHotkeyHandler,
    ) -> Result<(), String> {
        let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());

        let cancel_code = platform_cancel_keycode();
        let cancel_gate = cancel_gate.filter(|_| cancel_code.is_some());
        if matcher.bindings.is_empty() && cancel_gate.is_none() {
            let _ = inner.monitor.take();
            return Ok(());
        }

        matcher = matcher.with_switch_gate(switch_gate);
        if let Some(gate) = role_gate {
            matcher = matcher.with_role_gate(gate);
        }
        if let (Some(code), Some(gate)) = (cancel_code, cancel_gate) {
            matcher = matcher.with_cancel_key(code, gate);
        }
        if let Some(observer) = keystrokes {
            matcher = matcher.with_keystroke_observer(observer);
        }
        #[cfg(target_os = "windows")]
        if let Some(monitor) = inner
            .monitor
            .as_ref()
            .filter(|monitor| monitor.is_running())
        {
            monitor.replace_hotkeys(matcher, handler);
            return Ok(());
        }
        let _ = inner.monitor.take();
        inner.monitor = Some(platform::PlatformNativeMonitor::start(matcher, handler)?);
        Ok(())
    }

    /// Replace the running listener with one that reports every key to `handler` so the
    /// settings window can record a new shortcut. Fails when the tap cannot be created
    /// (Accessibility permission missing) or on platforms without capture support.
    pub fn start_capture(&self, handler: ShortcutCaptureHandler) -> Result<(), String> {
        let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        #[cfg(target_os = "windows")]
        if let Some(monitor) = inner
            .monitor
            .as_ref()
            .filter(|monitor| monitor.is_running())
        {
            monitor.replace_capture(handler);
            return Ok(());
        }
        let _ = inner.monitor.take();
        inner.monitor = Some(platform::PlatformNativeMonitor::start_capture(handler)?);
        Ok(())
    }

    pub fn pause(&self) {
        let mut inner = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        #[cfg(target_os = "windows")]
        if let Some(monitor) = &inner.monitor {
            monitor.suspend();
            return;
        }
        let _ = inner.monitor.take();
    }
}

#[cfg(all(not(target_os = "macos"), not(target_os = "windows")))]
mod platform {
    use super::{ChordMatcher, NativeHotkeyHandler, ShortcutCaptureHandler};

    pub struct PlatformNativeMonitor;

    impl PlatformNativeMonitor {
        pub fn start(
            _matcher: ChordMatcher,
            _handler: NativeHotkeyHandler,
        ) -> Result<Self, String> {
            Err("Native hotkey runtime is unsupported on this platform".to_string())
        }

        pub fn start_capture(_handler: ShortcutCaptureHandler) -> Result<Self, String> {
            Err(
                "Shortcut capture through the native listener is unavailable on this platform"
                    .to_string(),
            )
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::hotkey::HotkeyRole;

    const FN: u16 = 63;
    const SPACE: u16 = 49;
    const END: u16 = 119;
    const RIGHT_SHIFT: u16 = 60;
    const RIGHT_CONTROL: u16 = 62;
    const LEFT_COMMAND: u16 = 55;
    const RIGHT_COMMAND: u16 = 54;
    const K: u16 = 40;
    const F13: u16 = 105;
    const ESCAPE: u16 = 53;

    fn binding(role: HotkeyRole, keys: &[u16]) -> NativeHotkeyBinding {
        NativeHotkeyBinding {
            role,
            index: 0,
            chord: NativeChord::new(keys.iter().copied()).unwrap(),
            release_on_key_up: false,
        }
    }

    fn class_of(code: u16) -> KeyClass {
        match native_keys::key_by_code(code) {
            Some(key) if key.is_modifier => KeyClass::Modifier,
            Some(key) if key.standalone => KeyClass::Standalone,
            _ => KeyClass::Typing,
        }
    }

    fn down(code: u16) -> KeyInput {
        KeyInput {
            code,
            pressed: true,
            autorepeat: false,
            class: class_of(code),
        }
    }

    fn up(code: u16) -> KeyInput {
        KeyInput {
            pressed: false,
            ..down(code)
        }
    }

    fn repeat(code: u16) -> KeyInput {
        KeyInput {
            autorepeat: true,
            ..down(code)
        }
    }

    /// Feed inputs; return (role, state) events and the swallow decision per input.
    fn run(
        matcher: &mut ChordMatcher,
        inputs: &[KeyInput],
    ) -> (Vec<(HotkeyRole, ShortcutState)>, Vec<bool>) {
        let mut events = Vec::new();
        let mut swallows = Vec::new();
        for input in inputs {
            swallows.push(matcher.handle(*input, &mut events));
        }
        (
            events
                .iter()
                .map(|event| (event.role, event.state))
                .collect(),
            swallows,
        )
    }

    fn shared_hold() -> ChordMatcher {
        ChordMatcher::new(vec![
            binding(HotkeyRole::Dictation, &[RIGHT_SHIFT]),
            binding(HotkeyRole::Hold, &[RIGHT_SHIFT]),
            binding(HotkeyRole::TranslateSelection, &[END, RIGHT_SHIFT]),
            binding(HotkeyRole::Hold, &[END, RIGHT_SHIFT]),
        ])
        .with_cancel_key(ESCAPE, Arc::new(|| false))
    }

    #[test]
    fn mac_side_modifiers_record_and_share_tap_with_hold() {
        for name in [
            "LeftShift",
            "RightShift",
            "LeftControl",
            "RightControl",
            "LeftOption",
            "RightOption",
            "LeftCommand",
            "RightCommand",
            "Fn",
        ] {
            let key = native_keys::key_by_name(name).unwrap();
            let code = key.code;
            let recorded = capture_run(&[down(code), up(code)]);
            let result = recorded.last().unwrap();
            assert!(result.finished);
            assert_eq!(result.held, [name]);
            let mut matcher = ChordMatcher::new(vec![
                binding(HotkeyRole::Dictation, &[code]),
                binding(HotkeyRole::Hold, &[code]),
            ]);
            let mut events = Vec::new();
            matcher.handle(down(code), &mut events);
            matcher.handle(up(code), &mut events);
            assert!(matches!(
                events[0].hold,
                Some(HoldEdge::Down {
                    tap: Some(HotkeyRole::Dictation),
                    ..
                })
            ));
            assert_eq!(events.len(), 2);
            assert_eq!(events[1].hold, Some(HoldEdge::Up));
        }
    }

    #[test]
    fn hold_repeats_typing_escape_and_lost_edges() {
        let mut matcher = shared_hold();
        let mut events = Vec::new();
        for code in [K, ESCAPE] {
            events.clear();
            assert!(!matcher.handle(down(RIGHT_SHIFT), &mut events));
            assert!(!matcher.handle(repeat(RIGHT_SHIFT), &mut events));
            assert_eq!(matcher.handle(down(code), &mut events), code == ESCAPE);
            assert_eq!(matcher.handle(up(code), &mut events), code == ESCAPE);
            assert!(!matcher.handle(up(RIGHT_SHIFT), &mut events));
            assert_eq!(events.len(), 2);
            assert!(matches!(
                events[0].hold,
                Some(HoldEdge::Down {
                    tap: Some(HotkeyRole::Dictation),
                    ..
                })
            ));
            assert_eq!(events[1].hold, Some(HoldEdge::Cancel));
        }
        matcher.handle(down(RIGHT_SHIFT), &mut events);
        matcher.reset(&mut events);
        assert_eq!(events.last().unwrap().hold, Some(HoldEdge::Cancel));
    }

    #[test]
    fn larger_shared_chord_replaces_prefix_and_releases_once() {
        for order in [[RIGHT_SHIFT, END], [END, RIGHT_SHIFT]] {
            let mut matcher = shared_hold();
            let mut events = Vec::new();
            for code in order {
                matcher.handle(down(code), &mut events);
            }
            assert!(matches!(
                events.last().unwrap().hold,
                Some(HoldEdge::Down {
                    tap: Some(HotkeyRole::TranslateSelection),
                    ..
                })
            ));
            if order[0] == RIGHT_SHIFT {
                assert_eq!(events[1].hold, Some(HoldEdge::Cancel));
            }
            for code in order {
                matcher.handle(up(code), &mut events);
            }
            assert_eq!(
                events
                    .iter()
                    .filter(|e| e.hold == Some(HoldEdge::Up))
                    .count(),
                1
            );
            assert!(events.iter().all(|e| e.role == HotkeyRole::Hold));
        }
    }

    #[test]
    fn hold_practice_cannot_start_the_shared_tap() {
        let mut matcher = shared_hold().with_role_gate(Arc::new(|role| role == HotkeyRole::Hold));
        let mut events = Vec::new();
        matcher.handle(down(RIGHT_SHIFT), &mut events);
        assert!(matches!(
            events[0].hold,
            Some(HoldEdge::Down { tap: None, .. })
        ));
        matcher.handle(up(RIGHT_SHIFT), &mut events);
        assert_eq!(events[1].hold, Some(HoldEdge::Up));
    }

    #[test]
    fn fresh_first_key_stops_only_the_ordered_toggle_that_started() {
        use std::sync::atomic::{AtomicBool, Ordering};
        for role in [
            HotkeyRole::Dictation,
            HotkeyRole::TranslateSelection,
            HotkeyRole::Ask,
        ] {
            for (first, second) in [(0x23, 0xa0), (0xa0, 0x23)] {
                for (up1, up2) in [(first, second), (second, first)] {
                    let mut ordered = binding(role, &[first, second]);
                    ordered.chord = NativeChord::ordered(vec![first, second], false).unwrap();
                    ordered.release_on_key_up = true;
                    let mut single = binding(HotkeyRole::Dictation, &[first]);
                    single.release_on_key_up = true;
                    let recording = Arc::new(AtomicBool::new(false));
                    let active = recording.clone();
                    let mut matcher = ChordMatcher::new(vec![single, ordered]).with_recording_gate(
                        Arc::new(move |r| r == role && active.load(Ordering::SeqCst)),
                    );
                    let mut events = Vec::new();
                    for edge in [down(first), down(second), repeat(second)] {
                        matcher.handle(edge, &mut events);
                    }
                    assert!(events.is_empty());
                    matcher.handle(up(up1), &mut events);
                    assert_eq!(events.len(), 2);
                    assert!(events.iter().all(|e| e.role == role && !e.stop_only));
                    recording.store(true, Ordering::SeqCst);
                    events.clear();
                    for edge in [up(up2), down(first), repeat(first)] {
                        matcher.handle(edge, &mut events);
                    }
                    assert!(events.is_empty());
                    matcher.handle(up(first), &mut events);
                    assert_eq!(events.len(), 1);
                    assert!(events[0].stop_only && events[0].role == role);
                    recording.store(false, Ordering::SeqCst);
                    events.clear();
                    for edge in [down(first), up(first)] {
                        matcher.handle(edge, &mut events);
                    }
                    assert_eq!(events.len(), 2);
                    assert!(events
                        .iter()
                        .all(|e| e.role == HotkeyRole::Dictation && !e.stop_only));
                }
            }
        }
    }

    #[test]
    fn windows_translate_cycle_preserves_first_key_stop_and_ignores_shift_used_with_another_key() {
        let mut translate = binding(HotkeyRole::TranslateSelection, &[END, RIGHT_SHIFT]);
        translate.chord = NativeChord::ordered(vec![END, RIGHT_SHIFT], false).unwrap();
        translate.release_on_key_up = true;
        let mut switch = binding(HotkeyRole::SwitchLanguage, &[RIGHT_SHIFT]);
        switch.release_on_key_up = true;
        let armed = Arc::new(std::sync::atomic::AtomicBool::new(false));
        let switch_gate = armed.clone();
        let recording = armed.clone();
        let mut matcher = ChordMatcher::new(vec![translate, switch])
            .with_switch_gate(Arc::new(move || {
                switch_gate.load(std::sync::atomic::Ordering::SeqCst)
            }))
            .with_recording_gate(Arc::new(move |_| {
                recording.load(std::sync::atomic::Ordering::SeqCst)
            }));
        let (start, _) = run(&mut matcher, &[down(END), down(RIGHT_SHIFT), up(END)]);
        assert_eq!(
            start,
            [
                (HotkeyRole::TranslateSelection, Pressed),
                (HotkeyRole::TranslateSelection, Released)
            ]
        );
        set(&armed, true);
        assert!(run(&mut matcher, &[up(RIGHT_SHIFT)]).0.is_empty());
        assert!(run(
            &mut matcher,
            &[down(RIGHT_SHIFT), down(T), up(T), up(RIGHT_SHIFT)]
        )
        .0
        .is_empty());
        assert_eq!(
            run(
                &mut matcher,
                &[down(RIGHT_SHIFT), repeat(RIGHT_SHIFT), up(RIGHT_SHIFT)]
            )
            .0,
            SWITCH
        );
        let mut events = Vec::new();
        matcher.handle(down(END), &mut events);
        assert!(events.is_empty());
        matcher.handle(up(END), &mut events);
        assert_eq!(events.len(), 1);
        assert!(events[0].stop_only && events[0].role == HotkeyRole::TranslateSelection);
    }

    /// The user's real bindings: Dictate `End`, Ask `End + Right Control`, Translate
    /// `End + Right Shift`.
    fn user_matcher() -> ChordMatcher {
        ChordMatcher::new(vec![
            binding(HotkeyRole::Dictation, &[END]),
            binding(HotkeyRole::Ask, &[END, RIGHT_CONTROL]),
            binding(HotkeyRole::TranslateSelection, &[END, RIGHT_SHIFT]),
        ])
    }

    use ShortcutState::{Pressed, Released};

    #[test]
    fn windows_ordered_toggle_prefers_the_full_chord_and_fires_once_on_release() {
        let end = native_keys::WIN_VK_END;
        let shift = 0xA0;
        let native = |role, keys| NativeHotkeyBinding {
            role,
            index: 0,
            chord: NativeChord::ordered(keys, false).unwrap(),
            release_on_key_up: true,
        };
        let bindings = vec![
            native(HotkeyRole::Dictation, vec![end]),
            native(HotkeyRole::TranslateSelection, vec![end, shift]),
            native(HotkeyRole::Ask, vec![shift, end]),
        ];
        for (first, second, role) in [
            (end, shift, HotkeyRole::TranslateSelection),
            (shift, end, HotkeyRole::Ask),
        ] {
            for (first_up, second_up) in [(first, second), (second, first)] {
                let mut matcher = ChordMatcher::new(bindings.clone());
                let (pressed, _) = run(
                    &mut matcher,
                    &[down(first), repeat(first), down(second), repeat(second)],
                );
                assert!(pressed.is_empty());
                assert_eq!(
                    run(&mut matcher, &[up(first_up), up(second_up)]).0,
                    vec![(role, Pressed), (role, Released)],
                );
            }
        }
        let mut matcher = ChordMatcher::new(bindings);
        assert!(run(&mut matcher, &[down(end), repeat(end)]).0.is_empty());
        assert_eq!(
            run(&mut matcher, &[up(end)]).0,
            vec![
                (HotkeyRole::Dictation, Pressed),
                (HotkeyRole::Dictation, Released)
            ]
        );
    }

    #[test]
    fn repeated_press_edges_fire_once() {
        let mut matcher = ChordMatcher::new(vec![binding(HotkeyRole::Dictation, &[F13])]);
        let (events, _) = run(
            &mut matcher,
            &[
                down(F13),
                down(F13),
                repeat(F13),
                up(F13),
                up(F13),
                down(F13),
            ],
        );
        assert_eq!(
            events,
            vec![
                (HotkeyRole::Dictation, Pressed),
                (HotkeyRole::Dictation, Released),
                (HotkeyRole::Dictation, Pressed),
            ]
        );
    }

    #[test]
    fn runtime_install_accepts_shared_handler_arc() {
        let runtime = NativeHotkeyRuntime::default();
        let handler: NativeHotkeyHandler = Arc::new(|_| {});

        assert!(runtime
            .install(
                ChordMatcher::new(Vec::new()),
                Arc::new(|| false),
                None,
                None,
                None,
                handler
            )
            .is_ok());
    }

    const LEFT_SHIFT: u16 = 56;

    /// Default bindings (Dictate `Fn`, Translate `Fn + Left Shift`) plus Switch language on
    /// either Shift, with a gate the test opens and closes.
    fn switch_matcher(translate: &[u16]) -> (ChordMatcher, Arc<std::sync::atomic::AtomicBool>) {
        let armed = Arc::new(std::sync::atomic::AtomicBool::new(false));
        let gate_flag = Arc::clone(&armed);
        let matcher = ChordMatcher::new(vec![
            binding(HotkeyRole::Dictation, &[FN]),
            binding(HotkeyRole::TranslateSelection, translate),
            binding(HotkeyRole::SwitchLanguage, &[LEFT_SHIFT]),
            binding(HotkeyRole::SwitchLanguage, &[RIGHT_SHIFT]),
        ])
        .with_switch_gate(Arc::new(move || {
            gate_flag.load(std::sync::atomic::Ordering::SeqCst)
        }));
        (matcher, armed)
    }

    fn set(flag: &std::sync::atomic::AtomicBool, value: bool) {
        flag.store(value, std::sync::atomic::Ordering::SeqCst);
    }

    #[test]
    fn switch_language_is_ignored_and_passes_through_outside_a_translate_recording() {
        let (mut matcher, _armed) = switch_matcher(&[FN, LEFT_SHIFT]);
        let (events, swallows) = run(
            &mut matcher,
            &[
                down(RIGHT_SHIFT),
                up(RIGHT_SHIFT),
                down(LEFT_SHIFT),
                up(LEFT_SHIFT),
            ],
        );
        assert!(events.is_empty());
        assert_eq!(swallows, vec![false, false, false, false]);
    }

    #[test]
    fn switch_language_fires_and_is_swallowed_during_a_translate_recording() {
        let (mut matcher, armed) = switch_matcher(&[FN, LEFT_SHIFT]);
        set(&armed, true);
        // Right Shift is in no larger chord, so it fires on press.
        let (events, swallows) = run(&mut matcher, &[down(RIGHT_SHIFT), up(RIGHT_SHIFT)]);
        assert_eq!(
            events,
            vec![
                (HotkeyRole::SwitchLanguage, Pressed),
                (HotkeyRole::SwitchLanguage, Released),
            ]
        );
        assert_eq!(swallows, vec![true, true]);

        // Left Shift is part of Fn + Left Shift, so it fires when it goes up alone.
        let (events, swallows) = run(&mut matcher, &[down(LEFT_SHIFT), up(LEFT_SHIFT)]);
        assert_eq!(
            events,
            vec![
                (HotkeyRole::SwitchLanguage, Pressed),
                (HotkeyRole::SwitchLanguage, Released),
            ]
        );
        assert_eq!(swallows, vec![true, true]);
    }

    #[test]
    fn switch_key_held_from_the_translate_chord_does_not_count() {
        let (mut matcher, armed) = switch_matcher(&[FN, LEFT_SHIFT]);
        let (events, _) = run(&mut matcher, &[down(FN), down(LEFT_SHIFT)]);
        assert_eq!(events, vec![(HotkeyRole::TranslateSelection, Pressed)]);

        // The recording starts while the chord is still held.
        set(&armed, true);
        let (events, swallows) = run(&mut matcher, &[up(LEFT_SHIFT), up(FN)]);
        assert_eq!(events, vec![(HotkeyRole::TranslateSelection, Released)]);
        assert_eq!(
            swallows,
            vec![false, false],
            "the chord's release reaches the app"
        );

        // A fresh press counts.
        let (events, _) = run(&mut matcher, &[down(LEFT_SHIFT), up(LEFT_SHIFT)]);
        assert_eq!(
            events,
            vec![
                (HotkeyRole::SwitchLanguage, Pressed),
                (HotkeyRole::SwitchLanguage, Released),
            ]
        );
    }

    #[test]
    fn translate_chord_again_finishes_instead_of_switching() {
        let (mut matcher, armed) = switch_matcher(&[FN, LEFT_SHIFT]);
        set(&armed, true);
        // Shift first, then Fn: the larger Translate chord wins over the waiting switch.
        let (events, swallows) = run(
            &mut matcher,
            &[down(LEFT_SHIFT), down(FN), up(FN), up(LEFT_SHIFT)],
        );
        assert_eq!(
            events,
            vec![
                (HotkeyRole::TranslateSelection, Pressed),
                (HotkeyRole::TranslateSelection, Released),
            ]
        );
        // Shift went down swallowed, so its release is swallowed too.
        assert_eq!(swallows, vec![true, false, false, true]);
    }

    #[test]
    fn hold_mode_switches_with_the_other_shift_while_the_chord_is_held() {
        let (mut matcher, armed) = switch_matcher(&[END, RIGHT_SHIFT]);
        let (events, _) = run(&mut matcher, &[down(END), down(RIGHT_SHIFT)]);
        assert_eq!(events, vec![(HotkeyRole::TranslateSelection, Pressed)]);
        set(&armed, true);
        let (events, _) = run(&mut matcher, &[down(LEFT_SHIFT), up(LEFT_SHIFT)]);
        assert_eq!(
            events,
            vec![
                (HotkeyRole::SwitchLanguage, Pressed),
                (HotkeyRole::SwitchLanguage, Released),
            ]
        );
        let (events, _) = run(&mut matcher, &[up(END)]);
        assert_eq!(events, vec![(HotkeyRole::TranslateSelection, Released)]);
    }

    #[test]
    fn dictate_key_still_fires_during_a_translate_recording() {
        let (mut matcher, armed) = switch_matcher(&[FN, LEFT_SHIFT]);
        set(&armed, true);
        let (events, _) = run(&mut matcher, &[down(FN), up(FN)]);
        assert_eq!(
            events,
            vec![
                (HotkeyRole::Dictation, Pressed),
                (HotkeyRole::Dictation, Released),
            ]
        );
    }

    const LEFT_CONTROL: u16 = 59;
    const LEFT_OPTION: u16 = 58;
    const T: u16 = 17;

    /// A matcher built like the app builds it (plan `translate-pill-and-keys`): the configured
    /// shortcuts plus the Translate stop keys from the registration plan, with a Translate
    /// recording gate the test opens and closes.
    fn plan_matcher(
        dictation: &str,
        ask: Option<&str>,
        translate: &str,
        switch_language: Option<&str>,
    ) -> (ChordMatcher, Arc<std::sync::atomic::AtomicBool>) {
        let binding = |value: &str| crate::storage::ShortcutBinding::from_hotkey(value).unwrap();
        let config = crate::storage::HotkeyConfig {
            dictation: binding(dictation),
            ask: ask.map(binding),
            translate: Some(binding(translate)),
            dictation_bindings: vec![binding(dictation)],
            ask_bindings: ask.map(binding).into_iter().collect(),
            translate_bindings: vec![binding(translate)],
            edit_selection: None,
            switch_scene: None,
            open_app: None,
            dictation_mode: "toggle".to_string(),
            switch_language: switch_language.map(binding),
            hold_shortcuts: crate::storage::default_hold_shortcuts(),
        };
        mac_plan_matcher(&config)
    }

    fn mac_plan_matcher(
        config: &crate::storage::HotkeyConfig,
    ) -> (ChordMatcher, Arc<std::sync::atomic::AtomicBool>) {
        let plan =
            crate::hotkey::hotkey_registration_plan_from_config_for_platform(config, "macos")
                .unwrap();
        let bindings = plan
            .native
            .iter()
            .chain(plan.translate_stop.iter())
            .map(|registered| NativeHotkeyBinding {
                role: registered.role,
                index: registered.index,
                chord: registered.chord.clone(),
                release_on_key_up: false,
            })
            .collect();
        let armed = Arc::new(std::sync::atomic::AtomicBool::new(false));
        let gate_flag = Arc::clone(&armed);
        let matcher = ChordMatcher::new(bindings).with_switch_gate(Arc::new(move || {
            gate_flag.load(std::sync::atomic::Ordering::SeqCst)
        }));
        (matcher, armed)
    }

    /// The user's bindings: Dictate `End`, Ask `End + Right Control`, Translate
    /// `End + Right Shift`, Switch language `Shift`.
    fn user_translate_matcher() -> (ChordMatcher, Arc<std::sync::atomic::AtomicBool>) {
        plan_matcher(
            "End",
            Some("End+RightControl"),
            "End+RightShift",
            Some("Shift"),
        )
    }

    const STOP: [(HotkeyRole, ShortcutState); 2] = [
        (HotkeyRole::StopTranslate, Pressed),
        (HotkeyRole::StopTranslate, Released),
    ];
    const SWITCH: [(HotkeyRole, ShortcutState); 2] = [
        (HotkeyRole::SwitchLanguage, Pressed),
        (HotkeyRole::SwitchLanguage, Released),
    ];

    #[test]
    fn user_bindings_end_alone_stops_a_translate_recording() {
        let (mut matcher, armed) = user_translate_matcher();
        set(&armed, true);
        // End is part of End + Right Shift, so it fires when it goes up alone; it stays
        // swallowed, so the cursor does not move.
        let (events, swallows) = run(&mut matcher, &[down(END), up(END)]);
        assert_eq!(events, STOP.to_vec());
        assert_eq!(swallows, vec![true, true]);
    }

    #[test]
    fn user_bindings_either_shift_switches_during_a_translate_recording() {
        let (mut matcher, armed) = user_translate_matcher();
        set(&armed, true);
        let (events, swallows) = run(&mut matcher, &[down(RIGHT_SHIFT), up(RIGHT_SHIFT)]);
        assert_eq!(events, SWITCH.to_vec());
        assert_eq!(swallows, vec![true, true]);
        let (events, _) = run(&mut matcher, &[down(LEFT_SHIFT), up(LEFT_SHIFT)]);
        assert_eq!(events, SWITCH.to_vec());
    }

    #[test]
    fn user_bindings_whole_translate_shortcut_again_stops_in_either_order() {
        let (mut matcher, armed) = user_translate_matcher();
        set(&armed, true);
        let translate = vec![
            (HotkeyRole::TranslateSelection, Pressed),
            (HotkeyRole::TranslateSelection, Released),
        ];
        // End first: the waiting stop key gives way to the larger Translate chord.
        let (events, _) = run(
            &mut matcher,
            &[down(END), down(RIGHT_SHIFT), up(RIGHT_SHIFT), up(END)],
        );
        assert_eq!(events, translate);
        // Right Shift first: the waiting switch gives way too, so it does not switch.
        let (events, _) = run(
            &mut matcher,
            &[down(RIGHT_SHIFT), down(END), up(END), up(RIGHT_SHIFT)],
        );
        assert_eq!(events, translate);
    }

    #[test]
    fn user_bindings_keys_are_unchanged_outside_a_translate_recording() {
        let (mut matcher, _armed) = user_translate_matcher();
        let (events, _) = run(&mut matcher, &[down(END), up(END)]);
        assert_eq!(
            events,
            vec![
                (HotkeyRole::Dictation, Pressed),
                (HotkeyRole::Dictation, Released),
            ]
        );
        let (events, swallows) = run(&mut matcher, &[down(RIGHT_SHIFT), up(RIGHT_SHIFT)]);
        assert!(events.is_empty());
        assert_eq!(swallows, vec![false, false]);
    }

    #[test]
    fn stop_key_held_from_the_translate_chord_does_not_stop() {
        let (mut matcher, armed) = user_translate_matcher();
        let (events, _) = run(&mut matcher, &[down(END), down(RIGHT_SHIFT)]);
        assert_eq!(events, vec![(HotkeyRole::TranslateSelection, Pressed)]);
        // The recording starts while the chord is still held; letting go does not stop it.
        set(&armed, true);
        let (events, _) = run(&mut matcher, &[up(RIGHT_SHIFT), up(END)]);
        assert_eq!(events, vec![(HotkeyRole::TranslateSelection, Released)]);
        // A fresh press of End stops.
        let (events, _) = run(&mut matcher, &[down(END), up(END)]);
        assert_eq!(events, STOP.to_vec());
    }

    #[test]
    fn default_bindings_fn_alone_stops_and_left_shift_switches() {
        let (mut matcher, armed) =
            plan_matcher("Fn", Some("Fn+Space"), "Fn+LeftShift", Some("Shift"));
        set(&armed, true);
        let (events, swallows) = run(&mut matcher, &[down(FN), up(FN)]);
        assert_eq!(events, STOP.to_vec());
        // Fn is a modifier: the app still sees it.
        assert_eq!(swallows, vec![false, false]);
        let (events, _) = run(&mut matcher, &[down(LEFT_SHIFT), up(LEFT_SHIFT)]);
        assert_eq!(events, SWITCH.to_vec());
        let (events, _) = run(
            &mut matcher,
            &[down(LEFT_SHIFT), down(FN), up(FN), up(LEFT_SHIFT)],
        );
        assert_eq!(
            events,
            vec![
                (HotkeyRole::TranslateSelection, Pressed),
                (HotkeyRole::TranslateSelection, Released),
            ]
        );
    }

    #[test]
    fn first_key_of_a_global_translate_shortcut_stops_even_though_it_is_no_shortcut() {
        // Ctrl + Option + T is handled by the global-shortcut plugin; Ctrl is no shortcut.
        let (mut matcher, armed) = plan_matcher("Fn", None, "Ctrl+Option+T", Some("Shift"));
        let (events, swallows) = run(&mut matcher, &[down(LEFT_CONTROL), up(LEFT_CONTROL)]);
        assert!(events.is_empty(), "Ctrl is left alone outside a recording");
        assert_eq!(swallows, vec![false, false]);

        set(&armed, true);
        let (events, swallows) = run(&mut matcher, &[down(RIGHT_CONTROL), up(RIGHT_CONTROL)]);
        assert_eq!(events, STOP.to_vec());
        assert_eq!(
            swallows,
            vec![false, false],
            "a modifier stop key is not swallowed"
        );

        // The whole shortcut again stops too (once), and Ctrl alone does not fire on the way.
        let (events, swallows) = run(
            &mut matcher,
            &[
                down(LEFT_CONTROL),
                down(LEFT_OPTION),
                down(T),
                up(T),
                up(LEFT_OPTION),
                up(LEFT_CONTROL),
            ],
        );
        assert_eq!(events, STOP.to_vec());
        assert_eq!(swallows, vec![false, false, true, true, false, false]);
    }

    #[test]
    fn stop_key_used_with_another_key_does_not_stop() {
        const C: u16 = 8;
        let (mut matcher, armed) = plan_matcher("Fn", None, "Ctrl+Option+T", Some("Shift"));
        set(&armed, true);
        // Ctrl + C (copy) during a recording: Ctrl was not pressed alone.
        let (events, swallows) = run(
            &mut matcher,
            &[down(LEFT_CONTROL), down(C), up(C), up(LEFT_CONTROL)],
        );
        assert!(events.is_empty());
        assert_eq!(swallows, vec![false, false, false, false]);

        // The same for End with an unrelated key.
        let (mut matcher, armed) = user_translate_matcher();
        set(&armed, true);
        let (events, _) = run(&mut matcher, &[down(END), down(K), up(K), up(END)]);
        assert!(events.is_empty());
    }

    #[test]
    fn dictate_key_that_is_also_the_stop_key_stops_as_the_stop_key() {
        // Dictate End and Translate End + Right Shift: while a Translate recording runs, End is
        // the stop key (the explicit rule), not Dictate.
        let (mut matcher, armed) = plan_matcher("End", None, "End+RightShift", None);
        set(&armed, true);
        let (events, _) = run(&mut matcher, &[down(END), up(END)]);
        assert_eq!(events, STOP.to_vec());
    }

    #[test]
    fn combo_suppresses_bare_base_when_combo_is_used() {
        let mut matcher = ChordMatcher::new(vec![
            binding(HotkeyRole::Dictation, &[FN]),
            binding(HotkeyRole::Ask, &[FN, SPACE]),
        ]);
        let (events, _) = run(&mut matcher, &[down(FN)]);
        assert!(events.is_empty(), "bare Fn must wait for its release");

        let (events, _) = run(&mut matcher, &[down(SPACE), up(SPACE), up(FN)]);
        assert_eq!(
            events,
            vec![(HotkeyRole::Ask, Pressed), (HotkeyRole::Ask, Released)]
        );
    }

    #[test]
    fn releasing_end_first_releases_right_control_combo() {
        let mut matcher = ChordMatcher::new(vec![
            binding(HotkeyRole::Dictation, &[END]),
            binding(HotkeyRole::TranslateSelection, &[END, RIGHT_CONTROL]),
        ]);
        let (events, _) = run(&mut matcher, &[down(END), down(RIGHT_CONTROL), up(END)]);
        assert_eq!(
            events,
            vec![
                (HotkeyRole::TranslateSelection, Pressed),
                (HotkeyRole::TranslateSelection, Released),
            ]
        );
        let (events, _) = run(&mut matcher, &[up(RIGHT_CONTROL)]);
        assert!(events.is_empty());
    }

    #[test]
    fn combo_dispatches_bare_base_when_no_combo_is_used() {
        let mut matcher = ChordMatcher::new(vec![
            binding(HotkeyRole::Dictation, &[FN]),
            binding(HotkeyRole::Ask, &[FN, SPACE]),
        ]);
        let (events, _) = run(&mut matcher, &[down(FN)]);
        assert!(events.is_empty());
        let (events, _) = run(&mut matcher, &[up(FN)]);
        assert_eq!(
            events,
            vec![
                (HotkeyRole::Dictation, Pressed),
                (HotkeyRole::Dictation, Released),
            ]
        );
    }

    #[test]
    fn user_bindings_bare_end_fires_on_release_and_is_swallowed() {
        let mut matcher = user_matcher();
        let (events, swallows) = run(&mut matcher, &[down(END), repeat(END), up(END)]);
        assert_eq!(
            events,
            vec![
                (HotkeyRole::Dictation, Pressed),
                (HotkeyRole::Dictation, Released),
            ]
        );
        assert_eq!(swallows, vec![true, true, true]);
    }

    #[test]
    fn user_bindings_end_then_right_control_is_ask_only() {
        let mut matcher = user_matcher();
        let (events, swallows) = run(
            &mut matcher,
            &[down(END), down(RIGHT_CONTROL), up(RIGHT_CONTROL), up(END)],
        );
        assert_eq!(
            events,
            vec![(HotkeyRole::Ask, Pressed), (HotkeyRole::Ask, Released)]
        );
        // End swallowed both ways; the modifier always passes through.
        assert_eq!(swallows, vec![true, false, false, true]);
    }

    #[test]
    fn user_bindings_accept_modifier_first_order() {
        let mut matcher = user_matcher();
        let (events, _) = run(
            &mut matcher,
            &[down(RIGHT_SHIFT), down(END), up(END), up(RIGHT_SHIFT)],
        );
        assert_eq!(
            events,
            vec![
                (HotkeyRole::TranslateSelection, Pressed),
                (HotkeyRole::TranslateSelection, Released),
            ]
        );
    }

    #[test]
    fn bare_key_without_combos_fires_on_press() {
        let mut matcher = ChordMatcher::new(vec![
            binding(HotkeyRole::Dictation, &[END]),
            binding(HotkeyRole::Ask, &[F13]),
        ]);
        let (events, _) = run(&mut matcher, &[down(F13)]);
        assert_eq!(events, vec![(HotkeyRole::Ask, Pressed)]);
    }

    #[test]
    fn three_key_chord_suppresses_its_sub_chords() {
        let mut matcher = ChordMatcher::new(vec![
            binding(HotkeyRole::Dictation, &[END]),
            binding(HotkeyRole::TranslateSelection, &[END, RIGHT_SHIFT]),
            binding(HotkeyRole::Ask, &[END, RIGHT_SHIFT, RIGHT_CONTROL]),
        ]);
        let (events, _) = run(
            &mut matcher,
            &[
                down(END),
                down(RIGHT_SHIFT),
                down(RIGHT_CONTROL),
                up(RIGHT_CONTROL),
                up(RIGHT_SHIFT),
                up(END),
            ],
        );
        assert_eq!(
            events,
            vec![(HotkeyRole::Ask, Pressed), (HotkeyRole::Ask, Released)]
        );
    }

    #[test]
    fn deferred_two_key_chord_fires_when_released_before_third_key() {
        let mut matcher = ChordMatcher::new(vec![
            binding(HotkeyRole::Dictation, &[END]),
            binding(HotkeyRole::TranslateSelection, &[END, RIGHT_SHIFT]),
            binding(HotkeyRole::Ask, &[END, RIGHT_SHIFT, RIGHT_CONTROL]),
        ]);
        let (events, _) = run(
            &mut matcher,
            &[down(END), down(RIGHT_SHIFT), up(RIGHT_SHIFT), up(END)],
        );
        assert_eq!(
            events,
            vec![
                (HotkeyRole::TranslateSelection, Pressed),
                (HotkeyRole::TranslateSelection, Released),
            ]
        );
    }

    #[test]
    fn typing_key_is_swallowed_only_when_it_completes_a_chord() {
        let mut matcher = ChordMatcher::new(vec![binding(HotkeyRole::Ask, &[RIGHT_COMMAND, K])]);
        let (events, swallows) = run(&mut matcher, &[down(K), up(K)]);
        assert!(events.is_empty());
        assert_eq!(swallows, vec![false, false], "plain K must still type");

        let (events, swallows) = run(
            &mut matcher,
            &[
                down(RIGHT_COMMAND),
                down(K),
                repeat(K),
                up(K),
                up(RIGHT_COMMAND),
            ],
        );
        assert_eq!(
            events,
            vec![(HotkeyRole::Ask, Pressed), (HotkeyRole::Ask, Released)]
        );
        assert_eq!(swallows, vec![false, true, true, true, false]);
    }

    #[test]
    fn reset_releases_active_chords() {
        let mut matcher = ChordMatcher::new(vec![binding(HotkeyRole::Dictation, &[F13])]);
        let (events, _) = run(&mut matcher, &[down(F13)]);
        assert_eq!(events, vec![(HotkeyRole::Dictation, Pressed)]);
        let mut events = Vec::new();
        matcher.reset(&mut events);
        assert_eq!(events.len(), 1);
        assert_eq!(events[0].state, Released);
        assert!(matcher.held_codes().is_empty());
    }

    fn mac(kind: MacEventKind, keycode: u16, flags: u64) -> MacKeyEvent {
        MacKeyEvent {
            kind,
            keycode,
            flags,
            autorepeat: false,
        }
    }

    #[test]
    fn saved_right_shift_hold_recovers_after_a_missed_typing_key_up() {
        use crate::shortcut_gate::{ShortcutGate, ShortcutGateState};
        use crate::storage::{AppConfig, HotkeyConfig, ShortcutBinding};

        let mut saved = HotkeyConfig::from_legacy("Fn", "Fn+Space", "toggle");
        saved.translate = ShortcutBinding::from_hotkey("Fn+LeftShift");
        saved.hold_shortcuts[0].binding = ShortcutBinding::from_hotkey("RightShift");
        saved.hold_shortcuts[1].binding = ShortcutBinding::from_hotkey("RightOption");
        let config = AppConfig::from_stored_value_with_onboarding(
            serde_json::json!({ "hotkeys": saved }),
            true,
        )
        .unwrap();
        let (matcher, translating) = mac_plan_matcher(&config.hotkeys);
        let gate = ShortcutGateState::new(ShortcutGate::at_startup(true));
        let live = gate.clone();
        let mut tap = TapLogic::Hotkeys(Box::new(
            matcher.with_role_gate(Arc::new(move |role| live.allows(role))),
        ));
        let press = mac(
            MacEventKind::FlagsChanged,
            RIGHT_SHIFT,
            native_keys::FLAG_DEVICE_RIGHT_SHIFT,
        );
        let release = mac(MacEventKind::FlagsChanged, RIGHT_SHIFT, 0);

        // While the letter really is down, Shift still belongs to the editor.
        tap.process_mac_event(mac(MacEventKind::KeyDown, K, 0));
        let typing = tap.process_mac_event_with_key_state(press, false, |code| code == K);
        assert!(!typing.swallow && typing.hotkey_events.is_empty());
        tap.process_mac_event(release);

        // No K-up reached the tap. The next press must work without rebinding.
        let down = tap.process_mac_event_with_key_state(press, false, |_| false);
        assert!(!down.swallow);
        assert_eq!(down.hotkey_events.len(), 1);
        assert_eq!(down.hotkey_events[0].index, 0);
        assert_eq!(
            down.hotkey_events[0].hold,
            Some(HoldEdge::Down {
                tap: None,
                keys: [Some(RIGHT_SHIFT), None, None],
            })
        );
        assert_eq!(
            tap.process_mac_event(release).hotkey_events[0].hold,
            Some(HoldEdge::Up)
        );
        set(&translating, true);
        assert_eq!(
            tap.process_mac_event(press).hotkey_events[0].role,
            HotkeyRole::SwitchLanguage
        );
        tap.process_mac_event(release);
        set(&translating, false);
        gate.set(ShortcutGate::closed());
        tap.process_mac_event(mac(MacEventKind::KeyDown, K, 0));
        let gated = tap.process_mac_event_with_key_state(press, false, |_| false);
        assert!(!gated.swallow && gated.hotkey_events.is_empty());
    }

    #[test]
    fn consecutive_tap_resets_cancel_the_old_hold_and_rearm_the_next_press() {
        let mut tap = TapLogic::Hotkeys(Box::new(shared_hold()));
        let press = mac(
            MacEventKind::FlagsChanged,
            RIGHT_SHIFT,
            native_keys::FLAG_DEVICE_RIGHT_SHIFT,
        );
        let release = mac(MacEventKind::FlagsChanged, RIGHT_SHIFT, 0);
        tap.process_mac_event(press);
        assert_eq!(tap.reset().hotkey_events[0].hold, Some(HoldEdge::Cancel));
        assert!(tap.reset().hotkey_events.is_empty());
        assert!(tap.process_mac_event(release).hotkey_events.is_empty());
        assert!(matches!(
            tap.process_mac_event(press).hotkey_events[0].hold,
            Some(HoldEdge::Down { .. })
        ));
        assert_eq!(
            tap.process_mac_event(release).hotkey_events[0].hold,
            Some(HoldEdge::Up)
        );
    }

    #[test]
    fn missed_release_cancels_a_hold_and_drops_a_deferred_tap() {
        let press = mac(
            MacEventKind::FlagsChanged,
            RIGHT_SHIFT,
            native_keys::FLAG_DEVICE_RIGHT_SHIFT,
        );
        let mut tap = TapLogic::Hotkeys(Box::new(ChordMatcher::new(vec![
            binding(HotkeyRole::Dictation, &[END]),
            binding(HotkeyRole::TranslateSelection, &[END, RIGHT_SHIFT]),
            binding(HotkeyRole::Hold, &[RIGHT_SHIFT]),
        ])));
        assert!(
            tap.process_mac_event(mac(MacEventKind::KeyDown, END, 0))
                .swallow
        );
        let down = tap.process_mac_event_with_key_state(press, false, |_| false);
        assert_eq!(down.hotkey_events.len(), 1);
        assert!(matches!(
            down.hotkey_events[0].hold,
            Some(HoldEdge::Down { .. })
        ));
        // Right Shift went up, but only the subsequent modifier change reached us.
        let next = tap.process_mac_event(mac(
            MacEventKind::FlagsChanged,
            LEFT_SHIFT,
            native_keys::FLAG_DEVICE_LEFT_SHIFT,
        ));
        assert_eq!(next.hotkey_events.len(), 1);
        assert_eq!(next.hotkey_events[0].hold, Some(HoldEdge::Cancel));
    }

    #[cfg(target_os = "macos")]
    #[test]
    fn tap_disabled_while_a_modifier_is_held_releases_once_and_rearms() {
        let mut tap = TapLogic::Hotkeys(Box::new(ChordMatcher::new(vec![binding(
            HotkeyRole::Dictation,
            &[LEFT_COMMAND],
        )])));
        let press = mac(
            MacEventKind::FlagsChanged,
            LEFT_COMMAND,
            native_keys::FLAG_DEVICE_LEFT_COMMAND,
        );
        assert_eq!(tap.process_mac_event(press).hotkey_events[0].state, Pressed);
        assert!(tap.process_mac_event(press).hotkey_events.is_empty());
        assert_eq!(tap.reset().hotkey_events[0].state, Released);
        assert!(tap
            .process_mac_event(mac(MacEventKind::FlagsChanged, LEFT_COMMAND, 0))
            .hotkey_events
            .is_empty());
        assert_eq!(tap.process_mac_event(press).hotkey_events[0].state, Pressed);
    }

    #[cfg(target_os = "macos")]
    #[test]
    fn held_standalone_key_swallows_repeats_without_an_extra_recording() {
        let mut tap = TapLogic::Hotkeys(Box::new(ChordMatcher::new(vec![binding(
            HotkeyRole::Dictation,
            &[END],
        )])));
        let press = mac(MacEventKind::KeyDown, END, 0);
        assert_eq!(tap.process_mac_event(press).hotkey_events[0].state, Pressed);
        let repeated = tap.process_mac_event(MacKeyEvent {
            autorepeat: true,
            ..press
        });
        assert!(repeated.swallow);
        assert!(repeated.hotkey_events.is_empty());
        assert_eq!(
            tap.process_mac_event(mac(MacEventKind::KeyUp, END, 0))
                .hotkey_events[0]
                .state,
            Released
        );
    }

    #[test]
    fn mac_flags_changed_uses_device_bits_for_side() {
        let right_shift_down = mac(
            MacEventKind::FlagsChanged,
            RIGHT_SHIFT,
            0x0002_0000 | native_keys::FLAG_DEVICE_RIGHT_SHIFT,
        );
        assert_eq!(
            mac_key_input(right_shift_down).map(|input| input.pressed),
            Some(true)
        );
        // Left Shift still held (generic Shift bit set) but Right Shift went up.
        let right_shift_up = mac(
            MacEventKind::FlagsChanged,
            RIGHT_SHIFT,
            0x0002_0000 | native_keys::FLAG_DEVICE_LEFT_SHIFT,
        );
        assert_eq!(
            mac_key_input(right_shift_up).map(|input| input.pressed),
            Some(false)
        );
        // CapsLock (57) is ignored.
        assert_eq!(mac_key_input(mac(MacEventKind::FlagsChanged, 57, 0)), None);
    }

    #[test]
    fn typed_keystrokes_are_flagged_for_typing_speed() {
        // Plan `typing-speed-and-nudge`: a letter reaching the app counts; the swallowed End
        // (Dictate), a shortcut with Command, and anything while capturing do not.
        let mut logic = TapLogic::Hotkeys(Box::new(user_matcher()));
        assert!(
            logic
                .process_mac_event(mac(MacEventKind::KeyDown, 0, 0))
                .typed
        );
        assert!(
            !logic
                .process_mac_event(mac(MacEventKind::KeyUp, 0, 0))
                .typed
        );
        assert!(
            !logic
                .process_mac_event(mac(MacEventKind::KeyDown, 9, 0x0010_0000))
                .typed
        );
        let end = logic.process_mac_event(mac(MacEventKind::KeyDown, END, 0));
        assert!(end.swallow && !end.typed);

        let mut capture = TapLogic::Capture(CaptureState::default());
        assert!(
            !capture
                .process_mac_event(mac(MacEventKind::KeyDown, 0, 0))
                .typed
        );
    }

    #[test]
    fn own_copy_keystroke_does_not_fire_a_bare_command_shortcut() {
        // Plan `own-keystrokes`: Dictate on bare Left Command, and Munia sends ⌘C through
        // System Events: Command down, C down and up, Command up.
        let mut logic = TapLogic::Hotkeys(Box::new(ChordMatcher::new(vec![binding(
            HotkeyRole::Dictation,
            &[LEFT_COMMAND],
        )])));
        let cmd = native_keys::FLAG_DEVICE_LEFT_COMMAND | 0x0010_0000;
        let copy = [
            mac(MacEventKind::FlagsChanged, LEFT_COMMAND, cmd),
            mac(MacEventKind::KeyDown, 8, cmd),
            mac(MacEventKind::KeyUp, 8, cmd),
            mac(MacEventKind::FlagsChanged, LEFT_COMMAND, 0),
        ];
        for event in copy {
            let output = logic.process_mac_event_during(event, true);
            assert!(output.hotkey_events.is_empty(), "{event:?}");
            assert!(!output.swallow);
        }
        // Afterwards the user's own Left Command works as before.
        let press = logic.process_mac_event(mac(MacEventKind::FlagsChanged, LEFT_COMMAND, cmd));
        assert_eq!(press.hotkey_events.len(), 1);
        assert_eq!(press.hotkey_events[0].state, Pressed);
        // Without the mark, the same ⌘C fires it (what happened before).
        let mut unmarked = TapLogic::Hotkeys(Box::new(ChordMatcher::new(vec![binding(
            HotkeyRole::Dictation,
            &[LEFT_COMMAND],
        )])));
        let fired = unmarked.process_mac_event(copy[0]);
        assert_eq!(fired.hotkey_events.len(), 1);
    }

    #[test]
    fn a_release_during_an_own_keystroke_still_counts() {
        // The user lets go of End (hold to talk) while Munia sends ⌘C: the release is not
        // lost.
        let mut logic = TapLogic::Hotkeys(Box::new(ChordMatcher::new(vec![binding(
            HotkeyRole::Dictation,
            &[END],
        )])));
        let down = logic.process_mac_event(mac(MacEventKind::KeyDown, END, 0));
        assert_eq!(down.hotkey_events[0].state, Pressed);
        let up = logic.process_mac_event_during(mac(MacEventKind::KeyUp, END, 0), true);
        assert_eq!(up.hotkey_events.len(), 1);
        assert_eq!(up.hotkey_events[0].state, Released);
        assert!(up.swallow);
    }

    #[test]
    fn own_keystroke_mark_lasts_a_moment_after_the_keystroke() {
        let mark = OwnKeystroke::begin();
        assert!(own_keystroke_in_flight());
        drop(mark);
        assert!(own_keystroke_in_flight());
        std::thread::sleep(OWN_KEYSTROKE_TAIL + Duration::from_millis(30));
        assert!(!own_keystroke_in_flight());
    }

    #[test]
    fn windows_capture_records_chords_and_cancels_on_escape() {
        let mut capture = CaptureState::default();
        let vk_end = native_keys::windows_key_by_name("End").unwrap().code;
        let vk_rshift = native_keys::windows_key_by_name("RightShift").unwrap().code;

        let (ev, swallow) = capture.handle_windows(KeyInput {
            code: vk_end,
            pressed: true,
            autorepeat: false,
            class: KeyClass::Standalone,
        });
        assert!(swallow);
        assert_eq!(ev.unwrap().held, vec!["End"]);

        let (ev, swallow) = capture.handle_windows(KeyInput {
            code: vk_rshift,
            pressed: true,
            autorepeat: false,
            class: KeyClass::Modifier,
        });
        assert!(!swallow);
        assert_eq!(ev.unwrap().held, vec!["End", "RightShift"]);

        capture.handle_windows(KeyInput {
            code: vk_rshift,
            pressed: false,
            autorepeat: false,
            class: KeyClass::Modifier,
        });
        let (ev, _) = capture.handle_windows(KeyInput {
            code: vk_end,
            pressed: false,
            autorepeat: false,
            class: KeyClass::Standalone,
        });
        let done = ev.unwrap();
        assert!(done.finished);
        assert_eq!(done.held, vec!["End", "RightShift"]);

        let mut cancelled = CaptureState::default();
        let (ev, swallow) = cancelled.handle_windows(KeyInput {
            code: native_keys::WIN_VK_ESCAPE,
            pressed: true,
            autorepeat: false,
            class: KeyClass::Typing,
        });
        assert!(swallow);
        assert!(ev.unwrap().cancelled);
    }

    #[test]
    fn mac_events_drive_the_users_bindings() {
        let mut logic = TapLogic::Hotkeys(Box::new(user_matcher()));
        let rc = native_keys::FLAG_DEVICE_RIGHT_CONTROL;
        let end_down = logic.process_mac_event(mac(MacEventKind::KeyDown, END, 0));
        assert!(end_down.swallow);
        assert!(end_down.hotkey_events.is_empty());

        let rc_down = logic.process_mac_event(mac(MacEventKind::FlagsChanged, RIGHT_CONTROL, rc));
        assert!(!rc_down.swallow);
        assert_eq!(rc_down.hotkey_events.len(), 1);
        assert_eq!(rc_down.hotkey_events[0].role, HotkeyRole::Ask);

        let end_up = logic.process_mac_event(mac(MacEventKind::KeyUp, END, rc));
        assert!(end_up.swallow);
        assert_eq!(end_up.hotkey_events[0].state, Released);
    }

    #[test]
    fn mac_key_event_picks_up_modifier_held_before_the_tap_started() {
        let mut logic = TapLogic::Hotkeys(Box::new(user_matcher()));
        let output = logic.process_mac_event(mac(
            MacEventKind::KeyDown,
            END,
            native_keys::FLAG_DEVICE_RIGHT_SHIFT,
        ));
        assert_eq!(output.hotkey_events.len(), 1);
        assert_eq!(output.hotkey_events[0].role, HotkeyRole::TranslateSelection);
    }

    #[test]
    fn mac_flags_changed_drops_a_modifier_whose_release_was_missed() {
        let mut logic = TapLogic::Hotkeys(Box::new(user_matcher()));
        let rs = native_keys::FLAG_DEVICE_RIGHT_SHIFT;
        let rc = native_keys::FLAG_DEVICE_RIGHT_CONTROL;
        logic.process_mac_event(mac(MacEventKind::FlagsChanged, RIGHT_SHIFT, rs));
        // The Right Shift release is lost; the next flagsChanged (Right Control down) shows
        // Right Shift is up.
        logic.process_mac_event(mac(MacEventKind::FlagsChanged, RIGHT_CONTROL, rc));
        let output = logic.process_mac_event(mac(MacEventKind::KeyDown, END, rc));
        assert_eq!(output.hotkey_events.len(), 1);
        assert_eq!(output.hotkey_events[0].role, HotkeyRole::Ask);
    }

    fn capture_run(inputs: &[KeyInput]) -> Vec<ShortcutCaptureEvent> {
        let mut capture = CaptureState::default();
        inputs
            .iter()
            .filter_map(|input| capture.handle(*input).0)
            .collect()
    }

    fn progress(held: &[&str]) -> ShortcutCaptureEvent {
        ShortcutCaptureEvent {
            held: held.iter().map(|name| name.to_string()).collect(),
            finished: false,
            cancelled: false,
        }
    }

    #[test]
    fn capture_reports_live_keys_and_finishes_with_the_largest_set() {
        let events = capture_run(&[
            down(END),
            repeat(END),
            down(RIGHT_SHIFT),
            up(RIGHT_SHIFT),
            up(END),
        ]);
        assert_eq!(
            events,
            vec![
                progress(&["End"]),
                progress(&["End", "RightShift"]),
                progress(&["End"]),
                ShortcutCaptureEvent {
                    held: vec!["End".to_string(), "RightShift".to_string()],
                    finished: true,
                    cancelled: false,
                },
            ]
        );
    }

    #[test]
    fn capture_keeps_press_order_and_the_latest_largest_set() {
        let events = capture_run(&[
            down(RIGHT_SHIFT),
            down(END),
            up(END),
            down(F13),
            up(F13),
            up(RIGHT_SHIFT),
        ]);
        let last = events.last().unwrap();
        assert!(last.finished);
        assert_eq!(last.held, vec!["RightShift", "F13"]);
    }

    #[test]
    fn capture_escape_cancels_and_later_keys_are_ignored() {
        let mut capture = CaptureState::default();
        let (_, _) = capture.handle(down(END));
        let (event, swallow) = capture.handle(down(ESCAPE));
        assert!(swallow);
        assert_eq!(
            event,
            Some(ShortcutCaptureEvent {
                held: vec!["End".to_string()],
                finished: false,
                cancelled: true,
            })
        );
        assert_eq!(capture.handle(up(END)).0, None);
    }

    #[test]
    fn capture_limits_chords_to_three_keys_and_ignores_foreign_releases() {
        let events = capture_run(&[
            up(K), // held before capture started
            down(END),
            down(RIGHT_SHIFT),
            down(RIGHT_CONTROL),
            down(F13),
            up(F13),
            up(RIGHT_CONTROL),
            up(RIGHT_SHIFT),
            up(END),
        ]);
        let last = events.last().unwrap();
        assert!(last.finished);
        assert_eq!(last.held, vec!["End", "RightShift", "RightControl"]);
        assert!(events
            .iter()
            .all(|event| event.held.len() <= MAX_CHORD_KEYS));
    }

    #[test]
    fn capture_swallows_keys_but_not_modifiers() {
        let mut logic = TapLogic::Capture(CaptureState::default());
        let key = logic.process_mac_event(mac(MacEventKind::KeyDown, K, 0));
        assert!(key.swallow);
        assert_eq!(key.capture_events, vec![progress(&["K"])]);
        let modifier = logic.process_mac_event(mac(
            MacEventKind::FlagsChanged,
            RIGHT_COMMAND,
            native_keys::FLAG_DEVICE_RIGHT_COMMAND,
        ));
        assert!(!modifier.swallow);
        assert_eq!(
            modifier.capture_events,
            vec![progress(&["K", "RightCommand"])]
        );
        // Unknown keycodes are swallowed too but not reported.
        let unknown = logic.process_mac_event(mac(MacEventKind::KeyDown, 200, 0));
        assert!(unknown.swallow);
        assert!(unknown.capture_events.is_empty());
    }

    /// The user's bindings plus Escape as the cancel key, with a run gate the test controls.
    fn cancel_matcher() -> (ChordMatcher, Arc<std::sync::atomic::AtomicBool>) {
        let active = Arc::new(std::sync::atomic::AtomicBool::new(false));
        let gate_flag = Arc::clone(&active);
        let matcher = user_matcher().with_cancel_key(
            ESCAPE,
            Arc::new(move || gate_flag.load(std::sync::atomic::Ordering::SeqCst)),
        );
        (matcher, active)
    }

    #[test]
    fn escape_passes_through_when_no_run_is_active() {
        let (mut matcher, _active) = cancel_matcher();
        let (events, swallows) = run(&mut matcher, &[down(ESCAPE), repeat(ESCAPE), up(ESCAPE)]);
        assert!(events.is_empty());
        assert_eq!(swallows, vec![false, false, false]);
    }

    #[test]
    fn escape_cancels_and_is_swallowed_during_a_run() {
        let (mut matcher, active) = cancel_matcher();
        set(&active, true);
        let (events, swallows) = run(
            &mut matcher,
            &[down(ESCAPE), repeat(ESCAPE), repeat(ESCAPE), up(ESCAPE)],
        );
        assert_eq!(
            events,
            vec![(HotkeyRole::Cancel, Pressed)],
            "repeats do not re-fire"
        );
        assert_eq!(swallows, vec![true, true, true, true]);
    }

    #[test]
    fn escape_release_after_the_run_ended_is_still_swallowed() {
        let (mut matcher, active) = cancel_matcher();
        set(&active, true);
        let (_, swallows) = run(&mut matcher, &[down(ESCAPE)]);
        assert_eq!(swallows, vec![true]);
        // The cancel ends the run before the key goes up.
        set(&active, false);
        let (events, swallows) = run(&mut matcher, &[repeat(ESCAPE), up(ESCAPE)]);
        assert!(events.is_empty());
        assert_eq!(
            swallows,
            vec![true, true],
            "the app never sees half of the key"
        );
        // The next press is untouched again.
        let (_, swallows) = run(&mut matcher, &[down(ESCAPE), up(ESCAPE)]);
        assert_eq!(swallows, vec![false, false]);
    }

    #[test]
    fn escape_held_before_the_run_does_not_cancel_on_autorepeat() {
        let (mut matcher, active) = cancel_matcher();
        let (_, swallows) = run(&mut matcher, &[down(ESCAPE)]);
        assert_eq!(swallows, vec![false]);
        set(&active, true);
        let (events, swallows) = run(&mut matcher, &[repeat(ESCAPE), up(ESCAPE)]);
        assert!(events.is_empty());
        assert_eq!(swallows, vec![false, false]);
    }

    #[test]
    fn escape_cancel_does_not_disturb_the_shortcuts() {
        let (mut matcher, active) = cancel_matcher();
        let (events, _) = run(&mut matcher, &[down(END), up(END)]);
        assert_eq!(
            events,
            vec![
                (HotkeyRole::Dictation, Pressed),
                (HotkeyRole::Dictation, Released)
            ]
        );
        set(&active, true);
        // Bare End waits for its release (End + Right Shift is also bound).
        let (events, swallows) = run(
            &mut matcher,
            &[down(ESCAPE), up(ESCAPE), down(END), up(END)],
        );
        assert_eq!(
            events,
            vec![
                (HotkeyRole::Cancel, Pressed),
                (HotkeyRole::Dictation, Pressed),
                (HotkeyRole::Dictation, Released)
            ]
        );
        assert_eq!(swallows, vec![true, true, true, true]);
    }

    #[test]
    fn mac_escape_is_swallowed_only_during_a_run_and_capture_keeps_its_meaning() {
        let (matcher, active) = cancel_matcher();
        let mut logic = TapLogic::Hotkeys(Box::new(matcher));
        let idle = logic.process_mac_event(mac(MacEventKind::KeyDown, ESCAPE, 0));
        assert!(!idle.swallow);
        assert!(idle.hotkey_events.is_empty());
        assert!(
            !logic
                .process_mac_event(mac(MacEventKind::KeyUp, ESCAPE, 0))
                .swallow
        );

        set(&active, true);
        let running = logic.process_mac_event(mac(MacEventKind::KeyDown, ESCAPE, 0));
        assert!(running.swallow);
        assert_eq!(running.hotkey_events.len(), 1);
        assert_eq!(running.hotkey_events[0].role, HotkeyRole::Cancel);
        assert!(
            logic
                .process_mac_event(mac(MacEventKind::KeyUp, ESCAPE, 0))
                .swallow
        );

        // Shortcut capture has no cancel key: Escape still cancels the capture.
        let mut capture = TapLogic::Capture(CaptureState::default());
        let output = capture.process_mac_event(mac(MacEventKind::KeyDown, ESCAPE, 0));
        assert!(output.swallow);
        assert!(output.hotkey_events.is_empty());
        assert_eq!(output.capture_events.len(), 1);
        assert!(output.capture_events[0].cancelled);
    }

    // Plan `onboarding-shortcut-gate`.

    /// The user's bindings, Switch language on Left Shift during Translate, Escape as the
    /// cancel key, and the onboarding role gate (closed, as at a first-run start). Returns the
    /// gate and one "run active" flag that drives both the Switch language and cancel gates.
    fn gated_matcher() -> (
        ChordMatcher,
        crate::shortcut_gate::ShortcutGateState,
        Arc<std::sync::atomic::AtomicBool>,
    ) {
        let gate = crate::shortcut_gate::ShortcutGateState::new(
            crate::shortcut_gate::ShortcutGate::at_startup(false),
        );
        let active = Arc::new(std::sync::atomic::AtomicBool::new(false));
        let role_gate = gate.clone();
        let cancel_flag = Arc::clone(&active);
        let switch_flag = Arc::clone(&active);
        let matcher = ChordMatcher::new(vec![
            binding(HotkeyRole::Dictation, &[END]),
            binding(HotkeyRole::Ask, &[END, RIGHT_CONTROL]),
            binding(HotkeyRole::TranslateSelection, &[END, RIGHT_SHIFT]),
            binding(HotkeyRole::SwitchLanguage, &[LEFT_SHIFT]),
        ])
        .with_switch_gate(Arc::new(move || {
            switch_flag.load(std::sync::atomic::Ordering::SeqCst)
        }))
        .with_role_gate(Arc::new(move |role| role_gate.allows(role)))
        .with_cancel_key(
            ESCAPE,
            Arc::new(move || cancel_flag.load(std::sync::atomic::Ordering::SeqCst)),
        );
        (matcher, gate, active)
    }

    #[test]
    fn translate_tutorial_step_stops_with_the_first_key_although_dictate_is_gated() {
        // Plan `translate-pill-and-keys` with plan `onboarding-shortcut-gate`: on the Translate
        // step only Translate and Switch language run, yet End (also the Dictate key) stops.
        let gate = crate::shortcut_gate::ShortcutGateState::new(gate_for(&[
            "translate",
            "switchLanguage",
        ]));
        let (matcher, armed) = user_translate_matcher();
        let role_gate = gate.clone();
        let mut matcher = matcher.with_role_gate(Arc::new(move |role| role_gate.allows(role)));
        set(&armed, true);
        let (events, swallows) = run(&mut matcher, &[down(END), up(END)]);
        assert_eq!(events, STOP.to_vec());
        assert_eq!(swallows, vec![true, true]);

        // On the Dictate step the stop key is not live (no Translate recording, and gated).
        gate.set(gate_for(&["dictation"]));
        set(&armed, false);
        let (events, _) = run(&mut matcher, &[down(END), up(END)]);
        assert_eq!(
            events,
            vec![
                (HotkeyRole::Dictation, Pressed),
                (HotkeyRole::Dictation, Released),
            ]
        );
    }

    fn gate_for(names: &[&str]) -> crate::shortcut_gate::ShortcutGate {
        crate::shortcut_gate::ShortcutGate::from_request(
            crate::shortcut_gate::ShortcutGateRequest::Roles(
                names.iter().map(|name| name.to_string()).collect(),
            ),
        )
        .unwrap()
    }

    #[test]
    fn gated_shortcuts_fire_nothing_and_pass_through() {
        let (mut matcher, _gate, _active) = gated_matcher();
        // End alone, End + Right Control, End + Right Shift: nothing fires and nothing is
        // swallowed, so End moves the cursor in the focused app as if Munia were not there.
        let (events, swallows) = run(
            &mut matcher,
            &[
                down(END),
                repeat(END),
                up(END),
                down(RIGHT_CONTROL),
                down(END),
                up(END),
                up(RIGHT_CONTROL),
                down(RIGHT_SHIFT),
                down(END),
                up(END),
                up(RIGHT_SHIFT),
            ],
        );
        assert!(events.is_empty());
        assert!(swallows.iter().all(|swallow| !swallow));
    }

    #[test]
    fn a_tutorial_step_makes_only_its_role_live() {
        let (mut matcher, gate, _active) = gated_matcher();
        gate.set(gate_for(&["dictation"]));
        // Bare End is Dictation. With Ask and Translate gated it has no larger live chord, so
        // it fires at once instead of waiting for the release.
        let (events, swallows) = run(&mut matcher, &[down(END)]);
        assert_eq!(events, vec![(HotkeyRole::Dictation, Pressed)]);
        assert_eq!(swallows, vec![true]);
        let (events, _) = run(&mut matcher, &[up(END)]);
        assert_eq!(events, vec![(HotkeyRole::Dictation, Released)]);
        // Ask is gated on the Dictate step: End + Right Control fires Dictation, never Ask.
        let (events, _) = run(
            &mut matcher,
            &[down(RIGHT_CONTROL), down(END), up(END), up(RIGHT_CONTROL)],
        );
        assert!(events
            .iter()
            .all(|(role, _)| *role == HotkeyRole::Dictation));

        gate.set(gate_for(&["ask"]));
        let (events, swallows) = run(
            &mut matcher,
            &[down(RIGHT_CONTROL), down(END), up(END), up(RIGHT_CONTROL)],
        );
        assert_eq!(
            events,
            vec![(HotkeyRole::Ask, Pressed), (HotkeyRole::Ask, Released)]
        );
        assert_eq!(swallows, vec![false, true, true, false]);
        // Bare End is Dictation, gated on the Ask step: it fires nothing. End is still part of
        // the live Ask chord, and a standalone key of a live chord is always swallowed.
        let (events, swallows) = run(&mut matcher, &[down(END), up(END)]);
        assert!(events.is_empty());
        assert_eq!(swallows, vec![true, true]);
    }

    #[test]
    fn the_translate_step_allows_translate_and_switch_language() {
        let (mut matcher, gate, active) = gated_matcher();
        gate.set(gate_for(&["translate", "switchLanguage"]));
        let (events, _) = run(&mut matcher, &[down(RIGHT_SHIFT), down(END)]);
        assert_eq!(events, vec![(HotkeyRole::TranslateSelection, Pressed)]);
        // A Translate recording runs: Left Shift switches the language.
        set(&active, true);
        let (events, swallows) = run(&mut matcher, &[down(LEFT_SHIFT), up(LEFT_SHIFT)]);
        assert_eq!(
            events,
            vec![
                (HotkeyRole::SwitchLanguage, Pressed),
                (HotkeyRole::SwitchLanguage, Released)
            ]
        );
        assert_eq!(swallows, vec![true, true]);

        // Without `switchLanguage` in the gate the key is left alone even during a Translate run.
        gate.set(gate_for(&["translate"]));
        let (events, swallows) = run(&mut matcher, &[down(LEFT_SHIFT), up(LEFT_SHIFT)]);
        assert!(events.is_empty());
        assert_eq!(swallows, vec![false, false]);
    }

    #[test]
    fn escape_cancels_an_active_run_even_when_everything_is_gated() {
        let (mut matcher, _gate, active) = gated_matcher();
        set(&active, true);
        let (events, swallows) = run(&mut matcher, &[down(ESCAPE), up(ESCAPE)]);
        assert_eq!(events, vec![(HotkeyRole::Cancel, Pressed)]);
        assert_eq!(swallows, vec![true, true]);
    }

    #[test]
    fn opening_the_gate_restores_the_normal_bindings() {
        let (mut matcher, gate, _active) = gated_matcher();
        gate.set(crate::shortcut_gate::ShortcutGate::All);
        // With every role live, bare End waits for its release (End + Right Shift is larger).
        let (events, swallows) = run(&mut matcher, &[down(END)]);
        assert!(events.is_empty());
        assert_eq!(swallows, vec![true]);
        let (events, _) = run(&mut matcher, &[up(END)]);
        assert_eq!(
            events,
            vec![
                (HotkeyRole::Dictation, Pressed),
                (HotkeyRole::Dictation, Released)
            ]
        );
    }
}
