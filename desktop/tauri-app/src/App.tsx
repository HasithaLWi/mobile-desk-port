import { useEffect, useState } from "react";
import { invoke } from "@tauri-apps/api/core";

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
  mdns_active: boolean;
  connected_device: string | null;
  connection_kind: string | null;
  sas_code: string | null;
  pings_answered: number;
  udp_packets_received: number;
  udp_packets_rejected: number;
  input_injection_errors: number;
  video_frames_received: number;
  decoded_video_frames: number;
  last_video_resolution: string | null;
  audio_frames_received: number;
  audio_samples_buffered: number;
  clipboard_events_received: number;
  last_clipboard_preview: string | null;
  files_verified: number;
  file_bytes_received: number;
  last_saved_file: string | null;
  notifications: NotificationEntry[];
  last_input_summary: string | null;
  active_keymap: string;
}

const FALLBACK_SNAPSHOT: BridgeSnapshot = {
  version: "0.1.4",
  listening: false,
  host_ips: ["192.168.1.100"],
  selected_ip: "192.168.1.100",
  pairing_uri: "deskbridge://pair?ip=192.168.1.100&tcp=47200&udp=47201&token=842910&host=Windows%20Desktop",
  control_port: 47200,
  udp_port: 47201,
  pairing_token: "842910",
  inject_input: false,
  sync_clipboard: false,
  mdns_active: false,
  connected_device: null,
  connection_kind: null,
  sas_code: null,
  pings_answered: 0,
  udp_packets_received: 0,
  udp_packets_rejected: 0,
  input_injection_errors: 0,
  video_frames_received: 0,
  decoded_video_frames: 0,
  last_video_resolution: null,
  audio_frames_received: 0,
  audio_samples_buffered: 0,
  clipboard_events_received: 0,
  last_clipboard_preview: null,
  files_verified: 0,
  file_bytes_received: 0,
  last_saved_file: null,
  notifications: [],
  last_input_summary: null,
  active_keymap: "Default Touch + Keyboard",
};

function isTauriRuntime(): boolean {
  return typeof window !== "undefined" && "__TAURI_INTERNALS__" in window;
}

export default function App() {
  const [snapshot, setSnapshot] = useState<BridgeSnapshot>(FALLBACK_SNAPSHOT);
  const [selectedIp, setSelectedIp] = useState<string>("");
  const [qrSvg, setQrSvg] = useState<string>("");
  const [qrUri, setQrUri] = useState<string>(FALLBACK_SNAPSHOT.pairing_uri);
  const [injectInput, setInjectInput] = useState(true);
  const [syncClipboard, setSyncClipboard] = useState(true);
  const [virtualDisplay, setVirtualDisplay] = useState(false);
  const [adbDevices, setAdbDevices] = useState<AdbDevice[]>([]);
  const [adbHostPort, setAdbHostPort] = useState("192.168.1.42:37099");
  const [adbPairCode, setAdbPairCode] = useState("");
  const [statusMessage, setStatusMessage] = useState<string>(
    "Ready. Scan QR code or pick this PC via mDNS auto-discovery on Android.",
  );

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
    const timer = window.setInterval(() => void refreshSnapshot(), 1000);
    return () => window.clearInterval(timer);
  }, []);

  useEffect(() => {
    void refreshQr(selectedIp);
  }, [selectedIp, snapshot.control_port, snapshot.udp_port, snapshot.pairing_token]);

  async function handleStartListener() {
    if (!isTauriRuntime()) {
      setStatusMessage("Browser preview mode — run inside Tauri to start bridge-daemon listener.");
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

  async function handleCopyUri() {
    try {
      await navigator.clipboard.writeText(qrUri);
      setStatusMessage("Pairing URI copied to clipboard.");
    } catch {
      setStatusMessage(qrUri);
    }
  }

  async function handleLaunchViewport() {
    if (!isTauriRuntime()) {
      setStatusMessage("Browser preview mode — run inside Tauri to launch native wgpu viewport.");
      return;
    }
    try {
      const msg = await invoke<string>("launch_native_viewport", {
        virtualDisplay,
        width: virtualDisplay ? 1280 : 640,
        height: virtualDisplay ? 720 : 480,
        maxFps: 120,
      });
      setStatusMessage(msg);
    } catch (err) {
      setStatusMessage(String(err));
    }
  }

  async function handleRefreshAdb() {
    if (!isTauriRuntime()) {
      setStatusMessage("Browser preview mode — run inside Tauri to query ADB devices.");
      return;
    }
    try {
      const devices = await invoke<AdbDevice[]>("list_adb_devices");
      setAdbDevices(devices);
      setStatusMessage(`Found ${devices.length} ADB device(s).`);
    } catch (err) {
      setStatusMessage(String(err));
    }
  }

  async function handlePairAdb() {
    if (!isTauriRuntime()) return;
    try {
      const out = await invoke<string>("pair_adb_wireless", {
        hostPort: adbHostPort,
        code: adbPairCode,
      });
      setStatusMessage(out.trim() || "ADB wireless pairing succeeded.");
    } catch (err) {
      setStatusMessage(String(err));
    }
  }

  async function handleConnectAdb() {
    if (!isTauriRuntime()) return;
    try {
      const out = await invoke<string>("connect_adb_wireless", { hostPort: adbHostPort });
      setStatusMessage(out.trim() || "ADB wireless connect requested.");
      await handleRefreshAdb();
    } catch (err) {
      setStatusMessage(String(err));
    }
  }

  async function handleNotificationAction(notificationId: string, actionLabel: string) {
    if (!isTauriRuntime()) return;
    try {
      const msg = await invoke<string>("send_notification_action", {
        notificationId,
        actionLabel,
        replyText: null,
      });
      setStatusMessage(msg);
    } catch (err) {
      setStatusMessage(String(err));
    }
  }

  const qrDataUrl = qrSvg ? `data:image/svg+xml;charset=utf-8,${encodeURIComponent(qrSvg)}` : "";

  return (
    <main className="layout">
      <header className="topbar">
        <div className="brand">
          <h1>
            DeskBridge Control Hub
            <span className="version-pill">v{snapshot.version || "0.1.4"}</span>
          </h1>
          <p>Local-first Android ↔ Windows Bidirectional Device Bridge</p>
        </div>
        <span className={`badge ${snapshot.connected_device ? "badge-ok" : ""}`}>
          {snapshot.connected_device
            ? `Connected: ${snapshot.connected_device}`
            : snapshot.listening
              ? snapshot.mdns_active
                ? "Listening + mDNS"
                : "Listening"
              : "Idle"}
        </span>
      </header>

      <section className="grid">
        <article className="card">
          <h2>Easy Pair (QR + Auto-Discovery)</h2>
          <div className="qr-wrap">
            <div className="qr-box">
              {qrDataUrl ? (
                <img src={qrDataUrl} alt="DeskBridge pairing QR code" />
              ) : (
                <span className="meta">Run Tauri to render live QR</span>
              )}
            </div>
            <div className="qr-info">
              <label className="meta" htmlFor="ip-select">
                LAN IP Address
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
                <span>Token / SAS</span>
                <strong>
                  {snapshot.pairing_token} / {snapshot.sas_code ?? "Pending"}
                </strong>
              </div>
              <div className="row">
                <button className="btn btn-secondary btn-small" onClick={() => void handleCopyUri()}>
                  Copy URI
                </button>
              </div>
            </div>
          </div>
          <label className="toggle">
            <input
              type="checkbox"
              checked={injectInput}
              onChange={(e) => setInjectInput(e.target.checked)}
            />
            Win32 Touchpad & Keyboard Injection
          </label>
          <label className="toggle">
            <input
              type="checkbox"
              checked={syncClipboard}
              onChange={(e) => setSyncClipboard(e.target.checked)}
            />
            Bidirectional Clipboard Sync
          </label>
          <div className="row">
            <button className="btn" onClick={handleStartListener}>
              {snapshot.listening ? "Listener Active" : "Start Listener & mDNS"}
            </button>
          </div>
        </article>

        <article className="card">
          <h2>Productivity & A/V Core (Phase 4)</h2>
          <div className="kv">
            <span>UDP Valid / Replay Rejected</span>
            <strong>
              {snapshot.udp_packets_received} / {snapshot.udp_packets_rejected}
            </strong>
          </div>
          <div className="kv">
            <span>Input Errors (UIPI)</span>
            <strong>{snapshot.input_injection_errors}</strong>
          </div>
          <div className="kv">
            <span>Clipboard / Files Verified</span>
            <strong>
              {snapshot.clipboard_events_received} / {snapshot.files_verified}
            </strong>
          </div>
          <div className="kv">
            <span>Video Rx / Decoded</span>
            <strong>
              {snapshot.video_frames_received} / {snapshot.decoded_video_frames}
              {snapshot.last_video_resolution ? ` (${snapshot.last_video_resolution})` : ""}
            </strong>
          </div>
          <div className="kv">
            <span>Audio Frames / Buffered</span>
            <strong>
              {snapshot.audio_frames_received} / {snapshot.audio_samples_buffered} smp
            </strong>
          </div>
          <p className="meta">
            Last Input: {snapshot.last_input_summary ?? "None"}
            <br />
            Last Clipboard: {snapshot.last_clipboard_preview ?? "None"}
            <br />
            Last Saved File: {snapshot.last_saved_file ?? "None"}
          </p>
        </article>

        <article className="card">
          <h2>Live Viewport, Webcam & ADB Mirror</h2>
          <div className="note-box">
            <strong>Live Camera vs Full Phone Screen:</strong> Start Webcam on Android to stream
            live frames directly into the native wgpu viewport. Full Android screen mirroring (apps
            &amp; games) requires Plane 2 ADB + <code>scrcpy-server.jar</code>.
          </div>
          <div className="kv">
            <span>Virtual Cam / Mic ABI</span>
            <strong>DBV1 SharedMem / AudioJitter</strong>
          </div>
          <div className="kv">
            <span>ADB Devices Detected</span>
            <strong>{adbDevices.length}</strong>
          </div>
          <input
            className="input"
            value={adbHostPort}
            onChange={(e) => setAdbHostPort(e.target.value)}
            placeholder="Wireless ADB ip:port"
          />
          <input
            className="input"
            value={adbPairCode}
            onChange={(e) => setAdbPairCode(e.target.value)}
            placeholder="6-digit Wireless Pairing Code"
          />
          <div className="row">
            <button className="btn btn-secondary btn-small" onClick={handleRefreshAdb}>
              Scan ADB
            </button>
            <button className="btn btn-secondary btn-small" onClick={handlePairAdb}>
              Pair Wi-Fi
            </button>
            <button className="btn btn-secondary btn-small" onClick={handleConnectAdb}>
              Connect
            </button>
          </div>
          <label className="toggle">
            <input
              type="checkbox"
              checked={virtualDisplay}
              onChange={(e) => setVirtualDisplay(e.target.checked)}
            />
            Launch Viewport as Virtual Display (1280×720)
          </label>
          <div className="row">
            <button className="btn" onClick={handleLaunchViewport}>
              Launch Native wgpu Viewport
            </button>
          </div>
        </article>
      </section>

      <section className="card">
        <h2>Android Notifications ({snapshot.notifications.length})</h2>
        {snapshot.notifications.length === 0 ? (
          <p className="meta">
            No mirrored notifications yet. Enable Notification Access in the DeskBridge Android app
            (note: install via <code>adb install</code> if Play Protect blocks sideloading).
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

      <footer className="topbar">
        <span className="meta">{statusMessage}</span>
        <button className="btn btn-secondary" onClick={() => void refreshSnapshot()}>
          Refresh Status
        </button>
      </footer>
    </main>
  );
}
