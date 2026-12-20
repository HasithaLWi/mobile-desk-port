use bytes::{Buf, BufMut, BytesMut};

use crate::envelope::ProtocolError;

pub const VIDEO_HEADER_LEN: usize = 16;
pub const AUDIO_HEADER_LEN: usize = 12;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum VideoCodec {
    RawNv12 = 0,
    H264AnnexB = 1,
    Jpeg = 2,
}

impl TryFrom<u8> for VideoCodec {
    type Error = ProtocolError;

    fn try_from(value: u8) -> Result<Self, Self::Error> {
        match value {
            0 => Ok(Self::RawNv12),
            1 => Ok(Self::H264AnnexB),
            2 => Ok(Self::Jpeg),
            _ => Err(ProtocolError::InvalidInputPacket("unknown VideoCodec")),
        }
    }
}

/// 16-byte little-endian header placed at the start of `Channel::Video` payloads.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct VideoFrameHeader {
    pub codec: VideoCodec,
    pub flags: u8,
    pub width: u16,
    pub height: u16,
    pub pts_us: u64,
}

impl VideoFrameHeader {
    pub fn encode(&self) -> [u8; VIDEO_HEADER_LEN] {
        let mut buf = BytesMut::with_capacity(VIDEO_HEADER_LEN);
        buf.put_u8(self.codec as u8);
        buf.put_u8(self.flags);
        buf.put_u16_le(0);
        buf.put_u16_le(self.width);
        buf.put_u16_le(self.height);
        buf.put_u64_le(self.pts_us);
        buf.as_ref().try_into().expect("16-byte video header")
    }

    pub fn decode(mut src: &[u8]) -> Result<Self, ProtocolError> {
        if src.len() < VIDEO_HEADER_LEN {
            return Err(ProtocolError::Incomplete {
                needed: VIDEO_HEADER_LEN,
                available: src.len(),
            });
        }
        let codec = VideoCodec::try_from(src.get_u8())?;
        let flags = src.get_u8();
        let _reserved = src.get_u16_le();
        let width = src.get_u16_le();
        let height = src.get_u16_le();
        let pts_us = src.get_u64_le();
        Ok(Self {
            codec,
            flags,
            width,
            height,
            pts_us,
        })
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum AudioCodec {
    Pcm16Le = 0,
    Opus = 1,
}

impl TryFrom<u8> for AudioCodec {
    type Error = ProtocolError;

    fn try_from(value: u8) -> Result<Self, Self::Error> {
        match value {
            0 => Ok(Self::Pcm16Le),
            1 => Ok(Self::Opus),
            _ => Err(ProtocolError::InvalidInputPacket("unknown AudioCodec")),
        }
    }
}

/// 12-byte little-endian header placed at the start of `Channel::Audio` payloads.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct AudioFrameHeader {
    pub codec: AudioCodec,
    pub channels: u8,
    pub sample_rate_hz: u16,
    pub pts_us: u64,
}

impl AudioFrameHeader {
    pub fn encode(&self) -> [u8; AUDIO_HEADER_LEN] {
        let mut buf = BytesMut::with_capacity(AUDIO_HEADER_LEN);
        buf.put_u8(self.codec as u8);
        buf.put_u8(self.channels);
        buf.put_u16_le(self.sample_rate_hz);
        buf.put_u64_le(self.pts_us);
        buf.as_ref().try_into().expect("12-byte audio header")
    }

    pub fn decode(mut src: &[u8]) -> Result<Self, ProtocolError> {
        if src.len() < AUDIO_HEADER_LEN {
            return Err(ProtocolError::Incomplete {
                needed: AUDIO_HEADER_LEN,
                available: src.len(),
            });
        }
        let codec = AudioCodec::try_from(src.get_u8())?;
        let channels = src.get_u8();
        let sample_rate_hz = src.get_u16_le();
        let pts_us = src.get_u64_le();
        Ok(Self {
            codec,
            channels,
            sample_rate_hz,
            pts_us,
        })
    }
}

/// Builds a canonical QR pairing URI scanned by the DeskBridge Android app.
pub fn format_pairing_uri(host_ip: &str, tcp_port: u16, udp_port: u16, token: &str, host_name: &str) -> String {
    let encoded_host: String = host_name
        .bytes()
        .map(|b| match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' => (b as char).to_string(),
            b' ' => "%20".into(),
            _ => format!("%{b:02X}"),
        })
        .collect();
    format!("deskbridge://pair?ip={host_ip}&tcp={tcp_port}&udp={udp_port}&token={token}&host={encoded_host}")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn video_and_audio_headers_roundtrip() {
        let vh = VideoFrameHeader {
            codec: VideoCodec::Jpeg,
            flags: 1,
            width: 640,
            height: 480,
            pts_us: 123_456,
        };
        assert_eq!(VideoFrameHeader::decode(&vh.encode()).unwrap(), vh);

        let ah = AudioFrameHeader {
            codec: AudioCodec::Pcm16Le,
            channels: 1,
            sample_rate_hz: 48_000,
            pts_us: 654_321,
        };
        assert_eq!(AudioFrameHeader::decode(&ah.encode()).unwrap(), ah);

        let uri = format_pairing_uri("192.168.8.100", 47200, 47201, "842910", "My PC");
        assert_eq!(
            uri,
            "deskbridge://pair?ip=192.168.8.100&tcp=47200&udp=47201&token=842910&host=My%20PC"
        );
    }
}
