//! Cross-platform audio endpoint enumeration, low-latency speaker/virtual-mic playback,
//! and Windows WASAPI loopback system-audio capture using `cpal`.

use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AudioOutputDeviceInfo {
    pub name: String,
    pub is_default: bool,
    pub is_virtual_hint: bool,
}

#[cfg(target_os = "windows")]
mod imp {
    use std::sync::{
        atomic::{AtomicBool, AtomicU32, Ordering},
        mpsc, Arc, Mutex,
    };

    use cpal::{
        traits::{DeviceTrait, HostTrait, StreamTrait},
        Device, SampleFormat, Stream, StreamConfig,
    };

    use super::AudioOutputDeviceInfo;
    use crate::av::{AudioJitterBuffer, VIRTUAL_AUDIO_ENDPOINT_HINTS};

    fn is_virtual_device_name(name: &str) -> bool {
        let lower = name.to_ascii_lowercase();
        VIRTUAL_AUDIO_ENDPOINT_HINTS
            .iter()
            .any(|hint| lower.contains(&hint.to_ascii_lowercase()))
            || lower.contains("vb-audio")
            || lower.contains("virtual cable")
    }

    pub fn list_output_devices() -> Vec<AudioOutputDeviceInfo> {
        let host = cpal::default_host();
        let default_name = host
            .default_output_device()
            .map(|d| d.to_string());
        let Ok(devices) = host.output_devices() else {
            return Vec::new();
        };
        devices
            .map(|d| {
                let name = d.to_string();
                let is_default = default_name.as_deref() == Some(name.as_str());
                let is_virtual_hint = is_virtual_device_name(&name);
                AudioOutputDeviceInfo {
                    name,
                    is_default,
                    is_virtual_hint,
                }
            })
            .collect()
    }

    pub fn find_default_virtual_mic_name() -> Option<String> {
        list_output_devices()
            .into_iter()
            .find(|d| d.is_virtual_hint)
            .map(|d| d.name)
    }

    fn resolve_output_device(device_name: Option<&str>) -> Option<Device> {
        let host = cpal::default_host();
        if let Some(target) = device_name.filter(|s| !s.trim().is_empty()) {
            if let Ok(mut devices) = host.output_devices() {
                if let Some(found) = devices.find(|d| d.to_string() == target) {
                    return Some(found);
                }
            }
        }
        host.default_output_device()
    }

    struct ResampleState {
        src_rate: f64,
        dst_rate: f64,
        src_channels: usize,
        phase: f64,
        cur_frame: [f32; 2],
        next_frame: [f32; 2],
        primed: bool,
    }

    impl ResampleState {
        fn new(src_rate: u32, src_channels: u8, dst_rate: u32) -> Self {
            Self {
                src_rate: src_rate.max(8_000) as f64,
                dst_rate: dst_rate.max(8_000) as f64,
                src_channels: src_channels.max(1) as usize,
                phase: 0.0,
                cur_frame: [0.0; 2],
                next_frame: [0.0; 2],
                primed: false,
            }
        }

        fn pull_source_frame(jb: &mut AudioJitterBuffer, src_channels: usize) -> [f32; 2] {
            if src_channels == 1 {
                let mut s = [0i16; 1];
                jb.pop_samples(&mut s);
                let v = s[0] as f32 / 32768.0;
                [v, v]
            } else {
                let mut s = [0i16; 2];
                jb.pop_samples(&mut s);
                [s[0] as f32 / 32768.0, s[1] as f32 / 32768.0]
            }
        }

        fn next_stereo_frame(&mut self, jb: &mut AudioJitterBuffer) -> [f32; 2] {
            if !self.primed {
                self.cur_frame = Self::pull_source_frame(jb, self.src_channels);
                self.next_frame = Self::pull_source_frame(jb, self.src_channels);
                self.primed = true;
            }
            let ratio = self.src_rate / self.dst_rate;
            let t = self.phase as f32;
            let out = [
                self.cur_frame[0] + (self.next_frame[0] - self.cur_frame[0]) * t,
                self.cur_frame[1] + (self.next_frame[1] - self.cur_frame[1]) * t,
            ];
            self.phase += ratio;
            while self.phase >= 1.0 {
                self.phase -= 1.0;
                self.cur_frame = self.next_frame;
                self.next_frame = Self::pull_source_frame(jb, self.src_channels);
            }
            out
        }
    }

    /// Non-blocking WASAPI speaker / virtual-mic output player backed by [AudioJitterBuffer].
    pub struct AudioOutputPlayer {
        _stream: Stream,
        jitter: Arc<Mutex<AudioJitterBuffer>>,
        muted: Arc<AtomicBool>,
        volume_bits: Arc<AtomicU32>,
        pub device_name: String,
        src_rate: u32,
        src_channels: u8,
    }

    impl AudioOutputPlayer {
        pub fn start(
            device_name: Option<&str>,
            src_sample_rate: u32,
            src_channels: u8,
            max_latency_ms: u32,
        ) -> Result<Self, String> {
            let device =
                resolve_output_device(device_name).ok_or_else(|| "no audio output device".to_string())?;
            let resolved_name = device.to_string();
            let supported = device
                .default_output_config()
                .map_err(|e| format!("output config: {e}"))?;
            let sample_format = supported.sample_format();
            let config: StreamConfig = supported.into();
            let dst_channels = config.channels.max(1) as usize;
            let dst_rate = config.sample_rate;

            let jitter = Arc::new(Mutex::new(AudioJitterBuffer::new(
                src_sample_rate,
                src_channels,
                max_latency_ms.clamp(40, 200),
            )));
            let muted = Arc::new(AtomicBool::new(false));
            let volume_bits = Arc::new(AtomicU32::new(1.0f32.to_bits()));

            let jb_cb = jitter.clone();
            let muted_cb = muted.clone();
            let vol_cb = volume_bits.clone();
            let resampler = Arc::new(Mutex::new(ResampleState::new(
                src_sample_rate,
                src_channels,
                dst_rate,
            )));
            let rs_cb = resampler.clone();

            let err_fn = |err| {
                eprintln!("MobiDock audio output error: {err}");
            };

            let stream = match sample_format {
                SampleFormat::F32 => device.build_output_stream(
                    config,
                    move |out: &mut [f32], _| {
                        fill_output_f32(out, dst_channels, &jb_cb, &rs_cb, &muted_cb, &vol_cb);
                    },
                    err_fn,
                    None,
                ),
                SampleFormat::I16 => device.build_output_stream(
                    config,
                    move |out: &mut [i16], _| {
                        let mut tmp = vec![0.0f32; out.len()];
                        fill_output_f32(&mut tmp, dst_channels, &jb_cb, &rs_cb, &muted_cb, &vol_cb);
                        for (dst, src) in out.iter_mut().zip(tmp.iter()) {
                            *dst = (src.clamp(-1.0, 1.0) * 32767.0) as i16;
                        }
                    },
                    err_fn,
                    None,
                ),
                SampleFormat::U16 => device.build_output_stream(
                    config,
                    move |out: &mut [u16], _| {
                        let mut tmp = vec![0.0f32; out.len()];
                        fill_output_f32(&mut tmp, dst_channels, &jb_cb, &rs_cb, &muted_cb, &vol_cb);
                        for (dst, src) in out.iter_mut().zip(tmp.iter()) {
                            *dst = ((src.clamp(-1.0, 1.0) * 0.5 + 0.5) * 65535.0) as u16;
                        }
                    },
                    err_fn,
                    None,
                ),
                other => return Err(format!("unsupported audio output format: {other:?}")),
            }
            .map_err(|e| format!("build output stream: {e}"))?;

            stream.play().map_err(|e| format!("start output stream: {e}"))?;
            Ok(Self {
                _stream: stream,
                jitter,
                muted,
                volume_bits,
                device_name: resolved_name,
                src_rate: src_sample_rate,
                src_channels,
            })
        }

        pub fn matches_format(&self, sample_rate: u32, channels: u8) -> bool {
            self.src_rate == sample_rate && self.src_channels == channels
        }

        pub fn push_pcm16_le(&self, pcm_bytes: &[u8]) -> usize {
            if let Ok(mut jb) = self.jitter.lock() {
                jb.push_pcm16_le(pcm_bytes);
                return jb.buffered_samples();
            }
            0
        }

        pub fn set_muted(&self, muted: bool) {
            self.muted.store(muted, Ordering::Relaxed);
        }

        pub fn set_volume(&self, volume: f32) {
            self.volume_bits
                .store(volume.clamp(0.0, 1.5).to_bits(), Ordering::Relaxed);
        }
    }

    fn fill_output_f32(
        out: &mut [f32],
        dst_channels: usize,
        jitter: &Arc<Mutex<AudioJitterBuffer>>,
        resampler: &Arc<Mutex<ResampleState>>,
        muted: &Arc<AtomicBool>,
        volume_bits: &Arc<AtomicU32>,
    ) {
        if muted.load(Ordering::Relaxed) {
            out.fill(0.0);
            if let Ok(mut jb) = jitter.try_lock() {
                let n = jb.buffered_samples();
                if n > 0 {
                    let mut discard = vec![0i16; n.min(4096)];
                    jb.pop_samples(&mut discard);
                }
            }
            return;
        }
        let vol = f32::from_bits(volume_bits.load(Ordering::Relaxed));
        let (Ok(mut jb), Ok(mut rs)) = (jitter.try_lock(), resampler.try_lock()) else {
            out.fill(0.0);
            return;
        };
        for frame in out.chunks_mut(dst_channels) {
            let st = rs.next_stereo_frame(&mut jb);
            if dst_channels == 1 {
                frame[0] = ((st[0] + st[1]) * 0.5 * vol).clamp(-1.0, 1.0);
            } else {
                frame[0] = (st[0] * vol).clamp(-1.0, 1.0);
                frame[1] = (st[1] * vol).clamp(-1.0, 1.0);
                for ch in frame.iter_mut().skip(2) {
                    *ch = 0.0;
                }
            }
        }
    }

    /// Captures Windows system playback audio via native WASAPI loopback (`cpal 0.18`).
    /// Emits exact 20 ms 48 kHz stereo PCM16 chunks (`3840` bytes) with gentle silence suppression.
    pub struct SystemAudioLoopback {
        _stream: Stream,
        pub device_name: String,
    }

    impl SystemAudioLoopback {
        pub fn start() -> Result<(Self, mpsc::Receiver<Vec<u8>>), String> {
            let host = cpal::default_host();
            let device = host
                .default_output_device()
                .ok_or_else(|| "no default PC output device for loopback".to_string())?;
            let device_name = device.to_string();
            let supported = device
                .default_output_config()
                .map_err(|e| format!("loopback output config: {e}"))?;
            let sample_format = supported.sample_format();
            let config: StreamConfig = supported.into();
            let src_channels = config.channels.max(1) as usize;
            let src_rate = config.sample_rate.max(8_000) as f64;

            // Bounded channel (~320 ms max buffer) so Wi-Fi stalls drop audio cleanly without RAM growth.
            let (tx, rx) = mpsc::sync_channel::<Vec<u8>>(16);
            let acc = Arc::new(Mutex::new(LoopbackPacketizer::new(src_rate, src_channels)));
            let acc_cb = acc.clone();
            let err_fn = |err| {
                eprintln!("MobiDock PC loopback error: {err}");
            };

            let stream = match sample_format {
                SampleFormat::F32 => device.build_input_stream(
                    config,
                    move |data: &[f32], _| {
                        if let Ok(mut p) = acc_cb.try_lock() {
                            p.push_f32_interleaved(data, &tx);
                        }
                    },
                    err_fn,
                    None,
                ),
                SampleFormat::I16 => device.build_input_stream(
                    config,
                    move |data: &[i16], _| {
                        if let Ok(mut p) = acc_cb.try_lock() {
                            let converted: Vec<f32> =
                                data.iter().map(|&s| s as f32 / 32768.0).collect();
                            p.push_f32_interleaved(&converted, &tx);
                        }
                    },
                    err_fn,
                    None,
                ),
                SampleFormat::U16 => device.build_input_stream(
                    config,
                    move |data: &[u16], _| {
                        if let Ok(mut p) = acc_cb.try_lock() {
                            let converted: Vec<f32> =
                                data.iter().map(|&s| (s as f32 / 32767.5) - 1.0).collect();
                            p.push_f32_interleaved(&converted, &tx);
                        }
                    },
                    err_fn,
                    None,
                ),
                other => return Err(format!("unsupported loopback sample format: {other:?}")),
            }
            .map_err(|e| format!("build loopback stream: {e}"))?;

            stream
                .play()
                .map_err(|e| format!("start loopback stream: {e}"))?;

            Ok((
                Self {
                    _stream: stream,
                    device_name,
                },
                rx,
            ))
        }
    }

    struct LoopbackPacketizer {
        src_rate: f64,
        dst_rate: f64,
        src_channels: usize,
        phase: f64,
        chunk: Vec<u8>,
        peak: i32,
        silent_chunks: u32,
    }

    impl LoopbackPacketizer {
        const CHUNK_BYTES: usize = 960 * 2 * 2; // 20 ms @ 48 kHz stereo PCM16

        fn new(src_rate: f64, src_channels: usize) -> Self {
            Self {
                src_rate,
                dst_rate: 48_000.0,
                src_channels,
                phase: 0.0,
                chunk: Vec::with_capacity(Self::CHUNK_BYTES),
                peak: 0,
                silent_chunks: 0,
            }
        }

        fn push_f32_interleaved(&mut self, data: &[f32], tx: &mpsc::SyncSender<Vec<u8>>) {
            let step = self.src_rate / self.dst_rate;
            let frames = data.len() / self.src_channels;
            if frames == 0 {
                return;
            }
            let mut idx = self.phase;
            while (idx as usize) < frames {
                let fi = idx as usize;
                let base = fi * self.src_channels;
                let l = data[base];
                let r = if self.src_channels >= 2 {
                    data[base + 1]
                } else {
                    l
                };
                let ls = (l.clamp(-1.0, 1.0) * 32767.0) as i16;
                let rs = (r.clamp(-1.0, 1.0) * 32767.0) as i16;
                let amp = (ls as i32).abs().max((rs as i32).abs());
                if amp > self.peak {
                    self.peak = amp;
                }
                self.chunk.extend_from_slice(&ls.to_le_bytes());
                self.chunk.extend_from_slice(&rs.to_le_bytes());
                if self.chunk.len() >= Self::CHUNK_BYTES {
                    let is_silent = self.peak < 4;
                    if is_silent {
                        self.silent_chunks = self.silent_chunks.saturating_add(1);
                    } else {
                        self.silent_chunks = 0;
                    }
                    // Suppress extended pure silence (> 1 s) to save Wi-Fi bandwidth.
                    if self.silent_chunks <= 50 {
                        let pkt = std::mem::replace(
                            &mut self.chunk,
                            Vec::with_capacity(Self::CHUNK_BYTES),
                        );
                        let _ = tx.try_send(pkt);
                    } else {
                        self.chunk.clear();
                    }
                    self.peak = 0;
                }
                idx += step;
            }
            self.phase = idx - frames as f64;
        }
    }
}

#[cfg(not(target_os = "windows"))]
mod imp {
    use std::sync::mpsc;
    use super::AudioOutputDeviceInfo;

    pub fn list_output_devices() -> Vec<AudioOutputDeviceInfo> {
        Vec::new()
    }
    pub fn find_default_virtual_mic_name() -> Option<String> {
        None
    }
    pub struct AudioOutputPlayer {
        pub device_name: String,
    }
    impl AudioOutputPlayer {
        pub fn start(_: Option<&str>, _: u32, _: u8, _: u32) -> Result<Self, String> {
            Err("Audio playback is only implemented on Windows.".into())
        }
        pub fn matches_format(&self, _: u32, _: u8) -> bool {
            true
        }
        pub fn push_pcm16_le(&self, _: &[u8]) -> usize {
            0
        }
        pub fn set_muted(&self, _: bool) {}
        pub fn set_volume(&self, _: f32) {}
    }
    pub struct SystemAudioLoopback {
        pub device_name: String,
    }
    impl SystemAudioLoopback {
        pub fn start() -> Result<(Self, mpsc::Receiver<Vec<u8>>), String> {
            Err("PC loopback capture is only implemented on Windows.".into())
        }
    }
}

pub use imp::{
    find_default_virtual_mic_name, list_output_devices, AudioOutputPlayer, SystemAudioLoopback,
};
