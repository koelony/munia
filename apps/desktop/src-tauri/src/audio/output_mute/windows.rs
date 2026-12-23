//! Core Audio (WASAPI) access to the sound outputs. `IAudioEndpointVolume` has one mute switch and
//! one volume for each output ("endpoint"). Windows provides both in software when the hardware
//! has none, so the per-channel controls are not needed.

use super::state::{Control, ControlError, ControlKind, Outputs};
use std::ptr::null;
use windows::core::{implement, HSTRING, PCWSTR};
use windows::Win32::Foundation::{PROPERTYKEY, RPC_E_CHANGED_MODE};
use windows::Win32::Media::Audio::Endpoints::IAudioEndpointVolume;
use windows::Win32::Media::Audio::{
    eCommunications, eConsole, eMultimedia, eRender, EDataFlow, ERole, IMMDevice,
    IMMDeviceEnumerator, IMMNotificationClient, IMMNotificationClient_Impl, MMDeviceEnumerator,
    DEVICE_STATE, DEVICE_STATE_ACTIVE,
};
use windows::Win32::System::Com::{
    CoCreateInstance, CoInitializeEx, CoTaskMemFree, CoUninitialize, CLSCTX_ALL,
    COINIT_MULTITHREADED,
};

/// Keeps COM running on the current thread.
struct ComGuard {
    uninit_on_drop: bool,
}

impl ComGuard {
    fn init() -> Result<Self, ControlError> {
        // SAFETY: paired with `CoUninitialize` in `drop` when it succeeds.
        let hr = unsafe { CoInitializeEx(None, COINIT_MULTITHREADED) };
        if hr.is_err() && hr != RPC_E_CHANGED_MODE {
            return Err(ControlError::Status(hr.0));
        }
        Ok(Self {
            uninit_on_drop: hr.is_ok(),
        })
    }
}

impl Drop for ComGuard {
    fn drop(&mut self) {
        if self.uninit_on_drop {
            // SAFETY: matches the successful `CoInitializeEx` on this thread.
            unsafe { CoUninitialize() };
        }
    }
}

/// Stays on the thread that created it. The fields drop in this order, COM last.
pub(crate) struct SystemOutputs {
    listener: Option<IMMNotificationClient>,
    enumerator: IMMDeviceEnumerator,
    _com: ComGuard,
}

fn status(error: windows::core::Error) -> ControlError {
    ControlError::Status(error.code().0)
}

impl SystemOutputs {
    pub(crate) fn new() -> Result<Self, ControlError> {
        let com = ComGuard::init()?;
        // SAFETY: COM is initialised on this thread.
        let enumerator = unsafe { CoCreateInstance(&MMDeviceEnumerator, None, CLSCTX_ALL) };
        Ok(Self {
            listener: None,
            enumerator: enumerator.map_err(status)?,
            _com: com,
        })
    }

    fn device(&self, output: &str) -> windows::core::Result<IMMDevice> {
        // SAFETY: the id string lives for the call.
        unsafe { self.enumerator.GetDevice(&HSTRING::from(output)) }
    }

    fn volume(&self, output: &str) -> windows::core::Result<IAudioEndpointVolume> {
        // SAFETY: COM is initialised on this thread.
        unsafe { self.device(output)?.Activate(CLSCTX_ALL, None) }
    }
}

impl Drop for SystemOutputs {
    fn drop(&mut self) {
        if let Some(listener) = self.listener.take() {
            // SAFETY: registered with this enumerator in `watch`.
            let _ = unsafe {
                self.enumerator
                    .UnregisterEndpointNotificationCallback(&listener)
            };
        }
    }
}

impl Outputs for SystemOutputs {
    /// Windows has a default output per purpose. Apps normally play to the multimedia one; calls
    /// use the communications one, which can be a different headset.
    fn defaults(&self) -> Vec<String> {
        [eMultimedia, eConsole, eCommunications]
            .into_iter()
            .filter_map(|role| {
                // SAFETY: `GetId` returns a string the caller frees with `CoTaskMemFree`.
                unsafe {
                    let device = self
                        .enumerator
                        .GetDefaultAudioEndpoint(eRender, role)
                        .ok()?;
                    let id = device.GetId().ok()?;
                    let text = id.to_string().ok();
                    CoTaskMemFree(Some(id.0 as *const _));
                    text
                }
            })
            .collect()
    }

    fn is_connected(&self, output: &str) -> bool {
        // Windows still finds an unplugged output, in another state.
        self.device(output)
            // SAFETY: plain COM call.
            .and_then(|device| unsafe { device.GetState() })
            .is_ok_and(|state| state == DEVICE_STATE_ACTIVE)
    }

    fn channels(&self, _output: &str) -> Vec<u32> {
        Vec::new()
    }

    fn read(&self, output: &str, control: Control) -> Option<f32> {
        let volume = self.volume(output).ok()?;
        // SAFETY: plain COM calls.
        unsafe {
            match control.kind {
                ControlKind::Mute => volume.GetMute().ok().map(|m| f32::from(m.as_bool())),
                ControlKind::Volume => volume.GetMasterVolumeLevelScalar().ok(),
            }
        }
    }

    fn can_write(&self, _output: &str, _control: Control) -> bool {
        true
    }

    fn write(&self, output: &str, control: Control, value: f32) -> Result<(), ControlError> {
        let volume = self.volume(output).map_err(status)?;
        // SAFETY: a null event context is allowed.
        unsafe {
            match control.kind {
                ControlKind::Mute => volume.SetMute(value != 0.0, null()),
                ControlKind::Volume => volume.SetMasterVolumeLevelScalar(value, null()),
            }
        }
        .map_err(status)
    }

    fn watch(&mut self, changed: Box<dyn Fn() + Send + Sync>) -> Result<(), ControlError> {
        let listener: IMMNotificationClient = OutputListener(changed).into();
        // SAFETY: the listener is kept until it is unregistered in `drop`.
        unsafe {
            self.enumerator
                .RegisterEndpointNotificationCallback(&listener)
        }
        .map_err(status)?;
        self.listener = Some(listener);
        Ok(())
    }
}

/// Windows calls this on a thread of its own and must not be kept waiting.
#[implement(IMMNotificationClient)]
struct OutputListener(Box<dyn Fn() + Send + Sync>);

impl IMMNotificationClient_Impl for OutputListener_Impl {
    fn OnDeviceStateChanged(
        &self,
        _device: &PCWSTR,
        _state: DEVICE_STATE,
    ) -> windows::core::Result<()> {
        (self.0)();
        Ok(())
    }

    fn OnDeviceAdded(&self, _device: &PCWSTR) -> windows::core::Result<()> {
        (self.0)();
        Ok(())
    }

    fn OnDeviceRemoved(&self, _device: &PCWSTR) -> windows::core::Result<()> {
        Ok(())
    }

    fn OnDefaultDeviceChanged(
        &self,
        flow: EDataFlow,
        _role: ERole,
        _device: &PCWSTR,
    ) -> windows::core::Result<()> {
        if flow == eRender {
            (self.0)();
        }
        Ok(())
    }

    fn OnPropertyValueChanged(
        &self,
        _device: &PCWSTR,
        _key: &PROPERTYKEY,
    ) -> windows::core::Result<()> {
        Ok(())
    }
}
