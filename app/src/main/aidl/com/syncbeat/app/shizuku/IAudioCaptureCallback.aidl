package com.syncbeat.app.shizuku;

interface IAudioCaptureCallback {
    oneway void onLog(String message);
    oneway void onTelemetry(
        double rmsAmplitude,
        double rmsDb,
        long totalFrames,
        long nonZeroFrames,
        long elapsedMs
    );
    oneway void onStateChanged(boolean capturing, String summary);
}
