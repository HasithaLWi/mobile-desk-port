#!/usr/bin/env python3
"""Cross-language Phase 1 & 2 E2E runner: Rust bridge-daemon <-> Kotlin :core-protocol harness."""

from __future__ import annotations

import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent


def find_daemon_binary() -> Path:
    exe = "bridge-daemon.exe" if os.name == "nt" else "bridge-daemon"
    for profile in ("debug", "release"):
        candidate = ROOT / "target" / profile / exe
        if candidate.is_file():
            return candidate
    raise FileNotFoundError(f"Could not find {exe} under target/debug or target/release")


def main() -> int:
    daemon_bin = find_daemon_binary()
    token = "739154"
    receive_dir = Path(tempfile.mkdtemp(prefix="deskbridge-e2e-"))
    print(f"Starting Rust daemon: {daemon_bin} (receive_dir={receive_dir})")

    daemon = subprocess.Popen(
        [
            str(daemon_bin),
            "--host",
            "127.0.0.1",
            "--control-port",
            "0",
            "--udp-port",
            "0",
            "--token",
            token,
            "--receive-dir",
            str(receive_dir),
            "--print-ready",
        ],
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
    )

    try:
        assert daemon.stdout is not None
        ready_line = daemon.stdout.readline().strip()
        if not ready_line.startswith("READY "):
            stderr = daemon.stderr.read() if daemon.stderr else ""
            raise RuntimeError(f"Expected READY line, got {ready_line!r}; stderr={stderr!r}")

        ready = json.loads(ready_line.removeprefix("READY "))
        control_port = ready["control_port"]
        udp_port = ready["udp_port"]
        print(f"Daemon ready on TCP {control_port} / UDP {udp_port}")

        gradlew = ROOT / "android" / ("gradlew.bat" if os.name == "nt" else "gradlew")
        args_str = (
            f"--host 127.0.0.1 --control-port {control_port} "
            f"--udp-port {udp_port} --token {token}"
        )
        try:
            harness = subprocess.run(
                [
                    str(gradlew),
                    "-p",
                    str(ROOT / "android"),
                    ":core-protocol:runHarness",
                    f"--args={args_str}",
                    "--no-daemon",
                    "--console=plain",
                ],
                capture_output=True,
                text=True,
                timeout=300,
            )
        except subprocess.TimeoutExpired as exc:
            if exc.stdout:
                print("--- Kotlin harness stdout (partial) ---\n", exc.stdout, file=sys.stderr)
            if exc.stderr:
                print("--- Kotlin harness stderr (partial) ---\n", exc.stderr, file=sys.stderr)
            raise
        print("--- Kotlin harness stdout ---")
        print(harness.stdout)
        if harness.returncode != 0:
            print("--- Kotlin harness stderr ---", file=sys.stderr)
            print(harness.stderr, file=sys.stderr)
            return harness.returncode

        sas_match = re.search(r"PAIRED host=.+ sas=(\d{6})", harness.stdout)
        if not sas_match:
            raise RuntimeError("Kotlin harness did not emit PAIRED SAS code")
        kotlin_sas = sas_match.group(1)

        if "FILE_OK bytes=1048576 verified=true" not in harness.stdout:
            raise RuntimeError("Kotlin harness did not confirm 1 MiB file verification")

        daemon_out, daemon_err = daemon.communicate(timeout=15)
        if daemon.returncode != 0:
            raise RuntimeError(f"Daemon exited {daemon.returncode}: {daemon_err}")

        summary_line = next(
            (line for line in daemon_out.splitlines() if line.startswith("SUMMARY ")),
            None,
        )
        if not summary_line:
            raise RuntimeError(f"Missing SUMMARY line in daemon output: {daemon_out!r}")
        summary = json.loads(summary_line.removeprefix("SUMMARY "))
        print("--- Rust daemon summary ---")
        print(json.dumps(summary, indent=2))

        saved_file = receive_dir / "synthetic-1mb.bin"
        if not saved_file.is_file():
            raise AssertionError(f"Expected sanitized file at {saved_file}")
        if saved_file.stat().st_size != 1048576:
            raise AssertionError(f"Unexpected saved file size: {saved_file.stat().st_size}")
        _ = hashlib.sha256(saved_file.read_bytes()).hexdigest()

        notifications = summary.get("notifications") or []
        checks = {
            "sas_code": (summary.get("sas_code"), kotlin_sas),
            "pings_answered": (summary.get("pings_answered"), 1),
            "clipboard_events_received": (summary.get("clipboard_events_received"), 1),
            "last_clipboard_preview": (
                summary.get("last_clipboard_preview"),
                "hello-from-kotlin-harness",
            ),
            "notifications_len": (len(notifications), 1),
            "notification_id": (
                notifications[0].get("notification_id") if notifications else None,
                "notif-1",
            ),
            "udp_packets_received": (summary.get("udp_packets_received"), 10),
            "udp_packets_rejected": (summary.get("udp_packets_rejected"), 1),
            "video_frames_received": (summary.get("video_frames_received"), 3),
            "audio_frames_received": (summary.get("audio_frames_received"), 4),
            "files_verified": (summary.get("files_verified"), 1),
            "file_bytes_received": (summary.get("file_bytes_received"), 1048576),
            "last_saved_file_name": (
                Path(summary["last_saved_file"]).name if summary.get("last_saved_file") else None,
                "synthetic-1mb.bin",
            ),
        }
        failures = [
            f"{name}: expected {expected!r}, got {actual!r}"
            for name, (actual, expected) in checks.items()
            if actual != expected
        ]
        if failures:
            raise AssertionError("Cross-language E2E assertions failed:\n" + "\n".join(failures))

        print("CROSS_LANG_E2E_PASSED: Rust <-> Kotlin Phase 1 & 2 verified end-to-end.")
        return 0
    finally:
        if daemon.poll() is None:
            daemon.kill()
            daemon.wait(timeout=5)
        shutil.rmtree(receive_dir, ignore_errors=True)


if __name__ == "__main__":
    raise SystemExit(main())
