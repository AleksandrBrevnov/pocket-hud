# Gemini translation quality — experimental branch

Baseline: 1.0.82, asr-test/bluetooth-split-probe-20261210. No provider changes.
No live API results yet. Do not select a winning configuration before measuring.

## Offline checks
From repository root: python -m unittest discover -s tools -p test_gemini_live_ab.py
Android: ./gradlew testDebugUnitTest assembleDebug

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
