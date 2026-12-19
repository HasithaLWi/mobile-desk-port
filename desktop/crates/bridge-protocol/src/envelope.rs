use bytes::{Buf, BufMut, Bytes, BytesMut};
use thiserror::Error;

/// Two-byte protocol magic header (`"DB"` in ASCII, little-endian `0x4442`).
pub const ENVELOPE_MAGIC: u16 = 0x4442;

/// Current binary envelope version.
pub const ENVELOPE_VERSION: u8 = 1;

/// Fixed envelope header byte length.
pub const ENVELOPE_HEADER_LEN: usize = 16;

/// Maximum single frame payload (16 MiB) to guard against malformed length fields.
pub const MAX_PAYLOAD_LEN: usize = 16 * 1024 * 1024;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum Channel {
    Control = 0x01,
    Input = 0x02,
    Video = 0x03,
    Audio = 0x04,
    Data = 0x05,
    Sensors = 0x06,
}

impl TryFrom<u8> for Channel {
    type Error = ProtocolError;

    fn try_from(value: u8) -> Result<Self, Self::Error> {
        match value {
            0x01 => Ok(Self::Control),
            0x02 => Ok(Self::Input),
            0x03 => Ok(Self::Video),
            0x04 => Ok(Self::Audio),
            0x05 => Ok(Self::Data),
            0x06 => Ok(Self::Sensors),
            other => Err(ProtocolError::UnknownChannel(other)),
        }
    }
}

#[derive(Debug, Error)]
pub enum ProtocolError {
    #[error("invalid envelope magic: expected 0x{ENVELOPE_MAGIC:04x}, got 0x{0:04x}")]
    InvalidMagic(u16),
    #[error("unsupported protocol version: {0}")]
    UnsupportedVersion(u8),
    #[error("unknown channel id: 0x{0:02x}")]
    UnknownChannel(u8),
    #[error("payload length {0} exceeds maximum {MAX_PAYLOAD_LEN}")]
    PayloadTooLarge(usize),
    #[error("incomplete buffer: need {needed} bytes, have {available}")]
    Incomplete { needed: usize, available: usize },
    #[error("invalid input packet: {0}")]
    InvalidInputPacket(&'static str),
}

/// Fixed 16-byte wire envelope header.
///
/// Layout (little-endian):
/// `[0..2] magic (u16) | [2] version (u8) | [3] channel (u8) | [4] flags (u8) | [5] reserved (u8)`
/// `[6..8] stream_id (u16) | [8..12] seq (u32) | [12..16] payload_len (u32)`
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct EnvelopeHeader {
    pub version: u8,
    pub channel: Channel,
    pub flags: u8,
    pub stream_id: u16,
    pub seq: u32,
    pub payload_len: u32,
}

impl EnvelopeHeader {
    pub fn new(channel: Channel, stream_id: u16, seq: u32, payload_len: u32) -> Self {
        Self {
            version: ENVELOPE_VERSION,
            channel,
            flags: 0,
            stream_id,
            seq,
            payload_len,
        }
    }

    pub fn encode_into(&self, dst: &mut BytesMut) {
        dst.put_u16_le(ENVELOPE_MAGIC);
        dst.put_u8(self.version);
        dst.put_u8(self.channel as u8);
        dst.put_u8(self.flags);
        dst.put_u8(0);
        dst.put_u16_le(self.stream_id);
        dst.put_u32_le(self.seq);
        dst.put_u32_le(self.payload_len);
    }

    pub fn decode(mut src: &[u8]) -> Result<Self, ProtocolError> {
        if src.len() < ENVELOPE_HEADER_LEN {
            return Err(ProtocolError::Incomplete {
                needed: ENVELOPE_HEADER_LEN,
                available: src.len(),
            });
        }

        let magic = src.get_u16_le();
        if magic != ENVELOPE_MAGIC {
            return Err(ProtocolError::InvalidMagic(magic));
        }
        let version = src.get_u8();
        if version != ENVELOPE_VERSION {
            return Err(ProtocolError::UnsupportedVersion(version));
        }
        let channel = Channel::try_from(src.get_u8())?;
        let flags = src.get_u8();
        let _reserved = src.get_u8();
        let stream_id = src.get_u16_le();
        let seq = src.get_u32_le();
        let payload_len = src.get_u32_le();
        if payload_len as usize > MAX_PAYLOAD_LEN {
            return Err(ProtocolError::PayloadTooLarge(payload_len as usize));
        }

        Ok(Self {
            version,
            channel,
            flags,
            stream_id,
            seq,
            payload_len,
        })
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Frame {
    pub header: EnvelopeHeader,
    pub payload: Bytes,
}

impl Frame {
    pub fn new(channel: Channel, stream_id: u16, seq: u32, payload: impl Into<Bytes>) -> Result<Self, ProtocolError> {
        let payload = payload.into();
        if payload.len() > MAX_PAYLOAD_LEN {
            return Err(ProtocolError::PayloadTooLarge(payload.len()));
        }
        Ok(Self {
            header: EnvelopeHeader::new(channel, stream_id, seq, payload.len() as u32),
            payload,
        })
    }

    pub fn encode(&self) -> BytesMut {
        let mut buf = BytesMut::with_capacity(ENVELOPE_HEADER_LEN + self.payload.len());
        self.header.encode_into(&mut buf);
        buf.extend_from_slice(&self.payload);
        buf
    }

    /// Attempts to parse one complete frame from `buf`, advancing it only on success.
    pub fn try_decode(buf: &mut BytesMut) -> Result<Option<Self>, ProtocolError> {
        if buf.len() < ENVELOPE_HEADER_LEN {
            return Ok(None);
        }
        let header = EnvelopeHeader::decode(&buf[..ENVELOPE_HEADER_LEN])?;
        let total = ENVELOPE_HEADER_LEN + header.payload_len as usize;
        if buf.len() < total {
            return Ok(None);
        }
        buf.advance(ENVELOPE_HEADER_LEN);
        let payload = buf.split_to(header.payload_len as usize).freeze();
        Ok(Some(Self { header, payload }))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn roundtrip_envelope_header_and_frame() {
        let frame = Frame::new(Channel::Input, 7, 42, b"hello-bridge".as_slice()).unwrap();
        let mut encoded = frame.encode();
        assert_eq!(encoded.len(), ENVELOPE_HEADER_LEN + 12);
        // Verify exact little-endian magic bytes ('B' then 'D' for 0x4442)
        assert_eq!(&encoded[0..4], &[0x42, 0x44, 0x01, 0x02]);

        let decoded = Frame::try_decode(&mut encoded).unwrap().expect("complete frame");
        assert_eq!(decoded, frame);
        assert!(encoded.is_empty());
    }
}
