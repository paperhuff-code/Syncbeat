# Keep Shizuku UserService and AIDL interfaces intact if R8/ProGuard is enabled later.
-keep class com.syncbeat.app.shizuku.AudioCaptureUserService { *; }
-keep class com.syncbeat.app.shizuku.IAudioCaptureService { *; }
-keep class com.syncbeat.app.shizuku.IAudioCaptureService$Stub { *; }
-keep class com.syncbeat.app.shizuku.IAudioCaptureCallback { *; }
-keep class com.syncbeat.app.shizuku.IAudioCaptureCallback$Stub { *; }
-keep class com.syncbeat.app.audio.NativeAudioEngine { *; }
