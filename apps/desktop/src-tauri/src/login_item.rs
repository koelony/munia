//! The name and state of Munia's start-at-login entry.

#[cfg(any(target_os = "windows", test))]
use std::path::Path;

use crate::data_location;

/// The entry's name. A portable copy has its own, so it and an installed copy can each start at
/// login without changing the other's setting.
pub fn name() -> String {
    if data_location::is_portable() {
        format!("{} (portable)", crate::APP_NAME)
    } else {
        crate::APP_NAME.to_string()
    }
}

/// What a portable copy finds, or has to do, about its entry when it starts.
#[cfg(any(target_os = "windows", test))]
#[derive(Debug, PartialEq, Eq)]
pub enum Startup {
    /// Write the entry: it has the name used before, or an address this folder has left.
    Register,
    Registered,
    NotRegistered,
}

/// Decides from the setting (`wanted`) and the entries on this device. `had_old_entry` says an
/// entry under the installed app's name starts this copy. A device without an entry stays
/// without one, even when the setting came along with the folder.
#[cfg(any(target_os = "windows", test))]
pub fn at_startup(
    wanted: bool,
    had_old_entry: bool,
    own_entry: Option<&str>,
    exe: &Path,
    exists: impl Fn(&Path) -> bool,
) -> Startup {
    match own_entry {
        Some(command) if starts(command, exe) => Startup::Registered,
        // Another portable copy that is still there keeps its entry.
        Some(command) if exists(Path::new(command.trim())) => Startup::NotRegistered,
        Some(_) if wanted => Startup::Register,
        None if wanted && had_old_entry => Startup::Register,
        _ => Startup::NotRegistered,
    }
}

/// Whether a start-at-login command, which is a plain path, starts `exe`.
#[cfg(any(target_os = "windows", test))]
pub fn starts(command: &str, exe: &Path) -> bool {
    command.trim().to_lowercase() == exe.to_string_lossy().to_lowercase()
}

/// Where Windows keeps the current user's start-at-login entries.
#[cfg(target_os = "windows")]
pub const RUN_KEY: &str = r"Software\Microsoft\Windows\CurrentVersion\Run";

/// Removes the entry called `name`.
#[cfg(target_os = "windows")]
pub fn remove(name: &str) -> std::io::Result<()> {
    use windows::core::HSTRING;
    use windows_sys::Win32::System::Registry::{RegDeleteKeyValueW, HKEY_CURRENT_USER};

    let key = HSTRING::from(RUN_KEY);
    let name = HSTRING::from(name);
    // SAFETY: both strings end with a NUL and outlive the call.
    let status = unsafe { RegDeleteKeyValueW(HKEY_CURRENT_USER, key.as_ptr(), name.as_ptr()) };
    if status == 0 {
        Ok(())
    } else {
        Err(std::io::Error::from_raw_os_error(status as i32))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_portable_copy_follows_the_entries_on_this_device() {
        use Startup::*;

        let exe = Path::new(r"E:\Munia\munia.exe");
        let same = r"e:\munia\MUNIA.exe ";
        let moved = r"D:\Munia\munia.exe ";
        let other = r"C:\Other\munia.exe ";
        for (case, wanted, old, own, expected) in [
            ("on, this copy", true, false, Some(same), Registered),
            ("the folder moved", true, false, Some(moved), Register),
            ("moved, but off", false, false, Some(moved), NotRegistered),
            (
                "another portable copy",
                true,
                false,
                Some(other),
                NotRegistered,
            ),
            ("carried to a new device", true, false, None, NotRegistered),
            ("on before userdata", true, true, None, Register),
            ("old entry, fresh start", false, true, None, NotRegistered),
            ("never used", false, false, None, NotRegistered),
        ] {
            let result = at_startup(wanted, old, own, exe, |path| {
                path == Path::new(other.trim())
            });
            assert_eq!(result, expected, "{case}");
        }
    }

    #[test]
    fn an_installed_copy_keeps_its_entry_name() {
        assert_eq!(name(), crate::APP_NAME);
    }
}
