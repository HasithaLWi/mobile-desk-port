pub mod adb;
pub mod discovery;
pub mod mdns;

use std::net::SocketAddr;

use bridge_protocol::{
    constant_time_eq,
    pb::{
        control_envelope::Body, Capabilities, ControlEnvelope, DeviceHello, DevicePlatform,
        PairChallenge, PairConfirm, PairRequest, PairResult,
    },
    random_nonce_32, transcript_hash, Channel, CryptoError, DeviceIdentity, EphemeralExchange,
    Frame, ProtocolError, SessionRole, UdpCipherSession,
};
use bytes::BytesMut;
use prost::Message;
use serde::{Deserialize, Serialize};
use thiserror::Error;
use tokio::{
    io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt},
    net::{TcpListener, TcpStream, UdpSocket},
};

pub const MDNS_SERVICE_TYPE: &str = "_deskbridge._tcp.local.";
pub const DEFAULT_CONTROL_PORT: u16 = 47200;
pub const DEFAULT_UDP_PORT: u16 = 47201;
pub const UDP_AAD: &[u8] = b"deskbridge-udp";

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub enum ConnectionKind {
    UsbAdb,
    WifiLan,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DiscoveredPeer {
    pub device_id: String,
    pub device_name: String,
    pub address: SocketAddr,
    pub connection_kind: ConnectionKind,
}

#[derive(Debug, Error)]
pub enum TransportError {
    #[error("io error: {0}")]
    Io(#[from] std::io::Error),
    #[error("protocol error: {0}")]
    Protocol(#[from] ProtocolError),
    #[error("crypto error: {0}")]
    Crypto(#[from] CryptoError),
    #[error("protobuf decode error: {0}")]
    ProtobufDecode(#[from] prost::DecodeError),
    #[error("unexpected handshake message")]
    UnexpectedHandshake,
    #[error("pairing rejected or invalid token: {0}")]
    PairingRejected(String),
    #[error("connection closed")]
    Closed,
}

pub async fn write_frame<W: AsyncWrite + Unpin>(
    writer: &mut W,
    frame: &Frame,
) -> Result<(), TransportError> {
    let encoded = frame.encode();
    writer.write_all(&encoded).await?;
    writer.flush().await?;
    Ok(())
}

pub async fn read_frame<R: AsyncRead + Unpin>(
    reader: &mut R,
    buf: &mut BytesMut,
) -> Result<Frame, TransportError> {
    loop {
        if let Some(frame) = Frame::try_decode(buf)? {
            return Ok(frame);
        }
        let read = reader.read_buf(buf).await?;
        if read == 0 {
            return Err(TransportError::Closed);
        }
    }
}

pub fn encode_control(seq: u32, body: Body) -> Result<Frame, ProtocolError> {
    let envelope = ControlEnvelope { body: Some(body) };
    let bytes = envelope.encode_to_vec();
    Frame::new(Channel::Control, 0, seq, bytes)
}

pub fn decode_control(frame: &Frame) -> Result<ControlEnvelope, TransportError> {
    Ok(ControlEnvelope::decode(frame.payload.as_ref())?)
}

pub struct PairedSession {
    pub peer_device_id: String,
    pub peer_device_name: String,
    pub peer_identity_spki: Vec<u8>,
    pub sas_code: String,
    pub udp_cipher: UdpCipherSession,
}

/// Executes host-side mutual TOFU pairing + ECDH key agreement over an active control stream.
pub async fn accept_pairing<S: AsyncRead + AsyncWrite + Unpin>(
    stream: &mut S,
    host_identity: &DeviceIdentity,
    host_device_id: &str,
    host_name: &str,
    expected_token: &str,
) -> Result<PairedSession, TransportError> {
    let mut read_buf = BytesMut::with_capacity(4096);
    let req_frame = read_frame(stream, &mut read_buf).await?;
    let req_env = decode_control(&req_frame)?;
    let pair_req = match req_env.body {
        Some(Body::PairRequest(req)) => req,
        _ => return Err(TransportError::UnexpectedHandshake),
    };

    if !constant_time_eq(pair_req.pairing_token.as_bytes(), expected_token.as_bytes()) {
        let _ = write_frame(
            stream,
            &encode_control(
                1,
                Body::PairResult(PairResult {
                    paired: false,
                    reason: "invalid pairing token".into(),
                }),
            )?,
        )
        .await;
        return Err(TransportError::PairingRejected("invalid token".into()));
    }
    let client_hello = pair_req
        .client_hello
        .ok_or(TransportError::UnexpectedHandshake)?;

    let eph = EphemeralExchange::new();
    let host_eph_pub = eph.public_bytes().to_vec();
    let challenge_nonce = random_nonce_32().to_vec();

    let (udp_cipher, sas_code) = eph.derive_session(
        &client_hello.ephemeral_pub_key,
        &challenge_nonce,
        SessionRole::Host,
    )?;

    let digest = transcript_hash(&[
        &client_hello.ephemeral_pub_key,
        &host_eph_pub,
        &challenge_nonce,
    ]);
    let host_signature = host_identity.sign(&digest);

    let host_hello = DeviceHello {
        device_id: host_device_id.to_string(),
        device_name: host_name.to_string(),
        platform: DevicePlatform::Windows as i32,
        protocol_version: 1,
        identity_pub_key_spki: host_identity.public_key_spki_der(),
        ephemeral_pub_key: host_eph_pub,
        capabilities: Some(Capabilities {
            screen_mirror: true,
            virtual_display: true,
            uhid_input: true,
            webcam_stream: true,
            mic_stream: true,
            touchpad_source: true,
            clipboard_sync: true,
            file_transfer: true,
            notifications: true,
            sensors: true,
            biometric_auth: true,
        }),
    };

    let challenge = PairChallenge {
        host_hello: Some(host_hello),
        sas_code: sas_code.clone(),
        challenge_nonce,
        host_signature,
    };
    let challenge_frame = encode_control(1, Body::PairChallenge(challenge))?;
    write_frame(stream, &challenge_frame).await?;

    let confirm_frame = read_frame(stream, &mut read_buf).await?;
    let confirm_env = decode_control(&confirm_frame)?;
    let confirm = match confirm_env.body {
        Some(Body::PairConfirm(c)) => c,
        _ => return Err(TransportError::UnexpectedHandshake),
    };
    if !confirm.accepted {
        return Err(TransportError::PairingRejected("client declined".into()));
    }

    if let Err(err) = DeviceIdentity::verify_spki(
        &client_hello.identity_pub_key_spki,
        &digest,
        &confirm.signature,
    ) {
        let _ = write_frame(
            stream,
            &encode_control(
                2,
                Body::PairResult(PairResult {
                    paired: false,
                    reason: "invalid client signature".into(),
                }),
            )?,
        )
        .await;
        return Err(TransportError::Crypto(err));
    }

    write_frame(
        stream,
        &encode_control(
            2,
            Body::PairResult(PairResult {
                paired: true,
                reason: "ok".into(),
            }),
        )?,
    )
    .await?;

    Ok(PairedSession {
        peer_device_id: client_hello.device_id,
        peer_device_name: client_hello.device_name,
        peer_identity_spki: client_hello.identity_pub_key_spki,
        sas_code,
        udp_cipher,
    })
}

/// Executes client-side mutual TOFU pairing + ECDH key agreement.
pub async fn initiate_pairing<S: AsyncRead + AsyncWrite + Unpin>(
    stream: &mut S,
    client_identity: &DeviceIdentity,
    client_device_id: &str,
    client_name: &str,
    platform: DevicePlatform,
    pairing_token: &str,
) -> Result<PairedSession, TransportError> {
    let client_eph = EphemeralExchange::new();
    let client_eph_pub = client_eph.public_bytes().to_vec();

    let req = PairRequest {
        client_hello: Some(DeviceHello {
            device_id: client_device_id.to_string(),
            device_name: client_name.to_string(),
            platform: platform as i32,
            protocol_version: 1,
            identity_pub_key_spki: client_identity.public_key_spki_der(),
            ephemeral_pub_key: client_eph_pub.clone(),
            capabilities: None,
        }),
        pairing_token: pairing_token.to_string(),
    };
    write_frame(stream, &encode_control(1, Body::PairRequest(req))?).await?;

    let mut read_buf = BytesMut::with_capacity(4096);
    let challenge_frame = read_frame(stream, &mut read_buf).await?;
    let challenge = match decode_control(&challenge_frame)?.body {
        Some(Body::PairChallenge(c)) => c,
        Some(Body::PairResult(r)) => return Err(TransportError::PairingRejected(r.reason)),
        _ => return Err(TransportError::UnexpectedHandshake),
    };
    let host_hello = challenge
        .host_hello
        .ok_or(TransportError::UnexpectedHandshake)?;

    let (udp_cipher, client_sas) = client_eph.derive_session(
        &host_hello.ephemeral_pub_key,
        &challenge.challenge_nonce,
        SessionRole::Client,
    )?;
    if client_sas != challenge.sas_code {
        return Err(TransportError::PairingRejected("SAS mismatch".into()));
    }

    let digest = transcript_hash(&[
        &client_eph_pub,
        &host_hello.ephemeral_pub_key,
        &challenge.challenge_nonce,
    ]);
    DeviceIdentity::verify_spki(
        &host_hello.identity_pub_key_spki,
        &digest,
        &challenge.host_signature,
    )?;

    let confirm = PairConfirm {
        signature: client_identity.sign(&digest),
        accepted: true,
    };
    write_frame(stream, &encode_control(2, Body::PairConfirm(confirm))?).await?;

    let result_frame = read_frame(stream, &mut read_buf).await?;
    match decode_control(&result_frame)?.body {
        Some(Body::PairResult(r)) if r.paired => Ok(PairedSession {
            peer_device_id: host_hello.device_id,
            peer_device_name: host_hello.device_name,
            peer_identity_spki: host_hello.identity_pub_key_spki,
            sas_code: client_sas,
            udp_cipher,
        }),
        Some(Body::PairResult(r)) => Err(TransportError::PairingRejected(r.reason)),
        _ => Err(TransportError::UnexpectedHandshake),
    }
}

pub async fn bind_control_listener(addr: SocketAddr) -> Result<TcpListener, TransportError> {
    Ok(TcpListener::bind(addr).await?)
}

pub async fn connect_control(addr: SocketAddr) -> Result<TcpStream, TransportError> {
    Ok(TcpStream::connect(addr).await?)
}

pub async fn bind_udp_channel(addr: SocketAddr) -> Result<UdpSocket, TransportError> {
    Ok(UdpSocket::bind(addr).await?)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::discovery::{PeerDiscovery, StaticDiscovery};

    #[tokio::test]
    async fn mutual_pairing_handshake_over_loopback_tcp() {
        let listener = bind_control_listener("127.0.0.1:0".parse().unwrap())
            .await
            .unwrap();
        let addr = listener.local_addr().unwrap();

        let host_id = DeviceIdentity::generate();
        let host_task = tokio::spawn(async move {
            let (mut stream, _) = listener.accept().await.unwrap();
            accept_pairing(&mut stream, &host_id, "win-1", "Desktop", "654321")
                .await
                .unwrap()
        });

        let client_id = DeviceIdentity::generate();
        let mut client_stream = connect_control(addr).await.unwrap();
        let mut client_sess = initiate_pairing(
            &mut client_stream,
            &client_id,
            "android-1",
            "Pixel",
            DevicePlatform::Android,
            "654321",
        )
        .await
        .unwrap();

        let mut host_sess = host_task.await.unwrap();
        assert_eq!(host_sess.peer_device_id, "android-1");
        assert_eq!(host_sess.sas_code, client_sess.sas_code);

        // Verify directional UDP keys work across both directions.
        let c2h = client_sess.udp_cipher.seal(UDP_AAD, b"input").unwrap();
        assert_eq!(host_sess.udp_cipher.open(UDP_AAD, &c2h).unwrap(), b"input");
        let h2c = host_sess.udp_cipher.seal(UDP_AAD, b"ack").unwrap();
        assert_eq!(client_sess.udp_cipher.open(UDP_AAD, &h2c).unwrap(), b"ack");
    }

    #[tokio::test]
    async fn rejects_wrong_pairing_token() {
        let listener = bind_control_listener("127.0.0.1:0".parse().unwrap())
            .await
            .unwrap();
        let addr = listener.local_addr().unwrap();

        let host_id = DeviceIdentity::generate();
        let host_task = tokio::spawn(async move {
            let (mut stream, _) = listener.accept().await.unwrap();
            accept_pairing(&mut stream, &host_id, "win-1", "Desktop", "111111").await
        });

        let client_id = DeviceIdentity::generate();
        let mut client_stream = connect_control(addr).await.unwrap();
        let client_res = initiate_pairing(
            &mut client_stream,
            &client_id,
            "android-1",
            "Pixel",
            DevicePlatform::Android,
            "999999",
        )
        .await;

        assert!(matches!(client_res, Err(TransportError::PairingRejected(_))));
        assert!(matches!(
            host_task.await.unwrap(),
            Err(TransportError::PairingRejected(_))
        ));
    }

    #[test]
    fn static_discovery_returns_configured_peer() {
        let addr: SocketAddr = "127.0.0.1:47200".parse().unwrap();
        let disc = StaticDiscovery::with_peer("android-1", "Pixel", addr, ConnectionKind::WifiLan);
        let peers = disc.discover().unwrap();
        assert_eq!(peers.len(), 1);
        assert_eq!(peers[0].address, addr);
    }
}
