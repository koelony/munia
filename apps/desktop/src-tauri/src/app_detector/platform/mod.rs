use std::sync::Arc;

use super::types::ContextSignals;
use super::types::TargetAppGuard;
use super::types::{BrowserAccessStatus, BrowserTarget};

#[cfg(target_os = "linux")]
mod linux;
#[cfg(target_os = "macos")]
mod macos;
#[cfg(target_os = "macos")]
pub(crate) use macos::automation_permission_status;
#[cfg(target_os = "windows")]
mod windows;

pub(crate) trait ContextSignalSource: Send + Sync + 'static {
    fn collect(&self) -> Option<ContextSignals>;

    /// Process ID and bundle ID of the frontmost app: all that a [`TargetAppGuard`] compares.
    /// Paste asks this before every insert, so a platform should answer it cheaply; the default
    /// collects everything.
    fn front_app_guard(&self) -> Option<TargetAppGuard> {
        self.collect().map(|signals| TargetAppGuard::from(&signals))
    }
}

pub(crate) fn default_source() -> Arc<dyn ContextSignalSource> {
    #[cfg(target_os = "macos")]
    {
        Arc::new(macos::MacOsContextSource)
    }
    #[cfg(target_os = "windows")]
    {
        Arc::new(windows::WindowsContextSource)
    }
    #[cfg(target_os = "linux")]
    {
        Arc::new(linux::LinuxContextSource)
    }
    #[cfg(not(any(target_os = "macos", target_os = "windows", target_os = "linux")))]
    {
        Arc::new(UnsupportedContextSource)
    }
}

pub(crate) fn restore_target_application(target: &TargetAppGuard) -> bool {
    #[cfg(target_os = "macos")]
    {
        macos::restore_target_application(target)
    }
    #[cfg(target_os = "windows")]
    {
        windows::restore_target_application(target)
    }
    #[cfg(target_os = "linux")]
    {
        linux::restore_target_application(target)
    }
    #[cfg(not(any(target_os = "macos", target_os = "windows", target_os = "linux")))]
    {
        let _ = target;
        false
    }
}

/// Whether the app or window the recording started in is closed, so nothing can be put there.
pub(crate) fn target_is_closed(target: &TargetAppGuard) -> bool {
    #[cfg(target_os = "macos")]
    {
        macos::target_is_closed(target)
    }
    #[cfg(target_os = "windows")]
    {
        windows::target_is_closed(target)
    }
    #[cfg(not(any(target_os = "macos", target_os = "windows")))]
    {
        let _ = target;
        false
    }
}

pub(crate) fn request_browser_access(target: BrowserTarget) -> BrowserAccessStatus {
    #[cfg(target_os = "macos")]
    {
        macos::request_browser_access(target)
    }
    #[cfg(not(target_os = "macos"))]
    {
        let _ = target;
        BrowserAccessStatus::NotApplicable
    }
}

#[cfg(not(any(target_os = "macos", target_os = "windows", target_os = "linux")))]
struct UnsupportedContextSource;

#[cfg(not(any(target_os = "macos", target_os = "windows", target_os = "linux")))]
impl ContextSignalSource for UnsupportedContextSource {
    fn collect(&self) -> Option<ContextSignals> {
        None
    }
}
