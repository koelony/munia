//! Receive configured shortcut edges when the foreground window bypasses the low-level hook.
use super::{accept_synthetic_events, dispatch_keyboard_event, InputSource};
use std::ptr;
use windows_sys::Win32::Foundation::{GetLastError, HWND, WPARAM};
use windows_sys::Win32::UI::Input::KeyboardAndMouse::{
    VK_CONTROL, VK_LCONTROL, VK_LMENU, VK_LSHIFT, VK_MENU, VK_RCONTROL, VK_RMENU, VK_RSHIFT,
    VK_SHIFT,
};
use windows_sys::Win32::UI::Input::{
    GetRawInputData, GetRegisteredRawInputDevices, RegisterRawInputDevices, RAWINPUT,
    RAWINPUTDEVICE, RAWINPUTHEADER, RAWKEYBOARD, RIDEV_INPUTSINK, RIDEV_REMOVE, RID_INPUT,
    RIM_TYPEKEYBOARD,
};
use windows_sys::Win32::UI::WindowsAndMessaging::{MSG, RI_KEY_E0};

pub(super) struct RawKeyboard {
    previous: Option<RAWINPUTDEVICE>,
    window: HWND,
}

impl RawKeyboard {
    fn registrations() -> Result<Vec<RAWINPUTDEVICE>, String> {
        unsafe {
            let size = std::mem::size_of::<RAWINPUTDEVICE>() as u32;
            let mut count = 0;
            if GetRegisteredRawInputDevices(ptr::null_mut(), &mut count, size) == u32::MAX {
                return Err(format!(
                    "Unable to query Windows input devices: {}",
                    GetLastError()
                ));
            }
            let mut devices = vec![std::mem::zeroed(); count as usize];
            if count != 0 {
                let read = GetRegisteredRawInputDevices(devices.as_mut_ptr(), &mut count, size);
                if read == u32::MAX {
                    return Err(format!(
                        "Unable to read Windows input devices: {}",
                        GetLastError()
                    ));
                }
                devices.truncate(read as usize);
            }
            Ok(devices)
        }
    }

    pub(super) fn install(window: HWND) -> Result<Self, String> {
        // Win32 has one raw keyboard target per process. Restore the UI runtime's previous
        // registration when the listener stops. Mouse registration belongs to the runtime.
        let previous = Self::registrations()?
            .into_iter()
            .find(|d| d.usUsagePage == 1 && d.usUsage == 6);
        let device = RAWINPUTDEVICE {
            usUsagePage: 1,
            usUsage: 6,
            dwFlags: RIDEV_INPUTSINK,
            hwndTarget: window,
        };
        if unsafe { RegisterRawInputDevices(&device, 1, std::mem::size_of_val(&device) as u32) }
            == 0
        {
            return Err(format!(
                "Unable to register Windows keyboard input: {}",
                unsafe { GetLastError() }
            ));
        }
        Ok(Self { previous, window })
    }
}

impl Drop for RawKeyboard {
    fn drop(&mut self) {
        if !Self::registrations().is_ok_and(|devices| {
            devices
                .iter()
                .any(|d| d.usUsagePage == 1 && d.usUsage == 6 && d.hwndTarget == self.window)
        }) {
            return;
        }
        let device = self.previous.unwrap_or(RAWINPUTDEVICE {
            usUsagePage: 1,
            usUsage: 6,
            dwFlags: RIDEV_REMOVE,
            hwndTarget: ptr::null_mut(),
        });
        if unsafe { RegisterRawInputDevices(&device, 1, std::mem::size_of_val(&device) as u32) }
            == 0
        {
            tracing::warn!(
                "Unable to restore Windows keyboard input registration: {}",
                unsafe { GetLastError() }
            );
        }
    }
}

fn raw_key_code(key: RAWKEYBOARD) -> u16 {
    match key.VKey {
        VK_SHIFT if key.MakeCode == 0x36 => VK_RSHIFT,
        VK_SHIFT => VK_LSHIFT,
        VK_CONTROL if u32::from(key.Flags) & RI_KEY_E0 != 0 => VK_RCONTROL,
        VK_CONTROL => VK_LCONTROL,
        VK_MENU if u32::from(key.Flags) & RI_KEY_E0 != 0 => VK_RMENU,
        VK_MENU => VK_LMENU,
        code => code,
    }
}

pub(super) unsafe fn handle_message(message: &MSG) {
    let mut input: RAWINPUT = std::mem::zeroed();
    let mut size = std::mem::size_of_val(&input) as u32;
    let read = GetRawInputData(
        message.lParam as _,
        RID_INPUT,
        (&mut input as *mut RAWINPUT).cast(),
        &mut size,
        std::mem::size_of::<RAWINPUTHEADER>() as u32,
    );
    if read == u32::MAX
        || read
            < std::mem::size_of::<RAWINPUTHEADER>() as u32
                + std::mem::size_of::<RAWKEYBOARD>() as u32
        || input.header.dwType != RIM_TYPEKEYBOARD
        || (input.header.hDevice.is_null() && !accept_synthetic_events())
    {
        return;
    }
    let key = input.data.keyboard;
    dispatch_keyboard_event(
        u32::from(raw_key_code(key)),
        key.Message as WPARAM,
        message.time,
        InputSource::Raw,
    );
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn raw_generic_modifiers_match_hook_side_codes() {
        for (vk, scan, flags, expected) in [
            (VK_SHIFT, 0x2a, 0, VK_LSHIFT),
            (VK_SHIFT, 0x36, 1, VK_RSHIFT),
            (VK_CONTROL, 0x1d, 0, VK_LCONTROL),
            (VK_CONTROL, 0x1d, 2, VK_RCONTROL),
            (VK_MENU, 0x38, 0, VK_LMENU),
            (VK_MENU, 0x38, 2, VK_RMENU),
        ] {
            let raw = RAWKEYBOARD {
                VKey: vk,
                MakeCode: scan,
                Flags: flags,
                Reserved: 0,
                Message: 0,
                ExtraInformation: 0,
            };
            assert_eq!(raw_key_code(raw), expected);
        }
    }
}
