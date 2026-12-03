//! Windows shortcut input. The low-level hook can consume a bound key; raw input covers
//! foreground windows for which Windows does not call the hook. Both share one matcher.

mod raw_input;

use super::{
    CaptureState, ChordMatcher, KeyClass, KeyInput, KeystrokeObserver, NativeHotkeyEvent,
    NativeHotkeyHandler, ShortcutCaptureEvent, ShortcutCaptureHandler,
};
use crate::native_keys;
use raw_input::RawKeyboard;
use std::collections::{BTreeSet, VecDeque};
use std::ptr;
use std::sync::atomic::{AtomicBool, AtomicPtr, AtomicU32, Ordering as AtomicOrdering};
use std::sync::{mpsc, Arc, Mutex, OnceLock};
use std::thread;
use std::time::Duration;
use windows_sys::Win32::Foundation::{GetLastError, HWND, LPARAM, LRESULT, WPARAM};
use windows_sys::Win32::System::LibraryLoader::{
    GetModuleHandleExW, GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS,
    GET_MODULE_HANDLE_EX_FLAG_UNCHANGED_REFCOUNT,
};
use windows_sys::Win32::System::Threading::GetCurrentThreadId;
use windows_sys::Win32::UI::Input::KeyboardAndMouse::{
    VK_CONTROL, VK_LCONTROL, VK_LMENU, VK_MENU, VK_RCONTROL, VK_RMENU,
};

use windows_sys::Win32::UI::WindowsAndMessaging::{
    CallNextHookEx, CreateWindowExW, DestroyWindow, DispatchMessageW, GetMessageW, PeekMessageW,
    PostThreadMessageW, SetWindowsHookExW, TranslateMessage, UnhookWindowsHookEx, HC_ACTION, HHOOK,
    HWND_MESSAGE, KBDLLHOOKSTRUCT, LLKHF_INJECTED, MSG, PM_NOREMOVE, WH_KEYBOARD_LL, WM_INPUT,
    WM_QUIT,
};

const WM_REFRESH_PREFIXES: u32 = windows_sys::Win32::UI::WindowsAndMessaging::WM_APP + 1;

/// A raw-input notification cannot cancel the navigation keystroke delivered to the editor.
/// Reserve only unmodified navigation keys explicitly bound alone or first in an ordered
/// shortcut. WM_HOTKEY itself never dispatches an action; the matcher still decides on release.
fn refresh_navigation_prefixes(
    hwnd: HWND,
    context: &CallbackContext,
    reserved: &mut BTreeSet<u16>,
) {
    use windows_sys::Win32::UI::Input::KeyboardAndMouse::{RegisterHotKey, UnregisterHotKey};
    reconcile_prefixes(
        context,
        reserved,
        |key, flags| {
            if unsafe { RegisterHotKey(hwnd, i32::from(key), flags, u32::from(key)) } != 0 {
                true
            } else {
                tracing::warn!(
                    "Could not reserve navigation shortcut prefix, error {}",
                    unsafe { GetLastError() }
                );
                false
            }
        },
        |key| unsafe {
            UnregisterHotKey(hwnd, i32::from(key));
        },
    );
}

fn reconcile_prefixes(
    context: &CallbackContext,
    reserved: &mut BTreeSet<u16>,
    mut register: impl FnMut(u16, u32) -> bool,
    mut unregister: impl FnMut(u16),
) {
    use windows_sys::Win32::UI::Input::KeyboardAndMouse::{
        MOD_NOREPEAT, VK_END, VK_HOME, VK_NEXT, VK_PRIOR,
    };
    let state = context.state.lock().unwrap_or_else(|e| e.into_inner());
    let mut wanted = BTreeSet::new();
    if let HookMode::Hotkeys { matcher, .. } = &state.mode {
        // The hook can consume Escape directly. Reserve it as well when a card is
        // up, since Raw Input alone cannot stop Escape reaching the foreground app.
        if matcher
            .escape_card_gate
            .as_ref()
            .is_some_and(|visible| visible())
        {
            wanted.insert(native_keys::WIN_VK_ESCAPE);
        }
        for binding in &matcher.bindings {
            if !binding.release_on_key_up
                || super::is_recording_only(binding)
                || !matcher
                    .role_gate
                    .as_ref()
                    .is_none_or(|gate| gate(binding.role))
            {
                continue;
            }
            let first = match &binding.chord.order {
                super::ChordOrder::PressOrder(keys) => keys.first(),
                _ if binding.chord.keys.len() == 1 => binding.chord.keys.first(),
                _ => None,
            };
            if let Some(&key @ (VK_END | VK_HOME | VK_PRIOR | VK_NEXT)) = first {
                wanted.insert(key);
            }
        }
    }
    drop(state);
    for key in reserved.difference(&wanted) {
        unregister(*key);
    }
    reserved.retain(|key| wanted.contains(key));
    for key in wanted {
        if !reserved.contains(&key) && register(key, MOD_NOREPEAT) {
            reserved.insert(key);
        }
    }
}

const STARTUP_TIMEOUT: Duration = Duration::from_secs(3);
const ACCEPT_SYNTHETIC_EVENTS_ENV: &str = "ORATYPE_ACCEPT_SYNTHETIC_HOTKEY_EVENTS";

const WM_KEYDOWN: usize = 0x0100;
const WM_KEYUP: usize = 0x0101;
const WM_SYSKEYDOWN: usize = 0x0104;
const WM_SYSKEYUP: usize = 0x0105;
static HOOK_CONTEXT: AtomicPtr<CallbackContext> = AtomicPtr::new(ptr::null_mut());

pub(super) struct PlatformNativeMonitor {
    thread_id: u32,
    thread: Option<thread::JoinHandle<()>>,
    context: Arc<CallbackContext>,
}

struct WindowsStartupState {
    thread_id: AtomicU32,
    cancelled: AtomicBool,
}

impl WindowsStartupState {
    fn new() -> Self {
        Self {
            thread_id: AtomicU32::new(0),
            cancelled: AtomicBool::new(false),
        }
    }

    fn cancel(&self) {
        self.cancelled.store(true, AtomicOrdering::SeqCst);
        let thread_id = self.thread_id.load(AtomicOrdering::SeqCst);
        if thread_id != 0 {
            let ok = unsafe { PostThreadMessageW(thread_id, WM_QUIT, 0, 0) };
            if ok == 0 {
                tracing::warn!(
                    "Failed to post WM_QUIT to cancelled Windows native hotkey hook thread: {}",
                    unsafe { GetLastError() }
                );
            }
        }
    }

    fn is_cancelled(&self) -> bool {
        self.cancelled.load(AtomicOrdering::SeqCst)
    }
}

enum HookMode {
    Suspended,
    Hotkeys {
        matcher: ChordMatcher,
        handler: NativeHotkeyHandler,
    },
    Capture {
        capture: CaptureState,
        handler: ShortcutCaptureHandler,
    },
}

struct HookState {
    mode: HookMode,
    // `KBDLLHOOKSTRUCT` omits an autorepeat flag, so track currently depressed VK codes.
    held_vks: BTreeSet<u16>,
    hook_edges: HookEdges,
    reserved_press: Option<(u16, u32)>,
}

impl HookState {
    fn should_handle(
        &mut self,
        edge: KeyboardEdge,
        key: Option<&native_keys::WindowsKey>,
        source: InputSource,
        own_in_flight: bool,
    ) -> bool {
        if source == InputSource::Raw && self.hook_edges.take(edge) {
            return false;
        }
        let HookMode::Hotkeys { matcher, .. } = &mut self.mode else {
            return source == InputSource::Hook;
        };
        let shortcut_key = key.is_some_and(|key| {
            key.is_modifier
                || key.code == native_keys::WIN_VK_ESCAPE
                || matcher.bindings.iter().any(|b| b.chord.contains(key.code))
        });
        if source == InputSource::Hook {
            if shortcut_key {
                self.hook_edges.remember(edge);
            }
            return true;
        }
        if !shortcut_key && edge.pressed && !own_in_flight {
            // Another press invalidates a pending single-key Translate stop. Ordinary
            // typing from raw input never needs to enter the matcher's held-key state.
            matcher.pending_stop = None;
            matcher.deferred.retain(|idx| {
                !matches!(
                    matcher.bindings[*idx].role,
                    crate::hotkey::HotkeyRole::StopTranslate
                        | crate::hotkey::HotkeyRole::SwitchLanguage
                )
            });
        }
        shortcut_key
    }
}

struct CallbackContext {
    state: Mutex<HookState>,
    hook: Mutex<Option<HHOOK>>,
    dispatch: mpsc::Sender<(u32, Dispatch)>,
    generation: Arc<AtomicU32>,
}

enum Dispatch {
    Hotkeys(NativeHotkeyHandler, Vec<NativeHotkeyEvent>),
    Capture(ShortcutCaptureHandler, Vec<ShortcutCaptureEvent>),
    Keystroke(KeystrokeObserver),
}

unsafe impl Send for CallbackContext {}
unsafe impl Sync for CallbackContext {}

struct MessageWindow(HWND);

impl Drop for MessageWindow {
    fn drop(&mut self) {
        unsafe { DestroyWindow(self.0) };
    }
}

// Both Win32 input APIs timestamp an event in milliseconds since system startup.
#[derive(Clone, Copy, PartialEq, Eq)]
struct KeyboardEdge {
    code: u16,
    pressed: bool,
    time: u32,
}

#[derive(Default)]
struct HookEdges(VecDeque<KeyboardEdge>);

impl HookEdges {
    fn remember(&mut self, edge: KeyboardEdge) {
        // The hook runs before the input is queued. Swallowed events usually have no
        // corresponding WM_INPUT, so discard old entries even during a long hold.
        while self
            .0
            .front()
            .is_some_and(|old| edge.time.wrapping_sub(old.time) > 1000)
        {
            self.0.pop_front();
        }
        if self.0.len() == 128 {
            self.0.pop_front();
        }
        self.0.push_back(edge);
    }

    fn take(&mut self, edge: KeyboardEdge) -> bool {
        let Some(index) = self.0.iter().position(|past| *past == edge) else {
            return false;
        };
        self.0.remove(index);
        true
    }
}

impl PlatformNativeMonitor {
    pub fn start(matcher: ChordMatcher, handler: NativeHotkeyHandler) -> Result<Self, String> {
        Self::spawn_hook(HookMode::Hotkeys { matcher, handler })
    }

    // TODO(windows): wire Settings `NativeHotkeyRecorder` UI on Windows so users can record native keys (`End`, `RightAlt`, side modifiers) in the frontend too.
    pub fn start_capture(handler: ShortcutCaptureHandler) -> Result<Self, String> {
        Self::spawn_hook(HookMode::Capture {
            capture: CaptureState::default(),
            handler,
        })
    }

    pub fn is_running(&self) -> bool {
        self.thread
            .as_ref()
            .is_some_and(|thread| !thread.is_finished())
    }

    pub fn replace_hotkeys(&self, matcher: ChordMatcher, handler: NativeHotkeyHandler) {
        self.replace_mode(HookMode::Hotkeys { matcher, handler });
    }

    pub fn replace_capture(&self, handler: ShortcutCaptureHandler) {
        self.replace_mode(HookMode::Capture {
            capture: CaptureState::default(),
            handler,
        });
    }

    pub fn suspend(&self) {
        self.replace_mode(HookMode::Suspended);
    }

    fn replace_mode(&self, mode: HookMode) {
        let mut state = self.context.state.lock().unwrap_or_else(|e| e.into_inner());
        self.context.generation.fetch_add(1, AtomicOrdering::SeqCst);
        state.reserved_press = None;
        state.mode = mode;
        drop(state);
        self.refresh_navigation_prefixes();
    }

    pub fn refresh_navigation_prefixes(&self) {
        unsafe {
            PostThreadMessageW(self.thread_id, WM_REFRESH_PREFIXES, 0, 0);
        }
    }

    fn spawn_hook(mode: HookMode) -> Result<Self, String> {
        let (status_tx, status_rx) = mpsc::channel();
        let (dispatch, incoming) = mpsc::channel();
        let generation = Arc::new(AtomicU32::new(0));
        let dispatch_generation = Arc::clone(&generation);
        thread::Builder::new()
            .name("munia-native-hotkey-dispatch-win".to_string())
            .spawn(move || {
                for (sequence, event) in incoming {
                    if sequence != dispatch_generation.load(AtomicOrdering::SeqCst) {
                        continue;
                    }
                    match event {
                        Dispatch::Hotkeys(handler, events) => {
                            for event in events {
                                handler(event);
                            }
                        }
                        Dispatch::Capture(handler, events) => {
                            for event in events {
                                handler(event);
                            }
                        }
                        Dispatch::Keystroke(observer) => observer(),
                    }
                }
            })
            .map_err(|error| {
                format!("Failed to spawn Windows shortcut dispatch thread: {error}")
            })?;

        let startup = Arc::new(WindowsStartupState::new());
        let thread_startup = Arc::clone(&startup);
        let context = Arc::new(CallbackContext {
            state: Mutex::new(HookState {
                mode,
                held_vks: BTreeSet::new(),
                hook_edges: HookEdges::default(),
                reserved_press: None,
            }),
            hook: Mutex::new(None),
            dispatch,
            generation,
        });
        let thread_context = Arc::clone(&context);
        let thread = thread::Builder::new()
            .name("munia-native-hotkey-win".to_string())
            .spawn(move || run_keyboard_hook_loop(thread_context, thread_startup, status_tx))
            .map_err(|error| {
                format!("Failed to spawn Windows native hotkey monitor thread: {error}")
            })?;

        match status_rx.recv_timeout(STARTUP_TIMEOUT) {
            Ok(Ok(thread_id)) => Ok(Self {
                thread_id,
                thread: Some(thread),
                context,
            }),
            Ok(Err(error)) => {
                startup.cancel();
                let _ = thread.join();
                Err(error)
            }
            Err(mpsc::RecvTimeoutError::Timeout) => {
                startup.cancel();
                let _ = thread.join();
                Err("Timed out starting Windows native hotkey hook after 3 seconds".to_string())
            }
            Err(mpsc::RecvTimeoutError::Disconnected) => {
                startup.cancel();
                let _ = thread.join();
                Err("Windows native hotkey hook thread exited before startup completed".to_string())
            }
        }
    }
}

impl Drop for PlatformNativeMonitor {
    fn drop(&mut self) {
        let ok = unsafe { PostThreadMessageW(self.thread_id, WM_QUIT, 0, 0) };
        if ok == 0 {
            tracing::warn!(
                "Failed to post WM_QUIT to Windows native hotkey hook thread: {}",
                unsafe { GetLastError() }
            );
        }
        if let Some(thread) = self.thread.take() {
            if thread.thread().id() != thread::current().id() && thread.join().is_err() {
                tracing::warn!("Windows native hotkey hook thread panicked during shutdown");
            }
        }
    }
}

fn run_keyboard_hook_loop(
    owned_context: Arc<CallbackContext>,
    startup: Arc<WindowsStartupState>,
    status_tx: mpsc::Sender<Result<u32, String>>,
) {
    let thread_id = unsafe { GetCurrentThreadId() };

    unsafe {
        let mut message: MSG = std::mem::zeroed();
        let _ = PeekMessageW(&mut message, ptr::null_mut(), 0, 0, PM_NOREMOVE);
        startup.thread_id.store(thread_id, AtomicOrdering::SeqCst);

        if startup.is_cancelled() {
            let _ = status_tx.send(Err(
                "Windows native hotkey hook startup was cancelled before install".to_string(),
            ));
            return;
        }

        // Resolve the image containing the actual callback. The hook may be hosted
        // by an executable or a library linked into it.
        // TODO(windows): Windows UIPI blocks `WH_KEYBOARD_LL` events when an elevated (Admin) window has focus unless the binary is Authenticode-signed with `uiAccess="true"`.
        let mut module = ptr::null_mut();
        let module_status = GetModuleHandleExW(
            GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS | GET_MODULE_HANDLE_EX_FLAG_UNCHANGED_REFCOUNT,
            low_level_keyboard_proc as *const () as *const u16,
            &mut module,
        );
        if module_status == 0 {
            let error = GetLastError();
            let _ = status_tx.send(Err(format!(
                "Failed to resolve Windows module handle for native hotkey hook: Win32 error {error}"
            )));
            return;
        }

        let hwnd = CreateWindowExW(
            0,
            windows_sys::w!("STATIC"),
            ptr::null(),
            0,
            0,
            0,
            0,
            0,
            HWND_MESSAGE,
            ptr::null_mut(),
            module,
            ptr::null(),
        );
        if hwnd.is_null() {
            let error = GetLastError();
            let _ = status_tx.send(Err(format!(
                "Failed to create Windows native hotkey message window: Win32 error {error}"
            )));
            return;
        }
        let _window = MessageWindow(hwnd);
        let _raw_keyboard = match RawKeyboard::install(hwnd) {
            Ok(registration) => registration,
            Err(error) => {
                let _ = status_tx.send(Err(error));
                return;
            }
        };

        let context = Arc::as_ptr(&owned_context).cast_mut();
        HOOK_CONTEXT.store(context, AtomicOrdering::SeqCst);
        let hook = SetWindowsHookExW(WH_KEYBOARD_LL, Some(low_level_keyboard_proc), module, 0);
        if hook.is_null() {
            let _ = HOOK_CONTEXT.compare_exchange(
                context,
                ptr::null_mut(),
                AtomicOrdering::SeqCst,
                AtomicOrdering::SeqCst,
            );
            let _ = status_tx.send(Err(format!(
                "Failed to install Windows native hotkey keyboard hook: Win32 error {}",
                GetLastError()
            )));
            return;
        }
        *(*context).hook.lock().unwrap_or_else(|e| e.into_inner()) = Some(hook);

        if startup.is_cancelled() {
            cleanup_context(context);
            let _ = status_tx.send(Err(
                "Windows native hotkey hook startup was cancelled after install".to_string(),
            ));
            return;
        }

        let mut reserved = BTreeSet::new();
        refresh_navigation_prefixes(hwnd, &owned_context, &mut reserved);
        if status_tx.send(Ok(thread_id)).is_err() || startup.is_cancelled() {
            cleanup_context(context);
            return;
        }

        loop {
            let result = GetMessageW(&mut message, ptr::null_mut(), 0, 0);
            if result <= 0 {
                break;
            }
            if message.message == WM_REFRESH_PREFIXES {
                refresh_navigation_prefixes(hwnd, &owned_context, &mut reserved);
                continue;
            }
            if message.message == windows_sys::Win32::UI::WindowsAndMessaging::WM_HOTKEY
                && message.hwnd == hwnd
                && reserved.contains(&(message.wParam as u16))
            {
                // Win32 can omit the raw make edge for a registered key. The break edge
                // and any overlapping modifier still arrive through the regular listener.
                let key = message.wParam as u16;
                let mut state = owned_context
                    .state
                    .lock()
                    .unwrap_or_else(|e| e.into_inner());
                if !state.held_vks.contains(&key) {
                    state.reserved_press = Some((key, message.time));
                }
                continue;
            }
            if message.message == WM_INPUT && message.hwnd == hwnd {
                raw_input::handle_message(&message);
            }
            let _ = TranslateMessage(&message);
            let _ = DispatchMessageW(&message);
        }

        cleanup_context(context);
    }
}

unsafe fn cleanup_context(context: *mut CallbackContext) {
    if let Some(hook) = (*context)
        .hook
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .take()
    {
        if UnhookWindowsHookEx(hook) == 0 {
            tracing::warn!(
                "Failed to unhook Windows native hotkey keyboard hook: {}",
                GetLastError()
            );
        }
    }
    let _ = HOOK_CONTEXT.compare_exchange(
        context,
        ptr::null_mut(),
        AtomicOrdering::SeqCst,
        AtomicOrdering::SeqCst,
    );
}

unsafe extern "system" fn low_level_keyboard_proc(
    code: i32,
    wparam: WPARAM,
    lparam: LPARAM,
) -> LRESULT {
    if code == HC_ACTION as i32 && lparam != 0 {
        let keyboard = *(lparam as *const KBDLLHOOKSTRUCT);
        let injected = (keyboard.flags & LLKHF_INJECTED) != 0;
        // TODO(windows): European layouts emit a synthetic `VK_LCONTROL` (scan code `0x21D` / `LLKHF_ALTDOWN`) immediately before `VK_RMENU` (`AltGr`); verify filtering on real Windows ISO keyboards.
        if (!injected || accept_synthetic_events())
            && dispatch_keyboard_event(keyboard.vkCode, wparam, keyboard.time, InputSource::Hook)
        {
            return 1;
        }
    }

    CallNextHookEx(ptr::null_mut(), code, wparam, lparam)
}

fn key_class_for_windows_vk(key: &native_keys::WindowsKey) -> KeyClass {
    if key.code == VK_RMENU || key.standalone {
        KeyClass::Standalone
    } else if key.is_modifier {
        KeyClass::Modifier
    } else {
        KeyClass::Typing
    }
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum InputSource {
    Hook,
    Raw,
}

fn dispatch_keyboard_event(vk_code: u32, message: WPARAM, time: u32, source: InputSource) -> bool {
    let context = unsafe { callback_context() };
    let Some(context) = context else {
        return false;
    };

    dispatch_in_context(context, vk_code, message, time, source, || {
        super::own_keystroke_in_flight() && !accept_synthetic_events()
    })
}

fn dispatch_in_context(
    context: &CallbackContext,
    vk_code: u32,
    message: WPARAM,
    time: u32,
    source: InputSource,
    own_event: fn() -> bool,
) -> bool {
    let pressed = match message {
        WM_KEYDOWN | WM_SYSKEYDOWN => true,
        WM_KEYUP | WM_SYSKEYUP => false,
        _ => return false,
    };
    let Ok(code) = u16::try_from(vk_code) else {
        return false;
    };
    let key = native_keys::windows_key_by_code(code);
    let own_in_flight = own_event();

    // WM_HOTKEY has no device provenance. Admit its missing key-down only alongside
    // an accepted keyboard edge: a standalone release, or an overlapping press while
    // the reserved key is physically down. A synthetic tap alone cannot arm a shortcut.
    let pending = context
        .state
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .reserved_press
        .take();
    if let Some((prefix, make_time)) = pending {
        let overlapping = pressed
            && prefix != code
            && unsafe {
                windows_sys::Win32::UI::Input::KeyboardAndMouse::GetAsyncKeyState(i32::from(prefix))
            } < 0;
        if (!pressed && code == prefix) || overlapping {
            dispatch_in_context(
                context,
                prefix.into(),
                WM_KEYDOWN,
                make_time,
                InputSource::Raw,
                own_event,
            );
        }
    }

    let mut hotkey_events = Vec::new();
    let mut capture_events = Vec::new();
    let mut hotkey_handler = None;
    let mut capture_handler = None;
    let mut keystroke_observer = None;
    let swallow;
    let sequence;

    {
        let mut state = context.state.lock().unwrap_or_else(|e| e.into_inner());
        sequence = context.generation.load(AtomicOrdering::SeqCst);
        let edge = KeyboardEdge {
            code,
            pressed,
            time,
        };
        if !state.should_handle(edge, key, source, own_in_flight) {
            return false;
        }
        let autorepeat = if pressed {
            !state.held_vks.insert(code)
        } else {
            state.held_vks.remove(&code);
            false
        };
        // The Win32 hook runs before the OS updates GetAsyncKeyState. Track modifiers
        // from these same key edges so shortcut and typing observation agree.
        let ctrl_or_alt_held = state.held_vks.iter().any(|vk| {
            matches!(
                *vk,
                VK_CONTROL | VK_LCONTROL | VK_RCONTROL | VK_MENU | VK_LMENU | VK_RMENU
            )
        });

        match &mut state.mode {
            HookMode::Suspended => return false,
            HookMode::Hotkeys { matcher, handler } => {
                let Some(key) = key else {
                    return false;
                };
                if own_in_flight && pressed && !autorepeat {
                    swallow = false;
                } else {
                    let input = KeyInput {
                        code,
                        pressed,
                        autorepeat,
                        class: key_class_for_windows_vk(key),
                    };
                    swallow = matcher.handle(input, &mut hotkey_events);
                }
                if !hotkey_events.is_empty() {
                    hotkey_handler = Some(Arc::clone(handler));
                }
                if source == InputSource::Hook
                    && !swallow
                    && !own_in_flight
                    && pressed
                    && !autorepeat
                    && !ctrl_or_alt_held
                    && !key.is_modifier
                    && !key.standalone
                {
                    keystroke_observer = matcher.keystroke_observer();
                }
            }
            HookMode::Capture { capture, handler } => {
                if let Some(key) = key {
                    let input = KeyInput {
                        code,
                        pressed,
                        autorepeat,
                        class: if key.is_modifier {
                            KeyClass::Modifier
                        } else {
                            key_class_for_windows_vk(key)
                        },
                    };
                    let (event, should_swallow) = capture.handle_windows(input);
                    swallow = should_swallow;
                    if let Some(event) = event {
                        capture_events.push(event);
                        capture_handler = Some(Arc::clone(handler));
                    }
                } else {
                    swallow = true;
                }
            }
        }
    }

    // Windows can silently remove a slow low-level hook. Send only matched actions
    // and keystroke counts to the worker, so app work never stalls the hook.
    let event = if let Some(handler) = hotkey_handler {
        Some(Dispatch::Hotkeys(handler, hotkey_events))
    } else if let Some(handler) = capture_handler {
        Some(Dispatch::Capture(handler, capture_events))
    } else {
        keystroke_observer.map(Dispatch::Keystroke)
    };
    if let Some(event) = event {
        let _ = context.dispatch.send((sequence, event));
    }
    swallow
}

unsafe fn callback_context<'a>() -> Option<&'a CallbackContext> {
    let ptr = HOOK_CONTEXT.load(AtomicOrdering::SeqCst);
    if ptr.is_null() {
        None
    } else {
        Some(&*ptr)
    }
}

fn accept_synthetic_events() -> bool {
    static ACCEPT: OnceLock<bool> = OnceLock::new();
    *ACCEPT.get_or_init(|| std::env::var(ACCEPT_SYNTHETIC_EVENTS_ENV).ok().as_deref() == Some("1"))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn hook_and_raw_copies_are_consumed_once_even_when_key_edges_are_queued_together() {
        let mut copies = HookEdges::default();
        let down = KeyboardEdge {
            code: native_keys::WIN_VK_END,
            pressed: true,
            time: u32::MAX,
        };
        let up = KeyboardEdge {
            pressed: false,
            time: 0,
            ..down
        };
        copies.remember(down);
        copies.remember(up);
        assert!(copies.take(down));
        assert!(!copies.take(down));
        assert!(copies.take(up));
        assert!(!copies.take(up));
        copies.remember(down);
        copies.remember(KeyboardEdge { time: 2000, ..down });
        assert!(!copies.take(down));
    }
}

#[cfg(test)]
mod windows_dispatch_tests;
