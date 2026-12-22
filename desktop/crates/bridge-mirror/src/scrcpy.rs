//! `scrcpy 3.x` binary control message encoders (big-endian), standard USB HID report descriptors
//! for `/dev/uhid`, and Annex-B H.264/HEVC NALU framing utilities.

/// `scrcpy` `enum sc_control_msg_type` numeric identifiers.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum ScrcpyMsgType {
    InjectKeycode = 0,
    InjectText = 1,
    InjectTouchEvent = 2,
    InjectScrollEvent = 3,
    GetClipboard = 8,
    SetClipboard = 9,
    UhidCreate = 12,
    UhidInput = 13,
    UhidDestroy = 14,
}

/// Standard USB HID boot keyboard report descriptor (8-byte report: modifiers, reserved, 6 keys).
pub const HID_KEYBOARD_REPORT_DESC: &[u8] = &[
    0x05, 0x01, // Usage Page (Generic Desktop)
    0x09, 0x06, // Usage (Keyboard)
    0xA1, 0x01, // Collection (Application)
    0x05, 0x07, //   Usage Page (Keyboard/Keypad)
    0x19, 0xE0, //   Usage Minimum (Left Control)
    0x29, 0xE7, //   Usage Maximum (Right GUI)
    0x15, 0x00, //   Logical Minimum (0)
    0x25, 0x01, //   Logical Maximum (1)
    0x75, 0x01, //   Report Size (1)
    0x95, 0x08, //   Report Count (8)
    0x81, 0x02, //   Input (Data, Variable, Absolute)
    0x95, 0x01, //   Report Count (1)
    0x75, 0x08, //   Report Size (8)
    0x81, 0x01, //   Input (Constant)
    0x95, 0x06, //   Report Count (6)
    0x75, 0x08, //   Report Size (8)
    0x15, 0x00, //   Logical Minimum (0)
    0x25, 0x65, //   Logical Maximum (101)
    0x05, 0x07, //   Usage Page (Keyboard/Keypad)
    0x19, 0x00, //   Usage Minimum (0)
    0x29, 0x65, //   Usage Maximum (101)
    0x81, 0x00, //   Input (Data, Array)
    0xC0, // End Collection
];

/// Standard USB HID 3-button relative mouse + wheel report descriptor (4-byte report).
pub const HID_MOUSE_REPORT_DESC: &[u8] = &[
    0x05, 0x01, // Usage Page (Generic Desktop)
    0x09, 0x02, // Usage (Mouse)
    0xA1, 0x01, // Collection (Application)
    0x09, 0x01, //   Usage (Pointer)
    0xA1, 0x00, //   Collection (Physical)
    0x05, 0x09, //     Usage Page (Button)
    0x19, 0x01, //     Usage Minimum (1)
    0x29, 0x03, //     Usage Maximum (3)
    0x15, 0x00, //     Logical Minimum (0)
    0x25, 0x01, //     Logical Maximum (1)
    0x95, 0x03, //     Report Count (3)
    0x75, 0x01, //     Report Size (1)
    0x81, 0x02, //     Input (Data, Variable, Absolute)
    0x95, 0x01, //     Report Count (1)
    0x75, 0x05, //     Report Size (5)
    0x81, 0x01, //     Input (Constant)
    0x05, 0x01, //     Usage Page (Generic Desktop)
    0x09, 0x30, //     Usage (X)
    0x09, 0x31, //     Usage (Y)
    0x09, 0x38, //     Usage (Wheel)
    0x15, 0x81, //     Logical Minimum (-127)
    0x25, 0x7F, //     Logical Maximum (127)
    0x75, 0x08, //     Report Size (8)
    0x95, 0x03, //     Report Count (3)
    0x81, 0x06, //     Input (Data, Variable, Relative)
    0xC0, //   End Collection
    0xC0, // End Collection
];

/// Standard USB HID Gamepad report descriptor (9-byte report:
/// LX, LY, RX, RY as i8; LT, RT as u8; 4-bit hat + 4-bit pad; 16 buttons as u16 LE).
pub const HID_GAMEPAD_REPORT_DESC: &[u8] = &[
    0x05, 0x01, // Usage Page (Generic Desktop)
    0x09, 0x05, // Usage (Game Pad)
    0xA1, 0x01, // Collection (Application)
    // 4 analog axes (X, Y, Z, Rz): i8 -127..127
    0x09, 0x30, //   Usage (X)
    0x09, 0x31, //   Usage (Y)
    0x09, 0x32, //   Usage (Z)
    0x09, 0x35, //   Usage (Rz)
    0x15, 0x81, //   Logical Minimum (-127)
    0x25, 0x7F, //   Logical Maximum (127)
    0x75, 0x08, //   Report Size (8)
    0x95, 0x04, //   Report Count (4)
    0x81, 0x02, //   Input (Data, Variable, Absolute)
    // 2 analog triggers (Brake/LT, Accelerator/RT): u8 0..255
    0x05, 0x02, //   Usage Page (Simulation Controls)
    0x09, 0xC5, //   Usage (Brake / LT)
    0x09, 0xC4, //   Usage (Accelerator / RT)
    0x15, 0x00, //   Logical Minimum (0)
    0x26, 0xFF, 0x00, // Logical Maximum (255)
    0x75, 0x08, //   Report Size (8)
    0x95, 0x02, //   Report Count (2)
    0x81, 0x02, //   Input (Data, Variable, Absolute)
    // D-Pad hat switch (0..7, null=8) + 4-bit padding
    0x05, 0x01, //   Usage Page (Generic Desktop)
    0x09, 0x39, //   Usage (Hat switch)
    0x15, 0x00, //   Logical Minimum (0)
    0x25, 0x07, //   Logical Maximum (7)
    0x35, 0x00, //   Physical Minimum (0)
    0x46, 0x3B, 0x01, // Physical Maximum (315)
    0x65, 0x14, //   Unit (Eng Rot: Angular Pos)
    0x75, 0x04, //   Report Size (4)
    0x95, 0x01, //   Report Count (1)
    0x81, 0x42, //   Input (Data, Variable, Absolute, Null State)
    0x75, 0x04, //   Report Size (4)
    0x95, 0x01, //   Report Count (1)
    0x81, 0x01, //   Input (Constant)
    // 16 digital buttons (u16 LE bitmask)
    0x05, 0x09, //   Usage Page (Button)
    0x19, 0x01, //   Usage Minimum (Button 1)
    0x29, 0x10, //   Usage Maximum (Button 16)
    0x15, 0x00, //   Logical Minimum (0)
    0x25, 0x01, //   Logical Maximum (1)
    0x75, 0x01, //   Report Size (1)
    0x95, 0x10, //   Report Count (16)
    0x81, 0x02, //   Input (Data, Variable, Absolute)
    0xC0, // End Collection
];

pub const UHID_KEYBOARD_ID: u16 = 10;
pub const UHID_MOUSE_ID: u16 = 11;
pub const UHID_GAMEPAD_ID: u16 = 12;

/// Normalized Xbox/PS-style gamepad snapshot encoded to a 9-byte HID report.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub struct GamepadHidState {
    pub lx: i8,
    pub ly: i8,
    pub rx: i8,
    pub ry: i8,
    pub lt: u8,
    pub rt: u8,
    /// `0..=7` clockwise starting North; `8` = centered (null state).
    pub hat: u8,
    /// Bitmask for buttons 1..=16 (A=0, B=1, X=3, Y=4, LB=6, RB=7, Back=10, Start=11, LS=13, RS=14).
    pub buttons: u16,
}

impl GamepadHidState {
    pub fn neutral() -> Self {
        Self {
            hat: 8,
            ..Default::default()
        }
    }
}

pub fn encode_gamepad_hid_report(state: &GamepadHidState) -> [u8; 9] {
    let b = state.buttons.to_le_bytes();
    [
        state.lx.clamp(-127, 127) as u8,
        state.ly.clamp(-127, 127) as u8,
        state.rx.clamp(-127, 127) as u8,
        state.ry.clamp(-127, 127) as u8,
        state.lt,
        state.rt,
        state.hat.min(8),
        b[0],
        b[1],
    ]
}

pub fn encode_keyboard_hid_report(modifiers: u8, keys: &[u8]) -> [u8; 8] {
    let mut out = [0u8; 8];
    out[0] = modifiers;
    for (slot, &usage) in out[2..8].iter_mut().zip(keys.iter().take(6)) {
        *slot = usage;
    }
    out
}

pub fn encode_mouse_hid_report(buttons: u8, dx: i8, dy: i8, wheel: i8) -> [u8; 4] {
    [buttons & 0x07, dx as u8, dy as u8, wheel as u8]
}

/// Maps canonical key names (matching `winit::keyboard::KeyCode` debug names) to USB HID usage IDs.
pub fn hid_usage_from_key_name(key: &str) -> Option<u8> {
    if let Some(rest) = key.strip_prefix("Key") {
        if rest.len() == 1 {
            let ch = rest.as_bytes()[0];
            if ch.is_ascii_uppercase() {
                return Some(0x04 + (ch - b'A'));
            }
        }
    }
    if let Some(rest) = key.strip_prefix("Digit") {
        if rest.len() == 1 {
            let d = rest.as_bytes()[0];
            return match d {
                b'1'..=b'9' => Some(0x1E + (d - b'1')),
                b'0' => Some(0x27),
                _ => None,
            };
        }
    }
    match key {
        "Enter" => Some(0x28),
        "Escape" => Some(0x29),
        "Backspace" => Some(0x2A),
        "Tab" => Some(0x2B),
        "Space" => Some(0x2C),
        "Minus" => Some(0x2D),
        "Equal" => Some(0x2E),
        "BracketLeft" => Some(0x2F),
        "BracketRight" => Some(0x30),
        "Backslash" => Some(0x31),
        "Semicolon" => Some(0x33),
        "Quote" => Some(0x34),
        "Backquote" => Some(0x35),
        "Comma" => Some(0x36),
        "Period" => Some(0x37),
        "Slash" => Some(0x38),
        "F1" => Some(0x3A),
        "F2" => Some(0x3B),
        "F3" => Some(0x3C),
        "F4" => Some(0x3D),
        "F5" => Some(0x3E),
        "F6" => Some(0x3F),
        "F7" => Some(0x40),
        "F8" => Some(0x41),
        "F9" => Some(0x42),
        "F10" => Some(0x43),
        "F11" => Some(0x44),
        "F12" => Some(0x45),
        "Delete" => Some(0x4C),
        "ArrowRight" => Some(0x4F),
        "ArrowLeft" => Some(0x50),
        "ArrowDown" => Some(0x51),
        "ArrowUp" => Some(0x52),
        _ => None,
    }
}

pub fn hid_modifier_bit(key: &str) -> u8 {
    match key {
        "ControlLeft" => 1 << 0,
        "ShiftLeft" => 1 << 1,
        "AltLeft" => 1 << 2,
        "SuperLeft" => 1 << 3,
        "ControlRight" => 1 << 4,
        "ShiftRight" => 1 << 5,
        "AltRight" => 1 << 6,
        "SuperRight" => 1 << 7,
        _ => 0,
    }
}

/// Encodes `SC_CONTROL_MSG_TYPE_UHID_CREATE` (type 12, big-endian) matching `scrcpy 3.x`.
pub fn encode_uhid_create(
    id: u16,
    vendor_id: u16,
    product_id: u16,
    name: &str,
    report_desc: &[u8],
) -> Vec<u8> {
    let name_bytes = name.as_bytes();
    let name_len = name_bytes.len().min(u8::MAX as usize);
    let mut out = Vec::with_capacity(1 + 2 + 2 + 2 + 1 + name_len + 2 + report_desc.len());
    out.push(ScrcpyMsgType::UhidCreate as u8);
    out.extend_from_slice(&id.to_be_bytes());
    out.extend_from_slice(&vendor_id.to_be_bytes());
    out.extend_from_slice(&product_id.to_be_bytes());
    out.push(name_len as u8);
    out.extend_from_slice(&name_bytes[..name_len]);
    out.extend_from_slice(&(report_desc.len() as u16).to_be_bytes());
    out.extend_from_slice(report_desc);
    out
}

/// Encodes `SC_CONTROL_MSG_TYPE_UHID_INPUT` (type 13, big-endian).
pub fn encode_uhid_input(id: u16, report_data: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(1 + 2 + 2 + report_data.len());
    out.push(ScrcpyMsgType::UhidInput as u8);
    out.extend_from_slice(&id.to_be_bytes());
    out.extend_from_slice(&(report_data.len() as u16).to_be_bytes());
    out.extend_from_slice(report_data);
    out
}

/// Encodes `SC_CONTROL_MSG_TYPE_UHID_DESTROY` (type 14, big-endian).
pub fn encode_uhid_destroy(id: u16) -> [u8; 3] {
    let id_be = id.to_be_bytes();
    [ScrcpyMsgType::UhidDestroy as u8, id_be[0], id_be[1]]
}

/// Encodes `SC_CONTROL_MSG_TYPE_INJECT_TEXT` (type 1, big-endian length-prefixed UTF-8).
pub fn encode_inject_text(text: &str) -> Vec<u8> {
    let bytes = text.as_bytes();
    let len = bytes.len().min(300);
    let mut out = Vec::with_capacity(5 + len);
    out.push(ScrcpyMsgType::InjectText as u8);
    out.extend_from_slice(&(len as u32).to_be_bytes());
    out.extend_from_slice(&bytes[..len]);
    out
}

/// Encodes `SC_CONTROL_MSG_TYPE_INJECT_SCROLL_EVENT` (type 3, 21 bytes big-endian).
#[allow(clippy::too_many_arguments)]
pub fn encode_inject_scroll_event(
    x: i32,
    y: i32,
    screen_w: u16,
    screen_h: u16,
    hscroll: i16,
    vscroll: i16,
    buttons: u32,
) -> [u8; 21] {
    let mut out = [0u8; 21];
    out[0] = ScrcpyMsgType::InjectScrollEvent as u8;
    out[1..5].copy_from_slice(&x.to_be_bytes());
    out[5..9].copy_from_slice(&y.to_be_bytes());
    out[9..11].copy_from_slice(&screen_w.to_be_bytes());
    out[11..13].copy_from_slice(&screen_h.to_be_bytes());
    out[13..15].copy_from_slice(&hscroll.to_be_bytes());
    out[15..17].copy_from_slice(&vscroll.to_be_bytes());
    out[17..21].copy_from_slice(&buttons.to_be_bytes());
    out
}

/// Converts a shared MobiDock `RemoteInputCommand` into one or two `scrcpy 3.x` binary control packets.
pub fn remote_input_to_scrcpy_packets(
    cmd: &bridge_protocol::pb::RemoteInputCommand,
    screen_w: u16,
    screen_h: u16,
) -> Vec<Vec<u8>> {
    use bridge_protocol::pb::RemoteInputKind;
    let sw = screen_w.max(1);
    let sh = screen_h.max(1);
    let px = (cmd.x.clamp(0.0, 1.0) * sw as f32).round() as i32;
    let py = (cmd.y.clamp(0.0, 1.0) * sh as f32).round() as i32;
    let pointer_id = u64::MAX - 1; // POINTER_ID_GENERIC_FINGER

    match RemoteInputKind::try_from(cmd.kind).unwrap_or(RemoteInputKind::RemoteInputUnspecified) {
        RemoteInputKind::RemoteInputDown => {
            vec![encode_inject_touch_event(0, pointer_id, px, py, sw, sh, 0xFFFF, 1, 1).to_vec()]
        }
        RemoteInputKind::RemoteInputMove => {
            vec![encode_inject_touch_event(2, pointer_id, px, py, sw, sh, 0xFFFF, 0, 1).to_vec()]
        }
        RemoteInputKind::RemoteInputUp => {
            vec![encode_inject_touch_event(1, pointer_id, px, py, sw, sh, 0, 1, 0).to_vec()]
        }
        RemoteInputKind::RemoteInputTap => vec![
            encode_inject_touch_event(0, pointer_id, px, py, sw, sh, 0xFFFF, 1, 1).to_vec(),
            encode_inject_touch_event(1, pointer_id, px, py, sw, sh, 0, 1, 0).to_vec(),
        ],
        RemoteInputKind::RemoteInputScroll => {
            let hs = (cmd.dx * 16.0).clamp(-16.0, 16.0) as i16;
            let vs = (cmd.dy * 16.0).clamp(-16.0, 16.0) as i16;
            vec![encode_inject_scroll_event(px, py, sw, sh, hs, vs, 0).to_vec()]
        }
        RemoteInputKind::RemoteInputText if !cmd.text.is_empty() => {
            vec![encode_inject_text(&cmd.text)]
        }
        RemoteInputKind::RemoteInputBack => vec![
            encode_inject_keycode(0, 4, 0, 0).to_vec(),
            encode_inject_keycode(1, 4, 0, 0).to_vec(),
        ],
        RemoteInputKind::RemoteInputHome => vec![
            encode_inject_keycode(0, 3, 0, 0).to_vec(),
            encode_inject_keycode(1, 3, 0, 0).to_vec(),
        ],
        RemoteInputKind::RemoteInputRecents => vec![
            encode_inject_keycode(0, 187, 0, 0).to_vec(),
            encode_inject_keycode(1, 187, 0, 0).to_vec(),
        ],
        RemoteInputKind::RemoteInputKey => vec![
            encode_inject_keycode(0, cmd.keycode as i32, 0, 0).to_vec(),
            encode_inject_keycode(1, cmd.keycode as i32, 0, 0).to_vec(),
        ],
        _ => Vec::new(),
    }
}

/// Encodes `SC_CONTROL_MSG_TYPE_INJECT_KEYCODE` (type 0, big-endian).
pub fn encode_inject_keycode(action: u8, keycode: i32, repeat: i32, metastate: i32) -> [u8; 14] {
    let mut out = [0u8; 14];
    out[0] = ScrcpyMsgType::InjectKeycode as u8;
    out[1] = action;
    out[2..6].copy_from_slice(&keycode.to_be_bytes());
    out[6..10].copy_from_slice(&repeat.to_be_bytes());
    out[10..14].copy_from_slice(&metastate.to_be_bytes());
    out
}

/// Encodes `SC_CONTROL_MSG_TYPE_INJECT_TOUCH_EVENT` (type 2, big-endian).
#[allow(clippy::too_many_arguments)]
pub fn encode_inject_touch_event(
    action: u8,
    pointer_id: u64,
    x: i32,
    y: i32,
    screen_w: u16,
    screen_h: u16,
    pressure_u16: u16,
    action_button: u32,
    buttons: u32,
) -> [u8; 32] {
    let mut out = [0u8; 32];
    out[0] = ScrcpyMsgType::InjectTouchEvent as u8;
    out[1] = action;
    out[2..10].copy_from_slice(&pointer_id.to_be_bytes());
    out[10..14].copy_from_slice(&x.to_be_bytes());
    out[14..18].copy_from_slice(&y.to_be_bytes());
    out[18..20].copy_from_slice(&screen_w.to_be_bytes());
    out[20..22].copy_from_slice(&screen_h.to_be_bytes());
    out[22..24].copy_from_slice(&pressure_u16.to_be_bytes());
    out[24..28].copy_from_slice(&action_button.to_be_bytes());
    out[28..32].copy_from_slice(&buttons.to_be_bytes());
    out
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct NalUnit<'a> {
    pub data: &'a [u8],
    pub h264_type: u8,
}

impl<'a> NalUnit<'a> {
    pub fn is_keyframe_or_param(&self) -> bool {
        matches!(self.h264_type, 5 | 7 | 8)
    }
}

/// Splits an Annex-B byte stream (`00 00 01` or `00 00 00 01` start codes) into individual NAL units.
pub fn parse_annex_b_nalus(stream: &[u8]) -> Vec<NalUnit<'_>> {
    let mut starts = Vec::new();
    let mut i = 0;
    while i + 3 <= stream.len() {
        if i + 4 <= stream.len()
            && stream[i] == 0
            && stream[i + 1] == 0
            && stream[i + 2] == 0
            && stream[i + 3] == 1
        {
            starts.push((i, i + 4));
            i += 4;
        } else if stream[i] == 0 && stream[i + 1] == 0 && stream[i + 2] == 1 {
            starts.push((i, i + 3));
            i += 3;
        } else {
            i += 1;
        }
    }

    let mut nalus = Vec::with_capacity(starts.len());
    for (idx, &(_, payload_start)) in starts.iter().enumerate() {
        let end = starts
            .get(idx + 1)
            .map(|&(next_start, _)| next_start)
            .unwrap_or(stream.len());
        if payload_start < end {
            let data = &stream[payload_start..end];
            let h264_type = data[0] & 0x1F;
            nalus.push(NalUnit { data, h264_type });
        }
    }
    nalus
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn uhid_create_input_destroy_match_big_endian_wire_format() {
        let create = encode_uhid_create(1, 0x18D1, 0x4EE1, "db-kbd", HID_KEYBOARD_REPORT_DESC);
        assert_eq!(create[0], 12);
        assert_eq!(&create[1..3], &1u16.to_be_bytes());
        assert_eq!(&create[3..5], &0x18D1u16.to_be_bytes());
        assert_eq!(&create[5..7], &0x4EE1u16.to_be_bytes());
        assert_eq!(create[7], 6);
        assert_eq!(&create[8..14], b"db-kbd");
        assert_eq!(
            &create[14..16],
            &(HID_KEYBOARD_REPORT_DESC.len() as u16).to_be_bytes()
        );
        assert_eq!(&create[16..], HID_KEYBOARD_REPORT_DESC);

        let report = [0u8, 0, 0x04, 0, 0, 0, 0, 0]; // 'a' key down
        let input = encode_uhid_input(1, &report);
        assert_eq!(input[0], 13);
        assert_eq!(&input[1..3], &1u16.to_be_bytes());
        assert_eq!(&input[3..5], &8u16.to_be_bytes());
        assert_eq!(&input[5..], &report);

        assert_eq!(encode_uhid_destroy(1), [14, 0, 1]);
    }

    #[test]
    fn touch_and_keycode_encoders_produce_fixed_frames() {
        let key = encode_inject_keycode(0, 66, 0, 0);
        assert_eq!(key[0], 0);
        assert_eq!(&key[2..6], &66i32.to_be_bytes());

        let touch = encode_inject_touch_event(0, 1, 500, 900, 1080, 2400, 0xFFFF, 1, 1);
        assert_eq!(touch.len(), 32);
        assert_eq!(touch[0], 2);
        assert_eq!(&touch[10..14], &500i32.to_be_bytes());
        assert_eq!(&touch[18..20], &1080u16.to_be_bytes());
    }

    #[test]
    fn splits_annex_b_h264_sps_pps_idr_nalus() {
        let stream = [
            0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0x00, 0x1F, // SPS (type 7)
            0x00, 0x00, 0x00, 0x01, 0x68, 0xCE, 0x3C, 0x80, // PPS (type 8)
            0x00, 0x00, 0x01, 0x65, 0x88, 0x84, // IDR (type 5)
        ];
        let nalus = parse_annex_b_nalus(&stream);
        assert_eq!(nalus.len(), 3);
        assert_eq!(nalus[0].h264_type, 7);
        assert_eq!(nalus[1].h264_type, 8);
        assert_eq!(nalus[2].h264_type, 5);
        assert!(nalus.iter().all(|n| n.is_keyframe_or_param()));
    }

    #[test]
    fn encodes_text_scroll_and_translates_remote_input() {
        let txt = encode_inject_text("hi!");
        assert_eq!(txt[0], 1);
        assert_eq!(&txt[1..5], &3u32.to_be_bytes());
        assert_eq!(&txt[5..], b"hi!");

        let scr = encode_inject_scroll_event(100, 200, 720, 1600, 0, 16, 0);
        assert_eq!(scr[0], 3);
        assert_eq!(scr.len(), 21);

        let cmd = bridge_protocol::pb::RemoteInputCommand {
            kind: bridge_protocol::pb::RemoteInputKind::RemoteInputBack as i32,
            ..Default::default()
        };
        let pkts = remote_input_to_scrcpy_packets(&cmd, 720, 1600);
        assert_eq!(pkts.len(), 2);
        assert_eq!(pkts[0][0], 0);
        assert_eq!(&pkts[0][2..6], &4i32.to_be_bytes());
    }

    #[test]
    fn gamepad_keyboard_and_mouse_hid_reports_match_descriptors() {
        let gp = GamepadHidState {
            lx: -127,
            ly: 64,
            rx: 127,
            ry: -64,
            lt: 200,
            rt: 255,
            hat: 2,
            buttons: 0x0003,
        };
        let r = encode_gamepad_hid_report(&gp);
        assert_eq!(r.len(), 9);
        assert_eq!(r[0] as i8, -127);
        assert_eq!(r[4], 200);
        assert_eq!(r[5], 255);
        assert_eq!(r[6], 2);
        assert_eq!(u16::from_le_bytes([r[7], r[8]]), 0x0003);

        assert_eq!(hid_usage_from_key_name("KeyW"), Some(0x1A));
        assert_eq!(hid_usage_from_key_name("Space"), Some(0x2C));
        assert_eq!(hid_modifier_bit("ShiftLeft"), 0x02);

        let kbd = encode_keyboard_hid_report(0x02, &[0x04, 0x1A]);
        assert_eq!(kbd, [0x02, 0x00, 0x04, 0x1A, 0, 0, 0, 0]);
        let ms = encode_mouse_hid_report(0x01, -5, 10, -1);
        assert_eq!(ms, [0x01, (-5i8) as u8, 10, (-1i8) as u8]);
    }
}
