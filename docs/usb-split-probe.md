# 1.0.83 USB split diagnostic — Motorola / D3200

This branch is derived from the Bluetooth split probe, not main. It adds a standard USB output candidate to the original AudioTrack test and a separate local direct-USB tone probe. The main translation pipeline is untouched; no BLE authentication, cloud connection, audio recording files, reset, root or firmware changes.

## Test
1. Stop Pocket HUD translation, calls, media players. Connect D3200 with Phone calls/HFP enabled. Use an existing *digital* USB-C headset or DAC, or a USB Audio Class Bluetooth transmitter if available. A passive analog adapter is not equivalent. If using a transmitter, pair FreeBuds to it rather than the phone. Lower volume first.
2. Soundcore Work → Test Bluetooth → Bluetooth / USB. Select D3200 input and USB output, run the standard test. Listen for tone in baseline and simultaneous phase, tap/speak close to D3200 while keeping phone distant. Copy report.
3. Soundcore Work → Test Direct USB. Grant microphone/Bluetooth and the USB permission for the selected device. Press Start again. Select D3200 and the USB output. The driver claims the USB Audio interfaces, may detach kernel audio, sets a supported PCM mode, streams quiet synthetic tones while activating the HFP microphone. Baseline 4s, simultaneous 12s, recovery 4s. Try MODE_NORMAL only if MODE_IN_COMMUNICATION fails. Stop or leave screen to cancel. Replug if Android USB audio does not return.
4. Send both copied reports with whether tones actually remained audible and whether external mic taps/speech corresponded to RMS. Use no other audio app and do not send keys or raw USB/Bluetooth captures.

Success needs audible correct output and independently verified external-mic response in overlapping windows. Direct driver counters count PCM prepared for isochronous transfers, not proof of audible output. No automatic PASS on a preference call or a write. If USB device is absent or driver rejects descriptors, that is an observed blocker, not proof all USB adapters fail.

## Driver / reproducibility
TrueSample Player usbaudio Apache-2.0 module pinned at cf23a00030cd2d27c91f667737f0ca9aa30256a4. Only the USB module is linked, not the GPL player. libusb is a separate LGPL shared library; libsamplerate BSD-2-Clause. License notices shipped in assets/third-party. Corresponding sources and build scripts are available from the exact submodule commit. This branch is arm64 for the Motorola test. Local build: git submodule update --init vendor/truesample; install NDK 28.2.13676358 and CMake 3.22.1; ./gradlew :app:testDebugUnitTest :app:assembleDebug. CI checks out the pinned submodule and installs the native toolchain.

Upstream README reports hardware UAC1 test on iQOO Android 16; UAC2 is implemented/unit-tested but not confirmed on hardware in that README. Unknown: our Motorola SCO coexistence, dongle descriptors, audibility, actual end-to-end delay, stability. Driver has 500ms PCM ring plus 8×10ms USB transfers; this is a diagnostic, not yet a low-latency TTS engine. Native code is experimental; use quiet output and disconnect/replug if device state is not restored.
