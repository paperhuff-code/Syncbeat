package com.syncbeat.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.syncbeat.app.BuildConfig
import com.syncbeat.app.MainActivity
import com.syncbeat.app.R
import com.syncbeat.app.audio.NativeAudioEngine
import com.syncbeat.app.shizuku.AudioCaptureUserService
import com.syncbeat.app.shizuku.IAudioCaptureCallback
import com.syncbeat.app.shizuku.IAudioCaptureService
import com.syncbeat.app.ui.DiagnosticsLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

enum class ShizukuStatus(val label: String) {
    NOT_RUNNING("Not Running"),
    PERMISSION_NEEDED("Permission Needed"),
    READY("Ready"),
}

enum class SessionMode(val label: String) {
    IDLE("Idle"),
    CAPTURING("Capturing (150 ms delay)"),
    TEST_BEAT("Test Beat (120 BPM)"),
}

data class ServiceSessionState(
    val shizukuStatus: ShizukuStatus = ShizukuStatus.NOT_RUNNING,
    val shizukuUid: Int? = null,
    val userServiceConnected: Boolean = false,
    val sessionMode: SessionMode = SessionMode.IDLE,
    val isBusyStarting: Boolean = false,
    val wakeLockHeld: Boolean = false,
    val statusSummary: String = "Idle",
    val rmsAmplitude: Double = 0.0,
    val rmsDb: Double = -96.0,
    val totalFrames: Long = 0L,
    val nonZeroFrames: Long = 0L,
    val elapsedMs: Long = 0L,
    val bufferFillMs: Double = 0.0,
    val xRunCount: Long = 0L,
    val oboeSampleRate: Long = 0L,
    val oboeFramesPerBurst: Long = 0L,
    val overflowDroppedFrames: Long = 0L,
    val reprimeCount: Long = 0L,
    val trimCount: Long = 0L,
    val isPrimed: Boolean = false,
    val streamInfo: String = "Idle",
    val lastErrorCode: Long = 0L,
    val logs: List<String> = emptyList(),
)

/**
 * Foreground Service (mediaPlayback) owning active Shizuku pipe capture,
 * the C++ Oboe delayed playback / 120 BPM test beat engine, PARTIAL_WAKE_LOCK,
 * and diagnostic logs so active sessions survive screen lock and app switching.
 */
class SyncBeatService : Service() {

    inner class LocalBinder : Binder() {
        fun getService(): SyncBeatService = this@SyncBeatService
    }

    private val localBinder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val diagnosticsLog = DiagnosticsLog()
    private val listenersRegistered = AtomicBoolean(false)
    private val userServiceBound = AtomicBoolean(false)
    private val sessionGeneration = AtomicLong(0L)
    private val stopInProgress = AtomicBoolean(false)

    @Volatile
    private var captureService: IAudioCaptureService? = null

    @Volatile
    private var pendingCapturePackages: Array<String>? = null

    @Volatile
    private var pendingCaptureGeneration: Long = -1L

    private var telemetryJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private lateinit var userServiceArgs: Shizuku.UserServiceArgs

    private val _state = MutableStateFlow(ServiceSessionState())
    val state: StateFlow<ServiceSessionState> = _state.asStateFlow()

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        appendAppLog("Shizuku binder received")
        refreshShizukuState()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        appendAppLog("Shizuku binder died")
        captureService = null
        userServiceBound.set(false)
        pendingCapturePackages = null
        pendingCaptureGeneration = -1L
        val wasCapturing = _state.value.sessionMode == SessionMode.CAPTURING || _state.value.isBusyStarting
        _state.update {
            it.copy(
                shizukuStatus = ShizukuStatus.NOT_RUNNING,
                shizukuUid = null,
                userServiceConnected = false,
            )
        }
        if (wasCapturing) {
            stopSession(reason = "Shizuku binder died", stopSelfAfter = true, notifyUserService = false)
        }
    }

    private val permissionResultListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == SHIZUKU_PERMISSION_REQUEST_CODE) {
                val granted = grantResult == PackageManager.PERMISSION_GRANTED
                appendAppLog("Shizuku permission result: granted=$granted (code=$grantResult)")
                refreshShizukuState()
            }
        }

    private val captureCallback = object : IAudioCaptureCallback.Stub() {
        override fun onLog(message: String?) {
            if (!message.isNullOrBlank()) {
                val updated = diagnosticsLog.appendRaw(message)
                _state.update { it.copy(logs = updated) }
            }
        }

        override fun onStateChanged(capturing: Boolean, summary: String?) {
            val current = _state.value
            val summaryText = summary ?: if (capturing) "Capturing" else "Stopped"
            if (capturing) {
                if (current.sessionMode == SessionMode.CAPTURING || current.isBusyStarting) {
                    _state.update {
                        it.copy(
                            sessionMode = SessionMode.CAPTURING,
                            isBusyStarting = false,
                            statusSummary = summaryText,
                        )
                    }
                    updateNotification(
                        title = "SyncBeat · 150 ms Delay",
                        text = summaryText,
                    )
                }
            } else if (current.sessionMode == SessionMode.CAPTURING || current.isBusyStarting) {
                appendAppLog("Capture service reported stopped: $summaryText")
                stopSession(reason = summaryText, stopSelfAfter = true, notifyUserService = false)
            }
        }
    }

    private val userServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            if (service == null || !service.pingBinder()) {
                appendAppLog("ERROR: UserService connected with null/dead IBinder")
                _state.update { it.copy(userServiceConnected = false) }
                if (pendingCapturePackages != null) {
                    stopSession(reason = "UserService binder invalid", stopSelfAfter = true, notifyUserService = false)
                }
                return
            }

            captureService = IAudioCaptureService.Stub.asInterface(service)
            userServiceBound.set(true)
            appendAppLog("UserService connected: ${name?.flattenToShortString() ?: "unknown"}")
            _state.update { it.copy(userServiceConnected = true) }

            val packages = pendingCapturePackages
            val gen = pendingCaptureGeneration
            if (packages != null && gen == sessionGeneration.get()) {
                pendingCapturePackages = null
                pendingCaptureGeneration = -1L
                launchPipeCapture(gen, packages)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            appendAppLog("UserService disconnected: ${name?.flattenToShortString() ?: "unknown"}")
            captureService = null
            userServiceBound.set(false)
            val wasCapturing = _state.value.sessionMode == SessionMode.CAPTURING || _state.value.isBusyStarting
            _state.update { it.copy(userServiceConnected = false) }
            if (wasCapturing) {
                stopSession(reason = "UserService disconnected", stopSelfAfter = true, notifyUserService = false)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        userServiceArgs = Shizuku.UserServiceArgs(
            ComponentName(this, AudioCaptureUserService::class.java),
        )
            .daemon(false)
            .processNameSuffix("audio_capture")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)

        val powerManager = getSystemService(PowerManager::class.java)
        wakeLock = powerManager?.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            WAKE_LOCK_TAG,
        )?.apply {
            setReferenceCounted(false)
        }

        createNotificationChannel()
        appendAppLog(
            "SyncBeat v${BuildConfig.VERSION_NAME} (code ${BuildConfig.VERSION_CODE}) ready " +
                "(SDK ${Build.VERSION.SDK_INT}, ${Build.MANUFACTURER} ${Build.MODEL})",
        )
        registerShizukuListeners()
        refreshShizukuState()
    }

    override fun onBind(intent: Intent?): IBinder = localBinder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_CAPTURE -> {
                val packages = intent.getStringArrayExtra(EXTRA_PACKAGE_NAMES)
                    ?.filter { it.isNotBlank() }
                    ?.toTypedArray()
                    ?: emptyArray()
                // Promote synchronously so Android 14/15 never throws ForegroundServiceDidNotStartInTimeException.
                promoteToForeground(
                    title = "SyncBeat · Starting Capture",
                    text = "Preparing 48 kHz stereo loopback...",
                )
                startCaptureSession(packages)
            }

            ACTION_START_TEST_BEAT -> {
                promoteToForeground(
                    title = "SyncBeat · 120 BPM Test Beat",
                    text = "3 ms Hann-windowed 1.5 kHz click every 500 ms",
                )
                startTestBeatSession()
            }

            ACTION_STOP -> {
                stopSession(reason = "Stop requested", stopSelfAfter = true, notifyUserService = true)
            }
        }
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        appendAppLog("Task swiped away; tearing down immediately")
        teardownSynchronously(reason = "App swiped away")
        unbindUserServiceSafely()
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        teardownSynchronously(reason = "Service destroyed")
        unbindUserServiceSafely()
        unregisterShizukuListeners()
        serviceScope.cancel()
        super.onDestroy()
    }

    fun appendAppLog(message: String) {
        Log.i(TAG, message)
        val updated = diagnosticsLog.appendApp(message)
        _state.update { it.copy(logs = updated) }
    }

    fun clearLog() {
        _state.update { it.copy(logs = diagnosticsLog.clear()) }
        appendAppLog("Log cleared")
    }

    fun refreshShizukuState() {
        val alive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!alive) {
            _state.update {
                it.copy(
                    shizukuStatus = ShizukuStatus.NOT_RUNNING,
                    shizukuUid = null,
                    userServiceConnected = false,
                )
            }
            return
        }

        if (Shizuku.isPreV11()) {
            appendAppLog("ERROR: Shizuku pre-v11 is unsupported")
            _state.update {
                it.copy(
                    shizukuStatus = ShizukuStatus.NOT_RUNNING,
                    shizukuUid = null,
                    statusSummary = "Shizuku v11+ required",
                )
            }
            return
        }

        val uid = try {
            Shizuku.getUid()
        } catch (t: Throwable) {
            appendAppLog("WARN: Shizuku.getUid() failed: ${t.message}")
            null
        }

        val granted = try {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (t: Throwable) {
            appendAppLog("WARN: Shizuku.checkSelfPermission() failed: ${t.message}")
            false
        }

        val status = if (granted) ShizukuStatus.READY else ShizukuStatus.PERMISSION_NEEDED
        appendAppLog("Shizuku status: ${status.label} (uid=${uid ?: "?"})")
        _state.update {
            it.copy(
                shizukuStatus = status,
                shizukuUid = uid,
            )
        }
    }

    fun requestShizukuPermission() {
        val alive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!alive) {
            appendAppLog("Cannot request permission: Shizuku is not running")
            refreshShizukuState()
            return
        }
        if (Shizuku.isPreV11()) {
            appendAppLog("Cannot request permission: Shizuku pre-v11 is unsupported")
            return
        }
        try {
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                appendAppLog("Shizuku permission already granted")
                refreshShizukuState()
                return
            }
            if (Shizuku.shouldShowRequestPermissionRationale()) {
                appendAppLog(
                    "Shizuku permission was previously denied permanently; authorize SyncBeat in the Shizuku app.",
                )
            }
            appendAppLog("Requesting Shizuku permission...")
            Shizuku.requestPermission(SHIZUKU_PERMISSION_REQUEST_CODE)
        } catch (t: Throwable) {
            appendAppLog("ERROR requesting Shizuku permission:\n${Log.getStackTraceString(t)}")
        }
    }

    private fun startCaptureSession(packages: Array<String>) {
        if (packages.isEmpty()) {
            appendAppLog("Start blocked: no target apps selected")
            stopSession(reason = "No target apps selected", stopSelfAfter = true, notifyUserService = true)
            return
        }

        refreshShizukuState()
        if (_state.value.shizukuStatus != ShizukuStatus.READY) {
            appendAppLog("Start blocked: Shizuku status is ${_state.value.shizukuStatus.label}")
            stopSession(reason = "Shizuku not ready", stopSelfAfter = true, notifyUserService = false)
            return
        }

        val gen = sessionGeneration.incrementAndGet()
        pendingCapturePackages = null
        pendingCaptureGeneration = -1L
        telemetryJob?.cancel()
        telemetryJob = null

        stopNativeQuietly()
        acquireWakeLock()

        _state.update {
            it.copy(
                sessionMode = SessionMode.IDLE,
                isBusyStarting = true,
                rmsAmplitude = 0.0,
                rmsDb = -96.0,
                totalFrames = 0L,
                nonZeroFrames = 0L,
                elapsedMs = 0L,
                bufferFillMs = 0.0,
                xRunCount = 0L,
                overflowDroppedFrames = 0L,
                reprimeCount = 0L,
                trimCount = 0L,
                isPrimed = false,
                lastErrorCode = 0L,
                statusSummary = "Binding Shizuku UserService...",
            )
        }

        val current = captureService
        if (current != null && runCatching { current.asBinder().pingBinder() }.getOrDefault(false)) {
            launchPipeCapture(gen, packages)
            return
        }

        pendingCapturePackages = packages
        pendingCaptureGeneration = gen
        appendAppLog("Binding AudioCaptureUserService (daemon=false, version=${BuildConfig.VERSION_CODE})...")
        try {
            Shizuku.bindUserService(userServiceArgs, userServiceConnection)
            userServiceBound.set(true)
        } catch (t: Throwable) {
            pendingCapturePackages = null
            pendingCaptureGeneration = -1L
            userServiceBound.set(false)
            appendAppLog("ERROR binding UserService:\n${Log.getStackTraceString(t)}")
            stopSession(
                reason = "Bind failed: ${t.javaClass.simpleName}",
                stopSelfAfter = true,
                notifyUserService = false,
            )
        }
    }

    private fun launchPipeCapture(gen: Long, packages: Array<String>) {
        serviceScope.launch {
            if (sessionGeneration.get() != gen) return@launch

            val service = captureService ?: run {
                appendAppLog("ERROR: captureService missing when launching pipe capture")
                stopSession(reason = "Service unavailable", stopSelfAfter = true, notifyUserService = false)
                return@launch
            }

            val pipe = try {
                ParcelFileDescriptor.createPipe()
            } catch (t: Throwable) {
                appendAppLog("ERROR creating PCM pipe:\n${Log.getStackTraceString(t)}")
                stopSession(reason = "Pipe creation failed", stopSelfAfter = true, notifyUserService = false)
                return@launch
            }

            val readPfd = pipe[0]
            val writePfd = pipe[1]
            var readFdTransferred = false
            var nativeStarted = false

            try {
                _state.update {
                    it.copy(
                        sessionMode = SessionMode.CAPTURING,
                        isBusyStarting = true,
                        statusSummary = "Registering AudioPolicy (48 kHz stereo -> pipe)...",
                    )
                }

                // Start Shizuku AudioPolicy + AudioRecord BEFORE opening Oboe so AudioFlinger's
                // dynamic loopback route change does not invalidate our AAudio stream (-899).
                appendAppLog(
                    "Invoking startCapture(${packages.joinToString()}, 48 kHz stereo, pipe write fd)",
                )
                try {
                    service.startCapture(packages, writePfd, captureCallback)
                } finally {
                    // Immediately close the app's local copy of the write end so EOF / EPIPE
                    // propagates as soon as UserService stops or crashes.
                    runCatching { writePfd.close() }
                }

                if (sessionGeneration.get() != gen) {
                    return@launch
                }

                val isUserServiceCapturing = runCatching { service.isCapturing }.getOrDefault(false)
                if (!isUserServiceCapturing) {
                    appendAppLog("Capture service did not enter capturing state; aborting Oboe open")
                    stopSession(
                        reason = "Capture failed to start",
                        stopSelfAfter = true,
                        notifyUserService = false,
                    )
                    return@launch
                }

                // Let AudioFlinger finish dynamic AudioPolicy route reconfiguration before opening AAudio.
                // Kernel pipe holds ~341 ms (64 KB), so 100 ms uses ~19 KB with ample headroom.
                appendAppLog("Waiting ${CAPTURE_ROUTE_SETTLE_MS}ms for AudioPolicy route to settle before opening Oboe...")
                delay(CAPTURE_ROUTE_SETTLE_MS)

                if (sessionGeneration.get() != gen) {
                    return@launch
                }

                val readFd = readPfd.detachFd()
                readFdTransferred = true
                val openCode = try {
                    NativeAudioEngine.startCapturePlayback(readFd)
                } catch (t: Throwable) {
                    runCatching { ParcelFileDescriptor.adoptFd(readFd).close() }
                    appendAppLog("ERROR loading/starting NativeAudioEngine:\n${Log.getStackTraceString(t)}")
                    stopSession(
                        reason = "Native engine error: ${t.javaClass.simpleName}",
                        stopSelfAfter = true,
                        notifyUserService = true,
                    )
                    return@launch
                }

                if (openCode != 0) {
                    appendAppLog("ERROR: Oboe openStream failed with code=$openCode")
                    stopSession(
                        reason = "Oboe open failed ($openCode)",
                        stopSelfAfter = true,
                        notifyUserService = true,
                    )
                    return@launch
                }
                nativeStarted = true

                if (sessionGeneration.get() != gen) {
                    NativeAudioEngine.stop()
                    return@launch
                }

                val streamInfo = NativeAudioEngine.getStreamInfo()
                appendAppLog("Oboe capture sink opened: $streamInfo")
                _state.update {
                    it.copy(
                        sessionMode = SessionMode.CAPTURING,
                        isBusyStarting = false,
                        streamInfo = streamInfo,
                    )
                }

                updateNotification(
                    title = "SyncBeat · 150 ms Delay",
                    text = "Capturing ${packages.size} app(s) @ 48 kHz stereo",
                )
                startTelemetryLoop(gen, SessionMode.CAPTURING)
            } catch (t: Throwable) {
                appendAppLog("ERROR during pipe capture start:\n${Log.getStackTraceString(t)}")
                if (nativeStarted) {
                    runCatching { NativeAudioEngine.stop() }
                }
                if (sessionGeneration.get() == gen) {
                    stopSession(
                        reason = "Start failed: ${t.javaClass.simpleName}",
                        stopSelfAfter = true,
                        notifyUserService = true,
                    )
                }
            } finally {
                if (!readFdTransferred) {
                    runCatching { readPfd.close() }
                }
            }
        }
    }

    private fun startTestBeatSession() {
        val gen = sessionGeneration.incrementAndGet()
        pendingCapturePackages = null
        pendingCaptureGeneration = -1L
        telemetryJob?.cancel()
        telemetryJob = null

        val wasCapturing = _state.value.sessionMode == SessionMode.CAPTURING || _state.value.isBusyStarting
        stopNativeQuietly()
        if (wasCapturing) {
            appendAppLog("Stopping active capture before starting Test Beat")
            notifyUserServiceStopIfActive()
        }

        acquireWakeLock()
        _state.update {
            it.copy(
                sessionMode = SessionMode.IDLE,
                isBusyStarting = true,
                rmsAmplitude = 0.0,
                rmsDb = -96.0,
                totalFrames = 0L,
                nonZeroFrames = 0L,
                elapsedMs = 0L,
                bufferFillMs = 0.0,
                xRunCount = 0L,
                overflowDroppedFrames = 0L,
                reprimeCount = 0L,
                trimCount = 0L,
                isPrimed = false,
                lastErrorCode = 0L,
                statusSummary = "Starting 120 BPM Test Beat...",
            )
        }

        serviceScope.launch {
            if (sessionGeneration.get() != gen) return@launch

            val openCode = try {
                NativeAudioEngine.startTestBeat()
            } catch (t: Throwable) {
                appendAppLog("ERROR starting native Test Beat:\n${Log.getStackTraceString(t)}")
                stopSession(
                    reason = "Native error: ${t.javaClass.simpleName}",
                    stopSelfAfter = true,
                    notifyUserService = false,
                )
                return@launch
            }

            if (openCode != 0) {
                appendAppLog("ERROR: Oboe Test Beat openStream failed with code=$openCode")
                stopSession(
                    reason = "Oboe open failed ($openCode)",
                    stopSelfAfter = true,
                    notifyUserService = false,
                )
                return@launch
            }

            val streamInfo = NativeAudioEngine.getStreamInfo()
            appendAppLog("Test Beat started (120 BPM, 3 ms Hann 1.5 kHz): $streamInfo")

            if (sessionGeneration.get() != gen) {
                NativeAudioEngine.stop()
                return@launch
            }

            _state.update {
                it.copy(
                    sessionMode = SessionMode.TEST_BEAT,
                    isBusyStarting = false,
                    streamInfo = streamInfo,
                    statusSummary = "Test Beat active (120 BPM · 3 ms 1.5 kHz click)",
                )
            }
            updateNotification(
                title = "SyncBeat · 120 BPM Test Beat",
                text = "3 ms Hann-windowed 1.5 kHz click every 500 ms",
            )
            startTelemetryLoop(gen, SessionMode.TEST_BEAT)
        }
    }

    private fun startTelemetryLoop(gen: Long, expectedMode: SessionMode) {
        telemetryJob?.cancel()
        telemetryJob = serviceScope.launch {
            val doubles = DoubleArray(NativeAudioEngine.TELEMETRY_DOUBLES_SIZE)
            val longs = LongArray(NativeAudioEngine.TELEMETRY_LONGS_SIZE)
            var lastLogElapsedMs = 0L
            var reopenAttempts = 0
            var lastDisconnectElapsedMs = -1L

            while (isActive && sessionGeneration.get() == gen) {
                val flags = try {
                    NativeAudioEngine.fillTelemetry(doubles, longs)
                } catch (_: Throwable) {
                    break
                }

                val rmsAmp = doubles[0]
                val rmsDb = doubles[1]
                val totalFrames = longs[0]
                val nonZeroFrames = longs[1]
                val elapsedMs = longs[2]
                val fillFrames = longs[3]
                val xRuns = longs[4]
                val sampleRate = longs[5]
                val burst = longs[6]
                val drops = longs[7]
                val reprimes = longs[8]
                val trims = longs[9]
                val lastError = longs[10]

                val isPrimed = (flags and NativeAudioEngine.FLAG_PRIMED) != 0
                val pipeEnded = (flags and NativeAudioEngine.FLAG_PIPE_ENDED) != 0
                val disconnected = (flags and NativeAudioEngine.FLAG_STREAM_DISCONNECTED) != 0
                val bufferFillMs = fillFrames * 1000.0 / INPUT_SAMPLE_RATE

                if (!disconnected && reopenAttempts > 0 && lastDisconnectElapsedMs >= 0L &&
                    elapsedMs - lastDisconnectElapsedMs >= OBOE_HEALTHY_RESET_MS
                ) {
                    reopenAttempts = 0
                    lastDisconnectElapsedMs = -1L
                }

                _state.update {
                    if (sessionGeneration.get() != gen) {
                        it
                    } else {
                        it.copy(
                            rmsAmplitude = rmsAmp,
                            rmsDb = rmsDb,
                            totalFrames = totalFrames,
                            nonZeroFrames = nonZeroFrames,
                            elapsedMs = elapsedMs,
                            bufferFillMs = bufferFillMs,
                            xRunCount = xRuns,
                            oboeSampleRate = sampleRate,
                            oboeFramesPerBurst = burst,
                            overflowDroppedFrames = drops,
                            reprimeCount = reprimes,
                            trimCount = trims,
                            isPrimed = isPrimed,
                            lastErrorCode = lastError,
                        )
                    }
                }

                if (elapsedMs - lastLogElapsedMs >= TELEMETRY_LOG_INTERVAL_MS) {
                    lastLogElapsedMs = elapsedMs
                    appendAppLog(
                        String.format(
                            Locale.US,
                            "Oboe stats: mode=%s fill=%.1fms primed=%s xruns=%d rate=%d burst=%d " +
                                "reprime=%d trim=%d drops=%d rms=%.4f (%.1f dB) nonZero=%d/%d",
                            expectedMode.name,
                            bufferFillMs,
                            isPrimed,
                            xRuns,
                            sampleRate,
                            burst,
                            reprimes,
                            trims,
                            drops,
                            rmsAmp,
                            rmsDb,
                            nonZeroFrames,
                            totalFrames,
                        ),
                    )
                }

                if (expectedMode == SessionMode.CAPTURING && pipeEnded) {
                    appendAppLog("PCM pipe ended (EOF); tearing down session")
                    stopSession(
                        reason = "PCM pipe closed",
                        stopSelfAfter = true,
                        notifyUserService = true,
                    )
                    break
                }

                if (disconnected) {
                    if (expectedMode == SessionMode.CAPTURING &&
                        lastError == OBOE_ERROR_DISCONNECTED &&
                        reopenAttempts < MAX_OBOE_REOPENS
                    ) {
                        reopenAttempts += 1
                        lastDisconnectElapsedMs = elapsedMs
                        appendAppLog(
                            "WARN: Oboe stream disconnected (code=$lastError); " +
                                "reopening stream (attempt $reopenAttempts/$MAX_OBOE_REOPENS)...",
                        )
                        delay(OBOE_REOPEN_BACKOFF_MS)
                        if (!isActive || sessionGeneration.get() != gen) break

                        val reopenCode = try {
                            NativeAudioEngine.reopenOutputStream()
                        } catch (t: Throwable) {
                            appendAppLog("ERROR reopening Oboe stream:\n${Log.getStackTraceString(t)}")
                            -1
                        }
                        if (reopenCode == 0) {
                            val newInfo = NativeAudioEngine.getStreamInfo()
                            appendAppLog("Oboe stream reopened (attempt $reopenAttempts/$MAX_OBOE_REOPENS): $newInfo")
                            _state.update {
                                if (sessionGeneration.get() == gen) it.copy(streamInfo = newInfo) else it
                            }
                            continue
                        } else {
                            appendAppLog(
                                "ERROR: Oboe reopen failed (attempt $reopenAttempts/$MAX_OBOE_REOPENS, code=$reopenCode)",
                            )
                        }
                    }

                    appendAppLog("WARN: Oboe stream disconnected (code=$lastError); tearing down session")
                    stopSession(
                        reason = "Oboe disconnected ($lastError)",
                        stopSelfAfter = true,
                        notifyUserService = expectedMode == SessionMode.CAPTURING,
                    )
                    break
                }

                delay(TELEMETRY_POLL_INTERVAL_MS)
            }
        }
    }

    private fun stopSession(reason: String, stopSelfAfter: Boolean, notifyUserService: Boolean) {
        if (!stopInProgress.compareAndSet(false, true)) return
        val stopGen = sessionGeneration.incrementAndGet()
        pendingCapturePackages = null
        pendingCaptureGeneration = -1L
        telemetryJob?.cancel()
        telemetryJob = null

        val wasActive = _state.value.sessionMode != SessionMode.IDLE || _state.value.isBusyStarting
        // Close POSIX read fd and stop Oboe first so any blocked UserService writer receives EPIPE immediately.
        stopNativeQuietly()

        _state.update {
            it.copy(
                sessionMode = SessionMode.IDLE,
                isBusyStarting = false,
                isPrimed = false,
                bufferFillMs = 0.0,
                oboeSampleRate = 0L,
                oboeFramesPerBurst = 0L,
                streamInfo = "Idle",
                statusSummary = "Stopped ($reason)",
            )
        }

        if (wasActive) {
            appendAppLog("Session stopped: $reason")
        }

        releaseWakeLock()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)

        if (notifyUserService) {
            serviceScope.launch {
                try {
                    notifyUserServiceStopBlocking()
                } finally {
                    stopInProgress.set(false)
                    if (stopSelfAfter && sessionGeneration.get() == stopGen) {
                        stopSelf()
                    }
                }
            }
        } else {
            stopInProgress.set(false)
            if (stopSelfAfter && sessionGeneration.get() == stopGen) {
                stopSelf()
            }
        }
    }

    private fun teardownSynchronously(reason: String) {
        sessionGeneration.incrementAndGet()
        pendingCapturePackages = null
        pendingCaptureGeneration = -1L
        telemetryJob?.cancel()
        telemetryJob = null

        stopNativeQuietly()
        notifyUserServiceStopBlocking()
        releaseWakeLock()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)

        _state.update {
            it.copy(
                sessionMode = SessionMode.IDLE,
                isBusyStarting = false,
                isPrimed = false,
                bufferFillMs = 0.0,
                streamInfo = "Idle",
                statusSummary = "Stopped ($reason)",
            )
        }
    }

    private fun notifyUserServiceStopIfActive() {
        val service = captureService ?: return
        if (!runCatching { service.asBinder().pingBinder() }.getOrDefault(false)) return
        serviceScope.launch {
            runCatching { service.stopCapture() }
                .onFailure { Log.w(TAG, "stopCapture IPC failed", it) }
        }
    }

    private fun notifyUserServiceStopBlocking() {
        val service = captureService ?: return
        try {
            if (service.asBinder().pingBinder()) {
                service.stopCapture()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "stopCapture during teardown failed", t)
        }
    }

    private fun stopNativeQuietly() {
        try {
            NativeAudioEngine.stop()
        } catch (_: UnsatisfiedLinkError) {
            // Native library not loaded yet (no session started).
        } catch (t: Throwable) {
            Log.w(TAG, "NativeAudioEngine.stop() failed", t)
        }
    }

    private fun acquireWakeLock() {
        val lock = wakeLock ?: return
        try {
            if (!lock.isHeld) {
                lock.acquire()
                appendAppLog("Acquired PARTIAL_WAKE_LOCK ($WAKE_LOCK_TAG)")
            }
            _state.update { it.copy(wakeLockHeld = lock.isHeld) }
        } catch (t: Throwable) {
            appendAppLog("WARN: Failed to acquire WakeLock: ${t.message}")
        }
    }

    private fun releaseWakeLock() {
        val lock = wakeLock ?: return
        try {
            if (lock.isHeld) {
                lock.release()
                appendAppLog("Released PARTIAL_WAKE_LOCK")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to release WakeLock", t)
        } finally {
            _state.update { it.copy(wakeLockHeld = false) }
        }
    }

    private fun registerShizukuListeners() {
        if (!listenersRegistered.compareAndSet(false, true)) return
        try {
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
            Shizuku.addBinderDeadListener(binderDeadListener)
            Shizuku.addRequestPermissionResultListener(permissionResultListener)
        } catch (t: Throwable) {
            appendAppLog("ERROR registering Shizuku listeners:\n${Log.getStackTraceString(t)}")
        }
    }

    private fun unregisterShizukuListeners() {
        if (!listenersRegistered.compareAndSet(true, false)) return
        try {
            Shizuku.removeBinderReceivedListener(binderReceivedListener)
            Shizuku.removeBinderDeadListener(binderDeadListener)
            Shizuku.removeRequestPermissionResultListener(permissionResultListener)
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to remove Shizuku listeners", t)
        }
    }

    private fun unbindUserServiceSafely() {
        captureService = null
        if (userServiceBound.getAndSet(false)) {
            try {
                Shizuku.unbindUserService(userServiceArgs, userServiceConnection, true)
            } catch (t: Throwable) {
                Log.w(TAG, "unbindUserService failed", t)
            }
        }
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.notification_channel_description)
            setShowBadge(false)
            setSound(null, null)
        }
        manager.createNotificationChannel(channel)
    }

    private fun promoteToForeground(title: String, text: String) {
        val notification = buildNotification(title, text)
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
        )
    }

    private fun updateNotification(title: String, text: String) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.notify(NOTIFICATION_ID, buildNotification(title, text))
    }

    private fun buildNotification(title: String, text: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPendingIntent = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val stopIntent = Intent(this, SyncBeatService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_syncbeat)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openPendingIntent)
            .setDeleteIntent(stopPendingIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(
                0,
                getString(R.string.notification_action_stop),
                stopPendingIntent,
            )
            .build()
    }

    companion object {
        private const val TAG = "SyncBeatService"
        private const val NOTIFICATION_CHANNEL_ID = "syncbeat_playback"
        private const val NOTIFICATION_ID = 2001
        private const val WAKE_LOCK_TAG = "SyncBeat::PlaybackWakeLock"
        private const val SHIZUKU_PERMISSION_REQUEST_CODE = 1001
        private const val TELEMETRY_POLL_INTERVAL_MS = 50L
        private const val TELEMETRY_LOG_INTERVAL_MS = 2_000L
        private const val INPUT_SAMPLE_RATE = 48_000.0
        private const val CAPTURE_ROUTE_SETTLE_MS = 100L
        private const val OBOE_ERROR_DISCONNECTED = -899L
        private const val MAX_OBOE_REOPENS = 3
        private const val OBOE_REOPEN_BACKOFF_MS = 150L
        private const val OBOE_HEALTHY_RESET_MS = 5_000L

        const val ACTION_START_CAPTURE = "com.syncbeat.app.action.START_CAPTURE"
        const val ACTION_START_TEST_BEAT = "com.syncbeat.app.action.START_TEST_BEAT"
        const val ACTION_STOP = "com.syncbeat.app.action.STOP"
        const val EXTRA_PACKAGE_NAMES = "com.syncbeat.app.extra.PACKAGE_NAMES"

        fun createStartCaptureIntent(context: Context, packages: Array<String>): Intent =
            Intent(context, SyncBeatService::class.java).apply {
                action = ACTION_START_CAPTURE
                putExtra(EXTRA_PACKAGE_NAMES, packages)
            }

        fun createStartTestBeatIntent(context: Context): Intent =
            Intent(context, SyncBeatService::class.java).apply {
                action = ACTION_START_TEST_BEAT
            }

        fun createStopIntent(context: Context): Intent =
            Intent(context, SyncBeatService::class.java).apply {
                action = ACTION_STOP
            }
    }
}
