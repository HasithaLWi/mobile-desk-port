use serde::{Deserialize, Serialize};

pub const NV12_SHADER_WGSL: &str = include_str!("shader.wgsl");

#[derive(Debug, Clone, Copy, PartialEq)]
pub struct RectF {
    pub x: f32,
    pub y: f32,
    pub w: f32,
    pub h: f32,
}

/// Computes the largest aspect-ratio-preserving rectangle centered inside `(win_w, win_h)`.
pub fn fit_aspect_rect(win_w: f32, win_h: f32, frame_w: f32, frame_h: f32) -> RectF {
    let ww = win_w.max(1.0);
    let wh = win_h.max(1.0);
    let fw = frame_w.max(1.0);
    let fh = frame_h.max(1.0);
    let win_aspect = ww / wh;
    let frame_aspect = fw / fh;
    if frame_aspect > win_aspect {
        let h = (ww / frame_aspect).min(wh);
        RectF {
            x: 0.0,
            y: (wh - h) * 0.5,
            w: ww,
            h,
        }
    } else {
        let w = (wh * frame_aspect).min(ww);
        RectF {
            x: (ww - w) * 0.5,
            y: 0.0,
            w,
            h: wh,
        }
    }
}

/// Maps a window pixel coordinate into normalized `[0.0, 1.0]` coordinates inside `rect`.
/// Returns `None` when the pointer is inside the black letterbox/pillarbox area.
pub fn map_point_to_video(px: f32, py: f32, rect: RectF) -> Option<(f32, f32)> {
    if rect.w <= 0.0 || rect.h <= 0.0 {
        return None;
    }
    if px < rect.x || px > rect.x + rect.w || py < rect.y || py > rect.y + rect.h {
        return None;
    }
    let nx = ((px - rect.x) / rect.w).clamp(0.0, 1.0);
    let ny = ((py - rect.y) / rect.h).clamp(0.0, 1.0);
    Some((nx, ny))
}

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
            title: "MobiDock Live Screen".into(),
            width: 540,
            height: 960,
            max_fps: 60,
            virtual_display: false,
        }
    }
}

/// CPU-staged NV12 frame (`y_plane`: `W*H`, `uv_plane`: interleaved `U,V` `(W/2)*(H/2)*2`).
#[derive(Debug, Clone)]
pub struct Nv12Frame {
    pub width: u32,
    pub height: u32,
    pub y_plane: Vec<u8>,
    pub uv_plane: Vec<u8>,
}

impl Nv12Frame {
    /// Generates a calm slate standby frame shown while waiting for live phone frames.
    pub fn waiting_slate(width: u32, height: u32) -> Self {
        let w = width.max(2) & !1;
        let h = height.max(2) & !1;
        let y_plane = vec![42u8; (w * h) as usize];
        let mut uv_plane = Vec::with_capacity(((w / 2) * (h / 2) * 2) as usize);
        for _ in 0..((w / 2) * (h / 2)) {
            uv_plane.push(134u8);
            uv_plane.push(124u8);
        }
        Self {
            width: w,
            height: h,
            y_plane,
            uv_plane,
        }
    }

    /// Generates a deterministic color-gradient NV12 test frame.
    pub fn test_pattern(width: u32, height: u32) -> Self {
        let w = width.max(2) & !1;
        let h = height.max(2) & !1;
        let mut y_plane = Vec::with_capacity((w * h) as usize);
        for row in 0..h {
            for col in 0..w {
                let luma = 40 + ((col * 160) / w) + ((row * 32) / h);
                y_plane.push(luma.min(235) as u8);
            }
        }
        let uv_w = w / 2;
        let uv_h = h / 2;
        let mut uv_plane = Vec::with_capacity((uv_w * uv_h * 2) as usize);
        for row in 0..uv_h {
            for col in 0..uv_w {
                let u = 80 + ((col * 110) / uv_w);
                let v = 90 + ((row * 100) / uv_h);
                uv_plane.push(u.min(240) as u8);
                uv_plane.push(v.min(240) as u8);
            }
        }
        Self {
            width: w,
            height: h,
            y_plane,
            uv_plane,
        }
    }

    /// Encodes this NV12 frame (BT.709 limited-range) into a standard 24-bit BMP buffer
    /// (zero extra dependencies; renders natively in WebView2/Chromium `<img>`).
    pub fn to_bmp_bytes(&self) -> Vec<u8> {
        let w = self.width as usize;
        let h = self.height as usize;
        if w == 0 || h == 0 || self.y_plane.len() < w * h || self.uv_plane.len() < (w / 2) * (h / 2) * 2 {
            return Vec::new();
        }
        let row_bytes = w * 3;
        let row_stride = (row_bytes + 3) & !3;
        let pixel_size = row_stride * h;
        let file_size = 54 + pixel_size;
        let mut out = vec![0u8; file_size];

        // BITMAPFILEHEADER (14 bytes)
        out[0] = b'B';
        out[1] = b'M';
        out[2..6].copy_from_slice(&(file_size as u32).to_le_bytes());
        out[10..14].copy_from_slice(&54u32.to_le_bytes());

        // BITMAPINFOHEADER (40 bytes)
        out[14..18].copy_from_slice(&40u32.to_le_bytes());
        out[18..22].copy_from_slice(&(w as i32).to_le_bytes());
        out[22..26].copy_from_slice(&(h as i32).to_le_bytes()); // positive = bottom-up
        out[26..28].copy_from_slice(&1u16.to_le_bytes()); // planes
        out[28..30].copy_from_slice(&24u16.to_le_bytes()); // 24 bpp
        out[34..38].copy_from_slice(&(pixel_size as u32).to_le_bytes());

        let uv_w = w / 2;
        for y in 0..h {
            let dst_row = 54 + (h - 1 - y) * row_stride;
            let y_row = y * w;
            let uv_row = (y / 2) * uv_w * 2;
            for x in 0..w {
                let yv = (self.y_plane[y_row + x] as f32 / 255.0 - 0.0627451).max(0.0) * 1.1643836;
                let u = self.uv_plane[uv_row + (x / 2) * 2] as f32 / 255.0 - 0.5019608;
                let v = self.uv_plane[uv_row + (x / 2) * 2 + 1] as f32 / 255.0 - 0.5019608;
                let r = ((yv + 1.79274 * v).clamp(0.0, 1.0) * 255.0).round() as u8;
                let g = ((yv - 0.21325 * u - 0.53291 * v).clamp(0.0, 1.0) * 255.0).round() as u8;
                let b = ((yv + 2.11240 * u).clamp(0.0, 1.0) * 255.0).round() as u8;
                let di = dst_row + x * 3;
                out[di] = b;
                out[di + 1] = g;
                out[di + 2] = r;
            }
        }
        out
    }
}

#[cfg(feature = "native-viewport")]
pub mod native {
    use std::{
        sync::{
            atomic::{AtomicBool, Ordering},
            mpsc, Arc, Mutex,
        },
        time::{Duration, Instant},
    };

    use super::{fit_aspect_rect, map_point_to_video, Nv12Frame, RectF, ViewportConfig, NV12_SHADER_WGSL};
    use crate::{
        decoder::LiveVideoSlot,
        game_engine::GameInputEngine,
        keymap::{GameToggleKey, KeymapProfile},
    };
    use bridge_protocol::pb::{RemoteInputCommand, RemoteInputKind};
    use winit::{
        application::ApplicationHandler,
        dpi::LogicalSize,
        event::{DeviceEvent, DeviceId, ElementState, MouseButton, MouseScrollDelta, WindowEvent},
        event_loop::{ActiveEventLoop, ControlFlow, EventLoop, EventLoopProxy},
        keyboard::{Key, KeyCode, ModifiersState, NamedKey, PhysicalKey},
        window::{CursorGrabMode, Fullscreen, Window, WindowAttributes, WindowId},
    };

    pub type RemoteInputCallback = Arc<dyn Fn(RemoteInputCommand) + Send + Sync>;
    pub type RawScrcpyCallback = Arc<dyn Fn(Vec<Vec<u8>>) + Send + Sync>;

    #[derive(Debug, Clone)]
    enum ViewportCommand {
        Show(ViewportConfig),
        SetGameProfile(KeymapProfile),
        SetGameToggleKey(GameToggleKey),
        #[allow(dead_code)]
        Hide,
    }

    struct ViewportHandle {
        proxy: EventLoopProxy<ViewportCommand>,
        visible: Arc<AtomicBool>,
    }

    /// Reusable native viewport host keeping one `winit` `EventLoop` alive per process.
    /// Closing the window hides it instead of exiting the event loop so it can be reopened cleanly.
    #[derive(Clone, Default)]
    pub struct ViewportController {
        inner: Arc<Mutex<Option<ViewportHandle>>>,
    }

    impl ViewportController {
        pub fn new() -> Self {
            Self::default()
        }

        pub fn is_open(&self) -> bool {
            self.inner
                .lock()
                .ok()
                .and_then(|g| g.as_ref().map(|h| h.visible.load(Ordering::SeqCst)))
                .unwrap_or(false)
        }

        pub fn set_game_profile(&self, profile: KeymapProfile) {
            if let Ok(guard) = self.inner.lock() {
                if let Some(handle) = guard.as_ref() {
                    let _ = handle.proxy.send_event(ViewportCommand::SetGameProfile(profile));
                }
            }
        }

        pub fn set_game_toggle_key(&self, key: GameToggleKey) {
            if let Ok(guard) = self.inner.lock() {
                if let Some(handle) = guard.as_ref() {
                    let _ = handle.proxy.send_event(ViewportCommand::SetGameToggleKey(key));
                }
            }
        }

        pub fn open_or_show(
            &self,
            config: ViewportConfig,
            video_slot: LiveVideoSlot,
            on_remote_input: Option<RemoteInputCallback>,
        ) -> Result<String, String> {
            self.open_or_show_with_game(
                config,
                video_slot,
                on_remote_input,
                None,
                KeymapProfile::default(),
                GameToggleKey::default(),
            )
        }

        pub fn open_or_show_with_game(
            &self,
            config: ViewportConfig,
            video_slot: LiveVideoSlot,
            on_remote_input: Option<RemoteInputCallback>,
            on_game_packets: Option<RawScrcpyCallback>,
            initial_profile: KeymapProfile,
            toggle_key: GameToggleKey,
        ) -> Result<String, String> {
            let mut guard = self
                .inner
                .lock()
                .map_err(|_| "viewport state lock poisoned".to_string())?;

            if let Some(handle) = guard.as_ref() {
                let _ = handle
                    .proxy
                    .send_event(ViewportCommand::SetGameProfile(initial_profile));
                let _ = handle
                    .proxy
                    .send_event(ViewportCommand::SetGameToggleKey(toggle_key));
                match handle.proxy.send_event(ViewportCommand::Show(config)) {
                    Ok(()) => {
                        handle.visible.store(true, Ordering::SeqCst);
                        return Ok("Live Screen window opened.".into());
                    }
                    Err(_) => {
                        *guard = None;
                        return Err(
                            "Live Screen window stopped unexpectedly. Please restart MobiDock."
                                .into(),
                        );
                    }
                }
            }

            let (init_tx, init_rx) =
                mpsc::sync_channel::<Result<EventLoopProxy<ViewportCommand>, String>>(1);
            let visible = Arc::new(AtomicBool::new(true));
            let visible_thread = visible.clone();

            std::thread::Builder::new()
                .name("mobidock-viewport".into())
                .spawn(move || {
                    let mut builder = EventLoop::<ViewportCommand>::with_user_event();
                    #[cfg(target_os = "windows")]
                    {
                        use winit::platform::windows::EventLoopBuilderExtWindows;
                        builder.with_any_thread(true);
                    }
                    let event_loop = match builder.build() {
                        Ok(el) => el,
                        Err(e) => {
                            let _ = init_tx.send(Err(format!("event loop init: {e}")));
                            return;
                        }
                    };
                    let proxy = event_loop.create_proxy();
                    let mut app = ViewportApp {
                        config,
                        video_slot: Some(video_slot),
                        on_remote_input,
                        on_game_packets,
                        game_engine: GameInputEngine::new(initial_profile, 1600, 720),
                        game_toggle_key: toggle_key,
                        last_seq: 0,
                        has_live_frame: false,
                        live_w: 0,
                        live_h: 0,
                        cursor_pos: (0.0, 0.0),
                        dragging: false,
                        last_move_sent: Instant::now(),
                        modifiers: ModifiersState::empty(),
                        visible: visible_thread,
                        ready_tx: Some((init_tx, proxy)),
                        window: None,
                        renderer: None,
                    };
                    if let Err(e) = event_loop.run_app(&mut app) {
                        if let Some((tx, _)) = app.ready_tx.take() {
                            let _ = tx.send(Err(format!("viewport run: {e}")));
                        } else {
                            eprintln!("Live Screen loop exited: {e}");
                        }
                    }
                })
                .map_err(|e| format!("failed to spawn Live Screen thread: {e}"))?;

            match init_rx.recv_timeout(Duration::from_secs(6)) {
                Ok(Ok(proxy)) => {
                    *guard = Some(ViewportHandle { proxy, visible });
                    Ok("Live Screen window opened.".into())
                }
                Ok(Err(err)) => {
                    visible.store(false, Ordering::SeqCst);
                    Err(format!("Live Screen error: {err}"))
                }
                Err(_) => {
                    visible.store(false, Ordering::SeqCst);
                    Err("Live Screen window timed out while initializing graphics.".into())
                }
            }
        }
    }

    struct Nv12Renderer {
        surface: wgpu::Surface<'static>,
        device: wgpu::Device,
        queue: wgpu::Queue,
        config: wgpu::SurfaceConfiguration,
        pipeline: wgpu::RenderPipeline,
        sampler: wgpu::Sampler,
        bind_group: wgpu::BindGroup,
        tex_y: wgpu::Texture,
        tex_uv: wgpu::Texture,
        frame_w: u32,
        frame_h: u32,
    }

    impl Nv12Renderer {
        fn create_nv12_resources(
            device: &wgpu::Device,
            pipeline: &wgpu::RenderPipeline,
            sampler: &wgpu::Sampler,
            width: u32,
            height: u32,
        ) -> (wgpu::Texture, wgpu::Texture, wgpu::BindGroup) {
            let tex_y = device.create_texture(&wgpu::TextureDescriptor {
                label: Some("nv12_y"),
                size: wgpu::Extent3d {
                    width,
                    height,
                    depth_or_array_layers: 1,
                },
                mip_level_count: 1,
                sample_count: 1,
                dimension: wgpu::TextureDimension::D2,
                format: wgpu::TextureFormat::R8Unorm,
                usage: wgpu::TextureUsages::TEXTURE_BINDING | wgpu::TextureUsages::COPY_DST,
                view_formats: &[],
                texture_binding_view_dimension: None,
            });
            let tex_uv = device.create_texture(&wgpu::TextureDescriptor {
                label: Some("nv12_uv"),
                size: wgpu::Extent3d {
                    width: width / 2,
                    height: height / 2,
                    depth_or_array_layers: 1,
                },
                mip_level_count: 1,
                sample_count: 1,
                dimension: wgpu::TextureDimension::D2,
                format: wgpu::TextureFormat::Rg8Unorm,
                usage: wgpu::TextureUsages::TEXTURE_BINDING | wgpu::TextureUsages::COPY_DST,
                view_formats: &[],
                texture_binding_view_dimension: None,
            });
            let bind_group_layout = pipeline.get_bind_group_layout(0);
            let bind_group = device.create_bind_group(&wgpu::BindGroupDescriptor {
                label: Some("nv12_bind_group"),
                layout: &bind_group_layout,
                entries: &[
                    wgpu::BindGroupEntry {
                        binding: 0,
                        resource: wgpu::BindingResource::TextureView(
                            &tex_y.create_view(&wgpu::TextureViewDescriptor::default()),
                        ),
                    },
                    wgpu::BindGroupEntry {
                        binding: 1,
                        resource: wgpu::BindingResource::TextureView(
                            &tex_uv.create_view(&wgpu::TextureViewDescriptor::default()),
                        ),
                    },
                    wgpu::BindGroupEntry {
                        binding: 2,
                        resource: wgpu::BindingResource::Sampler(sampler),
                    },
                ],
            });
            (tex_y, tex_uv, bind_group)
        }

        fn new(window: Arc<Window>, initial_frame: &Nv12Frame) -> Result<Self, String> {
            let size = window.inner_size();
            let win_w = size.width.max(1);
            let win_h = size.height.max(1);

            let instance = wgpu::Instance::default();
            let surface = instance
                .create_surface(window)
                .map_err(|e| format!("create_surface: {e}"))?;
            let adapter = pollster::block_on(instance.request_adapter(&wgpu::RequestAdapterOptions {
                power_preference: wgpu::PowerPreference::HighPerformance,
                compatible_surface: Some(&surface),
                force_fallback_adapter: false,
                apply_limit_buckets: false,
            }))
            .map_err(|e| format!("request_adapter: {e}"))?;

            let (device, queue) =
                pollster::block_on(adapter.request_device(&wgpu::DeviceDescriptor::default()))
                    .map_err(|e| format!("request_device: {e}"))?;

            let mut config = surface
                .get_default_config(&adapter, win_w, win_h)
                .ok_or_else(|| "surface unsupported by adapter".to_string())?;
            // Prefer a non-sRGB 8-bit swapchain format so gamma-encoded video RGB isn't double-encoded.
            let caps = surface.get_capabilities(&adapter);
            if let Some(non_srgb) = caps.formats.iter().copied().find(|f| {
                matches!(
                    f,
                    wgpu::TextureFormat::Bgra8Unorm | wgpu::TextureFormat::Rgba8Unorm
                )
            }) {
                config.format = non_srgb;
            }
            config.present_mode = wgpu::PresentMode::AutoVsync;
            surface.configure(&device, &config);

            let shader = device.create_shader_module(wgpu::ShaderModuleDescriptor {
                label: Some("nv12_to_rgb"),
                source: wgpu::ShaderSource::Wgsl(NV12_SHADER_WGSL.into()),
            });

            let sampler = device.create_sampler(&wgpu::SamplerDescriptor {
                label: Some("nv12_sampler"),
                mag_filter: wgpu::FilterMode::Linear,
                min_filter: wgpu::FilterMode::Linear,
                ..Default::default()
            });

            let frag_entry = if matches!(
                config.format,
                wgpu::TextureFormat::Bgra8UnormSrgb | wgpu::TextureFormat::Rgba8UnormSrgb
            ) {
                "fs_main_linear"
            } else {
                "fs_main"
            };
            let pipeline = device.create_render_pipeline(&wgpu::RenderPipelineDescriptor {
                label: Some("nv12_pipeline"),
                layout: None,
                vertex: wgpu::VertexState {
                    module: &shader,
                    entry_point: Some("vs_main"),
                    buffers: &[],
                    compilation_options: Default::default(),
                },
                fragment: Some(wgpu::FragmentState {
                    module: &shader,
                    entry_point: Some(frag_entry),
                    targets: &[Some(wgpu::ColorTargetState {
                        format: config.format,
                        blend: Some(wgpu::BlendState::REPLACE),
                        write_mask: wgpu::ColorWrites::ALL,
                    })],
                    compilation_options: Default::default(),
                }),
                primitive: wgpu::PrimitiveState::default(),
                depth_stencil: None,
                multisample: wgpu::MultisampleState::default(),
                multiview_mask: None,
                cache: None,
            });

            let (tex_y, tex_uv, bind_group) = Self::create_nv12_resources(
                &device,
                &pipeline,
                &sampler,
                initial_frame.width,
                initial_frame.height,
            );

            let mut renderer = Self {
                surface,
                device,
                queue,
                config,
                pipeline,
                sampler,
                bind_group,
                tex_y,
                tex_uv,
                frame_w: initial_frame.width,
                frame_h: initial_frame.height,
            };
            renderer.upload_frame(initial_frame);
            Ok(renderer)
        }

        fn upload_frame(&mut self, frame: &Nv12Frame) {
            if frame.width == 0 || frame.height == 0 {
                return;
            }
            if frame.width != self.frame_w || frame.height != self.frame_h {
                let (ty, tuv, bg) = Self::create_nv12_resources(
                    &self.device,
                    &self.pipeline,
                    &self.sampler,
                    frame.width,
                    frame.height,
                );
                self.tex_y = ty;
                self.tex_uv = tuv;
                self.bind_group = bg;
                self.frame_w = frame.width;
                self.frame_h = frame.height;
            }
            self.queue.write_texture(
                wgpu::TexelCopyTextureInfo {
                    texture: &self.tex_y,
                    mip_level: 0,
                    origin: wgpu::Origin3d::ZERO,
                    aspect: wgpu::TextureAspect::All,
                },
                &frame.y_plane,
                wgpu::TexelCopyBufferLayout {
                    offset: 0,
                    bytes_per_row: Some(frame.width),
                    rows_per_image: Some(frame.height),
                },
                wgpu::Extent3d {
                    width: frame.width,
                    height: frame.height,
                    depth_or_array_layers: 1,
                },
            );
            self.queue.write_texture(
                wgpu::TexelCopyTextureInfo {
                    texture: &self.tex_uv,
                    mip_level: 0,
                    origin: wgpu::Origin3d::ZERO,
                    aspect: wgpu::TextureAspect::All,
                },
                &frame.uv_plane,
                wgpu::TexelCopyBufferLayout {
                    offset: 0,
                    bytes_per_row: Some(frame.width),
                    rows_per_image: Some(frame.height / 2),
                },
                wgpu::Extent3d {
                    width: frame.width / 2,
                    height: frame.height / 2,
                    depth_or_array_layers: 1,
                },
            );
        }

        fn resize(&mut self, width: u32, height: u32) {
            if width > 0 && height > 0 {
                self.config.width = width;
                self.config.height = height;
                self.surface.configure(&self.device, &self.config);
            }
        }

        fn current_video_rect(&self) -> RectF {
            fit_aspect_rect(
                self.config.width as f32,
                self.config.height as f32,
                self.frame_w as f32,
                self.frame_h as f32,
            )
        }

        fn render(&mut self) {
            let output = match self.surface.get_current_texture() {
                wgpu::CurrentSurfaceTexture::Success(tex)
                | wgpu::CurrentSurfaceTexture::Suboptimal(tex) => tex,
                wgpu::CurrentSurfaceTexture::Outdated | wgpu::CurrentSurfaceTexture::Lost => {
                    self.surface.configure(&self.device, &self.config);
                    return;
                }
                _ => return,
            };
            let rect = self.current_video_rect();
            let view = output
                .texture
                .create_view(&wgpu::TextureViewDescriptor::default());
            let mut encoder =
                self.device
                    .create_command_encoder(&wgpu::CommandEncoderDescriptor {
                        label: Some("nv12_encoder"),
                    });
            {
                let mut pass = encoder.begin_render_pass(&wgpu::RenderPassDescriptor {
                    label: Some("nv12_pass"),
                    color_attachments: &[Some(wgpu::RenderPassColorAttachment {
                        view: &view,
                        depth_slice: None,
                        resolve_target: None,
                        ops: wgpu::Operations {
                            load: wgpu::LoadOp::Clear(wgpu::Color::BLACK),
                            store: wgpu::StoreOp::Store,
                        },
                    })],
                    depth_stencil_attachment: None,
                    timestamp_writes: None,
                    occlusion_query_set: None,
                    multiview_mask: None,
                });
                pass.set_viewport(rect.x, rect.y, rect.w.max(1.0), rect.h.max(1.0), 0.0, 1.0);
                pass.set_pipeline(&self.pipeline);
                pass.set_bind_group(0, &self.bind_group, &[]);
                pass.draw(0..3, 0..1);
            }
            self.queue.submit(Some(encoder.finish()));
            self.queue.present(output);
        }
    }

    struct ViewportApp {
        config: ViewportConfig,
        video_slot: Option<LiveVideoSlot>,
        on_remote_input: Option<RemoteInputCallback>,
        on_game_packets: Option<RawScrcpyCallback>,
        game_engine: GameInputEngine,
        game_toggle_key: GameToggleKey,
        last_seq: u64,
        has_live_frame: bool,
        live_w: u32,
        live_h: u32,
        cursor_pos: (f32, f32),
        dragging: bool,
        last_move_sent: Instant,
        modifiers: ModifiersState,
        visible: Arc<AtomicBool>,
        ready_tx: Option<(
            mpsc::SyncSender<Result<EventLoopProxy<ViewportCommand>, String>>,
            EventLoopProxy<ViewportCommand>,
        )>,
        window: Option<Arc<Window>>,
        renderer: Option<Nv12Renderer>,
    }

    impl ViewportApp {
        fn emit_remote(&self, cmd: RemoteInputCommand) {
            if let Some(cb) = &self.on_remote_input {
                cb(cmd);
            }
        }

        fn emit_game_packets(&self, pkts: Vec<Vec<u8>>) {
            if pkts.is_empty() {
                return;
            }
            if let Some(cb) = &self.on_game_packets {
                cb(pkts);
            }
        }

        fn is_toggle_key(&self, code: KeyCode) -> bool {
            match self.game_toggle_key {
                GameToggleKey::F1 => code == KeyCode::F1,
                GameToggleKey::Backquote => code == KeyCode::Backquote,
            }
        }

        fn toggle_key_label(&self) -> &'static str {
            match self.game_toggle_key {
                GameToggleKey::F1 => "F1",
                GameToggleKey::Backquote => "`",
            }
        }

        fn enter_game_mode(&mut self) {
            let pkts = self.game_engine.activate();
            self.emit_game_packets(pkts);
            if let Some(win) = &self.window {
                if win.set_cursor_grab(CursorGrabMode::Locked).is_err() {
                    let _ = win.set_cursor_grab(CursorGrabMode::Confined);
                }
                win.set_cursor_visible(false);
                win.set_title(&self.current_title());
            }
        }

        fn exit_game_mode(&mut self) {
            if !self.game_engine.is_active() {
                return;
            }
            let pkts = self.game_engine.deactivate();
            self.emit_game_packets(pkts);
            if let Some(win) = &self.window {
                let _ = win.set_cursor_grab(CursorGrabMode::None);
                win.set_cursor_visible(true);
                win.set_title(&self.current_title());
            }
        }

        fn mapped_cursor(&self) -> Option<(f32, f32)> {
            let rect = self.renderer.as_ref()?.current_video_rect();
            map_point_to_video(self.cursor_pos.0, self.cursor_pos.1, rect)
        }
        fn current_title(&self) -> String {
            if self.game_engine.is_active() {
                return format!(
                    "{} — [GAME: {}] ({} to release cursor)",
                    self.config.title,
                    self.game_engine.profile().name,
                    self.toggle_key_label()
                );
            }
            if self.has_live_frame {
                format!(
                    "{} ({}×{}) — {} for Game Mode",
                    self.config.title,
                    self.live_w,
                    self.live_h,
                    self.toggle_key_label()
                )
            } else {
                format!("{} — Waiting for phone stream...", self.config.title)
            }
        }

        fn frame_interval(&self) -> Duration {
            let fps = self.config.max_fps.clamp(1, 120) as u64;
            Duration::from_millis((1000 / fps).max(8))
        }

        fn hide_window(&mut self, event_loop: &ActiveEventLoop) {
            self.exit_game_mode();
            if let Some(win) = &self.window {
                win.set_visible(false);
            }
            self.visible.store(false, Ordering::SeqCst);
            event_loop.set_control_flow(ControlFlow::Wait);
        }
    }

    impl ApplicationHandler<ViewportCommand> for ViewportApp {
        fn resumed(&mut self, event_loop: &ActiveEventLoop) {
            if self.window.is_none() {
                let attrs = WindowAttributes::default()
                    .with_title(self.current_title())
                    .with_inner_size(LogicalSize::new(self.config.width, self.config.height));
                match event_loop.create_window(attrs) {
                    Ok(win) => {
                        let arc = Arc::new(win);
                        let standby = Nv12Frame::waiting_slate(320, 640);
                        match Nv12Renderer::new(arc.clone(), &standby) {
                            Ok(r) => {
                                self.renderer = Some(r);
                                arc.request_redraw();
                                self.window = Some(arc);
                                self.visible.store(true, Ordering::SeqCst);
                                if let Some((tx, proxy)) = self.ready_tx.take() {
                                    let _ = tx.send(Ok(proxy));
                                }
                                event_loop.set_control_flow(ControlFlow::WaitUntil(
                                    Instant::now() + self.frame_interval(),
                                ));
                            }
                            Err(err) => {
                                if let Some((tx, _)) = self.ready_tx.take() {
                                    let _ = tx.send(Err(err));
                                } else {
                                    eprintln!("wgpu renderer init failed: {err}");
                                }
                                event_loop.exit();
                            }
                        }
                    }
                    Err(err) => {
                        if let Some((tx, _)) = self.ready_tx.take() {
                            let _ = tx.send(Err(format!("create_window: {err}")));
                        }
                        event_loop.exit();
                    }
                }
            }
        }

        fn user_event(&mut self, event_loop: &ActiveEventLoop, cmd: ViewportCommand) {
            match cmd {
                ViewportCommand::Show(next_cfg) => {
                    let size_changed = next_cfg.width != self.config.width
                        || next_cfg.height != self.config.height;
                    self.config = next_cfg;
                    let title = self.current_title();
                    if let Some(win) = &self.window {
                        win.set_title(&title);
                        if size_changed {
                            let _ = win.request_inner_size(LogicalSize::new(
                                self.config.width,
                                self.config.height,
                            ));
                        }
                        win.set_visible(true);
                        win.focus_window();
                        win.request_redraw();
                    }
                    self.visible.store(true, Ordering::SeqCst);
                    event_loop.set_control_flow(ControlFlow::WaitUntil(
                        Instant::now() + self.frame_interval(),
                    ));
                }
                ViewportCommand::SetGameProfile(profile) => {
                    let pkts = self.game_engine.set_profile(profile);
                    self.emit_game_packets(pkts);
                    if let Some(win) = &self.window {
                        let _ = win.set_cursor_grab(CursorGrabMode::None);
                        win.set_cursor_visible(true);
                        win.set_title(&self.current_title());
                    }
                }
                ViewportCommand::SetGameToggleKey(key) => {
                    self.game_toggle_key = key;
                    if let Some(win) = &self.window {
                        win.set_title(&self.current_title());
                    }
                }
                ViewportCommand::Hide => self.hide_window(event_loop),
            }
        }

        fn about_to_wait(&mut self, event_loop: &ActiveEventLoop) {
            if !self.visible.load(Ordering::SeqCst) {
                event_loop.set_control_flow(ControlFlow::Wait);
                return;
            }
            if let (Some(slot), Some(renderer)) = (&self.video_slot, &mut self.renderer) {
                let maybe_next = slot
                    .lock()
                    .ok()
                    .and_then(|guard| guard.as_ref().cloned());
                if let Some((seq, frame)) = maybe_next {
                    if seq != self.last_seq {
                        self.last_seq = seq;
                        let prev_w = self.live_w;
                        let prev_h = self.live_h;
                        let had_frame = self.has_live_frame;
                        let title_changed = !had_frame
                            || prev_w != frame.width
                            || prev_h != frame.height;
                        let prev_aspect = if prev_h > 0 {
                            prev_w as f32 / prev_h as f32
                        } else {
                            1.0
                        };
                        let next_aspect = frame.width as f32 / frame.height.max(1) as f32;
                        let aspect_flipped = !had_frame
                            || (prev_w > prev_h) != (frame.width > frame.height)
                            || (next_aspect / prev_aspect - 1.0).abs() > 0.12;
                        self.has_live_frame = true;
                        self.live_w = frame.width;
                        self.live_h = frame.height;
                        self.game_engine.set_screen_size(
                            frame.width.min(u16::MAX as u32) as u16,
                            frame.height.min(u16::MAX as u32) as u16,
                        );
                        renderer.upload_frame(&frame);
                        if let Some(win) = &self.window {
                            if title_changed {
                                win.set_title(&self.current_title());
                            }
                            if aspect_flipped
                                && win.fullscreen().is_none()
                                && !win.is_maximized()
                                && frame.width > 0
                                && frame.height > 0
                            {
                                let (target_w, target_h) = if frame.width > frame.height {
                                    // Landscape phone (e.g. YouTube/game): resize wide & crisp.
                                    let w = 960.0f32;
                                    let h = (w / next_aspect).clamp(360.0, 760.0);
                                    ((h * next_aspect).clamp(640.0, 1280.0), h)
                                } else {
                                    // Portrait phone: fit comfortably vertically.
                                    let h = 900.0f32;
                                    let w = (h * next_aspect).clamp(360.0, 720.0);
                                    (w, (w / next_aspect).clamp(640.0, 960.0))
                                };
                                let _ = win.request_inner_size(LogicalSize::new(
                                    target_w.round() as u32,
                                    target_h.round() as u32,
                                ));
                            }
                            win.request_redraw();
                        }
                    }
                }
            }
            event_loop.set_control_flow(ControlFlow::WaitUntil(
                Instant::now() + self.frame_interval(),
            ));
        }

        fn device_event(
            &mut self,
            _event_loop: &ActiveEventLoop,
            _device_id: DeviceId,
            event: DeviceEvent,
        ) {
            if let DeviceEvent::MouseMotion { delta: (dx, dy) } = event {
                if self.visible.load(Ordering::SeqCst) && self.game_engine.is_active() {
                    let pkts = self.game_engine.handle_mouse_motion(dx as f32, dy as f32);
                    self.emit_game_packets(pkts);
                }
            }
        }

        fn window_event(
            &mut self,
            event_loop: &ActiveEventLoop,
            _id: WindowId,
            event: WindowEvent,
        ) {
            match event {
                WindowEvent::CloseRequested => self.hide_window(event_loop),
                WindowEvent::Focused(false) => self.exit_game_mode(),
                WindowEvent::Resized(size) => {
                    if let Some(ref mut r) = self.renderer {
                        r.resize(size.width, size.height);
                    }
                }
                WindowEvent::RedrawRequested => {
                    if self.visible.load(Ordering::SeqCst) {
                        if let Some(ref mut r) = self.renderer {
                            r.render();
                        }
                    }
                }
                WindowEvent::ModifiersChanged(mods) => {
                    self.modifiers = mods.state();
                }
                WindowEvent::CursorMoved { position, .. } => {
                    self.cursor_pos = (position.x as f32, position.y as f32);
                    if self.game_engine.is_active() {
                        return;
                    }
                    if self.dragging
                        && self.last_move_sent.elapsed() >= Duration::from_millis(24)
                    {
                        if let Some((nx, ny)) = self.mapped_cursor() {
                            self.last_move_sent = Instant::now();
                            self.emit_remote(RemoteInputCommand {
                                kind: RemoteInputKind::RemoteInputMove as i32,
                                x: nx,
                                y: ny,
                                ..Default::default()
                            });
                        }
                    }
                }
                WindowEvent::MouseInput { state, button, .. } => {
                    if self.game_engine.is_active() {
                        let btn_idx = match button {
                            MouseButton::Left => 0,
                            MouseButton::Right => 1,
                            MouseButton::Middle => 2,
                            _ => return,
                        };
                        let pkts = self
                            .game_engine
                            .handle_mouse_button(btn_idx, state == ElementState::Pressed);
                        self.emit_game_packets(pkts);
                        return;
                    }
                    if !self.has_live_frame {
                        return;
                    }
                    match (button, state) {
                        (MouseButton::Left, ElementState::Pressed) => {
                            if let Some((nx, ny)) = self.mapped_cursor() {
                                self.dragging = true;
                                self.last_move_sent = Instant::now();
                                self.emit_remote(RemoteInputCommand {
                                    kind: RemoteInputKind::RemoteInputDown as i32,
                                    x: nx,
                                    y: ny,
                                    ..Default::default()
                                });
                            }
                        }
                        (MouseButton::Left, ElementState::Released) => {
                            if self.dragging {
                                self.dragging = false;
                                let (nx, ny) = self.mapped_cursor().unwrap_or((0.5, 0.5));
                                self.emit_remote(RemoteInputCommand {
                                    kind: RemoteInputKind::RemoteInputUp as i32,
                                    x: nx,
                                    y: ny,
                                    ..Default::default()
                                });
                            }
                        }
                        (MouseButton::Right, ElementState::Pressed) => {
                            self.emit_remote(RemoteInputCommand {
                                kind: RemoteInputKind::RemoteInputBack as i32,
                                ..Default::default()
                            });
                        }
                        (MouseButton::Middle, ElementState::Pressed) => {
                            self.emit_remote(RemoteInputCommand {
                                kind: RemoteInputKind::RemoteInputHome as i32,
                                ..Default::default()
                            });
                        }
                        _ => {}
                    }
                }
                WindowEvent::MouseWheel { delta, .. } => {
                    let (dx, dy) = match delta {
                        MouseScrollDelta::LineDelta(x, y) => (x, y),
                        MouseScrollDelta::PixelDelta(pos) => {
                            (pos.x as f32 / 40.0, pos.y as f32 / 40.0)
                        }
                    };
                    if self.game_engine.is_active() {
                        let pkts = self.game_engine.handle_mouse_wheel(dy);
                        self.emit_game_packets(pkts);
                        return;
                    }
                    if !self.has_live_frame {
                        return;
                    }
                    if let Some((nx, ny)) = self.mapped_cursor() {
                        self.emit_remote(RemoteInputCommand {
                            kind: RemoteInputKind::RemoteInputScroll as i32,
                            x: nx,
                            y: ny,
                            dx,
                            dy,
                            ..Default::default()
                        });
                    }
                }
                WindowEvent::KeyboardInput { event, .. } => {
                    if let PhysicalKey::Code(code) = event.physical_key {
                        if event.state == ElementState::Pressed
                            && !event.repeat
                            && self.is_toggle_key(code)
                        {
                            if self.game_engine.is_active() {
                                self.exit_game_mode();
                            } else {
                                self.enter_game_mode();
                            }
                            return;
                        }
                        if self.game_engine.is_active() {
                            if event.state == ElementState::Pressed && code == KeyCode::F11 {
                                if let Some(win) = &self.window {
                                    let next = if win.fullscreen().is_some() {
                                        None
                                    } else {
                                        Some(Fullscreen::Borderless(None))
                                    };
                                    win.set_fullscreen(next);
                                }
                                return;
                            }
                            if event.state == ElementState::Pressed && code == KeyCode::Escape {
                                self.exit_game_mode();
                                return;
                            }
                            if !event.repeat {
                                let key_name = format!("{code:?}");
                                let pkts = self
                                    .game_engine
                                    .handle_key(&key_name, event.state == ElementState::Pressed);
                                self.emit_game_packets(pkts);
                            }
                            return;
                        }
                    }
                    if event.state != ElementState::Pressed {
                        return;
                    }
                    match &event.logical_key {
                        Key::Named(NamedKey::F11) => {
                            if let Some(win) = &self.window {
                                let next = if win.fullscreen().is_some() {
                                    None
                                } else {
                                    Some(Fullscreen::Borderless(None))
                                };
                                win.set_fullscreen(next);
                            }
                        }
                        Key::Named(NamedKey::Escape) => {
                            if let Some(win) = &self.window {
                                if win.fullscreen().is_some() {
                                    win.set_fullscreen(None);
                                    return;
                                }
                            }
                            if self.has_live_frame {
                                self.emit_remote(RemoteInputCommand {
                                    kind: RemoteInputKind::RemoteInputBack as i32,
                                    ..Default::default()
                                });
                            }
                        }
                        Key::Named(NamedKey::Backspace) if self.has_live_frame => {
                            self.emit_remote(RemoteInputCommand {
                                kind: RemoteInputKind::RemoteInputKey as i32,
                                keycode: 67, // KEYCODE_DEL
                                ..Default::default()
                            });
                        }
                        Key::Named(NamedKey::Enter) if self.has_live_frame => {
                            self.emit_remote(RemoteInputCommand {
                                kind: RemoteInputKind::RemoteInputKey as i32,
                                keycode: 66, // KEYCODE_ENTER
                                ..Default::default()
                            });
                        }
                        Key::Named(NamedKey::Tab) if self.has_live_frame => {
                            self.emit_remote(RemoteInputCommand {
                                kind: RemoteInputKind::RemoteInputKey as i32,
                                keycode: 61, // KEYCODE_TAB
                                ..Default::default()
                            });
                        }
                        Key::Named(NamedKey::ArrowUp) if self.has_live_frame => {
                            self.emit_remote(RemoteInputCommand {
                                kind: RemoteInputKind::RemoteInputKey as i32,
                                keycode: 19,
                                ..Default::default()
                            });
                        }
                        Key::Named(NamedKey::ArrowDown) if self.has_live_frame => {
                            self.emit_remote(RemoteInputCommand {
                                kind: RemoteInputKind::RemoteInputKey as i32,
                                keycode: 20,
                                ..Default::default()
                            });
                        }
                        Key::Named(NamedKey::ArrowLeft) if self.has_live_frame => {
                            self.emit_remote(RemoteInputCommand {
                                kind: RemoteInputKind::RemoteInputKey as i32,
                                keycode: 21,
                                ..Default::default()
                            });
                        }
                        Key::Named(NamedKey::ArrowRight) if self.has_live_frame => {
                            self.emit_remote(RemoteInputCommand {
                                kind: RemoteInputKind::RemoteInputKey as i32,
                                keycode: 22,
                                ..Default::default()
                            });
                        }
                        _ if self.has_live_frame
                            && !self.modifiers.control_key()
                            && !self.modifiers.alt_key() =>
                        {
                            if let Some(txt) = &event.text {
                                let s = txt.as_str();
                                if !s.is_empty() && !s.chars().all(|c| c.is_control()) {
                                    self.emit_remote(RemoteInputCommand {
                                        kind: RemoteInputKind::RemoteInputText as i32,
                                        text: s.to_string(),
                                        ..Default::default()
                                    });
                                }
                            }
                        }
                        _ => {}
                    }
                }
                _ => {}
            }
        }
    }

    /// Launches the dedicated low-latency native viewport window outside WebView2.
    /// Prefer `ViewportController::open_or_show` in GUI apps so closing hides and reopens cleanly.
    pub fn run_native_viewport_window(
        config: ViewportConfig,
        video_slot: Option<LiveVideoSlot>,
    ) -> Result<(), String> {
        let mut builder = EventLoop::<ViewportCommand>::with_user_event();
        #[cfg(target_os = "windows")]
        {
            use winit::platform::windows::EventLoopBuilderExtWindows;
            builder.with_any_thread(true);
        }
        let event_loop = builder.build().map_err(|e| e.to_string())?;
        let mut app = ViewportApp {
            config,
            video_slot,
            on_remote_input: None,
            on_game_packets: None,
            game_engine: GameInputEngine::new(KeymapProfile::default(), 1600, 720),
            game_toggle_key: GameToggleKey::default(),
            last_seq: 0,
            has_live_frame: false,
            live_w: 0,
            live_h: 0,
            cursor_pos: (0.0, 0.0),
            dragging: false,
            last_move_sent: Instant::now(),
            modifiers: ModifiersState::empty(),
            visible: Arc::new(AtomicBool::new(true)),
            ready_tx: None,
            window: None,
            renderer: None,
        };
        event_loop.run_app(&mut app).map_err(|e| e.to_string())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn nv12_test_pattern_has_exact_plane_sizes() {
        let frame = Nv12Frame::test_pattern(320, 640);
        assert_eq!(frame.y_plane.len(), 320 * 640);
        assert_eq!(frame.uv_plane.len(), (320 / 2) * (640 / 2) * 2);

        let slate = Nv12Frame::waiting_slate(320, 640);
        assert_eq!(slate.y_plane.len(), 320 * 640);
        assert_eq!(slate.uv_plane.len(), (320 / 2) * (640 / 2) * 2);
    }

    #[test]
    fn aspect_fit_and_coord_mapping_letterbox_correctly() {
        // Portrait 720x1600 (0.45) inside wide 1000x800 window -> pillarboxed horizontally.
        let r = fit_aspect_rect(1000.0, 800.0, 720.0, 1600.0);
        assert!((r.h - 800.0).abs() < 0.01);
        assert!((r.w - 360.0).abs() < 0.01);
        assert!((r.x - 320.0).abs() < 0.01);
        assert_eq!(map_point_to_video(100.0, 400.0, r), None); // Left bar
        assert_eq!(map_point_to_video(900.0, 400.0, r), None); // Right bar
        let (nx, ny) = map_point_to_video(500.0, 400.0, r).unwrap();
        assert!((nx - 0.5).abs() < 0.01);
        assert!((ny - 0.5).abs() < 0.01);
    }
}
