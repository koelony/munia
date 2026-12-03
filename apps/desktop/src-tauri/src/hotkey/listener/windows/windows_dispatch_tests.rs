use super::*;
use crate::hotkey::{
    listener::{NativeChord, NativeHotkeyBinding},
    HotkeyRole,
};
use windows_sys::Win32::UI::Input::KeyboardAndMouse::{
    MOD_NOREPEAT, VK_END, VK_ESCAPE, VK_LSHIFT, VK_RETURN, VK_TAB,
};

fn context(matcher: ChordMatcher) -> (CallbackContext, mpsc::Receiver<(u32, Dispatch)>) {
    let (dispatch, rx) = mpsc::channel();
    (
        CallbackContext {
            state: Mutex::new(HookState {
                mode: HookMode::Hotkeys {
                    matcher,
                    handler: Arc::new(|_| {}),
                },
                held_vks: BTreeSet::new(),
                hook_edges: HookEdges::default(),
                reserved_press: None,
            }),
            hook: Mutex::new(None),
            dispatch,
            generation: Arc::new(AtomicU32::new(0)),
        },
        rx,
    )
}

fn binding(key: u16) -> NativeHotkeyBinding {
    NativeHotkeyBinding {
        role: HotkeyRole::Dictation,
        index: 0,
        chord: NativeChord::new([key]).unwrap(),
        release_on_key_up: true,
    }
}

#[test]
fn reservation_retries_conflicts_without_releasing_another_apps_key() {
    let visible = Arc::new(AtomicBool::new(true));
    let flag = visible.clone();
    let (ctx, _) = context(
        ChordMatcher::new(vec![binding(VK_END), binding(VK_LSHIFT)])
            .with_escape_card_gate(Arc::new(move || flag.load(AtomicOrdering::SeqCst))),
    );
    let mut reserved = BTreeSet::new();
    let mut attempts = vec![];
    reconcile_prefixes(
        &ctx,
        &mut reserved,
        |key, flags| {
            attempts.push((key, flags));
            key != VK_END
        },
        |_| panic!("no reservations yet"),
    );
    assert_eq!(
        attempts,
        [(VK_ESCAPE, MOD_NOREPEAT), (VK_END, MOD_NOREPEAT)]
    );
    assert_eq!(reserved, BTreeSet::from([VK_ESCAPE]));
    visible.store(false, AtomicOrdering::SeqCst);
    let mut released = vec![];
    reconcile_prefixes(
        &ctx,
        &mut reserved,
        |key, _| {
            assert_eq!(key, VK_END);
            true
        },
        |key| released.push(key),
    );
    assert_eq!(released, [VK_ESCAPE]);
    assert_eq!(reserved, BTreeSet::from([VK_END]));
    reconcile_prefixes(
        &ctx,
        &mut reserved,
        |_, _| panic!("already registered"),
        |_| panic!("still bound"),
    );
}

#[test]
fn escape_closes_one_card_and_other_navigation_reaches_the_focused_app() {
    let visible = Arc::new(AtomicBool::new(true));
    let flag = visible.clone();
    let (ctx, rx) = context(ChordMatcher::new(vec![]).with_cancel_key(
        VK_ESCAPE,
        Arc::new(move || flag.load(AtomicOrdering::SeqCst)),
    ));
    let edge = |key: u16, message| {
        dispatch_in_context(&ctx, key.into(), message, 0, InputSource::Hook, || false)
    };
    for key in [VK_TAB, VK_RETURN] {
        assert!(!edge(key, WM_KEYDOWN));
        assert!(!edge(key, WM_KEYUP));
    }
    assert!(edge(VK_ESCAPE, WM_KEYDOWN));
    visible.store(false, AtomicOrdering::SeqCst);
    assert!(edge(VK_ESCAPE, WM_KEYDOWN));
    assert!(edge(VK_ESCAPE, WM_KEYUP));
    assert!(!edge(VK_ESCAPE, WM_KEYDOWN));
    assert!(!edge(VK_ESCAPE, WM_KEYUP));
    let (_, Dispatch::Hotkeys(_, events)) = rx.try_recv().unwrap() else {
        panic!("expected cancel")
    };
    assert_eq!(events.len(), 1);
    assert_eq!(events[0].role, HotkeyRole::Cancel);
    assert!(rx.try_recv().is_err());
}

#[test]
fn modifier_only_binding_survives_repeat_and_duplicate_raw_edges() {
    let (ctx, rx) = context(ChordMatcher::new(vec![binding(VK_LSHIFT)]));
    for (time, message) in [WM_KEYDOWN, WM_KEYDOWN, WM_KEYUP].into_iter().enumerate() {
        for source in [InputSource::Hook, InputSource::Raw] {
            assert!(!dispatch_in_context(
                &ctx,
                VK_LSHIFT.into(),
                message,
                time as u32,
                source,
                || false
            ));
        }
    }
    let events: Vec<_> = rx
        .try_iter()
        .flat_map(|(_, dispatch)| match dispatch {
            Dispatch::Hotkeys(_, events) => events,
            _ => panic!("unexpected observer"),
        })
        .collect();
    assert_eq!(
        events.iter().map(|event| event.state).collect::<Vec<_>>(),
        [
            tauri_plugin_global_shortcut::ShortcutState::Pressed,
            tauri_plugin_global_shortcut::ShortcutState::Released
        ]
    );
    assert!(events
        .iter()
        .all(|event| event.role == HotkeyRole::Dictation));
}

#[test]
fn reserved_navigation_release_recovers_the_missing_press_once() {
    let (ctx, rx) = context(ChordMatcher::new(vec![binding(VK_END)]));
    // WM_HOTKEY reserved the press. The accepted raw release supplies provenance.
    ctx.state.lock().unwrap().reserved_press = Some((VK_END, 10));
    dispatch_in_context(&ctx, VK_END.into(), WM_KEYUP, 11, InputSource::Raw, || {
        false
    });
    let (_, Dispatch::Hotkeys(_, events)) = rx.try_recv().unwrap() else {
        panic!("expected completed shortcut")
    };
    assert_eq!(
        events.iter().map(|e| e.state).collect::<Vec<_>>(),
        [
            tauri_plugin_global_shortcut::ShortcutState::Pressed,
            tauri_plugin_global_shortcut::ShortcutState::Released
        ]
    );
    dispatch_in_context(&ctx, VK_END.into(), WM_KEYUP, 12, InputSource::Raw, || {
        false
    });
    assert!(rx.try_recv().is_err());
}
