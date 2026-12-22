//! Stage 6.4: Physical PC gamepad passthrough (Xbox / PlayStation / generic USB)
//! into Android `/dev/uhid` virtual gamepad via `scrcpy-server` using `gilrs 0.11`.

use std::{
    sync::{
        atomic::{AtomicBool, Ordering},
        Arc, Mutex,
    },
    thread,
    time::Duration,
};

use bridge_mirror::scrcpy::{
    encode_gamepad_hid_report, encode_uhid_create, encode_uhid_destroy, encode_uhid_input,
    GamepadHidState, HID_GAMEPAD_REPORT_DESC, UHID_GAMEPAD_ID,
};
use gilrs::{Axis, Button, EventType, Gilrs};
use serde::{Deserialize, Serialize};

use crate::scrcpy_session::ScrcpyController;

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct GamepadStatus {
    pub connected: bool,
    pub name: Option<String>,
    pub passthrough_active: bool,
    pub last_summary: String,
}

#[derive(Clone)]
pub struct GamepadBridge {
    status: Arc<Mutex<GamepadStatus>>,
    passthrough_enabled: Arc<AtomicBool>,
    stop: Arc<AtomicBool>,
}

impl Default for GamepadBridge {
    fn default() -> Self {
        Self::new()
    }
}

impl GamepadBridge {
    pub fn new() -> Self {
        Self {
            status: Arc::new(Mutex::new(GamepadStatus {
                last_summary: "No PC controller detected.".into(),
                ..Default::default()
            })),
            passthrough_enabled: Arc::new(AtomicBool::new(false)),
            stop: Arc::new(AtomicBool::new(false)),
        }
    }

    pub fn status(&self) -> GamepadStatus {
        self.status
            .lock()
            .ok()
            .map(|g| {
                let mut s = g.clone();
                s.passthrough_active = self.passthrough_enabled.load(Ordering::Relaxed);
                s
            })
            .unwrap_or_default()
    }

    pub fn set_passthrough(&self, enabled: bool) {
        self.passthrough_enabled.store(enabled, Ordering::SeqCst);
        if let Ok(mut g) = self.status.lock() {
            g.passthrough_active = enabled;
        }
    }

    pub fn stop(&self) {
        self.stop.store(true, Ordering::SeqCst);
    }

    pub fn spawn_poller(&self, scrcpy: ScrcpyController) {
        let status = self.status.clone();
        let enabled = self.passthrough_enabled.clone();
        let stop = self.stop.clone();

        let _ = thread::Builder::new()
            .name("mobidock-gamepad".into())
            .spawn(move || {
                let mut gilrs = match Gilrs::new() {
                    Ok(g) => g,
                    Err(err) => {
                        if let Ok(mut s) = status.lock() {
                            s.last_summary = format!("Controller service unavailable: {err}");
                        }
                        return;
                    }
                };

                let mut state = GamepadHidState::neutral();
                let mut dpad = [false; 4]; // up, down, left, right
                let mut uhid_created = false;
                let mut last_sent = state;

                while !stop.load(Ordering::SeqCst) {
                    let mut active_name: Option<String> = None;
                    for (_id, gp) in gilrs.gamepads() {
                        if gp.is_connected() {
                            active_name = Some(gp.name().to_string());
                            break;
                        }
                    }

                    let mut last_evt_summary: Option<String> = None;
                    while let Some(ev) = gilrs.next_event() {
                        let gp = gilrs.gamepad(ev.id);
                        match ev.event {
                            EventType::Connected => {
                                active_name = Some(gp.name().to_string());
                                last_evt_summary = Some(format!("Connected: {}", gp.name()));
                            }
                            EventType::Disconnected => {
                                state = GamepadHidState::neutral();
                                dpad = [false; 4];
                                last_evt_summary = Some(format!("Disconnected: {}", gp.name()));
                            }
                            EventType::ButtonPressed(btn, _) => {
                                apply_button(&mut state, &mut dpad, btn, true);
                                last_evt_summary = Some(format!("Button {btn:?} down"));
                            }
                            EventType::ButtonReleased(btn, _) => {
                                apply_button(&mut state, &mut dpad, btn, false);
                                last_evt_summary = Some(format!("Button {btn:?} up"));
                            }
                            EventType::AxisChanged(axis, value, _) => {
                                apply_axis(&mut state, axis, value);
                            }
                            EventType::ButtonChanged(btn, value, _) => {
                                if btn == Button::LeftTrigger2 {
                                    state.lt = (value.clamp(0.0, 1.0) * 255.0).round() as u8;
                                } else if btn == Button::RightTrigger2 {
                                    state.rt = (value.clamp(0.0, 1.0) * 255.0).round() as u8;
                                }
                            }
                            _ => {}
                        }
                    }

                    if let Ok(mut s) = status.lock() {
                        s.connected = active_name.is_some();
                        s.name = active_name.clone();
                        if let Some(msg) = last_evt_summary {
                            s.last_summary = msg;
                        } else if active_name.is_none() {
                            s.last_summary = "No PC controller detected.".into();
                        }
                    }

                    let want_uhid =
                        enabled.load(Ordering::Relaxed) && active_name.is_some() && scrcpy.is_active();
                    if want_uhid && !uhid_created {
                        let create = encode_uhid_create(
                            UHID_GAMEPAD_ID,
                            0x045E,
                            0x028E,
                            "MobiDock-Gamepad",
                            HID_GAMEPAD_REPORT_DESC,
                        );
                        if scrcpy.send_raw_packets(&[create]) {
                            uhid_created = true;
                            last_sent = GamepadHidState::neutral();
                        }
                    } else if !want_uhid && uhid_created {
                        let bye = encode_uhid_destroy(UHID_GAMEPAD_ID).to_vec();
                        let _ = scrcpy.send_raw_packets(&[bye]);
                        uhid_created = false;
                    }

                    if uhid_created && state != last_sent {
                        let report = encode_gamepad_hid_report(&state);
                        let pkt = encode_uhid_input(UHID_GAMEPAD_ID, &report);
                        let _ = scrcpy.send_raw_packets(&[pkt]);
                        last_sent = state;
                    }

                    thread::sleep(Duration::from_millis(8));
                }

                if uhid_created {
                    let bye = encode_uhid_destroy(UHID_GAMEPAD_ID).to_vec();
                    let _ = scrcpy.send_raw_packets(&[bye]);
                }
            });
    }
}

fn deadzone_i8(v: f32) -> i8 {
    if v.abs() < 0.08 {
        0
    } else {
        (v.clamp(-1.0, 1.0) * 127.0).round() as i8
    }
}

fn apply_axis(state: &mut GamepadHidState, axis: Axis, value: f32) {
    match axis {
        Axis::LeftStickX => state.lx = deadzone_i8(value),
        // gilrs Y axis is +1 UP; USB HID Y axis is -127 UP.
        Axis::LeftStickY => state.ly = deadzone_i8(-value),
        Axis::RightStickX => state.rx = deadzone_i8(value),
        Axis::RightStickY => state.ry = deadzone_i8(-value),
        Axis::LeftZ => state.lt = ((value + 1.0) * 0.5).clamp(0.0, 1.0).mul_add(255.0, 0.0).round() as u8,
        Axis::RightZ => state.rt = ((value + 1.0) * 0.5).clamp(0.0, 1.0).mul_add(255.0, 0.0).round() as u8,
        _ => {}
    }
}

fn apply_button(state: &mut GamepadHidState, dpad: &mut [bool; 4], btn: Button, pressed: bool) {
    let bit = match btn {
        Button::South => Some(1 << 0),        // A / Cross
        Button::East => Some(1 << 1),         // B / Circle
        Button::West => Some(1 << 3),         // X / Square
        Button::North => Some(1 << 4),        // Y / Triangle
        Button::LeftTrigger => Some(1 << 6),  // LB / L1
        Button::RightTrigger => Some(1 << 7), // RB / R1
        Button::Select => Some(1 << 10),      // Back / Share
        Button::Start => Some(1 << 11),       // Start / Options
        Button::LeftThumb => Some(1 << 13),   // L3
        Button::RightThumb => Some(1 << 14),  // R3
        Button::DPadUp => {
            dpad[0] = pressed;
            None
        }
        Button::DPadDown => {
            dpad[1] = pressed;
            None
        }
        Button::DPadLeft => {
            dpad[2] = pressed;
            None
        }
        Button::DPadRight => {
            dpad[3] = pressed;
            None
        }
        _ => None,
    };
    if let Some(mask) = bit {
        if pressed {
            state.buttons |= mask;
        } else {
            state.buttons &= !mask;
        }
    }
    state.hat = match (dpad[0], dpad[1], dpad[2], dpad[3]) {
        (true, false, false, false) => 0,
        (true, false, false, true) => 1,
        (false, false, false, true) => 2,
        (false, true, false, true) => 3,
        (false, true, false, false) => 4,
        (false, true, true, false) => 5,
        (false, false, true, false) => 6,
        (true, false, true, false) => 7,
        _ => 8,
    };
}
