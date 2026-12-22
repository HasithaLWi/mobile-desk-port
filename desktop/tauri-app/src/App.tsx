import { useEffect, useState } from "react";
import { invoke } from "@tauri-apps/api/core";
import { getCurrentWebview } from "@tauri-apps/api/webview";
import mobidockIcon from "./assets/mobidock-icon.png";
import mobidockWordmark from "./assets/mobidock-wordmark.png";
import KeymapEditor, { type GameToggleKey, type KeymapProfile } from "./KeymapEditor";

interface GamepadStatus {
  connected: boolean;
  name: string | null;
  passthrough_active: boolean;
  last_summary: string;
}

interface NotificationEntry {
  notification_id: string;
  app_name: string;
  title: string;
  body: string;
  posted_at_ms: number;
  actions: string[];
}

interface AdbDevice {
  serial: string;
  state: string;
  model: string | null;
  transport_id: string | null;
}

interface AdbEnvStatus {
  adb_available: boolean;
  adb_path: string | null;
  scrcpy_available: boolean;
  scrcpy_jar_path: string | null;
  hint: string;
}

interface ScrcpyStatus {
  active: boolean;
  serial: string | null;
  width: number;
  height: number;
  message: string;
}

interface DesktopPrefs {
  close_to_tray: boolean;
  minimize_to_tray: boolean;
  auto_start_listener: boolean;
  start_minimized: boolean;
  start_with_windows: boolean;
  inject_input: boolean;
  sync_clipboard: boolean;
  play_phone_audio: boolean;
  phone_audio_volume: number;
  mic_output_device: string | null;
  send_pc_audio: boolean;
  active_game_profile_id: string;
  game_toggle_key: GameToggleKey;
}

const DEFAULT_PREFS: DesktopPrefs = {
  close_to_tray: true,
  minimize_to_tray: false,
  auto_start_listener: true,
  start_minimized: false,
  start_with_windows: false,
  inject_input: true,
  sync_clipboard: true,
  play_phone_audio: true,
  phone_audio_volume: 1.0,
  mic_output_device: null,
  send_pc_audio: true,
  active_game_profile_id: "fps-touch",
  game_toggle_key: "F1",
};

interface AudioOutputDeviceInfo {
  name: string;
  is_default: boolean;
  is_virtual_hint: boolean;
}

interface MonitorInfo {
  index: number;
  name: string;
  width: number;
  height: number;
}

interface BridgeSnapshot {
  version: string;
  listening: boolean;
  host_ips: string[];
  selected_ip: string;
  pairing_uri: string;
  control_port: number;
  udp_port: number;
  pairing_token: string;
  inject_input: boolean;
  sync_clipboard: boolean;
  gyro_to_mouse: boolean;
  mdns_active: boolean;
  desktop_stream_active: boolean;
  desktop_frames_sent: number;
  desktop_monitor_index: number;
  connected_device: string | null;
  connection_kind: string | null;
  sas_code: string | null;
  last_disconnect_reason: string | null;
  last_error: string | null;
  pings_answered: number;
  udp_packets_received: number;
  udp_packets_rejected: number;
  sensor_packets_received: number;
  last_sensor_sample: [number, number, number] | null;
  input_injection_errors: number;
  video_frames_received: number;
  decoded_video_frames: number;
  video_decode_errors: number;
  last_video_error: string | null;
  last_video_resolution: string | null;
  audio_frames_received: number;
  phone_audio_frames: number;
  pc_audio_frames_sent: number;
  pc_audio_active: boolean;
  phone_audio_device: string | null;
  mic_audio_device: string | null;
  last_audio_error: string | null;
  audio_samples_buffered: number;
  clipboard_events_received: number;
  last_clipboard_preview: string | null;
  last_auth_status: string | null;
  files_verified: number;
  file_bytes_received: number;
  last_saved_file: string | null;
  files_sent: number;
  file_bytes_sent: number;
  last_sent_file: string | null;
  last_file_status: string | null;
  notifications: NotificationEntry[];
  last_input_summary: string | null;
  active_keymap: string;
}

const FALLBACK_SNAPSHOT: BridgeSnapshot = {
  version: "0.6.0",
  listening: false,
  host_ips: ["192.168.1.100"],
  selected_ip: "192.168.1.100",
  pairing_uri:
    "deskbridge://pair?ip=192.168.1.100&tcp=47200&udp=47201&token=842910&host=MobiDock%20PC",
  control_port: 47200,
  udp_port: 47201,
  pairing_token: "842910",
  inject_input: false,
  sync_clipboard: false,
  gyro_to_mouse: false,
  mdns_active: false,
  desktop_stream_active: false,
  desktop_frames_sent: 0,
  desktop_monitor_index: 0,
  connected_device: null,
  connection_kind: null,
  sas_code: null,
  last_disconnect_reason: null,
  last_error: null,
  pings_answered: 0,
  udp_packets_received: 0,
  udp_packets_rejected: 0,
  sensor_packets_received: 0,
  last_sensor_sample: null,
  input_injection_errors: 0,
  video_frames_received: 0,
  decoded_video_frames: 0,
  video_decode_errors: 0,
  last_video_error: null,
  last_video_resolution: null,
  audio_frames_received: 0,
  phone_audio_frames: 0,
  pc_audio_frames_sent: 0,
  pc_audio_active: false,
  phone_audio_device: null,
  mic_audio_device: null,
  last_audio_error: null,
  audio_samples_buffered: 0,
  clipboard_events_received: 0,
  last_clipboard_preview: null,
  last_auth_status: null,
  files_verified: 0,
  file_bytes_received: 0,
  last_saved_file: null,
  files_sent: 0,
  file_bytes_sent: 0,
  last_sent_file: null,
  last_file_status: null,
  notifications: [],
  last_input_summary: null,
  active_keymap: "Default Touch + Keyboard",
};

function isTauriRuntime(): boolean {
  return typeof window !== "undefined" && "__TAURI_INTERNALS__" in window;
}

export default function App() {
  const [theme, setTheme] = useState<"light" | "dark">(() => {
    const saved = window.localStorage.getItem("mobidock-theme");
    return saved === "dark" ? "dark" : "light";
  });
  const [snapshot, setSnapshot] = useState<BridgeSnapshot>(FALLBACK_SNAPSHOT);
  const [selectedIp, setSelectedIp] = useState<string>("");
  const [qrSvg, setQrSvg] = useState<string>("");
  const [qrUri, setQrUri] = useState<string>(FALLBACK_SNAPSHOT.pairing_uri);
  const [injectInput, setInjectInput] = useState(true);
  const [syncClipboard, setSyncClipboard] = useState(true);
  const [virtualDisplay, setVirtualDisplay] = useState(false);
  const [monitors, setMonitors] = useState<MonitorInfo[]>([]);
  const [monitorIndex, setMonitorIndex] = useState(0);
  const [desktopMaxSide, setDesktopMaxSide] = useState(1280);
  const [showAdvancedAdb, setShowAdvancedAdb] = useState(false);
  const [adbDevices, setAdbDevices] = useState<AdbDevice[]>([]);
  const [adbEnv, setAdbEnv] = useState<AdbEnvStatus | null>(null);
  const [adbInlineMsg, setAdbInlineMsg] = useState<string>("");
  const [scrcpyStatus, setScrcpyStatus] = useState<ScrcpyStatus>({
    active: false,
    serial: null,
    width: 0,
    height: 0,
    message: "",
  });
  const [adbHostPort, setAdbHostPort] = useState("");
  const [adbPairCode, setAdbPairCode] = useState("");
  const [replyDrafts, setReplyDrafts] = useState<Record<string, string>>({});
  const [desktopPrefs, setDesktopPrefs] = useState<DesktopPrefs>(DEFAULT_PREFS);
  const [audioDevices, setAudioDevices] = useState<AudioOutputDeviceInfo[]>([]);
  const [gameProfiles, setGameProfiles] = useState<KeymapProfile[]>([]);
  const [showKeymapEditor, setShowKeymapEditor] = useState(false);
  const [editorBgUrl, setEditorBgUrl] = useState<string | null>(null);
  const [installingTools, setInstallingTools] = useState(false);
  const [gamepadStatus, setGamepadStatus] = useState<GamepadStatus>({
    connected: false,
    name: null,
    passthrough_active: false,
    last_summary: "No PC controller detected.",
  });
  const [statusMessage, setStatusMessage] = useState<string>(
    "Ready. Click Start Listening, then scan the QR code from MobiDock on your phone.",
  );

  useEffect(() => {
    document.documentElement.setAttribute("data-theme", theme);
    window.localStorage.setItem("mobidock-theme", theme);
  }, [theme]);

  async function refreshSnapshot() {
    if (!isTauriRuntime()) return;
    try {
      const next = await invoke<BridgeSnapshot>("get_bridge_snapshot");
      setSnapshot(next);
      setSelectedIp((prev) => prev || next.selected_ip);
    } catch (err) {
      setStatusMessage(String(err));
    }
  }

  async function refreshQr(ipOverride?: string) {
    if (!isTauriRuntime()) return;
    try {
      const [uri, svg] = await invoke<[string, string]>("get_pairing_qr_svg", {
        ipOverride: ipOverride || selectedIp || null,
      });
      setQrUri(uri);
      setQrSvg(svg);
    } catch (err) {
      setStatusMessage(String(err));
    }
  }

  useEffect(() => {
    if (!isTauriRuntime()) return;
    void refreshSnapshot();
    void invoke<MonitorInfo[]>("list_pc_monitors")
      .then((list) => setMonitors(list))
      .catch(() => {});
    void invoke<AudioOutputDeviceInfo[]>("list_audio_output_devices")
      .then((list) => setAudioDevices(list))
      .catch(() => {});
    void invoke<KeymapProfile[]>("list_game_profiles")
      .then((list) => setGameProfiles(list))
      .catch(() => {});
    void invoke<GamepadStatus>("get_gamepad_status")
      .then((gs) => setGamepadStatus(gs))
      .catch(() => {});
    void invoke<AdbEnvStatus>("check_adb_status")
      .then((env) => setAdbEnv(env))
      .catch(() => {});
    void invoke<DesktopPrefs>("get_desktop_prefs")
      .then((p) => {
        setDesktopPrefs(p);
        setInjectInput(p.inject_input);
        setSyncClipboard(p.sync_clipboard);
      })
      .catch(() => {});
    const timer = window.setInterval(() => {
      void refreshSnapshot();
      void invoke<ScrcpyStatus>("get_scrcpy_status")
        .then((s) => setScrcpyStatus(s))
        .catch(() => {});
      void invoke<GamepadStatus>("get_gamepad_status")
        .then((gs) => setGamepadStatus(gs))
        .catch(() => {});
    }, 1000);
    let unlisten: (() => void) | undefined;
    void getCurrentWebview()
      .onDragDropEvent((event) => {
        if (event.payload.type === "drop" && event.payload.paths.length > 0) {
          const first = event.payload.paths[0];
          void invoke<string>("send_file_to_phone", { path: first })
            .then((msg) => setStatusMessage(msg))
            .catch((err) => setStatusMessage(String(err)));
        }
      })
      .then((fn) => {
        unlisten = fn;
      })
      .catch(() => {});
    return () => {
      window.clearInterval(timer);
      if (unlisten) unlisten();
    };
  }, []);

  useEffect(() => {
    void refreshQr(selectedIp);
  }, [selectedIp, snapshot.control_port, snapshot.udp_port, snapshot.pairing_token]);

  async function updateDesktopPref(patch: Partial<DesktopPrefs>) {
    const next: DesktopPrefs = { ...desktopPrefs, ...patch };
    setDesktopPrefs(next);
    if (!isTauriRuntime()) return;
    try {
      const saved = await invoke<DesktopPrefs>("set_desktop_prefs", { prefs: next });
      setDesktopPrefs(saved);
      setStatusMessage("Background & startup setting saved.");
    } catch (err) {
      setStatusMessage(String(err));
    }
  }

  async function handleQuitApp() {
    if (!isTauriRuntime()) return;
    try {
      await invoke("quit_app");
    } catch (err) {
      setStatusMessage(String(err));
    }
  }

  async function handleStartListener() {
    if (!isTauriRuntime()) {
      setStatusMessage("Browser preview mode — open the desktop app to start pairing.");
      return;
    }
    try {
      const msg = await invoke<string>("start_daemon_session", {
        injectInput,
        syncClipboard,
        receiveDir: null,
      });
      setStatusMessage(msg);
      await refreshSnapshot();
      await refreshQr(selectedIp);
    } catch (err) {
      setStatusMessage(String(err));
    }
  }

  async function handleStopListener() {
    if (!isTauriRuntime()) return;
    try {
      const msg = await invoke<string>("stop_daemon_session");
      setStatusMessage(msg);
      await refreshSnapshot();
    } catch (err) {
      setStatusMessage(String(err));
    }
  }

  async function handleCopyUri() {
    try {
      await navigator.clipboard.writeText(qrUri);
      setStatusMessage("Pairing link copied to clipboard.");
    } catch {
      setStatusMessage(qrUri);
    }
  }

  async function handleLaunchViewport() {
    if (!isTauriRuntime()) {
      setStatusMessage("Browser preview mode — open the desktop app to open Live Screen.");
      return;
    }
    try {
      const msg = await invoke<string>("launch_native_viewport", {
        virtualDisplay,
        width: virtualDisplay ? 1280 : 540,
        height: virtualDisplay ? 720 : 960,
        maxFps: 60,
      });
      setStatusMessage(msg);
    } catch (err) {
      setStatusMessage(String(err));
    }
  }

  async function handleToggleDesktopStream() {
    if (!isTauriRuntime()) return;
    const nextEnabled = !snapshot.desktop_stream_active;
    const bitrate = desktopMaxSide >= 1920 ? 6_000_000 : desktopMaxSide >= 1280 ? 3_000_000 : 1_500_000;
    try {
      const msg = await invoke<string>("set_desktop_stream", {
        enabled: nextEnabled,
        monitorIndex,
        maxLongSide: desktopMaxSide,
        fps: desktopMaxSide >= 1280 ? 30 : 20,
        bitrateBps: bitrate,
      });
      setStatusMessage(msg);
      await refreshSnapshot();
    } catch (err) {
      setStatusMessage(String(err));
    }
  }

  async function handleToggleGyroMouse(enabled: boolean) {
    if (!isTauriRuntime()) return;
    try {
      const msg = await invoke<string>("set_gyro_to_mouse", { enabled });
      setStatusMessage(msg);
      await refreshSnapshot();
    } catch (err) {
      setStatusMessage(String(err));
    }
  }

  async function handleRequestApproval() {
    if (!isTauriRuntime()) return;
    try {
      const msg = await invoke<string>("request_biometric_approval", {
        actionLabel: "Authorize sensitive action on MobiDock PC",
      });
      setStatusMessage(msg);
      await refreshSnapshot();
    } catch (err) {
      setStatusMessage(String(err));
    }
  }

  async function handleSendFileToPhone() {
    if (!isTauriRuntime()) return;
    try {
      const msg = await invoke<string>("send_file_to_phone", { path: null });
      setStatusMessage(msg);
      await refreshSnapshot();
    } catch (err) {
      setStatusMessage(String(err));
    }
  }

  async function handleRefreshAdb() {
    if (!isTauriRuntime()) return;
    try {
      const env = await invoke<AdbEnvStatus>("check_adb_status");
      setAdbEnv(env);
      if (!env.adb_available) {
        setAdbInlineMsg(env.hint);
        setStatusMessage(env.hint);
        return;
      }
      const devices = await invoke<AdbDevice[]>("list_adb_devices");
      setAdbDevices(devices);
      const msg = `Found ${devices.length} connected debugging device(s).`;
      setAdbInlineMsg(msg);
      setStatusMessage(msg);
    } catch (err) {
      const msg = String(err);
      setAdbInlineMsg(msg);
      setStatusMessage(msg);
    }
  }

  async function handlePairAdb() {
    if (!isTauriRuntime()) return;
    try {
      const out = await invoke<string>("pair_adb_wireless", {
        hostPort: adbHostPort,
        code: adbPairCode,
      });
      const msg = out.trim() || "Wireless debugging paired. Now enter the Connect IP:Port and click Connect.";
      setAdbInlineMsg(msg);
      setStatusMessage(msg);
    } catch (err) {
      const msg = String(err);
      setAdbInlineMsg(msg);
      setStatusMessage(msg);
    }
  }

  async function handleConnectAdb() {
    if (!isTauriRuntime()) return;
    try {
      const out = await invoke<string>("connect_adb_wireless", { hostPort: adbHostPort });
      const msg = out.trim() || "Wireless debugging connect requested.";
      setAdbInlineMsg(msg);
      setStatusMessage(msg);
      await handleRefreshAdb();
    } catch (err) {
      const msg = String(err);
      setAdbInlineMsg(msg);
      setStatusMessage(msg);
    }
  }

  async function handleStartScrcpy(
    serial: string,
    opts?: { maxSize?: number; maxFps?: number; bitrateBps?: number },
  ) {
    if (!isTauriRuntime()) return;
    try {
      const msg = await invoke<string>("start_scrcpy_mirror", {
        serial,
        maxSize: opts?.maxSize ?? 1280,
        maxFps: opts?.maxFps ?? 60,
        bitrateBps: opts?.bitrateBps ?? 8_000_000,
        virtualDisplay,
      });
      setAdbInlineMsg(msg);
      setStatusMessage(msg);
      await handleLaunchViewport();
    } catch (err) {
      const msg = String(err);
      setAdbInlineMsg(msg);
      setStatusMessage(msg);
    }
  }

  async function handleInstallProTools() {
    if (!isTauriRuntime()) return;
    setInstallingTools(true);
    setAdbInlineMsg("Downloading Google Platform-Tools + scrcpy-server v3.1...");
    try {
      const msg = await invoke<string>("install_pro_mode_tools");
      setAdbInlineMsg(msg);
      setStatusMessage(msg);
      const env = await invoke<AdbEnvStatus>("check_adb_status");
      setAdbEnv(env);
      await handleRefreshAdb();
    } catch (err) {
      const msg = String(err);
      setAdbInlineMsg(msg);
      setStatusMessage(msg);
    } finally {
      setInstallingTools(false);
    }
  }

  async function handleSelectGameProfile(id: string) {
    setDesktopPrefs((prev) => ({ ...prev, active_game_profile_id: id }));
    if (!isTauriRuntime()) return;
    try {
      const active = await invoke<KeymapProfile>("set_active_game_profile", { id });
      setStatusMessage(`Game profile ready: ${active.name}`);
    } catch (err) {
      setStatusMessage(String(err));
    }
  }

  async function handleSelectToggleKey(key: GameToggleKey) {
    setDesktopPrefs((prev) => ({ ...prev, game_toggle_key: key }));
    if (!isTauriRuntime()) return;
    try {
      await invoke<GameToggleKey>("set_game_toggle_key", { key });
      setStatusMessage(`Game Mode lock key set to ${key === "F1" ? "F1" : "` (Tilde)"}.`);
    } catch (err) {
      setStatusMessage(String(err));
    }
  }

  async function handleSaveGameProfile(profile: KeymapProfile) {
    if (!isTauriRuntime()) return;
    try {
      const saved = await invoke<KeymapProfile>("save_game_profile", { profile });
      const list = await invoke<KeymapProfile[]>("list_game_profiles");
      setGameProfiles(list);
      setDesktopPrefs((prev) => ({ ...prev, active_game_profile_id: saved.id }));
      setShowKeymapEditor(false);
      setStatusMessage(`Saved game profile: ${saved.name}`);
    } catch (err) {
      setStatusMessage(String(err));
    }
  }

  async function handleDeleteGameProfile(id: string) {
    if (!isTauriRuntime()) return;
    try {
      const list = await invoke<KeymapProfile[]>("delete_game_profile", { id });
      setGameProfiles(list);
      if (desktopPrefs.active_game_profile_id === id && list.length > 0) {
        await handleSelectGameProfile(list[0].id);
      }
      setShowKeymapEditor(false);
      setStatusMessage("Game profile deleted.");
    } catch (err) {
      setStatusMessage(String(err));
    }
  }

  async function handleCaptureEditorFrame() {
    if (!isTauriRuntime()) return;
    try {
      const dataUrl = await invoke<string>("capture_live_frame_data_url");
      setEditorBgUrl(dataUrl);
      setStatusMessage("Captured latest frame for keymap editor.");
    } catch (err) {
      setStatusMessage(String(err));
    }
  }

  async function handleToggleGamepadPassthrough(enabled: boolean) {
    if (!isTauriRuntime()) return;
    try {
      const next = await invoke<GamepadStatus>("set_gamepad_passthrough", { enabled });
      setGamepadStatus(next);
      setStatusMessage(
        enabled
          ? "PC controller passthrough enabled (requires active Pro Mode session)."
          : "PC controller passthrough paused.",
      );
    } catch (err) {
      setStatusMessage(String(err));
    }
  }

  async function handleStopScrcpy() {
    if (!isTauriRuntime()) return;
    try {
      const msg = await invoke<string>("stop_scrcpy_mirror");
      setAdbInlineMsg(msg);
      setStatusMessage(msg);
    } catch (err) {
      setAdbInlineMsg(String(err));
    }
  }

  async function handleNotificationAction(
    notificationId: string,
    actionLabel: string,
    replyText?: string,
  ) {
    if (!isTauriRuntime()) return;
    try {
      const msg = await invoke<string>("send_notification_action", {
        notificationId,
        actionLabel,
        replyText: replyText ?? null,
      });
      setStatusMessage(msg);
      if (actionLabel === "reply") {
        setReplyDrafts((prev) => ({ ...prev, [notificationId]: "" }));
      }
    } catch (err) {
      setStatusMessage(String(err));
    }
  }

  const qrDataUrl = qrSvg ? `data:image/svg+xml;charset=utf-8,${encodeURIComponent(qrSvg)}` : "";
  const sensorText = snapshot.last_sensor_sample
    ? snapshot.last_sensor_sample.map((v) => v.toFixed(2)).join(", ")
    : "No motion data yet";

  return (
    <main className="layout">
      <header className="topbar">
        <div className="brand-group">
          <img src={mobidockIcon} alt="MobiDock icon" className="brand-logo" />
          <div className="brand">
            <h1>
              MobiDock MobileDesk Bridge
              <span className="version-pill">v{snapshot.version || "0.6.0"}</span>
            </h1>
            <p>Private local bridge between your Android phone and Windows PC</p>
          </div>
        </div>
        <div className="header-actions">
          <span className={`badge ${snapshot.connected_device ? "badge-ok" : ""}`}>
            {snapshot.connected_device
              ? `Connected: ${snapshot.connected_device}`
              : snapshot.listening
                ? snapshot.last_disconnect_reason
                  ? "Disconnected · Listening"
                  : "Ready to Pair"
                : "Offline"}
          </span>
          <button
            className="btn btn-secondary btn-small"
            onClick={() => setTheme((prev) => (prev === "light" ? "dark" : "light"))}
          >
            {theme === "light" ? "Dark Mode" : "Light Mode"}
          </button>
        </div>
      </header>

      <section className="grid">
        <article className="card">
          <h2>Quick Pair</h2>
          <div className="qr-wrap">
            <div className="qr-box">
              {qrDataUrl ? (
                <img src={qrDataUrl} alt="MobiDock pairing QR code" />
              ) : (
                <span className="meta">QR ready inside desktop app</span>
              )}
            </div>
            <div className="qr-info">
              <label className="meta" htmlFor="ip-select">
                PC Network Address
              </label>
              <select
                id="ip-select"
                className="select"
                value={selectedIp || snapshot.selected_ip}
                onChange={(e) => setSelectedIp(e.target.value)}
              >
                {(snapshot.host_ips.length > 0 ? snapshot.host_ips : [snapshot.selected_ip]).map(
                  (ip) => (
                    <option key={ip} value={ip}>
                      {ip}
                    </option>
                  ),
                )}
              </select>
              <div className="kv">
                <span>Pair PIN</span>
                <strong>{snapshot.pairing_token}</strong>
              </div>
              <div className="kv">
                <span>Verify Code</span>
                <strong>{snapshot.sas_code ?? "Waiting"}</strong>
              </div>
              <button className="btn btn-secondary btn-small" onClick={() => void handleCopyUri()}>
                Copy Pairing Link
              </button>
            </div>
          </div>
          <label className="toggle">
            <input
              type="checkbox"
              checked={injectInput}
              onChange={(e) => setInjectInput(e.target.checked)}
            />
            Allow Phone Touchpad &amp; Keyboard Control
          </label>
          <label className="toggle">
            <input
              type="checkbox"
              checked={syncClipboard}
              onChange={(e) => setSyncClipboard(e.target.checked)}
            />
            Sync Clipboard Both Ways
          </label>
          <div className="row">
            <button
              className="btn btn-green"
              style={{ flex: 1 }}
              onClick={handleStartListener}
              disabled={snapshot.listening}
            >
              {snapshot.listening ? "Listening on Local Wi-Fi" : "Start Listening"}
            </button>
            {snapshot.listening && (
              <button className="btn btn-secondary" onClick={() => void handleStopListener()}>
                Stop
              </button>
            )}
          </div>
          {(snapshot.last_error || (!snapshot.connected_device && snapshot.last_disconnect_reason)) && (
            <div className="note-box">
              {snapshot.last_error || snapshot.last_disconnect_reason}
            </div>
          )}
        </article>

        <article className="card">
          <h2>Live Activity &amp; Security</h2>
          <div className="kv">
            <span>Touchpad Packets</span>
            <strong>
              {snapshot.udp_packets_received} received
              {snapshot.udp_packets_rejected > 0 ? ` (${snapshot.udp_packets_rejected} blocked)` : ""}
            </strong>
          </div>
          <div className="kv">
            <span>Files Received / Sent</span>
            <strong>
              {snapshot.files_verified} rx · {snapshot.files_sent} tx
            </strong>
          </div>
          {snapshot.last_file_status && <div className="note-box">{snapshot.last_file_status}</div>}
          <button className="btn btn-secondary" onClick={() => void handleSendFileToPhone()}>
            Send File to Phone (or Drop Here)
          </button>
          <div className="kv">
            <span>Video Frames</span>
            <strong>
              {snapshot.decoded_video_frames} / {snapshot.video_frames_received}
              {snapshot.last_video_resolution ? ` (${snapshot.last_video_resolution})` : ""}
            </strong>
          </div>
          {snapshot.video_decode_errors > 0 && snapshot.last_video_error && (
            <div className="note-box">
              Video decode ({snapshot.video_decode_errors}): {snapshot.last_video_error}
            </div>
          )}
          <div className="kv">
            <span>Phone / Mic Audio</span>
            <strong>
              {snapshot.phone_audio_frames} media ·{" "}
              {Math.max(0, snapshot.audio_frames_received - snapshot.phone_audio_frames)} mic
            </strong>
          </div>
          <div className="kv">
            <span>PC Audio Sent</span>
            <strong>
              {snapshot.pc_audio_frames_sent} chunks
              {snapshot.pc_audio_active ? " (Live)" : ""}
            </strong>
          </div>
          {snapshot.last_audio_error && (
            <div className="note-box">Audio: {snapshot.last_audio_error}</div>
          )}
          <label className="toggle">
            <input
              type="checkbox"
              checked={desktopPrefs.play_phone_audio}
              onChange={(e) => void updateDesktopPref({ play_phone_audio: e.target.checked })}
            />
            Play Phone Media Audio on PC Speakers
          </label>
          <div className="kv">
            <span>Phone Audio Volume</span>
            <strong>{Math.round(desktopPrefs.phone_audio_volume * 100)}%</strong>
          </div>
          <input
            type="range"
            min={0}
            max={1.5}
            step={0.05}
            value={desktopPrefs.phone_audio_volume}
            onChange={(e) =>
              void updateDesktopPref({ phone_audio_volume: Number(e.target.value) })
            }
          />
          <label className="meta" style={{ marginTop: 4 }}>
            Mic Routing Target (prevents speaker feedback)
          </label>
          <select
            className="select"
            value={desktopPrefs.mic_output_device ?? ""}
            onChange={(e) =>
              void updateDesktopPref({
                mic_output_device: e.target.value ? e.target.value : null,
              })
            }
          >
            <option value="">Auto Virtual Cable (Off if none)</option>
            {audioDevices.map((d) => (
              <option key={d.name} value={d.name}>
                {d.name}
                {d.is_virtual_hint ? " (Virtual Cable)" : d.is_default ? " (Default)" : ""}
              </option>
            ))}
          </select>
          <div className="kv">
            <span>Motion Sensors</span>
            <strong>{snapshot.sensor_packets_received} samples</strong>
          </div>
          <p className="meta">
            Motion: {sensorText}
            <br />
            Last Clipboard: {snapshot.last_clipboard_preview ?? "None"}
            <br />
            Last File: {snapshot.last_saved_file ?? "None"}
            <br />
            Phone Approval: {snapshot.last_auth_status ?? "Not requested"}
          </p>
          <label className="toggle">
            <input
              type="checkbox"
              checked={snapshot.gyro_to_mouse}
              onChange={(e) => void handleToggleGyroMouse(e.target.checked)}
            />
            Use Phone Motion to Move Mouse
          </label>
          <button className="btn btn-secondary" onClick={() => void handleRequestApproval()}>
            Request Phone Screen Lock Approval
          </button>
        </article>

        <article className="card">
          <h2>Screen Mirroring &amp; Camera</h2>
          <p className="meta">
            Open the <strong>Live Screen</strong> window below, then tap{" "}
            <strong>Share Phone Screen to PC</strong> or <strong>Webcam</strong> on MobiDock Android.
            Click/drag/scroll/type inside Live Screen to control the phone (Full edition: enable{" "}
            <em>Screen Control</em>; press <code>F11</code> for fullscreen, right-click = Back,
            middle-click = Home).
          </p>
          <label className="toggle">
            <input
              type="checkbox"
              checked={virtualDisplay}
              onChange={(e) => setVirtualDisplay(e.target.checked)}
            />
            Open as Wide Extended Display (1280×720)
          </label>
          <button className="btn" onClick={handleLaunchViewport}>
            Open Live Screen Window
          </button>

          <div className="details-box">
            <h2 style={{ fontSize: "14px", marginBottom: "4px" }}>PC → Phone Screen Mirror</h2>
            <p className="meta">
              Show your Windows desktop on your phone (works in both Standard and Full editions).
            </p>
            {monitors.length > 0 && (
              <select
                className="select"
                value={monitorIndex}
                onChange={(e) => setMonitorIndex(Number(e.target.value))}
              >
                {monitors.map((m) => (
                  <option key={m.index} value={m.index}>
                    {m.name} ({m.width}×{m.height})
                  </option>
                ))}
              </select>
            )}
            <select
              className="select"
              value={desktopMaxSide}
              onChange={(e) => setDesktopMaxSide(Number(e.target.value))}
            >
              <option value={1920}>1080p · 30 FPS (6 Mbps)</option>
              <option value={1280}>720p · 30 FPS (3 Mbps)</option>
              <option value={960}>540p · 20 FPS (1.5 Mbps)</option>
            </select>
            <label className="toggle">
              <input
                type="checkbox"
                checked={desktopPrefs.send_pc_audio}
                onChange={(e) => void updateDesktopPref({ send_pc_audio: e.target.checked })}
              />
              Include PC Audio (System Sound)
            </label>
            <button
              className={`btn ${snapshot.desktop_stream_active ? "btn-green" : "btn-secondary"}`}
              onClick={() => void handleToggleDesktopStream()}
            >
              {snapshot.desktop_stream_active
                ? `Stop PC Screen Share (${snapshot.desktop_frames_sent} frames)`
                : "Share PC Screen to Phone"}
            </button>
          </div>

          <div className="details-box">
            <button
              className="btn btn-secondary btn-small"
              onClick={() => {
                const next = !showAdvancedAdb;
                setShowAdvancedAdb(next);
                if (next) void handleRefreshAdb();
              }}
            >
              {showAdvancedAdb
                ? "Hide Advanced: USB / Wireless Debugging (Pro Mode)"
                : "Advanced: USB / Wireless Debugging (Pro Mode)"}
            </button>
            {showAdvancedAdb && (
              <>
                <div className="note-box">
                  {adbEnv ? adbEnv.hint : "Checking ADB & scrcpy-server availability..."}
                  <br />
                  <strong>6-digit code:</strong> Only for Developer Options → Wireless Debugging →
                  Pair device. Not needed for normal QR pairing.
                </div>
                {(!adbEnv || !adbEnv.adb_available || !adbEnv.scrcpy_available) && (
                  <button
                    className="btn btn-small"
                    disabled={installingTools}
                    onClick={() => void handleInstallProTools()}
                  >
                    {installingTools
                      ? "Downloading Pro Mode Tools..."
                      : "Install Pro Mode Tools (Google ADB + scrcpy v3.1)"}
                  </button>
                )}
                {adbInlineMsg && <div className="note-box">{adbInlineMsg}</div>}
                <div className="kv">
                  <span>Detected Devices</span>
                  <strong>{adbDevices.length}</strong>
                </div>
                {adbDevices.map((dev) => (
                  <div className="kv" key={dev.serial}>
                    <span>
                      {dev.model || dev.serial} ({dev.state})
                    </span>
                    <button
                      className="btn btn-secondary btn-small"
                      onClick={() =>
                        void (scrcpyStatus.active && scrcpyStatus.serial === dev.serial
                          ? handleStopScrcpy()
                          : handleStartScrcpy(dev.serial))
                      }
                    >
                      {scrcpyStatus.active && scrcpyStatus.serial === dev.serial
                        ? "Stop Pro"
                        : "Start Pro"}
                    </button>
                  </div>
                ))}
                <input
                  className="input"
                  value={adbHostPort}
                  onChange={(e) => setAdbHostPort(e.target.value)}
                  placeholder="Wireless Debugging IP:Port"
                />
                <input
                  className="input"
                  value={adbPairCode}
                  onChange={(e) => setAdbPairCode(e.target.value)}
                  placeholder="6-digit code from Developer Options"
                />
                <div className="row">
                  <button className="btn btn-secondary btn-small" onClick={handleRefreshAdb}>
                    Scan
                  </button>
                  <button className="btn btn-secondary btn-small" onClick={handlePairAdb}>
                    Pair
                  </button>
                  <button className="btn btn-secondary btn-small" onClick={handleConnectAdb}>
                    Connect
                  </button>
                </div>
              </>
            )}
          </div>
        </article>
      </section>

      <section className="card">
        <h2>Phone Notifications ({snapshot.notifications.length})</h2>
        {snapshot.notifications.length === 0 ? (
          <p className="meta">
            No notifications mirrored yet. Use the Full Android edition and enable Notification
            Access on your phone.
          </p>
        ) : (
          <div className="notif-list">
            {snapshot.notifications.map((n) => (
              <div className="notif-item" key={n.notification_id}>
                <div className="notif-head">
                  <strong>{n.app_name}</strong>
                  <span>{n.title}</span>
                </div>
                <p className="meta">{n.body}</p>
                <div className="row">
                  <input
                    className="input"
                    style={{ flex: 1 }}
                    value={replyDrafts[n.notification_id] ?? ""}
                    onChange={(e) =>
                      setReplyDrafts((prev) => ({ ...prev, [n.notification_id]: e.target.value }))
                    }
                    placeholder="Type reply..."
                  />
                  <button
                    className="btn btn-small"
                    onClick={() =>
                      void handleNotificationAction(
                        n.notification_id,
                        "reply",
                        replyDrafts[n.notification_id] ?? "",
                      )
                    }
                  >
                    Reply
                  </button>
                  <button
                    className="btn btn-secondary btn-small"
                    onClick={() => handleNotificationAction(n.notification_id, "dismiss")}
                  >
                    Dismiss
                  </button>
                </div>
              </div>
            ))}
          </div>
        )}
      </section>

      <section className="card">
        <h2>Gaming Mode &amp; Controller Passthrough</h2>
        <div className="grid">
          <div className="kv">
            <span>Pro Mode Backend</span>
            <strong>{scrcpyStatus.active ? `Active (${scrcpyStatus.serial})` : adbEnv?.adb_available && adbEnv?.scrcpy_available ? "Ready (Start Pro Mode)" : "Setup Needed"}</strong>
          </div>
          <div className="meta">
            Open <strong>Live Screen</strong> during Pro Mode and press{" "}
            <code>{desktopPrefs.game_toggle_key === "F1" ? "F1" : "`"}</code> to lock the cursor and
            play using the active profile below. Press <code>Esc</code> or{" "}
            <code>{desktopPrefs.game_toggle_key === "F1" ? "F1" : "`"}</code> to release.
          </div>
          <div style={{ display: "grid", gridTemplateColumns: "1.4fr 1fr", gap: 8 }}>
            <select
              className="select"
              value={desktopPrefs.active_game_profile_id}
              onChange={(e) => void handleSelectGameProfile(e.target.value)}
            >
              {gameProfiles.map((p) => (
                <option key={p.id} value={p.id}>
                  {p.name}
                </option>
              ))}
            </select>
            <select
              className="select"
              value={desktopPrefs.game_toggle_key}
              onChange={(e) => void handleSelectToggleKey(e.target.value as GameToggleKey)}
            >
              <option value="F1">Toggle Key: F1</option>
              <option value="Backquote">Toggle Key: ` (Tilde)</option>
            </select>
          </div>
          <div style={{ display: "flex", flexWrap: "wrap", gap: 8 }}>
            <button
              className="btn btn-secondary btn-small"
              onClick={() => {
                setShowKeymapEditor(true);
                void handleCaptureEditorFrame();
              }}
            >
              Open Visual Keymap Editor
            </button>
            {adbDevices.length > 0 && (
              <button
                className="btn btn-small"
                onClick={() =>
                  void handleStartScrcpy(adbDevices[0].serial, {
                    maxSize: 1600,
                    maxFps: 60,
                    bitrateBps: 10_000_000,
                  })
                }
              >
                Launch Pro Gaming (1600p · 60 FPS)
              </button>
            )}
          </div>
          <div className="kv">
            <span>PC Controller</span>
            <strong>{gamepadStatus.connected ? gamepadStatus.name || "Connected" : "None detected"}</strong>
          </div>
          <label className="toggle">
            <input
              type="checkbox"
              checked={gamepadStatus.passthrough_active}
              onChange={(e) => void handleToggleGamepadPassthrough(e.target.checked)}
            />
            Forward Xbox / PlayStation Controller to Android (UHID)
          </label>
          {gamepadStatus.last_summary && <div className="meta">{gamepadStatus.last_summary}</div>}
        </div>
      </section>

      {showKeymapEditor && gameProfiles.length > 0 && (
        <KeymapEditor
          initialProfile={
            gameProfiles.find((p) => p.id === desktopPrefs.active_game_profile_id) ??
            gameProfiles[0]
          }
          backgroundUrl={editorBgUrl}
          onCaptureFrame={() => void handleCaptureEditorFrame()}
          onSave={(profile) => void handleSaveGameProfile(profile)}
          onDelete={(id) => void handleDeleteGameProfile(id)}
          onClose={() => setShowKeymapEditor(false)}
        />
      )}

      <section className="card">
        <h2>Background &amp; Startup</h2>
        <div className="grid">
          <label className="toggle">
            <input
              type="checkbox"
              checked={desktopPrefs.close_to_tray}
              onChange={(e) => void updateDesktopPref({ close_to_tray: e.target.checked })}
            />
            Keep running in system tray when closing (X)
          </label>
          <label className="toggle">
            <input
              type="checkbox"
              checked={desktopPrefs.minimize_to_tray}
              onChange={(e) => void updateDesktopPref({ minimize_to_tray: e.target.checked })}
            />
            Hide to system tray when minimizing
          </label>
          <label className="toggle">
            <input
              type="checkbox"
              checked={desktopPrefs.auto_start_listener}
              onChange={(e) => void updateDesktopPref({ auto_start_listener: e.target.checked })}
            />
            Auto-start listener when MobiDock opens
          </label>
          <label className="toggle">
            <input
              type="checkbox"
              checked={desktopPrefs.start_with_windows}
              onChange={(e) => void updateDesktopPref({ start_with_windows: e.target.checked })}
            />
            Start with Windows (minimized to tray)
          </label>
          <label className="toggle">
            <input
              type="checkbox"
              checked={desktopPrefs.start_minimized}
              onChange={(e) => void updateDesktopPref({ start_minimized: e.target.checked })}
            />
            Always start minimized to tray
          </label>
          <div className="row">
            <button className="btn btn-secondary btn-small" onClick={() => void handleQuitApp()}>
              Quit MobiDock Completely
            </button>
          </div>
        </div>
      </section>

      <section className="card">
        <h2>About &amp; Developer Credits</h2>
        <div className="credits-row">
          <img src={mobidockWordmark} alt="MobiDock logo" className="credits-wordmark" />
          <div className="meta">
            <strong>MobiDock MobileDesk Bridge v{snapshot.version || "0.6.0"}</strong>
            <br />
            Developer: <strong>HasithaLWi (Hasitha Wijesinghe)</strong> · Team:{" "}
            <strong>Zentinova</strong>
            <br />
            Repository:{" "}
            <a
              className="credits-link"
              href="https://github.com/HasithaLWi/mobile-desk-port"
              target="_blank"
              rel="noreferrer"
            >
              github.com/HasithaLWi/mobile-desk-port
            </a>
            <br />
            100% local Wi-Fi / USB encryption — zero cloud servers, zero telemetry. MIT License.
            <br />
            Optional Pro Mode downloads <code>platform-tools</code> directly from Google (Android
            SDK terms) and <code>scrcpy-server</code> v3.1 (Apache License 2.0, Copyright ©
            Genymobile &amp; Romain Vimont).
          </div>
        </div>
      </section>

      <footer className="topbar">
        <span className="meta">{statusMessage}</span>
        <button className="btn btn-secondary btn-small" onClick={() => void refreshSnapshot()}>
          Refresh
        </button>
      </footer>
    </main>
  );
}
