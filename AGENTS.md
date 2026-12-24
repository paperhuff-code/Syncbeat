# SyncBeat Architecture & Non-Negotiable Rules

## Core Constraints
- Target devices: Host = Samsung Galaxy S24 Ultra (Android 14+), Client = Samsung Galaxy S22 Ultra.
- Capture method: MUST use Shizuku `UserService` (UID 2000) registering a hidden `@SystemApi` `AudioPolicy` with `ROUTE_FLAG_LOOP_BACK` ONLY (never `ROUTE_FLAG_RENDER`) and `RULE_MATCH_UID` + `allowPrivilegedPlaybackCapture(true)`.
- NEVER use `MediaProjection` or `AudioPlaybackCaptureConfiguration` (breaks popup-free daily use, leaves un-delayed Host audio playing, and gets blocked by Spotify).
- NEVER call `requestAudioFocus()` on SyncBeat's own audio output (pauses Spotify / YouTube Music).
- Playback engine: Google Oboe (C++ / AAudio, `PerformanceMode::LowLatency`) using `CLOCK_MONOTONIC` timestamps only. Never use wall-clock time (`System.currentTimeMillis`).
- Audio transport: Raw 48 kHz / 16-bit Stereo PCM in 5 ms UDP packets (960 bytes payload + header, strictly under 1500-byte MTU). TCP is for control/heartbeat only.
- Drift control: Continuous micro-resampling (ASRC / Hermite or SpeexDSP) driven by a PI loop against `AAudioStream_getTimestamp`. No audible hard skips under 25 ms error.
- Teardown: Disconnect, TCP heartbeat timeout (2 s), Bluetooth/USB route change, or app death MUST immediately unregister the `AudioPolicy` to restore stock Host playback.
- One UI lock-screen survival: Always run active sessions inside a `mediaPlayback` Foreground Service holding `PARTIAL_WAKE_LOCK` and `WIFI_MODE_FULL_LOW_LATENCY`.

## Mobile-First Testing Rule
- Every milestone MUST include an in-app **Diagnostics / Copy Log** screen capturing Shizuku status, `AudioPolicy` reflection errors, captured RMS/non-zero PCM levels, and sync telemetry so logs can be copied from the phone directly into chat without needing a PC.

## Workflow Discipline
- Work strictly one milestone at a time. Do not scaffold later stages until the current milestone compiles cleanly in GitHub Actions and passes on-device testing.
