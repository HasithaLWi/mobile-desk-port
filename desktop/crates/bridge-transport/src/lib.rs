use std::net::SocketAddr;

use bridge_protocol::{
    pb::{
        control_envelope::Body, Capabilities, ControlEnvelope, DeviceHello, DevicePlatform,
        PairChallenge,
    },
    transcript_hash, Channel, CryptoError, DeviceIdentity, EphemeralExchange, Frame,
    ProtocolError, UdpCipherSession,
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
    #[error("pairing rejected or invalid token")]
    PairingRejected,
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

/// Executes host-side TOFU pairing + ECDH key agreement over an active control stream.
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

    if pair_req.pairing_token != expected_token {
        return Err(TransportError::PairingRejected);
    }
    let client_hello = pair_req
        .client_hello
        .ok_or(TransportError::UnexpectedHandshake)?;

    let eph = EphemeralExchange::new();
    let host_eph_pub = eph.public_bytes().to_vec();
    let challenge_nonce = b"deskbridge-v1-salt".to_vec();

    let (udp_cipher, sas_code) = eph.derive_session(&client_hello.ephemeral_pub_key, &challenge_nonce)?;

    let host_hello = DeviceHello {
        device_id: host_device_id.to_string(),
        device_name: host_name.to_string(),
        platform: DevicePlatform::Windows as i32,
        protocol_version: 1,
        identity_pub_key_spki: host_identity.public_key_spki_der(),
        ephemeral_pub_key: host_eph_pub.clone(),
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
        challenge_nonce: challenge_nonce.clone(),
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
        return Err(TransportError::PairingRejected);
    }

    let digest = transcript_hash(&[
        &client_hello.ephemeral_pub_key,
        &host_eph_pub,
        &challenge_nonce,
    ]);
    DeviceIdentity::verify_spki(
        &client_hello.identity_pub_key_spki,
        &digest,
        &confirm.signature,
    )?;

    Ok(PairedSession {
        peer_device_id: client_hello.device_id,
        peer_device_name: client_hello.device_name,
        peer_identity_spki: client_hello.identity_pub_key_spki,
        sas_code,
        udp_cipher,
    })
}

/// Runs a lightweight local control listener (used by tests & desktop daemon).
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
    use bridge_protocol::pb::{PairConfirm, PairRequest};

    #[tokio::test]
    async fn pairing_handshake_over_loopback_tcp() {
        let listener = bind_control_listener("127.0.0.1:0".parse().unwrap())
            .await
            .unwrap();
        let addr = listener.local_addr().unwrap();

        let host_id = DeviceIdentity::generate();
        let host_task = tokio::spawn(async move {
            let (mut stream, _) = listener.accept().await.unwrap();
            accept_pairing(&mut stream, &host_id, "win-1", "Desktop", "123456")
                .await
                .unwrap()
        });

        let mut client = connect_control(addr).await.unwrap();
        let client_id = DeviceIdentity::generate();
        let client_eph = EphemeralExchange::new();
        let client_eph_pub = client_eph.public_bytes().to_vec();

        let req = PairRequest {
            client_hello: Some(DeviceHello {
                device_id: "android-1".into(),
                device_name: "Pixel".into(),
                platform: DevicePlatform::Android as i32,
                protocol_version: 1,
                identity_pub_key_spki: client_id.public_key_spki_der(),
                ephemeral_pub_key: client_eph_pub.clone(),
                capabilities: None,
            }),
            pairing_token: "123456".into(),
        };
        write_frame(&mut client, &encode_control(1, Body::PairRequest(req)).unwrap())
            .await
            .unwrap();

        let mut buf = BytesMut::with_capacity(4096);
        let challenge_frame = read_frame(&mut client, &mut buf).await.unwrap();
        let challenge = match decode_control(&challenge_frame).unwrap().body {
            Some(Body::PairChallenge(c)) => c,
            _ => panic!("expected PairChallenge"),
        };
        let host_hello = challenge.host_hello.unwrap();
        let (_, client_sas) = client_eph
            .derive_session(&host_hello.ephemeral_pub_key, &challenge.challenge_nonce)
            .unwrap();
        assert_eq!(client_sas, challenge.sas_code);

        let digest = transcript_hash(&[
            &client_eph_pub,
            &host_hello.ephemeral_pub_key,
            &challenge.challenge_nonce,
        ]);
        let confirm = PairConfirm {
            signature: client_id.sign(&digest),
            accepted: true,
        };
        write_frame(
            &mut client,
            &encode_control(2, Body::PairConfirm(confirm)).unwrap(),
        )
        .await
        .unwrap();

        let host_sess = host_task.await.unwrap();
        assert_eq!(host_sess.peer_device_id, "android-1");
        assert_eq!(host_sess.sas_code, client_sas);
    }
}
