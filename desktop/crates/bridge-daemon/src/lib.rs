use std::{
    collections::HashMap,
    fs::{self, File},
    io::Write,
    net::SocketAddr,
    path::{Path, PathBuf},
    sync::{
        atomic::{AtomicBool, Ordering},
        Arc,
    },
    time::{Duration, Instant},
};

use bridge_mirror::{
    fit_even_dimensions, new_live_video_slot, H264DesktopEncoder, KeymapProfile, LiveVideoSlot,
    VideoDecoder,
};
use bridge_protocol::{
    format_pairing_uri,
    pb::{
        control_command::Payload as CmdPayload, control_envelope::Body, BiometricAuthRequest,
        ClipboardSync, ControlCommand, FileTransferAck, FileTransferComplete, FileTransferOffer,
        NotificationAction, RemoteInputCommand, StreamKind,
    },
    random_nonce_32, Channel, DeviceIdentity, Frame, InputPacket, InputPacketKind,
    AudioCodec, AudioFrameHeader, AUDIO_HEADER_LEN,
};
use bridge_transport::{
    accept_pairing, bind_control_listener, bind_udp_channel, decode_control, encode_control,
    mdns::{list_local_ipv4s, MdnsAdvertiser},
    read_frame, write_frame, ConnectionKind, DEFAULT_CONTROL_PORT, DEFAULT_UDP_PORT, UDP_AAD,
};
use bridge_win_native::{
    audio_io::{find_default_virtual_mic_name, AudioOutputPlayer, SystemAudioLoopback},
    av::{AudioJitterBuffer, SharedVideoPublisher},
    capture::{new_captured_frame_slot, DesktopCapturer},
    default_clipboard_port, default_input_injector,
};
use bytes::BytesMut;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use tokio::sync::{mpsc, RwLock};

pub const APP_VERSION: &str = env!("CARGO_PKG_VERSION");
const MAX_NOTIFICATIONS: usize = 20;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DaemonConfig {
    pub bind_ip: String,
    pub advertise_mdns: bool,
    pub host_device_id: String,
    pub host_name: String,
    pub control_port: u16,
    pub udp_port: u16,
    pub pairing_token: String,
    pub print_ready: bool,
    pub inject_input: bool,
    pub sync_clipboard: bool,
    pub receive_dir: Option<PathBuf>,
    pub identity_path: Option<PathBuf>,
    pub audio_enabled: bool,
}

impl Default for DaemonConfig {
    fn default() -> Self {
        Self {
            bind_ip: "127.0.0.1".into(),
            advertise_mdns: false,
            host_device_id: "mobidock-win-host".into(),
            host_name: "MobiDock PC".into(),
            control_port: DEFAULT_CONTROL_PORT,
            udp_port: DEFAULT_UDP_PORT,
            pairing_token: "842910".into(),
            print_ready: false,
            inject_input: false,
            sync_clipboard: false,
            receive_dir: None,
            identity_path: None,
            audio_enabled: false,
        }
    }
}

fn load_or_generate_identity(path: Option<&Path>) -> DeviceIdentity {
    if let Some(p) = path {
        if let Ok(bytes) = fs::read(p) {
            if bytes.len() == 32 {
                if let Ok(id) = DeviceIdentity::from_secret_bytes(&bytes) {
                    return id;
                }
            }
        }
        let id = DeviceIdentity::generate();
        if let Some(parent) = p.parent() {
            let _ = fs::create_dir_all(parent);
        }
        let _ = fs::write(p, id.to_secret_bytes());
        return id;
    }
    DeviceIdentity::generate()
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct NotificationEntry {
    pub notification_id: String,
    pub app_name: String,
    pub title: String,
    pub body: String,
    pub posted_at_ms: i64,
    pub actions: Vec<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DesktopStreamControl {
    pub enabled: bool,
    pub monitor_index: usize,
    pub max_long_side: u32,
    pub fps: u32,
    pub bitrate_bps: u32,
}

impl Default for DesktopStreamControl {
    fn default() -> Self {
        Self {
            enabled: false,
            monitor_index: 0,
            max_long_side: 1280,
            fps: 30,
            bitrate_bps: 3_000_000,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AudioSettings {
    pub play_phone_audio: bool,
    pub phone_audio_volume: f32,
    pub mic_output_device: Option<String>,
    pub send_pc_audio: bool,
}

impl Default for AudioSettings {
    fn default() -> Self {
        Self {
            play_phone_audio: true,
            phone_audio_volume: 1.0,
            mic_output_device: None,
            send_pc_audio: true,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct BridgeSnapshot {
    pub version: String,
    pub listening: bool,
    pub host_ips: Vec<String>,
    pub selected_ip: String,
    pub pairing_uri: String,
    pub control_port: u16,
    pub udp_port: u16,
    pub pairing_token: String,
    pub inject_input: bool,
    pub sync_clipboard: bool,
    pub gyro_to_mouse: bool,
    pub mdns_active: bool,
    pub desktop_stream_active: bool,
    pub desktop_frames_sent: u64,
    pub desktop_monitor_index: usize,
    pub connected_device: Option<String>,
    pub connection_kind: Option<ConnectionKind>,
    pub sas_code: Option<String>,
    pub last_disconnect_reason: Option<String>,
    pub last_error: Option<String>,
    pub pings_answered: u64,
    pub udp_packets_received: u64,
    pub udp_packets_rejected: u64,
    pub sensor_packets_received: u64,
    pub last_sensor_sample: Option<[f32; 3]>,
    pub input_injection_errors: u64,
    pub video_frames_received: u64,
    pub decoded_video_frames: u64,
    pub video_decode_errors: u64,
    pub last_video_error: Option<String>,
    pub last_video_resolution: Option<String>,
    pub audio_frames_received: u64,
    pub phone_audio_frames: u64,
    pub pc_audio_frames_sent: u64,
    pub pc_audio_active: bool,
    pub phone_audio_device: Option<String>,
    pub mic_audio_device: Option<String>,
    pub last_audio_error: Option<String>,
    pub audio_samples_buffered: usize,
    pub clipboard_events_received: u64,
    pub last_clipboard_preview: Option<String>,
    pub last_auth_status: Option<String>,
    pub files_verified: u64,
    pub file_bytes_received: u64,
    pub last_saved_file: Option<String>,
    pub files_sent: u64,
    pub file_bytes_sent: u64,
    pub last_sent_file: Option<String>,
    pub last_file_status: Option<String>,
    pub notifications: Vec<NotificationEntry>,
    pub last_input_summary: Option<String>,
    pub active_keymap: String,
}

struct ActiveFileTransfer {
    transfer_id: String,
    expected_size: u64,
    expected_sha256: Vec<u8>,
    received_bytes: u64,
    hasher: Sha256,
    part_path: Option<PathBuf>,
    final_path: Option<PathBuf>,
    file: Option<File>,
}

impl ActiveFileTransfer {
    fn new(
        transfer_id: String,
        file_name: &str,
        expected_size: u64,
        expected_sha256: Vec<u8>,
        receive_dir: Option<&Path>,
    ) -> Result<Self, std::io::Error> {
        let (part_path, final_path, file) = if let Some(dir) = receive_dir {
            fs::create_dir_all(dir)?;
            let safe_name = sanitize_file_name(file_name);
            let final_path = dir.join(&safe_name);
            let part_path = dir.join(format!("{safe_name}.part"));
            let file = File::create(&part_path)?;
            (Some(part_path), Some(final_path), Some(file))
        } else {
            (None, None, None)
        };

        Ok(Self {
            transfer_id,
            expected_size,
            expected_sha256,
            received_bytes: 0,
            hasher: Sha256::new(),
            part_path,
            final_path,
            file,
        })
    }

    fn write_chunk(&mut self, chunk: &[u8]) -> Result<(), std::io::Error> {
        if let Some(ref mut f) = self.file {
            f.write_all(chunk)?;
        }
        self.hasher.update(chunk);
        self.received_bytes += chunk.len() as u64;
        Ok(())
    }

    fn finish(mut self) -> Result<(bool, Vec<u8>, Option<PathBuf>), std::io::Error> {
        if let Some(mut f) = self.file.take() {
            f.flush()?;
        }
        let digest = self.hasher.finalize().to_vec();
        let verified = self.received_bytes == self.expected_size && digest == self.expected_sha256;

        let saved_path = match (self.part_path.take(), self.final_path.take()) {
            (Some(part), Some(dest)) if verified => {
                if dest.exists() {
                    let _ = fs::remove_file(&dest);
                }
                fs::rename(&part, &dest)?;
                Some(dest)
            }
            (Some(part), _) => {
                let _ = fs::remove_file(&part);
                None
            }
            _ => None,
        };

        Ok((verified, digest, saved_path))
    }

    fn abort(mut self) {
        drop(self.file.take());
        if let Some(part) = self.part_path.take() {
            let _ = fs::remove_file(part);
        }
    }
}

/// Strips directory components and unsafe characters to prevent path traversal writes.
pub fn sanitize_file_name(raw: &str) -> String {
    let normalized = raw.replace('\\', "/");
    let leaf = normalized.rsplit('/').next().unwrap_or("");
    let cleaned: String = leaf
        .chars()
        .map(|c| match c {
            '<' | '>' | ':' | '"' | '/' | '\\' | '|' | '?' | '*' | '\0' => '_',
            _ => c,
        })
        .collect();
    let trimmed = cleaned.trim().trim_matches('.');
    if trimmed.is_empty() {
        "received_file.bin".into()
    } else {
        trimmed.to_string()
    }
}

pub struct BridgeDaemon {
    config: DaemonConfig,
    identity: Arc<DeviceIdentity>,
    snapshot: Arc<RwLock<BridgeSnapshot>>,
    keymap: Arc<RwLock<KeymapProfile>>,
    video_slot: LiveVideoSlot,
    gyro_to_mouse: Arc<AtomicBool>,
    action_tx: mpsc::UnboundedSender<NotificationAction>,
    action_rx: tokio::sync::Mutex<Option<mpsc::UnboundedReceiver<NotificationAction>>>,
    auth_tx: mpsc::UnboundedSender<BiometricAuthRequest>,
    auth_rx: tokio::sync::Mutex<Option<mpsc::UnboundedReceiver<BiometricAuthRequest>>>,
    remote_input_tx: mpsc::UnboundedSender<RemoteInputCommand>,
    remote_input_rx: tokio::sync::Mutex<Option<mpsc::UnboundedReceiver<RemoteInputCommand>>>,
    desktop_tx: mpsc::UnboundedSender<DesktopStreamControl>,
    desktop_rx: tokio::sync::Mutex<Option<mpsc::UnboundedReceiver<DesktopStreamControl>>>,
    out_file_tx: mpsc::UnboundedSender<PathBuf>,
    out_file_rx: tokio::sync::Mutex<Option<mpsc::UnboundedReceiver<PathBuf>>>,
    audio_settings_tx: tokio::sync::watch::Sender<AudioSettings>,
}

impl BridgeDaemon {
    pub fn new(config: DaemonConfig) -> Self {
        Self::with_video_slot(config, new_live_video_slot())
    }

    pub fn with_video_slot(config: DaemonConfig, video_slot: LiveVideoSlot) -> Self {
        let keymap = KeymapProfile::default();
        let (action_tx, action_rx) = mpsc::unbounded_channel();
        let (auth_tx, auth_rx) = mpsc::unbounded_channel();
        let (remote_input_tx, remote_input_rx) = mpsc::unbounded_channel();
        let (desktop_tx, desktop_rx) = mpsc::unbounded_channel();
        let (out_file_tx, out_file_rx) = mpsc::unbounded_channel();
        let (audio_settings_tx, _audio_settings_rx) =
            tokio::sync::watch::channel(AudioSettings::default());
        let identity = Arc::new(load_or_generate_identity(config.identity_path.as_deref()));
        let host_ips = list_local_ipv4s();
        let selected_ip = host_ips
            .first()
            .cloned()
            .unwrap_or_else(|| "127.0.0.1".into());
        let pairing_uri = format_pairing_uri(
            &selected_ip,
            config.control_port,
            config.udp_port,
            &config.pairing_token,
            &config.host_name,
        );
        let snapshot = BridgeSnapshot {
            version: APP_VERSION.to_string(),
            listening: false,
            host_ips,
            selected_ip,
            pairing_uri,
            control_port: config.control_port,
            udp_port: config.udp_port,
            pairing_token: config.pairing_token.clone(),
            inject_input: config.inject_input,
            sync_clipboard: config.sync_clipboard,
            active_keymap: keymap.name.clone(),
            ..Default::default()
        };
        Self {
            config,
            identity,
            snapshot: Arc::new(RwLock::new(snapshot)),
            keymap: Arc::new(RwLock::new(keymap)),
            video_slot,
            gyro_to_mouse: Arc::new(AtomicBool::new(false)),
            action_tx,
            action_rx: tokio::sync::Mutex::new(Some(action_rx)),
            auth_tx,
            auth_rx: tokio::sync::Mutex::new(Some(auth_rx)),
            remote_input_tx,
            remote_input_rx: tokio::sync::Mutex::new(Some(remote_input_rx)),
            desktop_tx,
            desktop_rx: tokio::sync::Mutex::new(Some(desktop_rx)),
            out_file_tx,
            out_file_rx: tokio::sync::Mutex::new(Some(out_file_rx)),
            audio_settings_tx,
        }
    }

    pub fn set_audio_settings(&self, settings: AudioSettings) {
        let _ = self.audio_settings_tx.send(settings);
    }

    pub fn video_slot(&self) -> LiveVideoSlot {
        self.video_slot.clone()
    }

    pub async fn snapshot(&self) -> BridgeSnapshot {
        self.snapshot.read().await.clone()
    }

    pub async fn keymap(&self) -> KeymapProfile {
        self.keymap.read().await.clone()
    }

    pub async fn set_gyro_to_mouse(&self, enabled: bool) {
        self.gyro_to_mouse.store(enabled, Ordering::SeqCst);
        self.snapshot.write().await.gyro_to_mouse = enabled;
    }

    pub fn send_notification_action(&self, action: NotificationAction) -> Result<(), String> {
        self.action_tx
            .send(action)
            .map_err(|_| "active session not listening for notification actions".into())
    }

    pub fn send_remote_input(&self, cmd: RemoteInputCommand) -> Result<(), String> {
        self.remote_input_tx
            .send(cmd)
            .map_err(|_| "no active phone session".into())
    }

    pub fn set_desktop_stream(&self, cfg: DesktopStreamControl) -> Result<(), String> {
        self.desktop_tx
            .send(cfg)
            .map_err(|_| "no active phone session".into())
    }

    pub fn send_file_to_phone(&self, path: PathBuf) -> Result<(), String> {
        if !path.is_file() {
            return Err(format!("File not found: {}", path.display()));
        }
        self.out_file_tx
            .send(path)
            .map_err(|_| "no active phone session".into())
    }

    pub async fn request_biometric_approval(&self, action_label: String) -> Result<String, String> {
        let challenge = random_nonce_32();
        let request_id = format!("auth-{}", u32::from_le_bytes(challenge[0..4].try_into().unwrap()));
        self.auth_tx
            .send(BiometricAuthRequest {
                request_id: request_id.clone(),
                action_label,
                challenge: challenge.to_vec(),
            })
            .map_err(|_| "no active paired phone session".to_string())?;
        self.snapshot.write().await.last_auth_status =
            Some("Waiting for phone fingerprint approval...".into());
        Ok(request_id)
    }

    pub async fn serve_single_session(
        &self,
    ) -> Result<BridgeSnapshot, bridge_transport::TransportError> {
        let tcp_addr: SocketAddr = format!("{}:{}", self.config.bind_ip, self.config.control_port)
            .parse()
            .expect("valid bind TCP address");
        let udp_addr: SocketAddr = format!("{}:{}", self.config.bind_ip, self.config.udp_port)
            .parse()
            .expect("valid bind UDP address");

        let listener = bind_control_listener(tcp_addr).await?;
        let udp_socket = bind_udp_channel(udp_addr).await?;
        let bound_control_port = listener.local_addr()?.port();
        let bound_udp_port = udp_socket.local_addr()?.port();

        let selected_ip = {
            let snap = self.snapshot.read().await;
            snap.selected_ip.clone()
        };
        let mdns_guard = if self.config.advertise_mdns {
            MdnsAdvertiser::start(
                &self.config.host_device_id,
                &self.config.host_name,
                bound_control_port,
                bound_udp_port,
                &selected_ip,
                APP_VERSION,
            )
            .ok()
        } else {
            None
        };

        {
            let mut snap = self.snapshot.write().await;
            snap.listening = true;
            snap.mdns_active = mdns_guard.is_some();
            snap.control_port = bound_control_port;
            snap.udp_port = bound_udp_port;
            snap.last_error = None;
            snap.pairing_uri = format_pairing_uri(
                &snap.selected_ip,
                bound_control_port,
                bound_udp_port,
                &self.config.pairing_token,
                &self.config.host_name,
            );
        }

        if self.config.print_ready {
            let ready = serde_json::json!({
                "control_port": bound_control_port,
                "udp_port": bound_udp_port,
                "pairing_token": self.config.pairing_token,
                "version": APP_VERSION,
            });
            println!("READY {ready}");
            let _ = std::io::Write::flush(&mut std::io::stdout());
        }

        let (mut stream, _) = listener.accept().await?;
        let _ = stream.set_nodelay(true);
        let session = tokio::time::timeout(
            Duration::from_secs(15),
            accept_pairing(
                &mut stream,
                &self.identity,
                &self.config.host_device_id,
                &self.config.host_name,
                &self.config.pairing_token,
            ),
        )
        .await
        .map_err(|_| bridge_transport::TransportError::PairingRejected("handshake timed out".into()))??;

        {
            let mut snap = self.snapshot.write().await;
            snap.connected_device = Some(session.peer_device_name.clone());
            snap.connection_kind = Some(ConnectionKind::WifiLan);
            snap.sas_code = Some(session.sas_code.clone());
            snap.last_disconnect_reason = None;
        }

        let mut action_rx = self.action_rx.lock().await.take();
        let mut auth_rx = self.auth_rx.lock().await.take();
        let mut remote_input_rx = self.remote_input_rx.lock().await.take();
        let mut desktop_rx = self.desktop_rx.lock().await.take();
        let mut out_file_rx = self.out_file_rx.lock().await.take();
        let _ = self
            .run_session(
                stream,
                &udp_socket,
                session,
                &mut action_rx,
                &mut auth_rx,
                &mut remote_input_rx,
                &mut desktop_rx,
                &mut out_file_rx,
                false,
                None,
            )
            .await;

        {
            let mut snap = self.snapshot.write().await;
            snap.listening = false;
            snap.mdns_active = false;
        }
        drop(mdns_guard);
        Ok(self.snapshot().await)
    }

    /// Persistent desktop listener: stays listening across disconnects/crashes, detects silent drops
    /// with a 3s heartbeat ping / 12s idle deadline, and clears live peer state immediately on exit.
    pub async fn serve_forever(
        &self,
        mut shutdown_rx: tokio::sync::watch::Receiver<bool>,
    ) -> Result<(), bridge_transport::TransportError> {
        let tcp_addr: SocketAddr = format!("{}:{}", self.config.bind_ip, self.config.control_port)
            .parse()
            .expect("valid bind TCP address");
        let udp_addr: SocketAddr = format!("{}:{}", self.config.bind_ip, self.config.udp_port)
            .parse()
            .expect("valid bind UDP address");

        let listener = match bind_control_listener(tcp_addr).await {
            Ok(l) => l,
            Err(err) => {
                self.snapshot.write().await.last_error = Some(format!("TCP bind failed: {err}"));
                return Err(err);
            }
        };
        let udp_socket = match bind_udp_channel(udp_addr).await {
            Ok(u) => u,
            Err(err) => {
                self.snapshot.write().await.last_error = Some(format!("UDP bind failed: {err}"));
                return Err(err);
            }
        };
        let bound_control_port = listener.local_addr()?.port();
        let bound_udp_port = udp_socket.local_addr()?.port();

        let selected_ip = {
            let snap = self.snapshot.read().await;
            snap.selected_ip.clone()
        };
        let mdns_guard = if self.config.advertise_mdns {
            MdnsAdvertiser::start(
                &self.config.host_device_id,
                &self.config.host_name,
                bound_control_port,
                bound_udp_port,
                &selected_ip,
                APP_VERSION,
            )
            .ok()
        } else {
            None
        };

        {
            let mut snap = self.snapshot.write().await;
            snap.listening = true;
            snap.mdns_active = mdns_guard.is_some();
            snap.control_port = bound_control_port;
            snap.udp_port = bound_udp_port;
            snap.last_error = None;
            snap.pairing_uri = format_pairing_uri(
                &snap.selected_ip,
                bound_control_port,
                bound_udp_port,
                &self.config.pairing_token,
                &self.config.host_name,
            );
        }

        let mut action_rx = self.action_rx.lock().await.take();
        let mut auth_rx = self.auth_rx.lock().await.take();
        let mut remote_input_rx = self.remote_input_rx.lock().await.take();
        let mut desktop_rx = self.desktop_rx.lock().await.take();
        let mut out_file_rx = self.out_file_rx.lock().await.take();

        loop {
            let accept_res = tokio::select! {
                _ = shutdown_rx.changed() => break,
                res = listener.accept() => res,
            };
            let (mut stream, peer_addr) = match accept_res {
                Ok(pair) => pair,
                Err(err) => {
                    self.snapshot.write().await.last_error = Some(format!("Accept error: {err}"));
                    tokio::time::sleep(Duration::from_millis(200)).await;
                    continue;
                }
            };
            let _ = stream.set_nodelay(true);

            let pair_res = tokio::time::timeout(
                Duration::from_secs(10),
                accept_pairing(
                    &mut stream,
                    &self.identity,
                    &self.config.host_device_id,
                    &self.config.host_name,
                    &self.config.pairing_token,
                ),
            )
            .await;

            let session = match pair_res {
                Ok(Ok(s)) => s,
                Ok(Err(err)) => {
                    let mut snap = self.snapshot.write().await;
                    snap.last_disconnect_reason =
                        Some(format!("Pairing attempt from {peer_addr} failed: {err}"));
                    continue;
                }
                Err(_) => {
                    let mut snap = self.snapshot.write().await;
                    snap.last_disconnect_reason = Some(format!(
                        "Pairing attempt from {peer_addr} timed out — waiting to reconnect."
                    ));
                    continue;
                }
            };

            let device_name = session.peer_device_name.clone();
            {
                let mut snap = self.snapshot.write().await;
                snap.connected_device = Some(device_name.clone());
                snap.connection_kind = Some(ConnectionKind::WifiLan);
                snap.sas_code = Some(session.sas_code.clone());
                snap.last_disconnect_reason = None;
                snap.last_error = None;
            }

            let reason = self
                .run_session(
                    stream,
                    &udp_socket,
                    session,
                    &mut action_rx,
                    &mut auth_rx,
                    &mut remote_input_rx,
                    &mut desktop_rx,
                    &mut out_file_rx,
                    true,
                    Some(&mut shutdown_rx),
                )
                .await;

            {
                let mut snap = self.snapshot.write().await;
                snap.connected_device = None;
                snap.connection_kind = None;
                snap.sas_code = None;
                snap.desktop_stream_active = false;
                snap.last_disconnect_reason = Some(format!(
                    "{device_name} {reason} — ready to reconnect."
                ));
            }

            if *shutdown_rx.borrow() {
                break;
            }
        }

        drop(mdns_guard);
        let mut snap = self.snapshot.write().await;
        snap.listening = false;
        snap.mdns_active = false;
        snap.connected_device = None;
        snap.connection_kind = None;
        snap.sas_code = None;
        Ok(())
    }

    #[allow(clippy::too_many_arguments)]
    async fn run_session(
        &self,
        mut stream: tokio::net::TcpStream,
        udp_socket: &tokio::net::UdpSocket,
        mut session: bridge_transport::PairedSession,
        action_rx: &mut Option<mpsc::UnboundedReceiver<NotificationAction>>,
        auth_rx: &mut Option<mpsc::UnboundedReceiver<BiometricAuthRequest>>,
        remote_input_rx: &mut Option<mpsc::UnboundedReceiver<RemoteInputCommand>>,
        desktop_rx: &mut Option<mpsc::UnboundedReceiver<DesktopStreamControl>>,
        out_file_rx: &mut Option<mpsc::UnboundedReceiver<PathBuf>>,
        enable_host_heartbeat: bool,
        mut shutdown_rx: Option<&mut tokio::sync::watch::Receiver<bool>>,
    ) -> String {
        let mut injector = default_input_injector(self.config.inject_input);
        let clipboard = default_clipboard_port(self.config.sync_clipboard);
        let mut video_shm = SharedVideoPublisher::open_default();
        // Dedicated OS thread for H.264/JPEG decoding so control input & heartbeats never stall.
        let (vid_tx, vid_rx) = std::sync::mpsc::sync_channel::<Vec<u8>>(32);
        let vid_slot_worker = self.video_slot.clone();
        let vid_snap_worker = self.snapshot.clone();
        let vid_worker = std::thread::Builder::new()
            .name("mobidock-video-decode".into())
            .spawn(move || {
                let mut decoder = VideoDecoder::new();
                let mut video_seq = 0u64;
                while let Ok(raw) = vid_rx.recv() {
                    match decoder.decode_payload(&raw) {
                        Ok(Some((hdr, nv12))) => {
                            video_seq += 1;
                            let _ = video_shm.publish_nv12(
                                nv12.width,
                                nv12.height,
                                &nv12.y_plane,
                                &nv12.uv_plane,
                                hdr.pts_us,
                            );
                            let res = format!("{}x{}", nv12.width, nv12.height);
                            if let Ok(mut guard) = vid_slot_worker.lock() {
                                *guard = Some((video_seq, nv12));
                            }
                            if let Ok(mut snap) = vid_snap_worker.try_write() {
                                snap.decoded_video_frames += 1;
                                snap.last_video_resolution = Some(res);
                            }
                        }
                        Ok(None) => {}
                        Err(err) => {
                            if let Ok(mut snap) = vid_snap_worker.try_write() {
                                snap.video_decode_errors += 1;
                                snap.last_video_error = Some(err);
                            }
                        }
                    }
                }
            })
            .ok();
        let mut audio_jitter = AudioJitterBuffer::new(48_000, 1, 60);
        let mut audio_settings_rx = self.audio_settings_tx.subscribe();
        let mut audio_cfg = audio_settings_rx.borrow().clone();
        let mut phone_speaker_player: Option<AudioOutputPlayer> = None;
        let mut phone_mic_player: Option<AudioOutputPlayer> = None;
        let mut phone_mic_target: Option<String> = None;
        let mut pc_audio_requested = audio_cfg.send_pc_audio;
        let mut pc_loopback: Option<SystemAudioLoopback> = None;
        let mut pc_audio_rx: Option<mpsc::Receiver<Vec<u8>>> = None;
        let mut pc_audio_out_seq = 0u32;
        let mut last_clip_seq = clipboard.sequence_number();
        let mut last_written_clip: Option<String> = None;
        let mut clip_tick = tokio::time::interval(Duration::from_millis(400));
        let mut heartbeat_tick = tokio::time::interval(Duration::from_secs(3));
        heartbeat_tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
        let mut desktop_tick = tokio::time::interval(Duration::from_millis(33));
        desktop_tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
        let mut desktop_cfg = DesktopStreamControl::default();
        let mut desktop_capturer: Option<DesktopCapturer> = None;
        let desktop_slot = new_captured_frame_slot();
        let mut desktop_encoder: Option<H264DesktopEncoder> = None;
        let mut desktop_last_seq = 0u64;
        let mut desktop_out_seq = 0u32;
        let mut desktop_last_kf = Instant::now();
        let mut last_activity = Instant::now();
        let mut pending_challenges: HashMap<String, Vec<u8>> = HashMap::new();

        let mut tcp_buf = BytesMut::with_capacity(64 * 1024);
        let mut udp_buf = [0u8; 4096];
        let mut seq = 10u32;
        let mut clip_out_seq = 1u64;
        let mut active_transfer: Option<ActiveFileTransfer> = None;
        let mut pending_out_file: Option<(String, PathBuf, String, u64)> = None;

        let disconnect_reason = loop {
            tokio::select! {
                _ = async {
                    match shutdown_rx.as_mut() {
                        Some(rx) => { let _ = rx.changed().await; }
                        None => std::future::pending::<()>().await,
                    }
                } => {
                    break "disconnected (listener stopped)".to_string();
                }
                res = read_frame(&mut stream, &mut tcp_buf) => {
                    let frame = match res {
                        Ok(f) => {
                            last_activity = Instant::now();
                            f
                        }
                        Err(bridge_transport::TransportError::Closed) => {
                            break "disconnected".to_string();
                        }
                        Err(e) => {
                            break format!("disconnected ({e})");
                        }
                    };
                    match frame.header.channel {
                        Channel::Control => {
                            let env = match decode_control(&frame) {
                                Ok(env) => env,
                                Err(e) => break format!("protocol error ({e})"),
                            };
                            match env.body {
                                Some(Body::Command(cmd)) => {
                                    match cmd.payload {
                                        Some(CmdPayload::PingTimestampUs(ts)) => {
                                            seq += 1;
                                            let pong = ControlCommand {
                                                payload: Some(CmdPayload::PongTimestampUs(ts)),
                                            };
                                            match encode_control(seq, Body::Command(pong)) {
                                                Ok(out) => {
                                                    if let Err(e) = write_frame(&mut stream, &out).await {
                                                        break format!("connection lost ({e})");
                                                    }
                                                }
                                                Err(e) => break format!("encode error ({e})"),
                                            }
                                            self.snapshot.write().await.pings_answered += 1;
                                        }
                                        Some(CmdPayload::StartStream(sc))
                                            if sc.kind == StreamKind::PcDesktop as i32 =>
                                        {
                                            desktop_cfg = DesktopStreamControl {
                                                enabled: true,
                                                monitor_index: desktop_cfg.monitor_index,
                                                max_long_side: sc.width.max(sc.height).max(480),
                                                fps: sc.fps.clamp(10, 60),
                                                bitrate_bps: sc.bitrate_bps.clamp(500_000, 12_000_000),
                                            };
                                            desktop_encoder = None;
                                            desktop_last_seq = 0;
                                            desktop_capturer = None;
                                            match DesktopCapturer::start(
                                                desktop_cfg.monitor_index,
                                                desktop_cfg.fps,
                                                desktop_slot.clone(),
                                            ) {
                                                Ok(cap) => {
                                                    desktop_capturer = Some(cap);
                                                    let mut snap = self.snapshot.write().await;
                                                    snap.desktop_stream_active = true;
                                                    snap.last_error = None;
                                                }
                                                Err(err) => {
                                                    let mut snap = self.snapshot.write().await;
                                                    snap.desktop_stream_active = false;
                                                    snap.last_error = Some(err);
                                                }
                                            }
                                            if self.config.audio_enabled && pc_audio_requested && pc_loopback.is_none() {
                                                match SystemAudioLoopback::start() {
                                                    Ok((lb, std_rx)) => {
                                                        let (atx, arx) = mpsc::channel::<Vec<u8>>(16);
                                                        std::thread::Builder::new()
                                                            .name("mobidock-pc-audio".into())
                                                            .spawn(move || {
                                                                while let Ok(pkt) = std_rx.recv() {
                                                                    if atx.blocking_send(pkt).is_err() {
                                                                        break;
                                                                    }
                                                                }
                                                            })
                                                            .ok();
                                                        pc_loopback = Some(lb);
                                                        pc_audio_rx = Some(arx);
                                                        let mut snap = self.snapshot.write().await;
                                                        snap.pc_audio_active = true;
                                                        snap.last_audio_error = None;
                                                    }
                                                    Err(err) => {
                                                        let mut snap = self.snapshot.write().await;
                                                        snap.pc_audio_active = false;
                                                        snap.last_audio_error = Some(err);
                                                    }
                                                }
                                            }
                                        }
                                        Some(CmdPayload::StopStream(kind))
                                            if kind == StreamKind::PcDesktop as i32 =>
                                        {
                                            desktop_cfg.enabled = false;
                                            desktop_capturer = None;
                                            desktop_encoder = None;
                                            pc_loopback = None;
                                            pc_audio_rx = None;
                                            let mut snap = self.snapshot.write().await;
                                            snap.desktop_stream_active = false;
                                            snap.pc_audio_active = false;
                                        }
                                        Some(CmdPayload::StartStream(sc))
                                            if sc.kind == StreamKind::SystemAudio as i32 =>
                                        {
                                            pc_audio_requested = true;
                                            if self.config.audio_enabled && pc_loopback.is_none() {
                                                match SystemAudioLoopback::start() {
                                                    Ok((lb, std_rx)) => {
                                                        let (atx, arx) = mpsc::channel::<Vec<u8>>(16);
                                                        std::thread::Builder::new()
                                                            .name("mobidock-pc-audio".into())
                                                            .spawn(move || {
                                                                while let Ok(pkt) = std_rx.recv() {
                                                                    if atx.blocking_send(pkt).is_err() {
                                                                        break;
                                                                    }
                                                                }
                                                            })
                                                            .ok();
                                                        pc_loopback = Some(lb);
                                                        pc_audio_rx = Some(arx);
                                                        let mut snap = self.snapshot.write().await;
                                                        snap.pc_audio_active = true;
                                                        snap.last_audio_error = None;
                                                    }
                                                    Err(err) => {
                                                        let mut snap = self.snapshot.write().await;
                                                        snap.pc_audio_active = false;
                                                        snap.last_audio_error = Some(err);
                                                    }
                                                }
                                            }
                                        }
                                        Some(CmdPayload::StopStream(kind))
                                            if kind == StreamKind::SystemAudio as i32 =>
                                        {
                                            pc_audio_requested = false;
                                            pc_loopback = None;
                                            pc_audio_rx = None;
                                            self.snapshot.write().await.pc_audio_active = false;
                                        }
                                        _ => {}
                                    }
                                }
                                Some(Body::Clipboard(clip)) => {
                                    let preview = String::from_utf8_lossy(&clip.data)
                                        .chars()
                                        .take(120)
                                        .collect::<String>();
                                    if self.config.sync_clipboard && clip.mime_type.starts_with("text/") {
                                        let text = String::from_utf8_lossy(&clip.data).into_owned();
                                        if clipboard.write_text(&text).is_ok() {
                                            last_clip_seq = clipboard.sequence_number();
                                            last_written_clip = Some(text);
                                        }
                                    }
                                    let mut snap = self.snapshot.write().await;
                                    snap.clipboard_events_received += 1;
                                    snap.last_clipboard_preview = Some(preview);
                                }
                                Some(Body::Notification(ev)) => {
                                    let mut snap = self.snapshot.write().await;
                                    snap.notifications.retain(|n| n.notification_id != ev.notification_id);
                                    if !ev.dismissed {
                                        snap.notifications.insert(
                                            0,
                                            NotificationEntry {
                                                notification_id: ev.notification_id,
                                                app_name: ev.app_name,
                                                title: ev.title,
                                                body: ev.body,
                                                posted_at_ms: ev.posted_at_ms,
                                                actions: ev.actions,
                                            },
                                        );
                                        snap.notifications.truncate(MAX_NOTIFICATIONS);
                                    }
                                }
                                Some(Body::AuthResponse(resp)) => {
                                    let status = if let Some(challenge) = pending_challenges.remove(&resp.request_id) {
                                        if !resp.approved {
                                            format!("Denied: {}", if resp.error_message.is_empty() { "cancelled on phone" } else { &resp.error_message })
                                        } else if DeviceIdentity::verify_spki(
                                            &session.peer_identity_spki,
                                            &challenge,
                                            &resp.signature,
                                        ).is_ok() {
                                            "Approved & verified by phone lock".into()
                                        } else {
                                            "Rejected: invalid device signature".into()
                                        }
                                    } else {
                                        "Ignored unknown approval response".into()
                                    };
                                    self.snapshot.write().await.last_auth_status = Some(status);
                                }
                                Some(Body::FileOffer(offer)) => {
                                    let transfer_id = offer.transfer_id.clone();
                                    let init = ActiveFileTransfer::new(
                                        transfer_id.clone(),
                                        &offer.file_name,
                                        offer.file_size,
                                        offer.sha256,
                                        self.config.receive_dir.as_deref(),
                                    );
                                    seq += 1;
                                    let ack = match init {
                                        Ok(transfer) => {
                                            if let Some(prev) = active_transfer.take() {
                                                prev.abort();
                                            }
                                            active_transfer = Some(transfer);
                                            FileTransferAck {
                                                transfer_id,
                                                accepted: true,
                                                resume_offset: 0,
                                                reason: "ok".into(),
                                            }
                                        }
                                        Err(err) => FileTransferAck {
                                            transfer_id,
                                            accepted: false,
                                            resume_offset: 0,
                                            reason: err.to_string(),
                                        },
                                    };
                                    match encode_control(seq, Body::FileAck(ack)) {
                                        Ok(out) => {
                                            if let Err(e) = write_frame(&mut stream, &out).await {
                                                break format!("connection lost ({e})");
                                            }
                                        }
                                        Err(e) => break format!("encode error ({e})"),
                                    }
                                }
                                Some(Body::FileAck(ack)) => {
                                    if let Some((tid, path, file_name, size)) = pending_out_file.take() {
                                        if tid != ack.transfer_id || !ack.accepted {
                                            self.snapshot.write().await.last_file_status = Some(
                                                format!("Phone rejected {file_name}: {}", ack.reason),
                                            );
                                        } else {
                                            self.snapshot.write().await.last_file_status = Some(
                                                format!("Sending {file_name} ({size} B)..."),
                                            );
                                            if let Ok(mut file) = fs::File::open(&path) {
                                                use std::io::Read;
                                                let mut buf = vec![0u8; 32 * 1024];
                                                let mut chunk_seq = 1u32;
                                                let mut send_ok = true;
                                                loop {
                                                    let n = match file.read(&mut buf) {
                                                        Ok(0) => break,
                                                        Ok(n) => n,
                                                        Err(err) => {
                                                            self.snapshot.write().await.last_file_status =
                                                                Some(format!("Read error: {err}"));
                                                            send_ok = false;
                                                            break;
                                                        }
                                                    };
                                                    if let Ok(data_frame) = Frame::new(
                                                        Channel::Data,
                                                        1,
                                                        chunk_seq,
                                                        buf[..n].to_vec(),
                                                    ) {
                                                        if write_frame(&mut stream, &data_frame).await.is_err() {
                                                            send_ok = false;
                                                            break;
                                                        }
                                                    }
                                                    chunk_seq = chunk_seq.wrapping_add(1);
                                                    tokio::task::yield_now().await;
                                                }
                                                if send_ok {
                                                    pending_out_file = Some((tid, path, file_name, size));
                                                }
                                            }
                                        }
                                    }
                                }
                                Some(Body::FileComplete(done)) => {
                                    let file_name = pending_out_file
                                        .take()
                                        .map(|(_, _, n, _)| n)
                                        .unwrap_or_else(|| "file".into());
                                    let mut snap = self.snapshot.write().await;
                                    if done.verified {
                                        snap.files_sent += 1;
                                        snap.file_bytes_sent += done.bytes_received;
                                        snap.last_sent_file = Some(file_name.clone());
                                        snap.last_file_status = Some(format!(
                                            "Sent {file_name} ({} B verified)",
                                            done.bytes_received
                                        ));
                                    } else {
                                        snap.last_file_status =
                                            Some(format!("Phone verification failed for {file_name}."));
                                    }
                                }
                                _ => {}
                            }
                        }
                        Channel::Data => {
                            if let Some(ref mut transfer) = active_transfer {
                                if let Err(e) = transfer.write_chunk(&frame.payload) {
                                    if let Some(failed) = active_transfer.take() {
                                        failed.abort();
                                    }
                                    break format!("file write failed ({e})");
                                }
                                self.snapshot.write().await.file_bytes_received += frame.payload.len() as u64;

                                if transfer.received_bytes >= transfer.expected_size {
                                    let transfer = active_transfer.take().unwrap();
                                    let tid = transfer.transfer_id.clone();
                                    let recv_bytes = transfer.received_bytes;
                                    let (verified, digest, saved_path) = match transfer.finish() {
                                        Ok(res) => res,
                                        Err(e) => break format!("file finish failed ({e})"),
                                    };
                                    {
                                        let mut snap = self.snapshot.write().await;
                                        if verified {
                                            snap.files_verified += 1;
                                        }
                                        snap.last_saved_file = saved_path
                                            .as_ref()
                                            .map(|p| p.display().to_string());
                                    }
                                    seq += 1;
                                    let complete = FileTransferComplete {
                                        transfer_id: tid,
                                        verified,
                                        bytes_received: recv_bytes,
                                        sha256: digest,
                                    };
                                    match encode_control(seq, Body::FileComplete(complete)) {
                                        Ok(out) => {
                                            if let Err(e) = write_frame(&mut stream, &out).await {
                                                break format!("connection lost ({e})");
                                            }
                                        }
                                        Err(e) => break format!("encode error ({e})"),
                                    }
                                }
                            }
                        }
                        Channel::Video => {
                            {
                                let mut snap = self.snapshot.write().await;
                                snap.video_frames_received += 1;
                            }
                            // Non-blocking enqueue to decoder thread; never stalls RemoteInput or heartbeats.
                            let _ = vid_tx.try_send(frame.payload.to_vec());
                        }
                        Channel::Audio => {
                            let stream_id = frame.header.stream_id;
                            let mut snap = self.snapshot.write().await;
                            snap.audio_frames_received += 1;
                            if stream_id == 3 {
                                snap.phone_audio_frames += 1;
                            }
                            if frame.payload.len() > AUDIO_HEADER_LEN {
                                if let Ok(hdr) = AudioFrameHeader::decode(&frame.payload) {
                                    if hdr.codec == AudioCodec::Pcm16Le {
                                        let pcm = &frame.payload[AUDIO_HEADER_LEN..];
                                        if stream_id == 3 {
                                            // Phone media/system audio -> PC speakers (default ON when audio_enabled).
                                            if self.config.audio_enabled && audio_cfg.play_phone_audio {
                                                let ch = hdr.channels.clamp(1, 2);
                                                let sr = hdr.sample_rate_hz.max(8_000) as u32;
                                                let need_new = phone_speaker_player
                                                    .as_ref()
                                                    .map(|p| !p.matches_format(sr, ch))
                                                    .unwrap_or(true);
                                                if need_new {
                                                    match AudioOutputPlayer::start(None, sr, ch, 80) {
                                                        Ok(player) => {
                                                            player.set_volume(audio_cfg.phone_audio_volume);
                                                            snap.phone_audio_device = Some(player.device_name.clone());
                                                            snap.last_audio_error = None;
                                                            phone_speaker_player = Some(player);
                                                        }
                                                        Err(err) => {
                                                            snap.last_audio_error = Some(err);
                                                        }
                                                    }
                                                }
                                                if let Some(ref player) = phone_speaker_player {
                                                    player.set_muted(false);
                                                    player.set_volume(audio_cfg.phone_audio_volume);
                                                    snap.audio_samples_buffered = player.push_pcm16_le(pcm);
                                                }
                                            }
                                        } else {
                                            // Phone mic -> selected device or auto virtual mic cable (never speakers unless explicitly picked).
                                            audio_jitter.push_pcm16_le(pcm);
                                            snap.audio_samples_buffered = audio_jitter.buffered_samples();
                                            if self.config.audio_enabled {
                                                let target_opt = audio_cfg
                                                    .mic_output_device
                                                    .clone()
                                                    .filter(|s| !s.trim().is_empty())
                                                    .or_else(find_default_virtual_mic_name);
                                                if let Some(target_name) = target_opt {
                                                    let ch = hdr.channels.clamp(1, 2);
                                                    let sr = hdr.sample_rate_hz.max(8_000) as u32;
                                                    let need_new = phone_mic_target.as_deref() != Some(target_name.as_str())
                                                        || phone_mic_player
                                                            .as_ref()
                                                            .map(|p| !p.matches_format(sr, ch))
                                                            .unwrap_or(true);
                                                    if need_new {
                                                        match AudioOutputPlayer::start(Some(&target_name), sr, ch, 60) {
                                                            Ok(player) => {
                                                                snap.mic_audio_device = Some(player.device_name.clone());
                                                                phone_mic_target = Some(target_name);
                                                                phone_mic_player = Some(player);
                                                            }
                                                            Err(err) => {
                                                                snap.last_audio_error = Some(err);
                                                            }
                                                        }
                                                    }
                                                    if let Some(ref player) = phone_mic_player {
                                                        let _ = player.push_pcm16_le(pcm);
                                                    }
                                                } else {
                                                    phone_mic_player = None;
                                                    phone_mic_target = None;
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        _ => {}
                    }
                }
                res = udp_socket.recv_from(&mut udp_buf) => {
                    let (len, _) = match res {
                        Ok(pair) => pair,
                        Err(_) => continue,
                    };
                    match session.udp_cipher.open(UDP_AAD, &udp_buf[..len]) {
                        Ok(plain) => {
                            last_activity = Instant::now();
                            let mut view = BytesMut::from(plain.as_slice());
                            if let Ok(Some(Frame { header, payload })) = Frame::try_decode(&mut view) {
                                if matches!(header.channel, Channel::Input | Channel::Sensors)
                                    && payload.len() == 24
                                {
                                    if let Ok(pkt) = InputPacket::decode(&payload) {
                                        let inject_err = if header.channel == Channel::Input {
                                            injector.inject(&pkt).is_err()
                                        } else if self.gyro_to_mouse.load(Ordering::SeqCst) {
                                            let mouse_pkt = InputPacket {
                                                kind: InputPacketKind::MouseMoveRelative,
                                                pointer_id: 0,
                                                buttons: 0,
                                                x: pkt.y * 8.0,
                                                y: pkt.x * 8.0,
                                                aux_a: 0.0,
                                                aux_b: 0.0,
                                                code: 0,
                                            };
                                            injector.inject(&mouse_pkt).is_err()
                                        } else {
                                            false
                                        };
                                        let mut snap = self.snapshot.write().await;
                                        snap.udp_packets_received += 1;
                                        if header.channel == Channel::Sensors {
                                            snap.sensor_packets_received += 1;
                                            snap.last_sensor_sample = Some([pkt.x, pkt.y, pkt.aux_a]);
                                        }
                                        if inject_err {
                                            snap.input_injection_errors += 1;
                                        }
                                        snap.last_input_summary = Some(format!(
                                            "{:?} x={:.2} y={:.2} btn={}",
                                            pkt.kind, pkt.x, pkt.y, pkt.buttons
                                        ));
                                    }
                                }
                            }
                        }
                        Err(_) => {
                            self.snapshot.write().await.udp_packets_rejected += 1;
                        }
                    }
                }
                _ = heartbeat_tick.tick(), if enable_host_heartbeat => {
                    if last_activity.elapsed() > Duration::from_secs(12) {
                        break "timed out (no response)".to_string();
                    }
                    seq += 1;
                    let now_us = std::time::SystemTime::now()
                        .duration_since(std::time::UNIX_EPOCH)
                        .map(|d| d.as_micros() as u64)
                        .unwrap_or(0);
                    let ping = ControlCommand {
                        payload: Some(CmdPayload::PingTimestampUs(now_us)),
                    };
                    match encode_control(seq, Body::Command(ping)) {
                        Ok(out) => {
                            if let Err(e) = write_frame(&mut stream, &out).await {
                                break format!("connection lost ({e})");
                            }
                        }
                        Err(e) => break format!("heartbeat encode error ({e})"),
                    }
                }
                _ = clip_tick.tick(), if self.config.sync_clipboard => {
                    let cur_seq = clipboard.sequence_number();
                    if cur_seq != last_clip_seq {
                        last_clip_seq = cur_seq;
                        if let Ok(Some(text)) = clipboard.read_text() {
                            if last_written_clip.as_deref() != Some(text.as_str()) {
                                seq += 1;
                                clip_out_seq += 1;
                                let sync = ClipboardSync {
                                    mime_type: "text/plain".into(),
                                    data: text.into_bytes(),
                                    sequence: clip_out_seq,
                                    source_device_id: self.config.host_device_id.clone(),
                                };
                                if let Ok(out) = encode_control(seq, Body::Clipboard(sync)) {
                                    if let Err(e) = write_frame(&mut stream, &out).await {
                                        break format!("connection lost ({e})");
                                    }
                                }
                            }
                        }
                    }
                }
                Some(action) = async {
                    match action_rx.as_mut() {
                        Some(rx) => rx.recv().await,
                        None => std::future::pending().await,
                    }
                } => {
                    seq += 1;
                    if let Ok(out) = encode_control(seq, Body::NotificationAction(action)) {
                        if let Err(e) = write_frame(&mut stream, &out).await {
                            break format!("connection lost ({e})");
                        }
                    }
                }
                Some(auth_req) = async {
                    match auth_rx.as_mut() {
                        Some(rx) => rx.recv().await,
                        None => std::future::pending().await,
                    }
                } => {
                    pending_challenges.insert(auth_req.request_id.clone(), auth_req.challenge.clone());
                    seq += 1;
                    if let Ok(out) = encode_control(seq, Body::AuthRequest(auth_req)) {
                        if let Err(e) = write_frame(&mut stream, &out).await {
                            break format!("connection lost ({e})");
                        }
                    }
                }
                Some(remote_cmd) = async {
                    match remote_input_rx.as_mut() {
                        Some(rx) => rx.recv().await,
                        None => std::future::pending().await,
                    }
                } => {
                    seq += 1;
                    if let Ok(out) = encode_control(seq, Body::RemoteInput(remote_cmd)) {
                        if let Err(e) = write_frame(&mut stream, &out).await {
                            break format!("connection lost ({e})");
                        }
                    }
                }
                Ok(()) = audio_settings_rx.changed() => {
                    audio_cfg = audio_settings_rx.borrow().clone();
                    pc_audio_requested = audio_cfg.send_pc_audio;
                    if let Some(ref player) = phone_speaker_player {
                        player.set_muted(!audio_cfg.play_phone_audio);
                        player.set_volume(audio_cfg.phone_audio_volume);
                    }
                    if !audio_cfg.play_phone_audio {
                        phone_speaker_player = None;
                    }
                    if audio_cfg.mic_output_device.as_deref() != phone_mic_target.as_deref() {
                        phone_mic_player = None;
                        phone_mic_target = None;
                    }
                    let want_loopback = self.config.audio_enabled && desktop_cfg.enabled && pc_audio_requested;
                    if want_loopback && pc_loopback.is_none() {
                        match SystemAudioLoopback::start() {
                            Ok((lb, std_rx)) => {
                                let (atx, arx) = mpsc::channel::<Vec<u8>>(16);
                                std::thread::Builder::new()
                                    .name("mobidock-pc-audio".into())
                                    .spawn(move || {
                                        while let Ok(pkt) = std_rx.recv() {
                                            if atx.blocking_send(pkt).is_err() {
                                                break;
                                            }
                                        }
                                    })
                                    .ok();
                                pc_loopback = Some(lb);
                                pc_audio_rx = Some(arx);
                                let mut snap = self.snapshot.write().await;
                                snap.pc_audio_active = true;
                                snap.last_audio_error = None;
                            }
                            Err(err) => {
                                let mut snap = self.snapshot.write().await;
                                snap.pc_audio_active = false;
                                snap.last_audio_error = Some(err);
                            }
                        }
                    } else if !want_loopback {
                        pc_loopback = None;
                        pc_audio_rx = None;
                        self.snapshot.write().await.pc_audio_active = false;
                    }
                }
                Some(pcm_chunk) = async {
                    match pc_audio_rx.as_mut() {
                        Some(rx) => rx.recv().await,
                        None => std::future::pending().await,
                    }
                } => {
                    let pts_us = std::time::SystemTime::now()
                        .duration_since(std::time::UNIX_EPOCH)
                        .map(|d| d.as_micros() as u64)
                        .unwrap_or(0);
                    let hdr = AudioFrameHeader {
                        codec: AudioCodec::Pcm16Le,
                        channels: 2,
                        sample_rate_hz: 48_000,
                        pts_us,
                    };
                    let mut payload = Vec::with_capacity(AUDIO_HEADER_LEN + pcm_chunk.len());
                    payload.extend_from_slice(&hdr.encode());
                    payload.extend_from_slice(&pcm_chunk);
                    pc_audio_out_seq = pc_audio_out_seq.wrapping_add(1);
                    if let Ok(frame) = Frame::new(Channel::Audio, 3, pc_audio_out_seq, payload) {
                        if let Err(e) = write_frame(&mut stream, &frame).await {
                            break format!("connection lost ({e})");
                        }
                        self.snapshot.write().await.pc_audio_frames_sent += 1;
                    }
                }
                Some(next_cfg) = async {
                    match desktop_rx.as_mut() {
                        Some(rx) => rx.recv().await,
                        None => std::future::pending().await,
                    }
                } => {
                    desktop_cfg = next_cfg;
                    desktop_capturer = None;
                    desktop_encoder = None;
                    desktop_last_seq = 0;
                    if desktop_cfg.enabled {
                        match DesktopCapturer::start(
                            desktop_cfg.monitor_index,
                            desktop_cfg.fps,
                            desktop_slot.clone(),
                        ) {
                            Ok(cap) => {
                                desktop_capturer = Some(cap);
                                let mut snap = self.snapshot.write().await;
                                snap.desktop_stream_active = true;
                                snap.desktop_monitor_index = desktop_cfg.monitor_index;
                                snap.last_error = None;
                            }
                            Err(err) => {
                                let mut snap = self.snapshot.write().await;
                                snap.desktop_stream_active = false;
                                snap.last_error = Some(err);
                            }
                        }
                        if self.config.audio_enabled && pc_audio_requested && pc_loopback.is_none() {
                            match SystemAudioLoopback::start() {
                                Ok((lb, std_rx)) => {
                                    let (atx, arx) = mpsc::channel::<Vec<u8>>(16);
                                    std::thread::Builder::new()
                                        .name("mobidock-pc-audio".into())
                                        .spawn(move || {
                                            while let Ok(pkt) = std_rx.recv() {
                                                if atx.blocking_send(pkt).is_err() {
                                                    break;
                                                }
                                            }
                                        })
                                        .ok();
                                    pc_loopback = Some(lb);
                                    pc_audio_rx = Some(arx);
                                    let mut snap = self.snapshot.write().await;
                                    snap.pc_audio_active = true;
                                    snap.last_audio_error = None;
                                }
                                Err(err) => {
                                    let mut snap = self.snapshot.write().await;
                                    snap.pc_audio_active = false;
                                    snap.last_audio_error = Some(err);
                                }
                            }
                        }
                    } else {
                        pc_loopback = None;
                        pc_audio_rx = None;
                        let mut snap = self.snapshot.write().await;
                        snap.desktop_stream_active = false;
                        snap.pc_audio_active = false;
                    }
                }
                Some(out_path) = async {
                    match out_file_rx.as_mut() {
                        Some(rx) => rx.recv().await,
                        None => std::future::pending().await,
                    }
                } => {
                    let path_clone = out_path.clone();
                    let prep = tokio::task::spawn_blocking(move || -> Result<(String, u64, Vec<u8>), String> {
                        use std::io::Read;
                        let mut f = fs::File::open(&path_clone).map_err(|e| e.to_string())?;
                        let mut hasher = Sha256::new();
                        let mut buf = vec![0u8; 32 * 1024];
                        let mut size = 0u64;
                        loop {
                            let n = f.read(&mut buf).map_err(|e| e.to_string())?;
                            if n == 0 {
                                break;
                            }
                            hasher.update(&buf[..n]);
                            size += n as u64;
                        }
                        if size == 0 {
                            return Err("Cannot send an empty (0-byte) file.".into());
                        }
                        let file_name = path_clone
                            .file_name()
                            .and_then(|s| s.to_str())
                            .map(sanitize_file_name)
                            .unwrap_or_else(|| "shared_file.bin".into());
                        Ok((file_name, size, hasher.finalize().to_vec()))
                    })
                    .await;
                    match prep {
                        Ok(Ok((file_name, size, sha256))) => {
                            let tid_bytes = random_nonce_32();
                            let tid = format!("pc-{}", u32::from_le_bytes(tid_bytes[0..4].try_into().unwrap()));
                            let offer = FileTransferOffer {
                                transfer_id: tid.clone(),
                                file_name: file_name.clone(),
                                file_size: size,
                                mime_type: "application/octet-stream".into(),
                                sha256,
                            };
                            seq += 1;
                            if let Ok(out) = encode_control(seq, Body::FileOffer(offer)) {
                                if write_frame(&mut stream, &out).await.is_ok() {
                                    pending_out_file = Some((tid, out_path, file_name.clone(), size));
                                    self.snapshot.write().await.last_file_status =
                                        Some(format!("Offering {file_name} to phone..."));
                                }
                            }
                        }
                        Ok(Err(err)) => {
                            self.snapshot.write().await.last_file_status = Some(err);
                        }
                        Err(err) => {
                            self.snapshot.write().await.last_file_status = Some(err.to_string());
                        }
                    }
                }
                _ = desktop_tick.tick(), if desktop_capturer.is_some() => {
                    let next_frame = desktop_slot
                        .lock()
                        .ok()
                        .and_then(|g| g.as_ref().cloned());
                    if let Some((fseq, rgba_frame)) = next_frame {
                        if fseq != desktop_last_seq {
                            desktop_last_seq = fseq;
                            let (ew, eh) = fit_even_dimensions(
                                rgba_frame.width,
                                rgba_frame.height,
                                desktop_cfg.max_long_side,
                            );
                            if desktop_encoder.as_ref().map(|e| (e.width(), e.height())) != Some((ew, eh)) {
                                match H264DesktopEncoder::new(
                                    ew,
                                    eh,
                                    desktop_cfg.fps,
                                    desktop_cfg.bitrate_bps,
                                ) {
                                    Ok(mut enc) => {
                                        enc.force_keyframe();
                                        desktop_encoder = Some(enc);
                                        desktop_last_kf = Instant::now();
                                    }
                                    Err(err) => {
                                        let mut snap = self.snapshot.write().await;
                                        snap.last_error = Some(err);
                                        snap.desktop_stream_active = false;
                                        desktop_capturer = None;
                                    }
                                }
                            }
                            if let Some(ref mut enc) = desktop_encoder {
                                if desktop_last_kf.elapsed() >= Duration::from_secs(1) {
                                    enc.force_keyframe();
                                    desktop_last_kf = Instant::now();
                                }
                                if let Ok(payload) = enc.encode_rgba_packet(
                                    &rgba_frame.rgba,
                                    rgba_frame.width,
                                    rgba_frame.height,
                                    rgba_frame.pts_us,
                                ) {
                                    desktop_out_seq = desktop_out_seq.wrapping_add(1);
                                    if let Ok(frame) = Frame::new(Channel::Video, 3, desktop_out_seq, payload) {
                                        if let Err(e) = write_frame(&mut stream, &frame).await {
                                            break format!("connection lost ({e})");
                                        }
                                        self.snapshot.write().await.desktop_frames_sent += 1;
                                    }
                                }
                            }
                        }
                    }
                }
            }
        };

        drop(pc_loopback);
        drop(pc_audio_rx);
        drop(phone_speaker_player);
        drop(phone_mic_player);
        drop(desktop_capturer);
        drop(vid_tx);
        if let Some(handle) = vid_worker {
            let _ = handle.join();
        }
        {
            let mut snap = self.snapshot.write().await;
            snap.desktop_stream_active = false;
            snap.pc_audio_active = false;
        }
        if let Some(leftover) = active_transfer.take() {
            leftover.abort();
        }
        disconnect_reason
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use bridge_protocol::sha256_digest;

    #[tokio::test]
    async fn daemon_initializes_snapshot_and_keymap() {
        let daemon = BridgeDaemon::new(DaemonConfig::default());
        let snap = daemon.snapshot().await;
        assert_eq!(snap.version, "0.5.0");
        assert_eq!(snap.control_port, DEFAULT_CONTROL_PORT);
        assert_eq!(snap.active_keymap, "Default Touch + Keyboard");
        assert!(snap.pairing_uri.starts_with("deskbridge://pair?"));
    }

    #[test]
    fn persistent_identity_roundtrips_from_disk() {
        let path = std::env::temp_dir().join(format!("mobidock-id-{}.key", std::process::id()));
        let _ = fs::remove_file(&path);
        let first = load_or_generate_identity(Some(&path));
        let second = load_or_generate_identity(Some(&path));
        assert_eq!(first.public_key_spki_der(), second.public_key_spki_der());
        let _ = fs::remove_file(&path);
    }

    #[test]
    fn sanitize_file_name_blocks_traversal() {
        assert_eq!(sanitize_file_name("../../evil.exe"), "evil.exe");
        assert_eq!(sanitize_file_name(r"C:\Windows\System32\cmd.exe"), "cmd.exe");
        assert_eq!(sanitize_file_name(".."), "received_file.bin");
        assert_eq!(sanitize_file_name(""), "received_file.bin");
        assert_eq!(sanitize_file_name("photo:1?.png"), "photo_1_.png");
    }

    #[test]
    fn disk_file_transfer_writes_and_verifies_sha256() {
        let dir = std::env::temp_dir().join(format!("mobidock-test-{}", std::process::id()));
        let payload = b"v0.1.5-disk-transfer-check".to_vec();
        let digest = sha256_digest(&payload).to_vec();

        let mut transfer = ActiveFileTransfer::new(
            "t1".into(),
            "../nested/sample.txt",
            payload.len() as u64,
            digest.clone(),
            Some(&dir),
        )
        .unwrap();
        transfer.write_chunk(&payload[..10]).unwrap();
        transfer.write_chunk(&payload[10..]).unwrap();
        let (verified, out_digest, saved) = transfer.finish().unwrap();

        assert!(verified);
        assert_eq!(out_digest, digest);
        let saved_path = saved.expect("saved path");
        assert_eq!(saved_path.file_name().unwrap(), "sample.txt");
        assert_eq!(fs::read(&saved_path).unwrap(), payload);

        let _ = fs::remove_dir_all(&dir);
    }
}
