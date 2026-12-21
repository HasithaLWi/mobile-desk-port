//! Win32 input injection (`SendInput` + `InjectSyntheticPointerInput`) and clipboard adapters.
//!
//! Note on Windows UIPI: `SendInput` and synthetic pointer events targeting elevated windows
//! (UAC prompts, Task Manager, admin games) are silently dropped unless this binary is installed
//! in a protected path with `uiAccess="true"` signing or runs via an elevated helper service.

use std::ptr;

use bridge_protocol::{InputPacket, InputPacketKind};
use windows_sys::Win32::{
    Foundation::{GlobalFree, HANDLE, POINT, RECT},
    System::{
        DataExchange::{
            CloseClipboard, EmptyClipboard, GetClipboardData, GetClipboardSequenceNumber,
            OpenClipboard, SetClipboardData,
        },
        Memory::{GlobalAlloc, GlobalLock, GlobalUnlock, GMEM_MOVEABLE},
    },
    UI::{
        Controls::{
            CreateSyntheticPointerDevice, HSYNTHETICPOINTERDEVICE, POINTER_FEEDBACK_DEFAULT,
            POINTER_TYPE_INFO, POINTER_TYPE_INFO_0,
        },
        Input::{
            KeyboardAndMouse::{
                SendInput, INPUT, INPUT_0, INPUT_KEYBOARD, INPUT_MOUSE, KEYBDINPUT,
                KEYEVENTF_KEYUP, KEYEVENTF_UNICODE, MOUSEEVENTF_ABSOLUTE, MOUSEEVENTF_HWHEEL,
                MOUSEEVENTF_LEFTDOWN, MOUSEEVENTF_LEFTUP, MOUSEEVENTF_MIDDLEDOWN,
                MOUSEEVENTF_MIDDLEUP, MOUSEEVENTF_MOVE, MOUSEEVENTF_RIGHTDOWN,
                MOUSEEVENTF_RIGHTUP, MOUSEEVENTF_VIRTUALDESK, MOUSEEVENTF_WHEEL, MOUSEINPUT,
            },
            Pointer::{
                InjectSyntheticPointerInput, POINTER_FLAG_DOWN, POINTER_FLAG_INCONTACT,
                POINTER_FLAG_INRANGE, POINTER_FLAG_PRIMARY, POINTER_FLAG_UP, POINTER_FLAG_UPDATE,
                POINTER_INFO, POINTER_TOUCH_INFO,
            },
        },
        WindowsAndMessaging::{
            GetSystemMetrics, PT_TOUCH, SM_CXVIRTUALSCREEN, SM_CYVIRTUALSCREEN, SM_XVIRTUALSCREEN,
            SM_YVIRTUALSCREEN, WHEEL_DELTA,
        },
    },
};

use crate::{ClipboardPort, FractionalAccumulator, InputInjector, NativeError};

const CF_UNICODETEXT: u32 = 13;
const BTN_LEFT: u8 = 1 << 0;
const BTN_RIGHT: u8 = 1 << 1;
const BTN_MIDDLE: u8 = 1 << 2;
const TOUCH_MASK_CONTACTAREA_FLAG: u32 = 0x0000_0001;
const TOUCH_MASK_PRESSURE_FLAG: u32 = 0x0000_0004;
const MAX_TOUCH_CONTACTS: usize = 10;

#[derive(Clone, Copy)]
struct ActiveContact {
    pointer_id: u32,
    px: i32,
    py: i32,
}

pub struct Win32InputInjector {
    move_acc: FractionalAccumulator,
    scroll_acc: FractionalAccumulator,
    last_buttons: u8,
    touch_device: HSYNTHETICPOINTERDEVICE,
    active_contacts: [Option<ActiveContact>; MAX_TOUCH_CONTACTS],
    touch_fallback_active: bool,
}

// HSYNTHETICPOINTERDEVICE is a raw OS handle used exclusively behind `&mut self`.
unsafe impl Send for Win32InputInjector {}

impl Win32InputInjector {
    pub fn new() -> Self {
        let touch_device =
            unsafe { CreateSyntheticPointerDevice(PT_TOUCH, MAX_TOUCH_CONTACTS as u32, POINTER_FEEDBACK_DEFAULT) };
        Self {
            move_acc: FractionalAccumulator::default(),
            scroll_acc: FractionalAccumulator::default(),
            last_buttons: 0,
            touch_device,
            active_contacts: [None; MAX_TOUCH_CONTACTS],
            touch_fallback_active: false,
        }
    }

    fn send_mouse(&self, dx: i32, dy: i32, mouse_data: u32, flags: u32) -> Result<(), NativeError> {
        let input = INPUT {
            r#type: INPUT_MOUSE,
            Anonymous: INPUT_0 {
                mi: MOUSEINPUT {
                    dx,
                    dy,
                    mouseData: mouse_data,
                    dwFlags: flags,
                    time: 0,
                    dwExtraInfo: 0,
                },
            },
        };
        let sent = unsafe { SendInput(1, &input, std::mem::size_of::<INPUT>() as i32) };
        if sent == 0 {
            return Err(NativeError::InputFailed(
                "SendInput (mouse) returned 0 (possibly blocked by UIPI)".into(),
            ));
        }
        Ok(())
    }

    fn send_key(&self, vk: u16, pressed: bool) -> Result<(), NativeError> {
        let flags = if pressed { 0 } else { KEYEVENTF_KEYUP };
        let input = INPUT {
            r#type: INPUT_KEYBOARD,
            Anonymous: INPUT_0 {
                ki: KEYBDINPUT {
                    wVk: vk,
                    wScan: 0,
                    dwFlags: flags,
                    time: 0,
                    dwExtraInfo: 0,
                },
            },
        };
        let sent = unsafe { SendInput(1, &input, std::mem::size_of::<INPUT>() as i32) };
        if sent == 0 {
            return Err(NativeError::InputFailed(
                "SendInput (keyboard) returned 0 (possibly blocked by UIPI)".into(),
            ));
        }
        Ok(())
    }

    fn send_unicode_char(&self, code_point: u32, pressed: bool) -> Result<(), NativeError> {
        let Some(ch) = char::from_u32(code_point) else {
            return Err(NativeError::InputFailed("invalid Unicode scalar".into()));
        };
        let mut units = [0u16; 2];
        let encoded = ch.encode_utf16(&mut units);
        let base_flags = if pressed {
            KEYEVENTF_UNICODE
        } else {
            KEYEVENTF_UNICODE | KEYEVENTF_KEYUP
        };
        for &unit in encoded.iter() {
            let input = INPUT {
                r#type: INPUT_KEYBOARD,
                Anonymous: INPUT_0 {
                    ki: KEYBDINPUT {
                        wVk: 0,
                        wScan: unit,
                        dwFlags: base_flags,
                        time: 0,
                        dwExtraInfo: 0,
                    },
                },
            };
            let sent = unsafe { SendInput(1, &input, std::mem::size_of::<INPUT>() as i32) };
            if sent == 0 {
                return Err(NativeError::InputFailed(
                    "SendInput (unicode) returned 0 (possibly blocked by UIPI)".into(),
                ));
            }
        }
        Ok(())
    }

    fn sync_buttons(&mut self, next_buttons: u8) -> Result<(), NativeError> {
        let prev = self.last_buttons;
        let transitions = [
            (BTN_LEFT, MOUSEEVENTF_LEFTDOWN, MOUSEEVENTF_LEFTUP),
            (BTN_RIGHT, MOUSEEVENTF_RIGHTDOWN, MOUSEEVENTF_RIGHTUP),
            (BTN_MIDDLE, MOUSEEVENTF_MIDDLEDOWN, MOUSEEVENTF_MIDDLEUP),
        ];
        for (bit, down_flag, up_flag) in transitions {
            let was = (prev & bit) != 0;
            let now = (next_buttons & bit) != 0;
            if now != was {
                self.send_mouse(0, 0, 0, if now { down_flag } else { up_flag })?;
            }
        }
        self.last_buttons = next_buttons;
        Ok(())
    }

    fn inject_touch(&mut self, packet: &InputPacket) -> Result<(), NativeError> {
        let v_left = unsafe { GetSystemMetrics(SM_XVIRTUALSCREEN) } as f32;
        let v_top = unsafe { GetSystemMetrics(SM_YVIRTUALSCREEN) } as f32;
        let v_width = unsafe { GetSystemMetrics(SM_CXVIRTUALSCREEN) }.max(1) as f32;
        let v_height = unsafe { GetSystemMetrics(SM_CYVIRTUALSCREEN) }.max(1) as f32;
        let px = (v_left + packet.x.clamp(0.0, 1.0) * v_width).round() as i32;
        let py = (v_top + packet.y.clamp(0.0, 1.0) * v_height).round() as i32;
        let id = packet.pointer_id as u32;
        let action = packet.buttons; // 1 = DOWN, 2 = MOVE/UPDATE, 0 = UP

        if self.touch_device.is_null() || self.touch_fallback_active {
            return self.inject_touch_as_mouse_fallback(packet, action);
        }

        // Track active contacts so Windows receives a coherent multi-touch frame.
        let slot_idx = self
            .active_contacts
            .iter()
            .position(|c| c.map(|e| e.pointer_id == id).unwrap_or(false));
        let mut up_entry: Option<ActiveContact> = None;

        match action {
            1 => {
                let entry = ActiveContact { pointer_id: id, px, py };
                if let Some(i) = slot_idx {
                    self.active_contacts[i] = Some(entry);
                } else if let Some(free) = self.active_contacts.iter().position(|c| c.is_none()) {
                    self.active_contacts[free] = Some(entry);
                }
            }
            2 => {
                let entry = ActiveContact { pointer_id: id, px, py };
                if let Some(i) = slot_idx {
                    self.active_contacts[i] = Some(entry);
                } else if let Some(free) = self.active_contacts.iter().position(|c| c.is_none()) {
                    self.active_contacts[free] = Some(entry);
                }
            }
            _ => {
                if let Some(i) = slot_idx {
                    let prev = self.active_contacts[i].take();
                    up_entry = Some(ActiveContact {
                        pointer_id: id,
                        px: prev.map(|p| p.px).unwrap_or(px),
                        py: prev.map(|p| p.py).unwrap_or(py),
                    });
                } else {
                    up_entry = Some(ActiveContact { pointer_id: id, px, py });
                }
            }
        }

        let mut infos: Vec<POINTER_TYPE_INFO> = Vec::with_capacity(MAX_TOUCH_CONTACTS);
        let mut primary_assigned = false;

        let build_info = |contact: ActiveContact, flags: u32, pressure: u32| -> POINTER_TYPE_INFO {
            let mut info: POINTER_TYPE_INFO = unsafe { std::mem::zeroed() };
            info.r#type = PT_TOUCH;
            info.Anonymous = POINTER_TYPE_INFO_0 {
                touchInfo: POINTER_TOUCH_INFO {
                    pointerInfo: POINTER_INFO {
                        pointerType: PT_TOUCH,
                        pointerId: contact.pointer_id,
                        pointerFlags: flags,
                        ptPixelLocation: POINT {
                            x: contact.px,
                            y: contact.py,
                        },
                        ..unsafe { std::mem::zeroed() }
                    },
                    touchFlags: 0,
                    touchMask: TOUCH_MASK_CONTACTAREA_FLAG | TOUCH_MASK_PRESSURE_FLAG,
                    rcContact: RECT {
                        left: contact.px - 6,
                        top: contact.py - 6,
                        right: contact.px + 6,
                        bottom: contact.py + 6,
                    },
                    rcContactRaw: RECT {
                        left: contact.px - 6,
                        top: contact.py - 6,
                        right: contact.px + 6,
                        bottom: contact.py + 6,
                    },
                    orientation: 0,
                    pressure,
                },
            };
            info
        };

        for contact in self.active_contacts.iter().flatten() {
            let is_target = contact.pointer_id == id;
            let mut flags = POINTER_FLAG_INRANGE | POINTER_FLAG_INCONTACT;
            if is_target && action == 1 {
                flags |= POINTER_FLAG_DOWN;
            } else {
                flags |= POINTER_FLAG_UPDATE;
            }
            if !primary_assigned {
                flags |= POINTER_FLAG_PRIMARY;
                primary_assigned = true;
            }
            infos.push(build_info(*contact, flags, 512));
        }
        if let Some(up) = up_entry {
            let mut flags = POINTER_FLAG_UP;
            if !primary_assigned {
                flags |= POINTER_FLAG_PRIMARY;
            }
            infos.push(build_info(up, flags, 0));
        }

        if infos.is_empty() {
            return Ok(());
        }

        let ok = unsafe {
            InjectSyntheticPointerInput(self.touch_device, infos.as_ptr(), infos.len() as u32)
        };
        if ok == 0 {
            // Fall back cleanly if synthetic touch is unavailable/blocked (e.g. UIPI window).
            self.active_contacts = [None; MAX_TOUCH_CONTACTS];
            if action == 1 {
                self.touch_fallback_active = true;
                return self.inject_touch_as_mouse_fallback(packet, action);
            }
            return Err(NativeError::InputFailed(
                "InjectSyntheticPointerInput returned 0".into(),
            ));
        }
        if action == 0 && self.active_contacts.iter().all(|c| c.is_none()) {
            self.touch_fallback_active = false;
        }
        Ok(())
    }

    fn inject_touch_as_mouse_fallback(
        &mut self,
        packet: &InputPacket,
        action: u8,
    ) -> Result<(), NativeError> {
        if packet.pointer_id != 0 {
            return Ok(());
        }
        let ax = (packet.x.clamp(0.0, 1.0) * 65535.0).round() as i32;
        let ay = (packet.y.clamp(0.0, 1.0) * 65535.0).round() as i32;
        self.send_mouse(
            ax,
            ay,
            0,
            MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_VIRTUALDESK,
        )?;
        match action {
            1 | 2 => self.sync_buttons(BTN_LEFT),
            _ => {
                self.touch_fallback_active = false;
                self.sync_buttons(0)
            }
        }
    }
}

impl Default for Win32InputInjector {
    fn default() -> Self {
        Self::new()
    }
}

impl InputInjector for Win32InputInjector {
    fn inject(&mut self, packet: &InputPacket) -> Result<(), NativeError> {
        match packet.kind {
            InputPacketKind::MouseMoveRelative => {
                let (dx, dy) = self.move_acc.push(packet.x, packet.y);
                if dx != 0 || dy != 0 {
                    self.send_mouse(dx, dy, 0, MOUSEEVENTF_MOVE)?;
                }
                if packet.buttons != self.last_buttons {
                    self.sync_buttons(packet.buttons)?;
                }
                Ok(())
            }
            InputPacketKind::MouseMoveAbsolute => {
                let ax = (packet.x.clamp(0.0, 1.0) * 65535.0).round() as i32;
                let ay = (packet.y.clamp(0.0, 1.0) * 65535.0).round() as i32;
                self.send_mouse(
                    ax,
                    ay,
                    0,
                    MOUSEEVENTF_MOVE | MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_VIRTUALDESK,
                )?;
                if packet.buttons != self.last_buttons {
                    self.sync_buttons(packet.buttons)?;
                }
                Ok(())
            }
            InputPacketKind::MouseButton => self.sync_buttons(packet.buttons),
            InputPacketKind::MouseScroll => {
                let (sx, sy) = self.scroll_acc.push(packet.x, packet.y);
                if sy != 0 {
                    let delta = (sy * WHEEL_DELTA as i32) as u32;
                    self.send_mouse(0, 0, delta, MOUSEEVENTF_WHEEL)?;
                }
                if sx != 0 {
                    let delta = (sx * WHEEL_DELTA as i32) as u32;
                    self.send_mouse(0, 0, delta, MOUSEEVENTF_HWHEEL)?;
                }
                Ok(())
            }
            InputPacketKind::KeyAction => {
                let pressed = packet.buttons != 0;
                self.send_key(packet.code as u16, pressed)
            }
            InputPacketKind::KeyUnicode => {
                let pressed = packet.buttons != 0;
                self.send_unicode_char(packet.code, pressed)
            }
            InputPacketKind::TouchContact => self.inject_touch(packet),
            _ => Ok(()),
        }
    }
}

struct ClipboardGuard;

impl ClipboardGuard {
    fn open() -> Result<Self, NativeError> {
        let ok = unsafe { OpenClipboard(ptr::null_mut()) };
        if ok == 0 {
            return Err(NativeError::ClipboardFailed("OpenClipboard failed".into()));
        }
        Ok(Self)
    }
}

impl Drop for ClipboardGuard {
    fn drop(&mut self) {
        unsafe {
            CloseClipboard();
        }
    }
}

pub struct Win32Clipboard;

impl ClipboardPort for Win32Clipboard {
    fn read_text(&self) -> Result<Option<String>, NativeError> {
        let _guard = ClipboardGuard::open()?;
        let handle: HANDLE = unsafe { GetClipboardData(CF_UNICODETEXT) };
        if handle.is_null() {
            return Ok(None);
        }
        let locked = unsafe { GlobalLock(handle) } as *const u16;
        if locked.is_null() {
            return Err(NativeError::ClipboardFailed("GlobalLock failed".into()));
        }
        let mut len = 0usize;
        unsafe {
            while *locked.add(len) != 0 {
                len += 1;
            }
            let slice = std::slice::from_raw_parts(locked, len);
            let text = String::from_utf16_lossy(slice);
            GlobalUnlock(handle);
            Ok(Some(text))
        }
    }

    fn write_text(&self, text: &str) -> Result<(), NativeError> {
        let _guard = ClipboardGuard::open()?;
        if unsafe { EmptyClipboard() } == 0 {
            return Err(NativeError::ClipboardFailed("EmptyClipboard failed".into()));
        }
        let wide: Vec<u16> = text.encode_utf16().chain(std::iter::once(0)).collect();
        let byte_len = wide.len() * std::mem::size_of::<u16>();
        let mem = unsafe { GlobalAlloc(GMEM_MOVEABLE, byte_len) };
        if mem.is_null() {
            return Err(NativeError::ClipboardFailed("GlobalAlloc failed".into()));
        }
        let dest = unsafe { GlobalLock(mem) } as *mut u16;
        if dest.is_null() {
            unsafe {
                GlobalFree(mem);
            }
            return Err(NativeError::ClipboardFailed("GlobalLock failed".into()));
        }
        unsafe {
            ptr::copy_nonoverlapping(wide.as_ptr(), dest, wide.len());
            GlobalUnlock(mem);
            if SetClipboardData(CF_UNICODETEXT, mem).is_null() {
                GlobalFree(mem);
                return Err(NativeError::ClipboardFailed(
                    "SetClipboardData failed".into(),
                ));
            }
        }
        Ok(())
    }

    fn sequence_number(&self) -> u32 {
        unsafe { GetClipboardSequenceNumber() }
    }
}
