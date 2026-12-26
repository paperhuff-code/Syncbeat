package com.syncbeat.app.net

import android.content.Context
import android.os.Build
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

object ControlProtocol {
    const val PROTOCOL_VERSION = 1
    const val DEFAULT_TCP_PORT = 48210
    const val DEFAULT_CLIENT_UDP_PORT = 48211
    const val DEFAULT_HOST_UDP_PORT = 48212

    const val SAMPLE_RATE = 48000
    const val CHANNELS = 2
    const val BITS = 16
    const val FRAME_COUNT = 240

    const val HEARTBEAT_INTERVAL_MS = 500L
    const val HEARTBEAT_TIMEOUT_NS = 2_000_000_000L
    const val WATCHDOG_POLL_MS = 100L
    const val CONNECT_TIMEOUT_MS = 3_000
    const val SOCKET_READ_TIMEOUT_MS = 2_500

    const val TYPE_HELLO = "HELLO"
    const val TYPE_WELCOME = "WELCOME"
    const val TYPE_REJECT = "REJECT"
    const val TYPE_STATE = "STATE"
    const val TYPE_HB = "HB"
    const val TYPE_BYE = "BYE"

    const val STATE_IDLE = "IDLE"
    const val STATE_STARTED_CAPTURE = "STARTED_CAPTURE"
    const val STATE_STARTED_TEST_BEAT = "STARTED_TEST_BEAT"
    const val STATE_STOPPED = "STOPPED"
}

data class HostSessionInfo(
    val hostIp: String,
    val hostTcpPort: Int,
    val hostUdpPort: Int,
    val peerDevice: String,
    val streamState: String,
    val sessionId: Int,
)

data class ClientPeerInfo(
    val connectionId: Long,
    val clientIp: String,
    val clientUdpPort: Int,
    val peerDevice: String,
)

/**
 * Host TCP control server accepting a single Client on wildcard 0.0.0.0:<port>.
 * Uses newline-delimited JSON with 500 ms bidirectional heartbeats and a strict
 * 2-second monotonic timeout watchdog.
 */
class HostControlServer(
    private val scope: CoroutineScope,
    private val onLog: (String) -> Unit,
    private val onClientAccepted: (ClientPeerInfo) -> Pair<Int, Pair<String, Int>>?, // returns (hostUdpPort, (streamState, sessionId)) or null to reject
    private val onClientDisconnected: (connectionId: Long, reason: String) -> Unit,
) {
    private val connIdSeq = AtomicLong(0L)
    private val lock = Any()

    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null
    private var activeConn: ActiveConnection? = null
    private var listeningPort: Int = 0

    val isListening: Boolean
        get() = synchronized(lock) { serverSocket != null && !(serverSocket?.isClosed ?: true) }

    val boundPort: Int
        get() = synchronized(lock) { listeningPort }

    fun start(preferredPort: Int = ControlProtocol.DEFAULT_TCP_PORT): Int {
        synchronized(lock) {
            val existing = serverSocket
            if (existing != null && !existing.isClosed) {
                return listeningPort
            }
        }

        val server = openServerSocket(preferredPort) ?: return -1
        val port = server.localPort
        synchronized(lock) {
            serverSocket = server
            listeningPort = port
            acceptJob = scope.launch(Dispatchers.IO) { acceptLoop(server) }
        }
        onLog("Host TCP control listening on 0.0.0.0:$port")
        return port
    }

    fun sendStreamState(state: String, sessionId: Int) {
        val conn = synchronized(lock) { activeConn } ?: return
        val json = JSONObject()
            .put("type", ControlProtocol.TYPE_STATE)
            .put("state", state)
            .put("sessionId", sessionId)
        scope.launch(Dispatchers.IO) {
            conn.sendLine(json)
        }
    }

    fun disconnectClient(reason: String, blocking: Boolean = false) {
        val conn = synchronized(lock) {
            val c = activeConn
            activeConn = null
            c
        } ?: return
        if (blocking) {
            conn.sendByeAndCloseBlocking(reason)
        } else {
            scope.launch(Dispatchers.IO) {
                conn.sendByeAndCloseBlocking(reason)
            }
        }
    }

    fun stop(blocking: Boolean = false) {
        val server: ServerSocket?
        val job: Job?
        synchronized(lock) {
            server = serverSocket
            serverSocket = null
            job = acceptJob
            acceptJob = null
            listeningPort = 0
        }
        disconnectClient(reason = "Host stopped", blocking = blocking)
        job?.cancel()
        runCatching { server?.close() }
    }

    private fun openServerSocket(preferredPort: Int): ServerSocket? {
        fun tryBind(port: Int): ServerSocket? = try {
            ServerSocket().apply {
                reuseAddress = true
                // Wildcard bind (0.0.0.0) so both Wi-Fi and Mobile Hotspot clients can connect.
                bind(InetSocketAddress(port))
            }
        } catch (_: Throwable) {
            null
        }

        return tryBind(preferredPort) ?: tryBind(0)
    }

    private fun acceptLoop(server: ServerSocket) {
        while (!server.isClosed) {
            val socket = try {
                server.accept()
            } catch (_: Throwable) {
                break
            }
            scope.launch(Dispatchers.IO) {
                handleIncomingSocket(socket)
            }
        }
    }

    private fun handleIncomingSocket(socket: Socket) {
        try {
            socket.tcpNoDelay = true
            socket.soTimeout = ControlProtocol.SOCKET_READ_TIMEOUT_MS
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))
            val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8))

            val firstLine = reader.readLine() ?: run {
                runCatching { socket.close() }
                return
            }
            val hello = JSONObject(firstLine)
            if (hello.optString("type") != ControlProtocol.TYPE_HELLO) {
                sendReject(writer, "Expected HELLO handshake")
                runCatching { socket.close() }
                return
            }

            val proto = hello.optInt("proto", -1)
            val sr = hello.optInt("sampleRate", -1)
            val ch = hello.optInt("channels", -1)
            val bits = hello.optInt("bits", -1)
            val clientUdpPort = hello.optInt("udpPort", -1)
            val peerDevice = hello.optString("device", "Unknown")

            if (proto != ControlProtocol.PROTOCOL_VERSION) {
                sendReject(writer, "Protocol mismatch (host=${ControlProtocol.PROTOCOL_VERSION}, client=$proto)")
                runCatching { socket.close() }
                return
            }
            if (sr != ControlProtocol.SAMPLE_RATE || ch != ControlProtocol.CHANNELS || bits != ControlProtocol.BITS) {
                sendReject(writer, "Format mismatch (expected 48kHz/2ch/16bit)")
                runCatching { socket.close() }
                return
            }
            if (clientUdpPort !in 1..65535) {
                sendReject(writer, "Invalid client UDP port: $clientUdpPort")
                runCatching { socket.close() }
                return
            }

            val clientIp = socket.inetAddress?.hostAddress
            if (clientIp.isNullOrBlank()) {
                sendReject(writer, "Could not determine client IP")
                runCatching { socket.close() }
                return
            }

            val connId = connIdSeq.incrementAndGet()
            val conn = ActiveConnection(
                id = connId,
                socket = socket,
                reader = reader,
                writer = writer,
            )

            val busy = synchronized(lock) {
                if (activeConn != null) {
                    true
                } else {
                    activeConn = conn
                    false
                }
            }
            if (busy) {
                sendReject(writer, "Busy: another client is already connected")
                runCatching { socket.close() }
                return
            }

            val accepted = onClientAccepted(ClientPeerInfo(connId, clientIp, clientUdpPort, peerDevice))
            if (accepted == null) {
                synchronized(lock) {
                    if (activeConn?.id == connId) activeConn = null
                }
                sendReject(writer, "Host failed to prepare UDP transport")
                runCatching { socket.close() }
                return
            }

            val (hostUdpPort, streamInfo) = accepted
            val (streamState, sessionId) = streamInfo
            val welcome = JSONObject()
                .put("type", ControlProtocol.TYPE_WELCOME)
                .put("proto", ControlProtocol.PROTOCOL_VERSION)
                .put("hostUdpPort", hostUdpPort)
                .put("sampleRate", ControlProtocol.SAMPLE_RATE)
                .put("channels", ControlProtocol.CHANNELS)
                .put("bits", ControlProtocol.BITS)
                .put("frameCount", ControlProtocol.FRAME_COUNT)
                .put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
                .put("streamState", streamState)
                .put("sessionId", sessionId)

            if (!conn.sendLine(welcome)) {
                finishConnection(conn, "Failed sending WELCOME")
                return
            }

            onLog("Client paired: $peerDevice @ $clientIp (udp=$clientUdpPort, state=$streamState)")
            conn.runLoops(
                scope = scope,
                onMessage = { msg ->
                    when (msg.optString("type")) {
                        ControlProtocol.TYPE_HB -> Unit
                        ControlProtocol.TYPE_BYE -> {
                            val why = msg.optString("reason", "Client disconnected")
                            finishConnection(conn, why)
                        }
                    }
                },
                onClosed = { why -> finishConnection(conn, why) },
            )
        } catch (t: Throwable) {
            onLog("WARN: Rejected/closed incoming TCP client: ${t.javaClass.simpleName}: ${t.message}")
            runCatching { socket.close() }
        }
    }

    private fun finishConnection(conn: ActiveConnection, reason: String) {
        val wasActive = synchronized(lock) {
            if (activeConn?.id == conn.id) {
                activeConn = null
                true
            } else {
                false
            }
        }
        conn.closeQuietly()
        if (wasActive) {
            onClientDisconnected(conn.id, reason)
        }
    }

    private fun sendReject(writer: BufferedWriter, reason: String) {
        runCatching {
            val json = JSONObject()
                .put("type", ControlProtocol.TYPE_REJECT)
                .put("reason", reason)
            writer.write(json.toString())
            writer.newLine()
            writer.flush()
        }
    }
}

/**
 * Client TCP control connection with optional TRANSPORT_WIFI socket binding,
 * 500 ms bidirectional heartbeat, and strict 2-second monotonic timeout watchdog.
 */
class ClientControlConnection(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onLog: (String) -> Unit,
    private val onConnected: (HostSessionInfo) -> Unit,
    private val onStreamState: (state: String, sessionId: Int) -> Unit,
    private val onDisconnected: (connectionId: Long, reason: String) -> Unit,
) {
    private val connIdSeq = AtomicLong(0L)
    private val lock = Any()
    private var activeConn: ActiveConnection? = null
    private var connectingSocket: Socket? = null

    fun connect(
        hostIp: String,
        hostPort: Int,
        clientUdpPort: Int,
        onAssigned: (Long) -> Unit = {},
    ): Long {
        disconnect(reason = "Reconnecting", blocking = false)
        val connId = connIdSeq.incrementAndGet()
        onAssigned(connId)

        scope.launch(Dispatchers.IO) {
            val socket = Socket()
            synchronized(lock) { connectingSocket = socket }
            try {
                socket.tcpNoDelay = true
                val boundWifi = runCatching {
                    NetworkUtils.bindSocketToWifi(context, socket)
                }.onFailure {
                    onLog("WARN: TCP bindSocket(WIFI) failed: ${it.javaClass.simpleName}: ${it.message}")
                }.getOrDefault(false)
                onLog("TCP connecting to $hostIp:$hostPort (wifiBound=$boundWifi)")

                socket.connect(InetSocketAddress(hostIp, hostPort), ControlProtocol.CONNECT_TIMEOUT_MS)
                socket.soTimeout = ControlProtocol.SOCKET_READ_TIMEOUT_MS

                val reader = BufferedReader(InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))
                val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8))
                val conn = ActiveConnection(connId, socket, reader, writer)

                synchronized(lock) {
                    if (connIdSeq.get() != connId) {
                        conn.closeQuietly()
                        return@launch
                    }
                    connectingSocket = null
                    activeConn = conn
                }

                val hello = JSONObject()
                    .put("type", ControlProtocol.TYPE_HELLO)
                    .put("proto", ControlProtocol.PROTOCOL_VERSION)
                    .put("udpPort", clientUdpPort)
                    .put("sampleRate", ControlProtocol.SAMPLE_RATE)
                    .put("channels", ControlProtocol.CHANNELS)
                    .put("bits", ControlProtocol.BITS)
                    .put("frameCount", ControlProtocol.FRAME_COUNT)
                    .put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
                if (!conn.sendLine(hello)) {
                    finishConnection(conn, "Failed sending HELLO")
                    return@launch
                }

                val replyLine = reader.readLine() ?: run {
                    finishConnection(conn, "Host closed connection during handshake")
                    return@launch
                }
                val reply = JSONObject(replyLine)
                when (reply.optString("type")) {
                    ControlProtocol.TYPE_REJECT -> {
                        val reason = reply.optString("reason", "Rejected by Host")
                        finishConnection(conn, reason)
                        return@launch
                    }

                    ControlProtocol.TYPE_WELCOME -> {
                        val proto = reply.optInt("proto", -1)
                        val hostUdpPort = reply.optInt("hostUdpPort", -1)
                        if (proto != ControlProtocol.PROTOCOL_VERSION || hostUdpPort !in 1..65535) {
                            finishConnection(conn, "Invalid WELCOME (proto=$proto, hostUdp=$hostUdpPort)")
                            return@launch
                        }
                        val info = HostSessionInfo(
                            hostIp = hostIp,
                            hostTcpPort = hostPort,
                            hostUdpPort = hostUdpPort,
                            peerDevice = reply.optString("device", "SyncBeat Host"),
                            streamState = reply.optString("streamState", ControlProtocol.STATE_IDLE),
                            sessionId = reply.optInt("sessionId", 0),
                        )
                        conn.markReceivedNow()
                        onConnected(info)
                        conn.runLoops(
                            scope = scope,
                            onMessage = { msg ->
                                when (msg.optString("type")) {
                                    ControlProtocol.TYPE_HB -> Unit
                                    ControlProtocol.TYPE_STATE -> {
                                        val st = msg.optString("state", ControlProtocol.STATE_STOPPED)
                                        val sid = msg.optInt("sessionId", 0)
                                        onStreamState(st, sid)
                                    }

                                    ControlProtocol.TYPE_BYE -> {
                                        val why = msg.optString("reason", "Host disconnected")
                                        finishConnection(conn, why)
                                    }
                                }
                            },
                            onClosed = { why -> finishConnection(conn, why) },
                        )
                    }

                    else -> finishConnection(conn, "Unexpected handshake reply")
                }
            } catch (t: Throwable) {
                synchronized(lock) {
                    if (connectingSocket === socket) connectingSocket = null
                }
                runCatching { socket.close() }
                if (connIdSeq.get() == connId) {
                    synchronized(lock) {
                        if (activeConn?.id == connId) activeConn = null
                    }
                    onDisconnected(connId, "Connect failed: ${t.javaClass.simpleName}: ${t.message}")
                }
            }
        }
        return connId
    }

    fun disconnect(reason: String, blocking: Boolean = false) {
        connIdSeq.incrementAndGet()
        val pending: Socket?
        val conn: ActiveConnection?
        synchronized(lock) {
            pending = connectingSocket
            connectingSocket = null
            conn = activeConn
            activeConn = null
        }
        if (pending != null) {
            runCatching { pending.close() }
        }
        if (conn != null) {
            if (blocking) {
                conn.sendByeAndCloseBlocking(reason)
            } else {
                scope.launch(Dispatchers.IO) {
                    conn.sendByeAndCloseBlocking(reason)
                }
            }
        }
    }

    private fun finishConnection(conn: ActiveConnection, reason: String) {
        val wasActive = synchronized(lock) {
            if (activeConn?.id == conn.id) {
                activeConn = null
                true
            } else {
                false
            }
        }
        conn.closeQuietly()
        if (wasActive) {
            onDisconnected(conn.id, reason)
        }
    }
}

private class ActiveConnection(
    val id: Long,
    private val socket: Socket,
    private val reader: BufferedReader,
    private val writer: BufferedWriter,
) {
    private val closed = AtomicBoolean(false)
    private val writeLock = Any()
    private val hbSeq = AtomicLong(0L)
    private val lastPeerRxMonoNs = AtomicLong(SystemClock.elapsedRealtimeNanos())

    private var heartbeatJob: Job? = null
    private var watchdogJob: Job? = null

    fun markReceivedNow() {
        lastPeerRxMonoNs.set(SystemClock.elapsedRealtimeNanos())
    }

    fun sendLine(json: JSONObject): Boolean {
        if (closed.get()) return false
        return try {
            synchronized(writeLock) {
                if (closed.get()) return false
                writer.write(json.toString())
                writer.newLine()
                writer.flush()
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun runLoops(
        scope: CoroutineScope,
        onMessage: (JSONObject) -> Unit,
        onClosed: (String) -> Unit,
    ) {
        markReceivedNow()
        heartbeatJob = scope.launch(Dispatchers.IO) {
            while (isActive && !closed.get()) {
                val msg = JSONObject()
                    .put("type", ControlProtocol.TYPE_HB)
                    .put("seq", hbSeq.incrementAndGet())
                if (!sendLine(msg)) {
                    onClosed("Heartbeat send failed")
                    break
                }
                delay(ControlProtocol.HEARTBEAT_INTERVAL_MS)
            }
        }
        watchdogJob = scope.launch(Dispatchers.IO) {
            while (isActive && !closed.get()) {
                delay(ControlProtocol.WATCHDOG_POLL_MS)
                val ageNs = SystemClock.elapsedRealtimeNanos() - lastPeerRxMonoNs.get()
                if (ageNs > ControlProtocol.HEARTBEAT_TIMEOUT_NS) {
                    onClosed("Heartbeat timeout (>2s)")
                    break
                }
            }
        }

        try {
            while (!closed.get()) {
                val line = reader.readLine()
                if (line == null) {
                    onClosed("Peer closed connection")
                    break
                }
                markReceivedNow()
                val msg = runCatching { JSONObject(line) }.getOrNull() ?: continue
                onMessage(msg)
            }
        } catch (t: Throwable) {
            if (!closed.get()) {
                onClosed("Connection lost (${t.javaClass.simpleName})")
            }
        } finally {
            closeQuietly()
        }
    }

    /**
     * Runs best-effort BYE write + socket close on a short helper thread so calling
     * from Service.onTaskRemoved() on the main thread never throws NetworkOnMainThreadException.
     */
    fun sendByeAndCloseBlocking(reason: String) {
        if (!closed.compareAndSet(false, true)) return
        heartbeatJob?.cancel()
        watchdogJob?.cancel()
        val helper = Thread(
            {
                runCatching {
                    synchronized(writeLock) {
                        val json = JSONObject()
                            .put("type", ControlProtocol.TYPE_BYE)
                            .put("reason", reason)
                        writer.write(json.toString())
                        writer.newLine()
                        writer.flush()
                    }
                }
                runCatching { socket.close() }
            },
            "SyncBeatTcpBye",
        ).apply { isDaemon = true }
        helper.start()
        try {
            helper.join(150L)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        runCatching { socket.close() }
    }

    fun closeQuietly() {
        if (!closed.compareAndSet(false, true)) return
        heartbeatJob?.cancel()
        watchdogJob?.cancel()
        runCatching { socket.close() }
    }
}
