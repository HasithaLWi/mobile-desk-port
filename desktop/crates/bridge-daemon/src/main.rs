use bridge_daemon::{BridgeDaemon, DaemonConfig};

#[tokio::main]
async fn main() {
    let config = DaemonConfig::default();
    println!(
        "DeskBridge Daemon listening on TCP {} / UDP {} (pair token: {})",
        config.control_port, config.udp_port, config.pairing_token
    );
    let daemon = BridgeDaemon::new(config);
    if let Err(err) = daemon.serve_single_session().await {
        eprintln!("Session ended with error: {err}");
    }
}
