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
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.syncbeat.app.BuildConfig
import com.syncbeat.app.service.SessionMode
import com.syncbeat.app.service.ShizukuStatus
import com.syncbeat.app.service.SyncBeatService
import com.syncbeat.app.shizuku.TargetApps
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.Locale

data class TargetAppState(
    val displayName: String,
    val packageName: String,
    val isSelected: Boolean,
    val isInstalled: Boolean,
)

data class MainUiState(
    val shizukuStatus: ShizukuStatus = ShizukuStatus.NOT_RUNNING,
    val shizukuUid: Int? = null,
    val userServiceConnected: Boolean = false,
    val sessionMode: SessionMode = SessionMode.IDLE,
    val isBusyStarting: Boolean = false,
    val wakeLockHeld: Boolean = false,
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
    val logs: List<String> = emptyList(),
) {
    val isCapturing: Boolean get() = sessionMode == SessionMode.CAPTURING
    val isTestBeatActive: Boolean get() = sessionMode == SessionMode.TEST_BEAT
}

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private var boundService: SyncBeatService? = null
    private var serviceStateJob: Job? = null
    private var isServiceBound = false

    private val _uiState = MutableStateFlow(
        MainUiState(
            targetApps = loadTargetApps(),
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
                            shizukuStatus = svcState.shizukuStatus,
                            shizukuUid = svcState.shizukuUid,
                            userServiceConnected = svcState.userServiceConnected,
                            sessionMode = svcState.sessionMode,
                            isBusyStarting = svcState.isBusyStarting,
                            wakeLockHeld = svcState.wakeLockHeld,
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
                            logs = svcState.logs,
                        )
                    }
                }
            }
            service.refreshShizukuState()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            serviceStateJob?.cancel()
            serviceStateJob = null
            boundService = null
        }
    }

    init {
        bindToService()
        refreshEnvironmentState()
    }

    private fun bindToService() {
        val app = getApplication<Application>()
        val intent = Intent(app, SyncBeatService::class.java)
        isServiceBound = app.bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
    }

    fun refreshEnvironmentState() {
        val batteryUnrestricted = checkBatteryUnrestricted()
        val notificationsGranted = checkNotificationsGranted()
        _uiState.update {
            it.copy(
                batteryUnrestricted = batteryUnrestricted,
                notificationsGranted = notificationsGranted,
                targetApps = loadTargetApps(previous = it.targetApps),
            )
        }
        boundService?.refreshShizukuState()
    }

    fun refreshShizukuState() {
        refreshEnvironmentState()
    }

    fun requestShizukuPermission() {
        boundService?.requestShizukuPermission()
    }

    fun onNotificationPermissionResult(granted: Boolean) {
        _uiState.update { it.copy(notificationsGranted = granted) }
        logEvent("POST_NOTIFICATIONS permission result: granted=$granted")
    }

    fun logEvent(message: String) {
        boundService?.appendAppLog(message)
    }

    fun toggleApp(packageName: String) {
        val s = _uiState.value
        if (s.isCapturing || s.isBusyStarting) return
        _uiState.update { state ->
            state.copy(
                targetApps = state.targetApps.map { app ->
                    if (app.packageName == packageName) app.copy(isSelected = !app.isSelected) else app
                },
            )
        }
    }

    fun startCapture() {
        val s = _uiState.value
        if (s.shizukuStatus != ShizukuStatus.READY) {
            logEvent("Start blocked: Shizuku status is ${s.shizukuStatus.label}")
            return
        }
        val packages = s.targetApps.filter { it.isSelected }.map { it.packageName }.toTypedArray()
        if (packages.isEmpty()) {
            logEvent("Start blocked: no target apps checked")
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
        val targets = s.targetApps.joinToString { app ->
            "${app.displayName}[selected=${app.isSelected},installed=${app.isInstalled}]"
        }
        return buildString {
            appendLine("=== SyncBeat Phase 2 Diagnostics ===")
            appendLine("App: com.syncbeat.app v${BuildConfig.VERSION_NAME} (code ${BuildConfig.VERSION_CODE})")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE}, SDK ${Build.VERSION.SDK_INT})")
            appendLine("Build: ${Build.DISPLAY}")
            appendLine("Shizuku: ${s.shizukuStatus.label} (uid=${s.shizukuUid ?: "n/a"}, userService=${s.userServiceConnected})")
            appendLine(
                "Power/Perms: batteryUnrestricted=${s.batteryUnrestricted} " +
                    "notificationsGranted=${s.notificationsGranted} wakeLockHeld=${s.wakeLockHeld}",
            )
            appendLine("Targets: $targets")
            appendLine("Mode: 48 kHz stereo (allowPrivilegedPlaybackCapture=false)")
            appendLine("Session: ${s.sessionMode.name} summary=\"${s.statusSummary}\"")
            appendLine("OboeStream: ${s.streamInfo}")
            appendLine(
                String.format(
                    Locale.US,
                    "Telemetry: rms=%.4f (%.1f dB) nonZero=%d total=%d elapsed=%dms " +
                        "bufferFill=%.1fms primed=%s xruns=%d rate=%d burst=%d " +
                        "reprimes=%d trims=%d drops=%d lastError=%d",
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
            appendLine("--- LOG ---")
            for (line in s.logs) {
                appendLine(line)
            }
        }
    }

    override fun onCleared() {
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

    private fun loadTargetApps(previous: List<TargetAppState> = emptyList()): List<TargetAppState> {
        val pm = getApplication<Application>().packageManager
        val previousSelection = previous.associateBy({ it.packageName }, { it.isSelected })
        return TargetApps.defaults.map { app ->
            val installed = try {
                pm.getApplicationInfo(app.packageName, PackageManager.ApplicationInfoFlags.of(0L))
                true
            } catch (_: PackageManager.NameNotFoundException) {
                false
            } catch (_: Throwable) {
                false
            }
            TargetAppState(
                displayName = app.displayName,
                packageName = app.packageName,
                isSelected = previousSelection[app.packageName] ?: true,
                isInstalled = installed,
            )
        }
    }
}
