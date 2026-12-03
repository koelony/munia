use super::*;
use windows_sys::Win32::UI::Input::KeyboardAndMouse::{VK_INSERT, VK_LCONTROL, VK_LSHIFT};
#[test]
fn paste_chords_release_modifiers_in_reverse_after_the_primary_key() {
    for (shortcut, expected) in [
        (
            PasteShortcut::CtrlV,
            vec![
                (VK_LCONTROL, false),
                (86, false),
                (86, true),
                (VK_LCONTROL, true),
            ],
        ),
        (
            PasteShortcut::CtrlShiftV,
            vec![
                (VK_LCONTROL, false),
                (VK_LSHIFT, false),
                (86, false),
                (86, true),
                (VK_LSHIFT, true),
                (VK_LCONTROL, true),
            ],
        ),
        (
            PasteShortcut::ShiftInsert,
            vec![
                (VK_LSHIFT, false),
                (VK_INSERT, false),
                (VK_INSERT, true),
                (VK_LSHIFT, true),
            ],
        ),
    ] {
        let (modifiers, key) = windows_paste_keys(shortcut);
        assert_eq!(
            super::super::windows_sendinput::chord_events(modifiers, key, |vk, up| (vk, up)),
            expected
        );
    }
}

#[test]
fn restore_writes_the_original_only_while_the_paste_owns_the_clipboard() {
    let original = pasteboard::text_snapshot("original clipboard");
    for (sequence, expected) in [(Some(12), Some(&original)), (Some(13), None), (None, None)] {
        let mut restored = None;
        restore_owned_snapshot(Some(&original), 12, sequence, None, |snapshot| {
            restored = Some(snapshot.clone());
            true
        });
        assert_eq!(restored.as_ref(), expected);
    }
}
