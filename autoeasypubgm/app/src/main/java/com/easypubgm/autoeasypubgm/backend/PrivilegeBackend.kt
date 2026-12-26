package com.easypubgm.autoeasypubgm.backend

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Binder
import android.os.IBinder
import com.easypubgm.autoeasypubgm.BuildConfig
import com.easypubgm.autoeasypubgm.PrivilegeMode
import com.easypubgm.autoeasypubgm.ResolutionPreset
import com.easypubgm.autoeasypubgm.daemon.IDisplayUserService
import com.easypubgm.autoeasypubgm.daemon.RootDisplayDaemon
import com.easypubgm.autoeasypubgm.daemon.ShizukuDisplayUserService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import rikka.shizuku.Shizuku
import java.io.BufferedReader
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.TimeUnit

data class BackendStartResult(
    val backendKind: String,
    val uid: Int,
    val displayId: Int,
    val port: Int,
    val width: Int,
    val height: Int,
    val dpi: Int,
    val tier: String,
    val actualFlagsHex: String,
    val tierError: String,
    val actualUniqueId: String,
    val uinputReady: Boolean,
    val uinputError: String,
    val token: String,
    val client: DaemonClient
)

data class PrivilegeAvailability(
    val rootAvailable: Boolean,
    val shizukuRunning: Boolean,
    val shizukuGranted: Boolean,
    val shizukuUid: Int
)

interface ActiveBackend {
    val result: BackendStartResult
    fun stop()
}

object PrivilegeHelper {
    private const val SHIZUKU_REQ_CODE = 10042
    private val processClientToken = Binder()

    fun checkAvailability(): PrivilegeAvailability {
        val rootOk = checkRoot()
        val shizukuRunning = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        val shizukuGranted = if (shizukuRunning) {
            runCatching {
                !Shizuku.isPreV11() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
            }.getOrDefault(false)
        } else {
            false
        }
        val shizukuUid = if (shizukuRunning) {
            runCatching { Shizuku.getUid() }.getOrDefault(-1)
        } else {
            -1
        }
        return PrivilegeAvailability(rootOk, shizukuRunning, shizukuGranted, shizukuUid)
    }

    fun requestShizukuPermission(): Boolean {
        return runCatching {
            if (!Shizuku.pingBinder() || Shizuku.isPreV11()) return false
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) return true
            Shizuku.requestPermission(SHIZUKU_REQ_CODE)
            true
        }.getOrDefault(false)
    }

    fun checkRoot(): Boolean {
        return runCatching {
            val proc = ProcessBuilder("su", "-c", "id -u").redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader(StandardCharsets.UTF_8).readText().trim()
            val ok = proc.waitFor(4, TimeUnit.SECONDS)
            if (!ok) {
                proc.destroyForcibly()
                return false
            }
            proc.exitValue() == 0 && out == "0"
        }.getOrDefault(false)
    }

    private fun shQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    /**
     * Restores PLAY_AUDIO and TAKE_AUDIO_FOCUS appops to default without starting a VirtualDisplay.
     */
    suspend fun restoreGameAudioDirect(
        context: Context,
        pkg: String,
        mode: PrivilegeMode
    ): Result<String> = withContext(Dispatchers.IO) {
        val avail = checkAvailability()
        val tryShizuku = mode != PrivilegeMode.ROOT && avail.shizukuRunning && avail.shizukuGranted
        val tryRoot = mode != PrivilegeMode.SHIZUKU && avail.rootAvailable

        if (tryShizuku) {
            val shzRes = runCatching {
                val args = Shizuku.UserServiceArgs(
                    ComponentName(context.packageName, ShizukuDisplayUserService::class.java.name)
                )
                    .daemon(false)
                    .processNameSuffix("vd_audio_fix")
                    .debuggable(BuildConfig.DEBUG)
                    .version(BuildConfig.VERSION_CODE)
                val deferred = CompletableDeferred<IDisplayUserService>()
                val conn = object : ServiceConnection {
                    override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                        if (service != null) deferred.complete(IDisplayUserService.Stub.asInterface(service))
                    }
                    override fun onServiceDisconnected(name: ComponentName?) {
                        if (!deferred.isCompleted) deferred.completeExceptionally(IllegalStateException("Shizuku 断开"))
                    }
                }
                Shizuku.bindUserService(args, conn)
                try {
                    val svc = withTimeout(8_000L) { deferred.await() }
                    val r = svc.restoreAudioOps(pkg)
                    if (r.startsWith("ERR:")) throw IllegalStateException(r)
                    "shizuku:$r"
                } finally {
                    runCatching { Shizuku.unbindUserService(args, conn, true) }
                }
            }
            if (shzRes.isSuccess) return@withContext shzRes
            if (!tryRoot) return@withContext shzRes
        }

        if (tryRoot) {
            return@withContext runCatching {
                val cmd = "cmd appops set ${shQuote(pkg)} PLAY_AUDIO allow" +
                    " && cmd appops set ${shQuote(pkg)} TAKE_AUDIO_FOCUS allow"
                val proc = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
                val out = proc.inputStream.bufferedReader(StandardCharsets.UTF_8).readText().trim()
                val finished = proc.waitFor(6, TimeUnit.SECONDS)
                if (!finished) {
                    proc.destroyForcibly()
                    throw IllegalStateException("Root 恢复超时")
                }
                if (proc.exitValue() != 0) throw IllegalStateException(out.ifBlank { "code=${proc.exitValue()}" })
                "root:allow"
            }
        }

        Result.failure(IllegalStateException("无可用特权后端恢复声音（请启动 Shizuku 或授予 Root）"))
    }

    fun restoreGameAudioRootBlocking(pkg: String): Boolean {
        return runCatching {
            val cmd = "cmd appops set ${shQuote(pkg)} PLAY_AUDIO allow" +
                " && cmd appops set ${shQuote(pkg)} TAKE_AUDIO_FOCUS allow"
            val proc = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
            val finished = proc.waitFor(6, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                return false
            }
            proc.exitValue() == 0
        }.getOrDefault(false)
    }

    suspend fun start(
        context: Context,
        mode: PrivilegeMode,
        preset: ResolutionPreset,
        fps: Float,
        onLog: (String) -> Unit
    ): ActiveBackend = withContext(Dispatchers.IO) {
        val avail = checkAvailability()
        val token = UUID.randomUUID().toString().replace("-", "")

        when (mode) {
            PrivilegeMode.SHIZUKU -> {
                if (!avail.shizukuRunning) throw IllegalStateException("Shizuku 未运行，请先启动 Shizuku 服务")
                if (!avail.shizukuGranted) throw IllegalStateException("未授予 Shizuku 权限，请先在设置中授权")
                startShizuku(context, preset, fps, token, onLog)
            }
            PrivilegeMode.ROOT -> {
                if (!avail.rootAvailable) throw IllegalStateException("Root 不可用（su id -u != 0）")
                startRoot(context, preset, fps, token, onLog)
            }
            PrivilegeMode.AUTO -> {
                if (avail.shizukuRunning && avail.shizukuGranted) {
                    try {
                        return@withContext startShizuku(context, preset, fps, token, onLog)
                    } catch (e: Throwable) {
                        onLog("Shizuku 启动失败(${e.message})，尝试回退 Root")
                        if (!avail.rootAvailable) throw e
                    }
                }
                if (avail.rootAvailable) {
                    startRoot(context, preset, fps, token, onLog)
                } else if (avail.shizukuRunning) {
                    throw IllegalStateException("检测到 Shizuku 正在运行，请先点击「授权 Shizuku」")
                } else {
                    throw IllegalStateException("无可用特权后端：请启动并授权 Shizuku，或授予本应用 Root 权限")
                }
            }
        }
    }

    private suspend fun startRoot(
        context: Context,
        preset: ResolutionPreset,
        fps: Float,
        token: String,
        onLog: (String) -> Unit
    ): ActiveBackend {
        val apkPath = context.applicationInfo.sourceDir
        val clsName = RootDisplayDaemon::class.java.name
        val cmd = "CLASSPATH='${apkPath.replace("'", "'\\''")}' " +
            "app_process /system/bin $clsName " +
            "${preset.width} ${preset.height} ${preset.dpi} $fps HDMI-Display ext-hdmi-0 $token"

        onLog("启动 Root 守护进程 (${preset.width}x${preset.height}@${preset.dpi}dpi ${fps.toInt()}fps)")
        val proc = ProcessBuilder("su", "-c", cmd).start()

        Thread({
            runCatching {
                BufferedReader(InputStreamReader(proc.errorStream, StandardCharsets.UTF_8)).use { br ->
                    while (true) {
                        val line = br.readLine() ?: break
                        if (line.isNotBlank()) onLog("[Daemon] $line")
                    }
                }
            }
        }, "ae-root-stderr").apply { isDaemon = true; start() }

        val stdout = BufferedReader(InputStreamReader(proc.inputStream, StandardCharsets.UTF_8))
        val readyJson = withTimeout(12_000L) {
            var found: JSONObject? = null
            while (true) {
                val line = stdout.readLine() ?: throw IllegalStateException("Root 守护进程意外退出")
                if (line.startsWith("DAEMON_READY ")) {
                    found = JSONObject(line.removePrefix("DAEMON_READY ").trim())
                    break
                } else if (line.startsWith("DAEMON_ERROR ")) {
                    val errObj = JSONObject(line.removePrefix("DAEMON_ERROR ").trim())
                    throw IllegalStateException(errObj.optString("error", "守护进程启动失败"))
                } else if (line.isNotBlank()) {
                    onLog("[DaemonOut] $line")
                }
            }
            found
        }

        Thread({
            runCatching {
                while (stdout.readLine() != null) {
                    // drain
                }
            }
        }, "ae-root-stdout").apply { isDaemon = true; start() }

        val result = parseStartResult("root", readyJson, token)
        return object : ActiveBackend {
            override val result = result
            override fun stop() {
                result.client.quit()
                runCatching { proc.outputStream.close() }
                runCatching {
                    if (!proc.waitFor(3500, TimeUnit.MILLISECONDS)) {
                        proc.destroyForcibly()
                    }
                }
            }
        }
    }

    private suspend fun startShizuku(
        context: Context,
        preset: ResolutionPreset,
        fps: Float,
        token: String,
        onLog: (String) -> Unit
    ): ActiveBackend {
        onLog("绑定 Shizuku UserService (${preset.width}x${preset.height}@${preset.dpi}dpi ${fps.toInt()}fps)")
        val args = Shizuku.UserServiceArgs(
            ComponentName(context.packageName, ShizukuDisplayUserService::class.java.name)
        )
            .daemon(false)
            .processNameSuffix("vd_daemon")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)

        val binderDeferred = CompletableDeferred<IDisplayUserService>()
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                if (service != null) {
                    binderDeferred.complete(IDisplayUserService.Stub.asInterface(service))
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                if (!binderDeferred.isCompleted) {
                    binderDeferred.completeExceptionally(IllegalStateException("Shizuku UserService 连接断开"))
                }
            }
        }

        Shizuku.bindUserService(args, conn)
        val svc = try {
            withTimeout(12_000L) { binderDeferred.await() }
        } catch (e: Throwable) {
            runCatching { Shizuku.unbindUserService(args, conn, true) }
            throw e
        }

        val respStr = try {
            svc.startVirtualDisplay(
                preset.width,
                preset.height,
                preset.dpi,
                fps,
                "HDMI-Display",
                "ext-hdmi-0",
                token,
                processClientToken
            )
        } catch (e: Throwable) {
            runCatching { svc.stopAndDestroy() }
            runCatching { Shizuku.unbindUserService(args, conn, true) }
            throw e
        }

        val json = JSONObject(respStr)
        if (json.has("error") && json.optString("error").isNotBlank()) {
            val err = json.optString("error")
            runCatching { svc.stopAndDestroy() }
            runCatching { Shizuku.unbindUserService(args, conn, true) }
            throw IllegalStateException(err)
        }

        val kind = if (json.optInt("uid", -1) == 0) "shizuku-root" else "shizuku"
        val result = parseStartResult(kind, json, token)
        return object : ActiveBackend {
            override val result = result
            override fun stop() {
                runCatching { result.client.quit() }
                runCatching { svc.stopAndDestroy() }
                runCatching { Shizuku.unbindUserService(args, conn, true) }
            }
        }
    }

    private fun parseStartResult(kind: String, json: JSONObject, token: String): BackendStartResult {
        val displayId = json.optInt("displayId", -1)
        val port = json.optInt("port", -1)
        if (displayId <= 0 || port <= 0) {
            throw IllegalStateException("无效的虚拟屏返回值: $json")
        }
        return BackendStartResult(
            backendKind = kind,
            uid = json.optInt("uid", -1),
            displayId = displayId,
            port = port,
            width = json.optInt("width", 1920),
            height = json.optInt("height", 864),
            dpi = json.optInt("dpi", 336),
            tier = json.optString("tier", ""),
            actualFlagsHex = json.optString("actualFlagsHex", ""),
            tierError = json.optString("tierError", ""),
            actualUniqueId = json.optString("actualUniqueId", ""),
            uinputReady = json.optBoolean("uinputReady", false),
            uinputError = json.optString("uinputError", ""),
            token = token,
            client = DaemonClient(port, token)
        )
    }
}
