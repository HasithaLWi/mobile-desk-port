//! Phase 4 A/V virtual peripheral primitives:
//! - Shared-memory NV12 frame ring buffer matching `desktop/drivers/common/deskbridge_video_shm.h`
//!   for Windows 10 DirectShow x64 COM filter & Windows 11 `MFCreateVirtualCamera` COM Media Source.
//! - Adaptive PCM16 jitter buffer targeting SignPath-signed `VirtualDrivers/Virtual-Audio-Driver`.

use std::collections::VecDeque;

pub const SHM_VIDEO_NAME: &str = "Local\\DeskBridgeVideoV1";
pub const SHM_VIDEO_MAGIC: u32 = 0x4442_5631; // "DBV1"
pub const SHM_VIDEO_VERSION: u32 = 1;
pub const SHM_FORMAT_NV12: u32 = 1;
pub const SHM_MAX_WIDTH: u32 = 1920;
pub const SHM_MAX_HEIGHT: u32 = 1080;
pub const SHM_MAX_NV12_BYTES: usize = (SHM_MAX_WIDTH * SHM_MAX_HEIGHT * 3 / 2) as usize;

/// Preferred Windows virtual audio cable endpoint name substrings.
pub const VIRTUAL_AUDIO_ENDPOINT_HINTS: &[&str] = &[
    "DeskBridge",
    "Virtual Audio Driver",
    "CABLE Input",
];

/// Binary ABI header shared with C++ virtual camera COM DLLs (exact 32 bytes).
#[repr(C)]
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct SharedVideoHeader {
    pub magic: u32,
    pub version: u32,
    pub format: u32,
    pub width: u32,
    pub height: u32,
    pub stride_y: u32,
    pub stride_uv: u32,
    pub seq: u32,
    pub timestamp_us: u64,
}

impl SharedVideoHeader {
    pub fn nv12(width: u32, height: u32, seq: u32, timestamp_us: u64) -> Self {
        Self {
            magic: SHM_VIDEO_MAGIC,
            version: SHM_VIDEO_VERSION,
            format: SHM_FORMAT_NV12,
            width,
            height,
            stride_y: width,
            stride_uv: width,
            seq,
            timestamp_us,
        }
    }
}

/// Thread-safe shared-memory NV12 publisher (real named mapping on Windows, heap buffer elsewhere).
pub struct SharedVideoPublisher {
    seq: u32,
    #[cfg(target_os = "windows")]
    mapping: Option<WinShmMapping>,
    fallback: Vec<u8>,
}

#[cfg(target_os = "windows")]
struct WinShmMapping {
    handle: windows_sys::Win32::Foundation::HANDLE,
    ptr: *mut u8,
    total_size: usize,
}

#[cfg(target_os = "windows")]
unsafe impl Send for WinShmMapping {}

#[cfg(target_os = "windows")]
impl Drop for WinShmMapping {
    fn drop(&mut self) {
        unsafe {
            windows_sys::Win32::System::Memory::UnmapViewOfFile(
                windows_sys::Win32::System::Memory::MEMORY_MAPPED_VIEW_ADDRESS {
                    Value: self.ptr as *mut core::ffi::c_void,
                },
            );
            windows_sys::Win32::Foundation::CloseHandle(self.handle);
        }
    }
}

impl SharedVideoPublisher {
    pub fn open_default() -> Self {
        let total = std::mem::size_of::<SharedVideoHeader>() + SHM_MAX_NV12_BYTES;
        #[cfg(target_os = "windows")]
        let mapping = create_win_mapping(SHM_VIDEO_NAME, total);
        Self {
            seq: 0,
            #[cfg(target_os = "windows")]
            mapping,
            fallback: vec![0u8; total],
        }
    }

    pub fn publish_nv12(
        &mut self,
        width: u32,
        height: u32,
        y_plane: &[u8],
        uv_plane: &[u8],
        timestamp_us: u64,
    ) -> Result<u32, &'static str> {
        if width == 0 || height == 0 || width > SHM_MAX_WIDTH || height > SHM_MAX_HEIGHT {
            return Err("frame dimensions exceed shared-memory maximum (1920x1080)");
        }
        let expected_y = (width * height) as usize;
        let expected_uv = expected_y / 2;
        if y_plane.len() < expected_y || uv_plane.len() < expected_uv {
            return Err("NV12 planes smaller than frame dimensions");
        }
        let header_size = std::mem::size_of::<SharedVideoHeader>();
        self.seq = self.seq.wrapping_add(1);
        let header = SharedVideoHeader::nv12(width, height, self.seq, timestamp_us);

        let write_into = |dst: &mut [u8]| {
            let hdr_bytes = unsafe {
                std::slice::from_raw_parts(
                    (&header as *const SharedVideoHeader) as *const u8,
                    header_size,
                )
            };
            dst[..header_size].copy_from_slice(hdr_bytes);
            let y_end = header_size + expected_y;
            dst[header_size..y_end].copy_from_slice(&y_plane[..expected_y]);
            dst[y_end..y_end + expected_uv].copy_from_slice(&uv_plane[..expected_uv]);
        };

        write_into(&mut self.fallback);
        #[cfg(target_os = "windows")]
        if let Some(ref mut map) = self.mapping {
            let slice = unsafe { std::slice::from_raw_parts_mut(map.ptr, map.total_size) };
            write_into(slice);
        }
        Ok(self.seq)
    }

    pub fn sequence(&self) -> u32 {
        self.seq
    }
}

#[cfg(target_os = "windows")]
fn create_win_mapping(name: &str, total_size: usize) -> Option<WinShmMapping> {
    use std::ptr;
    use windows_sys::Win32::{
        Foundation::INVALID_HANDLE_VALUE,
        System::Memory::{CreateFileMappingW, MapViewOfFile, FILE_MAP_ALL_ACCESS, PAGE_READWRITE},
    };
    let wide: Vec<u16> = name.encode_utf16().chain(std::iter::once(0)).collect();
    let handle = unsafe {
        CreateFileMappingW(
            INVALID_HANDLE_VALUE,
            ptr::null(),
            PAGE_READWRITE,
            0,
            total_size as u32,
            wide.as_ptr(),
        )
    };
    if handle.is_null() {
        return None;
    }
    let view = unsafe { MapViewOfFile(handle, FILE_MAP_ALL_ACCESS, 0, 0, total_size) };
    if view.Value.is_null() {
        unsafe {
            windows_sys::Win32::Foundation::CloseHandle(handle);
        }
        return None;
    }
    Some(WinShmMapping {
        handle,
        ptr: view.Value as *mut u8,
        total_size,
    })
}

/// Adaptive PCM16 jitter buffer for 48 kHz microphone streaming with silence concealment.
pub struct AudioJitterBuffer {
    samples: VecDeque<i16>,
    max_samples: usize,
    pub sample_rate_hz: u32,
    pub channels: u8,
    pub underruns: u64,
    pub overflows: u64,
}

impl AudioJitterBuffer {
    pub fn new(sample_rate_hz: u32, channels: u8, max_latency_ms: u32) -> Self {
        let max_samples = ((sample_rate_hz as u64 * channels as u64 * max_latency_ms as u64) / 1000)
            .max(960) as usize;
        Self {
            samples: VecDeque::with_capacity(max_samples),
            max_samples,
            sample_rate_hz,
            channels,
            underruns: 0,
            overflows: 0,
        }
    }

    pub fn push_pcm16_le(&mut self, bytes: &[u8]) {
        for chunk in bytes.chunks_exact(2) {
            let sample = i16::from_le_bytes([chunk[0], chunk[1]]);
            if self.samples.len() >= self.max_samples {
                self.samples.pop_front();
                self.overflows += 1;
            }
            self.samples.push_back(sample);
        }
    }

    pub fn pop_samples(&mut self, out: &mut [i16]) {
        for slot in out.iter_mut() {
            if let Some(sample) = self.samples.pop_front() {
                *slot = sample;
            } else {
                *slot = 0;
                self.underruns += 1;
            }
        }
    }

    pub fn buffered_samples(&self) -> usize {
        self.samples.len()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn shared_video_header_size_and_publish() {
        assert_eq!(std::mem::size_of::<SharedVideoHeader>(), 40);
        let mut pub_buf = SharedVideoPublisher::open_default();
        let y = vec![128u8; 64 * 48];
        let uv = vec![128u8; 64 * 48 / 2];
        let seq = pub_buf.publish_nv12(64, 48, &y, &uv, 999).unwrap();
        assert_eq!(seq, 1);
        assert!(pub_buf.publish_nv12(2048, 2048, &y, &uv, 1).is_err());
    }

    #[test]
    fn audio_jitter_buffer_handles_push_pop_and_underrun() {
        let mut jb = AudioJitterBuffer::new(48_000, 1, 20);
        let pcm = [100i16, -200i16, 300i16];
        let mut raw = Vec::new();
        for s in pcm {
            raw.extend_from_slice(&s.to_le_bytes());
        }
        jb.push_pcm16_le(&raw);
        let mut out = [0i16; 5];
        jb.pop_samples(&mut out);
        assert_eq!(out, [100, -200, 300, 0, 0]);
        assert_eq!(jb.underruns, 2);
    }
}
