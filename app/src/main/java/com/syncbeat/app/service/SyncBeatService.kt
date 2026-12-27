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
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.syncbeat.app.BuildConfig
import com.syncbeat.app.MainActivity
import com.syncbeat.app.R
import com.syncbeat.app.audio.NativeAudioEngine
import com.syncbeat.app.data.DeviceRole
import com.syncbeat.app.data.SyncBeatPrefs
import com.syncbeat.app.net.ClientControlConnection
import com.syncbeat.app.net.ClientPeerInfo
import com.syncbeat.app.net.ControlProtocol
import com.syncbeat.app.net.DiscoveredHost
import com.syncbeat.app.net.HostControlServer
import com.syncbeat.app.net.HostSessionInfo
import com.syncbeat.app.net.NetworkUtils
import com.syncbeat.app.net.NsdHelper
import com.syncbeat.app.shizuku.AudioCaptureUserService
import com.syncbeat.app.shizuku.IAudioCaptureCallback
import com.syncbeat.app.shizuku.IAudioCaptureService
import com.syncbeat.app.shizuku.TargetApps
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
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

enum class ShizukuStatus(val label: String) {
    NOT_RUNNING("Not Running"),
    PERMISSION_NEEDED("Permission Needed"),
    READY("Ready"),
}

enum class SessionMode(val label: String) {
    IDLE("Idle"),
    CAPTURING("Capturing (180 ms delay)"),
    TEST_BEAT("Test Beat (120 BPM)"),
    CLIENT_PLAYING("Client Playback (180 ms)"),
}

enum class ConnectionState(val label: String) {
    DISCONNECTED("Disconnected"),
    LISTENING("Listening"),
    DISCOVERING("Discovering"),
    CONNECTING("Connecting..."),
    CONNECTED("Connected"),
}

data class ServiceSessionState(
    val deviceRole: DeviceRole = DeviceRole.HOST,
    val shizukuStatus: ShizukuStatus = ShizukuStatus.NOT_RUNNING,
    val shizukuUid: Int? = null,
    val userServiceConnected: Boolean = false,
    val sessionMode: SessionMode = SessionMode.IDLE,
    val isBusyStarting: Boolean = false,
    val connectionState: ConnectionState = ConnectionState.DISCONNECTED,
    val localLanIp: String? = null,
    val wifiGatewayIp: String? = null,
    val hostTcpPort: Int = 0,
    val peerIp: String? = null,
    val peerDevice: String? = null,
    val nsdStatus: String = "Off",
    val discoveredHosts: List<DiscoveredHost> = emptyList(),
    val clientStreamState: String = ControlProtocol.STATE_IDLE,
    val clientWifiBound: Boolean = false,
    val wakeLockHeld: Boolean = false,
    val wifiLowLatencyHeld: Boolean = false,
    val multicastLockHeld: Boolean = false,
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
    val activeSessionId: Int = 0,
    val packetsSent: Long = 0L,
    val packetsReceived: Long = 0L,
    val packetsMissingDetected: Long = 0L,
    val packetsRecoveredNack: Long = 0L,
    val packetsUnrecoveredDropped: Long = 0L,
    val nackRequests: Long = 0L,
    val nackPacketsResent: Long = 0L,
    val outOfOrderPackets: Long = 0L,
    val lateOrDuplicatePackets: Long = 0L,
    val udpSendErrors: Long = 0L,
    val jitterHeldPackets: Long = 0L,
    val clockLocked: Boolean = false,
    val minRttMs: Double = -1.0,
    val clockOffsetNs: Long = 0L,
    val clockSkewPpm: Double = 0.0,
    val clockSyncSamples: Long = 0L,
    val syncErrorMs: Double = 0.0,
    val resampleRatio: Double = 1.0,
    val coarseSnapCount: Long = 0L,
    val manualOffsetMs: Float = 0.0f,
    val dacTimestampValid: Boolean = false,
    val hostSyncRespSent: Long = 0L,
    val logs: List<String> = emptyList(),
)

/**
 * Foreground Service (mediaPlayback) owning:
 * - Host: Shizuku AudioPolicy pipe capture (unchanged Phase 1/2 setup), Oboe playback,
 *   TCP control server (:48210), NSD advertising, and C++ 5 ms UDP/NACK streaming (:48212).
 * - Client: Zero-Shizuku NSD discovery / hotspot gateway / manual IP pairing, Wi-Fi-bound
 *   TCP + UDP sockets (:48211), and C++ JitterBuffer + Oboe playback.
 * - One UI screen-off locks: PARTIAL_WAKE_LOCK + WIFI_MODE_FULL_LOW_LATENCY during active
 *   sessions, and MulticastLock strictly while NSD advertise/discover is active.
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
    private val isTearingDown = AtomicBoolean(false)
    private val uiVisible = AtomicBoolean(false)
    private val currentHostSessionId = AtomicInteger(0)

    @Volatile
    private var captureService: IAudioCaptureService? = null

    @Volatile
    private var pendingCapturePackages: Array<String>? = null

    @Volatile
    private var pendingCaptureGeneration: Long = -1L

    @Volatile
    private var connectedClient: ClientPeerInfo? = null

    @Volatile
    private var connectedHost: HostSessionInfo? = null

    @Volatile
    private var activeClientConnId: Long = -1L

    @Volatile
    private var expectedCaptureGen: Long = -1L

    @Volatile
    private var lastSentPeerStreamState: String = ControlProtocol.STATE_IDLE

    @Volatile
    private var networkCallbackRegistered = false

    @Volatile
    private var audioDeviceCallbackRegistered = false

    @Volatile
    private var externalOutputMonitorGen: Long = -1L

    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioDeviceLock = Any()
    private val knownExternalOutputIds = mutableSetOf<Int>()
    private val externalOutputAbortTriggered = AtomicBoolean(false)

    @Volatile
    private var lastLoggedShizukuKey: String? = null

    @Volatile
    private var lastBinderReceivedLogged = false

    private var telemetryJob: Job? = null
    private var clientSyncTelemetryJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var connectivityManager: ConnectivityManager? = null
    private var audioManager: AudioManager? = null

    private lateinit var prefs: SyncBeatPrefs
    private lateinit var userServiceArgs: Shizuku.UserServiceArgs
    private lateinit var nsdHelper: NsdHelper
    private lateinit var hostControlServer: HostControlServer
    private lateinit var clientControlConnection: ClientControlConnection

    private val _state = MutableStateFlow(ServiceSessionState())
    val state: StateFlow<ServiceSessionState> = _state.asStateFlow()

    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            val newDevice = synchronized(audioDeviceLock) {
                if (!audioDeviceCallbackRegistered) return
                var matched: AudioDeviceInfo? = null
                for (device in addedDevices) {
                    if (device.isSink && isExternalOutputType(device.type) && device.id !in knownExternalOutputIds) {
                        knownExternalOutputIds.add(device.id)
                        if (matched == null) {
                            matched = device
                        }
                    }
                }
                matched
            } ?: return

            triggerExternalOutputAutoStop(describeAudioDevice(newDevice))
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            synchronized(audioDeviceLock) {
                for (device in removedDevices) {
                    knownExternalOutputIds.remove(device.id)
                }
            }
        }
    }

    private val wifiNetworkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            refreshNetworkInfo()
        }

        override fun onLost(network: Network) {
            refreshNetworkInfo()
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            refreshNetworkInfo()
        }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        if (_state.value.deviceRole != DeviceRole.HOST) return@OnBinderReceivedListener
        if (!lastBinderReceivedLogged) {
            lastBinderReceivedLogged = true
            appendAppLog("Shizuku binder received")
        }
        refreshShizukuState(forceLog = false)
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        if (_state.value.deviceRole != DeviceRole.HOST) return@OnBinderDeadListener
        lastBinderReceivedLogged = false
        lastLoggedShizukuKey = null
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
            stopHostAudioSession(
                reason = "Shizuku binder died",
                stopSelfIfIdle = true,
                notifyUserService = false,
                notifyPeerStopped = true,
            )
        }
    }

    private val permissionResultListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (_state.value.deviceRole != DeviceRole.HOST) return@OnRequestPermissionResultListener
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
            val activeCapGen = expectedCaptureGen
            val isCurrentCapture = activeCapGen != -1L && sessionGeneration.get() == activeCapGen
            if (capturing) {
                if (isCurrentCapture && (current.sessionMode == SessionMode.CAPTURING || current.isBusyStarting)) {
                    _state.update {
                        it.copy(
                            sessionMode = SessionMode.CAPTURING,
                            isBusyStarting = false,
                            statusSummary = summaryText,
                        )
                    }
                    updateNotification(
                        title = "SyncBeat · 180 ms Delay",
                        text = summaryText,
                    )
                }
            } else if (isCurrentCapture) {
                appendAppLog("Capture service reported stopped: $summaryText")
                stopHostAudioSession(
                    reason = summaryText,
                    stopSelfIfIdle = true,
                    notifyUserService = false,
                    notifyPeerStopped = true,
                )
            }
        }
    }

    private val userServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            if (service == null || !service.pingBinder()) {
                appendAppLog("ERROR: UserService connected with null/dead IBinder")
                _state.update { it.copy(userServiceConnected = false) }
                if (pendingCapturePackages != null) {
                    stopHostAudioSession(
                        reason = "UserService binder invalid",
                        stopSelfIfIdle = true,
                        notifyUserService = false,
                        notifyPeerStopped = true,
                    )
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
                stopHostAudioSession(
                    reason = "UserService disconnected",
                    stopSelfIfIdle = true,
                    notifyUserService = false,
                    notifyPeerStopped = true,
                )
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = SyncBeatPrefs(this)
        val initialRole = prefs.deviceRole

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

        val wifiManager = applicationContext.getSystemService(WifiManager::class.java)
        wifiLock = wifiManager?.createWifiLock(
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY,
            WIFI_LOCK_TAG,
        )?.apply {
            setReferenceCounted(false)
        }
        multicastLock = wifiManager?.createMulticastLock(MULTICAST_LOCK_TAG)?.apply {
            setReferenceCounted(false)
        }

        nsdHelper = NsdHelper(
            context = this,
            onMulticastLockNeeded = ::setMulticastLockHeld,
            onLog = ::appendAppLog,
        )

        hostControlServer = HostControlServer(
            scope = serviceScope,
            onLog = ::appendAppLog,
            onClientAccepted = ::handleHostClientAccepted,
            onClientDisconnected = ::handleHostClientDisconnected,
        )

        clientControlConnection = ClientControlConnection(
            context = this,
            scope = serviceScope,
            onLog = ::appendAppLog,
            onConnected = ::handleClientConnected,
            onStreamState = ::handleClientStreamState,
            onDisconnected = ::handleClientDisconnected,
        )

        connectivityManager = getSystemService(ConnectivityManager::class.java)
        audioManager = getSystemService(AudioManager::class.java)
        registerWifiCallback()

        createNotificationChannel()
        val initialManualOffsetMs = prefs.manualOffsetMs
        runCatching { NativeAudioEngine.setManualOffsetMs(initialManualOffsetMs) }
        _state.update {
            it.copy(
                deviceRole = initialRole,
                manualOffsetMs = initialManualOffsetMs,
            )
        }
        appendAppLog(
            "SyncBeat v${BuildConfig.VERSION_NAME} (code ${BuildConfig.VERSION_CODE}) ready " +
                "[role=${initialRole.name}] (SDK ${Build.VERSION.SDK_INT}, ${Build.MANUFACTURER} ${Build.MODEL})",
        )
        refreshNetworkInfo()

        if (initialRole == DeviceRole.HOST) {
            registerShizukuListeners()
            refreshShizukuState(forceLog = false)
        } else {
            appendAppLog("Client mode active: Shizuku skipped")
        }
    }

    override fun onBind(intent: Intent?): IBinder = localBinder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        isTearingDown.set(false)
        when (intent?.action) {
            ACTION_START_CAPTURE -> {
                val packages = intent.getStringArrayExtra(EXTRA_PACKAGE_NAMES)
                    ?.map { it.trim() }
                    ?.filter { it.isNotEmpty() && it != TargetApps.SELF_PACKAGE && it != packageName }
                    ?.distinct()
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
                if (_state.value.deviceRole == DeviceRole.HOST) {
                    stopHostAudioSession(
                        reason = "Stop requested",
                        stopSelfIfIdle = true,
                        notifyUserService = true,
                        notifyPeerStopped = true,
                    )
                } else {
                    disconnectPeer(reason = "Stop requested")
                }
            }

            ACTION_CONNECT_CLIENT -> {
                val hostIp = intent.getStringExtra(EXTRA_HOST_IP)?.trim().orEmpty()
                val hostPort = intent.getIntExtra(EXTRA_HOST_PORT, ControlProtocol.DEFAULT_TCP_PORT)
                promoteToForeground(
                    title = "SyncBeat · Connecting",
                    text = "Connecting to $hostIp:$hostPort...",
                )
                startClientConnect(hostIp, hostPort)
            }

            ACTION_DISCONNECT -> {
                disconnectPeer(reason = "Disconnect requested")
            }
        }
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        appendAppLog("Task swiped away; tearing down immediately")
        isTearingDown.set(true)
        teardownSynchronously(reason = "App swiped away")
        unbindUserServiceSafely()
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        isTearingDown.set(true)
        teardownSynchronously(reason = "Service destroyed")
        unregisterExternalOutputMonitor()
        unregisterWifiCallback()
        unbindUserServiceSafely()
        unregisterShizukuListeners()
        nsdHelper.shutdown()
        serviceScope.cancel()
        super.onDestroy()
    }

    fun onUiVisibilityChanged(visible: Boolean) {
        uiVisible.set(visible)
        if (visible) {
            refreshNetworkInfo()
        }
        updatePairingActivity()
    }

    fun setDeviceRole(newRole: DeviceRole): Boolean {
        val s = _state.value
        if (s.deviceRole == newRole) return true
        val busy = s.sessionMode != SessionMode.IDLE ||
            s.isBusyStarting ||
            connectedClient != null ||
            connectedHost != null ||
            s.connectionState == ConnectionState.CONNECTING
        if (busy) {
            appendAppLog("Stop or Disconnect before switching role")
            return false
        }

        prefs.deviceRole = newRole
        nsdHelper.stopAdvertising()
        nsdHelper.stopDiscovery()
        hostControlServer.stop(blocking = false)
        clientControlConnection.disconnect(reason = "Role changed", blocking = false)
        stopHostUdpQuietly()
        closeClientUdpQuietly()

        _state.update {
            it.copy(
                deviceRole = newRole,
                connectionState = ConnectionState.DISCONNECTED,
                hostTcpPort = 0,
                peerIp = null,
                peerDevice = null,
                nsdStatus = "Off",
                discoveredHosts = emptyList(),
                clientStreamState = ControlProtocol.STATE_IDLE,
                clientWifiBound = false,
                statusSummary = "Idle",
                shizukuStatus = if (newRole == DeviceRole.HOST) it.shizukuStatus else ShizukuStatus.NOT_RUNNING,
                shizukuUid = if (newRole == DeviceRole.HOST) it.shizukuUid else null,
                userServiceConnected = if (newRole == DeviceRole.HOST) it.userServiceConnected else false,
            )
        }

        appendAppLog("Switched role to ${newRole.name}")
        if (newRole == DeviceRole.HOST) {
            registerShizukuListeners()
            refreshShizukuState(forceLog = false)
        } else {
            lastBinderReceivedLogged = false
            lastLoggedShizukuKey = null
            unregisterShizukuListeners()
            unbindUserServiceSafely()
        }
        refreshNetworkInfo()
        updatePairingActivity()
        return true
    }

    fun setManualOffsetMs(offsetMs: Float) {
        val clamped = offsetMs.coerceIn(SyncBeatPrefs.MIN_MANUAL_OFFSET_MS, SyncBeatPrefs.MAX_MANUAL_OFFSET_MS)
        prefs.manualOffsetMs = clamped
        runCatching { NativeAudioEngine.setManualOffsetMs(clamped) }
        _state.update { it.copy(manualOffsetMs = clamped) }
    }

    fun refreshNetworkInfo() {
        val lanIp = runCatching { NetworkUtils.getLocalLanIpv4(this) }.getOrNull()
        val gatewayIp = runCatching { NetworkUtils.getWifiGatewayIpv4(this) }.getOrNull()
        _state.update {
            it.copy(
                localLanIp = lanIp,
                wifiGatewayIp = gatewayIp,
            )
        }
    }

    fun restartPairingDiscovery() {
        refreshNetworkInfo()
        if (_state.value.deviceRole == DeviceRole.HOST) {
            if (connectedClient == null) {
                nsdHelper.stopAdvertising()
                updatePairingActivity()
            }
        } else {
            if (connectedHost == null && _state.value.connectionState != ConnectionState.CONNECTING) {
                nsdHelper.stopDiscovery()
                updatePairingActivity()
            }
        }
    }

    fun disconnectPeer(reason: String) {
        if (_state.value.deviceRole == DeviceRole.HOST) {
            val hadClient = connectedClient != null
            if (hadClient) {
                appendAppLog("Disconnecting Client ($reason)")
            }
            connectedClient = null
            lastSentPeerStreamState = ControlProtocol.STATE_IDLE
            hostControlServer.disconnectClient(reason = reason, blocking = false)
            clearHostUdpTargetQuietly()
            stopHostUdpQuietly()
            _state.update {
                it.copy(
                    connectionState = ConnectionState.DISCONNECTED,
                    peerIp = null,
                    peerDevice = null,
                    activeSessionId = 0,
                )
            }
            stopHostAudioSession(
                reason = reason,
                stopSelfIfIdle = !uiVisible.get(),
                notifyUserService = true,
                notifyPeerStopped = false,
            )
            updatePairingActivity()
        } else {
            handleClientTeardown(reason = reason, blocking = false)
        }
    }

    fun appendAppLog(message: String) {
        Log.i(TAG, message)
        val updated = diagnosticsLog.appendApp(message)
        _state.update { it.copy(logs = updated) }
    }

    fun clearLog() {
        lastLoggedShizukuKey = null
        lastBinderReceivedLogged = false
        _state.update { it.copy(logs = diagnosticsLog.clear()) }
        appendAppLog("Log cleared")
    }

    fun refreshShizukuState(forceLog: Boolean = false) {
        if (_state.value.deviceRole != DeviceRole.HOST) return

        val alive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!alive) {
            val statusKey = "${ShizukuStatus.NOT_RUNNING.name}:-1"
            if (forceLog || statusKey != lastLoggedShizukuKey) {
                lastLoggedShizukuKey = statusKey
                appendAppLog("Shizuku status: ${ShizukuStatus.NOT_RUNNING.label}")
            }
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
        val statusKey = "${status.name}:${uid ?: -1}"
        if (forceLog || statusKey != lastLoggedShizukuKey) {
            lastLoggedShizukuKey = statusKey
            appendAppLog("Shizuku status: ${status.label} (uid=${uid ?: "?"})")
        }
        _state.update {
            it.copy(
                shizukuStatus = status,
                shizukuUid = uid,
            )
        }
    }

    fun requestShizukuPermission() {
        if (_state.value.deviceRole != DeviceRole.HOST) return

        val alive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!alive) {
            appendAppLog("Cannot request permission: Shizuku is not running")
            refreshShizukuState(forceLog = true)
            return
        }
        if (Shizuku.isPreV11()) {
            appendAppLog("Cannot request permission: Shizuku pre-v11 is unsupported")
            return
        }
        try {
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                appendAppLog("Shizuku permission already granted")
                refreshShizukuState(forceLog = true)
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

    private fun updatePairingActivity() {
        if (isTearingDown.get()) return
        val role = _state.value.deviceRole
        if (role == DeviceRole.HOST) {
            nsdHelper.stopDiscovery()
            if (connectedClient != null) {
                nsdHelper.stopAdvertising()
                _state.update {
                    it.copy(
                        connectionState = ConnectionState.CONNECTED,
                        nsdStatus = "Paused (paired)",
                    )
                }
                return
            }

            if (uiVisible.get()) {
                serviceScope.launch {
                    if (isTearingDown.get() ||
                        _state.value.deviceRole != DeviceRole.HOST ||
                        !uiVisible.get() ||
                        connectedClient != null
                    ) {
                        return@launch
                    }
                    val port = hostControlServer.start(ControlProtocol.DEFAULT_TCP_PORT)
                    if (port > 0) {
                        _state.update {
                            it.copy(
                                connectionState = ConnectionState.LISTENING,
                                hostTcpPort = port,
                            )
                        }
                        if (connectedClient == null && uiVisible.get() && !isTearingDown.get()) {
                            nsdHelper.startAdvertising(port) { status ->
                                _state.update { it.copy(nsdStatus = status) }
                            }
                        }
                    } else {
                        appendAppLog("ERROR: Failed to bind Host TCP control server")
                        _state.update {
                            it.copy(
                                connectionState = ConnectionState.DISCONNECTED,
                                hostTcpPort = 0,
                                nsdStatus = "TCP bind failed",
                            )
                        }
                    }
                }
            } else {
                nsdHelper.stopAdvertising()
                _state.update {
                    it.copy(
                        connectionState = if (hostControlServer.isListening) {
                            ConnectionState.LISTENING
                        } else {
                            ConnectionState.DISCONNECTED
                        },
                        nsdStatus = "Paused (background)",
                    )
                }
            }
        } else {
            nsdHelper.stopAdvertising()
            if (connectedHost != null || _state.value.connectionState == ConnectionState.CONNECTING) {
                nsdHelper.stopDiscovery()
                return
            }

            if (uiVisible.get()) {
                val localIp = runCatching { NetworkUtils.getLocalLanIpv4(this) }.getOrNull()
                _state.update {
                    it.copy(
                        connectionState = ConnectionState.DISCOVERING,
                        localLanIp = localIp,
                    )
                }
                nsdHelper.startDiscovery(
                    localIp = localIp,
                    onHostsChanged = { hosts ->
                        _state.update { it.copy(discoveredHosts = hosts) }
                    },
                    onStatus = { status ->
                        _state.update { it.copy(nsdStatus = status) }
                    },
                )
            } else {
                nsdHelper.stopDiscovery()
                _state.update {
                    it.copy(
                        connectionState = ConnectionState.DISCONNECTED,
                        nsdStatus = "Paused (background)",
                    )
                }
            }
        }
    }

    private fun handleHostClientAccepted(peer: ClientPeerInfo): Pair<Int, Pair<String, Int>>? {
        if (isTearingDown.get() || _state.value.deviceRole != DeviceRole.HOST) return null

        val hostUdpPort = try {
            NativeAudioEngine.startHostUdp(ControlProtocol.DEFAULT_HOST_UDP_PORT)
        } catch (t: Throwable) {
            appendAppLog("ERROR starting Host UDP: ${t.javaClass.simpleName}: ${t.message}")
            return null
        }
        if (hostUdpPort <= 0) {
            appendAppLog("ERROR: Host UDP bind failed")
            return null
        }

        val activeMode = _state.value.sessionMode
        val activeSid = currentHostSessionId.get()
        val streamState = when (activeMode) {
            SessionMode.CAPTURING -> ControlProtocol.STATE_STARTED_CAPTURE
            SessionMode.TEST_BEAT -> ControlProtocol.STATE_STARTED_TEST_BEAT
            else -> ControlProtocol.STATE_IDLE
        }

        val okTarget = runCatching {
            NativeAudioEngine.setHostUdpTarget(activeSid, peer.clientIp, peer.clientUdpPort)
        }.getOrDefault(false)
        if (!okTarget) {
            appendAppLog("ERROR: Failed to configure Host UDP target ${peer.clientIp}:${peer.clientUdpPort}")
            return null
        }

        connectedClient = peer
        lastSentPeerStreamState = streamState
        nsdHelper.stopAdvertising()

        // Ensure foreground + locks survive screen lock even before Capture/Test Beat starts.
        runCatching {
            promoteToForeground(
                title = when (activeMode) {
                    SessionMode.CAPTURING -> "SyncBeat · Streaming Capture"
                    SessionMode.TEST_BEAT -> "SyncBeat · Streaming Test Beat"
                    else -> "SyncBeat · Client Connected"
                },
                text = "Paired with ${peer.peerDevice} (${peer.clientIp})",
            )
        }.onFailure {
            appendAppLog("WARN: Could not promote Host to foreground on TCP accept: ${it.javaClass.simpleName}: ${it.message}")
        }
        acquireSessionLocks()

        _state.update {
            it.copy(
                connectionState = ConnectionState.CONNECTED,
                peerIp = peer.clientIp,
                peerDevice = peer.peerDevice,
                nsdStatus = "Paused (paired)",
                activeSessionId = activeSid,
            )
        }
        return hostUdpPort to (streamState to if (streamState == ControlProtocol.STATE_IDLE) 0 else activeSid)
    }

    private fun sendPeerStreamState(state: String, sessionId: Int) {
        if (connectedClient == null) return
        if (state == ControlProtocol.STATE_STOPPED && lastSentPeerStreamState == ControlProtocol.STATE_STOPPED) {
            return
        }
        lastSentPeerStreamState = state
        hostControlServer.sendStreamState(state, sessionId)
    }

    private fun handleHostClientDisconnected(connectionId: Long, reason: String) {
        val current = connectedClient
        if (current == null || current.connectionId != connectionId) return

        appendAppLog("Client disconnected (${current.clientIp}): $reason")
        connectedClient = null
        lastSentPeerStreamState = ControlProtocol.STATE_IDLE
        clearHostUdpTargetQuietly()
        stopHostUdpQuietly()

        _state.update {
            it.copy(
                connectionState = ConnectionState.DISCONNECTED,
                peerIp = null,
                peerDevice = null,
                activeSessionId = 0,
            )
        }

        // Per AGENTS.md & Phase 3 teardown rules: disconnect / 2s heartbeat timeout immediately
        // stops streaming and unregisters AudioPolicy to restore stock Host playback.
        stopHostAudioSession(
            reason = "Client disconnected: $reason",
            stopSelfIfIdle = !uiVisible.get(),
            notifyUserService = true,
            notifyPeerStopped = false,
        )
        updatePairingActivity()
    }

    private fun attachHostTargetIfPaired(sessionId: Int) {
        val peer = connectedClient
        runCatching { NativeAudioEngine.setHostSessionId(sessionId) }
        if (peer != null) {
            runCatching { NativeAudioEngine.setHostUdpTarget(sessionId, peer.clientIp, peer.clientUdpPort) }
        }
    }

    private fun startCaptureSession(packages: Array<String>) {
        if (_state.value.deviceRole != DeviceRole.HOST) {
            appendAppLog("Start capture ignored in Client mode")
            return
        }
        val sanitizedPackages = packages
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != TargetApps.SELF_PACKAGE && it != packageName }
            .distinct()
            .toTypedArray()
        if (sanitizedPackages.isEmpty()) {
            appendAppLog("Start blocked: no target apps selected")
            stopHostAudioSession(
                reason = "No target apps selected",
                stopSelfIfIdle = true,
                notifyUserService = true,
                notifyPeerStopped = true,
            )
            return
        }

        refreshShizukuState(forceLog = false)
        if (_state.value.shizukuStatus != ShizukuStatus.READY) {
            appendAppLog("Start blocked: Shizuku status is ${_state.value.shizukuStatus.label}")
            stopHostAudioSession(
                reason = "Shizuku not ready",
                stopSelfIfIdle = true,
                notifyUserService = false,
                notifyPeerStopped = true,
            )
            return
        }

        val gen = sessionGeneration.incrementAndGet()
        expectedCaptureGen = gen
        pendingCapturePackages = null
        pendingCaptureGeneration = -1L
        telemetryJob?.cancel()
        telemetryJob = null

        stopNativeQuietly()
        acquireSessionLocks()
        registerExternalOutputMonitor(gen)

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
                packetsSent = 0L,
                nackRequests = 0L,
                nackPacketsResent = 0L,
                udpSendErrors = 0L,
                statusSummary = "Binding Shizuku UserService...",
            )
        }

        val current = captureService
        if (current != null && runCatching { current.asBinder().pingBinder() }.getOrDefault(false)) {
            launchPipeCapture(gen, sanitizedPackages)
            return
        }

        pendingCapturePackages = sanitizedPackages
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
            stopHostAudioSession(
                reason = "Bind failed: ${t.javaClass.simpleName}",
                stopSelfIfIdle = true,
                notifyUserService = false,
                notifyPeerStopped = true,
            )
        }
    }

    private fun launchPipeCapture(gen: Long, packages: Array<String>) {
        serviceScope.launch {
            if (sessionGeneration.get() != gen) return@launch

            val service = captureService ?: run {
                appendAppLog("ERROR: captureService missing when launching pipe capture")
                stopHostAudioSession(
                    reason = "Service unavailable",
                    stopSelfIfIdle = true,
                    notifyUserService = false,
                    notifyPeerStopped = true,
                )
                return@launch
            }

            val pipe = try {
                ParcelFileDescriptor.createPipe()
            } catch (t: Throwable) {
                appendAppLog("ERROR creating PCM pipe:\n${Log.getStackTraceString(t)}")
                stopHostAudioSession(
                    reason = "Pipe creation failed",
                    stopSelfIfIdle = true,
                    notifyUserService = false,
                    notifyPeerStopped = true,
                )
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
                    notifyUserServiceStopIfActive()
                    return@launch
                }

                val isUserServiceCapturing = runCatching { service.isCapturing }.getOrDefault(false)
                if (!isUserServiceCapturing) {
                    appendAppLog("Capture service did not enter capturing state; aborting Oboe open")
                    stopHostAudioSession(
                        reason = "Capture failed to start",
                        stopSelfIfIdle = true,
                        notifyUserService = false,
                        notifyPeerStopped = true,
                    )
                    return@launch
                }

                // Let AudioFlinger finish dynamic AudioPolicy route reconfiguration before opening AAudio.
                // Kernel pipe holds ~341 ms (64 KB), so 100 ms uses ~19 KB with ample headroom.
                appendAppLog("Waiting ${CAPTURE_ROUTE_SETTLE_MS}ms for AudioPolicy route to settle before opening Oboe...")
                delay(CAPTURE_ROUTE_SETTLE_MS)

                if (sessionGeneration.get() != gen) {
                    notifyUserServiceStopIfActive()
                    return@launch
                }

                val sid = NetworkUtils.nextSessionId()
                currentHostSessionId.set(sid)
                attachHostTargetIfPaired(sid)

                val readFd = readPfd.detachFd()
                readFdTransferred = true
                val openCode = try {
                    NativeAudioEngine.startCapturePlayback(readFd)
                } catch (t: Throwable) {
                    runCatching { ParcelFileDescriptor.adoptFd(readFd).close() }
                    appendAppLog("ERROR loading/starting NativeAudioEngine:\n${Log.getStackTraceString(t)}")
                    stopHostAudioSession(
                        reason = "Native engine error: ${t.javaClass.simpleName}",
                        stopSelfIfIdle = true,
                        notifyUserService = true,
                        notifyPeerStopped = true,
                    )
                    return@launch
                }

                if (openCode != 0) {
                    appendAppLog("ERROR: Oboe openStream failed with code=$openCode")
                    stopHostAudioSession(
                        reason = "Oboe open failed ($openCode)",
                        stopSelfIfIdle = true,
                        notifyUserService = true,
                        notifyPeerStopped = true,
                    )
                    return@launch
                }
                nativeStarted = true

                if (sessionGeneration.get() != gen) {
                    NativeAudioEngine.stop()
                    notifyUserServiceStopIfActive()
                    return@launch
                }

                val streamInfo = NativeAudioEngine.getStreamInfo()
                appendAppLog("Oboe capture sink opened (session=$sid): $streamInfo")
                _state.update {
                    it.copy(
                        sessionMode = SessionMode.CAPTURING,
                        isBusyStarting = false,
                        streamInfo = streamInfo,
                        activeSessionId = sid,
                    )
                }

                if (connectedClient != null) {
                    sendPeerStreamState(ControlProtocol.STATE_STARTED_CAPTURE, sid)
                }

                updateNotification(
                    title = "SyncBeat · 180 ms Delay",
                    text = "Capturing ${packages.size} app(s) @ 48 kHz stereo" +
                        (connectedClient?.let { " -> ${it.clientIp}" } ?: ""),
                )
                startTelemetryLoop(gen, SessionMode.CAPTURING)
            } catch (t: Throwable) {
                appendAppLog("ERROR during pipe capture start:\n${Log.getStackTraceString(t)}")
                if (nativeStarted) {
                    runCatching { NativeAudioEngine.stop() }
                }
                if (sessionGeneration.get() == gen) {
                    stopHostAudioSession(
                        reason = "Start failed: ${t.javaClass.simpleName}",
                        stopSelfIfIdle = true,
                        notifyUserService = true,
                        notifyPeerStopped = true,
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
        if (_state.value.deviceRole != DeviceRole.HOST) return

        val gen = sessionGeneration.incrementAndGet()
        expectedCaptureGen = -1L
        pendingCapturePackages = null
        pendingCaptureGeneration = -1L
        telemetryJob?.cancel()
        telemetryJob = null
        unregisterExternalOutputMonitor()

        val wasCapturing = _state.value.sessionMode == SessionMode.CAPTURING || _state.value.isBusyStarting
        stopNativeQuietly()
        if (wasCapturing) {
            appendAppLog("Stopping active capture before starting Test Beat")
            notifyUserServiceStopIfActive()
        }

        acquireSessionLocks()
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
                packetsSent = 0L,
                nackRequests = 0L,
                nackPacketsResent = 0L,
                udpSendErrors = 0L,
                statusSummary = "Starting 120 BPM Test Beat...",
            )
        }

        serviceScope.launch {
            if (sessionGeneration.get() != gen) return@launch

            val sid = NetworkUtils.nextSessionId()
            currentHostSessionId.set(sid)
            attachHostTargetIfPaired(sid)

            val openCode = try {
                NativeAudioEngine.startTestBeat()
            } catch (t: Throwable) {
                appendAppLog("ERROR starting native Test Beat:\n${Log.getStackTraceString(t)}")
                stopHostAudioSession(
                    reason = "Native error: ${t.javaClass.simpleName}",
                    stopSelfIfIdle = true,
                    notifyUserService = false,
                    notifyPeerStopped = true,
                )
                return@launch
            }

            if (openCode != 0) {
                appendAppLog("ERROR: Oboe Test Beat openStream failed with code=$openCode")
                stopHostAudioSession(
                    reason = "Oboe open failed ($openCode)",
                    stopSelfIfIdle = true,
                    notifyUserService = false,
                    notifyPeerStopped = true,
                )
                return@launch
            }

            val streamInfo = NativeAudioEngine.getStreamInfo()
            appendAppLog("Test Beat started (120 BPM packetized, session=$sid): $streamInfo")

            if (sessionGeneration.get() != gen) {
                NativeAudioEngine.stop()
                return@launch
            }

            _state.update {
                it.copy(
                    sessionMode = SessionMode.TEST_BEAT,
                    isBusyStarting = false,
                    streamInfo = streamInfo,
                    activeSessionId = sid,
                    statusSummary = "Test Beat active (120 BPM · packetized 5 ms UDP)",
                )
            }

            if (connectedClient != null) {
                sendPeerStreamState(ControlProtocol.STATE_STARTED_TEST_BEAT, sid)
            }

            updateNotification(
                title = "SyncBeat · 120 BPM Test Beat",
                text = "3 ms Hann 1.5 kHz click" + (connectedClient?.let { " -> ${it.clientIp}" } ?: ""),
            )
            startTelemetryLoop(gen, SessionMode.TEST_BEAT)
        }
    }

    private fun startClientConnect(hostIp: String, hostPort: Int) {
        if (_state.value.deviceRole != DeviceRole.CLIENT) {
            appendAppLog("Connect ignored in Host mode")
            return
        }
        val endpoint = NetworkUtils.parseHostEndpoint("$hostIp:$hostPort")
        if (endpoint == null) {
            appendAppLog("ERROR: Invalid Host endpoint '$hostIp:$hostPort'")
            handleClientTeardown(reason = "Invalid Host IP", blocking = false)
            return
        }

        nsdHelper.stopDiscovery()
        acquireSessionLocks()
        _state.update {
            it.copy(
                connectionState = ConnectionState.CONNECTING,
                peerIp = endpoint.hostIp,
                hostTcpPort = endpoint.port,
                peerDevice = null,
                nsdStatus = "Connecting...",
                clientStreamState = ControlProtocol.STATE_IDLE,
                statusSummary = "Connecting to ${endpoint.hostIp}:${endpoint.port}...",
                packetsReceived = 0L,
                packetsMissingDetected = 0L,
                packetsRecoveredNack = 0L,
                packetsUnrecoveredDropped = 0L,
                nackRequests = 0L,
                outOfOrderPackets = 0L,
                lateOrDuplicatePackets = 0L,
                jitterHeldPackets = 0L,
            )
        }

        serviceScope.launch {
            val clientUdpPort = try {
                NativeAudioEngine.prepareClientUdp(ControlProtocol.DEFAULT_CLIENT_UDP_PORT)
            } catch (t: Throwable) {
                appendAppLog("ERROR preparing Client UDP: ${t.javaClass.simpleName}: ${t.message}")
                handleClientTeardown(reason = "UDP bind failed", blocking = false)
                return@launch
            }
            if (clientUdpPort <= 0) {
                appendAppLog("ERROR: Client UDP socket bind failed")
                handleClientTeardown(reason = "UDP bind failed", blocking = false)
                return@launch
            }

            val udpFd = runCatching { NativeAudioEngine.getClientUdpFd() }.getOrDefault(-1)
            val udpWifiBound = runCatching {
                NetworkUtils.bindUdpFdToWifi(this@SyncBeatService, udpFd)
            }.onFailure {
                appendAppLog("WARN: UDP bindSocket(WIFI) failed: ${it.javaClass.simpleName}: ${it.message}")
            }.getOrDefault(false)

            _state.update { it.copy(clientWifiBound = udpWifiBound) }
            appendAppLog("Client UDP ready on 0.0.0.0:$clientUdpPort (wifiBound=$udpWifiBound)")

            clientControlConnection.connect(
                hostIp = endpoint.hostIp,
                hostPort = endpoint.port,
                clientUdpPort = clientUdpPort,
                onAssigned = { connId -> activeClientConnId = connId },
            )
        }
    }

    private fun handleClientConnected(info: HostSessionInfo) {
        if (isTearingDown.get() || _state.value.deviceRole != DeviceRole.CLIENT) return
        connectedHost = info
        appendAppLog(
            "Connected to Host ${info.peerDevice} @ ${info.hostIp}:${info.hostTcpPort} " +
                "(hostUdp=${info.hostUdpPort}, state=${info.streamState}, sid=${info.sessionId})",
        )
        val udpStarted = runCatching {
            NativeAudioEngine.startClientUdpSession(info.hostIp, info.hostUdpPort)
        }.getOrDefault(false)
        if (!udpStarted) {
            appendAppLog("WARN: Could not start Client UDP/PTP-Lite session")
        }
        _state.update {
            it.copy(
                connectionState = ConnectionState.CONNECTED,
                peerIp = info.hostIp,
                peerDevice = info.peerDevice,
                hostTcpPort = info.hostTcpPort,
                nsdStatus = "Paused (paired)",
                clientStreamState = info.streamState,
                clockLocked = false,
                minRttMs = -1.0,
                clockOffsetNs = 0L,
                clockSkewPpm = 0.0,
                clockSyncSamples = 0L,
                syncErrorMs = 0.0,
                resampleRatio = 1.0,
                coarseSnapCount = 0L,
                dacTimestampValid = false,
                statusSummary = "Connected to ${info.peerDevice} (${info.streamState})",
            )
        }
        updateNotification(
            title = "SyncBeat Client · Connected",
            text = "${info.peerDevice} (${info.hostIp}) · ${info.streamState}",
        )
        startClientIdleSyncTelemetryLoop()

        if (info.streamState == ControlProtocol.STATE_STARTED_CAPTURE ||
            info.streamState == ControlProtocol.STATE_STARTED_TEST_BEAT
        ) {
            startClientAudioStream(info.hostIp, info.hostUdpPort, info.sessionId, info.streamState)
        }
    }

    private fun startClientIdleSyncTelemetryLoop() {
        clientSyncTelemetryJob?.cancel()
        clientSyncTelemetryJob = serviceScope.launch {
            val doubles = DoubleArray(NativeAudioEngine.TELEMETRY_DOUBLES_SIZE)
            val longs = LongArray(NativeAudioEngine.TELEMETRY_LONGS_SIZE)
            var lastLockLogged = false
            while (isActive && connectedHost != null) {
                if (_state.value.sessionMode == SessionMode.IDLE) {
                    val flags = try {
                        NativeAudioEngine.fillTelemetry(doubles, longs)
                    } catch (_: Throwable) {
                        break
                    }
                    val locked = (flags and NativeAudioEngine.FLAG_CLOCK_LOCKED) != 0
                    val minRtt = doubles[NativeAudioEngine.DIDX_MIN_RTT_MS]
                    val skewPpm = doubles[NativeAudioEngine.DIDX_CLOCK_SKEW_PPM]
                    val offsetNs = longs[NativeAudioEngine.IDX_CLOCK_OFFSET_NS]
                    val samples = longs[NativeAudioEngine.IDX_CLOCK_SYNC_SAMPLES]
                    if (locked && !lastLockLogged) {
                        lastLockLogged = true
                        appendAppLog(
                            String.format(
                                Locale.US,
                                "ClockSync locked: minRtt=%.2fms offsetNs=%d skew=%.2fppm samples=%d",
                                minRtt,
                                offsetNs,
                                skewPpm,
                                samples,
                            ),
                        )
                    }
                    _state.update {
                        if (it.sessionMode == SessionMode.IDLE && connectedHost != null) {
                            it.copy(
                                clockLocked = locked,
                                minRttMs = minRtt,
                                clockOffsetNs = offsetNs,
                                clockSkewPpm = skewPpm,
                                clockSyncSamples = samples,
                            )
                        } else {
                            it
                        }
                    }
                }
                delay(CLIENT_IDLE_SYNC_POLL_MS)
            }
        }
    }

    private fun handleClientStreamState(state: String, sessionId: Int) {
        val host = connectedHost ?: return
        appendAppLog("Host stream state: $state (session=$sessionId)")
        _state.update { it.copy(clientStreamState = state) }

        when (state) {
            ControlProtocol.STATE_STARTED_CAPTURE,
            ControlProtocol.STATE_STARTED_TEST_BEAT,
            -> startClientAudioStream(host.hostIp, host.hostUdpPort, sessionId, state)

            else -> {
                sessionGeneration.incrementAndGet()
                telemetryJob?.cancel()
                telemetryJob = null
                runCatching { NativeAudioEngine.stopClientPlayback() }
                _state.update {
                    it.copy(
                        sessionMode = SessionMode.IDLE,
                        isBusyStarting = false,
                        isPrimed = false,
                        bufferFillMs = 0.0,
                        jitterHeldPackets = 0L,
                        activeSessionId = 0,
                        syncErrorMs = 0.0,
                        resampleRatio = 1.0,
                        dacTimestampValid = false,
                        streamInfo = "Idle",
                        statusSummary = "Connected to ${host.peerDevice} (Host stopped)",
                    )
                }
                updateNotification(
                    title = "SyncBeat Client · Connected",
                    text = "Waiting for Host stream (${host.hostIp})",
                )
            }
        }
    }

    private fun startClientAudioStream(hostIp: String, hostUdpPort: Int, sessionId: Int, streamLabel: String) {
        val gen = sessionGeneration.incrementAndGet()
        telemetryJob?.cancel()
        telemetryJob = null

        _state.update {
            it.copy(
                sessionMode = SessionMode.CLIENT_PLAYING,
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
                activeSessionId = sessionId,
                packetsReceived = 0L,
                packetsMissingDetected = 0L,
                packetsRecoveredNack = 0L,
                packetsUnrecoveredDropped = 0L,
                nackRequests = 0L,
                outOfOrderPackets = 0L,
                lateOrDuplicatePackets = 0L,
                jitterHeldPackets = 0L,
                syncErrorMs = 0.0,
                resampleRatio = 1.0,
                coarseSnapCount = 0L,
                dacTimestampValid = false,
                statusSummary = "Opening Oboe for $streamLabel...",
            )
        }

        serviceScope.launch {
            if (sessionGeneration.get() != gen) return@launch
            val openCode = try {
                NativeAudioEngine.startClientPlayback(hostIp, hostUdpPort, sessionId)
            } catch (t: Throwable) {
                appendAppLog("ERROR starting Client playback:\n${Log.getStackTraceString(t)}")
                handleClientTeardown(reason = "Client Oboe error: ${t.javaClass.simpleName}", blocking = false)
                return@launch
            }

            if (openCode != 0) {
                appendAppLog("ERROR: Client Oboe openStream failed with code=$openCode")
                handleClientTeardown(reason = "Oboe open failed ($openCode)", blocking = false)
                return@launch
            }

            val streamInfo = NativeAudioEngine.getStreamInfo()
            appendAppLog("Client Oboe opened (session=$sessionId, src=$hostIp:$hostUdpPort): $streamInfo")
            if (sessionGeneration.get() != gen) {
                NativeAudioEngine.stopClientPlayback()
                return@launch
            }

            val label = if (streamLabel == ControlProtocol.STATE_STARTED_TEST_BEAT) {
                "Playing Test Beat (120 BPM)"
            } else {
                "Playing Host Audio (180 ms target)"
            }
            _state.update {
                it.copy(
                    sessionMode = SessionMode.CLIENT_PLAYING,
                    isBusyStarting = false,
                    streamInfo = streamInfo,
                    statusSummary = label,
                )
            }
            updateNotification(
                title = "SyncBeat Client · Playing",
                text = "$label · $hostIp",
            )
            startTelemetryLoop(gen, SessionMode.CLIENT_PLAYING)
        }
    }

    private fun handleClientDisconnected(connectionId: Long, reason: String) {
        if (connectionId != activeClientConnId && connectedHost == null) return
        appendAppLog("Disconnected from Host: $reason")
        handleClientTeardown(reason = reason, blocking = false)
    }

    private fun handleClientTeardown(reason: String, blocking: Boolean) {
        if (!stopInProgress.compareAndSet(false, true)) return
        try {
            sessionGeneration.incrementAndGet()
            telemetryJob?.cancel()
            telemetryJob = null
            clientSyncTelemetryJob?.cancel()
            clientSyncTelemetryJob = null
            connectedHost = null
            activeClientConnId = -1L

            clientControlConnection.disconnect(reason = reason, blocking = blocking)
            closeClientUdpQuietly()
            releaseSessionLocks()
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)

            _state.update {
                it.copy(
                    sessionMode = SessionMode.IDLE,
                    isBusyStarting = false,
                    connectionState = ConnectionState.DISCONNECTED,
                    peerIp = null,
                    peerDevice = null,
                    clientStreamState = ControlProtocol.STATE_IDLE,
                    clientWifiBound = false,
                    isPrimed = false,
                    bufferFillMs = 0.0,
                    jitterHeldPackets = 0L,
                    oboeSampleRate = 0L,
                    oboeFramesPerBurst = 0L,
                    activeSessionId = 0,
                    clockLocked = false,
                    minRttMs = -1.0,
                    clockOffsetNs = 0L,
                    clockSkewPpm = 0.0,
                    clockSyncSamples = 0L,
                    syncErrorMs = 0.0,
                    resampleRatio = 1.0,
                    coarseSnapCount = 0L,
                    dacTimestampValid = false,
                    streamInfo = "Idle",
                    statusSummary = "Disconnected ($reason)",
                )
            }
            refreshNetworkInfo()
            if (!isTearingDown.get() && uiVisible.get()) {
                updatePairingActivity()
            } else if (!isTearingDown.get()) {
                stopSelf()
            }
        } finally {
            stopInProgress.set(false)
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

                val rmsAmp = doubles[NativeAudioEngine.DIDX_RMS_AMP]
                val rmsDb = doubles[NativeAudioEngine.DIDX_RMS_DB]
                val minRttMs = doubles[NativeAudioEngine.DIDX_MIN_RTT_MS]
                val clockSkewPpm = doubles[NativeAudioEngine.DIDX_CLOCK_SKEW_PPM]
                val syncErrorMs = doubles[NativeAudioEngine.DIDX_SYNC_ERROR_MS]
                val resampleRatio = doubles[NativeAudioEngine.DIDX_RESAMPLE_RATIO]
                val manualOffsetMs = doubles[NativeAudioEngine.DIDX_MANUAL_OFFSET_MS].toFloat()

                val totalFrames = longs[NativeAudioEngine.IDX_TOTAL_FRAMES]
                val nonZeroFrames = longs[NativeAudioEngine.IDX_NON_ZERO_FRAMES]
                val elapsedMs = longs[NativeAudioEngine.IDX_ELAPSED_MS]
                val fillFrames = longs[NativeAudioEngine.IDX_BUFFER_FILL_FRAMES]
                val xRuns = longs[NativeAudioEngine.IDX_XRUN_COUNT]
                val sampleRate = longs[NativeAudioEngine.IDX_SAMPLE_RATE]
                val burst = longs[NativeAudioEngine.IDX_FRAMES_PER_BURST]
                val drops = longs[NativeAudioEngine.IDX_OVERFLOW_DROPPED_FRAMES]
                val reprimes = longs[NativeAudioEngine.IDX_REPRIME_COUNT]
                val trims = longs[NativeAudioEngine.IDX_TRIM_COUNT]
                val lastError = longs[NativeAudioEngine.IDX_LAST_ERROR_CODE]
                val pktSent = longs[NativeAudioEngine.IDX_PACKETS_SENT]
                val pktRecv = longs[NativeAudioEngine.IDX_PACKETS_RECEIVED]
                val pktMissing = longs[NativeAudioEngine.IDX_PACKETS_MISSING_DETECTED]
                val pktRecovered = longs[NativeAudioEngine.IDX_PACKETS_RECOVERED_NACK]
                val pktDropped = longs[NativeAudioEngine.IDX_PACKETS_UNRECOVERED_DROPPED]
                val nackReqs = longs[NativeAudioEngine.IDX_NACK_REQUESTS]
                val nackResent = longs[NativeAudioEngine.IDX_NACK_PACKETS_RESENT]
                val oooPkts = longs[NativeAudioEngine.IDX_OUT_OF_ORDER_PACKETS]
                val lateOrDup = longs[NativeAudioEngine.IDX_LATE_OR_DUPLICATE_PACKETS]
                val errOrHeld = longs[NativeAudioEngine.IDX_UDP_SEND_ERR_OR_HELD_PKTS]
                val sid = longs[NativeAudioEngine.IDX_ACTIVE_SESSION_ID].toInt()
                val clockOffsetNs = longs[NativeAudioEngine.IDX_CLOCK_OFFSET_NS]
                val clockSamples = longs[NativeAudioEngine.IDX_CLOCK_SYNC_SAMPLES]
                val coarseSnaps = longs[NativeAudioEngine.IDX_COARSE_SNAP_COUNT]
                val dacTsValid = longs[NativeAudioEngine.IDX_DAC_TS_VALID] != 0L
                val hostSyncRespSent = longs[NativeAudioEngine.IDX_HOST_SYNC_RESP_SENT]

                val isPrimed = (flags and NativeAudioEngine.FLAG_PRIMED) != 0
                val pipeEnded = (flags and NativeAudioEngine.FLAG_PIPE_ENDED) != 0
                val disconnected = (flags and NativeAudioEngine.FLAG_STREAM_DISCONNECTED) != 0
                val clockLocked = (flags and NativeAudioEngine.FLAG_CLOCK_LOCKED) != 0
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
                            activeSessionId = sid,
                            packetsSent = pktSent,
                            packetsReceived = pktRecv,
                            packetsMissingDetected = pktMissing,
                            packetsRecoveredNack = pktRecovered,
                            packetsUnrecoveredDropped = pktDropped,
                            nackRequests = nackReqs,
                            nackPacketsResent = nackResent,
                            outOfOrderPackets = oooPkts,
                            lateOrDuplicatePackets = lateOrDup,
                            udpSendErrors = if (expectedMode == SessionMode.CLIENT_PLAYING) 0L else errOrHeld,
                            jitterHeldPackets = if (expectedMode == SessionMode.CLIENT_PLAYING) errOrHeld else 0L,
                            clockLocked = if (expectedMode == SessionMode.CLIENT_PLAYING) clockLocked else it.clockLocked,
                            minRttMs = if (expectedMode == SessionMode.CLIENT_PLAYING) minRttMs else it.minRttMs,
                            clockOffsetNs = if (expectedMode == SessionMode.CLIENT_PLAYING) clockOffsetNs else it.clockOffsetNs,
                            clockSkewPpm = if (expectedMode == SessionMode.CLIENT_PLAYING) clockSkewPpm else it.clockSkewPpm,
                            clockSyncSamples = if (expectedMode == SessionMode.CLIENT_PLAYING) clockSamples else it.clockSyncSamples,
                            syncErrorMs = if (expectedMode == SessionMode.CLIENT_PLAYING) syncErrorMs else 0.0,
                            resampleRatio = if (expectedMode == SessionMode.CLIENT_PLAYING) resampleRatio else 1.0,
                            coarseSnapCount = if (expectedMode == SessionMode.CLIENT_PLAYING) coarseSnaps else 0L,
                            manualOffsetMs = manualOffsetMs,
                            dacTimestampValid = dacTsValid,
                            hostSyncRespSent = if (expectedMode == SessionMode.CLIENT_PLAYING) 0L else hostSyncRespSent,
                        )
                    }
                }

                if (elapsedMs - lastLogElapsedMs >= TELEMETRY_LOG_INTERVAL_MS) {
                    lastLogElapsedMs = elapsedMs
                    if (expectedMode == SessionMode.CLIENT_PLAYING) {
                        appendAppLog(
                            String.format(
                                Locale.US,
                                "Client stats: fill=%.1fms (held=%d) primed=%s lock=%s rtt=%.2fms err=%.2fms ratio=%.5f skew=%.1fppm snaps=%d off=%.1fms dac=%s xruns=%d rx=%d miss=%d nackRec=%d drop=%d rms=%.1fdB",
                                bufferFillMs,
                                errOrHeld,
                                isPrimed,
                                clockLocked,
                                minRttMs,
                                syncErrorMs,
                                resampleRatio,
                                clockSkewPpm,
                                coarseSnaps,
                                manualOffsetMs,
                                dacTsValid,
                                xRuns,
                                pktRecv,
                                pktMissing,
                                pktRecovered,
                                pktDropped,
                                rmsDb,
                            ),
                        )
                    } else {
                        appendAppLog(
                            String.format(
                                Locale.US,
                                "Host stats: mode=%s fill=%.1fms primed=%s dac=%s syncResp=%d xruns=%d tx=%d nackRx=%d resent=%d txErr=%d reprime=%d trim=%d rms=%.1fdB",
                                expectedMode.name,
                                bufferFillMs,
                                isPrimed,
                                dacTsValid,
                                hostSyncRespSent,
                                xRuns,
                                pktSent,
                                nackReqs,
                                nackResent,
                                errOrHeld,
                                reprimes,
                                trims,
                                rmsDb,
                            ),
                        )
                    }
                }

                if (expectedMode == SessionMode.CAPTURING && pipeEnded) {
                    appendAppLog("PCM pipe ended (EOF); tearing down session")
                    stopHostAudioSession(
                        reason = "PCM pipe closed",
                        stopSelfIfIdle = true,
                        notifyUserService = true,
                        notifyPeerStopped = true,
                    )
                    break
                }

                if (disconnected) {
                    if (expectedMode == SessionMode.CAPTURING) {
                        if (externalOutputAbortTriggered.get() || !isActive || sessionGeneration.get() != gen) {
                            break
                        }
                        val newDev = findNewExternalOutputDevice()
                        if (newDev != null) {
                            triggerExternalOutputAutoStop(describeAudioDevice(newDev))
                            break
                        }
                    }

                    if ((expectedMode == SessionMode.CAPTURING || expectedMode == SessionMode.CLIENT_PLAYING) &&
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
                        if (expectedMode == SessionMode.CAPTURING) {
                            if (externalOutputAbortTriggered.get()) break
                            val newDev = findNewExternalOutputDevice()
                            if (newDev != null) {
                                triggerExternalOutputAutoStop(describeAudioDevice(newDev))
                                break
                            }
                        }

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
                    if (expectedMode == SessionMode.CLIENT_PLAYING) {
                        handleClientTeardown(reason = "Oboe disconnected ($lastError)", blocking = false)
                    } else {
                        stopHostAudioSession(
                            reason = "Oboe disconnected ($lastError)",
                            stopSelfIfIdle = true,
                            notifyUserService = expectedMode == SessionMode.CAPTURING,
                            notifyPeerStopped = true,
                        )
                    }
                    break
                }

                delay(TELEMETRY_POLL_INTERVAL_MS)
            }
        }
    }

    private fun stopHostAudioSession(
        reason: String,
        stopSelfIfIdle: Boolean,
        notifyUserService: Boolean,
        notifyPeerStopped: Boolean,
    ) {
        if (!stopInProgress.compareAndSet(false, true)) return
        val stopGen = sessionGeneration.incrementAndGet()
        expectedCaptureGen = -1L
        pendingCapturePackages = null
        pendingCaptureGeneration = -1L
        telemetryJob?.cancel()
        telemetryJob = null
        unregisterExternalOutputMonitor()

        val wasActive = _state.value.sessionMode != SessionMode.IDLE || _state.value.isBusyStarting
        currentHostSessionId.set(0)

        val peer = connectedClient
        if (notifyPeerStopped && peer != null) {
            sendPeerStreamState(ControlProtocol.STATE_STOPPED, 0)
        }
        clearHostUdpTargetQuietly()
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
                activeSessionId = 0,
                dacTimestampValid = false,
                streamInfo = "Idle",
                statusSummary = if (peer != null) {
                    "Paired with ${peer.peerDevice} (Stopped: $reason)"
                } else {
                    "Stopped ($reason)"
                },
            )
        }

        if (wasActive && !reason.startsWith("Auto-stopped:")) {
            appendAppLog("Session stopped: $reason")
        }

        val stayForeground = peer != null
        if (stayForeground) {
            updateNotification(
                title = "SyncBeat · Client Connected",
                text = "Paired with ${peer!!.peerDevice} (${peer.clientIp})",
            )
        } else {
            releaseSessionLocks()
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        }

        if (notifyUserService) {
            serviceScope.launch {
                try {
                    notifyUserServiceStopBlocking()
                } finally {
                    stopInProgress.set(false)
                    if (stopSelfIfIdle && !stayForeground && !uiVisible.get() && sessionGeneration.get() == stopGen) {
                        stopSelf()
                    }
                }
            }
        } else {
            stopInProgress.set(false)
            if (stopSelfIfIdle && !stayForeground && !uiVisible.get() && sessionGeneration.get() == stopGen) {
                stopSelf()
            }
        }
    }

    private fun teardownSynchronously(reason: String) {
        sessionGeneration.incrementAndGet()
        expectedCaptureGen = -1L
        lastSentPeerStreamState = ControlProtocol.STATE_IDLE
        pendingCapturePackages = null
        pendingCaptureGeneration = -1L
        telemetryJob?.cancel()
        telemetryJob = null
        clientSyncTelemetryJob?.cancel()
        clientSyncTelemetryJob = null
        unregisterExternalOutputMonitor()
        currentHostSessionId.set(0)
        connectedClient = null
        connectedHost = null
        activeClientConnId = -1L

        nsdHelper.stopAdvertising()
        nsdHelper.stopDiscovery()
        hostControlServer.stop(blocking = true)
        clientControlConnection.disconnect(reason = reason, blocking = true)

        clearHostUdpTargetQuietly()
        stopHostUdpQuietly()
        closeClientUdpQuietly()
        stopNativeQuietly()
        notifyUserServiceStopBlocking()
        releaseSessionLocks()
        setMulticastLockHeld(false)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)

        _state.update {
            it.copy(
                sessionMode = SessionMode.IDLE,
                isBusyStarting = false,
                connectionState = ConnectionState.DISCONNECTED,
                peerIp = null,
                peerDevice = null,
                isPrimed = false,
                bufferFillMs = 0.0,
                activeSessionId = 0,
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
            // Native library not loaded yet.
        } catch (t: Throwable) {
            Log.w(TAG, "NativeAudioEngine.stop() failed", t)
        }
    }

    private fun clearHostUdpTargetQuietly() {
        runCatching { NativeAudioEngine.clearHostUdpTarget() }
    }

    private fun stopHostUdpQuietly() {
        runCatching { NativeAudioEngine.stopHostUdp() }
    }

    private fun closeClientUdpQuietly() {
        runCatching { NativeAudioEngine.closeClientUdp() }
    }

    private fun acquireSessionLocks() {
        wakeLock?.let { lock ->
            try {
                if (!lock.isHeld) {
                    lock.acquire()
                    appendAppLog("Acquired PARTIAL_WAKE_LOCK ($WAKE_LOCK_TAG)")
                }
            } catch (t: Throwable) {
                appendAppLog("WARN: Failed to acquire WakeLock: ${t.message}")
            }
        }
        wifiLock?.let { lock ->
            try {
                if (!lock.isHeld) {
                    lock.acquire()
                    appendAppLog("Acquired WIFI_MODE_FULL_LOW_LATENCY lock ($WIFI_LOCK_TAG)")
                }
            } catch (t: Throwable) {
                appendAppLog("WARN: Failed to acquire Wi-Fi Low-Latency lock: ${t.message}")
            }
        }
        _state.update {
            it.copy(
                wakeLockHeld = wakeLock?.isHeld == true,
                wifiLowLatencyHeld = wifiLock?.isHeld == true,
            )
        }
    }

    private fun releaseSessionLocks() {
        wakeLock?.let { lock ->
            try {
                if (lock.isHeld) {
                    lock.release()
                    appendAppLog("Released PARTIAL_WAKE_LOCK")
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to release WakeLock", t)
            }
        }
        wifiLock?.let { lock ->
            try {
                if (lock.isHeld) {
                    lock.release()
                    appendAppLog("Released WIFI_MODE_FULL_LOW_LATENCY lock")
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to release Wi-Fi Low-Latency lock", t)
            }
        }
        _state.update {
            it.copy(
                wakeLockHeld = false,
                wifiLowLatencyHeld = false,
            )
        }
    }

    private fun setMulticastLockHeld(shouldHold: Boolean) {
        val lock = multicastLock ?: return
        try {
            if (shouldHold) {
                if (!lock.isHeld) {
                    lock.acquire()
                    appendAppLog("Acquired MulticastLock ($MULTICAST_LOCK_TAG)")
                }
            } else {
                if (lock.isHeld) {
                    lock.release()
                    appendAppLog("Released MulticastLock")
                }
            }
        } catch (t: Throwable) {
            appendAppLog("WARN: MulticastLock($shouldHold) failed: ${t.message}")
        } finally {
            _state.update { it.copy(multicastLockHeld = lock.isHeld) }
        }
    }

    private fun registerWifiCallback() {
        val cm = connectivityManager ?: return
        if (networkCallbackRegistered) return
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()
        runCatching {
            cm.registerNetworkCallback(request, wifiNetworkCallback)
            networkCallbackRegistered = true
        }.onFailure {
            appendAppLog("WARN: registerNetworkCallback failed: ${it.message}")
        }
    }

    private fun unregisterWifiCallback() {
        if (!networkCallbackRegistered) return
        networkCallbackRegistered = false
        runCatching { connectivityManager?.unregisterNetworkCallback(wifiNetworkCallback) }
    }

    private fun registerExternalOutputMonitor(gen: Long) {
        val am = audioManager ?: return
        externalOutputAbortTriggered.set(false)
        externalOutputMonitorGen = gen
        synchronized(audioDeviceLock) {
            if (audioDeviceCallbackRegistered) {
                runCatching { am.unregisterAudioDeviceCallback(audioDeviceCallback) }
                audioDeviceCallbackRegistered = false
            }
            knownExternalOutputIds.clear()
            // Snapshot all already-connected external sinks BEFORE registering so Android's
            // immediate initial onAudioDevicesAdded callback never false-triggers auto-teardown.
            val currentOutputs = runCatching { am.getDevices(AudioManager.GET_DEVICES_OUTPUTS) }.getOrNull().orEmpty()
            for (device in currentOutputs) {
                if (device.isSink && isExternalOutputType(device.type)) {
                    knownExternalOutputIds.add(device.id)
                }
            }
            runCatching {
                am.registerAudioDeviceCallback(audioDeviceCallback, mainHandler)
                audioDeviceCallbackRegistered = true
            }.onFailure {
                appendAppLog("WARN: registerAudioDeviceCallback failed: ${it.message}")
            }
        }
    }

    private fun unregisterExternalOutputMonitor() {
        externalOutputMonitorGen = -1L
        val am = audioManager
        synchronized(audioDeviceLock) {
            if (audioDeviceCallbackRegistered) {
                audioDeviceCallbackRegistered = false
                if (am != null) {
                    runCatching { am.unregisterAudioDeviceCallback(audioDeviceCallback) }
                }
            }
            knownExternalOutputIds.clear()
        }
    }

    private fun findNewExternalOutputDevice(): AudioDeviceInfo? {
        val am = audioManager ?: return null
        val outputs = runCatching { am.getDevices(AudioManager.GET_DEVICES_OUTPUTS) }.getOrNull() ?: return null
        synchronized(audioDeviceLock) {
            if (!audioDeviceCallbackRegistered) return null
            for (device in outputs) {
                if (device.isSink && isExternalOutputType(device.type) && device.id !in knownExternalOutputIds) {
                    knownExternalOutputIds.add(device.id)
                    return device
                }
            }
        }
        return null
    }

    private fun triggerExternalOutputAutoStop(deviceLabel: String) {
        val monitorGen = externalOutputMonitorGen
        if (monitorGen == -1L || sessionGeneration.get() != monitorGen) return
        if (!externalOutputAbortTriggered.compareAndSet(false, true)) return

        // Synchronously supersede the active generation and cancel telemetry so any
        // concurrent Oboe -899 reopen attempt aborts before reopening onto the new device.
        sessionGeneration.incrementAndGet()
        telemetryJob?.cancel()
        telemetryJob = null

        val reason = "Auto-stopped: external audio output connected ($deviceLabel)"
        appendAppLog(reason)
        serviceScope.launch {
            stopHostAudioSession(
                reason = reason,
                stopSelfIfIdle = true,
                notifyUserService = true,
                notifyPeerStopped = true,
            )
        }
    }

    private fun isExternalOutputType(type: Int): Boolean =
        when (type) {
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLE_SPEAKER,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_HEARING_AID,
            -> true
            else -> false
        }

    private fun describeAudioDevice(device: AudioDeviceInfo): String {
        val typeName = when (device.type) {
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "Bluetooth A2DP"
            AudioDeviceInfo.TYPE_BLE_HEADSET -> "BLE Headset"
            AudioDeviceInfo.TYPE_BLE_SPEAKER -> "BLE Speaker"
            AudioDeviceInfo.TYPE_USB_HEADSET -> "USB Headset"
            AudioDeviceInfo.TYPE_USB_DEVICE -> "USB Audio"
            AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Wired Headset"
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "Wired Headphones"
            AudioDeviceInfo.TYPE_HEARING_AID -> "Hearing Aid"
            else -> "External Output (${device.type})"
        }
        val product = device.productName?.toString()?.trim().orEmpty()
        return if (product.isNotEmpty() && !product.equals(Build.MODEL, ignoreCase = true)) {
            "$typeName · $product"
        } else {
            typeName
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
            action = if (_state.value.deviceRole == DeviceRole.CLIENT) ACTION_DISCONNECT else ACTION_STOP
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
        private const val WIFI_LOCK_TAG = "SyncBeat::LowLatencyWifiLock"
        private const val MULTICAST_LOCK_TAG = "SyncBeat::NsdMulticastLock"
        private const val SHIZUKU_PERMISSION_REQUEST_CODE = 1001
        private const val TELEMETRY_POLL_INTERVAL_MS = 50L
        private const val CLIENT_IDLE_SYNC_POLL_MS = 100L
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
        const val ACTION_CONNECT_CLIENT = "com.syncbeat.app.action.CONNECT_CLIENT"
        const val ACTION_DISCONNECT = "com.syncbeat.app.action.DISCONNECT"
        const val EXTRA_PACKAGE_NAMES = "com.syncbeat.app.extra.PACKAGE_NAMES"
        const val EXTRA_HOST_IP = "com.syncbeat.app.extra.HOST_IP"
        const val EXTRA_HOST_PORT = "com.syncbeat.app.extra.HOST_PORT"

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

        fun createConnectClientIntent(context: Context, hostIp: String, port: Int): Intent =
            Intent(context, SyncBeatService::class.java).apply {
                action = ACTION_CONNECT_CLIENT
                putExtra(EXTRA_HOST_IP, hostIp)
                putExtra(EXTRA_HOST_PORT, port)
            }

        fun createDisconnectIntent(context: Context): Intent =
            Intent(context, SyncBeatService::class.java).apply {
                action = ACTION_DISCONNECT
            }
    }
}
