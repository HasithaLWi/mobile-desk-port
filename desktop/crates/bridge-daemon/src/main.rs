use std::{
    io::{self, Write},
    path::PathBuf,
};

use bridge_daemon::{BridgeDaemon, DaemonConfig};

fn parse_args() -> DaemonConfig {
    let mut cfg = DaemonConfig::default();
    let args: Vec<String> = std::env::args().skip(1).collect();
    let mut i = 0;
    while i < args.len() {
        match args[i].as_str() {
            "--host" if i + 1 < args.len() => {
                cfg.bind_ip = args[i + 1].clone();
                i += 1;
            }
            "--control-port" if i + 1 < args.len() => {
                cfg.control_port = args[i + 1].parse().expect("valid control port");
                i += 1;
            }
            "--udp-port" if i + 1 < args.len() => {
                cfg.udp_port = args[i + 1].parse().expect("valid udp port");
                i += 1;
            }
            "--token" if i + 1 < args.len() => {
                cfg.pairing_token = args[i + 1].clone();
                i += 1;
            }
            "--receive-dir" if i + 1 < args.len() => {
                cfg.receive_dir = Some(PathBuf::from(&args[i + 1]));
                i += 1;
            }
            "--inject-input" => {
                cfg.inject_input = true;
            }
            "--sync-clipboard" => {
                cfg.sync_clipboard = true;
            }
            "--print-ready" => {
                cfg.print_ready = true;
            }
            _ => {}
        }
        i += 1;
    }
    cfg
}

#[tokio::main]
async fn main() {
    let config = parse_args();
    if !config.print_ready {
        println!(
            "DeskBridge Daemon listening on {}:{} / UDP {} (pair token: {}, inject_input={}, sync_clipboard={})",
            config.bind_ip,
            config.control_port,
            config.udp_port,
            config.pairing_token,
            config.inject_input,
            config.sync_clipboard
        );
    }
    let daemon = BridgeDaemon::new(config);
    match daemon.serve_single_session().await {
        Ok(summary) => {
            let json = serde_json::to_string(&summary).expect("serialize summary");
            println!("SUMMARY {json}");
            let _ = io::stdout().flush();
        }
        Err(err) => {
            eprintln!("Session ended with error: {err}");
            std::process::exit(1);
        }
    }
}
