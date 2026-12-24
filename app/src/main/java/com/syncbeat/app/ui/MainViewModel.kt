package com.syncbeat.app.ui

import android.app.Application
import android.content.ComponentName
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.syncbeat.app.BuildConfig
import com.syncbeat.app.shizuku.AudioCaptureUserService
import com.syncbeat.app.shizuku.IAudioCaptureCallback
import com.syncbeat.app.shizuku.IAudioCaptureService
import com.syncbeat.app.shizuku.TargetApps
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

enum class ShizukuStatus(val label: String) {
    NOT_RUNNING("Not Running"),
    PERMISSION_NEEDED("Permission Needed"),
    READY("Ready"),
}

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
    val isBusyStarting: Boolean = false,
    val isCapturing: Boolean = false,
    val allowPrivilegedCapture: Boolean = false,
    val statusSummary: String = "Idle",
    val targetApps: List<TargetAppState> = emptyList(),
    val rmsAmplitude: Double = 0.0,
    val rmsDb: Double = -96.0,
    val totalFrames: Long = 0L,
    val nonZeroFrames: Long = 0L,
    val elapsedMs: Long = 0L,
    val logs: List<String> = emptyList(),
)

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val diagnosticsLog = DiagnosticsLog()
    private val listenersRegistered = AtomicBoolean(false)
    private val serviceBound = AtomicBoolean(false)
    private val pendingStart = AtomicBoolean(false)
    private val tornDown = AtomicBoolean(false)

    @Volatile
    private var captureService: IAudioCaptureService? = null

    private val userServiceArgs = Shizuku.UserServiceArgs(
        ComponentName(application, AudioCaptureUserService::class.java),
    )
        .daemon(false)
        .processNameSuffix("audio_capture")
        .debuggable(BuildConfig.DEBUG)
        .version(BuildConfig.VERSION_CODE)

    private val _uiState = MutableStateFlow(
        MainUiState(targetApps = loadTargetApps()),
    )
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        appendAppLog("Shizuku binder received")
        refreshShizukuState()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        appendAppLog("Shizuku binder died")
        captureService = null
        serviceBound.set(false)
        pendingStart.set(false)
        _uiState.update {
            it.copy(
                shizukuStatus = ShizukuStatus.NOT_RUNNING,
                shizukuUid = null,
                userServiceConnected = false,
                isBusyStarting = false,
                isCapturing = false,
                statusSummary = "Shizuku binder died",
            )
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
                _uiState.update { it.copy(logs = updated) }
            }
        }

        override fun onTelemetry(
            rmsAmplitude: Double,
            rmsDb: Double,
            totalFrames: Long,
            nonZeroFrames: Long,
            elapsedMs: Long,
        ) {
            _uiState.update {
                it.copy(
                    rmsAmplitude = rmsAmplitude,
                    rmsDb = rmsDb,
                    totalFrames = totalFrames,
                    nonZeroFrames = nonZeroFrames,
                    elapsedMs = elapsedMs,
                )
            }
        }

        override fun onStateChanged(capturing: Boolean, summary: String?) {
            _uiState.update {
                it.copy(
                    isCapturing = capturing,
                    isBusyStarting = false,
                    statusSummary = summary ?: if (capturing) "Capturing" else "Stopped",
                )
            }
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            if (service == null || !service.pingBinder()) {
                appendAppLog("ERROR: UserService connected with null/dead IBinder")
                _uiState.update {
                    it.copy(
                        userServiceConnected = false,
                        isBusyStarting = false,
                        statusSummary = "UserService binder invalid",
                    )
                }
                return
            }
            captureService = IAudioCaptureService.Stub.asInterface(service)
            serviceBound.set(true)
            appendAppLog("UserService connected: ${name?.flattenToShortString() ?: "unknown"}")
            _uiState.update { it.copy(userServiceConnected = true) }

            if (pendingStart.getAndSet(false)) {
                dispatchStartCapture()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            appendAppLog("UserService disconnected: ${name?.flattenToShortString() ?: "unknown"}")
            captureService = null
            serviceBound.set(false)
            pendingStart.set(false)
            _uiState.update {
                it.copy(
                    userServiceConnected = false,
                    isBusyStarting = false,
                    isCapturing = false,
                    statusSummary = "UserService disconnected",
                )
            }
        }
    }

    init {
        appendAppLog(
            "SyncBeat v${BuildConfig.VERSION_NAME} initialized " +
                "(SDK ${Build.VERSION.SDK_INT}, ${Build.MANUFACTURER} ${Build.MODEL})",
        )
        val apps = _uiState.value.targetApps
        for (app in apps) {
            appendAppLog("Target ${app.displayName} (${app.packageName}): installed=${app.isInstalled}")
        }
        registerShizukuListeners()
        refreshShizukuState()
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

    fun refreshShizukuState() {
        val alive = try {
            Shizuku.pingBinder()
        } catch (_: Throwable) {
            false
        }
        if (!alive) {
            _uiState.update {
                it.copy(
                    shizukuStatus = ShizukuStatus.NOT_RUNNING,
                    shizukuUid = null,
                    userServiceConnected = false,
                    isCapturing = false,
                    isBusyStarting = false,
                )
            }
            return
        }

        if (Shizuku.isPreV11()) {
            appendAppLog("ERROR: Shizuku pre-v11 is unsupported")
            _uiState.update {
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
        _uiState.update {
            it.copy(
                shizukuStatus = status,
                shizukuUid = uid,
                targetApps = loadTargetApps(previous = it.targetApps),
            )
        }
    }

    fun requestShizukuPermission() {
        val alive = try {
            Shizuku.pingBinder()
        } catch (_: Throwable) {
            false
        }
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

    fun toggleApp(packageName: String) {
        if (_uiState.value.isCapturing || _uiState.value.isBusyStarting) return
        _uiState.update { state ->
            state.copy(
                targetApps = state.targetApps.map { app ->
                    if (app.packageName == packageName) app.copy(isSelected = !app.isSelected) else app
                },
            )
        }
    }

    fun setPrivilegedCapture(enabled: Boolean) {
        if (_uiState.value.isCapturing || _uiState.value.isBusyStarting) return
        _uiState.update { it.copy(allowPrivilegedCapture = enabled) }
        val mode = if (enabled) "16 kHz mono (privileged=true)" else "48 kHz stereo (privileged=false)"
        appendAppLog("Capture mode set to $mode")
    }

    fun startCapture() {
        val state = _uiState.value
        if (state.shizukuStatus != ShizukuStatus.READY) {
            appendAppLog("Start blocked: Shizuku status is ${state.shizukuStatus.label}")
            return
        }
        val selected = state.targetApps.filter { it.isSelected }
        if (selected.isEmpty()) {
            appendAppLog("Start blocked: no target apps checked")
            return
        }
        if (state.isCapturing || state.isBusyStarting) return

        _uiState.update {
            it.copy(
                isBusyStarting = true,
                rmsAmplitude = 0.0,
                rmsDb = -96.0,
                totalFrames = 0L,
                nonZeroFrames = 0L,
                elapsedMs = 0L,
                statusSummary = "Binding Shizuku UserService...",
            )
        }

        val current = captureService
        if (current != null && runCatching { current.asBinder().pingBinder() }.getOrDefault(false)) {
            dispatchStartCapture()
            return
        }

        pendingStart.set(true)
        appendAppLog("Binding AudioCaptureUserService (daemon=false)...")
        try {
            Shizuku.bindUserService(userServiceArgs, serviceConnection)
            serviceBound.set(true)
        } catch (t: Throwable) {
            pendingStart.set(false)
            serviceBound.set(false)
            appendAppLog("ERROR binding UserService:\n${Log.getStackTraceString(t)}")
            _uiState.update {
                it.copy(
                    isBusyStarting = false,
                    statusSummary = "Bind failed: ${t.javaClass.simpleName}",
                )
            }
        }
    }

    private fun dispatchStartCapture() {
        val service = captureService ?: run {
            appendAppLog("ERROR: dispatchStartCapture called with null service")
            _uiState.update { it.copy(isBusyStarting = false, statusSummary = "Service unavailable") }
            return
        }
        val state = _uiState.value
        val packages = state.targetApps
            .filter { it.isSelected }
            .map { it.packageName }
            .toTypedArray()
        val privileged = state.allowPrivilegedCapture
        val modeLabel = if (privileged) "16 kHz mono (privileged=true)" else "48 kHz stereo (privileged=false)"
        appendAppLog("Invoking startCapture(${packages.joinToString()}, mode=$modeLabel)")
        _uiState.update { it.copy(statusSummary = "Registering AudioPolicy ($modeLabel)...") }

        viewModelScope.launch(Dispatchers.IO) {
            try {
                service.startCapture(packages, privileged, captureCallback)
            } catch (t: Throwable) {
                appendAppLog("ERROR calling startCapture:\n${Log.getStackTraceString(t)}")
                _uiState.update {
                    it.copy(
                        isBusyStarting = false,
                        isCapturing = false,
                        statusSummary = "IPC error: ${t.javaClass.simpleName}",
                    )
                }
            }
        }
    }

    fun stopCapture() {
        pendingStart.set(false)
        val service = captureService
        if (service == null) {
            _uiState.update {
                it.copy(
                    isCapturing = false,
                    isBusyStarting = false,
                    statusSummary = "Stopped",
                )
            }
            return
        }
        appendAppLog("Requesting stopCapture()...")
        _uiState.update { it.copy(statusSummary = "Stopping capture...") }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                service.stopCapture()
            } catch (t: Throwable) {
                appendAppLog("ERROR calling stopCapture:\n${Log.getStackTraceString(t)}")
                _uiState.update {
                    it.copy(
                        isCapturing = false,
                        isBusyStarting = false,
                        statusSummary = "Stopped (IPC error)",
                    )
                }
            }
        }
    }

    fun clearLog() {
        _uiState.update { it.copy(logs = diagnosticsLog.clear()) }
        appendAppLog("Log cleared")
    }

    fun buildCopyableReport(): String {
        val s = _uiState.value
        val targets = s.targetApps.joinToString { app ->
            "${app.displayName}[selected=${app.isSelected},installed=${app.isInstalled}]"
        }
        return buildString {
            appendLine("=== SyncBeat Phase 1 Diagnostics ===")
            appendLine("App: com.syncbeat.app v${BuildConfig.VERSION_NAME} (code ${BuildConfig.VERSION_CODE})")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE}, SDK ${Build.VERSION.SDK_INT})")
            appendLine("Build: ${Build.DISPLAY}")
            appendLine("Shizuku: ${s.shizukuStatus.label} (uid=${s.shizukuUid ?: "n/a"}, userService=${s.userServiceConnected})")
            appendLine("Targets: $targets")
            val modeLine = if (s.allowPrivilegedCapture) {
                "16 kHz mono (allowPrivilegedPlaybackCapture=true)"
            } else {
                "48 kHz stereo (allowPrivilegedPlaybackCapture=false)"
            }
            appendLine("Mode: $modeLine")
            appendLine(
                String.format(
                    Locale.US,
                    "State: capturing=%s summary=\"%s\" rms=%.4f (%.1f dB) nonZero=%d total=%d elapsed=%dms",
                    s.isCapturing,
                    s.statusSummary,
                    s.rmsAmplitude,
                    s.rmsDb,
                    s.nonZeroFrames,
                    s.totalFrames,
                    s.elapsedMs,
                ),
            )
            appendLine("--- LOG ---")
            for (line in s.logs) {
                appendLine(line)
            }
        }
    }

    fun teardown() {
        if (!tornDown.compareAndSet(false, true)) return
        pendingStart.set(false)

        val service = captureService
        captureService = null

        if (service != null) {
            try {
                if (service.asBinder().pingBinder()) {
                    service.stopCapture()
                }
            } catch (t: Throwable) {
                Log.w(TAG, "stopCapture during teardown failed", t)
            }
        }

        if (serviceBound.getAndSet(false)) {
            try {
                Shizuku.unbindUserService(userServiceArgs, serviceConnection, true)
            } catch (t: Throwable) {
                Log.w(TAG, "unbindUserService during teardown failed", t)
            }
        }

        if (listenersRegistered.compareAndSet(true, false)) {
            try {
                Shizuku.removeBinderReceivedListener(binderReceivedListener)
                Shizuku.removeBinderDeadListener(binderDeadListener)
                Shizuku.removeRequestPermissionResultListener(permissionResultListener)
            } catch (t: Throwable) {
                Log.w(TAG, "remove Shizuku listeners failed", t)
            }
        }
    }

    override fun onCleared() {
        teardown()
        super.onCleared()
    }

    private fun appendAppLog(message: String) {
        Log.i(TAG, message)
        val updated = diagnosticsLog.appendApp(message)
        _uiState.update { it.copy(logs = updated) }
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

    private companion object {
        const val TAG = "SyncBeatVM"
        const val SHIZUKU_PERMISSION_REQUEST_CODE = 1001
    }
}
