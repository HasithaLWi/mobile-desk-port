//! Windows desktop screen capture via `windows-capture` (Windows Graphics Capture / DXGI).
//! Captures into a shared latest-frame slot so H.264 encoding never stalls the OS capture thread.

use std::sync::{Arc, Mutex};

use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct MonitorInfo {
    pub index: usize,
    pub name: String,
    pub width: u32,
    pub height: u32,
}

#[derive(Debug, Clone)]
pub struct CapturedRgbaFrame {
    pub width: u32,
    pub height: u32,
    pub rgba: Vec<u8>,
    pub pts_us: u64,
}

pub type CapturedFrameSlot = Arc<Mutex<Option<(u64, CapturedRgbaFrame)>>>;

pub fn new_captured_frame_slot() -> CapturedFrameSlot {
    Arc::new(Mutex::new(None))
}

#[cfg(target_os = "windows")]
mod imp {
    use std::{
        sync::{
            atomic::{AtomicU64, Ordering},
            Arc,
        },
        time::{Duration, Instant},
    };

    use windows_capture::{
        capture::{CaptureControl, Context, GraphicsCaptureApiHandler},
        frame::Frame,
        graphics_capture_api::InternalCaptureControl,
        monitor::Monitor,
        settings::{
            ColorFormat, CursorCaptureSettings, DirtyRegionSettings, DrawBorderSettings,
            MinimumUpdateIntervalSettings, SecondaryWindowSettings, Settings,
        },
    };

    use super::{CapturedFrameSlot, CapturedRgbaFrame, MonitorInfo};

    pub fn list_monitors() -> Vec<MonitorInfo> {
        let Ok(monitors) = Monitor::enumerate() else {
            return Vec::new();
        };
        monitors
            .into_iter()
            .enumerate()
            .map(|(index, m)| {
                let name = m
                    .device_name()
                    .unwrap_or_else(|_| format!("Display {}", index + 1));
                let width = m.width().unwrap_or(0);
                let height = m.height().unwrap_or(0);
                MonitorInfo {
                    index,
                    name,
                    width,
                    height,
                }
            })
            .collect()
    }

    struct CaptureFlags {
        slot: CapturedFrameSlot,
        seq: Arc<AtomicU64>,
        started: Instant,
        min_interval: Duration,
    }

    struct CaptureHandler {
        slot: CapturedFrameSlot,
        seq: Arc<AtomicU64>,
        started: Instant,
        min_interval: Duration,
        last_push: Instant,
    }

    impl GraphicsCaptureApiHandler for CaptureHandler {
        type Flags = CaptureFlags;
        type Error = Box<dyn std::error::Error + Send + Sync>;

        fn new(ctx: Context<Self::Flags>) -> Result<Self, Self::Error> {
            let min_interval = ctx.flags.min_interval;
            Ok(Self {
                slot: ctx.flags.slot,
                seq: ctx.flags.seq,
                started: ctx.flags.started,
                min_interval,
                last_push: Instant::now() - min_interval,
            })
        }

        fn on_frame_arrived(
            &mut self,
            frame: &mut Frame,
            _capture_control: InternalCaptureControl,
        ) -> Result<(), Self::Error> {
            if self.last_push.elapsed() < self.min_interval {
                return Ok(());
            }
            self.last_push = Instant::now();
            let width = frame.width();
            let height = frame.height();
            let mut buffer = frame.buffer()?;
            let raw = buffer.as_raw_buffer();
            let expected = (width as usize) * (height as usize) * 4;
            if raw.len() >= expected {
                let rgba = raw[..expected].to_vec();
                let seq = self.seq.fetch_add(1, Ordering::Relaxed) + 1;
                let pts_us = self.started.elapsed().as_micros() as u64;
                if let Ok(mut guard) = self.slot.lock() {
                    *guard = Some((
                        seq,
                        CapturedRgbaFrame {
                            width,
                            height,
                            rgba,
                            pts_us,
                        },
                    ));
                }
            }
            Ok(())
        }
    }

    pub struct DesktopCapturer {
        control: Option<CaptureControl<CaptureHandler, Box<dyn std::error::Error + Send + Sync>>>,
    }

    impl DesktopCapturer {
        pub fn start(
            monitor_index: usize,
            max_fps: u32,
            slot: CapturedFrameSlot,
        ) -> Result<Self, String> {
            let monitors = Monitor::enumerate().map_err(|e| format!("enumerate monitors: {e}"))?;
            let monitor = monitors
                .into_iter()
                .nth(monitor_index)
                .or_else(|| Monitor::primary().ok())
                .ok_or_else(|| "No monitor available for capture".to_string())?;

            let min_interval_ms = (1000 / max_fps.clamp(5, 60)).max(16) as u64;
            let flags = CaptureFlags {
                slot,
                seq: Arc::new(AtomicU64::new(0)),
                started: Instant::now(),
                min_interval: Duration::from_millis(min_interval_ms),
            };
            // Use Default for MinimumUpdateIntervalSettings because Win10 19045 rejects Custom
            // (MinUpdateInterval requires Win11 22H2+); throttle inside on_frame_arrived instead.
            let settings = Settings::new(
                monitor,
                CursorCaptureSettings::WithCursor,
                DrawBorderSettings::Default,
                SecondaryWindowSettings::Default,
                MinimumUpdateIntervalSettings::Default,
                DirtyRegionSettings::Default,
                ColorFormat::Rgba8,
                flags,
            );

            let control = CaptureHandler::start_free_threaded(settings)
                .map_err(|e| format!("desktop capture start: {e}"))?;
            Ok(Self {
                control: Some(control),
            })
        }

        pub fn stop(mut self) {
            if let Some(ctrl) = self.control.take() {
                let _ = ctrl.stop();
            }
        }
    }

    impl Drop for DesktopCapturer {
        fn drop(&mut self) {
            if let Some(ctrl) = self.control.take() {
                let _ = ctrl.stop();
            }
        }
    }
}

#[cfg(not(target_os = "windows"))]
mod imp {
    use super::{CapturedFrameSlot, MonitorInfo};

    pub fn list_monitors() -> Vec<MonitorInfo> {
        Vec::new()
    }

    pub struct DesktopCapturer;

    impl DesktopCapturer {
        pub fn start(
            _monitor_index: usize,
            _max_fps: u32,
            _slot: CapturedFrameSlot,
        ) -> Result<Self, String> {
            Err("Desktop capture is only supported on Windows.".into())
        }

        pub fn stop(self) {}
    }
}

pub use imp::{list_monitors, DesktopCapturer};
