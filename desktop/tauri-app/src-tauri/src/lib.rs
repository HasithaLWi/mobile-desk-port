mod scrcpy_session;

use std::{
    fs,
    path::PathBuf,
    sync::{
        atomic::{AtomicBool, Ordering},
        Arc,
    },
};

use bridge_daemon::{AudioSettings, BridgeDaemon, BridgeSnapshot, DaemonConfig, DesktopStreamControl};
use bridge_mirror::{
    new_live_video_slot, viewport::native::ViewportController, KeymapProfile, LiveVideoSlot,
    ViewportConfig,
};
use bridge_protocol::{format_pairing_uri, pb::NotificationAction};
use bridge_transport::adb::{check_adb_environment, AdbDevice, AdbEnvironmentStatus, AdbManager};
use bridge_win_native::{
    audio_io::{list_output_devices as win_list_audio_devices, AudioOutputDeviceInfo},
    capture::{list_monitors as win_list_monitors, MonitorInfo},
};
use qrcode::{render::svg, QrCode};
use scrcpy_session::{ScrcpyController, ScrcpyStatus};
use serde::{Deserialize, Serialize};
use tauri::{
    menu::{CheckMenuItem, Menu, MenuItem, PredefinedMenuItem},
    tray::{MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent},
    AppHandle, Manager, State, WindowEvent,
};
use tauri_plugin_autostart::ManagerExt;
use tokio::sync::{watch, Mutex, RwLock};

fn default_true() -> bool {
    true
}

fn default_volume() -> f32 {
    1.0
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DesktopPrefs {
    pub close_to_tray: bool,
    pub minimize_to_tray: bool,
    pub auto_start_listener: bool,
    pub start_minimized: bool,
    pub start_with_windows: bool,
    pub inject_input: bool,
    pub sync_clipboard: bool,
    #[serde(default = "default_true")]
    pub play_phone_audio: bool,
    #[serde(default = "default_volume")]
    pub phone_audio_volume: f32,
    #[serde(default)]
    pub mic_output_device: Option<String>,
    #[serde(default = "default_true")]
    pub send_pc_audio: bool,
}

impl Default for DesktopPrefs {
    fn default() -> Self {
        Self {
            close_to_tray: true,
            minimize_to_tray: false,
            auto_start_listener: true,
            start_minimized: false,
            start_with_windows: false,
            inject_input: true,
            sync_clipboard: true,
            play_phone_audio: true,
            phone_audio_volume: 1.0,
            mic_output_device: None,
            send_pc_audio: true,
        }
    }
}

fn audio_settings_from_prefs(prefs: &DesktopPrefs) -> AudioSettings {
    AudioSettings {
        play_phone_audio: prefs.play_phone_audio,
        phone_audio_volume: prefs.phone_audio_volume.clamp(0.0, 1.5),
        mic_output_device: prefs.mic_output_device.clone(),
        send_pc_audio: prefs.send_pc_audio,
    }
}

fn prefs_path() -> Option<PathBuf> {
    std::env::var_os("APPDATA")
        .or_else(|| std::env::var_os("USERPROFILE"))
        .map(|base| PathBuf::from(base).join("MobiDock").join("desktop_prefs.json"))
}

fn load_prefs() -> DesktopPrefs {
    let Some(path) = prefs_path() else {
        return DesktopPrefs::default();
    };
    fs::read_to_string(path)
        .ok()
        .and_then(|raw| serde_json::from_str(&raw).ok())
        .unwrap_or_default()
}

fn save_prefs(prefs: &DesktopPrefs) {
    let Some(path) = prefs_path() else {
        return;
    };
    if let Some(parent) = path.parent() {
        let _ = fs::create_dir_all(parent);
    }
    if let Ok(json) = serde_json::to_string_pretty(prefs) {
        let _ = fs::write(path, json);
    }
}

struct AppState {
    daemon: Arc<RwLock<Arc<BridgeDaemon>>>,
    video_slot: LiveVideoSlot,
    viewport: ViewportController,
    scrcpy: ScrcpyController,
    session_running: Arc<AtomicBool>,
    shutdown_tx: Arc<Mutex<Option<watch::Sender<bool>>>>,
    prefs: Arc<std::sync::Mutex<DesktopPrefs>>,
}

fn show_main_window(app: &AppHandle) {
    if let Some(window) = app.get_webview_window("main") {
        let _ = window.unminimize();
        let _ = window.show();
        let _ = window.set_focus();
    }
}

async fn spawn_listener(
    daemon_slot: Arc<RwLock<Arc<BridgeDaemon>>>,
    video_slot: LiveVideoSlot,
    session_running: Arc<AtomicBool>,
    shutdown_slot: Arc<Mutex<Option<watch::Sender<bool>>>>,
    inject_input: bool,
    sync_clipboard: bool,
    receive_dir: Option<String>,
    audio_settings: AudioSettings,
) -> String {
    if session_running
        .compare_exchange(false, true, Ordering::SeqCst, Ordering::SeqCst)
        .is_err()
    {
        return "Listening for your phone.".into();
    }

    let mut cfg = DaemonConfig::default();
    cfg.bind_ip = "0.0.0.0".into();
    cfg.advertise_mdns = true;
    cfg.inject_input = inject_input;
    cfg.sync_clipboard = sync_clipboard;
    cfg.audio_enabled = true;
    cfg.receive_dir = receive_dir
        .filter(|s| !s.trim().is_empty())
        .map(PathBuf::from)
        .or_else(|| {
            std::env::var_os("USERPROFILE")
                .map(|home| PathBuf::from(home).join("Downloads").join("MobiDock"))
        });
    cfg.identity_path = std::env::var_os("APPDATA")
        .or_else(|| std::env::var_os("USERPROFILE"))
        .map(|base| PathBuf::from(base).join("MobiDock").join("identity.key"));

    let daemon = Arc::new(BridgeDaemon::with_video_slot(cfg, video_slot));
    daemon.set_audio_settings(audio_settings);
    *daemon_slot.write().await = daemon.clone();
    let (tx, rx) = watch::channel(false);
    *shutdown_slot.lock().await = Some(tx);

    tauri::async_runtime::spawn(async move {
        if let Err(err) = daemon.serve_forever(rx).await {
            eprintln!("MobiDock listener ended: {err}");
        }
        *shutdown_slot.lock().await = None;
        session_running.store(false, Ordering::SeqCst);
    });

    "Listening — scan the QR code or tap this PC on MobiDock Android.".into()
}

fn open_viewport_for_app(app: &AppHandle, virtual_display: bool) -> Result<String, String> {
    let state = app.state::<AppState>();
    let mut cfg = ViewportConfig::default();
    cfg.virtual_display = virtual_display;
    cfg.title = if virtual_display {
        "MobiDock Extended Display".into()
    } else {
        "MobiDock Live Screen".into()
    };
    cfg.width = if virtual_display { 1280 } else { 540 };
    cfg.height = if virtual_display { 720 } else { 960 };
    cfg.max_fps = 60;

    let daemon_ref = state.daemon.clone();
    let scrcpy_ref = state.scrcpy.clone();
    let on_remote_input: bridge_mirror::viewport::native::RemoteInputCallback =
        Arc::new(move |cmd| {
            if scrcpy_ref.send_remote_input(&cmd) {
                return;
            }
            if let Ok(guard) = daemon_ref.try_read() {
                let _ = guard.send_remote_input(cmd);
            }
        });
    state
        .viewport
        .open_or_show(cfg, state.video_slot.clone(), Some(on_remote_input))
}

#[tauri::command]
async fn get_desktop_prefs(
    app: AppHandle,
    state: State<'_, AppState>,
) -> Result<DesktopPrefs, String> {
    let mut prefs = state
        .prefs
        .lock()
        .map_err(|_| "prefs lock poisoned".to_string())?
        .clone();
    prefs.start_with_windows = app.autolaunch().is_enabled().unwrap_or(prefs.start_with_windows);
    Ok(prefs)
}

#[tauri::command]
async fn set_desktop_prefs(
    app: AppHandle,
    state: State<'_, AppState>,
    prefs: DesktopPrefs,
) -> Result<DesktopPrefs, String> {
    let autolaunch = app.autolaunch();
    if prefs.start_with_windows {
        autolaunch.enable().map_err(|e| format!("autostart enable: {e}"))?;
    } else {
        let _ = autolaunch.disable();
    }
    let mut saved = prefs.clone();
    saved.start_with_windows = autolaunch.is_enabled().unwrap_or(prefs.start_with_windows);
    save_prefs(&saved);
    if let Ok(mut guard) = state.prefs.lock() {
        *guard = saved.clone();
    }
    let daemon = state.daemon.read().await.clone();
    daemon.set_audio_settings(audio_settings_from_prefs(&saved));
    Ok(saved)
}

#[tauri::command]
async fn list_audio_output_devices() -> Result<Vec<AudioOutputDeviceInfo>, String> {
    Ok(win_list_audio_devices())
}

#[tauri::command]
async fn get_bridge_snapshot(state: State<'_, AppState>) -> Result<BridgeSnapshot, String> {
    let daemon = state.daemon.read().await.clone();
    Ok(daemon.snapshot().await)
}

#[tauri::command]
async fn get_pairing_qr_svg(
    state: State<'_, AppState>,
    ip_override: Option<String>,
) -> Result<(String, String), String> {
    let daemon = state.daemon.read().await.clone();
    let snap = daemon.snapshot().await;
    let ip = ip_override
        .filter(|s| !s.trim().is_empty())
        .unwrap_or_else(|| snap.selected_ip.clone());
    let uri = format_pairing_uri(
        ip.trim(),
        snap.control_port,
        snap.udp_port,
        &snap.pairing_token,
        "MobiDock PC",
    );
    let code = QrCode::new(uri.as_bytes()).map_err(|e| format!("qr encode: {e}"))?;
    let svg_markup = code
        .render::<svg::Color>()
        .min_dimensions(200, 200)
        .quiet_zone(true)
        .build();
    Ok((uri, svg_markup))
}

#[tauri::command]
async fn start_daemon_session(
    state: State<'_, AppState>,
    inject_input: bool,
    sync_clipboard: bool,
    receive_dir: Option<String>,
) -> Result<String, String> {
    let audio_settings = state
        .prefs
        .lock()
        .map(|mut guard| {
            guard.inject_input = inject_input;
            guard.sync_clipboard = sync_clipboard;
            save_prefs(&guard);
            audio_settings_from_prefs(&guard)
        })
        .unwrap_or_default();
    Ok(spawn_listener(
        state.daemon.clone(),
        state.video_slot.clone(),
        state.session_running.clone(),
        state.shutdown_tx.clone(),
        inject_input,
        sync_clipboard,
        receive_dir,
        audio_settings,
    )
    .await)
}

#[tauri::command]
async fn stop_daemon_session(state: State<'_, AppState>) -> Result<String, String> {
    if let Some(tx) = state.shutdown_tx.lock().await.take() {
        let _ = tx.send(true);
        Ok("Stopping listener...".into())
    } else {
        Ok("Listener is already stopped.".into())
    }
}

#[tauri::command]
async fn send_notification_action(
    state: State<'_, AppState>,
    notification_id: String,
    action_label: String,
    reply_text: Option<String>,
) -> Result<String, String> {
    let daemon = state.daemon.read().await.clone();
    daemon.send_notification_action(NotificationAction {
        notification_id,
        action_label,
        reply_text: reply_text.unwrap_or_default(),
    })?;
    Ok("Notification action sent.".into())
}

#[tauri::command]
async fn request_biometric_approval(
    state: State<'_, AppState>,
    action_label: Option<String>,
) -> Result<String, String> {
    let daemon = state.daemon.read().await.clone();
    let label = action_label.unwrap_or_else(|| "Confirm sensitive PC action".into());
    let req_id = daemon.request_biometric_approval(label).await?;
    Ok(format!("Approval prompt sent to phone ({req_id})."))
}

#[tauri::command]
async fn set_gyro_to_mouse(state: State<'_, AppState>, enabled: bool) -> Result<String, String> {
    let daemon = state.daemon.read().await.clone();
    daemon.set_gyro_to_mouse(enabled).await;
    Ok(if enabled {
        "Motion-to-mouse enabled.".into()
    } else {
        "Motion-to-mouse disabled.".into()
    })
}

#[tauri::command]
async fn list_pc_monitors() -> Result<Vec<MonitorInfo>, String> {
    Ok(win_list_monitors())
}

#[tauri::command]
async fn set_desktop_stream(
    state: State<'_, AppState>,
    enabled: bool,
    monitor_index: Option<usize>,
    max_long_side: Option<u32>,
    fps: Option<u32>,
    bitrate_bps: Option<u32>,
) -> Result<String, String> {
    let daemon = state.daemon.read().await.clone();
    daemon.set_desktop_stream(DesktopStreamControl {
        enabled,
        monitor_index: monitor_index.unwrap_or(0),
        max_long_side: max_long_side.unwrap_or(1280),
        fps: fps.unwrap_or(30),
        bitrate_bps: bitrate_bps.unwrap_or(3_000_000),
    })?;
    Ok(if enabled {
        "Sharing PC screen to phone.".into()
    } else {
        "Stopped PC screen share.".into()
    })
}

#[tauri::command]
async fn send_file_to_phone(
    state: State<'_, AppState>,
    path: Option<String>,
) -> Result<String, String> {
    let target_path = if let Some(p) = path.filter(|s| !s.trim().is_empty()) {
        PathBuf::from(p)
    } else {
        let picked = tokio::task::spawn_blocking(|| rfd::FileDialog::new().pick_file())
            .await
            .map_err(|e| e.to_string())?;
        match picked {
            Some(p) => p,
            None => return Ok("File selection cancelled.".into()),
        }
    };
    let name = target_path
        .file_name()
        .and_then(|s| s.to_str())
        .unwrap_or("file")
        .to_string();
    let daemon = state.daemon.read().await.clone();
    daemon.send_file_to_phone(target_path)?;
    Ok(format!("Sending {name} to phone..."))
}

#[tauri::command]
async fn check_adb_status() -> Result<AdbEnvironmentStatus, String> {
    Ok(check_adb_environment())
}

#[tauri::command]
async fn get_scrcpy_status(state: State<'_, AppState>) -> Result<ScrcpyStatus, String> {
    Ok(state.scrcpy.status())
}

#[tauri::command]
async fn start_scrcpy_mirror(
    state: State<'_, AppState>,
    serial: String,
    max_size: Option<u32>,
    max_fps: Option<u32>,
    bitrate_bps: Option<u32>,
    virtual_display: Option<bool>,
) -> Result<String, String> {
    let slot = state.video_slot.clone();
    let ctrl = state.scrcpy.clone();
    tokio::task::spawn_blocking(move || {
        ctrl.start(
            serial.trim().to_string(),
            max_size.unwrap_or(1280),
            max_fps.unwrap_or(60),
            bitrate_bps.unwrap_or(8_000_000),
            virtual_display.unwrap_or(false),
            slot,
        )
    })
    .await
    .map_err(|e| e.to_string())?
}

#[tauri::command]
async fn stop_scrcpy_mirror(state: State<'_, AppState>) -> Result<String, String> {
    state.scrcpy.stop();
    Ok("Pro Mode stopped.".into())
}

#[tauri::command]
async fn list_adb_devices() -> Result<Vec<AdbDevice>, String> {
    let adb = AdbManager::discover().map_err(|e| e.to_string())?;
    adb.list_devices().map_err(|e| e.to_string())
}

#[tauri::command]
async fn pair_adb_wireless(host_port: String, code: String) -> Result<String, String> {
    let adb = AdbManager::discover().map_err(|e| e.to_string())?;
    adb.pair_wireless(host_port.trim(), code.trim())
        .map_err(|e| e.to_string())
}

#[tauri::command]
async fn connect_adb_wireless(host_port: String) -> Result<String, String> {
    let adb = AdbManager::discover().map_err(|e| e.to_string())?;
    adb.connect_wireless(host_port.trim())
        .map_err(|e| e.to_string())
}

#[tauri::command]
async fn get_default_keymap() -> Result<KeymapProfile, String> {
    Ok(KeymapProfile::default())
}

#[tauri::command]
async fn launch_native_viewport(
    app: AppHandle,
    state: State<'_, AppState>,
    virtual_display: bool,
    width: Option<u32>,
    height: Option<u32>,
    max_fps: Option<u32>,
) -> Result<String, String> {
    let mut cfg = ViewportConfig::default();
    cfg.virtual_display = virtual_display;
    cfg.title = if virtual_display {
        "MobiDock Extended Display".into()
    } else {
        "MobiDock Live Screen".into()
    };
    if let Some(w) = width {
        cfg.width = w;
    }
    if let Some(h) = height {
        cfg.height = h;
    }
    if let Some(fps) = max_fps {
        cfg.max_fps = fps;
    }
    let daemon_ref = state.daemon.clone();
    let scrcpy_ref = state.scrcpy.clone();
    let on_remote_input: bridge_mirror::viewport::native::RemoteInputCallback =
        Arc::new(move |cmd| {
            if scrcpy_ref.send_remote_input(&cmd) {
                return;
            }
            if let Ok(guard) = daemon_ref.try_read() {
                let _ = guard.send_remote_input(cmd);
            }
        });
    let _ = app;
    state
        .viewport
        .open_or_show(cfg, state.video_slot.clone(), Some(on_remote_input))
}

#[tauri::command]
async fn quit_app(app: AppHandle, state: State<'_, AppState>) -> Result<(), String> {
    state.scrcpy.stop();
    if let Some(tx) = state.shutdown_tx.lock().await.take() {
        let _ = tx.send(true);
    }
    app.exit(0);
    Ok(())
}

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    let video_slot = new_live_video_slot();
    let daemon = Arc::new(BridgeDaemon::with_video_slot(
        DaemonConfig::default(),
        video_slot.clone(),
    ));
    let initial_prefs = load_prefs();
    let launched_minimized = std::env::args().any(|a| a == "--minimized");

    tauri::Builder::default()
        // single-instance MUST be registered first so launching a second copy focuses this one.
        .plugin(tauri_plugin_single_instance::init(|app, _argv, _cwd| {
            show_main_window(app);
        }))
        .plugin(
            tauri_plugin_autostart::Builder::new()
                .args(["--minimized"])
                .build(),
        )
        .manage(AppState {
            daemon: Arc::new(RwLock::new(daemon)),
            video_slot,
            viewport: ViewportController::new(),
            scrcpy: ScrcpyController::new(),
            session_running: Arc::new(AtomicBool::new(false)),
            shutdown_tx: Arc::new(Mutex::new(None)),
            prefs: Arc::new(std::sync::Mutex::new(initial_prefs.clone())),
        })
        .setup(move |app| {
            let handle = app.handle();
            let autostart_enabled = handle.autolaunch().is_enabled().unwrap_or(false);

            let show_item = MenuItem::with_id(handle, "show", "Show MobiDock", true, None::<&str>)?;
            let live_item =
                MenuItem::with_id(handle, "live", "Open Live Screen", true, None::<&str>)?;
            let listen_item = MenuItem::with_id(
                handle,
                "toggle_listen",
                "Start / Stop Listening",
                true,
                None::<&str>,
            )?;
            let autostart_item = CheckMenuItem::with_id(
                handle,
                "autostart",
                "Start with Windows",
                true,
                autostart_enabled,
                None::<&str>,
            )?;
            let sep = PredefinedMenuItem::separator(handle)?;
            let quit_item = MenuItem::with_id(handle, "quit", "Quit MobiDock", true, None::<&str>)?;

            let menu = Menu::with_items(
                handle,
                &[
                    &show_item,
                    &live_item,
                    &listen_item,
                    &autostart_item,
                    &sep,
                    &quit_item,
                ],
            )?;

            let autostart_item_cb = autostart_item.clone();
            let mut tray_builder = TrayIconBuilder::new()
                .tooltip("MobiDock MobileDesk Bridge")
                .menu(&menu)
                .show_menu_on_left_click(false)
                .on_menu_event(move |app, event| match event.id.as_ref() {
                    "show" => show_main_window(app),
                    "live" => {
                        let _ = open_viewport_for_app(app, false);
                    }
                    "toggle_listen" => {
                        let app_clone = app.clone();
                        tauri::async_runtime::spawn(async move {
                            let state = app_clone.state::<AppState>();
                            if state.session_running.load(Ordering::SeqCst) {
                                if let Some(tx) = state.shutdown_tx.lock().await.take() {
                                    let _ = tx.send(true);
                                }
                            } else {
                                let (inject, clip, audio_settings) = state
                                    .prefs
                                    .lock()
                                    .map(|p| (p.inject_input, p.sync_clipboard, audio_settings_from_prefs(&p)))
                                    .unwrap_or((true, true, AudioSettings::default()));
                                let _ = spawn_listener(
                                    state.daemon.clone(),
                                    state.video_slot.clone(),
                                    state.session_running.clone(),
                                    state.shutdown_tx.clone(),
                                    inject,
                                    clip,
                                    None,
                                    audio_settings,
                                )
                                .await;
                            }
                        });
                    }
                    "autostart" => {
                        let al = app.autolaunch();
                        let next = !al.is_enabled().unwrap_or(false);
                        if next {
                            let _ = al.enable();
                        } else {
                            let _ = al.disable();
                        }
                        let state = app.state::<AppState>();
                        let effective = al.is_enabled().unwrap_or(next);
                        let _ = autostart_item_cb.set_checked(effective);
                        if let Ok(mut guard) = state.prefs.lock() {
                            guard.start_with_windows = effective;
                            save_prefs(&guard);
                        };
                    }
                    "quit" => {
                        let state = app.state::<AppState>();
                        state.scrcpy.stop();
                        if let Ok(mut guard) = state.shutdown_tx.try_lock() {
                            if let Some(tx) = guard.take() {
                                let _ = tx.send(true);
                            }
                        }
                        app.exit(0);
                    }
                    _ => {}
                })
                .on_tray_icon_event(|tray, event| {
                    if let TrayIconEvent::Click {
                        button: MouseButton::Left,
                        button_state: MouseButtonState::Up,
                        ..
                    } = event
                    {
                        show_main_window(tray.app_handle());
                    }
                });

            if let Some(icon) = app.default_window_icon() {
                tray_builder = tray_builder.icon(icon.clone());
            }
            tray_builder.build(app)?;

            // Honor minimized launch (e.g. Windows startup --minimized or user preference).
            if launched_minimized || initial_prefs.start_minimized {
                if let Some(window) = app.get_webview_window("main") {
                    let _ = window.hide();
                }
            }

            // Auto-start the LAN listener so the phone can connect immediately without clicking.
            if initial_prefs.auto_start_listener {
                let state = app.state::<AppState>();
                let daemon_slot = state.daemon.clone();
                let video_slot = state.video_slot.clone();
                let running = state.session_running.clone();
                let shutdown_slot = state.shutdown_tx.clone();
                let inject = initial_prefs.inject_input;
                let clip = initial_prefs.sync_clipboard;
                let audio_settings = audio_settings_from_prefs(&initial_prefs);
                tauri::async_runtime::spawn(async move {
                    let _ = spawn_listener(
                        daemon_slot,
                        video_slot,
                        running,
                        shutdown_slot,
                        inject,
                        clip,
                        None,
                        audio_settings,
                    )
                    .await;
                });
            }

            Ok(())
        })
        .on_window_event(|window, event| {
            if window.label() != "main" {
                return;
            }
            match event {
                WindowEvent::CloseRequested { api, .. } => {
                    let close_to_tray = window
                        .app_handle()
                        .state::<AppState>()
                        .prefs
                        .lock()
                        .map(|p| p.close_to_tray)
                        .unwrap_or(true);
                    if close_to_tray {
                        api.prevent_close();
                        let _ = window.hide();
                    }
                }
                WindowEvent::Resized(_) => {
                    let minimize_to_tray = window
                        .app_handle()
                        .state::<AppState>()
                        .prefs
                        .lock()
                        .map(|p| p.minimize_to_tray)
                        .unwrap_or(false);
                    if minimize_to_tray && window.is_minimized().unwrap_or(false) {
                        let _ = window.hide();
                    }
                }
                _ => {}
            }
        })
        .invoke_handler(tauri::generate_handler![
            get_desktop_prefs,
            set_desktop_prefs,
            get_bridge_snapshot,
            get_pairing_qr_svg,
            start_daemon_session,
            stop_daemon_session,
            send_notification_action,
            request_biometric_approval,
            set_gyro_to_mouse,
            list_pc_monitors,
            list_audio_output_devices,
            set_desktop_stream,
            send_file_to_phone,
            check_adb_status,
            get_scrcpy_status,
            start_scrcpy_mirror,
            stop_scrcpy_mirror,
            list_adb_devices,
            pair_adb_wireless,
            connect_adb_wireless,
            get_default_keymap,
            launch_native_viewport,
            quit_app
        ])
        .run(tauri::generate_context!())
        .expect("error while running MobiDock MobileDesk Bridge");
}
