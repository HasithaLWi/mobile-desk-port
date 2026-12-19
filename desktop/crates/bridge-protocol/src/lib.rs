pub mod crypto;
pub mod envelope;
pub mod input;

pub mod pb {
    include!(concat!(env!("OUT_DIR"), "/deskbridge.v1.rs"));
}

pub use crypto::{
    derive_keys_from_shared, transcript_hash, CryptoError, DeviceIdentity, EphemeralExchange,
    UdpCipherSession,
};
pub use envelope::{
    Channel, EnvelopeHeader, Frame, ProtocolError, ENVELOPE_HEADER_LEN, ENVELOPE_MAGIC,
    ENVELOPE_VERSION,
};
pub use input::{InputPacket, InputPacketKind, INPUT_PACKET_LEN};
