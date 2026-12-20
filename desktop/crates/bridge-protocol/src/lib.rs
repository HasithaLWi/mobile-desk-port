pub mod crypto;
pub mod envelope;
pub mod input;
pub mod media;

pub mod pb {
    include!(concat!(env!("OUT_DIR"), "/deskbridge.v1.rs"));
}

pub use crypto::{
    constant_time_eq, derive_keys_from_shared, random_nonce_32, sha256_digest, transcript_hash,
    CryptoError, DeviceIdentity, EphemeralExchange, SessionRole, UdpCipherSession,
};
pub use envelope::{
    Channel, EnvelopeHeader, Frame, ProtocolError, ENVELOPE_HEADER_LEN, ENVELOPE_MAGIC,
    ENVELOPE_VERSION,
};
pub use input::{InputPacket, InputPacketKind, INPUT_PACKET_LEN};
pub use media::{
    format_pairing_uri, AudioCodec, AudioFrameHeader, VideoCodec, VideoFrameHeader,
    AUDIO_HEADER_LEN, VIDEO_HEADER_LEN,
};
