# Gemini translation quality — experimental branch

Baseline: 1.0.82, asr-test/bluetooth-split-probe-20261210. No provider changes.
No live API results yet. Do not select a winning configuration before measuring.

## Offline checks
From repository root: python -m unittest discover -s tools -p test_gemini_live_ab.py
Android: ./gradlew testDebugUnitTest assembleDebug

## Installed app: digital replay and microphone

Run on an ADB-connected Android phone with the debug APK installed and the
app's existing Gemini connection configured. End the regular translation
session before starting a benchmark.

```text
python tools/pockethud_live_ab.py input.wav --adb /path/to/adb --id digital-a100-01 --out /private/results/digital-a100-01
python tools/pockethud_live_ab.py input.wav --adb /path/to/adb --id soundcore-stock-01 --out /private/results/soundcore-stock-01 --mode microphone --mic SOUNDCORE_SCO
```

WAV replay checks the file hash over ADB, then sends unaltered mono 16 kHz
PCM16 through the app archive, WebSocket queue, Gemini response handling,
subtitles and AudioTrack. The SHA-256 of replayed samples excludes the silence
tail and must match the host samples. A comparable replay also requires full
capture, archive and local WebSocket acceptance and zero internal PCM losses.
Use `--chunk-ms 20|40|60|100` for the
digital path. Use `--profile minimal` or `--profile custom --instruction FILE`
for a different setup instruction.

Microphone mode uses the app's normal AudioRecord and Windows' default
playback device. Select the PC speakers before testing and keep microphone
placement and volume fixed. The app allows three seconds of capture warm-up
before the host starts playback. Use `--effects stock|raw|ns|agc|aec` and
`--source stock|recognition|communication|microphone|camcorder|unprocessed`
for controlled repeats. Raw mode requests no extra app effects. Verify the
reported AudioRecord source and enabled effects because the device may apply
its own processing. Use `--screen-off` to exercise background capture and
playback after foreground-service startup.

The output includes app events, a per-run service log, sanitized metrics,
captured PCM and a 24 kHz server audio WAV. Decoder, route and AudioTrack
timing evidence use the device's
monotonic clock. For acoustic latency, align the captured source WAV to the
reference audio. The PC playback request and physical audio onset can differ.
Frames with a PCM peak of at least 256 count as signal for timing; this does not
establish that they contain speech. Socket acceptance records client queueing
and AudioTrack writes record Android delivery. Listen to the result to verify
audibility. Keep evidence outside Git.

## Live comparison (local, key required)
Install websockets >=14,<16. Set GEMINI_API_KEY via the local environment, not in source, shell arguments, CI logs or repository.
Convert a consented recording locally to mono PCM16 16000 Hz WAV (e.g. ffmpeg).
Run: python tools/gemini_live_ab.py recording.wav --out /path/outside/repository --repeats 3
Default: 3 prompts x 2 chunk sizes x 3 repeats. Start with one repeat if quota is limited. Each run opens a fresh session and uses the same PCM and silence tail.
Raw events may include conversation content and session metadata. Keep all results outside Git.
Compare metrics.json and translation.wav plus raw events.jsonl. first_audio_s is wall time from beginning of replay, NOT phrase-level lag or playback latency. observation_complete is NOT proof all translation was received.
Use gemini_ab_reference.tsv for recordings with known meaning. Include natural conversations, different speakers, noise and long utterances. For each phrase, score critical meaning preserved (yes/no), omissions, additions and audio delay from the start/end of the phrase. Transcription WER requires a human-verified reference and normalized finalized transcript; do not concatenate arbitrary interim hypotheses. Listen to Russian output to verify text/audio agreement.
For app comparison use a matching source PCM archive and the app session log. Compare offeredBytes against acceptedBytes, overflowBytes, clearedBytes, notSentBytes. Counters are service lifetime, may include multiple sessions, and snapshots may have in-flight chunks. Accepted means queued by the WebSocket client, not acknowledged by Google. At 16kHz mono PCM16, 32 bytes = 1 ms. Rejected chunks are counted separately.
Do not enable prompt/chunk/processing changes by default until the A/B comparison shows improvement. Keep Bluetooth/USB-C, D3200, background audio and watch support unchanged.
Next: compare direct replay vs actual device, inspect playback interruption and turn matching using real events, then implement the smallest measured improvements. No claims of improved translation quality until live tests.
