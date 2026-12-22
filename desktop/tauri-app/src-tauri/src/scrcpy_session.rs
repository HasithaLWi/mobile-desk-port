use std::{
    io::{Read, Write},
    net::TcpStream,
    process::Child,
    sync::{
        atomic::{AtomicBool, AtomicU16, Ordering},
        Arc, Mutex,
    },
    thread,
    time::Duration,
};

use bridge_mirror::{scrcpy::remote_input_to_scrcpy_packets, LiveVideoSlot, VideoDecoder};
use bridge_protocol::{pb::RemoteInputCommand, VideoCodec, VideoFrameHeader};
use bridge_transport::adb::{
    find_scrcpy_server_jar, AdbManager, ScrcpyLaunchOptions, VirtualDisplaySpec,
};
use serde::{Deserialize, Serialize};

const REMOTE_JAR_PATH: &str = "/data/local/tmp/mobidock-scrcpy-server.jar";
const LOCAL_FORWARD_PORT: u16 = 27190;
const SCRCPY_PTS_CONFIG: u64 = 1 << 63;
const SCRCPY_PTS_KEYFRAME: u64 = 1 << 62;

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
pub struct ScrcpyStatus {
    pub active: bool,
    pub serial: Option<String>,
    pub width: u16,
    pub height: u16,
    pub message: String,
}

#[derive(Clone, Default)]
pub struct ScrcpyController {
    inner: Arc<Mutex<Option<ActiveScpyHolder>>>,
    last_message: Arc<Mutex<String>>,
}

struct ActiveScpyHolder {
    serial: String,
    stop: Arc<AtomicBool>,
    child: Option<Child>,
    control: Arc<Mutex<Option<TcpStream>>>,
    screen_w: Arc<AtomicU16>,
    screen_h: Arc<AtomicU16>,
}

impl ScrcpyController {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn is_active(&self) -> bool {
        self.inner
            .lock()
            .ok()
            .map(|g| g.is_some())
            .unwrap_or(false)
    }

    pub fn status(&self) -> ScrcpyStatus {
        let msg = self
            .last_message
            .lock()
            .ok()
            .map(|g| g.clone())
            .unwrap_or_default();
        if let Ok(guard) = self.inner.lock() {
            if let Some(active) = guard.as_ref() {
                return ScrcpyStatus {
                    active: true,
                    serial: Some(active.serial.clone()),
                    width: active.screen_w.load(Ordering::Relaxed),
                    height: active.screen_h.load(Ordering::Relaxed),
                    message: msg,
                };
            }
        }
        ScrcpyStatus {
            active: false,
            message: msg,
            ..Default::default()
        }
    }

    pub fn send_remote_input(&self, cmd: &RemoteInputCommand) -> bool {
        let (control, sw, sh) = match self.inner.lock() {
            Ok(guard) => match guard.as_ref() {
                Some(active) => (
                    active.control.clone(),
                    active.screen_w.load(Ordering::Relaxed),
                    active.screen_h.load(Ordering::Relaxed),
                ),
                None => return false,
            },
            Err(_) => return false,
        };
        let packets = remote_input_to_scrcpy_packets(cmd, sw, sh);
        self.send_raw_packets(&packets)
    }

    pub fn send_raw_packets(&self, packets: &[Vec<u8>]) -> bool {
        if packets.is_empty() {
            return self.is_active();
        }
        let control = match self.inner.lock() {
            Ok(guard) => match guard.as_ref() {
                Some(active) => active.control.clone(),
                None => return false,
            },
            Err(_) => return false,
        };
        if let Ok(mut guard) = control.lock() {
            if let Some(stream) = guard.as_mut() {
                for pkt in packets {
                    if stream.write_all(pkt).is_err() {
                        return false;
                    }
                }
                let _ = stream.flush();
                return true;
            }
        }
        false
    }

    pub fn start(
        &self,
        serial: String,
        max_size: u32,
        max_fps: u32,
        bitrate_bps: u32,
        virtual_display: bool,
        video_slot: LiveVideoSlot,
    ) -> Result<String, String> {
        self.stop();
        let adb = AdbManager::discover().map_err(|e| e.to_string())?;
        let jar = find_scrcpy_server_jar().ok_or_else(|| {
            "scrcpy-server.jar not found. Place it in %APPDATA%\\MobiDock\\ or set SCRCPY_SERVER_PATH."
                .to_string()
        })?;

        adb.push_file(&serial, &jar, REMOTE_JAR_PATH)
            .map_err(|e| format!("adb push scrcpy-server failed: {e}"))?;

        let opts = ScrcpyLaunchOptions {
            server_version: "3.1".into(),
            scid: 0x3A21_4401,
            max_size: max_size.clamp(480, 1920),
            max_fps: max_fps.clamp(15, 120),
            video_bit_rate: bitrate_bps.clamp(1_000_000, 16_000_000),
            video_codec: "h264".into(),
            audio_enabled: false,
            tunnel_forward: true,
            virtual_display: if virtual_display {
                Some(VirtualDisplaySpec::desktop_1080p())
            } else {
                None
            },
            start_app: None,
        };
        let _ = adb.remove_forward(&serial, LOCAL_FORWARD_PORT);
        adb.forward_port(&serial, LOCAL_FORWARD_PORT, &opts.abstract_socket_name())
            .map_err(|e| format!("adb forward failed: {e}"))?;

        let child = adb
            .spawn_scrcpy_server(&serial, REMOTE_JAR_PATH, &opts)
            .map_err(|e| format!("scrcpy-server launch failed: {e}"))?;

        // Connect video socket first (reads 1-byte dummy handshake), then control socket.
        let mut video_sock = connect_with_retry(LOCAL_FORWARD_PORT, Duration::from_secs(5))?;
        let mut dummy = [0u8; 1];
        video_sock
            .read_exact(&mut dummy)
            .map_err(|e| format!("scrcpy dummy handshake failed: {e}"))?;
        let _ = video_sock.set_nodelay(true);

        let control_sock = connect_with_retry(LOCAL_FORWARD_PORT, Duration::from_secs(3))?;
        let _ = control_sock.set_nodelay(true);

        let control_arc = Arc::new(Mutex::new(Some(control_sock)));
        let stop = Arc::new(AtomicBool::new(false));
        let stop_thread = stop.clone();
        let screen_w = Arc::new(AtomicU16::new(720));
        let screen_h = Arc::new(AtomicU16::new(1600));
        let sw_thread = screen_w.clone();
        let sh_thread = screen_h.clone();
        let msg_thread = self.last_message.clone();
        let inner_thread = self.inner.clone();

        thread::Builder::new()
            .name("mobidock-scrcpy-video".into())
            .spawn(move || {
                let res = run_video_loop(
                    &mut video_sock,
                    &stop_thread,
                    video_slot,
                    sw_thread,
                    sh_thread,
                );
                if let Err(err) = res {
                    if let Ok(mut g) = msg_thread.lock() {
                        *g = format!("Pro Mode stopped: {err}");
                    }
                }
                if let Ok(mut g) = inner_thread.lock() {
                    if g.as_ref().map(|a| Arc::ptr_eq(&a.stop, &stop_thread)).unwrap_or(false) {
                        if let Some(mut old) = g.take() {
                            if let Some(mut c) = old.child.take() {
                                let _ = c.kill();
                            }
                        }
                    }
                }
            })
            .map_err(|e| format!("spawn scrcpy reader: {e}"))?;

        let msg = format!("Pro Mode active on {serial} (open Live Screen window).");
        if let Ok(mut g) = self.last_message.lock() {
            *g = msg.clone();
        }
        if let Ok(mut g) = self.inner.lock() {
            *g = Some(ActiveScpyHolder {
                serial,
                stop,
                child: Some(child),
                control: control_arc,
                screen_w,
                screen_h,
            });
        }
        Ok(msg)
    }

    pub fn stop(&self) {
        let taken = self.inner.lock().ok().and_then(|mut g| g.take());
        if let Some(mut active) = taken {
            active.stop.store(true, Ordering::SeqCst);
            if let Ok(mut c) = active.control.lock() {
                *c = None;
            }
            if let Some(mut child) = active.child.take() {
                let _ = child.kill();
            }
            if let Ok(adb) = AdbManager::discover() {
                let _ = adb.remove_forward(&active.serial, LOCAL_FORWARD_PORT);
            }
            if let Ok(mut g) = self.last_message.lock() {
                *g = "Pro Mode stopped.".into();
            }
        }
    }
}

fn connect_with_retry(port: u16, timeout: Duration) -> Result<TcpStream, String> {
    let deadline = std::time::Instant::now() + timeout;
    loop {
        match TcpStream::connect(("127.0.0.1", port)) {
            Ok(sock) => return Ok(sock),
            Err(err) => {
                if std::time::Instant::now() >= deadline {
                    return Err(format!("could not connect to forwarded scrcpy port {port}: {err}"));
                }
                thread::sleep(Duration::from_millis(80));
            }
        }
    }
}

fn run_video_loop(
    stream: &mut TcpStream,
    stop: &AtomicBool,
    video_slot: LiveVideoSlot,
    screen_w: Arc<AtomicU16>,
    screen_h: Arc<AtomicU16>,
) -> Result<(), String> {
    let mut name_buf = [0u8; 64];
    stream
        .read_exact(&mut name_buf)
        .map_err(|e| format!("read device meta: {e}"))?;
    let mut codec_meta = [0u8; 12];
    stream
        .read_exact(&mut codec_meta)
        .map_err(|e| format!("read codec meta: {e}"))?;
    let w = u32::from_be_bytes(codec_meta[4..8].try_into().unwrap());
    let h = u32::from_be_bytes(codec_meta[8..12].try_into().unwrap());
    if w > 0 && h > 0 {
        screen_w.store(w.min(u16::MAX as u32) as u16, Ordering::Relaxed);
        screen_h.store(h.min(u16::MAX as u32) as u16, Ordering::Relaxed);
    }

    let mut decoder = VideoDecoder::new();
    let mut config_bytes: Option<Vec<u8>> = None;
    let mut seq = 1_000_000u64; // Distinct range from Wi-Fi video_seq
    let mut hdr_buf = [0u8; 12];

    while !stop.load(Ordering::SeqCst) {
        if let Err(e) = stream.read_exact(&mut hdr_buf) {
            return Err(format!("video stream closed ({e})"));
        }
        let pts_flags = u64::from_be_bytes(hdr_buf[0..8].try_into().unwrap());
        let pkt_len = u32::from_be_bytes(hdr_buf[8..12].try_into().unwrap()) as usize;
        if pkt_len == 0 || pkt_len > 16 * 1024 * 1024 {
            return Err(format!("invalid scrcpy packet length: {pkt_len}"));
        }
        let mut data = vec![0u8; pkt_len];
        stream
            .read_exact(&mut data)
            .map_err(|e| format!("read video packet: {e}"))?;

        let is_config = (pts_flags & SCRCPY_PTS_CONFIG) != 0;
        let is_key = (pts_flags & SCRCPY_PTS_KEYFRAME) != 0;
        if is_config {
            config_bytes = Some(data);
            continue;
        }
        let mut payload = Vec::with_capacity(16 + data.len() + config_bytes.as_ref().map_or(0, |c| c.len()));
        let frame_hdr = VideoFrameHeader {
            codec: VideoCodec::H264AnnexB,
            flags: if is_key { 1 } else { 0 },
            width: screen_w.load(Ordering::Relaxed),
            height: screen_h.load(Ordering::Relaxed),
            pts_us: pts_flags & !(SCRCPY_PTS_CONFIG | SCRCPY_PTS_KEYFRAME),
        };
        payload.extend_from_slice(&frame_hdr.encode());
        if is_key {
            if let Some(cfg) = &config_bytes {
                payload.extend_from_slice(cfg);
            }
        }
        payload.extend_from_slice(&data);

        if let Ok(Some((_, nv12))) = decoder.decode_payload(&payload) {
            screen_w.store(nv12.width.min(u16::MAX as u32) as u16, Ordering::Relaxed);
            screen_h.store(nv12.height.min(u16::MAX as u32) as u16, Ordering::Relaxed);
            seq += 1;
            if let Ok(mut guard) = video_slot.lock() {
                *guard = Some((seq, nv12));
            }
        }
    }
    Ok(())
}
