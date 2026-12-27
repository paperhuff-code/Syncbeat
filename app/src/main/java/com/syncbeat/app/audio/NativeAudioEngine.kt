package com.syncbeat.app.audio

/**
 * Thin Kotlin wrapper over the native C++ Oboe delayed playback, test-beat,
 * 5 ms UDP packetizer/NACK sender, and Client JitterBuffer receiver engine.
 */
object NativeAudioEngine {
    init {
        System.loadLibrary("syncbeat_audio")
    }

    const val FLAG_PRIMED = 1 shl 0
    const val FLAG_PIPE_ENDED = 1 shl 1
    const val FLAG_STREAM_DISCONNECTED = 1 shl 2
    const val FLAG_CLOCK_LOCKED = 1 shl 3

    const val TELEMETRY_DOUBLES_SIZE = 7
    const val TELEMETRY_LONGS_SIZE = 27

    const val DIDX_RMS_AMP = 0
    const val DIDX_RMS_DB = 1
    const val DIDX_MIN_RTT_MS = 2
    const val DIDX_CLOCK_SKEW_PPM = 3
    const val DIDX_SYNC_ERROR_MS = 4
    const val DIDX_RESAMPLE_RATIO = 5
    const val DIDX_MANUAL_OFFSET_MS = 6

    const val IDX_TOTAL_FRAMES = 0
    const val IDX_NON_ZERO_FRAMES = 1
    const val IDX_ELAPSED_MS = 2
    const val IDX_BUFFER_FILL_FRAMES = 3
    const val IDX_XRUN_COUNT = 4
    const val IDX_SAMPLE_RATE = 5
    const val IDX_FRAMES_PER_BURST = 6
    const val IDX_OVERFLOW_DROPPED_FRAMES = 7
    const val IDX_REPRIME_COUNT = 8
    const val IDX_TRIM_COUNT = 9
    const val IDX_LAST_ERROR_CODE = 10
    const val IDX_PACKETS_SENT = 11
    const val IDX_PACKETS_RECEIVED = 12
    const val IDX_PACKETS_MISSING_DETECTED = 13
    const val IDX_PACKETS_RECOVERED_NACK = 14
    const val IDX_PACKETS_UNRECOVERED_DROPPED = 15
    const val IDX_NACK_REQUESTS = 16
    const val IDX_NACK_PACKETS_RESENT = 17
    const val IDX_OUT_OF_ORDER_PACKETS = 18
    const val IDX_LATE_OR_DUPLICATE_PACKETS = 19
    const val IDX_UDP_SEND_ERR_OR_HELD_PKTS = 20
    const val IDX_ACTIVE_SESSION_ID = 21
    const val IDX_CLOCK_OFFSET_NS = 22
    const val IDX_CLOCK_SYNC_SAMPLES = 23
    const val IDX_COARSE_SNAP_COUNT = 24
    const val IDX_DAC_TS_VALID = 25
    const val IDX_HOST_SYNC_RESP_SENT = 26

    fun startCapturePlayback(pipeReadFd: Int): Int = nativeStartCapturePlayback(pipeReadFd)

    fun reopenOutputStream(): Int = nativeReopenOutputStream()

    fun startTestBeat(): Int = nativeStartTestBeat()

    fun stop() = nativeStop()

    fun startHostUdp(preferredPort: Int): Int = nativeStartHostUdp(preferredPort)

    fun setHostSessionId(sessionId: Int) = nativeSetHostSessionId(sessionId)

    fun setHostUdpTarget(sessionId: Int, clientIp: String, clientUdpPort: Int): Boolean =
        nativeSetHostUdpTarget(sessionId, clientIp, clientUdpPort)

    fun clearHostUdpTarget() = nativeClearHostUdpTarget()

    fun stopHostUdp() = nativeStopHostUdp()

    fun prepareClientUdp(preferredPort: Int): Int = nativePrepareClientUdp(preferredPort)

    fun getClientUdpFd(): Int = nativeGetClientUdpFd()

    fun startClientUdpSession(hostIp: String, hostUdpPort: Int): Boolean =
        nativeStartClientUdpSession(hostIp, hostUdpPort)

    fun stopClientUdpSession() = nativeStopClientUdpSession()

    fun startClientPlayback(hostIp: String, hostUdpPort: Int, sessionId: Int): Int =
        nativeStartClientPlayback(hostIp, hostUdpPort, sessionId)

    fun stopClientPlayback() = nativeStopClientPlayback()

    fun closeClientUdp() = nativeCloseClientUdp()

    fun setManualOffsetMs(offsetMs: Float) = nativeSetManualOffsetMs(offsetMs)

    fun getStreamInfo(): String = nativeGetStreamInfo()

    /**
     * Populates caller-owned arrays for zero-allocation telemetry polling.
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
    private external fun nativeStartHostUdp(preferredPort: Int): Int

    @JvmStatic
    private external fun nativeSetHostSessionId(sessionId: Int)

    @JvmStatic
    private external fun nativeSetHostUdpTarget(sessionId: Int, clientIp: String, clientUdpPort: Int): Boolean

    @JvmStatic
    private external fun nativeClearHostUdpTarget()

    @JvmStatic
    private external fun nativeStopHostUdp()

    @JvmStatic
    private external fun nativePrepareClientUdp(preferredPort: Int): Int

    @JvmStatic
    private external fun nativeGetClientUdpFd(): Int

    @JvmStatic
    private external fun nativeStartClientUdpSession(hostIp: String, hostUdpPort: Int): Boolean

    @JvmStatic
    private external fun nativeStopClientUdpSession()

    @JvmStatic
    private external fun nativeStartClientPlayback(hostIp: String, hostUdpPort: Int, sessionId: Int): Int

    @JvmStatic
    private external fun nativeStopClientPlayback()

    @JvmStatic
    private external fun nativeCloseClientUdp()

    @JvmStatic
    private external fun nativeSetManualOffsetMs(offsetMs: Float)

    @JvmStatic
    private external fun nativeGetStreamInfo(): String

    @JvmStatic
    private external fun nativeFillTelemetry(outDoubles: DoubleArray, outLongs: LongArray): Int
}
