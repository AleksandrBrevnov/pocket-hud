# D3200 03.68 — official SDK integration investigation (2026-12-03)

## Verified device evidence
Pocket HUD 1.0.78 on the owner's Motorola Edge 50 Pro: firmware 03.68, bound advertisement, GATT MTU 512, INFO and ECDH succeeded; modern and legacy file list returned FF. During the second run, a manually initiated test recording produced a valid 1A/06 event. Owner confirmed FreeBuds media remained audible. No audio request or authorization attempt was performed, so no conclusion about live audio access can be drawn from zero audio notifications.

## Official integration route
Vendor demo: https://github.com/AnkerInnovations/SoundcoreSDKDemo
English README: https://github.com/AnkerInnovations/SoundcoreSDKDemo/blob/main/README_EN.md
Android demo path: SoundcoreSDK AndroidDemo/app/src/main/java/com/oceanwing/soundcore/sdk/
- D3200MainActivity.kt calls SoundcoreSDK.proxy.acquireRealtimeAudioData(mac, uuid, savePath).
- onReceiveAudioFragment(macAddress, uuid, fileID, audioData, isAppendPreAudio, sequenceNumber, isMark) is available in the business callback. Whether bytes are decoded PCM, Opus or another representation must be confirmed with the vendor's actual SDK documentation.
- D3200EventManager.kt forwards auth results, audio fragments, and command-rejection callbacks.
- SecureBindingService.kt uses an existing binding key for authConnection; the demo does not establish a safe migration process for an already-bound European unit.
- IMPORTANT: do not copy the demo's rejection handler that invokes silentResetBindingKey on FE. It may change existing binding credentials.
- SDK initialization needs issued app credentials, token and signed license. The vendor answer in https://github.com/AnkerInnovations/SoundcoreSDKDemo/issues/2#issuecomment-5086936509 says use the separately supplied AAR rather than the bundled demo AAR, and that Anker assigns app_id/app_key. Issue #6 (individual/open-source developer licensing) has no answer as of this investigation.

## Implementation boundary
Do not include demo credentials, extract official-app secrets, reset, rebind or change firmware. Do not copy the demo AAR into Pocket HUD as a production SDK. No SDK runtime integration or new APK yet; the diagnostic build remains the baseline.

## Proposed integration once authorized SDK access is available
1. Vendor confirms European D3200 firmware 03.68, Android 16 and non-destructive existing-binding onboarding; obtains appropriate license and separately distributed SDK.
2. Adapter registers callbacks after successful licensed initialization, checks auth and device identity; fails closed on refusal; never invokes reset, unbind, bind or firmware commands automatically.
3. Confirm callback audio format and continuity on a disposable explicitly started recording, retain only aggregate diagnostic counts and timing.
4. Adapt decoded 16 kHz PCM mono to the existing Pocket HUD live PCM queue and preserve MODE_NORMAL / FreeBuds media routing. Verify physical audio output during streaming, not just Android routing reports.
5. Keep SDK credentials out of repository and build artifacts. Preserve existing HFP, phone mic, summaries and WAV export.

## Vendor questions
Ask for developer trial access, SDK binary/version, license requirements and cost, European 03.68 support, authorized access to an already-bound device without unbinding or erasing data, realtime callback format/latency and licensing for a personal/open-source Android translation app.
