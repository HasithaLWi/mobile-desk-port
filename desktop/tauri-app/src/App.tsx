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

interface BridgeSnapshot {
  listening: boolean;
  control_port: number;
  udp_port: number;
  pairing_token: string;
  inject_input: boolean;
  sync_clipboard: boolean;
  connected_device: string | null;
  connection_kind: string | null;
  sas_code: string | null;
  pings_answered: number;
  udp_packets_received: number;
  udp_packets_rejected: number;
  input_injection_errors: number;
  video_frames_received: number;
  audio_frames_received: number;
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
  listening: false,
  control_port: 47200,
  udp_port: 47201,
  pairing_token: "842910",
  inject_input: false,
  sync_clipboard: false,
  connected_device: null,
  connection_kind: null,
  sas_code: null,
  pings_answered: 0,
  udp_packets_received: 0,
  udp_packets_rejected: 0,
  input_injection_errors: 0,
  video_frames_received: 0,
  audio_frames_received: 0,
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
  const [injectInput, setInjectInput] = useState(true);
  const [syncClipboard, setSyncClipboard] = useState(true);
  const [statusMessage, setStatusMessage] = useState<string>(
    "Ready. Start listener to accept Android pairing, or launch native wgpu viewport.",
  );

  async function refreshSnapshot() {
    if (!isTauriRuntime()) return;
    try {
      const next = await invoke<BridgeSnapshot>("get_bridge_snapshot");
      setSnapshot(next);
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
    } catch (err) {
      setStatusMessage(String(err));
    }
  }

  async function handleLaunchViewport() {
    if (!isTauriRuntime()) {
      setStatusMessage("Browser preview mode — run inside Tauri to launch native wgpu viewport.");
      return;
    }
    try {
      const msg = await invoke<string>("launch_native_viewport", { virtualDisplay: false });
      setStatusMessage(msg);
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

  return (
    <main className="layout">
      <header className="topbar">
        <div className="brand">
          <h1>DeskBridge Control Hub</h1>
          <p>Local-first Android ↔ Windows Bidirectional Device Bridge</p>
        </div>
        <span className="badge">
          {snapshot.connected_device
            ? `Connected: ${snapshot.connected_device}`
            : snapshot.listening
              ? "Listening"
              : "Idle"}
        </span>
      </header>

      <section className="grid">
        <article className="card">
          <h2>Zero-Trust Pairing & Session</h2>
          <p className="meta">
            Mutual ECDSA P-256 auth + directional AES-256-GCM UDP datagrams with replay guard.
          </p>
          <div className="kv">
            <span>Control TCP / UDP</span>
            <strong>
              {snapshot.control_port} / {snapshot.udp_port}
            </strong>
          </div>
          <div className="kv">
            <span>Pairing Token</span>
            <strong>{snapshot.pairing_token}</strong>
          </div>
          <div className="kv">
            <span>SAS Code</span>
            <strong>{snapshot.sas_code ?? "Pending"}</strong>
          </div>
          <label className="toggle">
            <input
              type="checkbox"
              checked={injectInput}
              onChange={(e) => setInjectInput(e.target.checked)}
            />
            Enable Win32 Touchpad/Keyboard Injection
          </label>
          <label className="toggle">
            <input
              type="checkbox"
              checked={syncClipboard}
              onChange={(e) => setSyncClipboard(e.target.checked)}
            />
            Enable Bidirectional Clipboard Sync
          </label>
          <div className="row">
            <button className="btn" onClick={handleStartListener}>
              {snapshot.listening ? "Listener Active" : "Start Listener"}
            </button>
          </div>
        </article>

        <article className="card">
          <h2>Productivity Core (Phase 2)</h2>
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
            <span>Clipboard Events</span>
            <strong>{snapshot.clipboard_events_received}</strong>
          </div>
          <div className="kv">
            <span>Files Verified / Bytes</span>
            <strong>
              {snapshot.files_verified} / {snapshot.file_bytes_received.toLocaleString()}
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
          <h2>Native wgpu Mirror & Peripherals</h2>
          <p className="meta">
            Dual-surface architecture: Tauri manages UI & profiles while Rust renders NV12 frames
            directly on GPU with UHID game input.
          </p>
          <div className="kv">
            <span>Active Keymap</span>
            <strong>{snapshot.active_keymap}</strong>
          </div>
          <div className="kv">
            <span>Video / Audio Frames</span>
            <strong>
              {snapshot.video_frames_received} / {snapshot.audio_frames_received}
            </strong>
          </div>
          <div className="kv">
            <span>Virtual Cam / Mic</span>
            <strong>DirectShow / Virtual-Audio-Driver</strong>
          </div>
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
            No mirrored notifications yet. Enable Notification Access in the DeskBridge Android app.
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
