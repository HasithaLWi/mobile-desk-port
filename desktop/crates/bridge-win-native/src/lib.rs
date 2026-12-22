use std::sync::{Arc, Mutex};

use bridge_protocol::InputPacket;
use thiserror::Error;

pub mod audio_io;
pub mod av;
pub mod capture;

#[cfg(target_os = "windows")]
pub mod win32;

#[derive(Debug, Error)]
pub enum NativeError {
    #[error("input injection failed: {0}")]
    InputFailed(String),
    #[error("clipboard operation failed: {0}")]
    ClipboardFailed(String),
    #[error("unsupported on this platform")]
    Unsupported,
}

/// Platform-agnostic PC input injection boundary (keeps daemon tests & Linux CI side-effect-free).
pub trait InputInjector: Send {
    fn inject(&mut self, packet: &InputPacket) -> Result<(), NativeError>;
}

/// Default no-op injector used in headless tests and CI.
#[derive(Default)]
pub struct NoopInputInjector;

impl InputInjector for NoopInputInjector {
    fn inject(&mut self, _packet: &InputPacket) -> Result<(), NativeError> {
        Ok(())
    }
}

/// Test double that records every injected packet in order.
#[derive(Default, Clone)]
pub struct RecordingInputInjector {
    pub events: Arc<Mutex<Vec<InputPacket>>>,
}

impl InputInjector for RecordingInputInjector {
    fn inject(&mut self, packet: &InputPacket) -> Result<(), NativeError> {
        self.events.lock().expect("lock poisoned").push(*packet);
        Ok(())
    }
}

/// Platform-agnostic clipboard access boundary.
pub trait ClipboardPort: Send + Sync {
    fn read_text(&self) -> Result<Option<String>, NativeError>;
    fn write_text(&self, text: &str) -> Result<(), NativeError>;
    fn sequence_number(&self) -> u32;
}

/// Thread-safe in-memory clipboard used in headless tests and non-Windows builds.
#[derive(Default)]
pub struct InMemoryClipboard {
    state: Mutex<(Option<String>, u32)>,
}

impl ClipboardPort for InMemoryClipboard {
    fn read_text(&self) -> Result<Option<String>, NativeError> {
        Ok(self.state.lock().expect("lock poisoned").0.clone())
    }

    fn write_text(&self, text: &str) -> Result<(), NativeError> {
        let mut guard = self.state.lock().expect("lock poisoned");
        guard.0 = Some(text.to_string());
        guard.1 = guard.1.wrapping_add(1);
        Ok(())
    }

    fn sequence_number(&self) -> u32 {
        self.state.lock().expect("lock poisoned").1
    }
}

/// Smooth fractional delta accumulator for high-DPI relative touchpad moves and scrolling.
#[derive(Debug, Default)]
pub struct FractionalAccumulator {
    rem_x: f32,
    rem_y: f32,
}

impl FractionalAccumulator {
    pub fn push(&mut self, dx: f32, dy: f32) -> (i32, i32) {
        self.rem_x += dx;
        self.rem_y += dy;
        let ix = self.rem_x.trunc() as i32;
        let iy = self.rem_y.trunc() as i32;
        self.rem_x -= ix as f32;
        self.rem_y -= iy as f32;
        (ix, iy)
    }
}

pub fn default_input_injector(enabled: bool) -> Box<dyn InputInjector> {
    if !enabled {
        return Box::new(NoopInputInjector);
    }
    #[cfg(target_os = "windows")]
    {
        Box::new(win32::Win32InputInjector::new())
    }
    #[cfg(not(target_os = "windows"))]
    {
        Box::new(NoopInputInjector)
    }
}

pub fn default_clipboard_port(enabled: bool) -> Arc<dyn ClipboardPort> {
    if !enabled {
        return Arc::new(InMemoryClipboard::default());
    }
    #[cfg(target_os = "windows")]
    {
        Arc::new(win32::Win32Clipboard)
    }
    #[cfg(not(target_os = "windows"))]
    {
        Arc::new(InMemoryClipboard::default())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use bridge_protocol::InputPacketKind;

    #[test]
    fn fractional_accumulator_preserves_subpixel_deltas() {
        let mut acc = FractionalAccumulator::default();
        assert_eq!(acc.push(0.4, -0.6), (0, 0));
        assert_eq!(acc.push(0.4, -0.6), (0, -1));
        assert_eq!(acc.push(0.4, 0.2), (1, 0));
    }

    #[test]
    fn in_memory_clipboard_bumps_sequence_on_write() {
        let clip = InMemoryClipboard::default();
        assert_eq!(clip.sequence_number(), 0);
        clip.write_text("deskbridge").unwrap();
        assert_eq!(clip.read_text().unwrap().as_deref(), Some("deskbridge"));
        assert_eq!(clip.sequence_number(), 1);
    }

    #[test]
    fn recording_injector_captures_packets() {
        let mut inj = RecordingInputInjector::default();
        let pkt = InputPacket {
            kind: InputPacketKind::MouseMoveRelative,
            pointer_id: 0,
            buttons: 0,
            x: 3.0,
            y: -2.0,
            aux_a: 0.0,
            aux_b: 0.0,
            code: 0,
        };
        inj.inject(&pkt).unwrap();
        assert_eq!(inj.events.lock().unwrap().len(), 1);
    }
}
