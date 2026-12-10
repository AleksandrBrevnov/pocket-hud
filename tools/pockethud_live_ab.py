#!/usr/bin/env python3
"""Replay a WAV through the installed debug APK or through the Windows speakers."""

import argparse
import base64
import hashlib
import json
from pathlib import Path
import queue
import re
import subprocess
import tarfile
import threading
import time
import wave

from gemini_live_ab import read_pcm

PACKAGE = "com.aleksandr.pockethud"
BENCH_DIR = "files/live-bench"
RUN_ID = re.compile(r"[A-Za-z0-9][A-Za-z0-9_-]{0,63}")


def adb(adb_cmd, *args, **kwargs):
    return subprocess.run([*adb_cmd, *args], check=True, timeout=60, **kwargs)


def copy_to_app(adb_cmd, path, source):
    # Windows adb shell stdin may treat 0x1A as EOF. Decode within app-private storage.
    adb(
        adb_cmd, "shell", "-T", "-e", "none",
        f"run-as {PACKAGE} sh -c 'mkdir -p {BENCH_DIR} && base64 -d > {BENCH_DIR}/{path}'",
        input=base64.b64encode(source), stdout=subprocess.DEVNULL,
    )
    device_hash = adb(
        adb_cmd, "shell", "run-as", PACKAGE, "sha256sum", f"{BENCH_DIR}/{path}",
        capture_output=True, text=True,
    ).stdout.split(maxsplit=1)
    if not device_hash or device_hash[0] != hashlib.sha256(source).hexdigest():
        raise RuntimeError(f"ADB upload checksum failed for {path}")


def read_markers(logcat, target, out):
    for line in logcat.stdout:
        if target.search(line):
            out.put(line.rstrip())
    out.put(None)


def export_results(adb_cmd, run_id, out):
    archive = out / "device-results.tar"
    with archive.open("wb") as stream:
        adb(adb_cmd, "exec-out", "run-as", PACKAGE, "tar", "-cf", "-", f"{BENCH_DIR}/{run_id}", stdout=stream)
    with tarfile.open(archive, "r") as saved:
        saved.extractall(out, filter="data")
    return out / BENCH_DIR / run_id


def replay_comparison(metrics, events, host_pcm_sha256):
    replay_hash = next((event["pcm_sha256"] for event in events if event["event"] == "input_replay_end"), None)
    same_pcm = replay_hash == host_pcm_sha256
    expected = metrics["source_bytes"] + 32 * metrics["tail_ms"]
    balance_ok = all(metrics[key] == expected for key in ("captured_bytes", "offered_bytes", "ws_accepted_bytes"))
    balance_ok = balance_ok and all(
        metrics[key] == 0 for key in ("overflow_bytes", "cleared_bytes", "not_sent_bytes", "rejected_chunks", "queued_chunks")
    )
    archives = [event for event in events if event["event"] == "capture_archive"]
    archive_ok = len(archives) == 1 and all(
        archive["finalized"] and archive["bytes"] == expected and not archive["error"] for archive in archives
    )
    return {
        "device_input_matches_host_pcm": same_pcm,
        "pcm_expected_with_tail_bytes": expected,
        "pcm_balance_ok": balance_ok,
        "capture_archive_ok": archive_ok,
        "input_replay_comparable": same_pcm and balance_ok and archive_ok,
    }


def run(args, pcm):
    adb_cmd = [args.adb]
    if args.serial:
        adb_cmd += ["-s", args.serial]
    device = adb(adb_cmd, "get-state", capture_output=True, text=True).stdout.strip()
    if device != "device":
        raise RuntimeError(f"ADB device state is {device!r}")
    if args.mode == "wav":
        copy_to_app(adb_cmd, "input.wav", args.wav.read_bytes())
    if args.instruction:
        copy_to_app(adb_cmd, "instruction.txt", args.instruction.read_bytes())
    cmd = [
        "shell", "am", "start", "-W", "-n", f"{PACKAGE}/.LiveAudioBenchmarkActivity",
        "--es", "id", args.id, "--es", "mode", args.mode, "--es", "mic", args.mic,
        "--es", "effects", args.effects, "--es", "source", args.source, "--es", "profile", args.profile,
        "--ei", "chunk_ms", str(args.chunk_ms), "--ei", "tail_ms", str(args.tail_ms),
        "--ei", "playback_ms", str((len(pcm) + 31) // 32),
    ]
    logcat = subprocess.Popen(
        [*adb_cmd, "logcat", "-T", "1", "-v", "epoch", "PocketLiveBenchmark:I", "*:S"],
        stdout=subprocess.PIPE, text=True, encoding="utf-8", errors="replace",
    )
    markers = queue.Queue()
    key = re.compile(rf"\bid={re.escape(args.id)}(?:\s|$)")
    thread = threading.Thread(target=read_markers, args=(logcat, key, markers), daemon=True)
    thread.start()
    playback = {}
    done = False
    screen_off = False
    deadline = time.monotonic() + 60 + (len(pcm) / 32000) + (args.tail_ms / 1000)
    try:
        launch = adb(adb_cmd, *cmd, capture_output=True, text=True)
        (args.out / "launch.txt").write_text(launch.stdout + launch.stderr, encoding="utf-8")
        for line in (launch.stdout + launch.stderr).splitlines():
            if line.startswith(("Error", "Exception", "Security exception")):
                raise RuntimeError(line)
        with (args.out / "device-markers.log").open("w", encoding="utf-8") as marker_log:
            while time.monotonic() < deadline:
                try:
                    line = markers.get(timeout=max(0.0, deadline - time.monotonic()))
                except queue.Empty:
                    break
                if line is None:
                    raise RuntimeError("ADB logcat closed before the benchmark finished")
                marker_log.write(line + "\n")
                marker_log.flush()
                if "LIVE_BENCH_REJECTED" in line or "LIVE_BENCH_WRITE_FAILED" in line:
                    raise RuntimeError(line)
                if args.screen_off and not screen_off and "LIVE_BENCH_READY" in line:
                    adb(adb_cmd, "shell", "input", "keyevent", "KEYCODE_SLEEP")
                    screen_off = True
                    playback["screen_off_requested_unix_ns"] = time.time_ns()
                if "LIVE_BENCH_INPUT_BEGIN" in line and args.mode == "microphone":
                    import winsound
                    playback["host_play_requested_unix_ns"] = time.time_ns()
                    flags = winsound.SND_FILENAME | winsound.SND_NODEFAULT
                    winsound.PlaySound(str(args.wav.resolve()), flags)
                    playback["host_play_returned_unix_ns"] = time.time_ns()
                if "LIVE_BENCH_DONE" in line:
                    done = True
                    break
        if not done:
            raise RuntimeError("Benchmark timed out waiting for LIVE_BENCH_DONE")
    finally:
        logcat.terminate()
        logcat.wait(timeout=10)
        thread.join(timeout=2)
        if screen_off:
            adb(adb_cmd, "shell", "input", "keyevent", "KEYCODE_WAKEUP")
        if not done:
            subprocess.run(
                [*adb_cmd, "shell", "am", "start", "-n", f"{PACKAGE}/.LiveAudioBenchmarkActivity",
                 "--es", "id", args.id, "--es", "mode", "stop"],
                timeout=15, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, check=False,
            )
    result = export_results(adb_cmd, args.id, args.out)
    metrics = json.loads((result / "metrics.json").read_text(encoding="utf-8"))
    pcm_sha256 = hashlib.sha256(pcm).hexdigest()
    if args.mode == "wav":
        with (result / "events.jsonl").open(encoding="utf-8") as stream:
            events = [json.loads(row) for row in stream]
        playback.update(replay_comparison(metrics, events, pcm_sha256))
    playback["host_input_pcm_sha256"] = pcm_sha256
    (args.out / "host-metrics.json").write_text(json.dumps(playback, indent=2), encoding="utf-8")
    print(json.dumps({key: value for key, value in metrics.items() if key != "dialogue_turns"}, ensure_ascii=False))
    print(f"Evidence: {result}")
    observation_ok = metrics["status"] in {"observation_elapsed", "input_replay_complete"} and not metrics["evidence_failed"]
    if args.mode == "wav":
        observation_ok = observation_ok and playback["input_replay_comparable"]
    else:
        observation_ok = observation_ok and "host_play_requested_unix_ns" in playback
    return 0 if observation_ok else 1


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("wav", type=Path)
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--serial")
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--id", required=True, help="Unique, single-use device result name")
    parser.add_argument("--mode", choices=["wav", "microphone"], default="wav")
    parser.add_argument("--mic", choices=["SMARTPHONE", "BLUETOOTH", "SOUNDCORE_SCO", "USB_C"], default="SOUNDCORE_SCO")
    parser.add_argument("--effects", choices=["stock", "raw", "ns", "agc", "aec"], default="stock")
    parser.add_argument("--source", choices=["stock", "recognition", "communication", "microphone", "camcorder", "unprocessed"], default="stock")
    parser.add_argument("--profile", choices=["baseline", "short", "minimal", "custom"], default="baseline")
    parser.add_argument("--instruction", type=Path)
    parser.add_argument("--chunk-ms", choices=[20, 40, 60, 100], type=int, default=100)
    parser.add_argument("--tail-ms", type=int, default=8000)
    parser.add_argument("--screen-off", action="store_true", help="Sleep the display after FGS startup and wake it after the run")
    args = parser.parse_args()
    if not RUN_ID.fullmatch(args.id):
        parser.error("Use a unique ID containing up to 64 ASCII letters, digits, underscores or hyphens")
    if not 0 <= args.tail_ms <= 30_000:
        parser.error("--tail-ms must be between 0 and 30000")
    if (args.profile == "custom") != bool(args.instruction):
        parser.error("Provide --instruction exactly when --profile is custom")
    if args.mode == "microphone":
        try:
            import winsound  # noqa: F401
        except ImportError:
            parser.error("Acoustic playback requires Windows")
    try:
        pcm = read_pcm(args.wav)
        if not pcm:
            raise ValueError("The reference WAV is empty")
        args.out.mkdir(parents=True, exist_ok=False)
        return run(args, pcm)
    except (OSError, RuntimeError, subprocess.SubprocessError, ValueError, tarfile.TarError, wave.Error) as error:
        parser.exit(1, f"Benchmark failed: {error}\n")


if __name__ == "__main__":
    raise SystemExit(main())
