package com.easypubgm.autoeasypubgm.backend

import android.util.Base64
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets

data class RawFrame(
    val width: Int,
    val height: Int,
    val data: ByteArray
)

data class PreviewFrame(
    val width: Int,
    val height: Int,
    val seq: Long,
    val data: ByteArray
)

data class DaemonResp(
    val status: Int,
    val body: String
)

class DaemonClient(
    private val port: Int,
    private val token: String
) {
    private val ctrlLock = Any()
    private val frameLock = Any()
    private val previewLock = Any()
    private val touchLock = Any()

    private var ctrlConn: Conn? = null
    private var frameConn: Conn? = null
    private var previewConn: Conn? = null
    private var touchConn: Conn? = null

    private var previewBuf = ByteArray(0)
    private var frameBuf = ByteArray(0)

    private class Conn(val socket: Socket, val dis: DataInputStream, val dos: DataOutputStream) {
        fun closeQuietly() {
            try { dos.close() } catch (_: Throwable) {}
            try { dis.close() } catch (_: Throwable) {}
            try { socket.close() } catch (_: Throwable) {}
        }
    }

    private fun openConn(timeoutMs: Int): Conn {
        val socket = Socket()
        socket.tcpNoDelay = true
        socket.soTimeout = timeoutMs
        socket.connect(InetSocketAddress("127.0.0.1", port), 3000)
        val dis = DataInputStream(BufferedInputStream(socket.getInputStream(), 65536))
        val dos = DataOutputStream(BufferedOutputStream(socket.getOutputStream(), 16384))
        val conn = Conn(socket, dis, dos)
        writeCmd(conn.dos, "AUTH $token")
        val status = dis.readInt()
        val bodyLen = dis.readInt()
        val body = readBytes(dis, bodyLen).toString(StandardCharsets.UTF_8)
        if (status != STATUS_OK) {
            conn.closeQuietly()
            throw IOException("Daemon auth failed: $body")
        }
        return conn
    }

    private fun writeCmd(dos: DataOutputStream, cmd: String) {
        val bytes = cmd.toByteArray(StandardCharsets.UTF_8)
        dos.writeInt(bytes.size)
        dos.write(bytes)
        dos.flush()
    }

    private fun readBytes(dis: DataInputStream, len: Int): ByteArray {
        if (len <= 0) return ByteArray(0)
        val out = ByteArray(len)
        dis.readFully(out, 0, len)
        return out
    }

    private fun sendText(cmd: String, useTouchChannel: Boolean = false): DaemonResp {
        val lock = if (useTouchChannel) touchLock else ctrlLock
        synchronized(lock) {
            var lastErr: Throwable? = null
            for (attempt in 0..1) {
                var conn = if (useTouchChannel) touchConn else ctrlConn
                try {
                    if (conn == null || conn.socket.isClosed) {
                        conn = openConn(15000)
                        if (useTouchChannel) touchConn = conn else ctrlConn = conn
                    }
                    writeCmd(conn.dos, cmd)
                    val status = conn.dis.readInt()
                    val bodyLen = conn.dis.readInt()
                    val body = readBytes(conn.dis, bodyLen).toString(StandardCharsets.UTF_8)
                    return DaemonResp(status, body)
                } catch (e: Throwable) {
                    lastErr = e
                    conn?.closeQuietly()
                    if (useTouchChannel) touchConn = null else ctrlConn = null
                }
            }
            throw IOException("Daemon command failed ($cmd): ${lastErr?.message}", lastErr)
        }
    }

    fun ping(): Boolean = runCatching { sendText("PING").status == STATUS_OK }.getOrDefault(false)

    fun info(): JSONObject {
        val r = sendText("INFO")
        if (r.status != STATUS_OK) throw IOException("INFO failed: ${r.body}")
        return JSONObject(r.body)
    }

    fun launchComponent(component: String): DaemonResp = sendText("LAUNCH $component")

    fun forceStop(pkg: String): DaemonResp = sendText("FORCE_STOP $pkg")

    fun isPackageAlive(pkg: String): Boolean {
        val r = runCatching { sendText("ALIVE $pkg") }.getOrNull() ?: return false
        return r.status == STATUS_OK && r.body.trim().startsWith("1")
    }

    fun setMuted(pkg: String, muted: Boolean): DaemonResp =
        sendText("MUTE $pkg ${if (muted) 1 else 0}")

    fun whitelistPackages(pkgs: List<String>): DaemonResp =
        sendText("WHITELIST ${pkgs.joinToString(" ")}")

    fun unfreezePackages(pkgs: List<String>): DaemonResp =
        sendText("UNFREEZE ${pkgs.joinToString(" ")}")

    fun watchFreezeUids(uids: List<Int>): DaemonResp =
        sendText("WATCH_FREEZE ${uids.joinToString(" ")}")

    fun wakeOcr(autojsPkg: String, rapidPkg: String, services: List<String>): DaemonResp {
        val svcArg = if (services.isNotEmpty()) " ${services.joinToString(",")}" else ""
        return sendText("WAKE_OCR $autojsPkg $rapidPkg$svcArg")
    }

    fun writeFile(path: String, bytes: ByteArray): DaemonResp {
        val b64Path = Base64.encodeToString(path.toByteArray(StandardCharsets.UTF_8), Base64.NO_WRAP)
        val b64Content = Base64.encodeToString(bytes, Base64.NO_WRAP)
        return sendText("WRITE_FILE $b64Path $b64Content")
    }

    fun fileExists(path: String): Pair<Boolean, Long> {
        val b64Path = Base64.encodeToString(path.toByteArray(StandardCharsets.UTF_8), Base64.NO_WRAP)
        val r = sendText("READ_EXISTS $b64Path")
        if (r.status != STATUS_OK) return false to 0L
        val parts = r.body.trim().split(Regex("\\s+"))
        return (parts.getOrNull(0) == "1") to (parts.getOrNull(1)?.toLongOrNull() ?: 0L)
    }

    fun startAutoJs(scriptPath: String, mode: String = "view_file"): DaemonResp {
        val b64Path = Base64.encodeToString(scriptPath.toByteArray(StandardCharsets.UTF_8), Base64.NO_WRAP)
        return sendText("START_AUTOJS $b64Path $mode")
    }

    fun sendKey(keyCode: Int): DaemonResp = sendText("KEY $keyCode", useTouchChannel = true)

    fun sendTouch(maskedAction: Int, actionIndex: Int, ids: IntArray, xs: FloatArray, ys: FloatArray) {
        val sb = StringBuilder(64)
        sb.append("TOUCH ").append(maskedAction).append(' ')
            .append(actionIndex).append(' ')
            .append(ids.size)
        for (i in ids.indices) {
            sb.append(' ').append(ids[i])
                .append(' ').append(String.format(java.util.Locale.US, "%.1f", xs[i]))
                .append(' ').append(String.format(java.util.Locale.US, "%.1f", ys[i]))
        }
        sendText(sb.toString(), useTouchChannel = true)
    }

    fun tap(x: Float, y: Float, durMs: Int): DaemonResp =
        sendText("TAP $x $y $durMs", useTouchChannel = true)

    fun path(durMs: Int, points: FloatArray): DaemonResp {
        val count = points.size / 2
        val sb = StringBuilder(64)
        sb.append("PATH ").append(durMs).append(' ').append(count)
        for (v in points) {
            sb.append(' ').append(String.format(java.util.Locale.US, "%.1f", v))
        }
        return sendText(sb.toString(), useTouchChannel = true)
    }

    fun grabFullFrame(): RawFrame? {
        synchronized(frameLock) {
            var lastErr: Throwable? = null
            for (attempt in 0..1) {
                var conn = frameConn
                try {
                    if (conn == null || conn.socket.isClosed) {
                        conn = openConn(8000)
                        frameConn = conn
                    }
                    writeCmd(conn.dos, "FRAME")
                    val status = conn.dis.readInt()
                    val bodyLen = conn.dis.readInt()
                    if (status != STATUS_OK) {
                        readBytes(conn.dis, bodyLen)
                        return null
                    }
                    val w = conn.dis.readInt()
                    val h = conn.dis.readInt()
                    val pixelLen = conn.dis.readInt()
                    if (w <= 0 || h <= 0 || pixelLen != w * h * 4 || bodyLen != 12 + pixelLen) {
                        throw IOException("Malformed FRAME header w=$w h=$h pixelLen=$pixelLen bodyLen=$bodyLen")
                    }
                    if (frameBuf.size != pixelLen) {
                        frameBuf = ByteArray(pixelLen)
                    }
                    conn.dis.readFully(frameBuf, 0, pixelLen)
                    return RawFrame(w, h, frameBuf)
                } catch (e: Throwable) {
                    lastErr = e
                    conn?.closeQuietly()
                    frameConn = null
                }
            }
            throw IOException("grabFullFrame failed: ${lastErr?.message}", lastErr)
        }
    }

    fun grabPreview(maxWidth: Int, lastSeq: Long): PreviewFrame? {
        synchronized(previewLock) {
            var lastErr: Throwable? = null
            for (attempt in 0..1) {
                var conn = previewConn
                try {
                    if (conn == null || conn.socket.isClosed) {
                        conn = openConn(4000)
                        previewConn = conn
                    }
                    writeCmd(conn.dos, "PREVIEW $maxWidth $lastSeq")
                    val status = conn.dis.readInt()
                    val bodyLen = conn.dis.readInt()
                    if (status == STATUS_UNCHANGED) {
                        if (bodyLen > 0) readBytes(conn.dis, bodyLen)
                        return null
                    }
                    if (status != STATUS_OK) {
                        readBytes(conn.dis, bodyLen)
                        return null
                    }
                    val w = conn.dis.readInt()
                    val h = conn.dis.readInt()
                    val seq = conn.dis.readLong()
                    val pixelLen = conn.dis.readInt()
                    if (w <= 0 || h <= 0 || pixelLen != w * h * 2 || bodyLen != 20 + pixelLen) {
                        throw IOException("Malformed PREVIEW header w=$w h=$h len=$pixelLen bodyLen=$bodyLen")
                    }
                    if (previewBuf.size != pixelLen) {
                        previewBuf = ByteArray(pixelLen)
                    }
                    conn.dis.readFully(previewBuf, 0, pixelLen)
                    return PreviewFrame(w, h, seq, previewBuf)
                } catch (e: Throwable) {
                    lastErr = e
                    conn?.closeQuietly()
                    previewConn = null
                }
            }
            throw IOException("grabPreview failed: ${lastErr?.message}", lastErr)
        }
    }

    fun quit() {
        runCatching { sendText("QUIT") }
        closeAll()
    }

    fun closeAll() {
        synchronized(ctrlLock) { ctrlConn?.closeQuietly(); ctrlConn = null }
        synchronized(frameLock) { frameConn?.closeQuietly(); frameConn = null }
        synchronized(previewLock) { previewConn?.closeQuietly(); previewConn = null }
        synchronized(touchLock) { touchConn?.closeQuietly(); touchConn = null }
    }

    companion object {
        const val STATUS_OK = 0
        const val STATUS_ERR = 1
        const val STATUS_UNCHANGED = 2
    }
}
