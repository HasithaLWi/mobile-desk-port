use std::{net::SocketAddr, sync::Arc};

use bridge_mirror::KeymapProfile;
use bridge_protocol::{
    pb::control_envelope::Body, Channel, DeviceIdentity, Frame, InputPacket,
};
use bridge_transport::{
    accept_pairing, bind_control_listener, bind_udp_channel, decode_control, encode_control,
    read_frame, write_frame, ConnectionKind, DEFAULT_CONTROL_PORT, DEFAULT_UDP_PORT,
};
use bytes::BytesMut;
use serde::{Deserialize, Serialize};
use tokio::sync::RwLock;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DaemonConfig {
    pub host_device_id: String,
    pub host_name: String,
    pub control_port: u16,
    pub udp_port: u16,
    pub pairing_token: String,
}

impl Default for DaemonConfig {
    fn default() -> Self {
        Self {
            host_device_id: "win-deskbridge-host".into(),
            host_name: "Windows Desktop".into(),
            control_port: DEFAULT_CONTROL_PORT,
            udp_port: DEFAULT_UDP_PORT,
            pairing_token: "842910".into(),
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct BridgeSnapshot {
    pub listening: bool,
    pub control_port: u16,
    pub udp_port: u16,
    pub pairing_token: String,
    pub connected_device: Option<String>,
    pub connection_kind: Option<ConnectionKind>,
    pub sas_code: Option<String>,
    pub udp_packets_received: u64,
    pub last_input_summary: Option<String>,
    pub active_keymap: String,
}

pub struct BridgeDaemon {
    config: DaemonConfig,
    identity: Arc<DeviceIdentity>,
    snapshot: Arc<RwLock<BridgeSnapshot>>,
    keymap: Arc<RwLock<KeymapProfile>>,
}

impl BridgeDaemon {
    pub fn new(config: DaemonConfig) -> Self {
        let keymap = KeymapProfile::default();
        let snapshot = BridgeSnapshot {
            listening: false,
            control_port: config.control_port,
            udp_port: config.udp_port,
            pairing_token: config.pairing_token.clone(),
            active_keymap: keymap.name.clone(),
            ..Default::default()
        };
        Self {
            config,
            identity: Arc::new(DeviceIdentity::generate()),
            snapshot: Arc::new(RwLock::new(snapshot)),
            keymap: Arc::new(RwLock::new(keymap)),
        }
    }

    pub async fn snapshot(&self) -> BridgeSnapshot {
        self.snapshot.read().await.clone()
    }

    pub async fn keymap(&self) -> KeymapProfile {
        self.keymap.read().await.clone()
    }

    pub async fn serve_single_session(&self) -> Result<(), bridge_transport::TransportError> {
        let tcp_addr: SocketAddr = ([127, 0, 0, 1], self.config.control_port).into();
        let udp_addr: SocketAddr = ([127, 0, 0, 1], self.config.udp_port).into();

        let listener = bind_control_listener(tcp_addr).await?;
        let udp_socket = bind_udp_channel(udp_addr).await?;
        {
            let mut snap = self.snapshot.write().await;
            snap.listening = true;
            snap.control_port = listener.local_addr()?.port();
            snap.udp_port = udp_socket.local_addr()?.port();
        }

        let (mut stream, _) = listener.accept().await?;
        let mut session = accept_pairing(
            &mut stream,
            &self.identity,
            &self.config.host_device_id,
            &self.config.host_name,
            &self.config.pairing_token,
        )
        .await?;

        {
            let mut snap = self.snapshot.write().await;
            snap.connected_device = Some(session.peer_device_name.clone());
            snap.connection_kind = Some(ConnectionKind::WifiLan);
            snap.sas_code = Some(session.sas_code.clone());
        }

        let mut tcp_buf = BytesMut::with_capacity(4096);
        let mut udp_buf = [0u8; 2048];
        let mut seq = 10u32;

        loop {
            tokio::select! {
                res = read_frame(&mut stream, &mut tcp_buf) => {
                    let frame = match res {
                        Ok(f) => f,
                        Err(bridge_transport::TransportError::Closed) => break,
                        Err(e) => return Err(e),
                    };
                    if frame.header.channel == Channel::Control {
                        let env = decode_control(&frame)?;
                        if let Some(Body::Command(cmd)) = env.body {
                            if let Some(bridge_protocol::pb::control_command::Payload::PingTimestampUs(ts)) = cmd.payload {
                                seq += 1;
                                let pong = bridge_protocol::pb::ControlCommand {
                                    payload: Some(bridge_protocol::pb::control_command::Payload::PongTimestampUs(ts)),
                                };
                                let reply = encode_control(seq, Body::Command(pong))?;
                                write_frame(&mut stream, &reply).await?;
                            }
                        }
                    }
                }
                res = udp_socket.recv_from(&mut udp_buf) => {
                    let (len, _) = res?;
                    if let Ok(plain) = session.udp_cipher.open(b"deskbridge-udp", &udp_buf[..len]) {
                        let mut view = BytesMut::from(plain.as_slice());
                        if let Ok(Some(Frame { header, payload })) = Frame::try_decode(&mut view) {
                            if header.channel == Channel::Input && payload.len() == 24 {
                                if let Ok(pkt) = InputPacket::decode(&payload) {
                                    let mut snap = self.snapshot.write().await;
                                    snap.udp_packets_received += 1;
                                    snap.last_input_summary = Some(format!(
                                        "{:?} x={:.2} y={:.2} btn={}",
                                        pkt.kind, pkt.x, pkt.y, pkt.buttons
                                    ));
                                }
                            }
                        }
                    }
                }
            }
        }

        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn daemon_initializes_snapshot_and_keymap() {
        let daemon = BridgeDaemon::new(DaemonConfig::default());
        let snap = daemon.snapshot().await;
        assert_eq!(snap.control_port, DEFAULT_CONTROL_PORT);
        assert_eq!(snap.active_keymap, "Default Touch + Keyboard");
    }
}
