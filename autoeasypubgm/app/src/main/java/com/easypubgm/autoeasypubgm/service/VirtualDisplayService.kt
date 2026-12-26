package com.easypubgm.autoeasypubgm.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.IBinder
import android.os.PowerManager
import android.view.MotionEvent
import androidx.core.app.NotificationCompat
import com.easypubgm.autoeasypubgm.AppConfig
import com.easypubgm.autoeasypubgm.BotMode
import com.easypubgm.autoeasypubgm.PrivilegeMode
import com.easypubgm.autoeasypubgm.R
import com.easypubgm.autoeasypubgm.TouchBackend
import com.easypubgm.autoeasypubgm.backend.ActiveBackend
import com.easypubgm.autoeasypubgm.backend.DaemonClient
import com.easypubgm.autoeasypubgm.backend.PreviewFrame
import com.easypubgm.autoeasypubgm.backend.PrivilegeHelper
import com.easypubgm.autoeasypubgm.engine.CalibrationStore
import com.easypubgm.autoeasypubgm.engine.NativeBotEngine
import com.easypubgm.autoeasypubgm.engine.NativeOcr
import com.easypubgm.autoeasypubgm.ui.FullscreenViewerActivity
import com.easypubgm.autoeasypubgm.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean

object PreviewHub {
    val drawLock = Any()
    @Volatile
    var activeBitmap: Bitmap? = null
    private var backBitmap: Bitmap? = null
    @Volatile
    var lastSeq: Long = -1L

    private val listeners = CopyOnWriteArraySet<() -> Unit>()

    fun addListener(l: () -> Unit) {
        listeners.add(l)
    }

    fun removeListener(l: () -> Unit) {
        listeners.remove(l)
    }

    fun publish(frame: PreviewFrame) {
        synchronized(drawLock) {
            var target = backBitmap
            if (target == null || target.width != frame.width || target.height != frame.height || target.isRecycled) {
                target = Bitmap.createBitmap(frame.width, frame.height, Bitmap.Config.RGB_565)
            }
            target.copyPixelsFromBuffer(ByteBuffer.wrap(frame.data, 0, frame.width * frame.height * 2))
            val prevActive = activeBitmap
            activeBitmap = target
            backBitmap = prevActive
            lastSeq = frame.seq
        }
        for (l in listeners) {
            runCatching { l() }
        }
    }

    fun clear() {
        synchronized(drawLock) {
            activeBitmap?.recycle()
            backBitmap?.recycle()
            activeBitmap = null
            backBitmap = null
            lastSeq = -1L
        }
        for (l in listeners) {
            runCatching { l() }
        }
    }
}

data class SessionUiState(
    val busy: Boolean = false,
    val vdRunning: Boolean = false,
    val backendKind: String = "",
    val backendUid: Int = -1,
    val displayId: Int = -1,
    val width: Int = 1920,
    val height: Int = 864,
    val dpi: Int = 336,
    val tier: String = "",
    val actualFlagsHex: String = "",
    val gameMuted: Boolean = false,
    val botRunning: Boolean = false,
    val botMode: BotMode = BotMode.DROP_SCORE,
    val scriptPaused: Boolean = false,
    val scriptStatusText: String = "",
    val lostScore: String = "",
    val currentLevel: String = "",
    val errorText: String = "",
    val logs: List<String> = emptyList()
)

class VirtualDisplayService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var config: AppConfig
    private lateinit var ocr: NativeOcr
    private lateinit var calibStore: CalibrationStore
    private lateinit var botEngine: NativeBotEngine

    private var activeBackend: ActiveBackend? = null
    private var previewJob: Job? = null
    private var watchdogJob: Job? = null
    private val previewWake = Channel<Unit>(Channel.CONFLATED)
    private var lastLoggedStatus: String = ""
    private var wakeLock: PowerManager.WakeLock? = null
    private val userStoppedBot = AtomicBoolean(false)
    private val serviceStopping = AtomicBoolean(false)
    @Volatile private var lastWhitelistRefreshAt: Long = 0L
    @Volatile private var lastThrottleRefreshAt: Long = 0L
    @Volatile private var lastWakeLockRenewAt: Long = 0L
    @Volatile private var lastGameLaunchAt: Long = 0L
    @Volatile private var lastStuckRecoveryAt: Long = 0L
    @Volatile private var gameThrottleApplied: Boolean = false
    private val logBuffer = ArrayDeque<String>(200)
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    override fun onCreate() {
        super.onCreate()
        instance = this
        config = AppConfig(this)
        _state.update { it.copy(botMode = config.load().botMode) }
        ensureChannel()

        ocr = NativeOcr(this, numThreads = 1)
        calibStore = CalibrationStore(this)
        botEngine = NativeBotEngine(this, ocr, calibStore, object : NativeBotEngine.BotCallbacks {
            override fun onStateChanged(running: Boolean, paused: Boolean) {
                _state.update { prev ->
                    prev.copy(
                        botRunning = running,
                        scriptPaused = paused,
                        scriptStatusText = when {
                            !running && userStoppedBot.get() -> "托管已停止"
                            running && (prev.scriptStatusText.isBlank() || prev.scriptStatusText == "托管已停止") -> "初始化中..."
                            else -> prev.scriptStatusText
                        }
                    )
                }
                updateNotification()
            }

            override fun onStatus(text: String) {
                if (userStoppedBot.get() || serviceStopping.get()) return
                val trimmed = text.trim()
                val m = STATUS_REGEX.find(trimmed)
                val newStatus = if (m != null) m.groupValues[3] else trimmed
                if (newStatus.isNotBlank() && newStatus != lastLoggedStatus) {
                    val isWaitPlaneRepeat = newStatus.startsWith("等机 ") && lastLoggedStatus.startsWith("等机 ")
                    if (!isWaitPlaneRepeat) {
                        lastLoggedStatus = newStatus
                        appendLog("[状态] $newStatus")
                    }
                }
                _state.update { prev ->
                    if (m != null) {
                        prev.copy(
                            botRunning = botEngine.isRunning(),
                            lostScore = m.groupValues[1],
                            currentLevel = m.groupValues[2],
                            scriptStatusText = m.groupValues[3]
                        )
                    } else {
                        prev.copy(
                            botRunning = botEngine.isRunning(),
                            scriptStatusText = trimmed
                        )
                    }
                }
                updateNotification()
            }

            override fun onScoreUpdated(totalLostScore: Int, currentLevel: String) {
                _state.update { prev ->
                    prev.copy(
                        lostScore = totalLostScore.toString(),
                        currentLevel = currentLevel.ifBlank { "-" }
                    )
                }
                updateNotification()
            }

            override fun onBlackRoomStatsUpdated(totalAliveMs: Long, matchCount: Int) {
                _state.update { prev ->
                    prev.copy(
                        lostScore = NativeBotEngine.formatDurationShort(totalAliveMs),
                        currentLevel = "${matchCount}局"
                    )
                }
                updateNotification()
            }

            override fun onLog(msg: String) {
                appendLog(msg)
            }

            override fun onStuckRecoveryRequested(reason: String) {
                triggerStuckGameRecovery(reason, restartEngine = false)
            }
        })
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIF_ID, buildNotification())
        when (intent?.action) {
            ACTION_START_ALL -> startSession(autoLaunchBot = true)
            ACTION_START_VD_ONLY -> startSession(autoLaunchBot = false)
            ACTION_START_SCRIPT -> launchScriptOnly()
            ACTION_STOP_SCRIPT -> stopScriptOnly()
            ACTION_TOGGLE_PAUSE -> togglePause()
            ACTION_TOGGLE_MUTE -> toggleMute()
            ACTION_RELAUNCH_GAME -> relaunchGame()
            ACTION_SEND_BACK -> sendKey(4)
            ACTION_STOP_ALL -> stopAllAndSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        instance = null
        serviceStopping.set(true)
        userStoppedBot.set(true)
        previewJob?.cancel()
        watchdogJob?.cancel()
        releaseWakeLock()
        val backend = activeBackend
        activeBackend = null
        val dirtyInitial = config.isAudioMutedDirty()
        val mode = config.load().privilegeMode
        Thread({
            if (::botEngine.isInitialized) {
                runCatching { botEngine.stop() }
            }
            if (backend != null) {
                var dirty = dirtyInitial
                if (dirty) {
                    val ar = runCatching { backend.result.client.setMuted(AppConfig.PUBGM_PKG, false) }.getOrNull()
                    if (ar != null && ar.status == DaemonClient.STATUS_OK) {
                        config.setAudioMutedDirty(false)
                        dirty = false
                    }
                }
                if (gameThrottleApplied) {
                    runCatching { backend.result.client.setCpuThrottled(AppConfig.PUBGM_PKG, false) }
                    gameThrottleApplied = false
                }
                runCatching {
                    backend.result.client.unwhitelistPackages(listOf(packageName, AppConfig.PUBGM_PKG))
                }
                runCatching { backend.stop() }
                if (dirty) {
                    if (PrivilegeHelper.restoreGameAudioRootBlocking(AppConfig.PUBGM_PKG)) {
                        config.setAudioMutedDirty(false)
                    } else if (mode != PrivilegeMode.ROOT) {
                        // Shizuku linkToDeath / stopAndDestroy already handles cleanup
                        config.setAudioMutedDirty(false)
                    }
                }
            }
        }, "ae-cleanup").start()
        PreviewHub.clear()
        _state.value = SessionUiState(logs = logBuffer.toList())
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startSession(autoLaunchBot: Boolean) {
        if (_state.value.busy) return
        if (_state.value.vdRunning) {
            if (autoLaunchBot && !_state.value.botRunning) {
                launchScriptOnly()
            }
            return
        }
        val settings = config.load()
        _state.update { it.copy(busy = true, errorText = "") }
        userStoppedBot.set(false)
        serviceStopping.set(false)

        serviceScope.launch {
            try {
                val backend = PrivilegeHelper.start(
                    context = this@VirtualDisplayService,
                    mode = settings.privilegeMode,
                    preset = settings.resolution,
                    fps = settings.fps,
                    onLog = { appendLog(it) }
                )
                activeBackend = backend
                val r = backend.result
                appendLog(
                    "虚拟屏就绪 id=${r.displayId} ${r.width}x${r.height}@${r.dpi}dpi " +
                        "backend=${r.backendKind} uid=${r.uid} tier=${r.tier} flags=${r.actualFlagsHex}"
                )
                if (r.tierError.isNotBlank()) {
                    appendLog("降级记录: ${r.tierError}")
                }
                withContext(Dispatchers.IO) {
                    applyTouchBackendToDaemon(r, settings.touchBackend)
                }
                appendLog(describeEffectiveTouchBackend(r, settings.touchBackend))

                // Exempt self and PUBGM from HyperOS SmartPower / freezer
                val managedPkgs = listOf(packageName, AppConfig.PUBGM_PKG)
                val managedUids = managedPkgs.mapNotNull { pkg ->
                    runCatching { packageManager.getApplicationInfo(pkg, 0).uid }.getOrNull()
                }.distinct()
                withContext(Dispatchers.IO) {
                    runCatching { r.client.whitelistPackages(managedPkgs) }
                    runCatching { r.client.unfreezePackages(managedPkgs) }
                    if (managedUids.isNotEmpty()) {
                        runCatching { r.client.watchFreezeUids(managedUids) }
                    }
                }
                appendLog("已豁免后台冻结 (self/PUBGM)")
                if (managedUids.isNotEmpty()) {
                    appendLog("已启用内核防冻结守护 (${managedUids.size} UIDs, 0.8s)")
                }
                lastWhitelistRefreshAt = System.currentTimeMillis()
                acquireWakeLock()

                val muted = if (settings.muteGameAudio) {
                    config.setAudioMutedDirty(true)
                    val mr = withContext(Dispatchers.IO) {
                        r.client.setMuted(AppConfig.PUBGM_PKG, true)
                    }
                    appendLog("游戏音频隔离 -> ${mr.body}")
                    val ok = mr.status == DaemonClient.STATUS_OK
                    if (!ok) config.setAudioMutedDirty(false)
                    ok
                } else {
                    false
                }

                _state.update {
                    it.copy(
                        busy = false,
                        vdRunning = true,
                        backendKind = r.backendKind,
                        backendUid = r.uid,
                        displayId = r.displayId,
                        width = r.width,
                        height = r.height,
                        dpi = r.dpi,
                        tier = r.tier,
                        actualFlagsHex = r.actualFlagsHex,
                        gameMuted = muted,
                        botMode = settings.botMode,
                        scriptPaused = false
                    )
                }
                updateNotification()
                ensurePreviewLoop()
                ensureWatchdogLoop()

                val hadExisting = withContext(Dispatchers.IO) { r.client.isPackageAlive(AppConfig.PUBGM_PKG) }
                if (hadExisting) {
                    appendLog("检测到和平精英已有旧实例（可能在主屏或残留进程），先清理后再拉起副屏")
                    withContext(Dispatchers.IO) { runCatching { r.client.forceStop(AppConfig.PUBGM_PKG) } }
                    delay(350)
                }
                lastGameLaunchAt = System.currentTimeMillis()
                val launchRes = withContext(Dispatchers.IO) {
                    r.client.launchComponent(AppConfig.PUBGM_COMPONENT)
                }
                appendLog("拉起和平精英 (display=${r.displayId}): ${launchRes.body.trim().replace("\n", " ")}")
                lastThrottleRefreshAt = 0L
                gameThrottleApplied = false
                serviceScope.launch(Dispatchers.IO) {
                    delay(1500)
                    if (!serviceStopping.get() && activeBackend === backend) {
                        clearGameBoosterIfBgQuietly(r.client)
                    }
                    delay(1500)
                    if (!serviceStopping.get() && activeBackend === backend && config.load().throttleGameCpu) {
                        applyGameThrottleQuietly(r.client, enable = true, logAlways = true)
                    }
                }

                if (autoLaunchBot && settings.autoStartBot) {
                    delay(1200)
                    if (!userStoppedBot.get() && !serviceStopping.get() && activeBackend === backend) {
                        withContext(Dispatchers.IO) {
                            runCatching {
                                lastLoggedStatus = ""
                                botEngine.start(r.client, r.width, r.height, r.displayId, r.uinputReady) { config.load() }
                                appendLog("原生托管已启动 (${r.width}x${r.height})")
                            }.onFailure { e ->
                                appendLog("原生托管启动失败: ${e.message}")
                                _state.update { it.copy(errorText = e.message ?: "原生托管启动失败") }
                            }
                        }
                    }
                }
            } catch (e: Throwable) {
                appendLog("启动失败: ${e.message}")
                _state.update { it.copy(busy = false, errorText = e.message ?: "启动失败") }
                updateNotification()
            }
        }
    }

    private fun launchScriptOnly() {
        val r = activeBackend?.result ?: run {
            appendLog("请先启动虚拟屏")
            return
        }
        userStoppedBot.set(false)
        _state.update { it.copy(scriptPaused = false, errorText = "") }
        serviceScope.launch(Dispatchers.IO) {
            try {
                runCatching {
                    r.client.unfreezePackages(listOf(packageName, AppConfig.PUBGM_PKG))
                }
                if (botEngine.isRunning()) {
                    botEngine.stop()
                }
                lastLoggedStatus = ""
                botEngine.start(r.client, r.width, r.height, r.displayId, r.uinputReady) { config.load() }
                appendLog("原生托管已启动 (${r.width}x${r.height})")
                _state.update { prev ->
                    prev.copy(
                        botRunning = botEngine.isRunning(),
                        scriptPaused = botEngine.isPaused(),
                        scriptStatusText = if (
                            prev.scriptStatusText.isBlank() ||
                            prev.scriptStatusText == "托管已停止" ||
                            prev.scriptStatusText == "正在停止..."
                        ) "初始化中..." else prev.scriptStatusText
                    )
                }
                updateNotification()
            } catch (e: Throwable) {
                appendLog("原生托管启动失败: ${e.message}")
                _state.update { it.copy(errorText = e.message ?: "原生托管启动失败") }
            }
        }
    }

    private fun stopScriptOnly() {
        userStoppedBot.set(true)
        appendLog("已请求停止原生托管")
        _state.update { it.copy(scriptPaused = false, scriptStatusText = "正在停止...") }
        updateNotification()
        serviceScope.launch(Dispatchers.IO) {
            runCatching { botEngine.stop() }
                .onFailure { appendLog("停止原生托管异常: ${it.message}") }
            lastLoggedStatus = ""
            _state.update {
                it.copy(
                    botRunning = false,
                    scriptPaused = false,
                    scriptStatusText = "托管已停止"
                )
            }
            appendLog("原生托管已停止（虚拟屏保持运行）")
            updateNotification()
        }
    }

    fun togglePause() {
        if (!_state.value.vdRunning) return
        val next = !_state.value.scriptPaused
        if (botEngine.isRunning()) {
            botEngine.setPaused(next)
        }
        _state.update { it.copy(scriptPaused = next) }
        appendLog(if (next) "已暂停原生托管（手操模式）" else "已恢复原生托管")
        updateNotification()
    }

    fun onBotModeChanged(newMode: BotMode) {
        _state.update { it.copy(botMode = newMode, lostScore = "", currentLevel = "") }
        appendLog("已切换挂机模式 -> ${newMode.label}")
        updateNotification()
        if (_state.value.vdRunning && botEngine.isRunning() && !userStoppedBot.get()) {
            launchScriptOnly()
        }
    }

    fun toggleMute() {
        val client = activeBackend?.result?.client ?: return
        val next = !_state.value.gameMuted
        serviceScope.launch(Dispatchers.IO) {
            if (next) config.setAudioMutedDirty(true)
            val r = client.setMuted(AppConfig.PUBGM_PKG, next)
            if (r.status == DaemonClient.STATUS_OK) {
                if (!next) config.setAudioMutedDirty(false)
                _state.update { it.copy(gameMuted = next) }
                appendLog(if (next) "已静音游戏声音 (${r.body.trim()})" else "已恢复游戏声音 (${r.body.trim()})")
                updateNotification()
            } else {
                if (next) config.setAudioMutedDirty(false)
                appendLog("静音切换失败: ${r.body}")
            }
        }
    }

    suspend fun restoreAudioIfRunning(): Result<String>? {
        val client = activeBackend?.result?.client ?: return null
        return withContext(Dispatchers.IO) {
            runCatching {
                val r = client.setMuted(AppConfig.PUBGM_PKG, false)
                if (r.status != DaemonClient.STATUS_OK) {
                    throw IllegalStateException(r.body)
                }
                config.setAudioMutedDirty(false)
                _state.update { it.copy(gameMuted = false) }
                appendLog("已恢复游戏声音 (${r.body.trim()})")
                updateNotification()
                r.body.trim()
            }
        }
    }

    fun relaunchGame() {
        val backend = activeBackend ?: return
        val r = backend.result
        serviceScope.launch(Dispatchers.IO) {
            val onDisplay = r.client.isPackageOnDisplay(AppConfig.PUBGM_PKG)
            val alive = r.client.isPackageAlive(AppConfig.PUBGM_PKG)
            if (onDisplay == false && alive) {
                appendLog("检测到和平精英无副屏窗口，先重置旧进程再拉起")
                runCatching { r.client.forceStop(AppConfig.PUBGM_PKG) }
                delay(350)
            }
            lastGameLaunchAt = System.currentTimeMillis()
            val resp = r.client.launchComponent(AppConfig.PUBGM_COMPONENT)
            appendLog("拉回游戏: ${resp.body.trim().replace("\n", " ")}")
            delay(1500)
            if (!serviceStopping.get() && activeBackend === backend) {
                clearGameBoosterIfBgQuietly(r.client)
            }
            delay(1500)
            if (!serviceStopping.get() && activeBackend === backend && config.load().throttleGameCpu) {
                applyGameThrottleQuietly(r.client, enable = true, logAlways = true)
            }
        }
    }

    private fun clearGameBoosterIfBgQuietly(client: DaemonClient) {
        val resp = runCatching { client.clearGameBoosterIfBg(AppConfig.PUBGM_PKG) }.getOrNull()
        if (resp != null && resp.status == DaemonClient.STATUS_OK && resp.body.contains("cleared=1")) {
            appendLog("已解除副屏触发的主屏游戏防误触 (gb_boosting=0)")
        }
    }

    private fun applyGameThrottleQuietly(client: DaemonClient, enable: Boolean, logAlways: Boolean = false) {
        val resp = runCatching { client.setCpuThrottled(AppConfig.PUBGM_PKG, enable) }.getOrNull() ?: return
        if (resp.status != DaemonClient.STATUS_OK) return
        lastThrottleRefreshAt = System.currentTimeMillis()
        if (resp.body.contains("skipped=non_root")) return
        if (enable) {
            val applied = THROTTLE_APPLIED_REGEX.find(resp.body)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            if (applied > 0) {
                if (logAlways || !gameThrottleApplied) {
                    appendLog("已限制游戏后台核频 (${resp.body.trim()})")
                }
                gameThrottleApplied = true
            }
        } else {
            if (logAlways || gameThrottleApplied) {
                appendLog("已恢复游戏 CPU 亲和性与优先级 (${resp.body.trim()})")
            }
            gameThrottleApplied = false
        }
    }

    private fun applyTouchBackendToDaemon(
        r: com.easypubgm.autoeasypubgm.backend.BackendStartResult,
        touchBackend: TouchBackend
    ) {
        val wantUinput = touchBackend != TouchBackend.INJECT
        runCatching { r.client.setTouchMode(wantUinput) }
    }

    private fun describeEffectiveTouchBackend(
        r: com.easypubgm.autoeasypubgm.backend.BackendStartResult,
        touchBackend: TouchBackend
    ): String {
        val a11yOk = BotAccessibilityService.isConnected()
        return when (touchBackend) {
            TouchBackend.AUTO -> when {
                r.uinputReady -> "触控通道: 内核 uinput 硬件虚拟屏 (-> ${r.actualUniqueId})"
                a11yOk -> "触控通道: 系统无障碍手势 (display=${r.displayId})"
                else -> "触控通道: IInputManager 注入 (回退; uinput=${r.uinputError.ifBlank { "不可用" }}, 无障碍未开)"
            }
            TouchBackend.UINPUT -> if (r.uinputReady) {
                "触控通道: 内核 uinput 硬件虚拟屏 (-> ${r.actualUniqueId})"
            } else {
                "触控通道: uinput 不可用 (${r.uinputError.ifBlank { "需 Root" }})，已回退 IInputManager 注入"
            }
            TouchBackend.A11Y -> if (a11yOk) {
                "触控通道: 系统无障碍手势 (display=${r.displayId})"
            } else {
                "触控通道: 无障碍未开启，暂回退 ${if (r.uinputReady) "uinput" else "IInputManager 注入"}"
            }
            TouchBackend.INJECT -> "触控通道: IInputManager 注入 (手动指定)"
        }
    }

    fun onTouchBackendChanged(newBackend: TouchBackend) {
        val r = activeBackend?.result ?: return
        serviceScope.launch(Dispatchers.IO) {
            applyTouchBackendToDaemon(r, newBackend)
            appendLog(describeEffectiveTouchBackend(r, newBackend))
        }
    }

    fun sendKey(keyCode: Int) {
        val client = activeBackend?.result?.client ?: return
        serviceScope.launch(Dispatchers.IO) {
            runCatching { client.sendKey(keyCode) }
                .onFailure { appendLog("按键注入失败: ${it.message}") }
        }
    }

    fun sendTouch(maskedAction: Int, actionIndex: Int, ids: IntArray, xs: FloatArray, ys: FloatArray) {
        val client = activeBackend?.result?.client ?: return
        if (maskedAction == MotionEvent.ACTION_DOWN) {
            if (config.load().autoPauseOnManualTouch && botEngine.isRunning() && !botEngine.isPaused()) {
                botEngine.setPaused(true)
                _state.update { it.copy(scriptPaused = true) }
                appendLog("检测到手操，已自动暂停原生托管")
                updateNotification()
            }
        }
        serviceScope.launch(Dispatchers.IO) {
            runCatching { client.sendTouch(maskedAction, actionIndex, ids, xs, ys) }
        }
    }

    private fun stopAllAndSelf() {
        serviceStopping.set(true)
        userStoppedBot.set(true)
        appendLog("正在停止原生托管、销毁虚拟屏并恢复游戏声音...")
        _state.update { it.copy(busy = true) }
        previewJob?.cancel()
        watchdogJob?.cancel()
        releaseWakeLock()
        val backend = activeBackend
        activeBackend = null
        serviceScope.launch {
            withContext(Dispatchers.IO) {
                runCatching { botEngine.stop() }
                if (backend != null) {
                    if (config.isAudioMutedDirty() || _state.value.gameMuted) {
                        val audioRes = runCatching { backend.result.client.setMuted(AppConfig.PUBGM_PKG, false) }.getOrNull()
                        if (audioRes != null && audioRes.status == DaemonClient.STATUS_OK) {
                            config.setAudioMutedDirty(false)
                            appendLog("已恢复游戏声音 (${audioRes.body.trim()})")
                        }
                    }
                    if (gameThrottleApplied) {
                        val res = runCatching { backend.result.client.setCpuThrottled(AppConfig.PUBGM_PKG, false) }.getOrNull()
                        if (res != null) {
                            appendLog("已恢复游戏 CPU (${res.body.trim()})")
                        }
                        gameThrottleApplied = false
                    }
                    val uwRes = runCatching {
                        backend.result.client.unwhitelistPackages(listOf(packageName, AppConfig.PUBGM_PKG))
                    }.getOrNull()
                    if (uwRes != null) {
                        appendLog("已撤销后台白名单 (${uwRes.body.trim()})")
                    }
                    runCatching { backend.stop() }
                }
            }
            if (config.isAudioMutedDirty()) {
                val restored = withContext(Dispatchers.IO) {
                    PrivilegeHelper.restoreGameAudioDirect(
                        this@VirtualDisplayService,
                        AppConfig.PUBGM_PKG,
                        config.load().privilegeMode
                    )
                }
                if (restored.isSuccess) {
                    config.setAudioMutedDirty(false)
                }
            }
            PreviewHub.clear()
            _state.update {
                SessionUiState(logs = logBuffer.toList())
            }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun ensurePreviewLoop() {
        if (previewJob?.isActive == true) return
        previewJob = serviceScope.launch(Dispatchers.IO) {
            while (isActive) {
                val client = activeBackend?.result?.client
                val consumers = previewConsumers
                if (client == null || consumers.isEmpty()) {
                    withTimeoutOrNull(120L) { previewWake.receive() }
                    continue
                }
                val maxW = consumers.values.maxOrNull() ?: 800
                val intervalMs = if (consumers.containsKey("fullscreen")) 66L else 100L
                val t0 = System.currentTimeMillis()
                try {
                    val frame = client.grabPreview(maxW, PreviewHub.lastSeq)
                    if (frame != null) {
                        PreviewHub.publish(frame)
                    }
                } catch (_: Throwable) {
                    delay(200)
                }
                val elapsed = System.currentTimeMillis() - t0
                if (elapsed < intervalMs) {
                    delay(intervalMs - elapsed)
                }
            }
        }
    }

    private fun ensureWatchdogLoop() {
        if (watchdogJob?.isActive == true) return
        watchdogJob = serviceScope.launch(Dispatchers.IO) {
            var pingFailCount = 0
            while (isActive) {
                delay(10_000L)
                if (serviceStopping.get()) continue
                val backend = activeBackend ?: continue
                val client = backend.result.client
                val now = System.currentTimeMillis()
                val settings = config.load()
                val managedPkgs = listOf(packageName, AppConfig.PUBGM_PKG)

                if (now - lastWakeLockRenewAt >= 60 * 60 * 1000L) {
                    acquireWakeLock(forceRenew = true)
                }

                if (!client.ping()) {
                    pingFailCount++
                    appendLog("看门狗: daemon ping 失败 ($pingFailCount/2)")
                    if (pingFailCount >= 2) {
                        pingFailCount = 0
                        restartSessionAfterCrash()
                        break
                    }
                    continue
                }
                pingFailCount = 0

                clearGameBoosterIfBgQuietly(client)

                val thawResp = runCatching {
                    client.unfreezePackages(managedPkgs)
                }.getOrNull()
                if (thawResp != null) {
                    val thawedCount = THAWED_REGEX.find(thawResp.body)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                    if (thawedCount > 0) {
                        appendLog("看门狗: 解冻被系统冻结进程 (${thawResp.body.trim()})")
                    }
                }

                val alive = client.isPackageAlive(AppConfig.PUBGM_PKG)
                val onDisplay = if (alive) client.isPackageOnDisplay(AppConfig.PUBGM_PKG) else false
                if ((!alive || onDisplay == false) && (now - lastGameLaunchAt >= 15_000L)) {
                    appendLog(
                        if (alive) "看门狗: 检测到和平精英无副屏窗口（可能崩溃或滞留主屏），正在重置并重拉"
                        else "看门狗: 检测到和平精英进程退出，正在重新拉起"
                    )
                    if (alive) {
                        runCatching { client.forceStop(AppConfig.PUBGM_PKG) }
                        delay(350)
                    }
                    runCatching { client.whitelistPackages(managedPkgs) }
                    if (settings.muteGameAudio) {
                        config.setAudioMutedDirty(true)
                        runCatching { client.setMuted(AppConfig.PUBGM_PKG, true) }
                    }
                    lastGameLaunchAt = System.currentTimeMillis()
                    runCatching { client.launchComponent(AppConfig.PUBGM_COMPONENT) }
                        .onFailure { appendLog("看门狗: 重拉游戏失败: ${it.message}") }
                }

                val lastHb = botEngine.getLastHeartbeatMs()
                if (!userStoppedBot.get() && botEngine.isRunning() &&
                    !botEngine.isPaused() && lastHb > 0L && (now - lastHb) > 90_000L
                ) {
                    appendLog("看门狗: 原生托管超 90s 无心跳，正在重启托管")
                    runCatching { botEngine.stop() }
                    val r = backend.result
                    runCatching {
                        botEngine.start(r.client, r.width, r.height, r.displayId, r.uinputReady) { config.load() }
                    }.onFailure { appendLog("看门狗: 重启托管失败: ${it.message}") }
                }

                val lastProg = botEngine.getLastProgressMs()
                if (!userStoppedBot.get() && botEngine.isRunning() &&
                    !botEngine.isPaused() && lastProg > 0L && (now - lastProg) > PROGRESS_STUCK_TIMEOUT_MS
                ) {
                    val stuckSec = (now - lastProg) / 1000L
                    triggerStuckGameRecovery("超过 ${stuckSec}s 无对局进展", restartEngine = true)
                }

                if (settings.throttleGameCpu) {
                    if (now - lastThrottleRefreshAt >= 30_000L) {
                        applyGameThrottleQuietly(client, enable = true, logAlways = false)
                    }
                } else if (gameThrottleApplied) {
                    applyGameThrottleQuietly(client, enable = false, logAlways = true)
                }

                if (now - lastWhitelistRefreshAt >= 5 * 60 * 1000L) {
                    lastWhitelistRefreshAt = now
                    runCatching { client.whitelistPackages(managedPkgs) }
                }
            }
        }
    }

    private fun triggerStuckGameRecovery(reason: String, restartEngine: Boolean) {
        if (serviceStopping.get() || userStoppedBot.get()) return
        val backend = activeBackend ?: return
        val now = System.currentTimeMillis()
        if (now - lastStuckRecoveryAt < STUCK_RECOVERY_COOLDOWN_MS) {
            appendLog("看门狗: 卡死恢复冷却中，跳过 ($reason)")
            return
        }
        lastStuckRecoveryAt = now
        botEngine.resetProgressWatchdog()
        val r = backend.result
        val settings = config.load()
        val managedPkgs = listOf(packageName, AppConfig.PUBGM_PKG)
        serviceScope.launch(Dispatchers.IO) {
            if (serviceStopping.get() || activeBackend !== backend) return@launch
            appendLog("看门狗: 检测到界面卡死 ($reason)，正在强杀并重拉和平精英")
            runCatching { r.client.forceStop(AppConfig.PUBGM_PKG) }
            delay(500)
            if (serviceStopping.get() || activeBackend !== backend) return@launch
            runCatching { r.client.whitelistPackages(managedPkgs) }
            if (settings.muteGameAudio) {
                config.setAudioMutedDirty(true)
                runCatching { r.client.setMuted(AppConfig.PUBGM_PKG, true) }
            }
            lastGameLaunchAt = System.currentTimeMillis()
            val resp = runCatching { r.client.launchComponent(AppConfig.PUBGM_COMPONENT) }.getOrNull()
            appendLog("看门狗: 卡死恢复重拉和平精英 -> ${resp?.body?.trim()?.replace("\n", " ") ?: "failed"}")
            if (restartEngine && !userStoppedBot.get() && !serviceStopping.get() && activeBackend === backend) {
                runCatching { botEngine.stop() }
                delay(400)
                runCatching {
                    botEngine.start(r.client, r.width, r.height, r.displayId, r.uinputReady) { config.load() }
                    appendLog("看门狗: 卡死恢复后已重启原生托管")
                }.onFailure { appendLog("看门狗: 重启托管失败: ${it.message}") }
            }
            delay(1500)
            if (!serviceStopping.get() && activeBackend === backend) {
                clearGameBoosterIfBgQuietly(r.client)
            }
            delay(1500)
            if (!serviceStopping.get() && activeBackend === backend && config.load().throttleGameCpu) {
                applyGameThrottleQuietly(r.client, enable = true, logAlways = false)
            }
        }
    }

    private fun restartSessionAfterCrash() {
        if (serviceStopping.get()) return
        serviceScope.launch {
            if (serviceStopping.get()) return@launch
            appendLog("看门狗: 正在重建虚拟屏会话...")
            val old = activeBackend
            activeBackend = null
            withContext(Dispatchers.IO) {
                runCatching { botEngine.stop() }
                if (old != null) {
                    runCatching { old.stop() }
                }
            }
            _state.update {
                it.copy(
                    busy = false,
                    vdRunning = false,
                    botRunning = false,
                    scriptPaused = false
                )
            }
            delay(1500)
            if (!serviceStopping.get()) {
                startSession(autoLaunchBot = config.load().autoStartBot && !userStoppedBot.get())
            }
        }
    }

    private fun acquireWakeLock(forceRenew: Boolean = false) {
        runCatching {
            if (wakeLock == null) {
                val pm = getSystemService(PowerManager::class.java)
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "autoeasypubgm:vd_keepalive").apply {
                    setReferenceCounted(false)
                }
            }
            if (forceRenew || wakeLock?.isHeld == false) {
                wakeLock?.acquire(12 * 60 * 60 * 1000L)
            }
            lastWakeLockRenewAt = System.currentTimeMillis()
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        }
        wakeLock = null
    }

    private fun appendLog(msg: String) {
        android.util.Log.i("AutoEasyPubgm", msg)
        val line = "[${timeFmt.format(Date())}] $msg"
        synchronized(logBuffer) {
            if (logBuffer.size >= 200) logBuffer.removeFirst()
            logBuffer.addLast(line)
            val snap = logBuffer.toList()
            _state.update { it.copy(logs = snap) }
        }
    }

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        val ch = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notif_channel_desc)
            setShowBadge(false)
        }
        nm.createNotificationChannel(ch)
    }

    private fun updateNotification() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val s = _state.value
        val openIntent = Intent(
            this,
            if (s.vdRunning) FullscreenViewerActivity::class.java else MainActivity::class.java
        ).apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val contentPi = PendingIntent.getActivity(
            this, 0, openIntent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val pausePi = PendingIntent.getService(
            this, 1,
            Intent(this, VirtualDisplayService::class.java).setAction(ACTION_TOGGLE_PAUSE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopPi = PendingIntent.getService(
            this, 2,
            Intent(this, VirtualDisplayService::class.java).setAction(ACTION_STOP_ALL),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val modeTag = s.botMode.shortLabel
        val title = when {
            s.vdRunning && s.lostScore.isNotBlank() ->
                "副屏 #${s.displayId} [$modeTag] · ${s.lostScore} · ${s.currentLevel}"
            s.vdRunning ->
                "虚拟副屏 #${s.displayId} · $modeTag (${s.backendKind})"
            else -> "AutoEasyPubgm 待机 · $modeTag"
        }
        val text = when {
            s.scriptPaused -> "原生托管已暂停（点击查看副屏手操）"
            s.scriptStatusText.isNotBlank() -> s.scriptStatusText
            s.vdRunning -> "${s.width}×${s.height} · ${if (s.gameMuted) "静音" else "有声"}"
            else -> "正在准备..."
        }

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_fg)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(contentPi)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(R.drawable.ic_fullscreen, "查看副屏", contentPi)

        if (s.vdRunning) {
            builder.addAction(
                if (s.scriptPaused) R.drawable.ic_play else R.drawable.ic_pause,
                if (s.scriptPaused) "恢复" else "暂停",
                pausePi
            )
        }
        builder.addAction(R.drawable.ic_close, "停止全部", stopPi)
        return builder.build()
    }

    companion object {
        const val CHANNEL_ID = "autoeasypubgm_session"
        const val NOTIF_ID = 1001

        const val ACTION_START_ALL = "com.easypubgm.autoeasypubgm.START_ALL"
        const val ACTION_START_VD_ONLY = "com.easypubgm.autoeasypubgm.START_VD_ONLY"
        const val ACTION_START_SCRIPT = "com.easypubgm.autoeasypubgm.START_SCRIPT"
        const val ACTION_STOP_SCRIPT = "com.easypubgm.autoeasypubgm.STOP_SCRIPT"
        const val ACTION_TOGGLE_PAUSE = "com.easypubgm.autoeasypubgm.TOGGLE_PAUSE"
        const val ACTION_TOGGLE_MUTE = "com.easypubgm.autoeasypubgm.TOGGLE_MUTE"
        const val ACTION_RELAUNCH_GAME = "com.easypubgm.autoeasypubgm.RELAUNCH_GAME"
        const val ACTION_SEND_BACK = "com.easypubgm.autoeasypubgm.SEND_BACK"
        const val ACTION_STOP_ALL = "com.easypubgm.autoeasypubgm.STOP_ALL"

        private val STATUS_REGEX = Regex("^\\[([^\\]]*)\\]\\[([^\\]]*)\\]\\s*(.*)$")
        private val THAWED_REGEX = Regex("thawed=(\\d+)")
        private val THROTTLE_APPLIED_REGEX = Regex("applied=(\\d+)")
        private const val PROGRESS_STUCK_TIMEOUT_MS = 360_000L
        private const val STUCK_RECOVERY_COOLDOWN_MS = 180_000L

        private val _state = MutableStateFlow(SessionUiState())
        val state: StateFlow<SessionUiState> = _state.asStateFlow()

        private val previewConsumers = ConcurrentHashMap<String, Int>()

        @Volatile
        var instance: VirtualDisplayService? = null
            private set

        fun registerPreviewConsumer(id: String, maxWidth: Int) {
            previewConsumers[id] = maxWidth
            PreviewHub.lastSeq = -1L
            instance?.previewWake?.trySend(Unit)
            instance?.ensurePreviewLoop()
        }

        fun unregisterPreviewConsumer(id: String) {
            previewConsumers.remove(id)
        }

        fun dispatch(context: Context, action: String) {
            val intent = Intent(context, VirtualDisplayService::class.java).setAction(action)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }
}
