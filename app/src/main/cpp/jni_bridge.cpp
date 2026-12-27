#include "AudioEngine.h"

#include <jni.h>
#include <string>

namespace {
syncbeat::AudioEngine& engine() {
    static syncbeat::AudioEngine instance;
    return instance;
}
} // namespace

extern "C" {

JNIEXPORT jint JNICALL
Java_com_syncbeat_app_audio_NativeAudioEngine_nativeStartCapturePlayback(
    JNIEnv* /*env*/,
    jclass /*clazz*/,
    jint pipeReadFd) {
    return engine().startCapturePlayback(static_cast<int>(pipeReadFd));
}

JNIEXPORT jint JNICALL
Java_com_syncbeat_app_audio_NativeAudioEngine_nativeReopenOutputStream(
    JNIEnv* /*env*/,
    jclass /*clazz*/) {
    return engine().reopenOutputStream();
}

JNIEXPORT jint JNICALL
Java_com_syncbeat_app_audio_NativeAudioEngine_nativeStartTestBeat(
    JNIEnv* /*env*/,
    jclass /*clazz*/) {
    return engine().startTestBeat();
}

JNIEXPORT void JNICALL
Java_com_syncbeat_app_audio_NativeAudioEngine_nativeStop(
    JNIEnv* /*env*/,
    jclass /*clazz*/) {
    engine().stop();
}

JNIEXPORT jint JNICALL
Java_com_syncbeat_app_audio_NativeAudioEngine_nativeStartHostUdp(
    JNIEnv* /*env*/,
    jclass /*clazz*/,
    jint preferredPort) {
    return engine().startHostUdp(static_cast<int>(preferredPort));
}

JNIEXPORT void JNICALL
Java_com_syncbeat_app_audio_NativeAudioEngine_nativeSetHostSessionId(
    JNIEnv* /*env*/,
    jclass /*clazz*/,
    jint sessionId) {
    engine().setHostSessionId(static_cast<uint32_t>(sessionId));
}

JNIEXPORT jboolean JNICALL
Java_com_syncbeat_app_audio_NativeAudioEngine_nativeSetHostUdpTarget(
    JNIEnv* env,
    jclass /*clazz*/,
    jint sessionId,
    jstring clientIp,
    jint clientUdpPort) {
    if (clientIp == nullptr) return JNI_FALSE;
    const char* ipChars = env->GetStringUTFChars(clientIp, nullptr);
    if (ipChars == nullptr) return JNI_FALSE;
    const bool ok = engine().setHostUdpTarget(
        static_cast<uint32_t>(sessionId),
        ipChars,
        static_cast<int>(clientUdpPort));
    env->ReleaseStringUTFChars(clientIp, ipChars);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_syncbeat_app_audio_NativeAudioEngine_nativeClearHostUdpTarget(
    JNIEnv* /*env*/,
    jclass /*clazz*/) {
    engine().clearHostUdpTarget();
}

JNIEXPORT void JNICALL
Java_com_syncbeat_app_audio_NativeAudioEngine_nativeStopHostUdp(
    JNIEnv* /*env*/,
    jclass /*clazz*/) {
    engine().stopHostUdp();
}

JNIEXPORT jint JNICALL
Java_com_syncbeat_app_audio_NativeAudioEngine_nativePrepareClientUdp(
    JNIEnv* /*env*/,
    jclass /*clazz*/,
    jint preferredPort) {
    return engine().prepareClientUdp(static_cast<int>(preferredPort));
}

JNIEXPORT jint JNICALL
Java_com_syncbeat_app_audio_NativeAudioEngine_nativeGetClientUdpFd(
    JNIEnv* /*env*/,
    jclass /*clazz*/) {
    return engine().getClientUdpFd();
}

JNIEXPORT jboolean JNICALL
Java_com_syncbeat_app_audio_NativeAudioEngine_nativeStartClientUdpSession(
    JNIEnv* env,
    jclass /*clazz*/,
    jstring hostIp,
    jint hostUdpPort) {
    if (hostIp == nullptr) return JNI_FALSE;
    const char* ipChars = env->GetStringUTFChars(hostIp, nullptr);
    if (ipChars == nullptr) return JNI_FALSE;
    const bool ok = engine().startClientUdpSession(ipChars, static_cast<int>(hostUdpPort));
    env->ReleaseStringUTFChars(hostIp, ipChars);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_syncbeat_app_audio_NativeAudioEngine_nativeStopClientUdpSession(
    JNIEnv* /*env*/,
    jclass /*clazz*/) {
    engine().stopClientUdpSession();
}

JNIEXPORT jint JNICALL
Java_com_syncbeat_app_audio_NativeAudioEngine_nativeStartClientPlayback(
    JNIEnv* env,
    jclass /*clazz*/,
    jstring hostIp,
    jint hostUdpPort,
    jint sessionId) {
    if (hostIp == nullptr) return -1;
    const char* ipChars = env->GetStringUTFChars(hostIp, nullptr);
    if (ipChars == nullptr) return -1;
    const int32_t rc = engine().startClientPlayback(
        ipChars,
        static_cast<int>(hostUdpPort),
        static_cast<uint32_t>(sessionId));
    env->ReleaseStringUTFChars(hostIp, ipChars);
    return static_cast<jint>(rc);
}

JNIEXPORT void JNICALL
Java_com_syncbeat_app_audio_NativeAudioEngine_nativeStopClientPlayback(
    JNIEnv* /*env*/,
    jclass /*clazz*/) {
    engine().stopClientPlayback();
}

JNIEXPORT void JNICALL
Java_com_syncbeat_app_audio_NativeAudioEngine_nativeCloseClientUdp(
    JNIEnv* /*env*/,
    jclass /*clazz*/) {
    engine().closeClientUdp();
}

JNIEXPORT void JNICALL
Java_com_syncbeat_app_audio_NativeAudioEngine_nativeSetManualOffsetMs(
    JNIEnv* /*env*/,
    jclass /*clazz*/,
    jfloat offsetMs) {
    engine().setManualOffsetMs(static_cast<float>(offsetMs));
}

JNIEXPORT jstring JNICALL
Java_com_syncbeat_app_audio_NativeAudioEngine_nativeGetStreamInfo(
    JNIEnv* env,
    jclass /*clazz*/) {
    const std::string info = engine().getStreamInfo();
    return env->NewStringUTF(info.c_str());
}

JNIEXPORT jint JNICALL
Java_com_syncbeat_app_audio_NativeAudioEngine_nativeFillTelemetry(
    JNIEnv* env,
    jclass /*clazz*/,
    jdoubleArray outDoubles,
    jlongArray outLongs) {
    if (outDoubles == nullptr || outLongs == nullptr) return 0;
    if (env->GetArrayLength(outDoubles) < static_cast<jsize>(syncbeat::AudioEngine::kTelemetryDoublesSize) ||
        env->GetArrayLength(outLongs) < static_cast<jsize>(syncbeat::AudioEngine::kTelemetryLongsSize)) {
        return 0;
    }

    jdouble doublesBuf[syncbeat::AudioEngine::kTelemetryDoublesSize]{};
    doublesBuf[1] = -96.0;
    doublesBuf[2] = -1.0;
    doublesBuf[5] = 1.0;
    jlong longsBuf[syncbeat::AudioEngine::kTelemetryLongsSize]{0};
    const int32_t flags = engine().getTelemetry(
        reinterpret_cast<double*>(doublesBuf),
        reinterpret_cast<int64_t*>(longsBuf));

    env->SetDoubleArrayRegion(outDoubles, 0, syncbeat::AudioEngine::kTelemetryDoublesSize, doublesBuf);
    env->SetLongArrayRegion(outLongs, 0, syncbeat::AudioEngine::kTelemetryLongsSize, longsBuf);
    return static_cast<jint>(flags);
}

} // extern "C"
