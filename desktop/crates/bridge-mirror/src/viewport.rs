use serde::{Deserialize, Serialize};

pub const NV12_SHADER_WGSL: &str = include_str!("shader.wgsl");

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ViewportConfig {
    pub title: String,
    pub width: u32,
    pub height: u32,
    pub max_fps: u32,
    pub virtual_display: bool,
}

impl Default for ViewportConfig {
    fn default() -> Self {
        Self {
            title: "DeskBridge Native Viewport (wgpu)".into(),
            width: 540,
            height: 1170,
            max_fps: 120,
            virtual_display: false,
        }
    }
}

#[cfg(feature = "native-viewport")]
pub mod native {
    use super::ViewportConfig;
    use winit::{
        application::ApplicationHandler,
        dpi::LogicalSize,
        event::WindowEvent,
        event_loop::{ActiveEventLoop, EventLoop},
        window::{Window, WindowAttributes, WindowId},
    };

    struct ViewportApp {
        config: ViewportConfig,
        window: Option<Window>,
    }

    impl ApplicationHandler for ViewportApp {
        fn resumed(&mut self, event_loop: &ActiveEventLoop) {
            if self.window.is_none() {
                let attrs = WindowAttributes::default()
                    .with_title(self.config.title.clone())
                    .with_inner_size(LogicalSize::new(self.config.width, self.config.height));
                if let Ok(win) = event_loop.create_window(attrs) {
                    self.window = Some(win);
                }
            }
        }

        fn window_event(&mut self, event_loop: &ActiveEventLoop, _id: WindowId, event: WindowEvent) {
            if matches!(event, WindowEvent::CloseRequested) {
                event_loop.exit();
            }
        }
    }

    /// Launches the dedicated low-latency native viewport window outside WebView2.
    pub fn run_native_viewport_window(config: ViewportConfig) -> Result<(), String> {
        let mut builder = EventLoop::builder();
        #[cfg(target_os = "windows")]
        {
            use winit::platform::windows::EventLoopBuilderExtWindows;
            builder.with_any_thread(true);
        }
        let event_loop = builder.build().map_err(|e| e.to_string())?;
        let mut app = ViewportApp {
            config,
            window: None,
        };
        event_loop.run_app(&mut app).map_err(|e| e.to_string())
    }
}
