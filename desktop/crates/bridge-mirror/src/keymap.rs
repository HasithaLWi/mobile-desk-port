use std::{
    fs,
    path::{Path, PathBuf},
};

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

/// Active input backend used during Game Mode (Pro Mode / `scrcpy-server`).
#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq, Default)]
pub enum GameInputBackend {
    #[default]
    TouchMapper,
    UhidKeyboardMouse,
    UhidGamepad,
}

/// User-selectable hotkey to lock/unlock cursor & enter/exit Game Mode.
#[derive(Debug, Clone, Copy, Serialize, Deserialize, PartialEq, Eq, Default)]
pub enum GameToggleKey {
    #[default]
    F1,
    Backquote,
}

fn default_profile_id() -> String {
    "fps-touch".into()
}

fn default_true() -> bool {
    true
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct KeymapProfile {
    #[serde(default = "default_profile_id")]
    pub id: String,
    pub name: String,
    #[serde(default)]
    pub backend: GameInputBackend,
    #[serde(default)]
    pub toggle_key: GameToggleKey,
    #[serde(default = "default_true")]
    pub use_uhid_when_available: bool,
    pub wasd_pad: Option<WasdPadBinding>,
    pub mouse_look: Option<MouseLookBinding>,
    pub tap_bindings: Vec<TapKeyBinding>,
}

impl Default for KeymapProfile {
    fn default() -> Self {
        Self::fps_touch_preset()
    }
}

impl KeymapProfile {
    pub fn fps_touch_preset() -> Self {
        Self {
            id: "fps-touch".into(),
            name: "FPS Touch Template".into(),
            backend: GameInputBackend::TouchMapper,
            toggle_key: GameToggleKey::F1,
            use_uhid_when_available: false,
            wasd_pad: Some(WasdPadBinding {
                center: NormPoint { x: 0.18, y: 0.72 },
                radius: 0.09,
            }),
            mouse_look: Some(MouseLookBinding {
                anchor: NormPoint { x: 0.70, y: 0.50 },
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
                TapKeyBinding {
                    key_name: "KeyC".into(),
                    target: NormPoint { x: 0.80, y: 0.74 },
                },
            ],
        }
    }

    pub fn moba_action_preset() -> Self {
        Self {
            id: "moba-action".into(),
            name: "MOBA / Action Touch".into(),
            backend: GameInputBackend::TouchMapper,
            toggle_key: GameToggleKey::F1,
            use_uhid_when_available: false,
            wasd_pad: Some(WasdPadBinding {
                center: NormPoint { x: 0.16, y: 0.75 },
                radius: 0.10,
            }),
            mouse_look: None,
            tap_bindings: vec![
                TapKeyBinding {
                    key_name: "KeyJ".into(),
                    target: NormPoint { x: 0.88, y: 0.78 },
                },
                TapKeyBinding {
                    key_name: "KeyK".into(),
                    target: NormPoint { x: 0.79, y: 0.84 },
                },
                TapKeyBinding {
                    key_name: "KeyL".into(),
                    target: NormPoint { x: 0.77, y: 0.67 },
                },
                TapKeyBinding {
                    key_name: "KeyU".into(),
                    target: NormPoint { x: 0.86, y: 0.58 },
                },
            ],
        }
    }

    pub fn uhid_kbm_preset() -> Self {
        Self {
            id: "uhid-kbm".into(),
            name: "Native KB + Mouse (UHID)".into(),
            backend: GameInputBackend::UhidKeyboardMouse,
            toggle_key: GameToggleKey::F1,
            use_uhid_when_available: true,
            wasd_pad: None,
            mouse_look: None,
            tap_bindings: Vec::new(),
        }
    }

    pub fn uhid_gamepad_preset() -> Self {
        Self {
            id: "uhid-gamepad".into(),
            name: "Native Controller (UHID)".into(),
            backend: GameInputBackend::UhidGamepad,
            toggle_key: GameToggleKey::F1,
            use_uhid_when_available: true,
            wasd_pad: None,
            mouse_look: None,
            tap_bindings: Vec::new(),
        }
    }

    pub fn starter_profiles() -> Vec<Self> {
        vec![
            Self::fps_touch_preset(),
            Self::moba_action_preset(),
            Self::uhid_kbm_preset(),
            Self::uhid_gamepad_preset(),
        ]
    }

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

pub fn sanitize_profile_id(id: &str) -> String {
    let cleaned: String = id
        .trim()
        .chars()
        .map(|c| {
            if c.is_ascii_alphanumeric() || c == '-' || c == '_' {
                c.to_ascii_lowercase()
            } else {
                '-'
            }
        })
        .collect();
    let trimmed = cleaned.trim_matches('-');
    if trimmed.is_empty() {
        "custom-profile".into()
    } else {
        trimmed.chars().take(48).collect()
    }
}

pub fn default_keymaps_dir() -> Option<PathBuf> {
    std::env::var_os("APPDATA")
        .or_else(|| std::env::var_os("USERPROFILE"))
        .map(|base| PathBuf::from(base).join("MobiDock").join("keymaps"))
}

pub fn load_profiles_from_dir(dir: &Path) -> Vec<KeymapProfile> {
    let mut profiles = KeymapProfile::starter_profiles();
    if let Ok(entries) = fs::read_dir(dir) {
        for entry in entries.flatten() {
            let path = entry.path();
            if path.extension().and_then(|e| e.to_str()) != Some("json") {
                continue;
            }
            if let Ok(raw) = fs::read_to_string(&path) {
                if let Ok(p) = KeymapProfile::from_json(&raw) {
                    if let Some(existing) = profiles.iter_mut().find(|e| e.id == p.id) {
                        *existing = p;
                    } else {
                        profiles.push(p);
                    }
                }
            }
        }
    }
    profiles
}

pub fn save_profile_to_dir(dir: &Path, profile: &KeymapProfile) -> Result<KeymapProfile, String> {
    fs::create_dir_all(dir).map_err(|e| format!("create keymaps dir: {e}"))?;
    let mut saved = profile.clone();
    saved.id = sanitize_profile_id(&profile.id);
    let path = dir.join(format!("{}.json", saved.id));
    let json = saved.to_json().map_err(|e| format!("serialize profile: {e}"))?;
    fs::write(&path, json).map_err(|e| format!("write profile: {e}"))?;
    Ok(saved)
}

pub fn delete_profile_from_dir(dir: &Path, id: &str) -> Result<(), String> {
    let safe_id = sanitize_profile_id(id);
    let path = dir.join(format!("{safe_id}.json"));
    if path.exists() {
        fs::remove_file(path).map_err(|e| format!("delete profile: {e}"))?;
    }
    Ok(())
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
    }

    #[test]
    fn profile_store_saves_loads_and_deletes_custom_json() {
        let dir = std::env::temp_dir().join("mobidock-keymap-store-test");
        let _ = fs::remove_dir_all(&dir);
        let mut custom = KeymapProfile::moba_action_preset();
        custom.id = "My Game!".into();
        custom.name = "My Game".into();
        let saved = save_profile_to_dir(&dir, &custom).unwrap();
        assert_eq!(saved.id, "my-game");

        let list = load_profiles_from_dir(&dir);
        assert!(list.iter().any(|p| p.id == "my-game"));

        delete_profile_from_dir(&dir, &saved.id).unwrap();
        let after = load_profiles_from_dir(&dir);
        assert!(!after.iter().any(|p| p.id == "my-game"));
        let _ = fs::remove_dir_all(&dir);
    }
}
