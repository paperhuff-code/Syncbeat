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
- **Phase 2 cleanup note:** The 16 kHz mono (`allowPrivilegedPlaybackCapture(true)`) toggle added in `v0.1.1` was a Phase 1 diagnostic spike only. Remove it in Phase 2 so SyncBeat maintains a single 48 kHz / 16-bit stereo pipeline.

## Mobile-First Testing Rule
- Every milestone MUST include an in-app **Diagnostics / Copy Log** screen capturing Shizuku status, `AudioPolicy` reflection errors, captured RMS/non-zero PCM levels, and sync telemetry so logs can be copied from the phone directly into chat without needing a PC.

## Workflow Discipline
- Work strictly one milestone at a time. Do not scaffold later stages until the current milestone compiles cleanly in GitHub Actions and passes on-device testing.
