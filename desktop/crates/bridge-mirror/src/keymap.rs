use bridge_protocol::{InputPacket, InputPacketKind};
use serde::{Deserialize, Serialize};

/// Normalized screen coordinate `[0.0, 1.0]`.
#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq)]
pub struct NormPoint {
    pub x: f32,
    pub y: f32,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct WasdPadBinding {
    pub center: NormPoint,
    pub radius: f32,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct MouseLookBinding {
    pub anchor: NormPoint,
    pub sensitivity_x: f32,
    pub sensitivity_y: f32,
    pub fire_button: Option<NormPoint>,
    pub aim_button: Option<NormPoint>,
}

impl MouseLookBinding {
    /// Converts relative mouse delta pixels into a clamped normalized camera-drag point.
    pub fn apply_delta(&self, dx: f32, dy: f32) -> NormPoint {
        NormPoint {
            x: (self.anchor.x + dx * self.sensitivity_x).clamp(0.0, 1.0),
            y: (self.anchor.y + dy * self.sensitivity_y).clamp(0.0, 1.0),
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct TapKeyBinding {
    pub key_name: String,
    pub target: NormPoint,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct KeymapProfile {
    pub name: String,
    pub use_uhid_when_available: bool,
    pub touch_jitter_px: f32,
    pub wasd_pad: Option<WasdPadBinding>,
    pub mouse_look: Option<MouseLookBinding>,
    pub tap_bindings: Vec<TapKeyBinding>,
}

impl Default for KeymapProfile {
    fn default() -> Self {
        Self {
            name: "Default Touch + Keyboard".into(),
            use_uhid_when_available: true,
            touch_jitter_px: 0.0,
            wasd_pad: Some(WasdPadBinding {
                center: NormPoint { x: 0.18, y: 0.72 },
                radius: 0.09,
            }),
            mouse_look: Some(MouseLookBinding {
                anchor: NormPoint { x: 0.72, y: 0.50 },
                sensitivity_x: 0.0018,
                sensitivity_y: 0.0018,
                fire_button: Some(NormPoint { x: 0.88, y: 0.78 }),
                aim_button: Some(NormPoint { x: 0.88, y: 0.54 }),
            }),
            tap_bindings: vec![
                TapKeyBinding {
                    key_name: "Space".into(),
                    target: NormPoint { x: 0.92, y: 0.65 },
                },
                TapKeyBinding {
                    key_name: "KeyR".into(),
                    target: NormPoint { x: 0.80, y: 0.88 },
                },
            ],
        }
    }
}

impl KeymapProfile {
    pub fn to_json(&self) -> Result<String, serde_json::Error> {
        serde_json::to_string_pretty(self)
    }

    pub fn from_json(raw: &str) -> Result<Self, serde_json::Error> {
        serde_json::from_str(raw)
    }

    pub fn to_touch_for_key(&self, key_name: &str, pressed: bool) -> Option<InputPacket> {
        let binding = self.tap_bindings.iter().find(|b| b.key_name == key_name)?;
        Some(InputPacket {
            kind: InputPacketKind::TouchContact,
            pointer_id: 1,
            buttons: u8::from(pressed),
            x: binding.target.x,
            y: binding.target.y,
            aux_a: if pressed { 1.0 } else { 0.0 },
            aux_b: 0.0,
            code: 0,
        })
    }

    pub fn compute_wasd_target(&self, w: bool, a: bool, s: bool, d: bool) -> Option<InputPacket> {
        let pad = self.wasd_pad.as_ref()?;
        let mut dx = 0.0f32;
        let mut dy = 0.0f32;
        if w {
            dy -= 1.0;
        }
        if s {
            dy += 1.0;
        }
        if a {
            dx -= 1.0;
        }
        if d {
            dx += 1.0;
        }
        let active = dx != 0.0 || dy != 0.0;
        let mag = (dx * dx + dy * dy).sqrt();
        let (nx, ny) = if mag > 0.0 {
            (
                (pad.center.x + (dx / mag) * pad.radius).clamp(0.0, 1.0),
                (pad.center.y + (dy / mag) * pad.radius).clamp(0.0, 1.0),
            )
        } else {
            (pad.center.x, pad.center.y)
        };

        Some(InputPacket {
            kind: InputPacketKind::TouchContact,
            pointer_id: 0,
            buttons: u8::from(active),
            x: nx,
            y: ny,
            aux_a: if active { 1.0 } else { 0.0 },
            aux_b: 0.0,
            code: 0,
        })
    }
}

/// Applies optional deterministic pixel jitter offset converted to normalized screen space.
pub fn apply_touch_jitter(
    point: NormPoint,
    jitter_px: f32,
    screen_w: u32,
    screen_h: u32,
    seed: u64,
) -> NormPoint {
    if jitter_px <= 0.0 || screen_w == 0 || screen_h == 0 {
        return point;
    }
    let hx = seed.wrapping_mul(6364136223846793005).wrapping_add(1442695040888963407);
    let hy = hx.wrapping_mul(6364136223846793005).wrapping_add(1);
    let rx = ((hx >> 33) as f32 / (u32::MAX as f32)) * 2.0 - 1.0;
    let ry = ((hy >> 33) as f32 / (u32::MAX as f32)) * 2.0 - 1.0;
    NormPoint {
        x: (point.x + (rx * jitter_px) / screen_w as f32).clamp(0.0, 1.0),
        y: (point.y + (ry * jitter_px) / screen_h as f32).clamp(0.0, 1.0),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn wasd_vector_normalizes_diagonal_radius() {
        let profile = KeymapProfile::default();
        let pkt = profile.compute_wasd_target(true, false, false, true).unwrap();
        let pad = profile.wasd_pad.unwrap();
        let dist = ((pkt.x - pad.center.x).powi(2) + (pkt.y - pad.center.y).powi(2)).sqrt();
        assert!((dist - pad.radius).abs() < 1e-5);
        assert_eq!(pkt.buttons, 1);
    }

    #[test]
    fn keymap_json_roundtrips_and_mouse_look_clamps() {
        let profile = KeymapProfile::default();
        let json = profile.to_json().unwrap();
        let decoded = KeymapProfile::from_json(&json).unwrap();
        assert_eq!(decoded, profile);

        let look = profile.mouse_look.unwrap();
        let p = look.apply_delta(10_000.0, -10_000.0);
        assert_eq!(p.x, 1.0);
        assert_eq!(p.y, 0.0);

        let j = apply_touch_jitter(NormPoint { x: 0.5, y: 0.5 }, 4.0, 1080, 2400, 99);
        assert!((j.x - 0.5).abs() <= 4.0 / 1080.0 + 1e-6);
        assert!((j.y - 0.5).abs() <= 4.0 / 2400.0 + 1e-6);
    }
}
