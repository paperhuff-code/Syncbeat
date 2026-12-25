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
    if (env->GetArrayLength(outDoubles) < 2 || env->GetArrayLength(outLongs) < 11) return 0;

    jdouble doublesBuf[2]{0.0, -96.0};
    jlong longsBuf[11]{0};
    const int32_t flags = engine().getTelemetry(
        reinterpret_cast<double*>(doublesBuf),
        reinterpret_cast<int64_t*>(longsBuf));

    env->SetDoubleArrayRegion(outDoubles, 0, 2, doublesBuf);
    env->SetLongArrayRegion(outLongs, 0, 11, longsBuf);
    return static_cast<jint>(flags);
}

} // extern "C"
