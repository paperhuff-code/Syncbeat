package com.syncbeat.app.shizuku

import android.annotation.SuppressLint
import android.app.Application
import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.util.Log
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.io.FileOutputStream
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess

/**
 * Shizuku UserService running as com.android.shell (UID 2000).
 *
 * Registers a hidden AudioPolicy with ROUTE_FLAG_LOOP_BACK ONLY and streams
 * 48 kHz / 16-bit stereo PCM chunks (240 frames / 960 bytes) into the provided pipe.
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi", "SoonBlockedPrivateApi")
class AudioCaptureUserService : IAudioCaptureService.Stub {

    private val baseContext: Context
    private val lock = Any()
    private val startupLogBuffer = ArrayDeque<String>(MAX_STARTUP_LOGS)
    private val running = AtomicBoolean(false)
    private val startEpochNs = System.nanoTime()

    private var activeCallback: IAudioCaptureCallback? = null
    private var activeDeathRecipient: IBinder.DeathRecipient? = null
    private var activePolicy: Any? = null
    private var activeRecord: AudioRecord? = null
    private var activeWritePfd: ParcelFileDescriptor? = null
    private var captureThread: Thread? = null
    private var sessionId: Long = 0L

    constructor(context: Context) : super() {
        this.baseContext = context
        initializeService("Context constructor")
    }

    constructor() : super() {
        this.baseContext = resolveFallbackSystemContext()
        initializeService("No-arg constructor fallback")
    }

    private fun initializeService(entryPath: String) {
        bufferAndLog("UserService init ($entryPath)")
        bufferAndLog(
            "Env: uid=${Process.myUid()} pid=${Process.myPid()} sdk=${Build.VERSION.SDK_INT} " +
                "device=${Build.MANUFACTURER} ${Build.MODEL} display=${Build.DISPLAY}",
        )
        bufferAndLog(
            "Context: class=${baseContext.javaClass.name} pkg=${safe { baseContext.packageName }} " +
                "opPkg=${safe { baseContext.opPackageName }} " +
                "attrPkg=${safe { baseContext.attributionSource.packageName }}",
        )
        try {
            val ok = HiddenApiBypass.addHiddenApiExemptions("")
            bufferAndLog("HiddenApiBypass.addHiddenApiExemptions(\"\") -> $ok")
        } catch (t: Throwable) {
            bufferAndLog(
                "HiddenApiBypass.addHiddenApiExemptions(\"\") FAILED:\n" +
                    Log.getStackTraceString(t),
            )
        }
    }

    override fun startCapture(
        packageNames: Array<out String>?,
        pcmWriteFd: ParcelFileDescriptor?,
        callback: IAudioCaptureCallback?,
    ) {
        var unownedWritePfd: ParcelFileDescriptor? = pcmWriteFd
        try {
            if (callback == null) {
                Log.w(TAG, "startCapture called with null callback")
                return
            }
            if (unownedWritePfd == null) {
                emitLog(callback, "ERROR: startCapture called with null pcmWriteFd")
                emitState(callback, false, "Missing PCM pipe fd")
                return
            }

            val requestedPackages = packageNames
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                ?.distinct()
                .orEmpty()

            // Ensure any prior session is cleanly torn down before adopting the new pipe fd.
            stopCaptureInternal(reason = "Restarting capture", notifyClient = false)
            replayStartupLogs(callback)

            if (requestedPackages.isEmpty()) {
                emitLog(callback, "ERROR: No target packages selected.")
                emitState(callback, false, "No target apps selected")
                return
            }

            val currentSessionId: Long
            val deathRecipient = IBinder.DeathRecipient {
                Log.w(TAG, "Client callback binder died; tearing down AudioPolicy immediately")
                stopCaptureInternal(reason = "Client binder died", notifyClient = false)
            }

            synchronized(lock) {
                sessionId += 1L
                currentSessionId = sessionId
                activeCallback = callback
                activeDeathRecipient = deathRecipient
                activeWritePfd = unownedWritePfd
                unownedWritePfd = null // Ownership transferred to activeWritePfd.
            }

            try {
                callback.asBinder().linkToDeath(deathRecipient, 0)
                emitLog(callback, "Linked IBinder.DeathRecipient to client callback")
            } catch (t: Throwable) {
                emitLog(callback, "ERROR: linkToDeath failed:\n${Log.getStackTraceString(t)}")
                stopCaptureInternal(reason = "Client binder already dead", notifyClient = false)
                return
            }

            val resolvedUids = resolvePackageUids(requestedPackages, callback)
            if (resolvedUids.isEmpty()) {
                emitLog(callback, "ERROR: Zero target UIDs resolved; aborting AudioPolicy setup.")
                stopCaptureInternal(reason = "No installed target UIDs resolved", notifyClient = true)
                return
            }

            val shellContext = buildShellContext(callback)
            var policy: Any? = null
            var record: AudioRecord? = null
            val callingUidBefore = Binder.getCallingUid()
            val callingToken = Binder.clearCallingIdentity()

            try {
                emitLog(
                    callback,
                    "Cleared Binder calling identity (was uid=$callingUidBefore, now uid=${Binder.getCallingUid()}, self=${Process.myUid()})",
                )
                val (createdPolicy, createdMix) = buildAndRegisterPolicy(
                    shellContext = shellContext,
                    targetUids = resolvedUids,
                    callback = callback,
                )
                policy = createdPolicy

                synchronized(lock) {
                    if (sessionId != currentSessionId) {
                        throw IllegalStateException("Session superseded during AudioPolicy registration")
                    }
                    activePolicy = createdPolicy
                    policy = null // Ownership transferred to activePolicy.
                }

                adoptShellIdentity(shellContext, callback)
                record = createAndStartRecordSink(shellContext, createdPolicy, createdMix, callback)

                val readerWritePfd: ParcelFileDescriptor
                synchronized(lock) {
                    if (sessionId != currentSessionId) {
                        throw IllegalStateException("Session superseded while opening AudioRecord sink")
                    }
                    activeRecord = record
                    record = null // Ownership transferred to activeRecord.
                    readerWritePfd = activeWritePfd
                        ?: throw IllegalStateException("activeWritePfd missing after initialization")
                    running.set(true)
                }

                val readerRecord = synchronized(lock) { activeRecord }
                    ?: error("activeRecord missing after initialization")
                val reader = Thread(
                    { runCaptureLoop(currentSessionId, readerRecord, readerWritePfd, callback) },
                    "SyncBeatCaptureThread",
                )
                synchronized(lock) {
                    if (sessionId == currentSessionId) {
                        captureThread = reader
                    }
                }
                if (synchronized(lock) { sessionId == currentSessionId }) {
                    reader.start()
                    val summary = "Capturing ${resolvedUids.size} app(s) @ 48 kHz stereo -> pipe"
                    emitLog(callback, "Capture started: $summary")
                    emitState(callback, true, summary)
                }
            } catch (t: Throwable) {
                val root = unwrapReflection(t)
                emitLog(
                    callback,
                    "ERROR during AudioPolicy setup:\n${Log.getStackTraceString(root)}",
                )
                if (record != null) {
                    stopRecordSafely(record!!, callback)
                    releaseRecordSafely(record!!, callback)
                }
                if (policy != null) {
                    unregisterPolicySafely(policy!!, shellContext, callback)
                }
                stopCaptureInternal(
                    reason = "Setup failed: ${root.javaClass.simpleName}: ${root.message}",
                    notifyClient = true,
                )
            } finally {
                Binder.restoreCallingIdentity(callingToken)
            }
        } finally {
            if (unownedWritePfd != null) {
                closeWritePfdSafely(unownedWritePfd!!, null)
            }
        }
    }

    override fun stopCapture() {
        val token = Binder.clearCallingIdentity()
        try {
            stopCaptureInternal(reason = "Stop requested by app", notifyClient = true)
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    override fun isCapturing(): Boolean = running.get()

    /**
     * Shizuku UserService teardown hook (AIDL transaction 16777114 / Binder code 16777115).
     */
    override fun destroy() {
        try {
            stopCaptureInternal(reason = "UserService destroy()", notifyClient = false)
        } finally {
            exitProcess(0)
        }
    }

    private fun resolvePackageUids(
        packages: List<String>,
        callback: IAudioCaptureCallback,
    ): List<Pair<String, Int>> {
        val resolved = mutableListOf<Pair<String, Int>>()
        for (pkg in packages) {
            val uid = resolveSingleUid(pkg, callback)
            if (uid != null && uid >= 0) {
                emitLog(callback, "Resolved UID: $pkg -> $uid")
                resolved.add(pkg to uid)
            } else {
                emitLog(callback, "WARN: Could not resolve UID for $pkg (not installed?)")
            }
        }
        return resolved
    }

    private fun resolveSingleUid(pkg: String, callback: IAudioCaptureCallback): Int? {
        try {
            val pm = baseContext.packageManager
            val appInfo = pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0L))
            return appInfo.uid
        } catch (t: Throwable) {
            emitLog(
                callback,
                "PackageManager.getApplicationInfo($pkg) failed (${t.javaClass.simpleName}: ${t.message}); trying IPackageManager fallback",
            )
        }

        return try {
            val activityThreadClass = Class.forName("android.app.ActivityThread")
            val ipm = activityThreadClass.getMethod("getPackageManager").invoke(null)
                ?: throw IllegalStateException("ActivityThread.getPackageManager() returned null")
            val ipmClass = ipm.javaClass
            val intType = Int::class.javaPrimitiveType!!
            val longType = Long::class.javaPrimitiveType!!
            try {
                ipmClass.getMethod("getPackageUid", String::class.java, longType, intType)
                    .invoke(ipm, pkg, 0L, 0) as Int
            } catch (_: NoSuchMethodException) {
                ipmClass.getMethod("getPackageUid", String::class.java, intType, intType)
                    .invoke(ipm, pkg, 0, 0) as Int
            }
        } catch (t: Throwable) {
            val root = unwrapReflection(t)
            emitLog(
                callback,
                "IPackageManager UID fallback failed for $pkg:\n${Log.getStackTraceString(root)}",
            )
            null
        }
    }

    private fun buildShellContext(callback: IAudioCaptureCallback): Context {
        val pkg = safe { baseContext.packageName }
        val opPkg = safe { baseContext.opPackageName }
        val attrPkg = safe { baseContext.attributionSource.packageName }
        return if (
            pkg == SHELL_PACKAGE &&
            opPkg == SHELL_PACKAGE &&
            attrPkg == SHELL_PACKAGE
        ) {
            emitLog(callback, "Using provided Context directly (already $SHELL_PACKAGE)")
            baseContext
        } else {
            emitLog(
                callback,
                "Wrapping Context as $SHELL_PACKAGE (was pkg=$pkg opPkg=$opPkg attrPkg=$attrPkg)",
            )
            ShellContextWrapper(baseContext, Process.myUid())
        }
    }

    private fun buildAndRegisterPolicy(
        shellContext: Context,
        targetUids: List<Pair<String, Int>>,
        callback: IAudioCaptureCallback,
    ): Pair<Any, Any> {
        val intType = Int::class.javaPrimitiveType!!
        val boolType = Boolean::class.javaPrimitiveType!!

        emitLog(callback, "Step 1: Loading hidden android.media.audiopolicy classes")
        val ruleClass = Class.forName("${POLICY_PKG}AudioMixingRule")
        val ruleBuilderClass = Class.forName("${POLICY_PKG}AudioMixingRule\$Builder")
        val mixClass = Class.forName("${POLICY_PKG}AudioMix")
        val mixBuilderClass = Class.forName("${POLICY_PKG}AudioMix\$Builder")
        val policyClass = Class.forName("${POLICY_PKG}AudioPolicy")
        val policyBuilderClass = Class.forName("${POLICY_PKG}AudioPolicy\$Builder")

        val mixRolePlayers = ruleClass.getField("MIX_ROLE_PLAYERS").getInt(null)
        val ruleMatchUid = ruleClass.getField("RULE_MATCH_UID").getInt(null)
        val ruleMatchUsage = ruleClass.getField("RULE_MATCH_ATTRIBUTE_USAGE").getInt(null)
        val routeFlagLoopBack = mixClass.getField("ROUTE_FLAG_LOOP_BACK").getInt(null)
        check(routeFlagLoopBack != 0 && (routeFlagLoopBack and ROUTE_RENDER_BIT) == 0) {
            "Unexpected ROUTE_FLAG_LOOP_BACK value: 0x${routeFlagLoopBack.toString(16)}"
        }
        emitLog(
            callback,
            "Constants: MIX_ROLE_PLAYERS=$mixRolePlayers RULE_MATCH_UID=$ruleMatchUid " +
                "RULE_MATCH_ATTRIBUTE_USAGE=$ruleMatchUsage ROUTE_FLAG_LOOP_BACK=0x${routeFlagLoopBack.toString(16)}",
        )

        emitLog(callback, "Step 2: Building AudioMixingRule")
        val ruleBuilder = ruleBuilderClass.getConstructor().newInstance()
        ruleBuilderClass.getMethod("setTargetMixRole", intType)
            .invoke(ruleBuilder, mixRolePlayers)

        val addMixRuleMethod = ruleBuilderClass.getMethod("addMixRule", intType, Any::class.java)
        for ((pkg, uid) in targetUids) {
            addMixRuleMethod.invoke(ruleBuilder, ruleMatchUid, Integer.valueOf(uid))
            emitLog(callback, "  + addMixRule(RULE_MATCH_UID, $uid) [$pkg]")
        }

        val mediaAttrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .build()
        addMixRuleMethod.invoke(ruleBuilder, ruleMatchUsage, mediaAttrs)
        emitLog(callback, "  + addMixRule(RULE_MATCH_ATTRIBUTE_USAGE, USAGE_MEDIA)")

        ruleBuilderClass.getMethod("allowPrivilegedPlaybackCapture", boolType)
            .invoke(ruleBuilder, false)
        emitLog(callback, "  + allowPrivilegedPlaybackCapture(false)")

        val rule = ruleBuilderClass.getMethod("build").invoke(ruleBuilder)
            ?: error("AudioMixingRule.Builder.build() returned null")
        val ruleFormatted = safe {
            ruleClass.getMethod("toFormattedString").invoke(rule)
        }
        emitLog(callback, "Built AudioMixingRule: $rule formatted=$ruleFormatted")

        emitLog(
            callback,
            "Step 3: Building AudioMix (ROUTE_FLAG_LOOP_BACK only, ${SAMPLE_RATE}Hz CHANNEL_OUT_STEREO PCM_16BIT)",
        )
        val mixFormat = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
            .build()
        val mixBuilder = mixBuilderClass.getConstructor(ruleClass).newInstance(rule)
        mixBuilderClass.getMethod("setFormat", AudioFormat::class.java).invoke(mixBuilder, mixFormat)
        mixBuilderClass.getMethod("setRouteFlags", intType).invoke(mixBuilder, routeFlagLoopBack)
        val mix = mixBuilderClass.getMethod("build").invoke(mixBuilder)
            ?: error("AudioMix.Builder.build() returned null")
        emitLog(callback, "Built AudioMix: $mix")

        emitLog(callback, "Step 4: Building AudioPolicy")
        val policyBuilder = policyBuilderClass.getConstructor(Context::class.java)
            .newInstance(shellContext)
        policyBuilderClass.getMethod("addMix", mixClass).invoke(policyBuilder, mix)
        val policy = policyBuilderClass.getMethod("build").invoke(policyBuilder)
            ?: error("AudioPolicy.Builder.build() returned null")
        emitLog(callback, "Built AudioPolicy: $policy")

        emitLog(callback, "Step 5: Registering AudioPolicy")
        val status = registerPolicy(shellContext, policyClass, policy, callback)
        emitLog(callback, "registerAudioPolicy returned status=$status (SUCCESS=0)")
        check(status == 0) { "registerAudioPolicy refused with status=$status" }

        return policy to mix
    }

    private fun registerPolicy(
        shellContext: Context,
        policyClass: Class<*>,
        policy: Any,
        callback: IAudioCaptureCallback,
    ): Int {
        return try {
            val method = AudioManager::class.java
                .getDeclaredMethod("registerAudioPolicyStatic", policyClass)
                .apply { isAccessible = true }
            emitLog(callback, "  Calling AudioManager.registerAudioPolicyStatic(AudioPolicy)")
            method.invoke(null, policy) as Int
        } catch (e: NoSuchMethodException) {
            emitLog(
                callback,
                "  registerAudioPolicyStatic missing; falling back to instance AudioManager.registerAudioPolicy",
            )
            val audioManager = shellContext.getSystemService(AudioManager::class.java)
                ?: error("AudioManager system service unavailable")
            val method = AudioManager::class.java.getMethod("registerAudioPolicy", policyClass)
            method.invoke(audioManager, policy) as Int
        }
    }

    /**
     * AudioPolicy.createAudioRecordSink(mix) attributes the recorder to
     * ActivityThread.mInitialApplication. In a Shizuku app_process, that placeholder
     * often carries package "android", which mismatches UID 2000.
     */
    private fun adoptShellIdentity(shellContext: Context, callback: IAudioCaptureCallback) {
        try {
            val activityThreadClass = Class.forName("android.app.ActivityThread")
            val activityThread = activityThreadClass.getMethod("currentActivityThread").invoke(null)
            if (activityThread == null) {
                emitLog(callback, "WARN: ActivityThread.currentActivityThread() returned null")
                return
            }
            val initialAppField = activityThreadClass.getDeclaredField("mInitialApplication")
                .apply { isAccessible = true }
            val previousApp = initialAppField.get(activityThread) as? Application
            val previousPkg = safe { previousApp?.packageName }

            val application = Application()
            ContextWrapper::class.java.getDeclaredField("mBase")
                .apply { isAccessible = true }
                .set(application, shellContext)
            initialAppField.set(activityThread, application)
            emitLog(
                callback,
                "Step 6: Adopted shell identity on ActivityThread.mInitialApplication " +
                    "(was=$previousPkg, now=${safe { application.packageName }})",
            )
        } catch (t: Throwable) {
            val root = unwrapReflection(t)
            emitLog(
                callback,
                "WARN: adoptShellIdentity failed (continuing anyway):\n${Log.getStackTraceString(root)}",
            )
        }
    }

    private fun createAndStartRecordSink(
        shellContext: Context,
        policy: Any,
        mix: Any,
        callback: IAudioCaptureCallback,
    ): AudioRecord {
        val policyClass = policy.javaClass
        val mixClass = Class.forName("${POLICY_PKG}AudioMix")
        val policyStatus = safe {
            policyClass.getDeclaredField("mStatus").apply { isAccessible = true }.get(policy)
        }
        val regId = safe {
            policyClass.getDeclaredField("mRegistrationId").apply { isAccessible = true }.get(policy)
        }
        val mixState = safe {
            mixClass.getMethod("getMixState").invoke(mix)
        }
        val modifyPerm = safe {
            shellContext.checkCallingOrSelfPermission("android.permission.MODIFY_AUDIO_ROUTING")
        }
        val capturePerm = safe {
            shellContext.checkCallingOrSelfPermission("android.permission.CAPTURE_AUDIO_OUTPUT")
        }
        emitLog(
            callback,
            "Step 7: Calling AudioPolicy.createAudioRecordSink(mix) " +
                "[callingUid=${Binder.getCallingUid()} mStatus=$policyStatus regId=$regId mixState=$mixState " +
                "MODIFY_AUDIO_ROUTING=$modifyPerm CAPTURE_AUDIO_OUTPUT=$capturePerm]",
        )
        val record = policyClass
            .getMethod("createAudioRecordSink", mixClass)
            .invoke(policy, mix) as? AudioRecord
            ?: error(
                "createAudioRecordSink returned null " +
                    "(callingUid=${Binder.getCallingUid()}, mStatus=$policyStatus, regId=$regId, MODIFY_AUDIO_ROUTING=$modifyPerm)",
            )

        emitLog(
            callback,
            "AudioRecord created: state=${record.state} sampleRate=${record.sampleRate} " +
                "channels=${record.channelCount} format=${record.audioFormat} " +
                "bufferFrames=${record.bufferSizeInFrames}",
        )
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            releaseRecordSafely(record, callback)
            error("AudioRecord not initialized (state=${record.state})")
        }

        emitLog(callback, "Step 8: Calling AudioRecord.startRecording()")
        record.startRecording()
        emitLog(callback, "AudioRecord recordingState=${record.recordingState}")
        if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            stopRecordSafely(record, callback)
            releaseRecordSafely(record, callback)
            error("AudioRecord did not enter RECORDSTATE_RECORDING (state=${record.recordingState})")
        }
        return record
    }

    private fun runCaptureLoop(
        loopSessionId: Long,
        record: AudioRecord,
        writePfd: ParcelFileDescriptor,
        callback: IAudioCaptureCallback,
    ) {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        } catch (t: Throwable) {
            emitLog(callback, "WARN: Could not raise thread priority: ${t.message}")
        }

        val buffer = ByteArray(CHUNK_BYTES)
        // Do not close outputStream here; stopCaptureInternal owns closing writePfd once after join.
        val outputStream = FileOutputStream(writePfd.fileDescriptor)
        val startedNs = SystemClock.elapsedRealtimeNanos()
        var lastSummaryLogNs = startedNs
        var totalChunks = 0L
        var totalBytes = 0L
        var stopReason = "Capture loop exited"

        try {
            while (running.get() && !Thread.currentThread().isInterrupted) {
                val active = synchronized(lock) { sessionId == loopSessionId }
                if (!active) break

                val bytesRead = record.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)
                if (bytesRead < 0) {
                    if (running.get()) {
                        emitLog(callback, "ERROR: AudioRecord.read returned error code $bytesRead")
                        stopReason = "AudioRecord read error $bytesRead"
                    }
                    break
                }
                if (bytesRead == 0) {
                    if (!running.get()) break
                    continue
                }

                try {
                    outputStream.write(buffer, 0, bytesRead)
                } catch (e: IOException) {
                    emitLog(callback, "Pipe closed (${e.javaClass.simpleName}: ${e.message}); stopping capture")
                    stopReason = "Pipe closed"
                    break
                }

                totalChunks += 1L
                totalBytes += bytesRead.toLong()

                val nowNs = SystemClock.elapsedRealtimeNanos()
                if (nowNs - lastSummaryLogNs >= SUMMARY_LOG_INTERVAL_NS) {
                    val elapsedMs = (nowNs - startedNs) / 1_000_000L
                    emitLog(
                        callback,
                        String.format(
                            Locale.US,
                            "Pipe writer: chunks=%d bytes=%d elapsed=%dms",
                            totalChunks,
                            totalBytes,
                            elapsedMs,
                        ),
                    )
                    lastSummaryLogNs = nowNs
                }
            }
        } catch (t: Throwable) {
            if (running.get()) {
                emitLog(callback, "ERROR in capture loop:\n${Log.getStackTraceString(t)}")
                stopReason = "Capture loop exception"
            }
        } finally {
            val isCurrentSession = synchronized(lock) { sessionId == loopSessionId }
            if (isCurrentSession && running.get()) {
                stopCaptureInternal(reason = stopReason, notifyClient = true)
            }
        }
    }

    private fun stopCaptureInternal(reason: String, notifyClient: Boolean) {
        val threadToJoin: Thread?
        val recordToRelease: AudioRecord?
        val policyToUnregister: Any?
        val writePfdToClose: ParcelFileDescriptor?
        val callbackToNotify: IAudioCaptureCallback?
        val recipientToUnlink: IBinder.DeathRecipient?

        synchronized(lock) {
            threadToJoin = captureThread
            recordToRelease = activeRecord
            policyToUnregister = activePolicy
            writePfdToClose = activeWritePfd
            callbackToNotify = activeCallback
            recipientToUnlink = activeDeathRecipient

            val hadResources =
                threadToJoin != null ||
                    recordToRelease != null ||
                    policyToUnregister != null ||
                    writePfdToClose != null ||
                    running.get()

            captureThread = null
            activeRecord = null
            activePolicy = null
            activeWritePfd = null
            activeCallback = null
            activeDeathRecipient = null
            running.set(false)
            sessionId += 1L

            if (!hadResources && recipientToUnlink == null) {
                return
            }
        }

        val logCallback = callbackToNotify.takeIf { notifyClient }

        // Stop AudioRecord BEFORE joining the reader thread so READ_BLOCKING unblocks
        // immediately even when Spotify / YouTube Music is paused.
        if (recordToRelease != null) {
            stopRecordSafely(recordToRelease, logCallback)
        }

        if (threadToJoin != null && threadToJoin !== Thread.currentThread()) {
            threadToJoin.interrupt()
            try {
                threadToJoin.join(THREAD_JOIN_TIMEOUT_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }

        if (recordToRelease != null) {
            releaseRecordSafely(recordToRelease, logCallback)
        }

        if (writePfdToClose != null) {
            closeWritePfdSafely(writePfdToClose, logCallback)
        }

        if (policyToUnregister != null) {
            unregisterPolicySafely(policyToUnregister, baseContext, logCallback)
        }

        if (callbackToNotify != null && recipientToUnlink != null) {
            try {
                callbackToNotify.asBinder().unlinkToDeath(recipientToUnlink, 0)
            } catch (_: NoSuchElementException) {
                // Already unlinked or binder died.
            }
        }

        Log.i(TAG, "Teardown complete: $reason")
        if (notifyClient && callbackToNotify != null) {
            emitLog(callbackToNotify, "Teardown complete: $reason")
            emitState(callbackToNotify, false, "Stopped ($reason)")
        }
    }

    private fun stopRecordSafely(record: AudioRecord, callback: IAudioCaptureCallback?) {
        try {
            if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                record.stop()
            }
        } catch (t: Throwable) {
            val msg = "WARN: AudioRecord.stop() threw: ${t.javaClass.simpleName}: ${t.message}"
            Log.w(TAG, msg)
            callback?.let { emitLog(it, msg) }
        }
    }

    private fun releaseRecordSafely(record: AudioRecord, callback: IAudioCaptureCallback?) {
        try {
            record.release()
            callback?.let { emitLog(it, "AudioRecord released") }
        } catch (t: Throwable) {
            val msg = "WARN: AudioRecord.release() threw: ${t.javaClass.simpleName}: ${t.message}"
            Log.w(TAG, msg)
            callback?.let { emitLog(it, msg) }
        }
    }

    private fun closeWritePfdSafely(pfd: ParcelFileDescriptor, callback: IAudioCaptureCallback?) {
        try {
            pfd.close()
            callback?.let { emitLog(it, "PCM pipe write fd closed") }
        } catch (t: Throwable) {
            val msg = "WARN: pcmWriteFd.close() threw: ${t.javaClass.simpleName}: ${t.message}"
            Log.w(TAG, msg)
            callback?.let { emitLog(it, msg) }
        }
    }

    private fun unregisterPolicySafely(
        policy: Any,
        context: Context,
        callback: IAudioCaptureCallback?,
    ) {
        val policyClass = try {
            Class.forName("${POLICY_PKG}AudioPolicy")
        } catch (t: Throwable) {
            Log.e(TAG, "Could not load AudioPolicy class for unregister", t)
            callback?.let { emitLog(it, "ERROR: Could not load AudioPolicy for unregister: ${t.message}") }
            return
        }

        try {
            val method = AudioManager::class.java
                .getDeclaredMethod("unregisterAudioPolicyAsyncStatic", policyClass)
                .apply { isAccessible = true }
            method.invoke(null, policy)
            callback?.let { emitLog(it, "AudioPolicy unregistered via unregisterAudioPolicyAsyncStatic") }
            return
        } catch (t: Throwable) {
            val root = unwrapReflection(t)
            Log.w(TAG, "unregisterAudioPolicyAsyncStatic failed", root)
            callback?.let {
                emitLog(it, "WARN: unregisterAudioPolicyAsyncStatic failed: ${root.message}; trying fallback")
            }
        }

        try {
            val audioManager = context.getSystemService(AudioManager::class.java)
                ?: error("AudioManager unavailable")
            val method = AudioManager::class.java.getMethod("unregisterAudioPolicy", policyClass)
            method.invoke(audioManager, policy)
            callback?.let { emitLog(it, "AudioPolicy unregistered via instance unregisterAudioPolicy") }
        } catch (t: Throwable) {
            val root = unwrapReflection(t)
            Log.e(TAG, "Failed to unregister AudioPolicy", root)
            callback?.let {
                emitLog(it, "ERROR: AudioPolicy unregister failed:\n${Log.getStackTraceString(root)}")
            }
        }
    }

    private fun bufferAndLog(message: String) {
        val line = formatServiceLog(message)
        Log.i(TAG, line)
        synchronized(startupLogBuffer) {
            if (startupLogBuffer.size >= MAX_STARTUP_LOGS) {
                startupLogBuffer.removeFirst()
            }
            startupLogBuffer.addLast(line)
        }
    }

    private fun replayStartupLogs(callback: IAudioCaptureCallback) {
        val snapshot = synchronized(startupLogBuffer) { startupLogBuffer.toList() }
        for (line in snapshot) {
            sendRawLog(callback, line)
        }
    }

    private fun emitLog(callback: IAudioCaptureCallback, message: String) {
        val line = formatServiceLog(message)
        Log.i(TAG, line)
        sendRawLog(callback, line)
    }

    private fun sendRawLog(callback: IAudioCaptureCallback, formatted: String) {
        try {
            callback.onLog(formatted)
        } catch (_: Throwable) {
            // Client disconnected; death recipient handles teardown.
        }
    }

    private fun emitState(callback: IAudioCaptureCallback, capturing: Boolean, summary: String) {
        try {
            callback.onStateChanged(capturing, summary)
        } catch (_: Throwable) {
            // Ignore dead client binder.
        }
    }

    private fun formatServiceLog(message: String): String {
        val elapsedMs = (System.nanoTime() - startEpochNs) / 1_000_000L
        val minutes = elapsedMs / 60_000L
        val seconds = (elapsedMs % 60_000L) / 1_000L
        val millis = elapsedMs % 1_000L
        return String.format(Locale.US, "[svc +%02d:%02d.%03d] %s", minutes, seconds, millis, message)
    }

    private fun resolveFallbackSystemContext(): Context {
        val activityThreadClass = Class.forName("android.app.ActivityThread")
        val current = activityThreadClass.getMethod("currentActivityThread").invoke(null)
            ?: activityThreadClass.getMethod("systemMain").invoke(null)
        return activityThreadClass.getMethod("getSystemContext").invoke(current) as Context
    }

    private fun unwrapReflection(t: Throwable): Throwable =
        if (t is InvocationTargetException) t.cause ?: t else t

    private inline fun <T> safe(block: () -> T): String =
        try {
            block().toString()
        } catch (t: Throwable) {
            "<err:${t.javaClass.simpleName}>"
        }

    private class ShellContextWrapper(
        base: Context,
        private val uid: Int,
    ) : ContextWrapper(base) {
        private val shellAttributionSource: AttributionSource =
            AttributionSource.Builder(uid)
                .setPackageName(SHELL_PACKAGE)
                .build()

        override fun getPackageName(): String = SHELL_PACKAGE

        override fun getOpPackageName(): String = SHELL_PACKAGE

        override fun getAttributionSource(): AttributionSource = shellAttributionSource

        override fun getApplicationContext(): Context = this

        override fun createAttributionContext(attributionTag: String?): Context = this
    }

    private companion object {
        const val TAG = "SyncBeatUserSvc"
        const val POLICY_PKG = "android.media.audiopolicy."
        const val SHELL_PACKAGE = "com.android.shell"
        const val SAMPLE_RATE = 48_000
        const val CHANNEL_COUNT = 2
        const val CHUNK_FRAMES = 240 // 5 ms @ 48 kHz
        const val BYTES_PER_SAMPLE = 2
        const val CHUNK_BYTES = CHUNK_FRAMES * CHANNEL_COUNT * BYTES_PER_SAMPLE // 960 bytes
        const val SUMMARY_LOG_INTERVAL_NS = 2_000_000_000L
        const val THREAD_JOIN_TIMEOUT_MS = 500L
        const val MAX_STARTUP_LOGS = 100
        const val ROUTE_RENDER_BIT = 0x1
    }
}
