use std::{
    path::PathBuf,
    sync::{
        atomic::{AtomicBool, Ordering},
        Arc,
    },
};

use bridge_daemon::{BridgeDaemon, BridgeSnapshot, DaemonConfig};
use bridge_mirror::ViewportConfig;
use bridge_protocol::pb::NotificationAction;
use tauri::State;
use tokio::sync::RwLock;

struct AppState {
    daemon: Arc<RwLock<Arc<BridgeDaemon>>>,
    session_running: Arc<AtomicBool>,
}

#[tauri::command]
async fn get_bridge_snapshot(state: State<'_, AppState>) -> Result<BridgeSnapshot, String> {
    let daemon = state.daemon.read().await.clone();
    Ok(daemon.snapshot().await)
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
        return Ok("Session listener is already active.".into());
    }

    let mut cfg = DaemonConfig::default();
    cfg.bind_ip = "0.0.0.0".into();
    cfg.inject_input = inject_input;
    cfg.sync_clipboard = sync_clipboard;
    cfg.receive_dir = receive_dir
        .filter(|s| !s.trim().is_empty())
        .map(PathBuf::from)
        .or_else(|| {
            std::env::var_os("USERPROFILE")
                .map(|home| PathBuf::from(home).join("Downloads").join("DeskBridge"))
        });

    let daemon = Arc::new(BridgeDaemon::new(cfg));
    *state.daemon.write().await = daemon.clone();
    let running = state.session_running.clone();

    tauri::async_runtime::spawn(async move {
        if let Err(err) = daemon.serve_single_session().await {
            eprintln!("DeskBridge session ended: {err}");
        }
        running.store(false, Ordering::SeqCst);
    });

    Ok("DeskBridge listener started on TCP 47200 / UDP 47201.".into())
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
    Ok("Notification action queued.".into())
}

#[tauri::command]
async fn launch_native_viewport(virtual_display: bool) -> Result<String, String> {
    let mut cfg = ViewportConfig::default();
    cfg.virtual_display = virtual_display;
    std::thread::spawn(move || {
        if let Err(err) = bridge_mirror::viewport::native::run_native_viewport_window(cfg) {
            eprintln!("Native viewport error: {err}");
        }
    });
    Ok("Launched native wgpu viewport window.".to_string())
}

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    let daemon = Arc::new(BridgeDaemon::new(DaemonConfig::default()));
    tauri::Builder::default()
        .manage(AppState {
            daemon: Arc::new(RwLock::new(daemon)),
            session_running: Arc::new(AtomicBool::new(false)),
        })
        .invoke_handler(tauri::generate_handler![
            get_bridge_snapshot,
            start_daemon_session,
            send_notification_action,
            launch_native_viewport
        ])
        .run(tauri::generate_context!())
        .expect("error while running DeskBridge Tauri application");
}
