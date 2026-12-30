//! Permission checks for the onboarding welcome screen: Microphone and Automation.
//! (Accessibility has its own commands in `misc.rs`.)
//!
//! How macOS privacy permissions ("TCC") work, in short:
//! - macOS keeps one answer per app and per permission. The first time an app uses a protected
//!   resource, macOS shows a system prompt; the answer is stored and the prompt never comes back.
//!   After a "Don't Allow" the user must flip the switch in System Settings → Privacy & Security.
//! - Until the user answers, the status is "not determined".
//! - The prompt text comes from `Info.plist` (`NSMicrophoneUsageDescription`,
//!   `NSAppleEventsUsageDescription`). Without that key macOS denies silently.
//! - The grant belongs to the app's code signature. An ad-hoc signed dev build gets a new
//!   signature on every build, so a new build may be asked again (see CLAUDE.md).

use serde::Serialize;

/// Status of one permission, as the onboarding rows show it.
#[derive(Debug, Clone, Copy, Serialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum PermissionStatus {
    Granted,
    Denied,
    /// The user has not answered yet (or macOS cannot tell right now).
    NotDetermined,
}

/// Maps `AVAuthorizationStatus` (an Objective-C `NSInteger`) to our status.
/// 0 = not determined, 1 = restricted (parental controls / MDM), 2 = denied, 3 = authorized.
#[cfg(any(target_os = "macos", test))]
fn microphone_status_from_av(value: isize) -> PermissionStatus {
    match value {
        3 => PermissionStatus::Granted,
        1 | 2 => PermissionStatus::Denied,
        _ => PermissionStatus::NotDetermined,
    }
}

/// Maps an Apple Event permission result (`OSStatus`) to our status.
/// 0 = allowed, -1743 (`errAEEventNotPermitted`) = the user said no,
/// -1744 (`errAEEventWouldRequireUserConsent`) = not asked yet, -600 = System Events not running.
#[cfg(any(target_os = "macos", test))]
fn automation_status_from_os_status(value: i32) -> PermissionStatus {
    match value {
        0 => PermissionStatus::Granted,
        -1743 => PermissionStatus::Denied,
        _ => PermissionStatus::NotDetermined,
    }
}

/// Maps the result of the probe AppleScript. `osascript` prints the Apple Event error number
/// in its error text, for example `execution error: Not authorized to send Apple events to
/// System Events. (-1743)`.
#[cfg(any(target_os = "macos", test))]
fn automation_status_from_osascript(success: bool, stderr: &str) -> PermissionStatus {
    if success {
        PermissionStatus::Granted
    } else if stderr.contains("-1743") {
        PermissionStatus::Denied
    } else {
        PermissionStatus::NotDetermined
    }
}

#[cfg(target_os = "macos")]
mod mac {
    use super::PermissionStatus;
    use block2::RcBlock;
    use objc2::msg_send;
    use objc2::runtime::{AnyClass, AnyObject, Bool};
    use std::sync::atomic::{AtomicU8, Ordering};
    use std::sync::Mutex;

    // AVFoundation is Apple's audio/video framework. `AVCaptureDevice` is its class for
    // cameras and microphones, and it owns the Microphone permission API. We call it through
    // the Objective-C runtime (`objc2`), so no extra bindings crate is needed.
    #[link(name = "AVFoundation", kind = "framework")]
    extern "C" {
        /// The `NSString` constant that means "audio" (the microphone) to AVFoundation.
        static AVMediaTypeAudio: *const AnyObject;
    }

    fn capture_device_class() -> Option<&'static AnyClass> {
        AnyClass::get(c"AVCaptureDevice")
    }

    /// `[AVCaptureDevice authorizationStatusForMediaType:AVMediaTypeAudio]`. Never shows a prompt.
    pub fn microphone_status() -> PermissionStatus {
        let Some(class) = capture_device_class() else {
            return PermissionStatus::NotDetermined;
        };
        // SAFETY: the class method exists on every supported macOS and takes an NSString.
        let value: isize =
            unsafe { msg_send![class, authorizationStatusForMediaType: AVMediaTypeAudio] };
        super::microphone_status_from_av(value)
    }

    /// `[AVCaptureDevice requestAccessForMediaType:completionHandler:]`. Shows the system prompt
    /// only while the status is "not determined"; otherwise macOS calls the handler at once with
    /// the stored answer. The handler runs on a background thread, so we hand the answer back
    /// through a one-shot channel.
    pub async fn request_microphone() -> PermissionStatus {
        let Some(class) = capture_device_class() else {
            return PermissionStatus::NotDetermined;
        };
        let (sender, receiver) = tokio::sync::oneshot::channel::<bool>();
        {
            // The block is not `Send`, so it lives in this scope and is dropped before the
            // `.await` below (AVFoundation keeps its own copy).
            let sender = Mutex::new(Some(sender));
            let handler = RcBlock::new(move |granted: Bool| {
                if let Some(sender) = sender.lock().unwrap_or_else(|e| e.into_inner()).take() {
                    let _ = sender.send(granted.as_bool());
                }
            });
            // SAFETY: AVFoundation copies the block and calls it exactly once.
            let _: () = unsafe {
                msg_send![
                    class,
                    requestAccessForMediaType: AVMediaTypeAudio,
                    completionHandler: &*handler
                ]
            };
        }
        match receiver.await {
            Ok(true) => PermissionStatus::Granted,
            Ok(false) => microphone_status(),
            Err(_) => microphone_status(),
        }
    }

    const SYSTEM_EVENTS_BUNDLE_ID: &str = "com.apple.systemevents";

    // Last answer seen from the probe script, used when macOS cannot answer on its own
    // (System Events not running). 0 = none, 1 = granted, 2 = denied.
    static LAST_AUTOMATION_ANSWER: AtomicU8 = AtomicU8::new(0);

    fn remember(status: PermissionStatus) {
        let value = match status {
            PermissionStatus::Granted => 1,
            PermissionStatus::Denied => 2,
            PermissionStatus::NotDetermined => return,
        };
        LAST_AUTOMATION_ANSWER.store(value, Ordering::Relaxed);
    }

    /// Automation = permission to send Apple Events (AppleScript) to another app. Munia
    /// sends them to "System Events" to press ⌘V and to read the frontmost app. This check
    /// never shows a prompt.
    pub fn automation_status() -> PermissionStatus {
        let raw = crate::app_detector::platform::automation_permission_status(
            SYSTEM_EVENTS_BUNDLE_ID,
            false,
        );
        let status = super::automation_status_from_os_status(raw);
        if status == PermissionStatus::NotDetermined && raw != -1744 {
            // -600: System Events is not running, so macOS cannot say. Use our last answer.
            return match LAST_AUTOMATION_ANSWER.load(Ordering::Relaxed) {
                1 => PermissionStatus::Granted,
                2 => PermissionStatus::Denied,
                _ => PermissionStatus::NotDetermined,
            };
        }
        remember(status);
        status
    }

    /// Runs a harmless AppleScript against System Events. The first time, macOS shows
    /// "Munia wants to control System Events" and `osascript` waits for the answer.
    pub fn request_automation() -> PermissionStatus {
        let output = std::process::Command::new("/usr/bin/osascript")
            .args([
                "-e",
                r#"tell application "System Events" to get name of first process"#,
            ])
            .output();
        let status = match output {
            Ok(output) => super::automation_status_from_osascript(
                output.status.success(),
                &String::from_utf8_lossy(&output.stderr),
            ),
            Err(error) => {
                tracing::warn!("Failed to run osascript for the Automation prompt: {error}");
                PermissionStatus::NotDetermined
            }
        };
        remember(status);
        status
    }
}

#[cfg(any(target_os = "windows", test))]
fn microphone_status_from_consent_values(
    machine: Option<&str>,
    user: Option<&str>,
    desktop: Option<&str>,
    application: Option<&str>,
    application_used_microphone: bool,
) -> PermissionStatus {
    let matches = |value: Option<&str>, expected: &str| {
        value.is_some_and(|value| value.eq_ignore_ascii_case(expected))
    };
    if [machine, user, desktop, application]
        .iter()
        .any(|value| matches(*value, "Deny"))
    {
        PermissionStatus::Denied
    } else if matches(desktop, "Allow")
        && (matches(application, "Allow") || application_used_microphone)
    {
        PermissionStatus::Granted
    } else {
        PermissionStatus::NotDetermined
    }
}

#[cfg(target_os = "windows")]
mod win {
    use super::PermissionStatus;
    use std::ffi::OsStr;
    use std::os::windows::ffi::OsStrExt;
    use std::ptr;
    use std::sync::Mutex;
    use windows_sys::Win32::Foundation::ERROR_SUCCESS;
    use windows_sys::Win32::System::Registry::{
        RegGetValueW, HKEY_CURRENT_USER, HKEY_LOCAL_MACHINE, RRF_RT_REG_QWORD,
    };
    use windows_sys::Win32::UI::Shell::ShellExecuteW;
    use windows_sys::Win32::UI::WindowsAndMessaging::SW_SHOWNORMAL;

    const CONSENT_KEY: &str = r"SOFTWARE\Microsoft\Windows\CurrentVersion\CapabilityAccessManager\ConsentStore\microphone";
    const NONPACKAGED_KEY: &str = r"SOFTWARE\Microsoft\Windows\CurrentVersion\CapabilityAccessManager\ConsentStore\microphone\NonPackaged";

    // Shared by the level meter and every recording mode. CPAL queues WASAPI Start,
    // so its asynchronous privacy error must take precedence over a successful enqueue.
    pub(crate) struct MicrophoneAccess(Mutex<PermissionStatus>);
    pub(crate) static MICROPHONE_ACCESS: MicrophoneAccess = MicrophoneAccess::new();

    impl MicrophoneAccess {
        pub(crate) const fn new() -> Self {
            Self(Mutex::new(PermissionStatus::NotDetermined))
        }

        pub(crate) fn start_stream(
            &self,
            play: impl FnOnce() -> Result<(), cpal::PlayStreamError>,
        ) -> Result<(), cpal::PlayStreamError> {
            let mut observed = self.0.lock().unwrap_or_else(|e| e.into_inner());
            play()?;
            *observed = PermissionStatus::Granted;
            Ok(())
        }

        pub(crate) fn note_error(&self, message: &str) {
            // CPAL 0.15 formats WASAPI failures with either windows::Error or
            // io::Error. Both preserve the code even when the message is localized.
            let message = message.to_ascii_lowercase();
            let denied = [
                "0x80070005", // E_ACCESSDENIED
                "(os error -2147024891)",
                "(os error 5)",
                "0x800704ec", // HRESULT_FROM_WIN32(ERROR_ACCESS_DISABLED_BY_POLICY)
                "(os error -2147023636)",
                "(os error 1260)",
            ]
            .iter()
            .any(|code| message.contains(code));
            if denied {
                *self.0.lock().unwrap_or_else(|e| e.into_inner()) = PermissionStatus::Denied;
            }
        }

        pub(crate) fn status(&self, consent: PermissionStatus) -> PermissionStatus {
            let mut observed = self.0.lock().unwrap_or_else(|e| e.into_inner());
            if consent == PermissionStatus::Denied {
                // A live policy block supersedes older access. Re-read it on each poll so
                // changing Windows Settings can unblock Welcome in the same session.
                *observed = PermissionStatus::NotDetermined;
                PermissionStatus::Denied
            } else if *observed == PermissionStatus::NotDetermined {
                consent
            } else {
                *observed
            }
        }

        fn retry_if_denied(&self) {
            let mut observed = self.0.lock().unwrap_or_else(|e| e.into_inner());
            if *observed == PermissionStatus::Denied {
                *observed = PermissionStatus::NotDetermined;
            }
        }
    }

    pub(super) fn microphone_status() -> PermissionStatus {
        let machine = crate::platform::read_reg_sz(HKEY_LOCAL_MACHINE, CONSENT_KEY, "Value");
        let user = crate::platform::read_reg_sz(HKEY_CURRENT_USER, CONSENT_KEY, "Value");
        let desktop = crate::platform::read_reg_sz(HKEY_CURRENT_USER, NONPACKAGED_KEY, "Value");
        // Windows tracks classic desktop access by executable path in ConsentStore.
        // Global Allow values alone don't show that this copy of Munia has accessed the mic.
        let app_key = std::env::current_exe().ok().and_then(|exe| {
            let exe = exe.to_str()?.trim_start_matches(r"\\?\");
            Some(format!(r"{NONPACKAGED_KEY}\{}", exe.replace('\\', "#")))
        });
        let application = app_key
            .as_deref()
            .and_then(|key| crate::platform::read_reg_sz(HKEY_CURRENT_USER, key, "Value"));
        let consent = super::microphone_status_from_consent_values(
            machine.as_deref(),
            user.as_deref(),
            desktop.as_deref(),
            application.as_deref(),
            app_key.as_deref().is_some_and(has_microphone_activity),
        );
        MICROPHONE_ACCESS.status(consent)
    }

    fn has_microphone_activity(key: &str) -> bool {
        let key: Vec<u16> = key.encode_utf16().chain(std::iter::once(0)).collect();
        let mut started = 0_u64;
        let mut size = std::mem::size_of_val(&started) as u32;
        let result = unsafe {
            RegGetValueW(
                HKEY_CURRENT_USER,
                key.as_ptr(),
                windows_sys::w!("LastUsedTimeStart"),
                RRF_RT_REG_QWORD,
                ptr::null_mut(),
                (&mut started as *mut u64).cast(),
                &mut size,
            )
        };
        result == ERROR_SUCCESS && started != 0
    }

    pub(super) fn open_privacy_settings(pane: &str) -> Result<(), String> {
        // TODO(windows): Windows has no global Accessibility/Automation permission pane; only microphone maps to Settings (elevated targets are constrained by UIPI).
        if pane != "microphone" {
            return Ok(());
        }
        let uri: Vec<u16> = OsStr::new("ms-settings:privacy-microphone")
            .encode_wide()
            .chain(std::iter::once(0))
            .collect();
        let op: Vec<u16> = OsStr::new("open")
            .encode_wide()
            .chain(std::iter::once(0))
            .collect();
        let rc = unsafe {
            ShellExecuteW(
                ptr::null_mut(),
                op.as_ptr(),
                uri.as_ptr(),
                ptr::null(),
                ptr::null(),
                SW_SHOWNORMAL,
            )
        };
        if (rc as isize) > 32 {
            // Allow a new attempt after visiting Settings even if WASAPI denied access
            // without publishing a corresponding consent entry.
            MICROPHONE_ACCESS.retry_if_denied();
            Ok(())
        } else {
            Err(format!(
                "Failed to open Windows microphone privacy settings (ShellExecuteW={})",
                rc as isize
            ))
        }
    }

    #[cfg(test)]
    mod tests {
        use super::*;
        use PermissionStatus::{Denied, Granted, NotDetermined};

        #[test]
        fn level_meter_and_recording_report_stream_access() {
            let access = MicrophoneAccess(Mutex::new(NotDetermined));
            assert_eq!(access.status(NotDetermined), NotDetermined);
            assert!(access
                .start_stream(|| Err(cpal::PlayStreamError::DeviceNotAvailable))
                .is_err());
            access.note_error("device unavailable");
            assert_eq!(access.status(NotDetermined), NotDetermined);
            access.start_stream(|| Ok(())).unwrap();
            assert_eq!(access.status(NotDetermined), Granted);
            for error in [
                "Zugriff verweigert (0x80070005)".to_string(),
                std::io::Error::from_raw_os_error(0x80070005_u32 as i32).to_string(),
                "Blocked by policy (0x800704EC)".to_string(),
            ] {
                access.note_error(&error);
                assert_eq!(access.status(Granted), Denied);
                access.retry_if_denied();
                assert_eq!(access.status(NotDetermined), NotDetermined);
            }
            access.start_stream(|| Ok(())).unwrap();
            assert_eq!(access.status(Denied), Denied);
            assert_eq!(access.status(NotDetermined), NotDetermined);
        }
    }
}

#[cfg(target_os = "windows")]
pub(crate) use win::{MicrophoneAccess, MICROPHONE_ACCESS};

/// Current Microphone permission, without prompting.
#[tauri::command]
pub fn get_microphone_permission() -> PermissionStatus {
    #[cfg(target_os = "macos")]
    {
        mac::microphone_status()
    }
    #[cfg(target_os = "windows")]
    {
        win::microphone_status()
    }
    #[cfg(all(not(target_os = "macos"), not(target_os = "windows")))]
    {
        PermissionStatus::Granted
    }
}

/// Ask for the Microphone permission (shows the macOS prompt the first time) and return
/// the answer.
#[tauri::command]
pub async fn request_microphone_permission() -> PermissionStatus {
    #[cfg(target_os = "macos")]
    {
        mac::request_microphone().await
    }
    #[cfg(target_os = "windows")]
    {
        win::microphone_status()
    }
    #[cfg(all(not(target_os = "macos"), not(target_os = "windows")))]
    {
        PermissionStatus::Granted
    }
}

/// Current Automation (Apple Events to System Events) permission, without prompting.
#[tauri::command]
pub async fn get_automation_permission() -> PermissionStatus {
    #[cfg(target_os = "macos")]
    {
        tauri::async_runtime::spawn_blocking(mac::automation_status)
            .await
            .unwrap_or(PermissionStatus::NotDetermined)
    }
    #[cfg(not(target_os = "macos"))]
    {
        // Windows and Linux do not require macOS-style Automation approval for normal windows.
        PermissionStatus::Granted
    }
}

/// Ask for the Automation permission (shows the macOS prompt the first time) and return the
/// answer. Runs on a blocking thread because `osascript` waits while the prompt is open.
#[tauri::command]
pub async fn request_automation_permission() -> PermissionStatus {
    #[cfg(target_os = "macos")]
    {
        tauri::async_runtime::spawn_blocking(mac::request_automation)
            .await
            .unwrap_or(PermissionStatus::NotDetermined)
    }
    #[cfg(not(target_os = "macos"))]
    {
        PermissionStatus::Granted
    }
}

/// The System Settings → Privacy & Security page for `pane`, as an
/// `x-apple.systempreferences:` URL. Only explicit permission panes are allowed.
fn privacy_settings_url(pane: &str) -> Option<&'static str> {
    match pane {
        "screenRecording" => {
            Some("x-apple.systempreferences:com.apple.preference.security?Privacy_ScreenCapture")
        }
        "microphone" => {
            Some("x-apple.systempreferences:com.apple.preference.security?Privacy_Microphone")
        }
        "accessibility" => {
            Some("x-apple.systempreferences:com.apple.preference.security?Privacy_Accessibility")
        }
        "automation" => {
            Some("x-apple.systempreferences:com.apple.preference.security?Privacy_Automation")
        }
        _ => None,
    }
}

/// Open System Settings on a privacy page. Needed after the user once chose "Don't Allow":
/// macOS never shows that prompt again, so the switch must be turned on by hand.
#[tauri::command]
pub fn open_privacy_settings(pane: String) -> Result<(), String> {
    let url = privacy_settings_url(&pane).ok_or_else(|| format!("Unknown privacy pane: {pane}"))?;
    #[cfg(target_os = "macos")]
    {
        let status = std::process::Command::new("/usr/bin/open")
            .arg(url)
            .status()
            .map_err(|error| error.to_string())?;
        if status.success() {
            Ok(())
        } else {
            Err(format!("open exited with {status}"))
        }
    }
    #[cfg(target_os = "windows")]
    {
        let _ = url;
        win::open_privacy_settings(&pane)
    }
    #[cfg(all(not(target_os = "macos"), not(target_os = "windows")))]
    {
        let _ = url;
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn privacy_settings_url_only_knows_onboarding_panes() {
        assert!(privacy_settings_url("microphone").is_some_and(|u| u.ends_with("Microphone")));
        assert!(privacy_settings_url("automation").is_some_and(|u| u.ends_with("Automation")));
        assert!(privacy_settings_url("accessibility")
            .is_some_and(|u| u.ends_with("Privacy_Accessibility")));
        assert!(privacy_settings_url("screenRecording")
            .unwrap()
            .ends_with("Privacy_ScreenCapture"));
        assert_eq!(privacy_settings_url("camera"), None);
    }

    #[test]
    fn microphone_status_maps_av_authorization_values() {
        assert_eq!(
            microphone_status_from_av(0),
            PermissionStatus::NotDetermined
        );
        assert_eq!(microphone_status_from_av(1), PermissionStatus::Denied);
        assert_eq!(microphone_status_from_av(2), PermissionStatus::Denied);
        assert_eq!(microphone_status_from_av(3), PermissionStatus::Granted);
    }

    #[test]
    fn automation_status_maps_apple_event_results() {
        assert_eq!(
            automation_status_from_os_status(0),
            PermissionStatus::Granted
        );
        assert_eq!(
            automation_status_from_os_status(-1743),
            PermissionStatus::Denied
        );
        assert_eq!(
            automation_status_from_os_status(-1744),
            PermissionStatus::NotDetermined
        );
        assert_eq!(
            automation_status_from_os_status(-600),
            PermissionStatus::NotDetermined
        );
    }

    #[test]
    fn automation_probe_maps_denied_error_and_success() {
        assert_eq!(
            automation_status_from_osascript(true, ""),
            PermissionStatus::Granted
        );
        assert_eq!(
            automation_status_from_osascript(
                false,
                "execution error: Not authorized to send Apple events to System Events. (-1743)"
            ),
            PermissionStatus::Denied
        );
        assert_eq!(
            automation_status_from_osascript(false, "execution error: something else (-1728)"),
            PermissionStatus::NotDetermined
        );
    }

    #[test]
    fn permission_status_serializes_snake_case() {
        assert_eq!(
            serde_json::to_string(&PermissionStatus::NotDetermined).unwrap(),
            "\"not_determined\""
        );
    }

    #[test]
    fn windows_consent_store_requires_evidence_for_this_desktop_app() {
        let allow = Some("Allow");
        let deny = Some("deny");
        for (machine, user, desktop, app, used, expected) in [
            (
                None,
                None,
                None,
                None,
                false,
                PermissionStatus::NotDetermined,
            ),
            (
                allow,
                allow,
                allow,
                None,
                false,
                PermissionStatus::NotDetermined,
            ),
            (
                allow,
                allow,
                None,
                allow,
                true,
                PermissionStatus::NotDetermined,
            ),
            (allow, allow, allow, allow, false, PermissionStatus::Granted),
            (None, None, allow, None, true, PermissionStatus::Granted),
            (deny, allow, allow, None, true, PermissionStatus::Denied),
            (allow, deny, allow, None, true, PermissionStatus::Denied),
            (allow, allow, deny, allow, true, PermissionStatus::Denied),
            (allow, allow, allow, deny, true, PermissionStatus::Denied),
        ] {
            assert_eq!(
                microphone_status_from_consent_values(machine, user, desktop, app, used),
                expected
            );
        }
    }
}
