package com.syncbeat.app.shizuku;

interface IAudioCaptureCallback {
    oneway void onLog(String message) = 1;
    oneway void onStateChanged(boolean capturing, String summary) = 2;
}
