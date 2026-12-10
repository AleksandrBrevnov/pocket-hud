#!/usr/bin/env python3
"""Replay PCM16 WAV into Gemini Live with a host key or the key on a test phone."""

import argparse
import asyncio
import base64
import hashlib
import json
import os
from pathlib import Path
import subprocess
import time
from urllib.parse import quote
import uuid
import wave

MODEL = "models/gemini-4-live-translate"
CHUNKS_MS = (100, 20, 40, 60)
PROMPTS = {
    "baseline": "Translate conversational Italian and English into Russian, including when the speaker switches languages. Preserve complete requests, references to speaking pace, negation, names and numbers. For example, keep the full request to repeat something more slowly. When 'pronto' is a greeting or audio check, translate it as 'Алло?'. When it means readiness, such as 'è pronto', translate the meaning as 'готово' or 'готов' as appropriate.",
    "minimal": None,
    "accuracy": "Translate spoken Italian into natural Russian. Preserve the complete meaning of every utterance, including negations, numbers, names, intentions, and references to previous statements. Preserve colloquial expressions and idioms by translating their intended meaning rather than individual words. Do not summarize, omit information, add explanations, or invent missing content. Translate English into Russian if the speaker switches languages.",
    "italian": "Translate everyday spoken Italian into natural spoken Russian, including informal requests, idioms, greetings, hesitations and self-corrections. Keep the speaker's meaning, tense, negations, dates, prices and names. Distinguish statements of the current time from appointments and personal plans. Preserve corrections in order. When English appears, translate it into Russian too. Output only the translation.",
}
PCM_BYTES_PER_SECOND = 32000
PACKAGE = "com.aleksandr.pockethud"
INSTRUMENTATION = PACKAGE + ".test/" + PACKAGE + ".qa.GeminiWavReplay"
DEVICE_SETUP_FAILURES = {
    "target_api_key_missing", "websocket_http_401", "websocket_http_403", "websocket_http_429",
    "server_error_401", "server_error_403", "server_error_429", "IllegalArgumentException",
}


def setup(profile):
    config = {
        "model": MODEL,
        "generationConfig": {
            "responseModalities": ["AUDIO"],
            "translationConfig": {"targetLanguageCode": "ru", "echoTargetLanguage": False},
        },
        "inputAudioTranscription": {},
        "outputAudioTranscription": {},
    }
    if PROMPTS[profile]:
        config["systemInstruction"] = {"parts": [{"text": PROMPTS[profile]}]}
    return {"setup": config}


def trials(profiles, milliseconds, repeats, screening=False):
    cases = [(p, ms) for p in profiles for ms in milliseconds if not screening or p == "baseline" or ms == 100]
    for index in range(repeats):
        shift = index % len(cases)
        for profile, chunk_ms in cases[shift:] + cases[:shift]:
            yield index + 1, profile, chunk_ms


def read_pcm(path):
    with wave.open(str(path), "rb") as wav:
        if (wav.getnchannels(), wav.getsampwidth(), wav.getframerate(), wav.getcomptype()) != (
            1, 2, 16000, "NONE",
        ):
            raise ValueError("Expected uncompressed mono PCM16 WAV at 16000 Hz")
        pcm = wav.readframes(wav.getnframes())
        if len(pcm) != 2 * wav.getnframes():
            raise ValueError("Truncated PCM data")
        return pcm


def payload(chunk):
    return {"realtimeInput": {"audio": {
        "mimeType": "audio/pcm;rate=16000",
        "data": base64.b64encode(chunk).decode("ascii"),
    }}}


def pcm16_parts(content):
    for part in (content.get("modelTurn") or {}).get("parts", []):
        inline = part.get("inlineData") or {}
        mime, *parameters = (p.strip() for p in inline.get("mimeType", "").split(";"))
        if mime != "audio/pcm" or not inline.get("data"):
            continue
        rates = [value for part in parameters for name, _, value in [part.partition("=")] if name == "rate"]
        if rates and rates != ["24000"]:
            raise ValueError("Unexpected output sample rate")
        data = base64.b64decode(inline["data"], validate=True)
        if len(data) % 2:
            raise ValueError("Odd PCM byte count")
        yield data


def summarize_events(records, translation_wav):
    stats = dict.fromkeys(("first_audio_s", "last_audio_s"))
    stats.update(dict.fromkeys((
        "output_bytes", "audio_chunks", "input_transcription_events", "output_transcription_events",
        "interruption_events", "turn_complete_events", "go_away_events", "session_resumption_events",
    ), 0))
    with wave.open(str(translation_wav), "wb") as audio:
        audio.setparams((1, 2, 24000, 0, "NONE", "not compressed"))
        for record in records:
            event = record["event"]
            content = event.get("serverContent") or event
            stats["interruption_events"] += content.get("interrupted") is True
            stats["turn_complete_events"] += content.get("turnComplete") is True
            stats["input_transcription_events"] += any(
                content.get(field) for field in ("inputTranscription", "inputAudioTranscription", "interimInputTranscription")
            )
            stats["output_transcription_events"] += bool(content.get("outputTranscription"))
            stats["go_away_events"] += "goAway" in event
            stats["session_resumption_events"] += "sessionResumptionUpdate" in event
            for data in pcm16_parts(content):
                audio.writeframesraw(data)
                stats["output_bytes"] += len(data)
                stats["audio_chunks"] += 1
                if stats["first_audio_s"] is None:
                    stats["first_audio_s"] = record["t_s"]
                stats["last_audio_s"] = record["t_s"]
    return stats


async def run_host(pcm, profile, chunk_ms, output, key, tail_ms, stats):
    from websockets.asyncio.client import connect

    url = ("wss://generativelanguage.googleapis.com/ws/"
           "google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key="
           + quote(key, safe=""))
    async with connect(url, open_timeout=20, max_size=16 * 1024 * 1024) as ws:
        await ws.send(json.dumps(setup(profile)))
        event = json.loads(await asyncio.wait_for(ws.recv(), 20))
        if "setupComplete" not in event:
            raise RuntimeError("Setup was not confirmed")
        stats["setup_complete"] = True
        start = time.monotonic()
        with (output / "events.jsonl").open("w", encoding="utf-8") as events:
            async def receive():
                async for raw in ws:
                    event = json.loads(raw)
                    if "error" in event:
                        raise RuntimeError("Server returned an error")
                    if "sessionResumptionUpdate" in event:
                        event["sessionResumptionUpdate"].pop("newHandle", None)
                    item = json.dumps({"t_s": time.monotonic() - start, "event": event}, ensure_ascii=False)
                    events.write(item.replace(key, "[REDACTED]") + "\n")

            task = asyncio.create_task(receive())
            try:
                step = 32 * chunk_ms
                source = pcm + bytes(tail_ms * 32)
                for offset in range(0, len(source), step):
                    chunk = source[offset:offset + step]
                    due = start + (offset + len(chunk)) / PCM_BYTES_PER_SECOND
                    await asyncio.sleep(max(0, due - time.monotonic()))
                    if task.done():
                        await task
                        raise RuntimeError("Socket closed during replay")
                    stats["max_send_lateness_ms"] = max(
                        stats["max_send_lateness_ms"], (time.monotonic() - due) * 1000,
                    )
                    await ws.send(json.dumps(payload(chunk)))
                    stats["sent_bytes"] += max(0, min(len(chunk), len(pcm) - offset))
                    stats["chunks_enqueued"] += 1
                await asyncio.sleep(1)
                if task.done():
                    await task
                    raise RuntimeError("Socket closed before observation completed")
                stats["status"] = "observation_complete"
            finally:
                task.cancel()
                await asyncio.gather(task, return_exceptions=True)


class DeviceReplay:
    """Stage input and read results from a disposable folder inside the target sandbox."""

    def __init__(self, adb, serial, pcm):
        self.adb = [str(adb)] + (["-s", serial] if serial else [])
        self.pcm = pcm
        self.job = "gemini_ab_" + uuid.uuid4().hex
        self.folder = f"files/{self.job}"

    def command(self, *args, data=None, timeout=30):
        result = subprocess.run(
            [*self.adb, *args], input=data, capture_output=True, timeout=timeout, check=False,
        )
        if result.returncode:
            raise RuntimeError("ADB operation failed: " + args[0])
        return result.stdout

    def write(self, name, data):
        self.command(
            "shell", "-T", "-e", "none", f"run-as {PACKAGE} sh -c 'cat > {self.folder}/{name}'",
            data=data,
        )

    def __enter__(self):
        self.command("shell", "run-as", PACKAGE, "mkdir", "-p", self.folder)
        try:
            # Windows adb shell may interpret Ctrl+Z (0x1a) in PCM as EOF.
            self.command(
                "shell", "-T", "-e", "none",
                f"run-as {PACKAGE} sh -c 'base64 -d > {self.folder}/input.pcm'",
                data=base64.b64encode(self.pcm),
            )
        except Exception:
            self.__exit__(None, None, None)
            raise
        return self

    def __exit__(self, exc_type, exc, traceback):
        self.command("shell", "run-as", PACKAGE, "rm", "-r", self.folder)

    def run(self, profile, chunk_ms, output, tail_ms, stats):
        config = json.dumps({
            "envelope": setup(profile), "chunk_ms": chunk_ms, "tail_ms": tail_ms,
            "input_sha256": stats["input_sha256"],
        })
        self.write("request.json", config.encode("utf-8"))
        result = self.command(
            "shell", "am", "instrument", "-w", "-r", "-e", "job", self.job, INSTRUMENTATION,
            timeout=len(self.pcm) // PCM_BYTES_PER_SECOND + tail_ms // 1000 + 60,
        )
        if b"INSTRUMENTATION_RESULT: status=" not in result.split(b"INSTRUMENTATION_CODE:", 1)[0]:
            raise RuntimeError("Instrumentation did not return a replay result")
        for name in ("events.jsonl", "device.json"):
            destination = output / name
            destination.write_bytes(self.command("exec-out", "run-as", PACKAGE, "cat", f"{self.folder}/{name}"))
        device_stats = json.loads((output / "device.json").read_text(encoding="utf-8"))
        reported_digest = device_stats.get("input_sha256")
        if reported_digest is None and device_stats.get("status") == "incomplete":
            stats["failure"] = device_stats.get("failure", "missing_input_digest")
            return
        if reported_digest != stats["input_sha256"]:
            raise RuntimeError("Device input digest does not match")
        stats.update(device_stats)


async def run_matrix(args, pcm, key=None, device=None):
    failed = False
    for repeat, profile, chunk_ms in trials(args.profiles, args.chunks, args.repeats, args.screening):
        folder = args.out / f"{repeat:02d}-{profile}-{chunk_ms}ms"
        folder.mkdir(parents=True, exist_ok=False)
        stats = {
            "model": MODEL, "profile": profile, "chunk_ms": chunk_ms,
            "input_sha256": hashlib.sha256(pcm).hexdigest(),
            "input_bytes": len(pcm), "sent_bytes": 0, "chunks_enqueued": 0,
            "max_send_lateness_ms": 0.0,
            "setup_complete": False, "status": "incomplete", "tail_seconds": args.tail,
            "transport": "android_direct" if device else "host_direct",
        }
        transport_failed = False
        try:
            tail_ms = round(args.tail * 1000)
            if device:
                device.run(profile, chunk_ms, folder, tail_ms, stats)
            else:
                await run_host(pcm, profile, chunk_ms, folder, key, tail_ms, stats)
        except Exception as exc:
            # Exception messages may contain authenticated request URLs.
            stats["failure"] = type(exc).__name__
            transport_failed = True
        try:
            event_file = folder / "events.jsonl"
            if event_file.is_file():
                with event_file.open(encoding="utf-8") as events:
                    stats.update(summarize_events(map(json.loads, events), folder / "translation.wav"))
                if stats["status"] == "observation_complete" and not stats["output_bytes"]:
                    stats["status"] = "no_output"
        except (ValueError, KeyError) as exc:
            stats["failure"] = type(exc).__name__
            stats["status"] = "incomplete"
        (folder / "metrics.json").write_text(json.dumps(stats, indent=2), encoding="utf-8")
        print(json.dumps(stats, ensure_ascii=False), flush=True)
        failed |= stats["status"] == "incomplete"
        if transport_failed or stats.get("failure") in DEVICE_SETUP_FAILURES:
            return 1
    return int(failed)


async def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("wav", type=Path)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--profiles", nargs="+", choices=PROMPTS, default=list(PROMPTS))
    parser.add_argument("--chunks", nargs="+", type=int, choices=CHUNKS_MS, default=list(CHUNKS_MS))
    parser.add_argument("--tail", type=float, default=8)
    parser.add_argument("--repeats", type=int, default=1)
    parser.add_argument("--screening", action="store_true", help="Vary one factor at a time from baseline/100 ms")
    parser.add_argument("--adb", type=Path, help="Use the installed GeminiWavReplay test APK with the saved app key")
    parser.add_argument("--serial", help="ADB device serial (only with --adb)")
    args = parser.parse_args()
    if args.repeats < 1 or not 0 <= args.tail <= 60:
        parser.error("repeats must be positive and tail must be 0–60 seconds")
    if len(set(args.profiles)) != len(args.profiles) or len(set(args.chunks)) != len(args.chunks):
        parser.error("profile and chunk options must not be repeated")
    if args.screening and ("baseline" not in args.profiles or 100 not in args.chunks):
        parser.error("--screening requires baseline and 100 ms")
    key = None if args.adb else os.environ.get("GEMINI_API_KEY")
    if not args.adb and not key:
        parser.error("Set GEMINI_API_KEY locally or use --adb; never commit the key")
    pcm = read_pcm(args.wav)
    if not pcm:
        parser.error("Empty WAV")
    if args.adb:
        with DeviceReplay(args.adb, args.serial, pcm) as device:
            return await run_matrix(args, pcm, device=device)
    return await run_matrix(args, pcm, key=key)


if __name__ == "__main__":
    raise SystemExit(asyncio.run(main()))
