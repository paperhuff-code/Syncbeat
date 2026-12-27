package com.syncbeat.app.ui

import android.Manifest
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.syncbeat.app.BuildConfig
import com.syncbeat.app.audio.NativeAudioEngine
import com.syncbeat.app.data.DeviceRole
import com.syncbeat.app.data.SyncBeatPrefs
import com.syncbeat.app.net.ControlProtocol
import com.syncbeat.app.net.DiscoveredHost
import com.syncbeat.app.net.NetworkUtils
import com.syncbeat.app.service.ConnectionState
import com.syncbeat.app.service.SessionMode
import com.syncbeat.app.service.ShizukuStatus
import com.syncbeat.app.service.SyncBeatService
import com.syncbeat.app.shizuku.TargetApps
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.roundToInt

data class TargetAppState(
    val displayName: String,
    val packageName: String,
    val isSelected: Boolean,
    val isInstalled: Boolean,
)

data class InstalledAppOption(
    val displayName: String,
    val packageName: String,
    val icon: ImageBitmap?,
)

data class AllowlistCatalogState(
    val isLoading: Boolean = false,
    val apps: List<InstalledAppOption> = emptyList(),
    val pinnedPackages: Set<String> = emptySet(),
)

data class MainUiState(
    val deviceRole: DeviceRole = DeviceRole.HOST,
    val manualHostIp: String = "",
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
    val batteryUnrestricted: Boolean = false,
    val notificationsGranted: Boolean = false,
    val statusSummary: String = "Idle",
    val targetApps: List<TargetAppState> = emptyList(),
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
) {
    val isCapturing: Boolean get() = sessionMode == SessionMode.CAPTURING
    val isTestBeatActive: Boolean get() = sessionMode == SessionMode.TEST_BEAT
    val isClientPlaying: Boolean get() = sessionMode == SessionMode.CLIENT_PLAYING
    val isConnected: Boolean get() = connectionState == ConnectionState.CONNECTED
    val isConnecting: Boolean get() = connectionState == ConnectionState.CONNECTING
    val canSwitchRole: Boolean
        get() = sessionMode == SessionMode.IDLE &&
            !isBusyStarting &&
            !isConnected &&
            !isConnecting
}

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val prefs = SyncBeatPrefs(application)
    private val ownPackage = application.packageName
    private val iconCacheLock = Any()
    private val iconCache = HashMap<String, ImageBitmap?>()

    private var boundService: SyncBeatService? = null
    private var serviceStateJob: Job? = null
    private var allowlistLoadJob: Job? = null
    private var isServiceBound = false
    private var lastUiVisible = false

    private val _allowlistCatalog = MutableStateFlow(AllowlistCatalogState())
    val allowlistCatalog: StateFlow<AllowlistCatalogState> = _allowlistCatalog.asStateFlow()

    private val _uiState = MutableStateFlow(
        MainUiState(
            deviceRole = prefs.deviceRole,
            manualHostIp = prefs.manualHostIp,
            manualOffsetMs = prefs.manualOffsetMs,
            targetApps = loadSelectedTargetApps(prefs.allowedPackages),
            localLanIp = runCatching { NetworkUtils.getLocalLanIpv4(application) }.getOrNull(),
            wifiGatewayIp = runCatching { NetworkUtils.getWifiGatewayIpv4(application) }.getOrNull(),
            batteryUnrestricted = checkBatteryUnrestricted(),
            notificationsGranted = checkNotificationsGranted(),
        ),
    )
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val localBinder = binder as? SyncBeatService.LocalBinder ?: return
            val service = localBinder.getService()
            boundService = service
            serviceStateJob?.cancel()
            serviceStateJob = viewModelScope.launch {
                service.state.collect { svcState ->
                    _uiState.update { current ->
                        current.copy(
                            deviceRole = svcState.deviceRole,
                            shizukuStatus = svcState.shizukuStatus,
                            shizukuUid = svcState.shizukuUid,
                            userServiceConnected = svcState.userServiceConnected,
                            sessionMode = svcState.sessionMode,
                            isBusyStarting = svcState.isBusyStarting,
                            connectionState = svcState.connectionState,
                            localLanIp = svcState.localLanIp,
                            wifiGatewayIp = svcState.wifiGatewayIp,
                            hostTcpPort = svcState.hostTcpPort,
                            peerIp = svcState.peerIp,
                            peerDevice = svcState.peerDevice,
                            nsdStatus = svcState.nsdStatus,
                            discoveredHosts = svcState.discoveredHosts,
                            clientStreamState = svcState.clientStreamState,
                            clientWifiBound = svcState.clientWifiBound,
                            wakeLockHeld = svcState.wakeLockHeld,
                            wifiLowLatencyHeld = svcState.wifiLowLatencyHeld,
                            multicastLockHeld = svcState.multicastLockHeld,
                            statusSummary = svcState.statusSummary,
                            rmsAmplitude = svcState.rmsAmplitude,
                            rmsDb = svcState.rmsDb,
                            totalFrames = svcState.totalFrames,
                            nonZeroFrames = svcState.nonZeroFrames,
                            elapsedMs = svcState.elapsedMs,
                            bufferFillMs = svcState.bufferFillMs,
                            xRunCount = svcState.xRunCount,
                            oboeSampleRate = svcState.oboeSampleRate,
                            oboeFramesPerBurst = svcState.oboeFramesPerBurst,
                            overflowDroppedFrames = svcState.overflowDroppedFrames,
                            reprimeCount = svcState.reprimeCount,
                            trimCount = svcState.trimCount,
                            isPrimed = svcState.isPrimed,
                            streamInfo = svcState.streamInfo,
                            lastErrorCode = svcState.lastErrorCode,
                            activeSessionId = svcState.activeSessionId,
                            packetsSent = svcState.packetsSent,
                            packetsReceived = svcState.packetsReceived,
                            packetsMissingDetected = svcState.packetsMissingDetected,
                            packetsRecoveredNack = svcState.packetsRecoveredNack,
                            packetsUnrecoveredDropped = svcState.packetsUnrecoveredDropped,
                            nackRequests = svcState.nackRequests,
                            nackPacketsResent = svcState.nackPacketsResent,
                            outOfOrderPackets = svcState.outOfOrderPackets,
                            lateOrDuplicatePackets = svcState.lateOrDuplicatePackets,
                            udpSendErrors = svcState.udpSendErrors,
                            jitterHeldPackets = svcState.jitterHeldPackets,
                            clockLocked = svcState.clockLocked,
                            minRttMs = svcState.minRttMs,
                            clockOffsetNs = svcState.clockOffsetNs,
                            clockSkewPpm = svcState.clockSkewPpm,
                            clockSyncSamples = svcState.clockSyncSamples,
                            syncErrorMs = svcState.syncErrorMs,
                            resampleRatio = svcState.resampleRatio,
                            coarseSnapCount = svcState.coarseSnapCount,
                            manualOffsetMs = svcState.manualOffsetMs,
                            dacTimestampValid = svcState.dacTimestampValid,
                            hostSyncRespSent = svcState.hostSyncRespSent,
                            logs = svcState.logs,
                        )
                    }
                }
            }
            service.onUiVisibilityChanged(lastUiVisible)
            if (service.state.value.deviceRole == DeviceRole.HOST) {
                service.refreshShizukuState(forceLog = false)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            serviceStateJob?.cancel()
            serviceStateJob = null
            boundService = null
        }
    }

    init {
        bindToService()
        refreshEnvironmentState(forceShizukuLog = false)
    }

    private fun bindToService() {
        val app = getApplication<Application>()
        val intent = Intent(app, SyncBeatService::class.java)
        isServiceBound = app.bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
    }

    fun onUiVisibilityChanged(visible: Boolean) {
        lastUiVisible = visible
        boundService?.onUiVisibilityChanged(visible)
        if (visible) {
            refreshEnvironmentState(forceShizukuLog = false)
        }
    }

    fun refreshEnvironmentState(forceShizukuLog: Boolean = false) {
        val app = getApplication<Application>()
        val batteryUnrestricted = checkBatteryUnrestricted()
        val notificationsGranted = checkNotificationsGranted()
        val lanIp = runCatching { NetworkUtils.getLocalLanIpv4(app) }.getOrNull()
        val gatewayIp = runCatching { NetworkUtils.getWifiGatewayIpv4(app) }.getOrNull()
        val currentRole = _uiState.value.deviceRole
        _uiState.update {
            it.copy(
                batteryUnrestricted = batteryUnrestricted,
                notificationsGranted = notificationsGranted,
                localLanIp = lanIp,
                wifiGatewayIp = gatewayIp,
                targetApps = if (currentRole == DeviceRole.HOST) {
                    loadSelectedTargetApps(prefs.allowedPackages)
                } else {
                    it.targetApps
                },
            )
        }
        boundService?.refreshNetworkInfo()
        if (currentRole == DeviceRole.HOST) {
            boundService?.refreshShizukuState(forceLog = forceShizukuLog)
        }
    }

    fun refreshNetwork() {
        refreshEnvironmentState(forceShizukuLog = false)
        boundService?.restartPairingDiscovery()
    }

    fun refreshShizukuState() {
        refreshEnvironmentState(forceShizukuLog = true)
    }

    fun requestShizukuPermission() {
        if (_uiState.value.deviceRole != DeviceRole.HOST) return
        boundService?.requestShizukuPermission()
    }

    fun setRole(role: DeviceRole) {
        if (!_uiState.value.canSwitchRole) return
        val service = boundService
        if (service != null) {
            if (service.setDeviceRole(role)) {
                _uiState.update {
                    it.copy(
                        deviceRole = role,
                        targetApps = if (role == DeviceRole.HOST) loadSelectedTargetApps(prefs.allowedPackages) else it.targetApps,
                    )
                }
            }
        } else {
            prefs.deviceRole = role
            _uiState.update {
                it.copy(
                    deviceRole = role,
                    targetApps = if (role == DeviceRole.HOST) loadSelectedTargetApps(prefs.allowedPackages) else it.targetApps,
                )
            }
        }
    }

    fun openAllowlistManager() {
        if (_uiState.value.deviceRole != DeviceRole.HOST) return
        val pinned = prefs.allowedPackages
        _allowlistCatalog.update { it.copy(isLoading = true, pinnedPackages = pinned) }
        allowlistLoadJob?.cancel()
        allowlistLoadJob = viewModelScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                queryLaunchableApps(pinned)
            }
            _allowlistCatalog.value = AllowlistCatalogState(
                isLoading = false,
                apps = loaded,
                pinnedPackages = pinned,
            )
            // Keep selected chips' names/install flags fresh after loading full package metadata.
            _uiState.update { it.copy(targetApps = loadSelectedTargetApps(prefs.allowedPackages)) }
        }
    }

    fun setPackageAllowed(packageName: String, allowed: Boolean) {
        val s = _uiState.value
        if (s.isCapturing || s.isBusyStarting) return
        if (isSelfPackage(packageName)) return

        val updated = prefs.allowedPackages.toMutableSet()
        if (allowed) {
            updated.add(packageName)
        } else {
            updated.remove(packageName)
        }
        prefs.allowedPackages = updated
        _uiState.update { it.copy(targetApps = loadSelectedTargetApps(updated)) }
    }

    fun toggleApp(packageName: String) {
        val currentlySelected = packageName in prefs.allowedPackages
        setPackageAllowed(packageName, !currentlySelected)
    }

    fun setManualHostIp(value: String) {
        prefs.manualHostIp = value
        _uiState.update { it.copy(manualHostIp = value) }
    }

    fun setManualOffsetMs(rawMs: Float) {
        val snapped = (rawMs.coerceIn(SyncBeatPrefs.MIN_MANUAL_OFFSET_MS, SyncBeatPrefs.MAX_MANUAL_OFFSET_MS) * 2f)
            .roundToInt() / 2f
        val service = boundService
        if (service != null) {
            service.setManualOffsetMs(snapped)
        } else {
            prefs.manualOffsetMs = snapped
            runCatching { NativeAudioEngine.setManualOffsetMs(snapped) }
        }
        _uiState.update { it.copy(manualOffsetMs = snapped) }
    }

    fun nudgeManualOffsetMs(deltaMs: Float) {
        setManualOffsetMs(_uiState.value.manualOffsetMs + deltaMs)
    }

    fun connectManualHost(): Boolean {
        val endpoint = NetworkUtils.parseHostEndpoint(_uiState.value.manualHostIp)
        if (endpoint == null) {
            logEvent("ERROR: Invalid Host IP '${_uiState.value.manualHostIp}' (expected IPv4 or IPv4:port)")
            return false
        }
        connectToHost(endpoint.hostIp, endpoint.port)
        return true
    }

    fun connectToDiscoveredHost(host: DiscoveredHost) {
        setManualHostIp(if (host.port == ControlProtocol.DEFAULT_TCP_PORT) host.hostIp else "${host.hostIp}:${host.port}")
        connectToHost(host.hostIp, host.port)
    }

    fun connectToGateway(gatewayIp: String) {
        setManualHostIp(gatewayIp)
        connectToHost(gatewayIp, ControlProtocol.DEFAULT_TCP_PORT)
    }

    private fun connectToHost(hostIp: String, port: Int) {
        val s = _uiState.value
        if (s.deviceRole != DeviceRole.CLIENT || s.isConnected || s.isConnecting) return
        val app = getApplication<Application>()
        ContextCompat.startForegroundService(app, SyncBeatService.createConnectClientIntent(app, hostIp, port))
    }

    fun disconnectPeer() {
        boundService?.disconnectPeer(reason = "Disconnect tapped")
    }

    fun onNotificationPermissionResult(granted: Boolean) {
        _uiState.update { it.copy(notificationsGranted = granted) }
        logEvent("POST_NOTIFICATIONS permission result: granted=$granted")
    }

    fun logEvent(message: String) {
        boundService?.appendAppLog(message)
    }

    fun startCapture() {
        val s = _uiState.value
        if (s.deviceRole != DeviceRole.HOST) return
        if (s.shizukuStatus != ShizukuStatus.READY) {
            logEvent("Start blocked: Shizuku status is ${s.shizukuStatus.label}")
            return
        }
        val packages = s.targetApps
            .filter { it.isSelected && !isSelfPackage(it.packageName) }
            .map { it.packageName }
            .toTypedArray()
        if (packages.isEmpty()) {
            logEvent("Start blocked: no target apps selected")
            return
        }
        if (s.isCapturing || s.isBusyStarting) return

        val app = getApplication<Application>()
        ContextCompat.startForegroundService(app, SyncBeatService.createStartCaptureIntent(app, packages))
    }

    fun stopSession() {
        val app = getApplication<Application>()
        app.startService(SyncBeatService.createStopIntent(app))
    }

    fun setTestBeatEnabled(enabled: Boolean) {
        if (_uiState.value.deviceRole != DeviceRole.HOST) return
        val app = getApplication<Application>()
        if (enabled) {
            ContextCompat.startForegroundService(app, SyncBeatService.createStartTestBeatIntent(app))
        } else if (_uiState.value.isTestBeatActive || _uiState.value.isBusyStarting) {
            app.startService(SyncBeatService.createStopIntent(app))
        }
    }

    fun clearLog() {
        boundService?.clearLog()
    }

    fun buildCopyableReport(): String {
        val s = _uiState.value
        return buildString {
            appendLine("=== SyncBeat v${BuildConfig.VERSION_NAME} (Phase 1–5 Complete) Diagnostics ===")
            appendLine("App: com.syncbeat.app v${BuildConfig.VERSION_NAME} (code ${BuildConfig.VERSION_CODE})")
            appendLine("Role: ${s.deviceRole.name}")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE}, SDK ${Build.VERSION.SDK_INT})")
            appendLine("Build: ${Build.DISPLAY}")
            if (s.deviceRole == DeviceRole.HOST) {
                appendLine("Shizuku: ${s.shizukuStatus.label} (uid=${s.shizukuUid ?: "n/a"}, userService=${s.userServiceConnected})")
                val allowlist = if (s.targetApps.isEmpty()) {
                    "(empty)"
                } else {
                    s.targetApps.joinToString { app ->
                        "${app.displayName}[${app.packageName},installed=${app.isInstalled}]"
                    }
                }
                appendLine("Allowlist: $allowlist (selfExcluded=$ownPackage)")
            } else {
                appendLine("Shizuku: n/a (Client mode)")
            }
            appendLine(
                "Network: state=${s.connectionState.name} localIp=${s.localLanIp ?: "none"} " +
                    "gatewayIp=${s.wifiGatewayIp ?: "none"} tcpPort=${s.hostTcpPort} " +
                    "peer=${s.peerDevice ?: "none"}@${s.peerIp ?: "none"} nsd=\"${s.nsdStatus}\" " +
                    "wifiBound=${s.clientWifiBound}",
            )
            appendLine(
                "Power/Locks: batteryUnrestricted=${s.batteryUnrestricted} " +
                    "notificationsGranted=${s.notificationsGranted} wakeLockHeld=${s.wakeLockHeld} " +
                    "wifiLowLatencyHeld=${s.wifiLowLatencyHeld} multicastLockHeld=${s.multicastLockHeld}",
            )
            appendLine("Session: mode=${s.sessionMode.name} sessionId=${s.activeSessionId} summary=\"${s.statusSummary}\"")
            appendLine("OboeStream: ${s.streamInfo}")
            appendLine(
                String.format(
                    Locale.US,
                    "AudioTelemetry: rms=%.4f (%.1f dB) nonZero=%d total=%d elapsed=%dms " +
                        "bufferFill=%.1fms primed=%s xruns=%d rate=%d burst=%d " +
                        "reprimes=%d trims=%d overflowDrops=%d lastError=%d",
                    s.rmsAmplitude,
                    s.rmsDb,
                    s.nonZeroFrames,
                    s.totalFrames,
                    s.elapsedMs,
                    s.bufferFillMs,
                    s.isPrimed,
                    s.xRunCount,
                    s.oboeSampleRate,
                    s.oboeFramesPerBurst,
                    s.reprimeCount,
                    s.trimCount,
                    s.overflowDroppedFrames,
                    s.lastErrorCode,
                ),
            )
            if (s.deviceRole == DeviceRole.HOST) {
                appendLine(
                    "UdpHost: sent=${s.packetsSent} nackReqs=${s.nackRequests} " +
                        "nackResent=${s.nackPacketsResent} sendErrors=${s.udpSendErrors}",
                )
                appendLine(
                    "SyncHost: targetDelay=180ms hostTrim=260ms dacTsValid=${s.dacTimestampValid} " +
                        "syncRespSent=${s.hostSyncRespSent}",
                )
            } else {
                appendLine(
                    "UdpClient: recv=${s.packetsReceived} missing=${s.packetsMissingDetected} " +
                        "nackRecovered=${s.packetsRecoveredNack} unrecoveredDrops=${s.packetsUnrecoveredDropped} " +
                        "nackSent=${s.nackRequests} outOfOrder=${s.outOfOrderPackets} " +
                        "lateOrDup=${s.lateOrDuplicatePackets} jitterHeld=${s.jitterHeldPackets}",
                )
                val ratioPpm = (s.resampleRatio - 1.0) * 1_000_000.0
                appendLine(
                    String.format(
                        Locale.US,
                        "SyncClient: locked=%s minRtt=%.2fms offsetNs=%d skew=%.2fppm samples=%d " +
                            "error=%.2fms ratio=%.6f (%.1fppm) coarseSnaps=%d manualOffset=%.1fms dacTsValid=%s",
                        s.clockLocked,
                        s.minRttMs,
                        s.clockOffsetNs,
                        s.clockSkewPpm,
                        s.clockSyncSamples,
                        s.syncErrorMs,
                        s.resampleRatio,
                        ratioPpm,
                        s.coarseSnapCount,
                        s.manualOffsetMs,
                        s.dacTimestampValid,
                    ),
                )
            }
            appendLine("--- LOG ---")
            for (line in s.logs) {
                appendLine(line)
            }
        }
    }

    override fun onCleared() {
        allowlistLoadJob?.cancel()
        allowlistLoadJob = null
        serviceStateJob?.cancel()
        serviceStateJob = null
        boundService = null
        // Unbind UI observer only; do not stop an active mediaPlayback foreground session.
        if (isServiceBound) {
            isServiceBound = false
            runCatching { getApplication<Application>().unbindService(serviceConnection) }
        }
        super.onCleared()
    }

    private fun isSelfPackage(pkg: String): Boolean =
        pkg == TargetApps.SELF_PACKAGE || pkg == ownPackage

    private fun checkBatteryUnrestricted(): Boolean {
        val app = getApplication<Application>()
        val pm = app.getSystemService(PowerManager::class.java) ?: return false
        return pm.isIgnoringBatteryOptimizations(app.packageName)
    }

    private fun checkNotificationsGranted(): Boolean {
        val app = getApplication<Application>()
        return ContextCompat.checkSelfPermission(
            app,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun loadSelectedTargetApps(selectedPackages: Set<String>): List<TargetAppState> {
        val pm = getApplication<Application>().packageManager
        val catalogLabels = _allowlistCatalog.value.apps.associateBy({ it.packageName }, { it.displayName })
        return selectedPackages
            .filter { it.isNotBlank() && !isSelfPackage(it) }
            .map { pkg ->
                var installed = false
                var resolvedLabel: String? = null
                try {
                    val info = pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0L))
                    installed = true
                    resolvedLabel = pm.getApplicationLabel(info)?.toString()?.takeIf { it.isNotBlank() }
                } catch (_: PackageManager.NameNotFoundException) {
                    installed = false
                } catch (_: Throwable) {
                    installed = false
                }
                TargetAppState(
                    displayName = resolvedLabel
                        ?: catalogLabels[pkg]
                        ?: TargetApps.defaultDisplayName(pkg)
                        ?: pkg,
                    packageName = pkg,
                    isSelected = true,
                    isInstalled = installed,
                )
            }
            .sortedWith(compareBy({ it.displayName.lowercase(Locale.ROOT) }, { it.packageName }))
    }

    private fun queryLaunchableApps(pinnedPackages: Set<String>): List<InstalledAppOption> {
        val pm = getApplication<Application>().packageManager
        val launchIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolveInfos = runCatching {
            pm.queryIntentActivities(launchIntent, PackageManager.ResolveInfoFlags.of(0L))
        }.getOrDefault(emptyList())

        val uniqueByPkg = LinkedHashMap<String, InstalledAppOption>()
        for (ri in resolveInfos) {
            val pkg = ri.activityInfo?.packageName?.trim().orEmpty()
            if (pkg.isEmpty() || isSelfPackage(pkg) || uniqueByPkg.containsKey(pkg)) continue

            val label = runCatching {
                ri.loadLabel(pm)?.toString()?.takeIf { it.isNotBlank() }
            }.getOrNull() ?: TargetApps.defaultDisplayName(pkg) ?: pkg

            val icon = synchronized(iconCacheLock) {
                if (iconCache.containsKey(pkg)) {
                    iconCache[pkg]
                } else {
                    val loaded = runCatching {
                        ri.loadIcon(pm).toBitmap(width = APP_ICON_PX, height = APP_ICON_PX).asImageBitmap()
                    }.getOrNull()
                    iconCache[pkg] = loaded
                    loaded
                }
            }
            uniqueByPkg[pkg] = InstalledAppOption(
                displayName = label,
                packageName = pkg,
                icon = icon,
            )
        }

        return uniqueByPkg.values.sortedWith(
            compareByDescending<InstalledAppOption> { it.packageName in pinnedPackages }
                .thenBy { it.displayName.lowercase(Locale.ROOT) }
                .thenBy { it.packageName },
        )
    }

    companion object {
        private const val APP_ICON_PX = 96
    }
}
