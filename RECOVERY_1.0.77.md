# 1.0.77 recovered beta

Source base: 1c42324a1d1e7728c781f3917d25233dc83165d6 (HFP experiment based on 1.0.72).
Reconstructed from the observed 1.0.76 APK DEX behavior: output-device callback, continuous-write playback watchdog, asynchronous text summary, merged WAV export. Existing ZIP, BLE, capture PCM health, and HFP recovery are retained.
Not a byte-identical recovery: local Codex source, tests, complete UI changes, recording filename conventions/cache fingerprint, PcmArchive long-size/rotation changes, and other DEX differences were unavailable and are not claimed restored. Preserve the local 1.0.76 sources for a proper merge.
No direct MODE_NORMAL Soundcore capture: logs showed zero signal; keep HFP. Actual simultaneous SCO/A2DP availability depends on the phone and needs device verification.
