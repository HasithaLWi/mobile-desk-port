mod scrcpy_session;

use std::{
    path::PathBuf,
    sync::{
        atomic::{AtomicBool, Ordering},
        Arc,
    },
};

use bridge_daemon::{BridgeDaemon, BridgeSnapshot, DaemonConfig, DesktopStreamControl};
use bridge_mirror::{
    new_live_video_slot, viewport::native::ViewportController, KeymapProfile, LiveVideoSlot,
    ViewportConfig,
};
use bridge_protocol::{format_pairing_uri, pb::NotificationAction};
use bridge_transport::adb::{check_adb_environment, AdbDevice, AdbEnvironmentStatus, AdbManager};
use bridge_win_native::capture::{list_monitors as win_list_monitors, MonitorInfo};
use qrcode::{render::svg, QrCode};
use scrcpy_session::{ScrcpyController, ScrcpyStatus};
use tauri::State;
use tokio::sync::{watch, Mutex, RwLock};

struct AppState {
    daemon: Arc<RwLock<Arc<BridgeDaemon>>>,
    video_slot: LiveVideoSlot,
    viewport: ViewportController,
    scrcpy: ScrcpyController,
    session_running: Arc<AtomicBool>,
    shutdown_tx: Arc<Mutex<Option<watch::Sender<bool>>>>,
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
    if state
        .session_running
        .compare_exchange(false, true, Ordering::SeqCst, Ordering::SeqCst)
        .is_err()
    {
        return Ok("Listening for your phone.".into());
    }

    let mut cfg = DaemonConfig::default();
    cfg.bind_ip = "0.0.0.0".into();
    cfg.advertise_mdns = true;
    cfg.inject_input = inject_input;
    cfg.sync_clipboard = sync_clipboard;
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

    let daemon = Arc::new(BridgeDaemon::with_video_slot(cfg, state.video_slot.clone()));
    *state.daemon.write().await = daemon.clone();
    let (tx, rx) = watch::channel(false);
    *state.shutdown_tx.lock().await = Some(tx);
    let running = state.session_running.clone();
    let shutdown_slot = state.shutdown_tx.clone();

    tauri::async_runtime::spawn(async move {
        if let Err(err) = daemon.serve_forever(rx).await {
            eprintln!("MobiDock listener ended: {err}");
        }
        *shutdown_slot.lock().await = None;
        running.store(false, Ordering::SeqCst);
    });

    Ok("Listening — scan the QR code or tap this PC on MobiDock Android.".into())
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
            // Prefer low-latency scrcpy-server control socket when Pro Mode is active.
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

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    let video_slot = new_live_video_slot();
    let daemon = Arc::new(BridgeDaemon::with_video_slot(
        DaemonConfig::default(),
        video_slot.clone(),
    ));
    tauri::Builder::default()
        .manage(AppState {
            daemon: Arc::new(RwLock::new(daemon)),
            video_slot,
            viewport: ViewportController::new(),
            scrcpy: ScrcpyController::new(),
            session_running: Arc::new(AtomicBool::new(false)),
            shutdown_tx: Arc::new(Mutex::new(None)),
        })
        .invoke_handler(tauri::generate_handler![
            get_bridge_snapshot,
            get_pairing_qr_svg,
            start_daemon_session,
            stop_daemon_session,
            send_notification_action,
            request_biometric_approval,
            set_gyro_to_mouse,
            list_pc_monitors,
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
            launch_native_viewport
        ])
        .run(tauri::generate_context!())
        .expect("error while running MobiDock MobileDesk Bridge");
}
