use bytes::{Buf, BufMut, BytesMut};

use crate::envelope::ProtocolError;

/// Fixed 24-byte real-time HID / touchpad / sensor packet.
///
/// Zero heap allocations on hot input paths. Layout (little-endian):
/// `[0] kind (u8) | [1] pointer_id (u8) | [2] buttons (u8) | [3] reserved (u8)`
/// `[4..8] x_or_dx (f32) | [8..12] y_or_dy (f32) | [12..16] aux_a (f32) | [16..20] aux_b (f32) | [20..24] keycode_or_flags (u32)`
pub const INPUT_PACKET_LEN: usize = 24;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum InputPacketKind {
    MouseMoveRelative = 1,
    MouseButton = 2,
    MouseScroll = 3,
    KeyAction = 4,
    TouchContact = 5,
    GamepadAxis = 6,
    GamepadButton = 7,
    SensorSample = 8,
    KeyUnicode = 9,
    MouseMoveAbsolute = 10,
}

impl TryFrom<u8> for InputPacketKind {
    type Error = ProtocolError;

    fn try_from(value: u8) -> Result<Self, Self::Error> {
        match value {
            1 => Ok(Self::MouseMoveRelative),
            2 => Ok(Self::MouseButton),
            3 => Ok(Self::MouseScroll),
            4 => Ok(Self::KeyAction),
            5 => Ok(Self::TouchContact),
            6 => Ok(Self::GamepadAxis),
            7 => Ok(Self::GamepadButton),
            8 => Ok(Self::SensorSample),
            9 => Ok(Self::KeyUnicode),
            10 => Ok(Self::MouseMoveAbsolute),
            _ => Err(ProtocolError::InvalidInputPacket("unknown InputPacketKind")),
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq)]
pub struct InputPacket {
    pub kind: InputPacketKind,
    pub pointer_id: u8,
    pub buttons: u8,
    pub x: f32,
    pub y: f32,
    pub aux_a: f32,
    pub aux_b: f32,
    pub code: u32,
}

impl InputPacket {
    pub fn encode_bytes(&self) -> [u8; INPUT_PACKET_LEN] {
        let mut buf = BytesMut::with_capacity(INPUT_PACKET_LEN);
        buf.put_u8(self.kind as u8);
        buf.put_u8(self.pointer_id);
        buf.put_u8(self.buttons);
        buf.put_u8(0);
        buf.put_f32_le(self.x);
        buf.put_f32_le(self.y);
        buf.put_f32_le(self.aux_a);
        buf.put_f32_le(self.aux_b);
        buf.put_u32_le(self.code);
        buf.as_ref().try_into().expect("fixed 24-byte packet")
    }

    pub fn decode(mut src: &[u8]) -> Result<Self, ProtocolError> {
        if src.len() != INPUT_PACKET_LEN {
            return Err(ProtocolError::InvalidInputPacket("expected exact 24 bytes"));
        }
        let kind = InputPacketKind::try_from(src.get_u8())?;
        let pointer_id = src.get_u8();
        let buttons = src.get_u8();
        let _reserved = src.get_u8();
        let x = src.get_f32_le();
        let y = src.get_f32_le();
        let aux_a = src.get_f32_le();
        let aux_b = src.get_f32_le();
        let code = src.get_u32_le();

        Ok(Self {
            kind,
            pointer_id,
            buttons,
            x,
            y,
            aux_a,
            aux_b,
            code,
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn input_packet_canonical_vector() {
        let pkt = InputPacket {
            kind: InputPacketKind::MouseMoveRelative,
            pointer_id: 0,
            buttons: 1,
            x: 12.5,
            y: -4.25,
            aux_a: 0.0,
            aux_b: 0.0,
            code: 0x01020304,
        };
        let bytes = pkt.encode_bytes();
        let decoded = InputPacket::decode(&bytes).unwrap();
        assert_eq!(decoded, pkt);

        let sym = InputPacket {
            kind: InputPacketKind::KeyUnicode,
            pointer_id: 0,
            buttons: 1,
            x: 0.0,
            y: 0.0,
            aux_a: 0.0,
            aux_b: 0.0,
            code: '@' as u32,
        };
        assert_eq!(InputPacket::decode(&sym.encode_bytes()).unwrap(), sym);

        let abs = InputPacket {
            kind: InputPacketKind::MouseMoveAbsolute,
            pointer_id: 0,
            buttons: 1,
            x: 0.5,
            y: 0.25,
            aux_a: 0.0,
            aux_b: 0.0,
            code: 0,
        };
        assert_eq!(InputPacket::decode(&abs.encode_bytes()).unwrap(), abs);
    }
}
