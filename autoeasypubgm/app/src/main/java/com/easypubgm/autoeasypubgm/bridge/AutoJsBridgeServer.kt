package com.easypubgm.autoeasypubgm.bridge

import com.easypubgm.autoeasypubgm.AppConfig
import com.easypubgm.autoeasypubgm.TouchBackend
import com.easypubgm.autoeasypubgm.backend.DaemonClient
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

interface BridgeCallbacks {
    fun getDaemonClient(): DaemonClient?
    fun getDisplayInfo(): Triple<Int, Int, Int>? // displayId, width, height
    fun getTouchBackend(): TouchBackend
    fun isPaused(): Boolean
    fun isStopRequested(): Boolean
    fun onScriptConnected(scriptPath: String)
    fun onScriptStatus(text: String)
    fun onScriptActivity()
    fun onWakeOcrRequested()
    fun onScriptDisconnected()
    fun onBridgeLog(msg: String)
}

/**
 * Loopback TCP bridge listened on 127.0.0.1:28765 for the unmodified AutoJS6 script runner.
 * Status codes: 0=OK, 1=ERR, 2=PAUSED, 3=STOP
 */
class AutoJsBridgeServer(
    private val callbacks: BridgeCallbacks
) {
    private var serverSocket: ServerSocket? = null
    private val running = AtomicBoolean(false)
    private val activeClients = AtomicInteger(0)
    private val activeSockets = CopyOnWriteArraySet<Socket>()

    fun start() {
        if (running.getAndSet(true)) return
        val ss = ServerSocket(AppConfig.BRIDGE_PORT, 16, InetAddress.getByName("127.0.0.1")).apply {
            reuseAddress = true
        }
        serverSocket = ss
        callbacks.onBridgeLog("桥接服务已启动 127.0.0.1:${AppConfig.BRIDGE_PORT}")

        Thread({
            while (running.get()) {
                try {
                    val cli = ss.accept() ?: continue
                    if (!running.get()) {
                        runCatching { cli.close() }
                        break
                    }
                    cli.tcpNoDelay = true
                    cli.soTimeout = 0
                    Thread({ serveClient(cli) }, "ae-bridge-cli").apply {
                        isDaemon = true
                        start()
                    }
                } catch (e: Throwable) {
                    if (running.get()) {
                        callbacks.onBridgeLog("桥接 accept 异常: ${e.message}")
                    }
                    break
                }
            }
        }, "ae-bridge-server").apply {
            isDaemon = true
            start()
        }
    }

    fun disconnectAllClients() {
        for (s in activeSockets) {
            runCatching { s.close() }
        }
        activeSockets.clear()
    }

    fun stop() {
        running.set(false)
        disconnectAllClients()
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    private fun writeText(dos: DataOutputStream, status: Int, text: String) {
        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        dos.writeInt(status)
        dos.writeInt(bytes.size)
        dos.write(bytes)
        dos.flush()
    }

    private fun serveClient(socket: Socket) {
        var didHello = false
        activeSockets.add(socket)
        try {
            val dis = DataInputStream(BufferedInputStream(socket.getInputStream(), 16384))
            val dos = DataOutputStream(BufferedOutputStream(socket.getOutputStream(), 65536))

            while (running.get()) {
                val cmdLen = try {
                    dis.readInt()
                } catch (_: EOFException) {
                    break
                }
                if (cmdLen < 0 || cmdLen > 256 * 1024) {
                    writeText(dos, STATUS_ERR, "BAD_CMD_LEN")
                    break
                }
                val buf = ByteArray(cmdLen)
                dis.readFully(buf, 0, cmdLen)
                val raw = buf.toString(StandardCharsets.UTF_8).trim()
                if (raw.isEmpty()) {
                    writeText(dos, STATUS_ERR, "EMPTY")
                    continue
                }
                val sp = raw.indexOf(' ')
                val op = (if (sp < 0) raw else raw.substring(0, sp)).uppercase()
                val arg = if (sp < 0) "" else raw.substring(sp + 1)

                when (op) {
                    "HELLO" -> {
                        if (callbacks.isStopRequested()) {
                            writeText(dos, STATUS_STOP, "STOP")
                            break
                        }
                        val info = callbacks.getDisplayInfo()
                        if (info == null) {
                            writeText(dos, STATUS_ERR, "NO_VIRTUAL_DISPLAY")
                            continue
                        }
                        if (!didHello) {
                            didHello = true
                            activeClients.incrementAndGet()
                        }
                        callbacks.onScriptConnected(arg.ifBlank { AppConfig.DEFAULT_SCRIPT_PATH })
                        callbacks.onScriptActivity()
                        val json = JSONObject()
                            .put("displayId", info.first)
                            .put("width", info.second)
                            .put("height", info.third)
                            .put("touchBackend", callbacks.getTouchBackend().value)
                            .put("paused", callbacks.isPaused())
                            .put("stopRequested", callbacks.isStopRequested())
                            .toString()
                        writeText(dos, STATUS_OK, json)
                    }

                    "STATE" -> {
                        callbacks.onScriptActivity()
                        when {
                            callbacks.isStopRequested() -> {
                                writeText(dos, STATUS_STOP, "STOP")
                                break
                            }
                            callbacks.isPaused() -> writeText(dos, STATUS_PAUSED, "PAUSED")
                            else -> writeText(dos, STATUS_OK, "RUN")
                        }
                    }

                    "FRAME" -> {
                        callbacks.onScriptActivity()
                        if (callbacks.isStopRequested()) {
                            writeText(dos, STATUS_STOP, "STOP")
                            break
                        }
                        if (callbacks.isPaused()) {
                            writeText(dos, STATUS_PAUSED, "PAUSED")
                            continue
                        }
                        val client = callbacks.getDaemonClient()
                        if (client == null) {
                            writeText(dos, STATUS_STOP, "NO_DAEMON")
                            continue
                        }
                        val frame = runCatching { client.grabFullFrame() }.getOrNull()
                        if (frame == null) {
                            writeText(dos, STATUS_ERR, "NO_FRAME")
                            continue
                        }
                        val len = frame.data.size
                        dos.writeInt(STATUS_OK)
                        dos.writeInt(12 + len)
                        dos.writeInt(frame.width)
                        dos.writeInt(frame.height)
                        dos.writeInt(len)
                        dos.write(frame.data, 0, len)
                        dos.flush()
                    }

                    "TAP" -> {
                        callbacks.onScriptActivity()
                        if (callbacks.isStopRequested()) {
                            writeText(dos, STATUS_STOP, "STOP")
                            break
                        }
                        if (callbacks.isPaused()) {
                            writeText(dos, STATUS_PAUSED, "PAUSED")
                            continue
                        }
                        val parts = arg.trim().split(Regex("\\s+"))
                        val client = callbacks.getDaemonClient()
                        if (client == null || parts.size < 2) {
                            writeText(dos, STATUS_ERR, "BAD_TAP")
                            continue
                        }
                        val x = parts[0].toFloat()
                        val y = parts[1].toFloat()
                        val dur = parts.getOrNull(2)?.toFloat()?.toInt() ?: 65
                        val r = client.tap(x, y, dur)
                        writeText(dos, if (r.status == 0) STATUS_OK else STATUS_ERR, r.body)
                    }

                    "PATH" -> {
                        callbacks.onScriptActivity()
                        if (callbacks.isStopRequested()) {
                            writeText(dos, STATUS_STOP, "STOP")
                            break
                        }
                        if (callbacks.isPaused()) {
                            writeText(dos, STATUS_PAUSED, "PAUSED")
                            continue
                        }
                        val parts = arg.trim().split(Regex("\\s+"))
                        val client = callbacks.getDaemonClient()
                        if (client == null || parts.size < 4) {
                            writeText(dos, STATUS_ERR, "BAD_PATH")
                            continue
                        }
                        val dur = parts[0].toFloat().toInt()
                        val count = parts[1].toInt()
                        if (count <= 0 || parts.size < 2 + count * 2) {
                            writeText(dos, STATUS_ERR, "BAD_PATH_LEN")
                            continue
                        }
                        val pts = FloatArray(count * 2)
                        for (i in 0 until count * 2) {
                            pts[i] = parts[2 + i].toFloat()
                        }
                        val r = client.path(dur, pts)
                        writeText(dos, if (r.status == 0) STATUS_OK else STATUS_ERR, r.body)
                    }

                    "STATUS" -> {
                        if (callbacks.isStopRequested()) {
                            writeText(dos, STATUS_STOP, "STOP")
                            break
                        }
                        callbacks.onScriptActivity()
                        callbacks.onScriptStatus(arg)
                        writeText(dos, STATUS_OK, "OK")
                    }

                    "LOG" -> {
                        if (callbacks.isStopRequested()) {
                            writeText(dos, STATUS_STOP, "STOP")
                            break
                        }
                        callbacks.onScriptActivity()
                        callbacks.onBridgeLog("[V2] $arg")
                        writeText(dos, STATUS_OK, "OK")
                    }

                    "WAKE_OCR" -> {
                        if (callbacks.isStopRequested()) {
                            writeText(dos, STATUS_STOP, "STOP")
                            break
                        }
                        callbacks.onScriptActivity()
                        callbacks.onWakeOcrRequested()
                        writeText(dos, STATUS_OK, "OK")
                    }

                    "BYE" -> {
                        writeText(dos, STATUS_OK, "BYE")
                        break
                    }

                    else -> writeText(dos, STATUS_ERR, "UNKNOWN_CMD: $op")
                }
            }
        } catch (_: Throwable) {
            // client closed or network error
        } finally {
            activeSockets.remove(socket)
            runCatching { socket.close() }
            if (didHello && activeClients.decrementAndGet() <= 0) {
                activeClients.set(0)
                callbacks.onScriptDisconnected()
            }
        }
    }

    companion object {
        const val STATUS_OK = 0
        const val STATUS_ERR = 1
        const val STATUS_PAUSED = 2
        const val STATUS_STOP = 3
    }
}
