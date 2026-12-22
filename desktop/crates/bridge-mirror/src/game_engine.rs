//! Stateful Game Mode input engine translating keyboard/mouse/gamepad events
//! into `scrcpy 3.x` binary packets (concurrent multi-touch `pointer_id 0..9`
//! or standard `/dev/uhid` keyboard, mouse, and gamepad reports).

use std::collections::{BTreeSet, HashMap};

use crate::{
    keymap::{GameInputBackend, KeymapProfile, NormPoint},
    scrcpy::{
        encode_gamepad_hid_report, encode_inject_touch_event, encode_keyboard_hid_report,
        encode_mouse_hid_report, encode_uhid_create, encode_uhid_destroy, encode_uhid_input,
        hid_modifier_bit, hid_usage_from_key_name, GamepadHidState, HID_GAMEPAD_REPORT_DESC,
        HID_KEYBOARD_REPORT_DESC, HID_MOUSE_REPORT_DESC, UHID_GAMEPAD_ID, UHID_KEYBOARD_ID,
        UHID_MOUSE_ID,
    },
};

const PTR_WASD: u64 = 0;
const PTR_LOOK: u64 = 1;
const PTR_FIRE: u64 = 2;
const PTR_AIM: u64 = 3;
const PTR_TAP_FIRST: u64 = 4; // 4..=9 (up to 6 simultaneous tap bindings)

const ACTION_DOWN: u8 = 0;
const ACTION_UP: u8 = 1;
const ACTION_MOVE: u8 = 2;

const LOOK_SAFE_MIN_X: f32 = 0.25;
const LOOK_SAFE_MAX_X: f32 = 0.90;
const LOOK_SAFE_MIN_Y: f32 = 0.15;
const LOOK_SAFE_MAX_Y: f32 = 0.85;

pub struct GameInputEngine {
    profile: KeymapProfile,
    screen_w: u16,
    screen_h: u16,
    active: bool,

    // Touch-mapper state
    wasd: [bool; 4], // W, A, S, D
    wasd_down: bool,
    wasd_pos: NormPoint,
    look_down: bool,
    look_pos: NormPoint,
    fire_down: bool,
    aim_down: bool,
    tap_slots: HashMap<String, (u64, NormPoint)>,

    // UHID keyboard/mouse state
    uhid_mods: u8,
    uhid_keys: BTreeSet<u8>,
    uhid_mouse_buttons: u8,
    uhid_gamepad: GamepadHidState,
}

impl GameInputEngine {
    pub fn new(profile: KeymapProfile, screen_w: u16, screen_h: u16) -> Self {
        let wasd_pos = profile
            .wasd_pad
            .as_ref()
            .map(|p| p.center)
            .unwrap_or(NormPoint { x: 0.18, y: 0.72 });
        let look_pos = profile
            .mouse_look
            .as_ref()
            .map(|p| p.anchor)
            .unwrap_or(NormPoint { x: 0.70, y: 0.50 });
        Self {
            profile,
            screen_w: screen_w.max(1),
            screen_h: screen_h.max(1),
            active: false,
            wasd: [false; 4],
            wasd_down: false,
            wasd_pos,
            look_down: false,
            look_pos,
            fire_down: false,
            aim_down: false,
            tap_slots: HashMap::new(),
            uhid_mods: 0,
            uhid_keys: BTreeSet::new(),
            uhid_mouse_buttons: 0,
            uhid_gamepad: GamepadHidState::neutral(),
        }
    }

    pub fn profile(&self) -> &KeymapProfile {
        &self.profile
    }

    pub fn is_active(&self) -> bool {
        self.active
    }

    pub fn set_screen_size(&mut self, width: u16, height: u16) {
        self.screen_w = width.max(1);
        self.screen_h = height.max(1);
    }

    pub fn set_profile(&mut self, profile: KeymapProfile) -> Vec<Vec<u8>> {
        let mut out = if self.active {
            self.deactivate()
        } else {
            Vec::new()
        };
        self.profile = profile;
        self.wasd_pos = self
            .profile
            .wasd_pad
            .as_ref()
            .map(|p| p.center)
            .unwrap_or(NormPoint { x: 0.18, y: 0.72 });
        self.look_pos = self
            .profile
            .mouse_look
            .as_ref()
            .map(|p| p.anchor)
            .unwrap_or(NormPoint { x: 0.70, y: 0.50 });
        out.shrink_to_fit();
        out
    }

    pub fn activate(&mut self) -> Vec<Vec<u8>> {
        if self.active {
            return Vec::new();
        }
        self.active = true;
        match self.profile.backend {
            GameInputBackend::TouchMapper => Vec::new(),
            GameInputBackend::UhidKeyboardMouse => vec![
                encode_uhid_create(
                    UHID_KEYBOARD_ID,
                    0x18D1,
                    0x4EE1,
                    "MobiDock-KBD",
                    HID_KEYBOARD_REPORT_DESC,
                ),
                encode_uhid_create(
                    UHID_MOUSE_ID,
                    0x18D1,
                    0x4EE2,
                    "MobiDock-Mouse",
                    HID_MOUSE_REPORT_DESC,
                ),
            ],
            GameInputBackend::UhidGamepad => vec![encode_uhid_create(
                UHID_GAMEPAD_ID,
                0x045E,
                0x028E,
                "MobiDock-Gamepad",
                HID_GAMEPAD_REPORT_DESC,
            )],
        }
    }

    pub fn deactivate(&mut self) -> Vec<Vec<u8>> {
        if !self.active {
            return Vec::new();
        }
        let mut pkts = self.release_all();
        match self.profile.backend {
            GameInputBackend::TouchMapper => {}
            GameInputBackend::UhidKeyboardMouse => {
                pkts.push(encode_uhid_destroy(UHID_KEYBOARD_ID).to_vec());
                pkts.push(encode_uhid_destroy(UHID_MOUSE_ID).to_vec());
            }
            GameInputBackend::UhidGamepad => {
                pkts.push(encode_uhid_destroy(UHID_GAMEPAD_ID).to_vec());
            }
        }
        self.active = false;
        pkts
    }

    pub fn release_all(&mut self) -> Vec<Vec<u8>> {
        let mut pkts = Vec::new();
        if self.wasd_down {
            pkts.push(self.touch_pkt(ACTION_UP, PTR_WASD, self.wasd_pos));
            self.wasd_down = false;
        }
        self.wasd = [false; 4];

        if self.look_down {
            pkts.push(self.touch_pkt(ACTION_UP, PTR_LOOK, self.look_pos));
            self.look_down = false;
        }
        if self.fire_down {
            if let Some(p) = self.profile.mouse_look.as_ref().and_then(|m| m.fire_button) {
                pkts.push(self.touch_pkt(ACTION_UP, PTR_FIRE, p));
            }
            self.fire_down = false;
        }
        if self.aim_down {
            if let Some(p) = self.profile.mouse_look.as_ref().and_then(|m| m.aim_button) {
                pkts.push(self.touch_pkt(ACTION_UP, PTR_AIM, p));
            }
            self.aim_down = false;
        }
        let held_taps: Vec<(u64, NormPoint)> = self.tap_slots.drain().map(|(_, v)| v).collect();
        for (slot, pos) in held_taps {
            pkts.push(self.touch_pkt(ACTION_UP, slot, pos));
        }

        if self.uhid_mods != 0 || !self.uhid_keys.is_empty() {
            self.uhid_mods = 0;
            self.uhid_keys.clear();
            let report = encode_keyboard_hid_report(0, &[]);
            pkts.push(encode_uhid_input(UHID_KEYBOARD_ID, &report));
        }
        if self.uhid_mouse_buttons != 0 {
            self.uhid_mouse_buttons = 0;
            let report = encode_mouse_hid_report(0, 0, 0, 0);
            pkts.push(encode_uhid_input(UHID_MOUSE_ID, &report));
        }
        if self.uhid_gamepad != GamepadHidState::neutral() {
            self.uhid_gamepad = GamepadHidState::neutral();
            let report = encode_gamepad_hid_report(&self.uhid_gamepad);
            pkts.push(encode_uhid_input(UHID_GAMEPAD_ID, &report));
        }
        pkts
    }

    pub fn handle_key(&mut self, key_name: &str, pressed: bool) -> Vec<Vec<u8>> {
        if !self.active {
            return Vec::new();
        }
        match self.profile.backend {
            GameInputBackend::TouchMapper => self.handle_key_touch(key_name, pressed),
            GameInputBackend::UhidKeyboardMouse => self.handle_key_uhid(key_name, pressed),
            GameInputBackend::UhidGamepad => self.handle_key_as_gamepad(key_name, pressed),
        }
    }

    pub fn handle_mouse_motion(&mut self, dx: f32, dy: f32) -> Vec<Vec<u8>> {
        if !self.active || (dx == 0.0 && dy == 0.0) {
            return Vec::new();
        }
        match self.profile.backend {
            GameInputBackend::TouchMapper => {
                let Some(look) = self.profile.mouse_look.clone() else {
                    return Vec::new();
                };
                let mut pkts = Vec::new();
                if !self.look_down {
                    self.look_pos = look.anchor;
                    self.look_down = true;
                    pkts.push(self.touch_pkt(ACTION_DOWN, PTR_LOOK, self.look_pos));
                }
                let next_x = self.look_pos.x + dx * look.sensitivity_x;
                let next_y = self.look_pos.y + dy * look.sensitivity_y;
                if next_x < LOOK_SAFE_MIN_X
                    || next_x > LOOK_SAFE_MAX_X
                    || next_y < LOOK_SAFE_MIN_Y
                    || next_y > LOOK_SAFE_MAX_Y
                {
                    // Auto-recenter camera drag finger smoothly so 360° look never hits screen edge.
                    pkts.push(self.touch_pkt(ACTION_UP, PTR_LOOK, self.look_pos));
                    self.look_pos = look.anchor;
                    pkts.push(self.touch_pkt(ACTION_DOWN, PTR_LOOK, self.look_pos));
                    let rec_x = (look.anchor.x + dx * look.sensitivity_x).clamp(0.05, 0.95);
                    let rec_y = (look.anchor.y + dy * look.sensitivity_y).clamp(0.05, 0.95);
                    self.look_pos = NormPoint { x: rec_x, y: rec_y };
                    pkts.push(self.touch_pkt(ACTION_MOVE, PTR_LOOK, self.look_pos));
                } else {
                    self.look_pos = NormPoint { x: next_x, y: next_y };
                    pkts.push(self.touch_pkt(ACTION_MOVE, PTR_LOOK, self.look_pos));
                }
                pkts
            }
            GameInputBackend::UhidKeyboardMouse => {
                let mx = dx.round().clamp(-127.0, 127.0) as i8;
                let my = dy.round().clamp(-127.0, 127.0) as i8;
                let report = encode_mouse_hid_report(self.uhid_mouse_buttons, mx, my, 0);
                vec![encode_uhid_input(UHID_MOUSE_ID, &report)]
            }
            GameInputBackend::UhidGamepad => {
                self.uhid_gamepad.rx = (dx * 4.0).round().clamp(-127.0, 127.0) as i8;
                self.uhid_gamepad.ry = (dy * 4.0).round().clamp(-127.0, 127.0) as i8;
                let report = encode_gamepad_hid_report(&self.uhid_gamepad);
                vec![encode_uhid_input(UHID_GAMEPAD_ID, &report)]
            }
        }
    }

    pub fn handle_mouse_button(&mut self, button: u8, pressed: bool) -> Vec<Vec<u8>> {
        // button: 0 = left, 1 = right, 2 = middle
        if !self.active {
            return Vec::new();
        }
        match self.profile.backend {
            GameInputBackend::TouchMapper => {
                let mut pkts = Vec::new();
                if button == 0 {
                    if let Some(p) = self.profile.mouse_look.as_ref().and_then(|m| m.fire_button) {
                        if pressed && !self.fire_down {
                            self.fire_down = true;
                            pkts.push(self.touch_pkt(ACTION_DOWN, PTR_FIRE, p));
                        } else if !pressed && self.fire_down {
                            self.fire_down = false;
                            pkts.push(self.touch_pkt(ACTION_UP, PTR_FIRE, p));
                        }
                    }
                } else if button == 1 {
                    if let Some(p) = self.profile.mouse_look.as_ref().and_then(|m| m.aim_button) {
                        if pressed && !self.aim_down {
                            self.aim_down = true;
                            pkts.push(self.touch_pkt(ACTION_DOWN, PTR_AIM, p));
                        } else if !pressed && self.aim_down {
                            self.aim_down = false;
                            pkts.push(self.touch_pkt(ACTION_UP, PTR_AIM, p));
                        }
                    }
                }
                pkts
            }
            GameInputBackend::UhidKeyboardMouse => {
                let bit = match button {
                    0 => 1 << 0,
                    1 => 1 << 1,
                    2 => 1 << 2,
                    _ => 0,
                };
                if pressed {
                    self.uhid_mouse_buttons |= bit;
                } else {
                    self.uhid_mouse_buttons &= !bit;
                }
                let report = encode_mouse_hid_report(self.uhid_mouse_buttons, 0, 0, 0);
                vec![encode_uhid_input(UHID_MOUSE_ID, &report)]
            }
            GameInputBackend::UhidGamepad => {
                if button == 0 {
                    self.uhid_gamepad.rt = if pressed { 255 } else { 0 };
                } else if button == 1 {
                    self.uhid_gamepad.lt = if pressed { 255 } else { 0 };
                }
                let report = encode_gamepad_hid_report(&self.uhid_gamepad);
                vec![encode_uhid_input(UHID_GAMEPAD_ID, &report)]
            }
        }
    }

    pub fn handle_mouse_wheel(&mut self, dy: f32) -> Vec<Vec<u8>> {
        if !self.active || self.profile.backend != GameInputBackend::UhidKeyboardMouse {
            return Vec::new();
        }
        let wheel = dy.round().clamp(-127.0, 127.0) as i8;
        if wheel == 0 {
            return Vec::new();
        }
        let report = encode_mouse_hid_report(self.uhid_mouse_buttons, 0, 0, wheel);
        vec![encode_uhid_input(UHID_MOUSE_ID, &report)]
    }

    pub fn handle_gamepad_state(&mut self, state: GamepadHidState) -> Vec<Vec<u8>> {
        if !self.active || self.profile.backend != GameInputBackend::UhidGamepad {
            return Vec::new();
        }
        if self.uhid_gamepad == state {
            return Vec::new();
        }
        self.uhid_gamepad = state;
        let report = encode_gamepad_hid_report(&state);
        vec![encode_uhid_input(UHID_GAMEPAD_ID, &report)]
    }

    fn handle_key_touch(&mut self, key_name: &str, pressed: bool) -> Vec<Vec<u8>> {
        let mut pkts = Vec::new();
        let wasd_idx = match key_name {
            "KeyW" | "ArrowUp" => Some(0),
            "KeyA" | "ArrowLeft" => Some(1),
            "KeyS" | "ArrowDown" => Some(2),
            "KeyD" | "ArrowRight" => Some(3),
            _ => None,
        };
        if let Some(i) = wasd_idx {
            if self.profile.wasd_pad.is_some() && self.wasd[i] != pressed {
                self.wasd[i] = pressed;
                if let Some(target) = self
                    .profile
                    .compute_wasd_target(self.wasd[0], self.wasd[1], self.wasd[2], self.wasd[3])
                {
                    let pos = NormPoint {
                        x: target.x,
                        y: target.y,
                    };
                    if target.buttons != 0 {
                        let action = if self.wasd_down {
                            ACTION_MOVE
                        } else {
                            ACTION_DOWN
                        };
                        self.wasd_down = true;
                        self.wasd_pos = pos;
                        pkts.push(self.touch_pkt(action, PTR_WASD, pos));
                    } else if self.wasd_down {
                        self.wasd_down = false;
                        self.wasd_pos = pos;
                        pkts.push(self.touch_pkt(ACTION_UP, PTR_WASD, pos));
                    }
                }
                return pkts;
            }
        }

        if let Some(binding) = self
            .profile
            .tap_bindings
            .iter()
            .find(|b| b.key_name == key_name)
        {
            if pressed {
                if !self.tap_slots.contains_key(key_name) {
                    let used: BTreeSet<u64> = self.tap_slots.values().map(|(s, _)| *s).collect();
                    if let Some(slot) = (PTR_TAP_FIRST..=9).find(|s| !used.contains(s)) {
                        self.tap_slots.insert(key_name.to_string(), (slot, binding.target));
                        pkts.push(self.touch_pkt(ACTION_DOWN, slot, binding.target));
                    }
                }
            } else if let Some((slot, pos)) = self.tap_slots.remove(key_name) {
                pkts.push(self.touch_pkt(ACTION_UP, slot, pos));
            }
        }
        pkts
    }

    fn handle_key_uhid(&mut self, key_name: &str, pressed: bool) -> Vec<Vec<u8>> {
        let mut changed = false;
        let mod_bit = hid_modifier_bit(key_name);
        if mod_bit != 0 {
            let prev = self.uhid_mods;
            if pressed {
                self.uhid_mods |= mod_bit;
            } else {
                self.uhid_mods &= !mod_bit;
            }
            changed = self.uhid_mods != prev;
        } else if let Some(usage) = hid_usage_from_key_name(key_name) {
            changed = if pressed {
                self.uhid_keys.insert(usage)
            } else {
                self.uhid_keys.remove(&usage)
            };
        }
        if !changed {
            return Vec::new();
        }
        let keys: Vec<u8> = self.uhid_keys.iter().copied().take(6).collect();
        let report = encode_keyboard_hid_report(self.uhid_mods, &keys);
        vec![encode_uhid_input(UHID_KEYBOARD_ID, &report)]
    }

    fn handle_key_as_gamepad(&mut self, key_name: &str, pressed: bool) -> Vec<Vec<u8>> {
        let idx = match key_name {
            "KeyW" => Some(0),
            "KeyA" => Some(1),
            "KeyS" => Some(2),
            "KeyD" => Some(3),
            _ => None,
        };
        if let Some(i) = idx {
            self.wasd[i] = pressed;
            let mut dx = 0i8;
            let mut dy = 0i8;
            if self.wasd[1] {
                dx -= 127;
            }
            if self.wasd[3] {
                dx += 127;
            }
            if self.wasd[0] {
                dy -= 127;
            }
            if self.wasd[2] {
                dy += 127;
            }
            self.uhid_gamepad.lx = dx;
            self.uhid_gamepad.ly = dy;
        } else {
            let bit = match key_name {
                "Space" => 1 << 0,      // A
                "KeyC" => 1 << 1,       // B
                "KeyR" => 1 << 3,       // X
                "KeyE" => 1 << 4,       // Y
                "KeyQ" => 1 << 6,       // LB
                "KeyF" => 1 << 7,       // RB
                "Enter" => 1 << 11,     // Start
                _ => 0,
            };
            if bit == 0 {
                return Vec::new();
            }
            if pressed {
                self.uhid_gamepad.buttons |= bit;
            } else {
                self.uhid_gamepad.buttons &= !bit;
            }
        }
        let report = encode_gamepad_hid_report(&self.uhid_gamepad);
        vec![encode_uhid_input(UHID_GAMEPAD_ID, &report)]
    }

    fn touch_pkt(&self, action: u8, pointer_id: u64, pos: NormPoint) -> Vec<u8> {
        let px = (pos.x.clamp(0.0, 1.0) * self.screen_w as f32).round() as i32;
        let py = (pos.y.clamp(0.0, 1.0) * self.screen_h as f32).round() as i32;
        let pressure = if action == ACTION_UP { 0 } else { 0xFFFF };
        let buttons = if action == ACTION_UP { 0 } else { 1 };
        encode_inject_touch_event(
            action,
            pointer_id,
            px,
            py,
            self.screen_w,
            self.screen_h,
            pressure,
            buttons,
            buttons,
        )
        .to_vec()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn wasd_and_tap_keys_use_distinct_multitouch_slots_and_release_cleanly() {
        let mut eng = GameInputEngine::new(KeymapProfile::fps_touch_preset(), 1600, 720);
        assert!(eng.activate().is_empty());

        let w = eng.handle_key("KeyW", true);
        assert_eq!(w.len(), 1);
        assert_eq!(w[0][1], ACTION_DOWN);
        assert_eq!(u64::from_be_bytes(w[0][2..10].try_into().unwrap()), PTR_WASD);

        let jump = eng.handle_key("Space", true);
        assert_eq!(jump.len(), 1);
        let jump_slot = u64::from_be_bytes(jump[0][2..10].try_into().unwrap());
        assert!(jump_slot >= PTR_TAP_FIRST);

        let fire = eng.handle_mouse_button(0, true);
        assert_eq!(u64::from_be_bytes(fire[0][2..10].try_into().unwrap()), PTR_FIRE);

        let flushed = eng.release_all();
        assert_eq!(flushed.len(), 3);
        assert!(flushed.iter().all(|p| p[1] == ACTION_UP));
    }

    #[test]
    fn mouse_look_auto_recenters_near_screen_edge() {
        let mut eng = GameInputEngine::new(KeymapProfile::fps_touch_preset(), 1600, 720);
        eng.activate();
        let first = eng.handle_mouse_motion(10.0, 0.0);
        assert_eq!(first.len(), 2); // DOWN + MOVE
        let edge = eng.handle_mouse_motion(400.0, 0.0);
        assert_eq!(edge.len(), 3); // UP + DOWN(anchor) + MOVE
        assert_eq!(edge[0][1], ACTION_UP);
        assert_eq!(edge[1][1], ACTION_DOWN);
        assert_eq!(edge[2][1], ACTION_MOVE);
    }

    #[test]
    fn uhid_keyboard_mouse_creates_and_destroys_virtual_devices() {
        let mut eng = GameInputEngine::new(KeymapProfile::uhid_kbm_preset(), 1600, 720);
        let created = eng.activate();
        assert_eq!(created.len(), 2);
        assert_eq!(created[0][0], 12); // UhidCreate
        let down = eng.handle_key("KeyW", true);
        assert_eq!(down.len(), 1);
        assert_eq!(down[0][0], 13); // UhidInput
        let bye = eng.deactivate();
        assert!(bye.iter().any(|p| p[0] == 14)); // UhidDestroy
    }
}
