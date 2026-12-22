import React, { useEffect, useRef, useState } from "react";

export type GameInputBackend = "TouchMapper" | "UhidKeyboardMouse" | "UhidGamepad";
export type GameToggleKey = "F1" | "Backquote";

export interface NormPoint {
  x: number;
  y: number;
}

export interface WasdPadBinding {
  center: NormPoint;
  radius: number;
}

export interface MouseLookBinding {
  anchor: NormPoint;
  sensitivity_x: number;
  sensitivity_y: number;
  fire_button: NormPoint | null;
  aim_button: NormPoint | null;
}

export interface TapKeyBinding {
  key_name: string;
  target: NormPoint;
}

export interface KeymapProfile {
  id: string;
  name: string;
  backend: GameInputBackend;
  toggle_key: GameToggleKey;
  use_uhid_when_available: boolean;
  wasd_pad: WasdPadBinding | null;
  mouse_look: MouseLookBinding | null;
  tap_bindings: TapKeyBinding[];
}

type DragTarget =
  | { type: "wasd" }
  | { type: "look" }
  | { type: "fire" }
  | { type: "aim" }
  | { type: "tap"; index: number };

interface Props {
  initialProfile: KeymapProfile;
  backgroundUrl: string | null;
  onCaptureFrame: () => void;
  onSave: (profile: KeymapProfile) => void;
  onDelete: (id: string) => void;
  onClose: () => void;
}

function shortKeyLabel(code: string): string {
  if (code.startsWith("Key")) return code.slice(3);
  if (code.startsWith("Digit")) return code.slice(5);
  if (code === "Space") return "SPC";
  if (code === "ControlLeft" || code === "ControlRight") return "CTRL";
  if (code === "ShiftLeft" || code === "ShiftRight") return "SHFT";
  return code;
}

export default function KeymapEditor({
  initialProfile,
  backgroundUrl,
  onCaptureFrame,
  onSave,
  onDelete,
  onClose,
}: Props) {
  const [draft, setDraft] = useState<KeymapProfile>(() =>
    JSON.parse(JSON.stringify(initialProfile)),
  );
  const [dragging, setDragging] = useState<DragTarget | null>(null);
  const [addingTap, setAddingTap] = useState(false);
  const [rebindingIdx, setRebindingIdx] = useState<number | null>(null);
  const canvasRef = useRef<HTMLDivElement | null>(null);

  useEffect(() => {
    setDraft(JSON.parse(JSON.stringify(initialProfile)));
  }, [initialProfile]);

  useEffect(() => {
    if (rebindingIdx === null) return;
    function onKeyDown(e: KeyboardEvent) {
      e.preventDefault();
      e.stopPropagation();
      if (e.code === "Escape") {
        setRebindingIdx(null);
        return;
      }
      setDraft((prev) => {
        const next = [...prev.tap_bindings];
        if (next[rebindingIdx!]) {
          next[rebindingIdx!] = { ...next[rebindingIdx!], key_name: e.code };
        }
        return { ...prev, tap_bindings: next };
      });
      setRebindingIdx(null);
    }
    window.addEventListener("keydown", onKeyDown, true);
    return () => window.removeEventListener("keydown", onKeyDown, true);
  }, [rebindingIdx]);

  function toNorm(e: React.PointerEvent<HTMLElement>): NormPoint | null {
    const rect = canvasRef.current?.getBoundingClientRect();
    if (!rect || rect.width <= 0 || rect.height <= 0) return null;
    return {
      x: Math.min(1, Math.max(0, (e.clientX - rect.left) / rect.width)),
      y: Math.min(1, Math.max(0, (e.clientY - rect.top) / rect.height)),
    };
  }

  function handlePointerMove(e: React.PointerEvent<HTMLDivElement>) {
    if (!dragging) return;
    const p = toNorm(e);
    if (!p) return;
    setDraft((prev) => {
      if (dragging.type === "wasd" && prev.wasd_pad) {
        return { ...prev, wasd_pad: { ...prev.wasd_pad, center: p } };
      }
      if (dragging.type === "look" && prev.mouse_look) {
        return { ...prev, mouse_look: { ...prev.mouse_look, anchor: p } };
      }
      if (dragging.type === "fire" && prev.mouse_look) {
        return { ...prev, mouse_look: { ...prev.mouse_look, fire_button: p } };
      }
      if (dragging.type === "aim" && prev.mouse_look) {
        return { ...prev, mouse_look: { ...prev.mouse_look, aim_button: p } };
      }
      if (dragging.type === "tap") {
        const next = [...prev.tap_bindings];
        if (next[dragging.index]) {
          next[dragging.index] = { ...next[dragging.index], target: p };
        }
        return { ...prev, tap_bindings: next };
      }
      return prev;
    });
  }

  function handleCanvasClick(e: React.PointerEvent<HTMLDivElement>) {
    if (!addingTap) return;
    const p = toNorm(e);
    if (!p) return;
    const newIdx = draft.tap_bindings.length;
    setDraft((prev) => ({
      ...prev,
      tap_bindings: [...prev.tap_bindings, { key_name: "KeyE", target: p }],
    }));
    setAddingTap(false);
    setRebindingIdx(newIdx);
  }

  function startDrag(target: DragTarget, e: React.PointerEvent<HTMLElement>) {
    e.stopPropagation();
    (e.currentTarget as HTMLElement).setPointerCapture?.(e.pointerId);
    setDragging(target);
  }

  return (
    <div
      style={{
        position: "fixed",
        inset: 0,
        background: "rgba(15, 23, 42, 0.72)",
        zIndex: 1000,
        display: "flex",
        alignItems: "center",
        justifyContent: "center",
        padding: 16,
      }}
    >
      <div
        className="card"
        style={{
          width: "min(980px, 96vw)",
          maxHeight: "94vh",
          overflowY: "auto",
          display: "flex",
          flexDirection: "column",
          gap: 10,
        }}
      >
        <div className="kv">
          <h2 style={{ margin: 0 }}>Visual Keymap Editor</h2>
          <button className="btn btn-secondary btn-small" onClick={onClose}>
            Close
          </button>
        </div>

        <div style={{ display: "grid", gridTemplateColumns: "1fr 1fr 1fr", gap: 8 }}>
          <input
            className="input"
            value={draft.name}
            placeholder="Profile name"
            onChange={(e) => setDraft({ ...draft, name: e.target.value })}
          />
          <select
            className="select"
            value={draft.backend}
            onChange={(e) =>
              setDraft({
                ...draft,
                backend: e.target.value as GameInputBackend,
                use_uhid_when_available: e.target.value !== "TouchMapper",
              })
            }
          >
            <option value="TouchMapper">Touch Keymapper (WASD + Look)</option>
            <option value="UhidKeyboardMouse">Native KB + Mouse (UHID)</option>
            <option value="UhidGamepad">Native Controller (UHID)</option>
          </select>
          <select
            className="select"
            value={draft.toggle_key}
            onChange={(e) => setDraft({ ...draft, toggle_key: e.target.value as GameToggleKey })}
          >
            <option value="F1">Lock Key: F1</option>
            <option value="Backquote">Lock Key: ` (Tilde)</option>
          </select>
        </div>

        <div style={{ display: "flex", flexWrap: "wrap", gap: 8 }}>
          <button className="btn btn-secondary btn-small" onClick={onCaptureFrame}>
            Capture Live Frame
          </button>
          {draft.backend === "TouchMapper" && (
            <>
              <button
                className="btn btn-secondary btn-small"
                onClick={() =>
                  setDraft((prev) => ({
                    ...prev,
                    wasd_pad: prev.wasd_pad
                      ? null
                      : { center: { x: 0.18, y: 0.72 }, radius: 0.09 },
                  }))
                }
              >
                {draft.wasd_pad ? "Hide WASD" : "Add WASD"}
              </button>
              <button
                className="btn btn-secondary btn-small"
                onClick={() =>
                  setDraft((prev) => ({
                    ...prev,
                    mouse_look: prev.mouse_look
                      ? null
                      : {
                          anchor: { x: 0.7, y: 0.5 },
                          sensitivity_x: 0.0018,
                          sensitivity_y: 0.0018,
                          fire_button: { x: 0.88, y: 0.78 },
                          aim_button: { x: 0.88, y: 0.54 },
                        },
                  }))
                }
              >
                {draft.mouse_look ? "Hide Mouse Look" : "Add Mouse Look"}
              </button>
              <button
                className={`btn btn-small ${addingTap ? "btn-green" : "btn-secondary"}`}
                onClick={() => setAddingTap((v) => !v)}
              >
                {addingTap ? "Click Canvas to Place Key..." : "+ Add Tap Key"}
              </button>
            </>
          )}
        </div>

        {rebindingIdx !== null && (
          <div className="note-box">
            Press any keyboard key to bind this button (Esc to cancel)...
          </div>
        )}

        <div
          ref={canvasRef}
          onPointerMove={handlePointerMove}
          onPointerUp={() => setDragging(null)}
          onPointerCancel={() => setDragging(null)}
          onPointerDown={handleCanvasClick}
          style={{
            position: "relative",
            width: "100%",
            aspectRatio: "16 / 9",
            background: backgroundUrl
              ? `#000 url("${backgroundUrl}") center/contain no-repeat`
              : "linear-gradient(135deg, #0f172a, #1e293b)",
            borderRadius: 12,
            border: "1px solid rgba(148,163,184,0.35)",
            overflow: "hidden",
            userSelect: "none",
            cursor: addingTap ? "crosshair" : "default",
          }}
        >
          {draft.backend !== "TouchMapper" && (
            <div
              style={{
                position: "absolute",
                inset: 0,
                display: "flex",
                alignItems: "center",
                justifyContent: "center",
                color: "#e2e8f0",
                fontSize: 13,
                padding: 24,
                textAlign: "center",
              }}
            >
              Native UHID mode sends standard hardware peripheral events directly to Android — no
              on-screen touch buttons needed.
            </div>
          )}

          {draft.backend === "TouchMapper" && draft.wasd_pad && (
            <div
              onPointerDown={(e) => startDrag({ type: "wasd" }, e)}
              style={{
                position: "absolute",
                left: `${draft.wasd_pad.center.x * 100}%`,
                top: `${draft.wasd_pad.center.y * 100}%`,
                width: `${draft.wasd_pad.radius * 2 * 100}%`,
                aspectRatio: "1 / 1",
                transform: "translate(-50%, -50%)",
                borderRadius: "50%",
                border: "2px solid #38bdf8",
                background: "rgba(56, 189, 248, 0.22)",
                display: "flex",
                alignItems: "center",
                justifyContent: "center",
                color: "#fff",
                fontWeight: 700,
                fontSize: 12,
                cursor: "grab",
              }}
            >
              WASD
            </div>
          )}

          {draft.backend === "TouchMapper" && draft.mouse_look && (
            <>
              <div
                onPointerDown={(e) => startDrag({ type: "look" }, e)}
                style={{
                  position: "absolute",
                  left: `${draft.mouse_look.anchor.x * 100}%`,
                  top: `${draft.mouse_look.anchor.y * 100}%`,
                  width: 48,
                  height: 48,
                  transform: "translate(-50%, -50%)",
                  borderRadius: "50%",
                  border: "2px dashed #f59e0b",
                  background: "rgba(245, 158, 11, 0.22)",
                  display: "flex",
                  alignItems: "center",
                  justifyContent: "center",
                  color: "#fff",
                  fontSize: 10,
                  fontWeight: 700,
                  cursor: "grab",
                }}
              >
                LOOK
              </div>
              {draft.mouse_look.fire_button && (
                <div
                  onPointerDown={(e) => startDrag({ type: "fire" }, e)}
                  style={{
                    position: "absolute",
                    left: `${draft.mouse_look.fire_button.x * 100}%`,
                    top: `${draft.mouse_look.fire_button.y * 100}%`,
                    width: 42,
                    height: 42,
                    transform: "translate(-50%, -50%)",
                    borderRadius: "50%",
                    border: "2px solid #ef4444",
                    background: "rgba(239, 68, 68, 0.30)",
                    display: "flex",
                    alignItems: "center",
                    justifyContent: "center",
                    color: "#fff",
                    fontSize: 10,
                    fontWeight: 700,
                    cursor: "grab",
                  }}
                >
                  LMB
                </div>
              )}
              {draft.mouse_look.aim_button && (
                <div
                  onPointerDown={(e) => startDrag({ type: "aim" }, e)}
                  style={{
                    position: "absolute",
                    left: `${draft.mouse_look.aim_button.x * 100}%`,
                    top: `${draft.mouse_look.aim_button.y * 100}%`,
                    width: 42,
                    height: 42,
                    transform: "translate(-50%, -50%)",
                    borderRadius: "50%",
                    border: "2px solid #a855f7",
                    background: "rgba(168, 85, 247, 0.30)",
                    display: "flex",
                    alignItems: "center",
                    justifyContent: "center",
                    color: "#fff",
                    fontSize: 10,
                    fontWeight: 700,
                    cursor: "grab",
                  }}
                >
                  RMB
                </div>
              )}
            </>
          )}

          {draft.backend === "TouchMapper" &&
            draft.tap_bindings.map((b, idx) => (
              <div
                key={`${b.key_name}-${idx}`}
                onPointerDown={(e) => startDrag({ type: "tap", index: idx }, e)}
                onDoubleClick={(e) => {
                  e.stopPropagation();
                  setRebindingIdx(idx);
                }}
                style={{
                  position: "absolute",
                  left: `${b.target.x * 100}%`,
                  top: `${b.target.y * 100}%`,
                  minWidth: 36,
                  height: 36,
                  padding: "0 6px",
                  transform: "translate(-50%, -50%)",
                  borderRadius: "50%",
                  border: "2px solid #22c55e",
                  background: "rgba(34, 197, 94, 0.30)",
                  display: "flex",
                  alignItems: "center",
                  justifyContent: "center",
                  color: "#fff",
                  fontSize: 10,
                  fontWeight: 700,
                  cursor: "grab",
                }}
                title="Drag to move • Double-click to rebind"
              >
                {shortKeyLabel(b.key_name)}
                <button
                  onPointerDown={(e) => e.stopPropagation()}
                  onClick={(e) => {
                    e.stopPropagation();
                    setDraft((prev) => ({
                      ...prev,
                      tap_bindings: prev.tap_bindings.filter((_, i) => i !== idx),
                    }));
                  }}
                  style={{
                    position: "absolute",
                    top: -6,
                    right: -6,
                    width: 16,
                    height: 16,
                    borderRadius: "50%",
                    border: "none",
                    background: "#0f172a",
                    color: "#f87171",
                    fontSize: 10,
                    lineHeight: 1,
                    cursor: "pointer",
                  }}
                >
                  ×
                </button>
              </div>
            ))}
        </div>

        {draft.backend === "TouchMapper" && (draft.wasd_pad || draft.mouse_look) && (
          <div style={{ display: "grid", gridTemplateColumns: "1fr 1fr 1fr", gap: 8 }}>
            {draft.wasd_pad && (
              <label className="meta">
                WASD Radius: {(draft.wasd_pad.radius * 100).toFixed(0)}%
                <input
                  type="range"
                  min={0.04}
                  max={0.18}
                  step={0.005}
                  value={draft.wasd_pad.radius}
                  onChange={(e) =>
                    setDraft((prev) =>
                      prev.wasd_pad
                        ? {
                            ...prev,
                            wasd_pad: { ...prev.wasd_pad, radius: Number(e.target.value) },
                          }
                        : prev,
                    )
                  }
                />
              </label>
            )}
            {draft.mouse_look && (
              <>
                <label className="meta">
                  Look X Sens: {(draft.mouse_look.sensitivity_x * 1000).toFixed(2)}
                  <input
                    type="range"
                    min={0.0005}
                    max={0.006}
                    step={0.0001}
                    value={draft.mouse_look.sensitivity_x}
                    onChange={(e) =>
                      setDraft((prev) =>
                        prev.mouse_look
                          ? {
                              ...prev,
                              mouse_look: {
                                ...prev.mouse_look,
                                sensitivity_x: Number(e.target.value),
                              },
                            }
                          : prev,
                      )
                    }
                  />
                </label>
                <label className="meta">
                  Look Y Sens: {(draft.mouse_look.sensitivity_y * 1000).toFixed(2)}
                  <input
                    type="range"
                    min={0.0005}
                    max={0.006}
                    step={0.0001}
                    value={draft.mouse_look.sensitivity_y}
                    onChange={(e) =>
                      setDraft((prev) =>
                        prev.mouse_look
                          ? {
                              ...prev,
                              mouse_look: {
                                ...prev.mouse_look,
                                sensitivity_y: Number(e.target.value),
                              },
                            }
                          : prev,
                      )
                    }
                  />
                </label>
              </>
            )}
          </div>
        )}

        <div className="row">
          <button
            className="btn"
            onClick={() =>
              onSave({
                ...draft,
                id: draft.name.trim().toLowerCase().replace(/[^a-z0-9]+/g, "-") || draft.id,
              })
            }
          >
            Save Profile
          </button>
          <button
            className="btn btn-secondary"
            onClick={() => {
              const dupName = `${draft.name} Copy`;
              onSave({
                ...draft,
                id: `${draft.id}-copy-${Date.now().toString(36)}`,
                name: dupName,
              });
            }}
          >
            Duplicate
          </button>
          {!["fps-touch", "moba-action", "uhid-kbm", "uhid-gamepad"].includes(draft.id) && (
            <button className="btn btn-secondary" onClick={() => onDelete(draft.id)}>
              Delete
            </button>
          )}
        </div>
      </div>
    </div>
  );
}
