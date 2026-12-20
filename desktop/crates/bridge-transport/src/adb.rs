//! ADB device discovery, Android 11+ Wireless Debugging, port forwarding, and `scrcpy-server`
//! (`app_process`, UID 2000) launch builder.

use std::{
    path::{Path, PathBuf},
    process::{Child, Command, Stdio},
};

use serde::{Deserialize, Serialize};
use thiserror::Error;

#[derive(Debug, Error)]
pub enum AdbError {
    #[error("adb binary not found on PATH or ANDROID_HOME/platform-tools")]
    BinaryNotFound,
    #[error("adb command failed: {0}")]
    CommandFailed(String),
    #[error("io error: {0}")]
    Io(#[from] std::io::Error),
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct AdbDevice {
    pub serial: String,
    pub state: String,
    pub model: Option<String>,
    pub transport_id: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct VirtualDisplaySpec {
    pub width: u32,
    pub height: u32,
    pub dpi: u32,
}

impl VirtualDisplaySpec {
    pub fn desktop_1080p() -> Self {
        Self {
            width: 1920,
            height: 1080,
            dpi: 320,
        }
    }

    pub fn format_arg(&self) -> String {
        format!("{}x{}/{}", self.width, self.height, self.dpi)
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ScrcpyLaunchOptions {
    pub server_version: String,
    pub scid: u32,
    pub max_size: u32,
    pub max_fps: u32,
    pub video_bit_rate: u32,
    pub video_codec: String,
    pub audio_enabled: bool,
    pub tunnel_forward: bool,
    pub virtual_display: Option<VirtualDisplaySpec>,
    pub start_app: Option<String>,
}

impl Default for ScrcpyLaunchOptions {
    fn default() -> Self {
        Self {
            server_version: "3.1".into(),
            scid: 0x1234_5678,
            max_size: 1920,
            max_fps: 60,
            video_bit_rate: 12_000_000,
            video_codec: "h264".into(),
            audio_enabled: true,
            tunnel_forward: true,
            virtual_display: None,
            start_app: None,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AdbEnvironmentStatus {
    pub adb_available: bool,
    pub adb_path: Option<String>,
    pub scrcpy_available: bool,
    pub scrcpy_jar_path: Option<String>,
    pub hint: String,
}

pub fn check_adb_environment() -> AdbEnvironmentStatus {
    let adb = find_adb_binary();
    let jar = find_scrcpy_server_jar();
    let hint = match (adb.is_some(), jar.is_some()) {
        (true, true) => "Pro Mode ready (ADB + scrcpy-server detected).".into(),
        (false, false) => "Install Android Platform-Tools (adb.exe) and place scrcpy-server.jar in %APPDATA%\\MobiDock\\ (or next to MobiDock.exe) to enable Pro Mode.".into(),
        (false, true) => "adb.exe not found. Add platform-tools to PATH or place adb.exe next to MobiDock.exe.".into(),
        (true, false) => "ADB found, but scrcpy-server.jar was not found. Place scrcpy-server.jar in %APPDATA%\\MobiDock\\ or set SCRCPY_SERVER_PATH.".into(),
    };
    AdbEnvironmentStatus {
        adb_available: adb.is_some(),
        adb_path: adb.map(|p| p.display().to_string()),
        scrcpy_available: jar.is_some(),
        scrcpy_jar_path: jar.map(|p| p.display().to_string()),
        hint,
    }
}

pub fn find_scrcpy_server_jar() -> Option<PathBuf> {
    if let Some(explicit) = std::env::var_os("SCRCPY_SERVER_PATH") {
        let p = PathBuf::from(explicit);
        if p.is_file() {
            return Some(p);
        }
    }
    let mut dirs = Vec::new();
    if let Ok(exe) = std::env::current_exe() {
        if let Some(parent) = exe.parent() {
            dirs.push(parent.to_path_buf());
        }
    }
    if let Some(appdata) = std::env::var_os("APPDATA") {
        dirs.push(PathBuf::from(appdata).join("MobiDock"));
    }
    if let Some(home) = std::env::var_os("USERPROFILE") {
        dirs.push(PathBuf::from(home).join("Downloads"));
    }
    for dir in dirs {
        for name in ["scrcpy-server.jar", "scrcpy-server"] {
            let candidate = dir.join(name);
            if candidate.is_file() {
                return Some(candidate);
            }
        }
    }
    None
}

impl ScrcpyLaunchOptions {
    /// Builds `app_process` arguments matching the `scrcpy-server` 3.x CLI contract.
    pub fn build_server_args(&self, remote_jar_path: &str) -> Vec<String> {
        let mut args = vec![
            format!("CLASSPATH={remote_jar_path}"),
            "app_process".into(),
            "/".into(),
            "com.genymobile.scrcpy.Server".into(),
            self.server_version.clone(),
            format!("scid={:08x}", self.scid & 0x7FFF_FFFF),
            format!("tunnel_forward={}", self.tunnel_forward),
            format!("video_codec={}", self.video_codec),
            format!("max_size={}", self.max_size),
            format!("max_fps={}", self.max_fps),
            format!("video_bit_rate={}", self.video_bit_rate),
            format!("audio={}", self.audio_enabled),
            "control=true".into(),
            "send_device_meta=true".into(),
            "send_codec_meta=true".into(),
            "send_frame_meta=true".into(),
            "send_dummy_byte=true".into(),
            "clipboard_autosync=true".into(),
        ];
        if let Some(ref vd) = self.virtual_display {
            args.push(format!("new_display={}", vd.format_arg()));
        }
        if let Some(ref app) = self.start_app {
            args.push(format!("start_app={app}"));
        }
        args
    }

    pub fn abstract_socket_name(&self) -> String {
        format!("localabstract:scrcpy_{:08x}", self.scid & 0x7FFF_FFFF)
    }
}

/// Parses the output of `adb devices -l` into structured device entries.
pub fn parse_devices_output(stdout: &str) -> Vec<AdbDevice> {
    let mut devices = Vec::new();
    for line in stdout.lines() {
        let trimmed = line.trim();
        if trimmed.is_empty()
            || trimmed.starts_with("List of devices")
            || trimmed.starts_with('*')
        {
            continue;
        }
        let mut parts = trimmed.split_whitespace();
        let Some(serial) = parts.next() else {
            continue;
        };
        let Some(state) = parts.next() else {
            continue;
        };
        let mut model = None;
        let mut transport_id = None;
        for token in parts {
            if let Some(val) = token.strip_prefix("model:") {
                model = Some(val.replace('_', " "));
            } else if let Some(val) = token.strip_prefix("transport_id:") {
                transport_id = Some(val.to_string());
            }
        }
        devices.push(AdbDevice {
            serial: serial.to_string(),
            state: state.to_string(),
            model,
            transport_id,
        });
    }
    devices
}

pub struct AdbManager {
    binary: PathBuf,
}

impl AdbManager {
    pub fn discover() -> Result<Self, AdbError> {
        if let Some(path) = find_adb_binary() {
            Ok(Self { binary: path })
        } else {
            Err(AdbError::BinaryNotFound)
        }
    }

    pub fn with_binary(binary: impl Into<PathBuf>) -> Self {
        Self {
            binary: binary.into(),
        }
    }

    pub fn binary_path(&self) -> &Path {
        &self.binary
    }

    pub fn list_devices(&self) -> Result<Vec<AdbDevice>, AdbError> {
        let out = self.run_args(&["devices", "-l"])?;
        Ok(parse_devices_output(&out))
    }

    /// Pairs an Android 11+ device over Wireless Debugging (`adb pair <ip:port> <code>`).
    pub fn pair_wireless(&self, host_port: &str, code: &str) -> Result<String, AdbError> {
        self.run_args(&["pair", host_port, code])
    }

    /// Connects to an Android 11+ Wireless Debugging endpoint (`adb connect <ip:port>`).
    pub fn connect_wireless(&self, host_port: &str) -> Result<String, AdbError> {
        self.run_args(&["connect", host_port])
    }

    pub fn push_file(&self, serial: &str, local: &Path, remote: &str) -> Result<String, AdbError> {
        let local_str = local.to_string_lossy().into_owned();
        self.run_args(&["-s", serial, "push", &local_str, remote])
    }

    pub fn forward_port(
        &self,
        serial: &str,
        local_port: u16,
        remote_spec: &str,
    ) -> Result<String, AdbError> {
        let local_spec = format!("tcp:{local_port}");
        self.run_args(&["-s", serial, "forward", &local_spec, remote_spec])
    }

    pub fn remove_forward(&self, serial: &str, local_port: u16) -> Result<String, AdbError> {
        let local_spec = format!("tcp:{local_port}");
        self.run_args(&["-s", serial, "forward", "--remove", &local_spec])
    }

    /// Launches `scrcpy-server` on the Android device via `app_process` (UID 2000).
    pub fn spawn_scrcpy_server(
        &self,
        serial: &str,
        remote_jar_path: &str,
        opts: &ScrcpyLaunchOptions,
    ) -> Result<Child, AdbError> {
        let server_args = opts.build_server_args(remote_jar_path);
        let child = Command::new(&self.binary)
            .args(["-s", serial, "shell"])
            .args(server_args)
            .stdout(Stdio::piped())
            .stderr(Stdio::piped())
            .spawn()?;
        Ok(child)
    }

    fn run_args(&self, args: &[&str]) -> Result<String, AdbError> {
        let output = Command::new(&self.binary).args(args).output()?;
        if !output.status.success() {
            let stderr = String::from_utf8_lossy(&output.stderr).trim().to_string();
            let stdout = String::from_utf8_lossy(&output.stdout).trim().to_string();
            let msg = if !stderr.is_empty() { stderr } else { stdout };
            return Err(AdbError::CommandFailed(msg));
        }
        Ok(String::from_utf8_lossy(&output.stdout).into_owned())
    }
}

fn find_adb_binary() -> Option<PathBuf> {
    let exe_name = if cfg!(target_os = "windows") {
        "adb.exe"
    } else {
        "adb"
    };
    if let Ok(exe) = std::env::current_exe() {
        if let Some(parent) = exe.parent() {
            let candidate = parent.join(exe_name);
            if candidate.is_file() {
                return Some(candidate);
            }
            let nested = parent.join("platform-tools").join(exe_name);
            if nested.is_file() {
                return Some(nested);
            }
        }
    }
    if let Some(paths) = std::env::var_os("PATH") {
        for dir in std::env::split_paths(&paths) {
            let candidate = dir.join(exe_name);
            if candidate.is_file() {
                return Some(candidate);
            }
        }
    }
    for env_key in ["ANDROID_HOME", "ANDROID_SDK_ROOT"] {
        if let Some(sdk) = std::env::var_os(env_key) {
            let candidate = PathBuf::from(sdk).join("platform-tools").join(exe_name);
            if candidate.is_file() {
                return Some(candidate);
            }
        }
    }
    if let Some(local_appdata) = std::env::var_os("LOCALAPPDATA") {
        let candidate = PathBuf::from(local_appdata)
            .join("Android")
            .join("Sdk")
            .join("platform-tools")
            .join(exe_name);
        if candidate.is_file() {
            return Some(candidate);
        }
    }
    if let Some(home) = std::env::var_os("USERPROFILE") {
        let candidate = PathBuf::from(home)
            .join("Downloads")
            .join("platform-tools")
            .join(exe_name);
        if candidate.is_file() {
            return Some(candidate);
        }
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_adb_devices_l_output() {
        let sample = "\
List of devices attached
* daemon started successfully
RFCX12345AB            device usb:1-2 product:panther model:Pixel_7 device:panther transport_id:4
192.168.1.42:41831     device product:dm3q model:SM_S918B device:dm3q transport_id:7
";
        let devices = parse_devices_output(sample);
        assert_eq!(devices.len(), 2);
        assert_eq!(devices[0].serial, "RFCX12345AB");
        assert_eq!(devices[0].model.as_deref(), Some("Pixel 7"));
        assert_eq!(devices[0].transport_id.as_deref(), Some("4"));
        assert_eq!(devices[1].serial, "192.168.1.42:41831");
        assert_eq!(devices[1].model.as_deref(), Some("SM S918B"));
    }

    #[test]
    fn builds_scrcpy_3x_virtual_display_args() {
        let opts = ScrcpyLaunchOptions {
            scid: 0x00ab_cdef,
            max_fps: 120,
            virtual_display: Some(VirtualDisplaySpec::desktop_1080p()),
            start_app: Some("com.example.game".into()),
            ..Default::default()
        };
        let args = opts.build_server_args("/data/local/tmp/scrcpy-server.jar");
        assert!(args.contains(&"CLASSPATH=/data/local/tmp/scrcpy-server.jar".to_string()));
        assert!(args.contains(&"scid=00abcdef".to_string()));
        assert!(args.contains(&"max_fps=120".to_string()));
        assert!(args.contains(&"new_display=1920x1080/320".to_string()));
        assert!(args.contains(&"start_app=com.example.game".to_string()));
        assert_eq!(opts.abstract_socket_name(), "localabstract:scrcpy_00abcdef");
    }
}
