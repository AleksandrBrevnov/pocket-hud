#!/usr/bin/env python3
"""Replay 16 kHz mono PCM WAV into Gemini Live; results stay local.
Install: python -m pip install 'websockets>=14,<16'
Run: GEMINI_API_KEY=... python tools/gemini_live_ab.py input.wav --out results
"""
import argparse
import asyncio
import base64
import hashlib
import json
import os
from pathlib import Path
import time
import wave

MODEL = "models/gemini-4-live-translate"
PROMPTS = {
    "baseline": "Translate conversational Italian and English into Russian, including when the speaker switches languages. Preserve complete requests, references to speaking pace, negation, names and numbers. For example, keep the full request to repeat something more slowly. When 'pronto' is a greeting or audio check, translate it as 'Алло?'. When it means readiness, such as 'è pronto', translate the meaning as 'готово' or 'готов' as appropriate.",
    "minimal": None,
    "italian": "Translate spoken Italian into natural Russian. Preserve every meaning, negation, number, name, request and idiom. Do not summarize, omit, explain or invent content. Translate English into Russian if the speaker switches languages.",
}
def setup(profile):
    config = {"model": MODEL, "generationConfig": {"responseModalities": ["AUDIO"], "translationConfig": {"targetLanguageCode": "ru", "echoTargetLanguage": False}}, "inputAudioTranscription": {}, "outputAudioTranscription": {}}
    if PROMPTS[profile]:
        config["systemInstruction"] = {"parts": [{"text": PROMPTS[profile]}]}
    return {"setup": config}

def read_pcm(path):
    with wave.open(str(path), "rb") as wav:
        if (wav.getnchannels(), wav.getsampwidth(), wav.getframerate(), wav.getcomptype()) != (1, 2, 16000, "NONE"):
            raise ValueError("Expected uncompressed mono PCM16 WAV at 16000 Hz")
        return wav.readframes(wav.getnframes())

def payload(chunk):
    return {"realtimeInput": {"audio": {"mimeType": "audio/pcm;rate=16000", "data": base64.b64encode(chunk).decode("ascii")}}}

async def run(pcm, profile, chunk_ms, output, key, tail):
    from websockets.asyncio.client import connect
    from urllib.parse import quote
    url = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=" + quote(key, safe="")
    output.mkdir(parents=True, exist_ok=False)
    stats = {"model": MODEL, "profile": profile, "chunk_ms": chunk_ms, "input_sha256": hashlib.sha256(pcm).hexdigest(), "input_bytes": len(pcm), "sent_bytes": 0, "output_bytes": 0, "first_audio_s": None, "last_audio_s": None, "status": "incomplete", "tail_seconds": tail}
    start = None
    try:
        async with connect(url, open_timeout=20, max_size=16*1024*1024) as ws:
            await ws.send(json.dumps(setup(profile)))
            event = json.loads(await asyncio.wait_for(ws.recv(), 20))
            if "setupComplete" not in event:
                raise RuntimeError("Setup was not confirmed")
            start = time.monotonic()
            with (output / "events.jsonl").open("w", encoding="utf-8") as events, wave.open(str(output / "translation.wav"), "wb") as audio:
                audio.setparams((1, 2, 24000, 0, "NONE", "not compressed"))
                async def receive():
                    async for raw in ws:
                        t = time.monotonic() - start
                        msg = json.loads(raw)
                        events.write(json.dumps({"t_s": t, "event": msg}, ensure_ascii=False) + "\n")
                        events.flush()
                        if "error" in msg:
                            raise RuntimeError("Server returned an error; see events.jsonl")
                        sc = msg.get("serverContent") or msg
                        for part in (sc.get("modelTurn") or {}).get("parts", []):
                            inline = part.get("inlineData") or {}
                            if inline.get("data") and inline.get("mimeType", "").startswith("audio/pcm"):
                                data = base64.b64decode(inline["data"], validate=True)
                                if len(data) % 2:
                                    raise ValueError("Odd PCM byte count")
                                mime = inline["mimeType"]
                                if "rate=" in mime and "rate=24000" not in mime:
                                    raise ValueError("Unexpected output sample rate")
                                audio.writeframesraw(data)
                                stats["output_bytes"] += len(data)
                                if stats["first_audio_s"] is None:
                                    stats["first_audio_s"] = t
                                stats["last_audio_s"] = t
                task = asyncio.create_task(receive())
                try:
                    step = 32 * chunk_ms
                    for offset in range(0, len(pcm), step):
                        await asyncio.sleep(max(0, start + offset/32000 - time.monotonic()))
                        if task.done():
                            await task
                            raise RuntimeError("Socket closed during replay")
                        chunk = pcm[offset:offset+step]
                        await ws.send(json.dumps(payload(chunk)))
                        stats["sent_bytes"] += len(chunk)
                    await asyncio.sleep(max(0, start + len(pcm)/32000 - time.monotonic()))
                    # Same silence tail for every profile, without inventing API control events.
                    for offset in range(0, int(tail*32000), step):
                        if task.done():
                            await task
                            raise RuntimeError("Socket closed during tail")
                        await asyncio.sleep(max(0, start + (len(pcm)+offset)/32000 - time.monotonic()))
                        await ws.send(json.dumps(payload(bytes(min(step, int(tail*32000)-offset)))))
                    await asyncio.sleep(1)
                    if task.done():
                        await task
                        raise RuntimeError("Socket closed before observation completed")
                    stats["status"] = "observation_complete" if stats["output_bytes"] else "no_output"
                finally:
                    task.cancel()
                    await asyncio.gather(task, return_exceptions=True)
    finally:
        (output / "metrics.json").write_text(json.dumps(stats, indent=2), encoding="utf-8")
    return stats

async def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("wav", type=Path)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--profiles", nargs="+", choices=PROMPTS, default=["baseline", "minimal", "italian"])
    parser.add_argument("--chunks", nargs="+", type=int, choices=[20, 40, 60, 100], default=[100, 40])
    parser.add_argument("--tail", type=float, default=8)
    parser.add_argument("--repeats", type=int, default=1)
    args = parser.parse_args()
    if args.repeats < 1 or args.tail < 0:
        parser.error("repeats must be positive and tail nonnegative")
    key = os.environ.get("GEMINI_API_KEY")
    if not key:
        parser.error("Set GEMINI_API_KEY locally; never commit it")
    pcm = read_pcm(args.wav)
    if not pcm:
        parser.error("Empty WAV")
    for repeat in range(1, args.repeats+1):
        for profile in args.profiles:
            for ms in args.chunks:
                folder = args.out / f"{repeat:02d}-{profile}-{ms}ms"
                try:
                    stats = await run(pcm, profile, ms, folder, key, args.tail)
                    print(json.dumps(stats, ensure_ascii=False))
                except Exception as exc:
                    # Do not log exceptions that may include a URL containing the key.
                    print(f"{folder.name}: FAILED ({type(exc).__name__})")
                    raise SystemExit(1) from None

if __name__ == "__main__":
    asyncio.run(main())
