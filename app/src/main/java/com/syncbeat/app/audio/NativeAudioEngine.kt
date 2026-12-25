package com.syncbeat.app.audio

/**
 * Thin Kotlin wrapper over the native C++ Oboe delayed playback & test-beat engine.
 */
object NativeAudioEngine {
    init {
        System.loadLibrary("syncbeat_audio")
    }

    const val FLAG_PRIMED = 1 shl 0
    const val FLAG_PIPE_ENDED = 1 shl 1
    const val FLAG_STREAM_DISCONNECTED = 1 shl 2

    const val TELEMETRY_DOUBLES_SIZE = 2
    const val TELEMETRY_LONGS_SIZE = 11

    fun startCapturePlayback(pipeReadFd: Int): Int = nativeStartCapturePlayback(pipeReadFd)

    fun reopenOutputStream(): Int = nativeReopenOutputStream()

    fun startTestBeat(): Int = nativeStartTestBeat()

    fun stop() = nativeStop()

    fun getStreamInfo(): String = nativeGetStreamInfo()

    /**
     * Populates caller-owned arrays for zero-allocation telemetry polling.
     *
     * outDoubles: [rmsAmplitude, rmsDb]
     * outLongs: [totalFrames, nonZeroFrames, elapsedMs, bufferFillFrames, xRunCount,
     *            sampleRate, framesPerBurst, overflowDroppedFrames, reprimeCount,
     *            trimCount, lastErrorCode]
     *
     * Returns flags bitmask (FLAG_PRIMED | FLAG_PIPE_ENDED | FLAG_STREAM_DISCONNECTED).
     */
    fun fillTelemetry(outDoubles: DoubleArray, outLongs: LongArray): Int =
        nativeFillTelemetry(outDoubles, outLongs)

    @JvmStatic
    private external fun nativeStartCapturePlayback(pipeReadFd: Int): Int

    @JvmStatic
    private external fun nativeReopenOutputStream(): Int

    @JvmStatic
    private external fun nativeStartTestBeat(): Int

    @JvmStatic
    private external fun nativeStop()

    @JvmStatic
    private external fun nativeGetStreamInfo(): String

    @JvmStatic
    private external fun nativeFillTelemetry(outDoubles: DoubleArray, outLongs: LongArray): Int
}
