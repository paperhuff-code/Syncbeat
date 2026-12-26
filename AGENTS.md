# SyncBeat Architecture & Non-Negotiable Rules

## Core Constraints
- Target devices: Host = Samsung Galaxy S24 Ultra (Android 14+), Client = Samsung Galaxy S22 Ultra.
- Capture method: MUST use Shizuku `UserService` (UID 2000) registering a hidden `@SystemApi` `AudioPolicy` with `ROUTE_FLAG_LOOP_BACK` ONLY (never `ROUTE_FLAG_RENDER`), `RULE_MATCH_UID`, and `allowPrivilegedPlaybackCapture(false)`. 48 kHz / 16-bit stereo capture is verified working on Galaxy S24 Ultra (`SM-S928B`, Android 15 / SDK 35) for both Spotify (`com.spotify.music`) and YouTube Music (`com.google.android.apps.youtube.music`).
- NEVER use `allowPrivilegedPlaybackCapture(true)` for music capture (AOSP `AudioMix.java:599` hard-caps it at 16 kHz mono and throws `IllegalArgumentException` at 48 kHz).
- NEVER use `MediaProjection` or `AudioPlaybackCaptureConfiguration` (breaks popup-free daily use, leaves un-delayed Host audio playing, and gets blocked by Spotify).
- NEVER call `requestAudioFocus()` on SyncBeat's own audio output (pauses Spotify / YouTube Music).
- Playback engine: Google Oboe (C++ / AAudio, `PerformanceMode::LowLatency`) using `CLOCK_MONOTONIC` timestamps only. Never use wall-clock time (`System.currentTimeMillis`).
- Audio transport: Raw 48 kHz / 16-bit Stereo PCM in 5 ms UDP packets (960 bytes payload + header, strictly under 1500-byte MTU). TCP is for control/heartbeat only.
- Drift control: Continuous micro-resampling (ASRC / Hermite or SpeexDSP) driven by a PI loop against `AAudioStream_getTimestamp`. No audible hard skips under 25 ms error.
- Teardown: Disconnect, TCP heartbeat timeout (2 s), Bluetooth/USB route change, or app death MUST immediately unregister the `AudioPolicy` to restore stock Host playback.
- One UI lock-screen survival: Always run active sessions inside a `mediaPlayback` Foreground Service holding `PARTIAL_WAKE_LOCK` and `WIFI_MODE_FULL_LOW_LATENCY`.

## Verified Phase 1 `AudioPolicy` Setup (Do Not Break)
Reference implementation: `AudioCaptureUserService` (`v0.1.2`, commit `bd987ac`), verified on `SM-S928B` (Android 15 / SDK 35, Shizuku UID 2000):
- **Shizuku & AIDL:** `dev.rikka.shizuku:api:13.1.5` (`daemon(false)`, `Context` constructor with no-arg fallback). `IAudioCaptureService.aidl` assigns explicit transaction IDs to **all** methods (`= 1`, `= 2`, `= 3`, `destroy() = 16777114` -> Binder code `16777115`). Always bump `versionCode` when changing AIDL so Shizuku replaces the `UserService` process.
- **Hidden API bypass:** Call `HiddenApiBypass.addHiddenApiExemptions("")` on startup.
- **Shell identity & Binder calling UID (critical):**
  1. Wrap the `Context` passed to `UserService` so `getPackageName()`, `getOpPackageName()`, and `getAttributionSource()` all report `com.android.shell` (UID 2000).
  2. Wrap `AudioPolicy` registration, `createAudioRecordSink`, and `stopCapture` in `Binder.clearCallingIdentity()` / `Binder.restoreCallingIdentity(token)`. Without this, `AudioPolicy.policyReadyToUse()` checks `MODIFY_AUDIO_ROUTING` against the client app UID instead of UID 2000 and `createAudioRecordSink(mix)` silently returns `null`.
  3. Set `ActivityThread.mInitialApplication` to an `Application` wrapping the `com.android.shell` context (via `ContextWrapper.mBase`) before calling `createAudioRecordSink(mix)` so `AudioRecord` does not attribute to `"android"`.
- **Policy / Mix construction (reflection):**
  - `AudioMixingRule.Builder`: `setTargetMixRole(MIX_ROLE_PLAYERS)` (`0`), `addMixRule(RULE_MATCH_UID, Integer.valueOf(uid))` (`4`) for each target app (resolved via `PackageManager.getApplicationInfo` with `IPackageManager.getPackageUid` fallback), `addMixRule(RULE_MATCH_ATTRIBUTE_USAGE, USAGE_MEDIA)` (`1`), and `allowPrivilegedPlaybackCapture(false)`.
  - `AudioMix.Builder(rule)`: `AudioFormat` at `48000 Hz`, `ENCODING_PCM_16BIT`, `CHANNEL_OUT_STEREO` (playback mask), and `setRouteFlags(ROUTE_FLAG_LOOP_BACK)` (`0x2`) only.
  - `AudioPolicy.Builder(shellContext)` -> `addMix(mix)` -> `build()`, registered via `AudioManager.registerAudioPolicyStatic(policy)` (fallback: instance `registerAudioPolicy`), asserting return code `0`.
  - `policy.createAudioRecordSink(mix)` (verified `state=1`, `sampleRate=48000`, `channels=2`, `format=2`, `bufferFrames=3072`), `startRecording()` (`recordingState=3`), read on a `THREAD_PRIORITY_URGENT_AUDIO` thread in 240-frame (5 ms / 960-byte) `READ_BLOCKING` chunks.
- **Teardown:** Link `IBinder.DeathRecipient` to the `oneway` callback Binder (`IAudioCaptureCallback`). On Stop, `destroy()`, read error, or Binder death, transfer ownership of local `policy`/`record` refs once to avoid double-unregister, stop/join reader thread outside `synchronized`, stop/release `AudioRecord`, then call `AudioManager.unregisterAudioPolicyAsyncStatic(policy)` (fallback: instance `unregisterAudioPolicy`). `destroy()` calls `exitProcess(0)` after synchronous teardown.
- **Phase 2 cleanup status:** Completed in `v0.2.0` (`ea1c597`) — the Phase 1 16 kHz mono (`allowPrivilegedPlaybackCapture(true)`) toggle has been removed; SyncBeat runs a single 48 kHz / 16-bit stereo pipeline everywhere.

## Verified Phase 2 Host Playback & Service Setup (Do Not Break)
Reference implementation: `v0.2.1` (`versionCode = 5`, commit `9cc7007`), verified on `SM-S928B` (Android 15 / SDK 35, `AP3A.240905.015.A2.S928BXXS4BYEB`):
- **AIDL & pipe PCM streaming:** `IAudioCaptureService.aidl` passes `in ParcelFileDescriptor pcmWriteFd` into `startCapture(...)` with explicit transaction IDs (`= 1`, `= 2`, `= 3`, `destroy() = 16777114`). `IAudioCaptureCallback.aidl` keeps `onLog = 1` and `onStateChanged = 2` for `IBinder.DeathRecipient` and diagnostic events (high-frequency `onTelemetry` removed). `AudioCaptureUserService` reads `ByteArray(960)` (`240` frames / `5 ms`) via `READ_BLOCKING` into `FileOutputStream(writePfd.fileDescriptor)` on `THREAD_PRIORITY_URGENT_AUDIO` and treats `IOException`/`EPIPE` as a clean stop trigger. The app closes its local `writePfd` immediately in a `finally` block after `startCapture(...)` returns.
- **Teardown order (`AudioCaptureUserService.stopCaptureInternal`):** Transfer ownership once under `synchronized(lock)`, call `record.stop()` **before** `captureThread.join(500)` (unblocks `READ_BLOCKING` immediately even if paused), then `record.release()`, close `writePfd`, and unregister `AudioPolicy` (`~150–170 ms` end-to-end verified on `SM-S928B`).
- **Critical Oboe startup ordering (`AAUDIO_ERROR_DISCONNECTED` / `-899`):** Opening an `AAudio` stream **before** `AudioPolicy` registration and `AudioRecord.startRecording()` reliably triggers `-899` on `SM-S928B` (`5–19 ms` after `recordingState=3`) due to AudioFlinger dynamic loopback route reconfiguration. Always call `service.startCapture(...)` first, verify `service.isCapturing`, wait **`100 ms`** for the route to settle (kernel 64 KB pipe holds ~341 ms, so 100 ms uses ~19 KB), and **then** open the Oboe output stream. Keep bounded `reopenOutputStream()` recovery (up to 3 retries, `150 ms` backoff, `5 s` healthy reset) on `-899` while keeping the pipe reader and `AudioPolicy` alive.
- **Verified Oboe stream & metrics:** `com.google.oboe:oboe:1.10.0` Prefab (`ndkVersion = "27.2.12479018"`, CMake `3.22.1`, `arm64-v8a`, `-Wl,-z,max-page-size=16384`). Stream opens as `AAudio | Shared | LowLatency | 48000 Hz | burst=96 | cap=1536 | buf=192 | I16 ch=2 | spatial=Never` with **no** `requestAudioFocus()`. Verified `xruns=0`, `drops=0`, `reprime=0` across 3+ min continuous capture (`35.4 MB` / `8.9M` frames) and 120 BPM Test Beat (3 ms Hann-windowed 1.5 kHz click every 500 ms).
- **Capture stream behavior baseline (for Phase 3 jitter buffer):**
  - `AudioRecord` (`bufferFrames=3072`) produces **`±15–20 ms`** delivery burstiness (observed ring fill `128–167 ms` around the `150 ms` target). Size the Phase 3 Client jitter buffer to absorb this variance comfortably.
  - During quiet/track-gap intervals, `AudioRecord` keeps emitting continuous zero frames (`-89` to `-96 dB`) rather than blocking, keeping buffer fill and timeline alignment steady.
  - Smooth `240`-frame (`5 ms`) linear crossfade trim above `210 ms` back to `150 ms` verified glitch-free / inaudible on-device.
- **Screen-off & swipe-away:** `SyncBeatService` (`foregroundServiceType="mediaPlayback"`, `stopWithTask="false"`) holds `PARTIAL_WAKE_LOCK` (`setReferenceCounted(false)`) only while active, with persistent silent notification + one-tap **Stop** action (`deleteIntent` wired to Stop) and Battery Unrestricted exemption. Screen-off playback and swipe-away from Recents (`onTaskRemoved()` synchronous teardown restoring stock un-delayed speaker audio) both verified working on One UI / Android 15.

## Mobile-First Testing Rule
- Every milestone MUST include an in-app **Diagnostics / Copy Log** screen capturing Shizuku status, `AudioPolicy` reflection errors, captured RMS/non-zero PCM levels, and sync telemetry so logs can be copied from the phone directly into chat without needing a PC.

## Workflow Discipline
- Work strictly one milestone at a time. Do not scaffold later stages until the current milestone compiles cleanly in GitHub Actions and passes on-device testing.
