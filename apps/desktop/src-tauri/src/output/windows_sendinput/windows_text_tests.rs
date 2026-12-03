use super::*;
use windows_sys::Win32::UI::Input::KeyboardAndMouse::{VK_RETURN, VK_SHIFT, VK_TAB};
use KeyUnit::{Unicode, Virtual};

#[test]
fn text_emits_surrogate_pairs_tabs_and_configured_newlines_in_order() {
    for (newline_mode, newline) in [
        (
            WindowsSendInputNewlineMode::Enter,
            vec![(Virtual(VK_RETURN), false), (Virtual(VK_RETURN), true)],
        ),
        (
            WindowsSendInputNewlineMode::ShiftEnter,
            vec![
                (Virtual(VK_SHIFT), false),
                (Virtual(VK_RETURN), false),
                (Virtual(VK_RETURN), true),
                (Virtual(VK_SHIFT), true),
            ],
        ),
        (
            WindowsSendInputNewlineMode::CrLf,
            vec![
                (Unicode(13), false),
                (Unicode(13), true),
                (Unicode(10), false),
                (Unicode(10), true),
            ],
        ),
    ] {
        let mut events = vec![];
        let count = send_text(
            "😀\t\r\n",
            WindowsSendInputOptions { newline_mode },
            |unit, up| {
                events.push((unit, up));
                Ok(())
            },
        )
        .unwrap();
        assert_eq!(count, 3);
        let mut expected = vec![
            (Unicode(0xd83d), false),
            (Unicode(0xd83d), true),
            (Unicode(0xde00), false),
            (Unicode(0xde00), true),
            (Virtual(VK_TAB), false),
            (Virtual(VK_TAB), true),
        ];
        expected.extend(newline);
        assert_eq!(events, expected);
    }
}

#[test]
fn failed_insertion_stops_at_the_last_complete_character() {
    let mut events = vec![];
    let result = send_text("abc", WindowsSendInputOptions::default(), |unit, up| {
        events.push((unit, up));
        if unit == Unicode(b'b'.into()) {
            return Err(TypeError::SendInputFailed("blocked".into()));
        }
        Ok(())
    });
    assert_eq!(
        map_sendinput_result("abc", result),
        InsertResult::partially_inserted(InsertionStrategy::WindowsSendInput, 1)
    );
    assert_eq!(events.len(), 3);
}
