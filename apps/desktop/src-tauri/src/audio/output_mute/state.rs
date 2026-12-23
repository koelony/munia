//! Which outputs Munia changed, how, and what to put back.

use serde::{Deserialize, Serialize};
use std::path::{Path, PathBuf};

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub(crate) enum ControlKind {
    /// 1 is muted, 0 is not.
    Mute,
    /// From 0 to 1.
    Volume,
}

/// One control of an output: a mute switch or a volume level.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub(crate) struct Control {
    pub kind: ControlKind,
    /// 0 controls the whole output, 1 and up a single channel.
    pub channel: u32,
}

/// Device volumes move in small steps, so a level can read back slightly off.
const LEVEL_TOLERANCE: f32 = 0.02;

impl Control {
    /// The value Munia sets while recording.
    fn silent_value(self) -> f32 {
        match self.kind {
            ControlKind::Mute => 1.0,
            ControlKind::Volume => 0.0,
        }
    }

    fn is_silent(self, value: f32) -> bool {
        (value - self.silent_value()).abs() <= LEVEL_TOLERANCE
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum ControlError {
    /// The system's error code.
    Status(i32),
    /// The system accepted the value, but the output did not take it.
    NotApplied,
}

/// The system's sound outputs. An output is named by an id that stays the same when it is
/// disconnected and connected again. Ids can contain device names or addresses: never log them.
pub(crate) trait Outputs {
    /// The outputs apps play to by default, the main one first. May repeat an output.
    fn defaults(&self) -> Vec<String>;
    fn is_connected(&self, output: &str) -> bool;
    /// Every channel of the output, or none when the system has no per-channel controls.
    fn channels(&self, output: &str) -> Vec<u32>;
    /// `None` when the output does not have this control.
    fn read(&self, output: &str, control: Control) -> Option<f32>;
    fn can_write(&self, output: &str, control: Control) -> bool;
    fn write(&self, output: &str, control: Control, value: f32) -> Result<(), ControlError>;
    /// Calls `changed`, from any thread, when a default output changes or a device comes or goes.
    fn watch(&mut self, changed: Box<dyn Fn() + Send + Sync>) -> Result<(), ControlError>;
    /// A short sleep between reads while an output applies a new value.
    fn pause(&self) {
        std::thread::sleep(std::time::Duration::from_millis(10));
    }
}

const APPLY_READS: usize = 50;

/// A control Munia changed and has not restored yet.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub(crate) struct Change {
    pub output: String,
    pub control: Control,
    pub previous: f32,
}

impl Change {
    fn is_same_control(&self, other: &Self) -> bool {
        self.output == other.output && self.control == other.control
    }
}

#[derive(Debug, PartialEq)]
pub(crate) enum Stored {
    Nothing,
    Changes(Vec<Change>),
    /// Written by Munia 1.4.0 and older: "the default output is muted", without saying which.
    DefaultMuted,
}

/// Keeps the changes across a crash.
pub(crate) trait Store {
    fn load(&self) -> Stored;
    fn save(&self, changed: &[Change]);
}

pub(crate) struct FileStore(PathBuf);

impl FileStore {
    pub(crate) fn new(data_dir: &Path) -> Self {
        Self(data_dir.join("muted-by-munia"))
    }
}

impl Store for FileStore {
    fn load(&self) -> Stored {
        match std::fs::read(&self.0) {
            Ok(content) => serde_json::from_slice(&content)
                .map(Stored::Changes)
                .unwrap_or(Stored::DefaultMuted),
            Err(error) => {
                if error.kind() != std::io::ErrorKind::NotFound {
                    tracing::warn!("Output mute: could not read the crash record: {error}");
                }
                Stored::Nothing
            }
        }
    }

    fn save(&self, changed: &[Change]) {
        let result = if changed.is_empty() {
            match std::fs::remove_file(&self.0) {
                Err(error) if error.kind() != std::io::ErrorKind::NotFound => Err(error),
                _ => Ok(()),
            }
        } else {
            // Replace the file in one step: a crash must not leave half a record.
            let partial = self.0.with_extension("tmp");
            serde_json::to_vec(changed)
                .map_err(std::io::Error::from)
                .and_then(|content| std::fs::write(&partial, content))
                .and_then(|()| std::fs::rename(&partial, &self.0))
        };
        if let Err(error) = result {
            tracing::warn!("Output mute: could not save the crash record: {error}");
        }
    }
}

enum MuteResult {
    Muted(ControlKind),
    AlreadySilent,
    Unsupported,
    Failed(ControlError),
}

pub(crate) struct OutputMute<O, S> {
    outputs: O,
    store: S,
    /// Recordings that asked for silence and have not ended.
    recordings: u32,
    /// Outputs dealt with since the first of them started. If the user turns the sound of one
    /// back on meanwhile, it stays on.
    handled: Vec<String>,
    changed: Vec<Change>,
}

impl<O: Outputs, S: Store> OutputMute<O, S> {
    pub(crate) fn new(outputs: O, store: S) -> Self {
        Self {
            outputs,
            store,
            recordings: 0,
            handled: Vec::new(),
            changed: Vec::new(),
        }
    }

    /// At startup: takes over what a crashed run left changed. [`Self::outputs_changed`] then
    /// restores it.
    pub(crate) fn load(&mut self) {
        match self.store.load() {
            Stored::Nothing => return,
            Stored::Changes(changed) => self.changed = changed,
            Stored::DefaultMuted => {
                // Without an output there is nothing to restore yet: leave the file for later.
                let Some(output) = self.outputs.defaults().into_iter().next() else {
                    return;
                };
                let control = Control {
                    kind: ControlKind::Mute,
                    channel: 0,
                };
                let muted = self.outputs.read(&output, control) == Some(1.0);
                if muted {
                    self.changed.push(Change {
                        output,
                        control,
                        previous: 0.0,
                    });
                }
                self.store.save(&self.changed);
            }
        }
        tracing::info!("Output mute: the last run ended without restoring the sound");
    }

    pub(crate) fn watch(
        &mut self,
        changed: Box<dyn Fn() + Send + Sync>,
    ) -> Result<(), ControlError> {
        self.outputs.watch(changed)
    }

    /// Whether an output still waits to be restored.
    pub(crate) fn has_changes(&self) -> bool {
        !self.changed.is_empty()
    }

    /// Returns `false` when an output keeps playing because it cannot be muted.
    pub(crate) fn recording_started(&mut self) -> bool {
        self.recordings += 1;
        self.mute_defaults()
    }

    pub(crate) fn recording_ended(&mut self) {
        self.recordings = self.recordings.saturating_sub(1);
        if self.recordings == 0 {
            self.handled.clear();
            self.restore_all();
        }
    }

    pub(crate) fn quit(&mut self) {
        self.recordings = 0;
        self.restore_all();
    }

    /// Returns `false` when an output keeps playing because it cannot be muted.
    pub(crate) fn outputs_changed(&mut self) -> bool {
        if self.recordings > 0 {
            return self.mute_defaults();
        }
        self.restore_all();
        true
    }

    fn mute_defaults(&mut self) -> bool {
        // An output that went away is looked at again when it returns.
        let outputs = &self.outputs;
        self.handled.retain(|output| outputs.is_connected(output));

        let mut all_silent = true;
        for output in self.outputs.defaults() {
            if self.handled.contains(&output) {
                continue;
            }
            match self.mute(&output) {
                MuteResult::Muted(kind) => {
                    tracing::info!("Output mute: other audio silenced (by {kind:?})");
                    self.handled.push(output);
                }
                MuteResult::AlreadySilent => {
                    tracing::info!("Output mute: already silent, left alone");
                    self.handled.push(output);
                }
                MuteResult::Unsupported => {
                    tracing::warn!("Output mute: this output has no mute or volume control");
                    all_silent = false;
                }
                MuteResult::Failed(error) => {
                    tracing::warn!("Output mute: could not silence the output ({error:?})");
                    all_silent = false;
                }
            }
        }
        all_silent
    }

    /// Tries the output's own mute, then a mute on every channel, then the volume the same way.
    fn mute(&mut self, output: &str) -> MuteResult {
        let channels = self.outputs.channels(output);
        let mut failure = None;
        for kind in [ControlKind::Mute, ControlKind::Volume] {
            for channels in [&[0][..], &channels[..]] {
                let values: Option<Vec<Change>> = channels
                    .iter()
                    .map(|&channel| {
                        let control = Control { kind, channel };
                        Some(Change {
                            output: output.to_string(),
                            control,
                            previous: self.outputs.read(output, control)?,
                        })
                    })
                    .collect();
                // One channel without the control would keep playing, so this way does not count.
                let Some(mut changes) = values.filter(|values| !values.is_empty()) else {
                    continue;
                };
                changes.retain(|change| !change.control.is_silent(change.previous));
                if changes.is_empty() {
                    return MuteResult::AlreadySilent;
                }
                if !changes
                    .iter()
                    .all(|change| self.outputs.can_write(output, change.control))
                {
                    continue;
                }

                // Remember before changing, so a crash in between is repaired too. An older entry
                // for the same control is out of date: the output is no longer silent.
                self.changed
                    .retain(|old| !changes.iter().any(|new| new.is_same_control(old)));
                self.changed.extend(changes.iter().cloned());
                self.store.save(&self.changed);
                let result = changes.iter().try_for_each(|change| {
                    self.set(output, change.control, change.control.silent_value())
                });
                let Err(error) = result else {
                    return MuteResult::Muted(kind);
                };
                failure = Some(error);
                // Undo it all, including a change the output may still apply late.
                for change in &changes {
                    let _ = self.outputs.write(output, change.control, change.previous);
                }
                self.restore(output);
                if self
                    .changed
                    .iter()
                    .any(|left| changes.iter().any(|change| change.is_same_control(left)))
                {
                    return MuteResult::Failed(error);
                }
            }
        }
        failure.map_or(MuteResult::Unsupported, MuteResult::Failed)
    }

    fn restore_all(&mut self) {
        let mut outputs: Vec<String> = self.changed.iter().map(|c| c.output.clone()).collect();
        outputs.sort();
        outputs.dedup();
        for output in outputs {
            self.restore(&output);
        }
    }

    /// Puts back what Munia changed on this output. A control that is no longer silent was changed
    /// by the user and is left alone. What cannot be restored now, for example because the output
    /// is disconnected, stays remembered.
    fn restore(&mut self, output: &str) {
        if !self.outputs.is_connected(output) {
            tracing::info!("Output mute: output disconnected, restoring it when it returns");
            return;
        }
        let (mut ours, mut changed): (Vec<Change>, Vec<Change>) = self
            .changed
            .drain(..)
            .partition(|change| change.output == output);
        ours.retain(|change| match self.outputs.read(output, change.control) {
            None => true,
            Some(value) if !change.control.is_silent(value) => false,
            Some(_) => {
                self.set(output, change.control, change.previous).is_err()
                    && self
                        .outputs
                        .read(output, change.control)
                        .is_none_or(|value| change.control.is_silent(value))
            }
        });
        if ours.is_empty() {
            tracing::info!("Output mute: output restored");
        } else {
            tracing::warn!("Output mute: could not restore the output, will try again");
        }
        changed.append(&mut ours);
        self.changed = changed;
        self.store.save(&self.changed);
    }

    /// Returns once the output reports the new value. The system can apply it a little later, and
    /// a recording that starts right then must not remember the old one.
    fn set(&self, output: &str, control: Control, value: f32) -> Result<(), ControlError> {
        self.outputs.write(output, control, value)?;
        for _ in 0..APPLY_READS {
            match self.outputs.read(output, control) {
                Some(current) if (current - value).abs() <= LEVEL_TOLERANCE => return Ok(()),
                _ => self.outputs.pause(),
            }
        }
        Err(ControlError::NotApplied)
    }
}
