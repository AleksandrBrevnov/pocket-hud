# Bluetooth split probe (2026-12-10)

Base: asr-test/translation-audio-20261209 (1.0.81). This branch is an isolated experiment, not a routing fix.

## Run
Stop Pocket HUD live translation and calls. Connect two distinct Bluetooth devices. Open Soundcore Work → Тест Bluetooth → Bluetooth. Select mic SCO or LE endpoint, and headphones A2DP or LE endpoint. Set low media volume. Run the default communication-device test, then repeat with direct MODE_NORMAL. If no mic endpoint is listed, enable its call profile and refresh. Do not start another recording during the test.

Phases: playback baseline; microphone only; simultaneous recording/playback; restore and playback recovery. Speak near or gently tap the external mic during the input and simultaneous phases. Listen for quiet periodic tones in the intended headphones. Copy the full report and note audibility during each phase. No speech recording or networking; RMS only. A route match, successful PCM writes and playback head progression do NOT prove audible sound. A simultaneous route window is only a software observation; verify physical endpoints by listening and microphone response. A missing endpoint or an error is not proof of an absolute hardware limitation.

## Research
- https://android.googlesource.com/platform/frameworks/av/+/refs/heads/android16-qpr2-release/services/audiopolicy/managerdefault/AudioPolicyManager.cpp : checkA2dpSuspend may suspend the A2DP output when SCO is requested. Its exceptions and feature flags vary.
- https://github.com/meatcar/split-voice : hidden preferences for capture preset and voice product strategy via Shizuku, not a demonstrated override of A2DP suspension; compatibility page has no physical-device reports.
- https://github.com/Endda/BTMicFix : communication device selection enables SCO, does not independently select a media output.
- https://github.com/gntouts/MicApp : separate input/output choices are useful to test, not evidence that SCO and A2DP coexist.
- https://stackoverflow.com/questions/50734201/forcing-android-a2dp-profile-to-work-when-we-have-an-active-hfp-bluetooth-sco : reported BLE GATT capture with A2DP playback, not HFP+A2DP success.

No privileged preferences are written by this test. If direct routing fails, investigate capture via BLE GATT before modifying system-wide policy. Shizuku preferences alone cannot be assumed to override controller or AudioFlinger suspension.
