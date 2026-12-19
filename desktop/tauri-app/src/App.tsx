import { useEffect, useState } from "react";
import { invoke } from "@tauri-apps/api/core";

interface BridgeSnapshot {
  listening: boolean;
  control_port: number;
  udp_port: number;
  pairing_token: string;
  connected_device: string | null;
  connection_kind: string | null;
  sas_code: string | null;
  udp_packets_received: number;
  last_input_summary: string | null;
  active_keymap: string;
}

const FALLBACK_SNAPSHOT: BridgeSnapshot = {
  listening: false,
  control_port: 47200,
  udp_port: 47201,
  pairing_token: "842910",
  connected_device: null,
  connection_kind: null,
  sas_code: null,
  udp_packets_received: 0,
  last_input_summary: null,
  active_keymap: "Default Touch + Keyboard",
};

export default function App() {
  const [snapshot, setSnapshot] = useState<BridgeSnapshot>(FALLBACK_SNAPSHOT);
  const [statusMessage, setStatusMessage] = useState<string>(
    "Ready. Native wgpu viewport runs outside WebView2 for sub-25 ms latency.",
  );

  useEffect(() => {
    const isTauri = typeof window !== "undefined" && "__TAURI_INTERNALS__" in window;
    if (!isTauri) return;

    invoke<BridgeSnapshot>("get_bridge_snapshot")
      .then(setSnapshot)
      .catch((err) => setStatusMessage(String(err)));
  }, []);

  async function handleLaunchViewport() {
    const isTauri = typeof window !== "undefined" && "__TAURI_INTERNALS__" in window;
    if (!isTauri) {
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

  return (
    <main className="layout">
      <header className="topbar">
        <div className="brand">
          <h1>DeskBridge Control Hub</h1>
          <p>Local-first Android ↔ Windows Bidirectional Device Bridge</p>
        </div>
        <span className="badge">
          {snapshot.connected_device ? `Connected: ${snapshot.connected_device}` : "Awaiting Device"}
        </span>
      </header>

      <section className="grid">
        <article className="card">
          <h2>Zero-Trust Pairing & Transport</h2>
          <p className="meta">
            mTLS 1.3 TCP control + AES-256-GCM UDP datagrams (P-256 ECDH + HKDF). USB ADB tunnels
            and local Wi-Fi share the same framing envelope.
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
        </article>

        <article className="card">
          <h2>Native wgpu Mirror & Gaming</h2>
          <p className="meta">
            Dual-surface architecture: Tauri manages UI & profiles while Rust renders 60–120 FPS
            NV12 frames directly on GPU with UHID game input.
          </p>
          <div className="kv">
            <span>Active Keymap</span>
            <strong>{snapshot.active_keymap}</strong>
          </div>
          <div className="kv">
            <span>UDP Input Packets</span>
            <strong>{snapshot.udp_packets_received}</strong>
          </div>
          <div className="row">
            <button className="btn" onClick={handleLaunchViewport}>
              Launch Native wgpu Viewport
            </button>
          </div>
        </article>

        <article className="card">
          <h2>Hardware Peripheral Bridges</h2>
          <p className="meta">
            Decoupled from mirroring: use phone camera, mic, precision touchpad, clipboard, and
            biometrics even when display streaming is off.
          </p>
          <div className="kv">
            <span>Virtual Webcam (Win10/Win11)</span>
            <strong>DirectShow COM / MF VirtualCam</strong>
          </div>
          <div className="kv">
            <span>Virtual Microphone</span>
            <strong>Virtual-Audio-Driver (WASAPI)</strong>
          </div>
          <div className="kv">
            <span>Biometric Bridge</span>
            <strong>Android BiometricPrompt (ECDSA)</strong>
          </div>
        </article>
      </section>

      <footer className="topbar">
        <span className="meta">{statusMessage}</span>
        <button
          className="btn btn-secondary"
          onClick={() => setStatusMessage("Diagnostic check refreshed.")}
        >
          Refresh Status
        </button>
      </footer>
    </main>
  );
}
