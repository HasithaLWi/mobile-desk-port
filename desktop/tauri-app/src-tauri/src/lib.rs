use std::sync::Arc;

use bridge_daemon::{BridgeDaemon, BridgeSnapshot, DaemonConfig};
use bridge_mirror::ViewportConfig;
use tauri::State;

struct AppState {
    daemon: Arc<BridgeDaemon>,
}

#[tauri::command]
async fn get_bridge_snapshot(state: State<'_, AppState>) -> Result<BridgeSnapshot, String> {
    Ok(state.daemon.snapshot().await)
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
        .manage(AppState { daemon })
        .invoke_handler(tauri::generate_handler![
            get_bridge_snapshot,
            launch_native_viewport
        ])
        .run(tauri::generate_context!())
        .expect("error while running DeskBridge Tauri application");
}
