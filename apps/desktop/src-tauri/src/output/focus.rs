//! Plan `copy-when-no-field`: is there a text field to paste into?
//!
//! Before a Dictate or Translate result is pasted, OraType asks macOS Accessibility for the
//! focused UI element of the whole system (the element keyboard input goes to, in whatever app
//! is frontmost) and reads its role and a few attributes. Only a clear "this is not a text
//! field" skips the paste; the pill then offers a Copy button instead. When the answer is not
//! clear (an error, no focused element, or a role that apps also use for their custom text
//! views), OraType pastes as before, because some web, Electron and custom-drawn apps report
//! their fields poorly and must not lose paste.
//!
//! The decision itself is a pure function over the role and attributes
//! ([`decide_focus`]), so it is tested without any app.

/// What the focus check found.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum FocusDecision {
    /// A text field (or something that takes text) has focus: paste.
    Editable,
    /// Focus is clearly on something that does not take text (a list, a button, an image):
    /// do not paste; offer the Copy pill.
    NotEditable,
    /// Could not tell: paste as before.
    Unknown,
}

/// What Accessibility reported about the focused element. Only role names and flags; the
/// element's text is never read.
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct FocusedElementInfo {
    /// `AXRole`, for example `AXTextField`.
    pub role: Option<String>,
    /// `AXSubrole`, for example `AXSearchField`.
    pub subrole: Option<String>,
    /// `AXValue` can be set.
    pub value_settable: bool,
    /// `AXSelectedTextRange` can be set (a caret or selection that can move).
    pub selected_range_settable: bool,
    /// The element sits inside editable web content (`AXEditableAncestor`, WebKit and
    /// Chromium).
    pub has_editable_ancestor: bool,
}

/// Roles that take typed text.
const TEXT_ROLES: &[&str] = &["AXTextField", "AXTextArea", "AXComboBox", "AXSearchField"];

/// Subroles of text fields (their role is `AXTextField`, but some apps only set the subrole).
const TEXT_SUBROLES: &[&str] = &["AXSearchField", "AXSecureTextField"];

/// Roles that clearly do not take pasted text. Deliberately short: roles that apps also use for
/// custom text views or canvases (`AXGroup`, `AXScrollArea`, `AXWindow`, `AXWebArea`,
/// `AXTable`, `AXLayoutArea`, ...) are not here, so they stay `Unknown` and still paste.
const NON_TEXT_ROLES: &[&str] = &[
    "AXList",
    "AXOutline",
    "AXBrowser",
    "AXButton",
    "AXCheckBox",
    "AXRadioButton",
    "AXRadioGroup",
    "AXPopUpButton",
    "AXMenuButton",
    "AXDisclosureTriangle",
    "AXSlider",
    "AXIncrementor",
    "AXImage",
    "AXTabGroup",
    "AXToolbar",
    "AXMenu",
    "AXMenuBar",
    "AXMenuBarItem",
    "AXMenuItem",
    "AXLink",
    "AXColorWell",
    "AXScrollBar",
    "AXSplitter",
    "AXProgressIndicator",
    "AXLevelIndicator",
    "AXDockItem",
];

/// Decides from what Accessibility reported. `None` means no focused element was reported or
/// the query failed.
pub fn decide_focus(info: Option<&FocusedElementInfo>) -> FocusDecision {
    let Some(info) = info else {
        return FocusDecision::Unknown;
    };
    let role = info.role.as_deref().unwrap_or("");
    let subrole = info.subrole.as_deref().unwrap_or("");
    if TEXT_ROLES.contains(&role) || TEXT_SUBROLES.contains(&subrole) {
        return FocusDecision::Editable;
    }
    // A movable caret, or editable web content (contenteditable, rich editors), takes text
    // whatever its role says.
    if info.selected_range_settable || info.has_editable_ancestor {
        return FocusDecision::Editable;
    }
    if NON_TEXT_ROLES.contains(&role) {
        // Sliders, check boxes and pop-ups have a settable value too, so the role wins here.
        return FocusDecision::NotEditable;
    }
    if info.value_settable {
        return FocusDecision::Editable;
    }
    FocusDecision::Unknown
}

/// The focused element's text length (characters), or `None` when Accessibility cannot tell
/// (no element, no permission, or an app that exposes neither `AXNumberOfCharacters` nor a
/// string `AXValue`). Plan `copy-when-no-field`: read before and after typing, to see whether
/// the typed text landed.
pub fn focused_text_length() -> Option<i64> {
    platform::focused_text_length()
}

/// Whether typed text landed: `Some(false)` only when the length was readable both times, text
/// was typed, and the length did not change. `None` when it cannot be told (then OraType
/// assumes it landed, as before).
///
/// A field that still holds one or two characters after many were typed is a code editor's
/// hidden input, not the document: Monaco (VS Code, Cursor) keeps only the character before
/// the caret in it, Ace a two-character placeholder. Their length never changes, so they say
/// nothing about the document; `None` there, or every dictation into VS Code offered Copy.
pub fn typed_text_landed(
    before: Option<i64>,
    after: Option<i64>,
    typed_chars: usize,
) -> Option<bool> {
    let (before, after) = (before?, after?);
    if typed_chars == 0 {
        return None;
    }
    if after != before {
        return Some(true);
    }
    let editor_proxy = (1..=2).contains(&after) && typed_chars > after as usize;
    if editor_proxy {
        return None;
    }
    Some(false)
}

/// Plan `clipboard-safety`: what Accessibility says about the selection in the focused element.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum SelectedText {
    /// The app reported the selected text (it may be only whitespace).
    Text(String),
    /// The app reported that nothing is selected.
    Nothing,
    /// The app does not tell (no focused element, no `AXSelectedText`, an error): only ⌘C can
    /// find out.
    Unknown,
}

/// The focused element's selected text, read through Accessibility, so reading a highlight does
/// not have to go through the clipboard.
pub fn focused_selected_text() -> SelectedText {
    platform::focused_selected_text()
}

/// Plan `cursor-context`: the text just before the caret in the focused field, at most
/// `max_units` UTF-16 units of it, or `None` when there is none or it cannot be read. Never
/// reads a password field (`AXSecureTextField`). Each attribute is a message to the focused app,
/// capped by the same short timeout as the focus check.
pub fn focused_text_before_cursor(max_units: usize) -> Option<String> {
    platform::focused_text_before_cursor(max_units)
}

/// Asks Accessibility about the focused element and decides. Takes a few milliseconds (each
/// attribute is a message to the focused app, capped by a short timeout). Logs the decision
/// with the role name only.
pub fn check_focus() -> FocusDecision {
    let start = std::time::Instant::now();
    let info = platform::focused_element_info();
    let decision = decide_focus(info.as_ref());
    tracing::info!(
        "Focus check: {:?} (role={}, subrole={}) in {} ms",
        decision,
        info.as_ref()
            .and_then(|info| info.role.as_deref())
            .unwrap_or("none"),
        info.as_ref()
            .and_then(|info| info.subrole.as_deref())
            .unwrap_or("none"),
        start.elapsed().as_millis()
    );
    decision
}

#[cfg(target_os = "macos")]
pub(crate) use platform::SelectionAnchor;

#[cfg(target_os = "macos")]
mod platform {
    //! Raw calls into the macOS Accessibility API (ApplicationServices). An `AXUIElement` is
    //! a handle to a UI element in another app; reading an attribute sends that app a message.

    use super::FocusedElementInfo;
    use std::ffi::{c_char, c_void, CStr};
    use std::ptr;

    type AXUIElementRef = *const c_void;
    type CFTypeRef = *const c_void;
    type CFStringRef = *const c_void;
    type AXError = i32;
    type Boolean = u8;

    const AX_ERROR_SUCCESS: AXError = 0;
    const CF_STRING_ENCODING_UTF8: u32 = 0x0800_0100;
    /// Upper bound for one attribute read, so a hung app cannot stall the paste for long
    /// (the default is about 6 s). A healthy app answers in well under a millisecond.
    const MESSAGING_TIMEOUT_SECONDS: f32 = 0.15;

    #[link(name = "ApplicationServices", kind = "framework")]
    extern "C" {
        fn AXUIElementCreateSystemWide() -> AXUIElementRef;
        fn AXUIElementCopyAttributeValue(
            element: AXUIElementRef,
            attribute: CFStringRef,
            value: *mut CFTypeRef,
        ) -> AXError;
        fn AXUIElementIsAttributeSettable(
            element: AXUIElementRef,
            attribute: CFStringRef,
            settable: *mut Boolean,
        ) -> AXError;
        fn AXUIElementSetMessagingTimeout(element: AXUIElementRef, timeout: f32) -> AXError;
        fn AXUIElementCopyParameterizedAttributeValue(
            element: AXUIElementRef,
            parameterized_attribute: CFStringRef,
            parameter: CFTypeRef,
            result: *mut CFTypeRef,
        ) -> AXError;
        fn AXValueGetValue(value: CFTypeRef, the_type: u32, value_ptr: *mut c_void) -> Boolean;
        fn AXValueCreate(the_type: u32, value_ptr: *const c_void) -> CFTypeRef;
    }

    #[link(name = "CoreFoundation", kind = "framework")]
    extern "C" {
        fn CFStringCreateWithBytes(
            allocator: *const c_void,
            bytes: *const u8,
            length: isize,
            encoding: u32,
            is_external: Boolean,
        ) -> CFStringRef;
        fn CFStringGetCString(
            string: CFStringRef,
            buffer: *mut c_char,
            size: isize,
            encoding: u32,
        ) -> Boolean;
        fn CFGetTypeID(cf: CFTypeRef) -> usize;
        fn CFStringGetTypeID() -> usize;
        fn CFStringGetLength(string: CFStringRef) -> isize;
        fn CFStringGetMaximumSizeForEncoding(length: isize, encoding: u32) -> isize;
        fn CFNumberGetTypeID() -> usize;
        fn CFNumberGetValue(
            number: CFTypeRef,
            number_type: isize,
            value_ptr: *mut c_void,
        ) -> Boolean;
        fn CFRelease(cf: CFTypeRef);
        fn CFEqual(first: CFTypeRef, second: CFTypeRef) -> Boolean;
        fn CFStringCreateWithSubstring(
            allocator: *const c_void,
            string: CFStringRef,
            range: CFRange,
        ) -> CFStringRef;
    }

    /// Core Foundation's `CFRange`: a start and a length in UTF-16 units.
    #[repr(C)]
    #[derive(Clone, Copy, Debug)]
    struct CFRange {
        location: isize,
        length: isize,
    }

    /// `kAXValueCFRangeType`: an `AXValue` that wraps a `CFRange`.
    const AX_VALUE_CF_RANGE: u32 = 4;

    /// A Core Foundation object this code owns; released on drop.
    struct Owned(CFTypeRef);

    impl Owned {
        fn new(value: CFTypeRef) -> Option<Self> {
            (!value.is_null()).then_some(Self(value))
        }
    }

    impl Drop for Owned {
        fn drop(&mut self) {
            unsafe { CFRelease(self.0) }
        }
    }

    /// Owned AX objects remain valid across pipeline tasks. They are only compared
    /// with CFEqual and released, never modified.
    pub(crate) struct SelectionAnchor {
        element: Owned,
        range: Option<(isize, isize)>,
    }
    unsafe impl Send for SelectionAnchor {}

    impl SelectionAnchor {
        pub(crate) fn capture() -> Option<Self> {
            let system = Owned::new(unsafe { AXUIElementCreateSystemWide() })?;
            unsafe { AXUIElementSetMessagingTimeout(system.0, MESSAGING_TIMEOUT_SECONDS) };
            let element = copy_attribute(system.0, "AXFocusedUIElement").or_else(|| {
                let app = copy_attribute(system.0, "AXFocusedApplication")?;
                copy_attribute(app.0, "AXFocusedWindow")
            })?;
            unsafe { AXUIElementSetMessagingTimeout(element.0, MESSAGING_TIMEOUT_SECONDS) };
            let range = copy_attribute(element.0, "AXSelectedTextRange").and_then(|v| {
                let mut range = CFRange {
                    location: 0,
                    length: 0,
                };
                let ok = unsafe {
                    AXValueGetValue(v.0, AX_VALUE_CF_RANGE, (&mut range as *mut CFRange).cast())
                };
                (ok != 0).then_some((range.location, range.length))
            });
            Some(Self { element, range })
        }
        pub(crate) fn still_matches(&self) -> bool {
            Self::capture().is_some_and(|now| {
                self.range == now.range && unsafe { CFEqual(self.element.0, now.element.0) } != 0
            })
        }
    }

    fn cf_string(text: &str) -> Option<Owned> {
        Owned::new(unsafe {
            CFStringCreateWithBytes(
                ptr::null(),
                text.as_ptr(),
                text.len() as isize,
                CF_STRING_ENCODING_UTF8,
                0,
            )
        })
    }

    fn copy_attribute(element: AXUIElementRef, name: &str) -> Option<Owned> {
        let attribute = cf_string(name)?;
        let mut value: CFTypeRef = ptr::null();
        let error = unsafe { AXUIElementCopyAttributeValue(element, attribute.0, &mut value) };
        if error != AX_ERROR_SUCCESS {
            return None;
        }
        Owned::new(value)
    }

    fn string_attribute(element: AXUIElementRef, name: &str) -> Option<String> {
        let value = copy_attribute(element, name)?;
        if unsafe { CFGetTypeID(value.0) != CFStringGetTypeID() } {
            return None;
        }
        // Role names are short ASCII identifiers.
        let mut buffer = [0 as c_char; 128];
        let ok = unsafe {
            CFStringGetCString(
                value.0,
                buffer.as_mut_ptr(),
                buffer.len() as isize,
                CF_STRING_ENCODING_UTF8,
            )
        };
        if ok == 0 {
            return None;
        }
        let text = unsafe { CStr::from_ptr(buffer.as_ptr()) };
        Some(text.to_string_lossy().into_owned())
    }

    fn is_settable(element: AXUIElementRef, name: &str) -> bool {
        let Some(attribute) = cf_string(name) else {
            return false;
        };
        let mut settable: Boolean = 0;
        let error = unsafe { AXUIElementIsAttributeSettable(element, attribute.0, &mut settable) };
        error == AX_ERROR_SUCCESS && settable != 0
    }

    /// `kCFNumberSInt64Type`.
    const CF_NUMBER_SINT64: isize = 4;

    /// The focused element's character count: `AXNumberOfCharacters`, else the length of a
    /// string `AXValue` (in UTF-16 units; only a change matters). Never reads the text itself
    /// into OraType beyond its length.
    pub(super) fn focused_text_length() -> Option<i64> {
        let system = Owned::new(unsafe { AXUIElementCreateSystemWide() })?;
        unsafe { AXUIElementSetMessagingTimeout(system.0, MESSAGING_TIMEOUT_SECONDS) };
        let focused = copy_attribute(system.0, "AXFocusedUIElement")?;
        unsafe { AXUIElementSetMessagingTimeout(focused.0, MESSAGING_TIMEOUT_SECONDS) };
        if let Some(count) = copy_attribute(focused.0, "AXNumberOfCharacters") {
            if unsafe { CFGetTypeID(count.0) == CFNumberGetTypeID() } {
                let mut value: i64 = 0;
                let ok = unsafe {
                    CFNumberGetValue(
                        count.0,
                        CF_NUMBER_SINT64,
                        &mut value as *mut i64 as *mut c_void,
                    )
                };
                if ok != 0 {
                    return Some(value);
                }
            }
        }
        let value = copy_attribute(focused.0, "AXValue")?;
        if unsafe { CFGetTypeID(value.0) != CFStringGetTypeID() } {
            return None;
        }
        Some(unsafe { CFStringGetLength(value.0) } as i64)
    }

    /// `kAXErrorNoValue`: the attribute exists but has no value.
    const AX_ERROR_NO_VALUE: AXError = -25212;

    /// A Core Foundation string of any length as UTF-8.
    fn rust_string(value: CFTypeRef) -> Option<String> {
        if unsafe { CFGetTypeID(value) != CFStringGetTypeID() } {
            return None;
        }
        let length = unsafe { CFStringGetLength(value) };
        let capacity =
            unsafe { CFStringGetMaximumSizeForEncoding(length, CF_STRING_ENCODING_UTF8) } + 1;
        let mut buffer = vec![0 as c_char; capacity.max(1) as usize];
        let ok = unsafe {
            CFStringGetCString(
                value,
                buffer.as_mut_ptr(),
                buffer.len() as isize,
                CF_STRING_ENCODING_UTF8,
            )
        };
        (ok != 0).then(|| {
            unsafe { CStr::from_ptr(buffer.as_ptr()) }
                .to_string_lossy()
                .into_owned()
        })
    }

    /// Plan `clipboard-safety`: the focused element's `AXSelectedText`. An empty string, or an
    /// attribute with no value, means nothing is selected; any other failure means the app does
    /// not tell.
    pub(super) fn focused_selected_text() -> super::SelectedText {
        use super::SelectedText;
        let Some(system) = Owned::new(unsafe { AXUIElementCreateSystemWide() }) else {
            return SelectedText::Unknown;
        };
        unsafe { AXUIElementSetMessagingTimeout(system.0, MESSAGING_TIMEOUT_SECONDS) };
        let Some(focused) = copy_attribute(system.0, "AXFocusedUIElement") else {
            return SelectedText::Unknown;
        };
        unsafe { AXUIElementSetMessagingTimeout(focused.0, MESSAGING_TIMEOUT_SECONDS) };
        let Some(attribute) = cf_string("AXSelectedText") else {
            return SelectedText::Unknown;
        };
        let mut value: CFTypeRef = ptr::null();
        let error = unsafe { AXUIElementCopyAttributeValue(focused.0, attribute.0, &mut value) };
        if error == AX_ERROR_NO_VALUE {
            return SelectedText::Nothing;
        }
        if error != AX_ERROR_SUCCESS {
            return SelectedText::Unknown;
        }
        let Some(value) = Owned::new(value) else {
            return SelectedText::Nothing;
        };
        match rust_string(value.0) {
            Some(text) if text.is_empty() => SelectedText::Nothing,
            Some(text) => SelectedText::Text(text),
            None => SelectedText::Unknown,
        }
    }

    /// Plan `cursor-context`: the caret from `AXSelectedTextRange`, then the text before it,
    /// through `AXStringForRange` (only that part crosses to OraType), or, for an app without
    /// it, a substring of `AXValue`. A selection counts from its start.
    pub(super) fn focused_text_before_cursor(max_units: usize) -> Option<String> {
        let system = Owned::new(unsafe { AXUIElementCreateSystemWide() })?;
        unsafe { AXUIElementSetMessagingTimeout(system.0, MESSAGING_TIMEOUT_SECONDS) };
        let focused = copy_attribute(system.0, "AXFocusedUIElement")?;
        unsafe { AXUIElementSetMessagingTimeout(focused.0, MESSAGING_TIMEOUT_SECONDS) };
        let role = string_attribute(focused.0, "AXRole");
        let subrole = string_attribute(focused.0, "AXSubrole");
        if [role.as_deref(), subrole.as_deref()].contains(&Some("AXSecureTextField")) {
            return None;
        }
        let caret = copy_attribute(focused.0, "AXSelectedTextRange")?;
        let mut selection = CFRange {
            location: 0,
            length: 0,
        };
        let ok = unsafe {
            AXValueGetValue(
                caret.0,
                AX_VALUE_CF_RANGE,
                &mut selection as *mut CFRange as *mut c_void,
            )
        };
        if ok == 0 || selection.location <= 0 {
            return None;
        }
        let start = (selection.location - max_units as isize).max(0);
        let range = CFRange {
            location: start,
            length: selection.location - start,
        };
        if let Some(text) = string_for_range(focused.0, range) {
            return Some(text);
        }
        let value = copy_attribute(focused.0, "AXValue")?;
        if unsafe { CFGetTypeID(value.0) != CFStringGetTypeID() }
            || unsafe { CFStringGetLength(value.0) } < selection.location
        {
            return None;
        }
        let part = Owned::new(unsafe { CFStringCreateWithSubstring(ptr::null(), value.0, range) })?;
        rust_string(part.0)
    }

    /// The parameterized attribute `AXStringForRange`, or `None` when the app has none.
    fn string_for_range(element: AXUIElementRef, range: CFRange) -> Option<String> {
        let attribute = cf_string("AXStringForRange")?;
        let parameter = Owned::new(unsafe {
            AXValueCreate(AX_VALUE_CF_RANGE, &range as *const CFRange as *const c_void)
        })?;
        let mut value: CFTypeRef = ptr::null();
        let error = unsafe {
            AXUIElementCopyParameterizedAttributeValue(
                element,
                attribute.0,
                parameter.0,
                &mut value,
            )
        };
        if error != AX_ERROR_SUCCESS {
            return None;
        }
        let value = Owned::new(value)?;
        rust_string(value.0)
    }

    /// Reads the focused element's role and flags, or `None` when no element is focused or
    /// Accessibility is not available (for example without the permission).
    pub(super) fn focused_element_info() -> Option<FocusedElementInfo> {
        let system = Owned::new(unsafe { AXUIElementCreateSystemWide() })?;
        unsafe { AXUIElementSetMessagingTimeout(system.0, MESSAGING_TIMEOUT_SECONDS) };
        let focused = copy_attribute(system.0, "AXFocusedUIElement")?;
        unsafe { AXUIElementSetMessagingTimeout(focused.0, MESSAGING_TIMEOUT_SECONDS) };

        let mut info = FocusedElementInfo {
            role: string_attribute(focused.0, "AXRole"),
            subrole: string_attribute(focused.0, "AXSubrole"),
            ..FocusedElementInfo::default()
        };
        // A text role decides on its own; skip the extra messages.
        if super::decide_focus(Some(&info)) == super::FocusDecision::Editable {
            return Some(info);
        }
        info.selected_range_settable = is_settable(focused.0, "AXSelectedTextRange");
        info.value_settable = is_settable(focused.0, "AXValue");
        info.has_editable_ancestor = copy_attribute(focused.0, "AXEditableAncestor").is_some();
        Some(info)
    }
}

#[cfg(not(target_os = "macos"))]
mod platform {
    use super::FocusedElementInfo;

    // TODO(windows): query focused UI element role/editable state via COM `IUIAutomation::GetFocusedElement` (`UIA_ValuePatternId` / `UIA_IsReadOnlyPropertyId`).
    pub(super) fn focused_element_info() -> Option<FocusedElementInfo> {
        None
    }

    // TODO(windows): read total character count via `IUIAutomationTextPattern` / `ValuePattern` on Windows for `typed_text_landed` verification.
    pub(super) fn focused_text_length() -> Option<i64> {
        None
    }

    pub(super) fn focused_selected_text() -> super::SelectedText {
        #[cfg(target_os = "windows")]
        if crate::output::windows_focus::focused_edit_has_caret() {
            return super::SelectedText::Nothing;
        }
        super::SelectedText::Unknown
    }

    // TODO(windows): extract text before the caret via `IUIAutomationTextPattern2::GetCaretRange` on Windows.
    pub(super) fn focused_text_before_cursor(_max_units: usize) -> Option<String> {
        None
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn role(role: &str) -> FocusedElementInfo {
        FocusedElementInfo {
            role: Some(role.to_string()),
            ..FocusedElementInfo::default()
        }
    }

    #[test]
    fn typed_text_landed_only_when_the_length_is_known_and_changed() {
        assert_eq!(typed_text_landed(Some(10), Some(33), 23), Some(true));
        assert_eq!(
            typed_text_landed(Some(10), Some(10), 23),
            Some(false),
            "nothing arrived"
        );
        assert_eq!(
            typed_text_landed(Some(0), Some(0), 23),
            Some(false),
            "an empty field stayed empty"
        );
        assert_eq!(
            typed_text_landed(Some(1), Some(1), 23),
            None,
            "an editor's hidden input keeps the character before the caret"
        );
        assert_eq!(
            typed_text_landed(Some(2), Some(2), 23),
            None,
            "a two-character placeholder input"
        );
        assert_eq!(
            typed_text_landed(Some(2), Some(2), 2),
            Some(false),
            "two characters typed into a two-character field that did not change"
        );
        assert_eq!(
            typed_text_landed(None, Some(10), 23),
            None,
            "unreadable before"
        );
        assert_eq!(
            typed_text_landed(Some(10), None, 23),
            None,
            "unreadable after"
        );
        assert_eq!(
            typed_text_landed(Some(10), Some(10), 0),
            None,
            "nothing was typed"
        );
    }

    #[test]
    fn no_focused_element_or_error_is_unknown() {
        assert_eq!(decide_focus(None), FocusDecision::Unknown);
        assert_eq!(
            decide_focus(Some(&FocusedElementInfo::default())),
            FocusDecision::Unknown
        );
    }

    #[test]
    fn text_roles_are_editable() {
        for name in ["AXTextField", "AXTextArea", "AXComboBox", "AXSearchField"] {
            assert_eq!(
                decide_focus(Some(&role(name))),
                FocusDecision::Editable,
                "{name}"
            );
        }
        let secure = FocusedElementInfo {
            role: Some("AXGroup".to_string()),
            subrole: Some("AXSecureTextField".to_string()),
            ..FocusedElementInfo::default()
        };
        assert_eq!(decide_focus(Some(&secure)), FocusDecision::Editable);
    }

    #[test]
    fn clear_non_text_roles_are_not_editable() {
        for name in ["AXList", "AXOutline", "AXBrowser", "AXButton", "AXImage"] {
            assert_eq!(
                decide_focus(Some(&role(name))),
                FocusDecision::NotEditable,
                "{name}"
            );
        }
    }

    #[test]
    fn a_settable_value_does_not_make_a_slider_editable() {
        let slider = FocusedElementInfo {
            value_settable: true,
            ..role("AXSlider")
        };
        assert_eq!(decide_focus(Some(&slider)), FocusDecision::NotEditable);
    }

    #[test]
    fn a_movable_caret_or_editable_web_content_is_editable_whatever_the_role() {
        let caret = FocusedElementInfo {
            selected_range_settable: true,
            ..role("AXList")
        };
        assert_eq!(decide_focus(Some(&caret)), FocusDecision::Editable);
        let web = FocusedElementInfo {
            has_editable_ancestor: true,
            ..role("AXWebArea")
        };
        assert_eq!(decide_focus(Some(&web)), FocusDecision::Editable);
    }

    #[test]
    fn ambiguous_containers_stay_unknown_so_they_still_paste() {
        for name in [
            "AXGroup",
            "AXScrollArea",
            "AXWindow",
            "AXApplication",
            "AXWebArea",
            "AXTable",
            "AXLayoutArea",
            "AXUnknown",
        ] {
            assert_eq!(
                decide_focus(Some(&role(name))),
                FocusDecision::Unknown,
                "{name}"
            );
        }
    }

    #[test]
    fn an_unknown_role_with_a_settable_value_is_editable() {
        let custom = FocusedElementInfo {
            value_settable: true,
            ..role("AXGroup")
        };
        assert_eq!(decide_focus(Some(&custom)), FocusDecision::Editable);
    }
}
