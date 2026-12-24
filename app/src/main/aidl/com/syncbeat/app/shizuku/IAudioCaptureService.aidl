package com.syncbeat.app.shizuku;

import com.syncbeat.app.shizuku.IAudioCaptureCallback;

interface IAudioCaptureService {
    void startCapture(in String[] packageNames, boolean allowPrivilegedCapture, in IAudioCaptureCallback callback) = 1;
    void stopCapture() = 2;
    boolean isCapturing() = 3;
    void destroy() = 16777114;
}
