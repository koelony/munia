//! Core Audio access to the sound outputs.
//!
//! Core Audio models the system and every device as an "audio object" with properties. A property
//! has a selector (what), a scope (input, output or global) and an element (0 for the whole
//! device, 1 and up for a channel):
//! - `kAudioHardwarePropertyDefaultOutputDevice` on the system object is the default output.
//! - `kAudioDevicePropertyMute` and `kAudioDevicePropertyVolumeScalar` in the output scope are the
//!   mute switch (`UInt32`) and the volume (`Float32`, 0 to 1). A device has either of them for
//!   the whole device, per channel, or not at all, as with many HDMI and DisplayPort monitors.
//!
//! An object's number changes when the device reconnects. Its UID does not, so outputs are named by
//! UID and looked up for each call.

use super::state::{Control, ControlError, ControlKind, Outputs};
use coreaudio_sys::{
    kAudioDevicePropertyDeviceUID, kAudioDevicePropertyMute, kAudioDevicePropertyScopeOutput,
    kAudioDevicePropertyStreamConfiguration, kAudioDevicePropertyVolumeScalar,
    kAudioHardwarePropertyDefaultOutputDevice, kAudioHardwarePropertyDevices,
    kAudioHardwarePropertyTranslateUIDToDevice, kAudioObjectPropertyElementMain,
    kAudioObjectPropertyScopeGlobal, kAudioObjectSystemObject, kCFStringEncodingUTF8,
    AudioBufferList, AudioObjectAddPropertyListener, AudioObjectGetPropertyData,
    AudioObjectGetPropertyDataSize, AudioObjectID, AudioObjectIsPropertySettable,
    AudioObjectPropertyAddress, AudioObjectSetPropertyData, Boolean, CFRelease,
    CFStringCreateWithBytes, CFStringGetCString, CFStringGetLength,
    CFStringGetMaximumSizeForEncoding, CFStringRef, OSStatus,
};
use std::ffi::{c_void, CStr};
use std::mem::size_of;
use std::ptr::null;

pub(crate) struct SystemOutputs;

impl SystemOutputs {
    pub(crate) fn new() -> Result<Self, ControlError> {
        Ok(Self)
    }
}

fn global(selector: u32) -> AudioObjectPropertyAddress {
    AudioObjectPropertyAddress {
        mSelector: selector,
        mScope: kAudioObjectPropertyScopeGlobal,
        mElement: kAudioObjectPropertyElementMain,
    }
}

fn check(status: OSStatus) -> Result<(), ControlError> {
    match status {
        0 => Ok(()),
        status => Err(ControlError::Status(status)),
    }
}

/// A Core Foundation string this module owns.
struct OwnedString(CFStringRef);

impl OwnedString {
    fn new(text: &str) -> Option<Self> {
        // SAFETY: the pointer and length describe `text`; the bytes are copied.
        let string = unsafe {
            CFStringCreateWithBytes(
                null(),
                text.as_ptr(),
                text.len() as _,
                kCFStringEncodingUTF8,
                0,
            )
        };
        (!string.is_null()).then_some(Self(string))
    }

    fn text(&self) -> Option<String> {
        // SAFETY: the string is alive, and the buffer length passed is the buffer's own. The call
        // writes a terminated C string or returns 0.
        unsafe {
            let size =
                CFStringGetMaximumSizeForEncoding(CFStringGetLength(self.0), kCFStringEncodingUTF8);
            let mut buffer = vec![0u8; size as usize + 1];
            let written = CFStringGetCString(
                self.0,
                buffer.as_mut_ptr().cast(),
                buffer.len() as _,
                kCFStringEncodingUTF8,
            );
            if written == 0 {
                return None;
            }
            CStr::from_bytes_until_nul(&buffer)
                .ok()
                .and_then(|text| text.to_str().ok())
                .map(str::to_string)
        }
    }
}

impl Drop for OwnedString {
    fn drop(&mut self) {
        // SAFETY: created or copied for this value, and released once.
        unsafe { CFRelease(self.0.cast()) };
    }
}

/// Reads a property of a fixed size. `T` must be the property's type.
fn get<T: Copy>(object: AudioObjectID, address: AudioObjectPropertyAddress, empty: T) -> Option<T> {
    let mut value = empty;
    let mut size = size_of::<T>() as u32;
    // SAFETY: `value` is valid for writes of `size` bytes.
    let status = unsafe {
        AudioObjectGetPropertyData(
            object,
            &address,
            0,
            null(),
            &mut size,
            (&mut value as *mut T).cast(),
        )
    };
    (status == 0).then_some(value)
}

fn find(output: &str) -> Option<AudioObjectID> {
    let uid = OwnedString::new(output)?;
    let address = global(kAudioHardwarePropertyTranslateUIDToDevice);
    let mut device: AudioObjectID = 0;
    let mut size = size_of::<AudioObjectID>() as u32;
    // SAFETY: the qualifier is a CFStringRef as this property asks; `device` takes the answer.
    let status = unsafe {
        AudioObjectGetPropertyData(
            kAudioObjectSystemObject,
            &address,
            size_of::<CFStringRef>() as u32,
            (&uid.0 as *const CFStringRef).cast(),
            &mut size,
            (&mut device as *mut AudioObjectID).cast(),
        )
    };
    // An unknown UID succeeds with 0.
    (status == 0 && device != 0).then_some(device)
}

fn control_address(control: Control) -> AudioObjectPropertyAddress {
    AudioObjectPropertyAddress {
        mSelector: match control.kind {
            ControlKind::Mute => kAudioDevicePropertyMute,
            ControlKind::Volume => kAudioDevicePropertyVolumeScalar,
        },
        mScope: kAudioDevicePropertyScopeOutput,
        mElement: control.channel,
    }
}

fn channel_count(device: AudioObjectID) -> Option<u32> {
    let address = AudioObjectPropertyAddress {
        mSelector: kAudioDevicePropertyStreamConfiguration,
        mScope: kAudioDevicePropertyScopeOutput,
        mElement: kAudioObjectPropertyElementMain,
    };
    let mut size = 0u32;
    // SAFETY: `size` is valid for writes.
    let status = unsafe { AudioObjectGetPropertyDataSize(device, &address, 0, null(), &mut size) };
    if status != 0 || (size as usize) < size_of::<u32>() {
        return None;
    }
    // The list has a variable length. `u64` gives it the alignment it needs, and the buffer is
    // never smaller than the struct's declared size.
    let bytes = (size as usize).max(size_of::<AudioBufferList>());
    let mut data = vec![0u64; bytes.div_ceil(size_of::<u64>())];
    // SAFETY: `data` holds at least `size` bytes and is aligned for `AudioBufferList`. After
    // success it contains `mNumberBuffers` buffers.
    unsafe {
        let status = AudioObjectGetPropertyData(
            device,
            &address,
            0,
            null(),
            &mut size,
            data.as_mut_ptr().cast(),
        );
        if status != 0 {
            return None;
        }
        let list = data.as_ptr().cast::<AudioBufferList>();
        let first = std::ptr::addr_of!((*list).mBuffers).cast::<coreaudio_sys::AudioBuffer>();
        let buffers = std::slice::from_raw_parts(first, (*list).mNumberBuffers as usize);
        Some(buffers.iter().map(|buffer| buffer.mNumberChannels).sum())
    }
}

type Changed = Box<dyn Fn() + Send + Sync>;

/// Core Audio calls this on a thread of its own.
unsafe extern "C" fn outputs_changed(
    _object: AudioObjectID,
    _count: u32,
    _addresses: *const AudioObjectPropertyAddress,
    changed: *mut c_void,
) -> OSStatus {
    // SAFETY: `watch` passes a `Changed` that is never freed.
    unsafe { (*changed.cast::<Changed>())() };
    0
}

impl Outputs for SystemOutputs {
    fn defaults(&self) -> Vec<String> {
        let default = global(kAudioHardwarePropertyDefaultOutputDevice);
        get(kAudioObjectSystemObject, default, 0)
            .filter(|&device: &AudioObjectID| device != 0)
            .and_then(|device| {
                get::<CFStringRef>(device, global(kAudioDevicePropertyDeviceUID), null())
            })
            .filter(|uid| !uid.is_null())
            // The caller of this property owns the string.
            .and_then(|uid| OwnedString(uid).text())
            .into_iter()
            .collect()
    }

    fn is_connected(&self, output: &str) -> bool {
        find(output).is_some()
    }

    fn channels(&self, output: &str) -> Vec<u32> {
        let count = find(output).and_then(channel_count).unwrap_or(0);
        (1..=count).collect()
    }

    fn read(&self, output: &str, control: Control) -> Option<f32> {
        let device = find(output)?;
        let address = control_address(control);
        match control.kind {
            ControlKind::Mute => get::<u32>(device, address, 0).map(|muted| f32::from(muted != 0)),
            ControlKind::Volume => get::<f32>(device, address, 0.0),
        }
    }

    fn can_write(&self, output: &str, control: Control) -> bool {
        let Some(device) = find(output) else {
            return false;
        };
        let mut settable: Boolean = 0;
        // SAFETY: `settable` is valid for writes.
        let status = unsafe {
            AudioObjectIsPropertySettable(device, &control_address(control), &mut settable)
        };
        status == 0 && settable != 0
    }

    fn write(&self, output: &str, control: Control, value: f32) -> Result<(), ControlError> {
        let device = find(output).ok_or(ControlError::NotApplied)?;
        let muted = u32::from(value != 0.0);
        let (data, size): (*const c_void, usize) = match control.kind {
            ControlKind::Mute => ((&muted as *const u32).cast(), size_of::<u32>()),
            ControlKind::Volume => ((&value as *const f32).cast(), size_of::<f32>()),
        };
        // SAFETY: `data` points to a live value of `size` bytes, the property's type.
        check(unsafe {
            AudioObjectSetPropertyData(
                device,
                &control_address(control),
                0,
                null(),
                size as u32,
                data,
            )
        })
    }

    fn watch(&mut self, changed: Changed) -> Result<(), ControlError> {
        // Called once per run of the app and never removed, so the callback may live forever.
        let changed: *mut Changed = Box::into_raw(Box::new(changed));
        for selector in [
            kAudioHardwarePropertyDefaultOutputDevice,
            kAudioHardwarePropertyDevices,
        ] {
            // SAFETY: `changed` stays valid because it is never freed.
            check(unsafe {
                AudioObjectAddPropertyListener(
                    kAudioObjectSystemObject,
                    &global(selector),
                    Some(outputs_changed),
                    changed.cast(),
                )
            })?;
        }
        Ok(())
    }
}
