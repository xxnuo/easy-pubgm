package com.easypubgm.autoeasypubgm.engine

import android.content.Context
import android.graphics.Bitmap
import com.easypubgm.autoeasypubgm.AppSettings
import com.easypubgm.autoeasypubgm.BotMode
import com.easypubgm.autoeasypubgm.TouchBackend
import com.easypubgm.autoeasypubgm.backend.DaemonClient
import com.easypubgm.autoeasypubgm.service.BotAccessibilityService
import com.easypubgm.autoeasypubgm.engine.CalibrationStore.CalibData
import com.easypubgm.autoeasypubgm.engine.CalibrationStore.EmoteTargetCalib
import com.easypubgm.autoeasypubgm.engine.CalibrationStore.FullMapCalib
import com.easypubgm.autoeasypubgm.engine.CalibrationStore.JoystickCalib
import com.easypubgm.autoeasypubgm.engine.CalibrationStore.NormBox
import com.easypubgm.autoeasypubgm.engine.CalibrationStore.NormPt
import com.easypubgm.autoeasypubgm.engine.FlightPlanner.FlightLineInfo
import com.easypubgm.autoeasypubgm.engine.FlightPlanner.JumpPlan
import com.easypubgm.autoeasypubgm.engine.FlightPlanner.MapProfile
import com.easypubgm.autoeasypubgm.engine.VisionPrimitives.FullMapMarkers
import com.easypubgm.autoeasypubgm.engine.VisionPrimitives.FullMapMeta
import com.easypubgm.autoeasypubgm.engine.VisionPrimitives.Point2i
import com.easypubgm.autoeasypubgm.engine.VisionPrimitives.clamp
import com.easypubgm.autoeasypubgm.engine.VisionPrimitives.clampInt
import com.easypubgm.autoeasypubgm.engine.VisionPrimitives.hypot2
import com.easypubgm.autoeasypubgm.engine.VisionPrimitives.wrap180
import com.easypubgm.autoeasypubgm.engine.VisionPrimitives.wrap360
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.random.Random

class NativeBotEngine(
    private val context: Context,
    private val ocr: NativeOcr,
    private val calibStore: CalibrationStore,
    private val callbacks: BotCallbacks
) {
    interface BotCallbacks {
        fun onStateChanged(running: Boolean, paused: Boolean)
        fun onStatus(text: String)
        fun onScoreUpdated(totalLostScore: Int, currentLevel: String)
        fun onBlackRoomStatsUpdated(totalAliveMs: Long, matchCount: Int) {}
        fun onLog(msg: String)
        fun onStuckRecoveryRequested(reason: String) {}
    }

    internal enum class EscapeAction {
        TOP_RIGHT_CLOSE_X,
        SEND_BACK,
        TOP_LEFT_BACK,
        BOTTOM_CANCEL_OR_EDGE,
        DOUBLE_BACK_OR_CORNER_X,
        STANDARD_CLOSE_X
    }

    private enum class BotState {
        DETECT,
        LOBBY,
        MATCHING,
        SPAWN_ISLAND,
        ON_PLANE,
        FLYING,
        DIVING,
        SURVIVING,
        SETTLEMENT
    }

    private val running = AtomicBoolean(false)
    private val paused = AtomicBoolean(false)
    private val stopFlag = AtomicBoolean(false)
    private val sprintActive = AtomicBoolean(false)
    private val sessionSeq = AtomicInteger(0)

    @Volatile private var lastHeartbeatMs: Long = 0L
    @Volatile private var lastProgressMs: Long = 0L
    @Volatile private var botThread: Thread? = null
    @Volatile private var sprintThread: Thread? = null
    @Volatile private var activeClient: DaemonClient? = null
    @Volatile private var activeSettingsProvider: (() -> AppSettings)? = null
    @Volatile private var activeDisplayId: Int = -1
    @Volatile private var activeUinputReady: Boolean = false

    @Volatile private var screenW: Int = 1920
    @Volatile private var screenH: Int = 864
    private var calib: CalibData? = null

    private var activePlan: JumpPlan? = null
    private var pendingWaterButtons: WaterButtons? = null
    private var totalLostScore: Int = 0
    private var currentLevel: String = ""
    private var blackRoomTotalAliveMs: Long = 0L
    private var blackRoomMatchStartMs: Long = 0L
    private var blackRoomMatchCount: Int = 0
    private var scoreRecordedForMatch: Boolean = false
    private var levelRecordedForMatch: Boolean = false
    private var startupGraceDone: Boolean = false
    private var fpsSetupDone: Boolean = false
    private var mapSetupDone: Boolean = false
    private var unknownDetectTicks: Int = 0
    private var activityPopupClicks: Int = 0
    private var overlayEscapeRound: Int = 0
    private var detectStuckSinceMs: Long = 0L
    private var backTriggeredExitGame: Boolean = false
    private var settlementNoProgressRounds: Int = 0
    private var groundStreak: Int = 0
    private var hasActiveMatch: Boolean = false
    private var lastTipText: String = ""

    fun start(
        client: DaemonClient,
        width: Int,
        height: Int,
        displayId: Int = -1,
        uinputReady: Boolean = false,
        settingsProvider: () -> AppSettings
    ) {
        stop()
        val mySeq = sessionSeq.incrementAndGet()
        activeClient = client
        activeDisplayId = displayId
        activeUinputReady = uinputReady
        activeSettingsProvider = settingsProvider
        screenW = max(1, width)
        screenH = max(1, height)
        activePlan = null
        pendingWaterButtons = null
        scoreRecordedForMatch = false
        levelRecordedForMatch = false
        startupGraceDone = false
        fpsSetupDone = false
        mapSetupDone = false
        unknownDetectTicks = 0
        activityPopupClicks = 0
        overlayEscapeRound = 0
        detectStuckSinceMs = 0L
        backTriggeredExitGame = false
        settlementNoProgressRounds = 0
        groundStreak = 0
        hasActiveMatch = false
        lastTipText = ""

        stopFlag.set(false)
        paused.set(false)
        running.set(true)
        touchHeartbeat()
        markProgress()

        callbacks.onStateChanged(true, false)
        if (isBlackRoomMode()) {
            callbacks.onBlackRoomStatsUpdated(getLiveBlackRoomAliveMs(), blackRoomMatchCount)
        } else if (totalLostScore != 0 || currentLevel.isNotEmpty()) {
            callbacks.onScoreUpdated(totalLostScore, currentLevel)
        }

        val thread = Thread({
            runMainLoop(mySeq)
        }, "ae-native-bot").apply {
            isDaemon = true
        }
        botThread = thread
        thread.start()
    }

    fun setPaused(paused: Boolean) {
        if (!running.get()) return
        this.paused.set(paused)
        if (paused) {
            stopSprintThread()
            tip("已暂停托管")
        } else {
            touchHeartbeat()
            markProgress()
            tip("已恢复托管")
        }
        callbacks.onStateChanged(true, paused)
    }

    fun stop() {
        stopFlag.set(true)
        paused.set(false)
        stopSprintThread()
        val t = botThread
        if (t != null && t !== Thread.currentThread()) {
            t.interrupt()
            try {
                t.join(450L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        if (botThread === t) {
            botThread = null
        }
        val wasRunning = running.getAndSet(false)
        if (wasRunning) {
            callbacks.onStateChanged(false, false)
        }
    }

    fun isRunning(): Boolean = running.get()

    fun isPaused(): Boolean = paused.get()

    fun getLastHeartbeatMs(): Long = lastHeartbeatMs

    fun getLastProgressMs(): Long = lastProgressMs

    fun resetProgressWatchdog() {
        val now = nowMs()
        lastProgressMs = now
        detectStuckSinceMs = 0L
        overlayEscapeRound = 0
        backTriggeredExitGame = false
        settlementNoProgressRounds = 0
    }

    private fun nowMs(): Long = System.currentTimeMillis()

    private fun touchHeartbeat() {
        lastHeartbeatMs = nowMs()
    }

    private fun markProgress() {
        lastProgressMs = nowMs()
    }

    private fun clearDetectStuckState() {
        unknownDetectTicks = 0
        activityPopupClicks = 0
        overlayEscapeRound = 0
        detectStuckSinceMs = 0L
        backTriggeredExitGame = false
    }

    private fun shouldStop(): Boolean = stopFlag.get() || Thread.currentThread().isInterrupted

    private fun currentSettings(): AppSettings? = activeSettingsProvider?.invoke()

    private fun isBlackRoomMode(): Boolean = currentSettings()?.botMode == BotMode.BLACK_ROOM

    private fun getLiveBlackRoomAliveMs(): Long {
        val extra = if (blackRoomMatchStartMs > 0L) max(0L, nowMs() - blackRoomMatchStartMs) else 0L
        return blackRoomTotalAliveMs + extra
    }

    private fun startBlackRoomAliveClockIfNeeded() {
        if (blackRoomMatchStartMs == 0L) {
            blackRoomMatchStartMs = nowMs()
            blackRoomMatchCount++
            log("[BLACKROOM] match #$blackRoomMatchCount alive timer started")
            callbacks.onBlackRoomStatsUpdated(getLiveBlackRoomAliveMs(), blackRoomMatchCount)
        }
    }

    private fun finalizeBlackRoomAliveClock() {
        if (blackRoomMatchStartMs > 0L) {
            val dur = max(0L, nowMs() - blackRoomMatchStartMs)
            blackRoomTotalAliveMs += dur
            blackRoomMatchStartMs = 0L
            log("[BLACKROOM] match #$blackRoomMatchCount finished alive=${formatDurationShort(dur)} total=${formatDurationShort(blackRoomTotalAliveMs)}")
            callbacks.onBlackRoomStatsUpdated(blackRoomTotalAliveMs, blackRoomMatchCount)
        }
    }

    private fun log(msg: String) {
        callbacks.onLog(msg)
    }

    private fun tip(text: String) {
        if (text == lastTipText) return
        lastTipText = text
        callbacks.onStatus(text)
    }

    private fun waitIfPaused() {
        while (paused.get() && !shouldStop()) {
            stopSprintThread()
            try {
                Thread.sleep(80L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
        }
    }

    private fun sleepCancelable(ms: Long) {
        var remaining = ms
        while (remaining > 0L && !shouldStop()) {
            if (paused.get()) {
                waitIfPaused()
                if (shouldStop()) return
                continue
            }
            val chunk = min(remaining, 80L)
            try {
                Thread.sleep(chunk)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
            remaining -= chunk
        }
    }

    private fun loadAndHealCalib(w: Int, h: Int): CalibData {
        val loaded = calibStore.load(w, h)
        if (loaded.camera.turnSign != 1 || loaded.camera.pxPerDeg <= 0.0) {
            val oldSign = loaded.camera.turnSign
            val oldPx = loaded.camera.pxPerDeg
            loaded.camera.turnSign = 1
            loaded.camera.samples = 0
            loaded.camera.pxPerDeg = w * DEFAULT_PX_PER_DEG_RATIO
            calibStore.save(loaded)
            log("[CALIB] healed ${w}x${h} turnSign=$oldSign->1 pxPerDeg=$oldPx->${fmt(loaded.camera.pxPerDeg, 4)}")
        }
        return loaded
    }

    private fun ensureCalib(): CalibData {
        val existing = calib
        if (existing != null) return existing
        val loaded = loadAndHealCalib(screenW, screenH)
        calib = loaded
        return loaded
    }

    private fun saveCalib() {
        val c = calib ?: return
        try {
            calibStore.save(c)
        } catch (t: Throwable) {
            log("[WARN] saveCalib failed: ${t.message}")
        }
    }

    /**
     * Wraps DaemonClient's reusable RGBA buffer synchronously.
     * Callers MUST finish using the returned FrameBuffer before the next capture() call.
     */
    private fun capture(): FrameBuffer? {
        waitIfPaused()
        if (shouldStop()) return null
        touchHeartbeat()
        val client = activeClient ?: return null
        return try {
            val raw = client.grabFullFrame() ?: return null
            if (raw.width > 0 && raw.height > 0 && raw.data.size >= raw.width * raw.height * 4) {
                if (raw.width != screenW || raw.height != screenH) {
                    screenW = raw.width
                    screenH = raw.height
                    calib = loadAndHealCalib(screenW, screenH)
                    log("[SCREEN] updated dims=${screenW}x${screenH}")
                }
                FrameBuffer(raw.width, raw.height, raw.data)
            } else {
                null
            }
        } catch (t: Throwable) {
            if (!shouldStop()) {
                log("[WARN] capture failed: ${t.message}")
            }
            null
        }
    }

    private fun ocrDetect(
        frame: FrameBuffer,
        region: IntRect? = null,
        maxSideLen: Int = 640,
        upscaleForLowRes: Boolean = false,
        padding: Int = 24
    ): List<OcrBox> {
        waitIfPaused()
        if (shouldStop()) return emptyList()
        touchHeartbeat()
        return try {
            val raw = ocr.detect(
                frame = frame,
                region = region,
                maxSideLen = maxSideLen,
                upscaleForLowRes = upscaleForLowRes,
                padding = padding
            )
            touchHeartbeat()
            filterOcrNoise(raw, frame, region == null)
        } catch (t: Throwable) {
            if (!shouldStop()) {
                log("[WARN] ocrDetect failed: ${t.message}")
            }
            emptyList()
        }
    }

    private fun ocrDetectBitmap(bitmap: Bitmap, maxSideLen: Int = 640, padding: Int = 16): List<OcrBox> {
        waitIfPaused()
        if (shouldStop()) return emptyList()
        touchHeartbeat()
        return try {
            val raw = ocr.detectBitmap(bitmap, maxSideLen = maxSideLen, padding = padding)
            touchHeartbeat()
            raw.filter { it.label.isNotBlank() && !it.label.contains("][") }
        } catch (t: Throwable) {
            if (!shouldStop()) {
                log("[WARN] ocrDetectBitmap failed: ${t.message}")
            }
            emptyList()
        }
    }

    private fun filterOcrNoise(raw: List<OcrBox>, frame: FrameBuffer, isFullFrame: Boolean): List<OcrBox> {
        if (raw.isEmpty()) return raw
        val floatyMaxX = frame.width * 0.34
        val floatyMinY = frame.height * 0.88
        val out = ArrayList<OcrBox>(raw.size)
        for (box in raw) {
            val lbl = box.label.trim()
            if (lbl.isEmpty() || lbl.contains("][")) continue
            if (isFullFrame && box.cx < floatyMaxX && box.cy > floatyMinY) continue
            out.add(if (lbl === box.label) box else box.copy(label = lbl))
        }
        return out
    }

    private fun findMatch(results: List<OcrBox>, pattern: String, exact: Boolean = false): OcrBox? =
        NativeOcr.findMatch(results, pattern, exact)

    private fun normRect(nx: Double, ny: Double, nw: Double, nh: Double): IntRect {
        val x = clampInt((screenW * nx).roundToInt(), 0, max(0, screenW - 1))
        val y = clampInt((screenH * ny).roundToInt(), 0, max(0, screenH - 1))
        val w = clampInt((screenW * nw).roundToInt(), 1, max(1, screenW - x))
        val h = clampInt((screenH * nh).roundToInt(), 1, max(1, screenH - y))
        return IntRect(x, y, w, h)
    }

    private fun randRange(lo: Double, hi: Double): Double =
        if (hi <= lo) lo else lo + Random.nextDouble() * (hi - lo)

    private fun shouldUseAccessibilityTouch(): Boolean {
        val mode = activeSettingsProvider?.invoke()?.touchBackend ?: TouchBackend.AUTO
        return when (mode) {
            TouchBackend.A11Y -> BotAccessibilityService.isConnected()
            TouchBackend.AUTO -> !activeUinputReady && BotAccessibilityService.isConnected()
            TouchBackend.UINPUT, TouchBackend.INJECT -> false
        }
    }

    private fun clickPoint(x: Double, y: Double, maxOffset: Int = 6, clickTime: Int = 65): Boolean {
        waitIfPaused()
        if (shouldStop()) return false
        val client = activeClient ?: return false
        val cx = clampInt((x + randRange(-maxOffset.toDouble(), maxOffset.toDouble())).roundToInt(), 2, max(2, screenW - 2))
        val cy = clampInt((y + randRange(-maxOffset.toDouble(), maxOffset.toDouble())).roundToInt(), 2, max(2, screenH - 2))
        return try {
            if (shouldUseAccessibilityTouch()) {
                val a11y = BotAccessibilityService.instance
                if (a11y != null && a11y.dispatchTap(activeDisplayId, cx.toFloat(), cy.toFloat(), clickTime, screenW, screenH)) {
                    return true
                }
            }
            client.tap(cx.toFloat(), cy.toFloat(), clickTime)
            true
        } catch (t: Throwable) {
            if (!shouldStop()) log("[WARN] tap failed: ${t.message}")
            false
        }
    }

    private fun clickPoint(x: Int, y: Int, maxOffset: Int = 6, clickTime: Int = 65): Boolean =
        clickPoint(x.toDouble(), y.toDouble(), maxOffset, clickTime)

    private fun clickMatch(match: OcrBox?, maxOffset: Int = 6, clickTime: Int = 65): Boolean {
        if (match == null) return false
        val halfW = max(1.0, match.width * 0.25)
        val halfH = max(1.0, match.height * 0.25)
        val ox = min(maxOffset.toDouble(), halfW)
        val oy = min(maxOffset.toDouble(), halfH)
        val tx = match.cx + randRange(-ox, ox)
        val ty = match.cy + randRange(-oy, oy)
        return clickPoint(tx, ty, maxOffset = 0, clickTime = clickTime)
    }

    private fun clickNormalized(nx: Double, ny: Double, maxOffset: Int = 6, clickTime: Int = 65): Boolean =
        clickPoint(screenW * nx, screenH * ny, maxOffset, clickTime)

    private fun swipePath(durMs: Int, points: FloatArray): Boolean {
        waitIfPaused()
        if (shouldStop()) return false
        val client = activeClient ?: return false
        return try {
            if (shouldUseAccessibilityTouch()) {
                val a11y = BotAccessibilityService.instance
                if (a11y != null && a11y.dispatchPath(activeDisplayId, durMs, points, screenW, screenH)) {
                    return true
                }
            }
            client.path(durMs, points)
            true
        } catch (t: Throwable) {
            if (!shouldStop()) log("[WARN] path failed: ${t.message}")
            false
        }
    }

    private fun runMainLoop(mySeq: Int) {
        try {
            runCatching {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            }
            tip("正在初始化离线 OCR...")
            touchHeartbeat()
            ocr.ensureInitialized()
            calib = loadAndHealCalib(screenW, screenH)
            log("[INIT] NativeBotEngine started ${screenW}x${screenH}")

            var state = BotState.DETECT
            while (!shouldStop() && sessionSeq.get() == mySeq) {
                waitIfPaused()
                if (shouldStop() || sessionSeq.get() != mySeq) break
                touchHeartbeat()
                try {
                    state = when (state) {
                        BotState.DETECT -> handleDetect()
                        BotState.LOBBY -> handleLobby()
                        BotState.MATCHING -> handleMatching()
                        BotState.SPAWN_ISLAND -> handleSpawnIsland()
                        BotState.ON_PLANE -> handleOnPlane()
                        BotState.FLYING -> handleFlying()
                        BotState.DIVING -> handleDiving()
                        BotState.SURVIVING -> handleSurviving()
                        BotState.SETTLEMENT -> handleSettlement()
                    }
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                } catch (t: Throwable) {
                    if (shouldStop() || sessionSeq.get() != mySeq) break
                    log("[ERROR] state=$state err=${t.message}")
                    stopSprintThread()
                    sleepCancelable(1000L)
                    state = BotState.DETECT
                }
            }
        } catch (t: Throwable) {
            if (!shouldStop()) {
                log("[ERROR] engine fatal: ${t.message}")
            }
        } finally {
            stopSprintThread()
            if (sessionSeq.get() == mySeq) {
                val wasRunning = running.getAndSet(false)
                paused.set(false)
                if (botThread === Thread.currentThread()) {
                    botThread = null
                }
                if (wasRunning) {
                    callbacks.onStateChanged(false, false)
                }
            }
            log("[EXIT] NativeBotEngine stopped")
        }
    }

    // =========================================================================
    // Full-map markers / open / close
    // =========================================================================

    private fun detectFullMapMarkers(frame: FrameBuffer): FullMapMarkers {
        val primaryRoi = frame.normRect(0.42, 0.88, 0.54, 0.12)
        val res = ocrDetect(frame, primaryRoi, maxSideLen = 1280).toMutableList()
        var singleMark = findMatch(res, "单点标记|单点标")
        var delMark = findMatch(res, "删除标记|删除标")
        var selfMark = findMatch(res, "自身标记|自身标")

        if (singleMark == null && delMark == null && selfMark == null) {
            val leftRoi = frame.normRect(0.14, 0.88, 0.48, 0.12)
            res.addAll(ocrDetect(frame, leftRoi, maxSideLen = 1280))
            singleMark = findMatch(res, "单点标记|单点标")
            delMark = findMatch(res, "删除标记|删除标")
            selfMark = findMatch(res, "自身标记|自身标")
        }

        val labels = res.mapNotNull { it.label.takeIf { s -> s.isNotEmpty() } }
        val h = frame.height.toDouble()
        var minRoiX = 0.0
        var maxRoiX = frame.width.toDouble()
        var hasBound = false
        val anchorXs = ArrayList<Double>(3)

        if (singleMark != null) {
            hasBound = true
            minRoiX = max(minRoiX, singleMark.left - h * 0.16)
            maxRoiX = min(maxRoiX, singleMark.left + h * 0.03)
            anchorXs.add(singleMark.cx.toDouble())
        }
        if (delMark != null) {
            hasBound = true
            minRoiX = max(minRoiX, delMark.left - h * 0.78)
            maxRoiX = min(maxRoiX, delMark.left - h * 0.25)
            anchorXs.add(delMark.cx.toDouble())
        }
        if (selfMark != null) {
            hasBound = true
            minRoiX = max(minRoiX, selfMark.right - h * 1.02)
            maxRoiX = min(maxRoiX, selfMark.right - h * 0.65)
            anchorXs.add(selfMark.cx.toDouble())
        }

        val xRange = if (hasBound && minRoiX <= maxRoiX) Pair(minRoiX, maxRoiX) else null
        return FullMapMarkers(
            matched = singleMark != null || delMark != null || selfMark != null,
            singleMark = singleMark,
            delMark = delMark,
            selfMark = selfMark,
            labels = labels,
            xRange = xRange,
            anchorXs = anchorXs
        )
    }

    private fun openFullMapAndVerify(): FullMapMeta? {
        val c = ensureCalib()
        val initFrame = capture() ?: return null
        val already = VisionPrimitives.locateFullMapRoi(initFrame, detectFullMapMarkers(initFrame))
        if (already.isFullMap) {
            log("[MAP] fullMap verified ROI=${already.roi} score=${fmt(already.score, 2)} markers=${already.markers.labels.joinToString("/")}")
            return already
        }

        val prevMinimap = c.minimap
        if (prevMinimap != null) {
            var lastLabels = emptyList<String>()
            clickNormalized(prevMinimap.nx, prevMinimap.ny, maxOffset = 8, clickTime = 65)
            for (cTry in 0..1) {
                if (shouldStop()) return null
                sleepCancelable(if (cTry == 0) 380L else 280L)
                val afterCached = capture() ?: continue
                val cMarkers = detectFullMapMarkers(afterCached)
                if (cMarkers.labels.isNotEmpty()) lastLabels = cMarkers.labels
                val resCached = VisionPrimitives.locateFullMapRoi(afterCached, cMarkers)
                if (resCached.isFullMap) {
                    c.fullMap = FullMapCalib(
                        nx = resCached.roi.x.toDouble() / screenW,
                        ny = resCached.roi.y.toDouble() / screenH,
                        ns = resCached.roi.w.toDouble() / screenH,
                        closeNx = resCached.closePt.x.toDouble() / screenW,
                        closeNy = resCached.closePt.y.toDouble() / screenH
                    )
                    saveCalib()
                    log("[MAP] fullMap verified ROI=${resCached.roi} score=${fmt(resCached.score, 2)} markers=${resCached.markers.labels.joinToString("/")}")
                    return resCached
                }
            }
            log("[MAP] cached minimap check labels=${if (lastLabels.isNotEmpty()) lastLabels.joinToString("/") else "none"}")
            log("[CALIB] cached minimap missed, invalidating and re-scanning HUD")
            c.minimap = null
            saveCalib()
        }

        val scanFrame = capture()
        val cands = if (scanFrame != null) VisionPrimitives.detectMinimapCandidates(scanFrame) else emptyList()
        log("[MAP] minimap cands=${cands.size}")

        data class TryItem(val cx: Double, val cy: Double, val nw: Double, val nh: Double, val tag: String)
        val tryList = ArrayList<TryItem>(cands.size + 2)
        cands.forEachIndexed { idx, cand ->
            tryList.add(
                TryItem(
                    cx = cand.x + cand.w * 0.5,
                    cy = cand.y + cand.h * 0.5,
                    nw = cand.w.toDouble() / screenW,
                    nh = cand.h.toDouble() / screenH,
                    tag = "cand#${idx + 1}"
                )
            )
        }
        val priors = listOf(
            TryItem(screenW * 0.756, screenH * 0.117, 0.083, 0.183, "prior_mid_right"),
            TryItem(screenW * 0.915, screenH * 0.115, 0.083, 0.183, "prior_far_right")
        )
        for (pr in priors) {
            if (tryList.none { hypot2(pr.cx - it.cx, pr.cy - it.cy) <= 0.05 * screenW }) {
                tryList.add(pr)
            }
        }

        for (item in tryList) {
            if (shouldStop()) return null
            clickPoint(item.cx, item.cy, maxOffset = 6, clickTime = 65)
            sleepCancelable(380L)
            val checkFrame = capture() ?: continue
            val markers = detectFullMapMarkers(checkFrame)
            val mapRes = VisionPrimitives.locateFullMapRoi(checkFrame, markers)
            if (mapRes.isFullMap) {
                c.minimap = NormBox(
                    nx = item.cx / screenW,
                    ny = item.cy / screenH,
                    nw = item.nw,
                    nh = item.nh
                )
                c.fullMap = FullMapCalib(
                    nx = mapRes.roi.x.toDouble() / screenW,
                    ny = mapRes.roi.y.toDouble() / screenH,
                    ns = mapRes.roi.w.toDouble() / screenH,
                    closeNx = mapRes.closePt.x.toDouble() / screenW,
                    closeNy = mapRes.closePt.y.toDouble() / screenH
                )
                saveCalib()
                log("[CALIB] auto-located minimap (${item.tag}) norm=(${fmt(c.minimap!!.nx, 3)},${fmt(c.minimap!!.ny, 3)})")
                log("[MAP] fullMap verified ROI=${mapRes.roi} score=${fmt(mapRes.score, 2)} markers=${mapRes.markers.labels.joinToString("/")}")
                return mapRes
            }
            log("[MAP] cand(${item.tag}) missed, labels=${if (markers.labels.isNotEmpty()) markers.labels.joinToString("/") else "none"}")
            if (closeSettingsIfOpened(checkFrame)) {
                sleepCancelable(250L)
            }
        }

        if (prevMinimap != null && c.minimap == null) {
            c.minimap = prevMinimap
            saveCalib()
        }
        return null
    }

    private fun closeFullMapIfOpen(closePt: Point2i?) {
        val frame1 = capture() ?: return
        val markers1 = detectFullMapMarkers(frame1)
        if (!markers1.matched) return
        val pt = closePt ?: VisionPrimitives.locateFullMapRoi(frame1, markers1).closePt
        clickPoint(pt.x, pt.y, maxOffset = 5, clickTime = 60)
        sleepCancelable(220L)

        val frame2 = capture() ?: return
        val markers2 = detectFullMapMarkers(frame2)
        if (markers2.matched) {
            val check2 = VisionPrimitives.locateFullMapRoi(frame2, markers2)
            clickPoint(check2.closePt.x, check2.closePt.y, maxOffset = 4, clickTime = 65)
            sleepCancelable(200L)
        }
    }

    // =========================================================================
    // Joystick calibration & sprint thread
    // =========================================================================

    private data class JoystickCoords(val joyX: Int, val joyY: Int, val sprintX: Int, val sprintY: Int)

    private fun getJoystickCoords(): JoystickCoords {
        val jc = ensureCalib().joystick
        return if (jc != null) {
            JoystickCoords(
                joyX = (screenW * jc.joyNx).roundToInt(),
                joyY = (screenH * jc.joyNy).roundToInt(),
                sprintX = (screenW * jc.sprintNx).roundToInt(),
                sprintY = (screenH * jc.sprintNy).roundToInt()
            )
        } else {
            JoystickCoords(
                joyX = (screenW * 0.19).roundToInt(),
                joyY = (screenH * 0.78).roundToInt(),
                sprintX = (screenW * 0.19).roundToInt(),
                sprintY = (screenH * 0.38).roundToInt()
            )
        }
    }

    private fun calibrateJoystickOnSpawn(): Boolean {
        val c = ensureCalib()
        if (c.joystick != null) return true
        tip("自动标定左摇杆")
        val probes = listOf(
            0.21 to 0.74,
            0.16 to 0.78,
            0.26 to 0.78,
            0.18 to 0.85
        )
        val blRoi = normRect(0.04, 0.35, 0.38, 0.58)
        val tlRoi = normRect(0.0, 0.0, 0.32, 0.25)

        for ((px, py) in probes) {
            if (shouldStop()) return false
            val jx = (screenW * px).roundToInt()
            val jy = (screenH * py).roundToInt()
            val sy = max((screenH * 0.18).roundToInt(), jy - (screenH * 0.38).roundToInt())

            swipePath(900, floatArrayOf(jx.toFloat(), jy.toFloat(), jx.toFloat(), sy.toFloat()))
            sleepCancelable(180L)

            val frame = capture() ?: continue
            val tl = ocrDetect(frame, tlRoi, maxSideLen = 640, upscaleForLowRes = true)
            if (findMatch(tl, "剩余|舱内") != null) {
                return false
            }

            val blText = ocrDetect(frame, blRoi, maxSideLen = 640, upscaleForLowRes = true)
            val sprintMatch = findMatch(blText, "冲刺")
            val yellowDisk = VisionPrimitives.detectYellowSprintDisk(frame, blRoi)
            if (sprintMatch != null || yellowDisk != null) {
                val sxPx = sprintMatch?.cx ?: yellowDisk?.x ?: jx
                val syPx = sprintMatch?.cy ?: yellowDisk?.y ?: sy
                clickPoint(jx, jy, maxOffset = 4, clickTime = 70)
                c.joystick = JoystickCalib(
                    joyNx = clamp(jx.toDouble() / screenW, 0.08, 0.35),
                    joyNy = clamp(jy.toDouble() / screenH, 0.55, 0.90),
                    sprintNx = clamp(sxPx.toDouble() / screenW, 0.08, 0.35),
                    sprintNy = clamp(syPx.toDouble() / screenH, 0.15, 0.65)
                )
                saveCalib()
                log("[CALIB] joystick calibrated joy=(${fmt(c.joystick!!.joyNx, 3)},${fmt(c.joystick!!.joyNy, 3)})")
                return true
            }
        }
        log("[CALIB] joystick probe inconclusive, will use proportional fallback")
        return false
    }

    private fun startSprintThread() {
        stopSprintThread()
        if (shouldStop() || paused.get()) return
        sprintActive.set(true)
        val jc = getJoystickCoords()
        val jx = jc.joyX
        val jy = jc.joyY
        val rawTopY = max((screenH * 0.14).roundToInt(), jc.sprintY - (screenH * 0.12).roundToInt())
        val topY = min(rawTopY, jy - (screenH * 0.22).roundToInt()).coerceAtLeast(10)
        val midY = min(jy - (screenH * 0.34).roundToInt(), topY + (screenH * 0.22).roundToInt()).coerceAtLeast(topY)

        val t = Thread({
            while (sprintActive.get() && !shouldStop() && !paused.get()) {
                val rx = clampInt((jx + randRange(-5.0, 5.0)).roundToInt(), 10, max(10, screenW - 10)).toFloat()
                val ry = clampInt((jy + randRange(-5.0, 5.0)).roundToInt(), 10, max(10, screenH - 10)).toFloat()
                val top = topY.toFloat()
                val mid = midY.toFloat()
                val pts = floatArrayOf(
                    rx, ry,
                    rx, top, rx, mid,
                    rx, top, rx, mid,
                    rx, top, rx, mid,
                    rx, top, rx, mid,
                    rx, top, rx, mid,
                    rx, top
                )
                try {
                    val client = activeClient ?: break
                    val usedA11y = if (shouldUseAccessibilityTouch()) {
                        BotAccessibilityService.instance?.dispatchPath(activeDisplayId, SPRINT_CYCLE_MS, pts, screenW, screenH) == true
                    } else {
                        false
                    }
                    if (!usedA11y) {
                        client.path(SPRINT_CYCLE_MS, pts)
                    }
                } catch (_: Throwable) {
                    if (!sprintActive.get() || shouldStop()) break
                    try {
                        Thread.sleep(150L)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }
        }, "ae-sprint").apply {
            isDaemon = true
        }
        sprintThread = t
        t.start()
    }

    private fun stopSprintThread() {
        sprintActive.set(false)
        val t = sprintThread
        if (t != null) {
            t.interrupt()
            if (t !== Thread.currentThread()) {
                try {
                    t.join(120L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
            if (sprintThread === t) {
                sprintThread = null
            }
        }
    }

    // =========================================================================
    // Compass reading & closed-loop camera turning
    // =========================================================================

    private fun readCompassHeading(frame: FrameBuffer): Double? {
        val centerRoi = frame.normRect(0.478, 0.025, 0.044, 0.050)
        var enhCenter: Bitmap? = null
        try {
            enhCenter = VisionPrimitives.buildEnhancedCompassBitmap(frame, centerRoi)
            val res = ocrDetectBitmap(enhCenter, maxSideLen = max(320, enhCenter.width))
            for (box in res) {
                val deg = VisionPrimitives.parseCompassToken(box.label)
                if (deg != null) return deg.toDouble()
            }
        } catch (t: Throwable) {
            log("[WARN] compass center read failed: ${t.message}")
        } finally {
            enhCenter?.recycle()
        }

        val wideRoi = frame.normRect(0.30, 0.022, 0.40, 0.053)
        var enhWide: Bitmap? = null
        try {
            enhWide = VisionPrimitives.buildEnhancedCompassBitmap(frame, wideRoi)
            val wRes = ocrDetectBitmap(enhWide, maxSideLen = max(640, enhWide.width))
            val centerXInCrop = wideRoi.w * 0.5
            val invScale = wideRoi.w.toDouble() / max(1, enhWide.width)
            data class Tick(val x: Double, val deg: Double)
            val ticks = ArrayList<Tick>(wRes.size)
            for (box in wRes) {
                val ang = VisionPrimitives.parseCompassToken(box.label) ?: continue
                ticks.add(Tick(box.cx * invScale, ang.toDouble()))
            }

            val minTickDx = max(12.0, screenW * 0.008)
            val maxSlope = 0.45 * (3200.0 / max(640, screenW))
            val c = ensureCalib()

            if (ticks.size >= 2) {
                val slopes = ArrayList<Double>()
                for (a in ticks.indices) {
                    for (b in a + 1 until ticks.size) {
                        val dx = ticks[b].x - ticks[a].x
                        if (abs(dx) < minTickDx) continue
                        val sl = wrap180(ticks[b].deg - ticks[a].deg) / dx
                        if (sl > 0.03 && sl < maxSlope) {
                            slopes.add(sl)
                        }
                    }
                }
                if (slopes.isNotEmpty()) {
                    slopes.sort()
                    val degPerPx = slopes[slopes.size / 2]
                    c.compass.degPerPx = degPerPx
                    saveCalib()
                    var sinSum = 0.0
                    var cosSum = 0.0
                    for (tk in ticks) {
                        val est = wrap360(tk.deg + (centerXInCrop - tk.x) * degPerPx)
                        val rad = Math.toRadians(est)
                        sinSum += kotlin.math.sin(rad)
                        cosSum += kotlin.math.cos(rad)
                    }
                    return wrap360(Math.toDegrees(kotlin.math.atan2(sinSum, cosSum))).roundToInt().toDouble() % 360.0
                }
            } else if (ticks.size == 1 && c.compass.degPerPx > 0.03) {
                val tk = ticks[0]
                return wrap360(tk.deg + (centerXInCrop - tk.x) * c.compass.degPerPx).roundToInt().toDouble() % 360.0
            }
        } catch (t: Throwable) {
            log("[WARN] compass wide fallback failed: ${t.message}")
        } finally {
            enhWide?.recycle()
        }
        return null
    }

    /**
     * Safe airborne horizontal camera swipe lane: y = 0.55H, x in [0.58W..0.92W].
     * Clears parachute button and free-look eye icon completely.
     */
    private fun swipeCameraHorizontal(dxPx: Double): Int {
        val y = (screenH * 0.55).roundToInt()
        val minX = (screenW * 0.58).roundToInt()
        val maxX = (screenW * 0.92).roundToInt()
        val maxSpan = maxX - minX
        val clippedDx = clampInt(dxPx.roundToInt(), -maxSpan, maxSpan)
        val minClippedDx = max(6, (screenW * 0.004).roundToInt())
        if (abs(clippedDx) < minClippedDx) return 0

        val x1 = if (clippedDx < 0) (screenW * 0.90).roundToInt() else (screenW * 0.58).roundToInt()
        val x2 = clampInt(x1 + clippedDx, minX, maxX)
        val actualDx = x2 - x1
        val swipeSpeed = max(0.3, screenW * 0.000375)
        val dur = clampInt((abs(actualDx) / swipeSpeed).roundToInt(), 180, 520)
        swipePath(dur, floatArrayOf(x1.toFloat(), y.toFloat(), x2.toFloat(), y.toFloat()))
        return actualDx
    }

    private fun lookUp() {
        val x = (screenW * 0.82).roundToInt().toFloat()
        val yFrom = (screenH * 0.84).roundToInt().toFloat()
        val yTo = (screenH * 0.36).roundToInt().toFloat()
        swipePath(320, floatArrayOf(x, yFrom, x, yTo))
        sleepCancelable(70L)
        swipePath(320, floatArrayOf(x, yFrom, x, yTo))
    }

    private fun lookDown() {
        val x = (screenW * 0.82).roundToInt().toFloat()
        val yFrom = (screenH * 0.40).roundToInt().toFloat()
        val yTo = (screenH * 0.84).roundToInt().toFloat()
        swipePath(300, floatArrayOf(x, yFrom, x, yTo))
        sleepCancelable(80L)
        swipePath(300, floatArrayOf(x, yFrom, x, yTo))
    }

    private fun turnToHeading(
        targetDeg: Double,
        tol: Double = 8.0,
        maxSteps: Int = 3,
        fallbackPlaneHeading: Double? = null
    ): Boolean {
        val cam = ensureCalib().camera
        if (cam.pxPerDeg <= 0.0) {
            cam.pxPerDeg = screenW * DEFAULT_PX_PER_DEG_RATIO
            cam.turnSign = 1
            cam.samples = 0
        }
        if (cam.turnSign != 1) {
            cam.turnSign = 1
            saveCalib()
        }

        var hCur: Double? = capture()?.let { readCompassHeading(it) }
        if (hCur == null) {
            if (fallbackPlaneHeading != null) {
                val fbErr = wrap180(targetDeg - fallbackPlaneHeading)
                log("[NAV] compass unreadable, open-loop turn ${fmt(fbErr, 1)} deg")
                var rem = cam.turnSign * fbErr * cam.pxPerDeg
                val maxStroke = screenW * 0.28
                val minOpenRem = max(8.0, screenW * 0.005)
                while (abs(rem) > minOpenRem && !shouldStop()) {
                    val chunk = clamp(rem, -maxStroke, maxStroke)
                    swipeCameraHorizontal(chunk)
                    rem -= chunk
                    sleepCancelable(100L)
                }
            }
            return false
        }

        val steps = if (abs(wrap180(targetDeg - hCur)) > 90.0) max(maxSteps, 6) else maxSteps
        val minObsDx = max(18, (screenW * 0.0125).roundToInt())
        var hCurEstimated = false

        for (step in 0 until steps) {
            if (shouldStop()) return false
            val cur = hCur ?: break
            val err = wrap180(targetDeg - cur)
            if (abs(err) <= tol) {
                log("[NAV] heading converged cur=${fmt(cur, 1)} target=${fmt(targetDeg, 1)} err=${fmt(err, 1)} steps=$step pxPerDeg=${fmt(cam.pxPerDeg, 3)}")
                return true
            }

            val desiredDx = cam.turnSign * err * cam.pxPerDeg
            val actualDx = swipeCameraHorizontal(desiredDx)
            if (actualDx == 0) break
            sleepCancelable(180L)

            var hNext: Double? = capture()?.let { readCompassHeading(it) }
            var rTry = 0
            while (hNext == null && rTry < 2 && !shouldStop()) {
                sleepCancelable(200L)
                hNext = capture()?.let { readCompassHeading(it) }
                rTry++
            }
            if (hNext == null) {
                hNext = wrap360(cur + actualDx.toDouble() / (cam.turnSign * cam.pxPerDeg))
                log("[NAV] compass unreadable after swipe, estimated heading=${fmt(hNext, 1)}")
                hCur = hNext
                hCurEstimated = true
                continue
            }

            val obsDTheta = wrap180(hNext - cur)
            if (!hCurEstimated && abs(obsDTheta) >= 10.0 && abs(actualDx) >= minObsDx) {
                val obsSign = if (obsDTheta * actualDx >= 0) 1 else -1
                if (obsSign == 1) {
                    val obsPxPerDeg = abs(actualDx).toDouble() / abs(obsDTheta)
                    if (obsPxPerDeg in (screenW * 0.0005)..(screenW * 0.004)) {
                        cam.pxPerDeg = if (cam.samples == 0) {
                            obsPxPerDeg
                        } else {
                            val relDiff = abs(obsPxPerDeg - cam.pxPerDeg) / max(0.1, cam.pxPerDeg)
                            val alpha = if (relDiff > 0.25) 0.50 else 0.35
                            cam.pxPerDeg * (1.0 - alpha) + obsPxPerDeg * alpha
                        }
                        cam.samples++
                        saveCalib()
                    }
                } else {
                    log("[CALIB] ignored negative obsSign sample actualDx=$actualDx dTheta=${fmt(obsDTheta, 1)}")
                }
            } else if (!hCurEstimated && abs(obsDTheta) < 3.0) {
                log("[NAV] swipe minimal turn (${fmt(cur, 1)}->${fmt(hNext, 1)}), waiting 250ms")
                sleepCancelable(250L)
            }

            hCur = hNext
            hCurEstimated = false
        }

        val finalCur = hCur ?: return false
        log("[NAV] heading after loop cur=${fmt(finalCur, 1)} target=${fmt(targetDeg, 1)}")
        return abs(wrap180(targetDeg - finalCur)) <= tol * 1.8
    }

    // =========================================================================
    // Spawn island emote dance
    // =========================================================================

    private fun resolveMinimapLeftX(frame: FrameBuffer): Int {
        val mm = ensureCalib().minimap
        if (mm != null) {
            return ((mm.nx - mm.nw * 0.5) * frame.width).roundToInt()
        }
        val cands = VisionPrimitives.detectMinimapCandidates(frame)
        return if (cands.isNotEmpty()) cands[0].x else (frame.width * 0.716).roundToInt()
    }

    private fun closeSettingsIfOpened(frame: FrameBuffer): Boolean {
        val topRes = ocrDetect(frame, frame.normRect(0.04, 0.02, 0.94, 0.22), maxSideLen = 960)
        if (findMatch(topRes, "高频设置|辅助瞄准|云端方案管理|基础设置|操作设置|画面设置|灵敏度设置|效果设置|声音设置|退出登录") == null) {
            return false
        }
        log("[HUD] detected settings page accidentally opened, closing via top-right X")
        clickNormalized(0.946, 0.052, maxOffset = 5, clickTime = 65)
        sleepCancelable(320L)
        return true
    }

    private fun closeEmoteWheelIfOpen(emotePt: Point2i?) {
        val x = emotePt?.x ?: (screenW * 0.606).roundToInt()
        val y = emotePt?.y ?: (screenH * 0.085).roundToInt()
        clickPoint(x, y, maxOffset = 4, clickTime = 65)
        sleepCancelable(280L)
    }

    private fun sanitizeTopSlotPoint(nx: Double, ny: Double): Pair<Double, Double> {
        if (nx in 0.40..0.60 && ny in 0.19..0.29) {
            return Pair(nx, SPAWN_EMOTE_FALLBACK_NY)
        }
        return Pair(nx, ny)
    }

    private fun verifyWheelClosedAfterClick(tlRoi: IntRect): String {
        val after = capture() ?: return "OPEN"
        val afterTl = ocrDetect(after, tlRoi, maxSideLen = 640, upscaleForLowRes = true)
        if (findMatch(afterTl, "剩余|舱内") != null) return "ON_PLANE"
        val tabRes = ocrDetect(after, after.normRect(0.36, 0.02, 0.32, 0.14), maxSideLen = 640)
        return if (findMatch(tabRes, "动作|喷漆") != null) "OPEN" else "CLOSED"
    }

    private fun triggerSpawnEmoteDance(): String {
        if (currentSettings()?.spawnEmoteEnabled != true) return "DISABLED"
        val c = ensureCalib()
        val tlRoi = normRect(0.0, 0.0, 0.34, 0.30)
        val wheelRoi = normRect(0.30, 0.03, 0.42, 0.90)
        data class EmoteCand(val x: Int, val y: Int, val source: String, val fromCache: Boolean)
        val cands = ArrayList<EmoteCand>(4)
        val dedupR = screenW * 0.025

        c.emoteBtn?.let {
            cands.add(EmoteCand((screenW * it.nx).roundToInt(), (screenH * it.ny).roundToInt(), "cache", true))
        }

        val initFrame = capture() ?: return "RETRY"
        val initTl = ocrDetect(initFrame, tlRoi, maxSideLen = 640, upscaleForLowRes = true)
        if (findMatch(initTl, "剩余|舱内") != null) return "ON_PLANE"

        val detected = VisionPrimitives.detectEmoteButtonCandidates(initFrame, resolveMinimapLeftX(initFrame))
        for (d in detected) {
            if (cands.none { hypot2((d.x - it.x).toDouble(), (d.y - it.y).toDouble()) < dedupR }) {
                cands.add(EmoteCand(d.x, d.y, d.source.ifEmpty { "cv" }, false))
            }
        }

        val maxTry = min(3, cands.size)
        for (ci in 0 until maxTry) {
            if (shouldStop()) return "RETRY"
            val cand = cands[ci]
            clickPoint(cand.x, cand.y, maxOffset = 4, clickTime = 65)
            sleepCancelable(420L)

            val checkFrame = capture() ?: continue
            val tlRes = ocrDetect(checkFrame, tlRoi, maxSideLen = 640, upscaleForLowRes = true)
            if (findMatch(tlRes, "剩余|舱内") != null) return "ON_PLANE"

            if (closeSettingsIfOpened(checkFrame)) {
                if (cand.fromCache) {
                    c.emoteBtn = null
                    saveCalib()
                }
                continue
            }

            val wheelRes = ocrDetect(checkFrame, wheelRoi, maxSideLen = 960)
            val targetMatch = findMatch(wheelRes, SPAWN_EMOTE_KEYWORDS)
            if (targetMatch != null) {
                val rawNx = clamp(targetMatch.cx.toDouble() / screenW, 0.25, 0.75)
                val rawNy = clamp(targetMatch.cy.toDouble() / screenH, 0.12, 0.90)
                val (safeNx, safeNy) = sanitizeTopSlotPoint(rawNx, rawNy)
                c.emoteBtn = NormPt(
                    clamp(cand.x.toDouble() / screenW, 0.35, 0.80),
                    clamp(cand.y.toDouble() / screenH, 0.02, 0.25)
                )
                c.emoteTarget = EmoteTargetCalib(SPAWN_EMOTE_NAME, safeNx, safeNy)
                saveCalib()
                clickPoint(screenW * safeNx, screenH * safeNy, maxOffset = 4, clickTime = 65)
                sleepCancelable(320L)
                tip("出生岛跳舞: $SPAWN_EMOTE_NAME")
                log("[EMOTE] triggered ${targetMatch.label} via ${cand.source} norm=(${fmt(c.emoteBtn!!.nx, 3)},${fmt(c.emoteBtn!!.ny, 3)}) target=(${fmt(safeNx, 3)},${fmt(safeNy, 3)})")
                return "DANCING"
            }

            if (findMatch(wheelRes, "拍摄模式|喷漆|动作") != null) {
                c.emoteBtn = NormPt(
                    clamp(cand.x.toDouble() / screenW, 0.35, 0.80),
                    clamp(cand.y.toDouble() / screenH, 0.02, 0.25)
                )
                saveCalib()

                val photoMatch = findMatch(wheelRes, "拍摄模式")
                val wheelCx = photoMatch?.cx ?: (screenW * 0.50).roundToInt()
                val tabMatch = findMatch(wheelRes, "喷漆") ?: findMatch(wheelRes, "动作")
                val tabBottom = tabMatch?.bottom ?: 0

                val fbAttempts = ArrayList<Triple<Int, Int, String>>(2)
                val cachedTarget = c.emoteTarget
                if (cachedTarget != null && cachedTarget.name == SPAWN_EMOTE_NAME) {
                    val (sx, sy) = sanitizeTopSlotPoint(cachedTarget.nx, cachedTarget.ny)
                    fbAttempts.add(Triple((screenW * sx).roundToInt(), (screenH * sy).roundToInt(), "target_cache"))
                } else {
                    val topSafeY = max(tabBottom + (screenH * 0.045).roundToInt(), (screenH * SPAWN_EMOTE_FALLBACK_NY).roundToInt())
                    fbAttempts.add(Triple(wheelCx, topSafeY, "top_slot_geom"))
                }
                val upperGapY = max(tabBottom + (screenH * 0.015).roundToInt(), (screenH * 0.133).roundToInt())
                if (fbAttempts.isEmpty() || abs(upperGapY - fbAttempts[0].second) > screenH * 0.015) {
                    fbAttempts.add(Triple(wheelCx, upperGapY, "top_slot_upper"))
                }

                for ((fx, fy, mode) in fbAttempts) {
                    if (shouldStop()) return "RETRY"
                    clickPoint(fx, fy, maxOffset = 4, clickTime = 65)
                    sleepCancelable(350L)
                    when (verifyWheelClosedAfterClick(tlRoi)) {
                        "ON_PLANE" -> return "ON_PLANE"
                        "CLOSED" -> {
                            tip("出生岛跳舞: $SPAWN_EMOTE_NAME")
                            log("[EMOTE] triggered $SPAWN_EMOTE_NAME via ${cand.source} fallback($mode, ny=${fmt(fy.toDouble() / screenH, 3)})")
                            return "DANCING"
                        }
                    }
                }
                closeEmoteWheelIfOpen(Point2i(cand.x, cand.y))
                log("[EMOTE] wheel opened via ${cand.source} but slots not ready / target missing, will retry")
                return "EMPTY"
            }

            if (cand.fromCache) {
                log("[EMOTE] cached emoteBtn missed, clearing and trying CV candidates")
                c.emoteBtn = null
                saveCalib()
            }
        }
        log("[EMOTE] emote wheel did not open after $maxTry candidates")
        return "RETRY"
    }

    // =========================================================================
    // Settlement score / rank extraction & overlay helpers
    // =========================================================================

    private fun extractMatchScore(results: List<OcrBox>): Int? =
        parseMatchScore(results, screenW, screenH)

    private fun extractRankLevel(results: List<OcrBox>): String? =
        parseRankLevel(results, screenW, screenH)

    private fun logSettleOcr(results: List<OcrBox>, tag: String = "SETTLE_OCR") {
        val interesting = results.filter { SETTLE_LOG_RE.containsMatchIn(it.label) }.take(14)
        if (interesting.isEmpty()) {
            log("[$tag] (no matching boxes, total=${results.size})")
            return
        }
        val summary = interesting.joinToString(" | ") { b ->
            val nx = fmt(b.cx.toDouble() / screenW, 2)
            val ny = fmt(b.cy.toDouble() / screenH, 2)
            "${b.label}@($nx,$ny)"
        }
        log("[$tag] $summary")
    }

    private fun findLeaveButton(frame: FrameBuffer, preferLeftOnly: Boolean): OcrBox? {
        val c = ensureCalib()
        val cached = c.leaveBtn
        if (cached != null && (!preferLeftOnly || cached.nx < 0.42)) {
            val cRoi = frame.normRect(
                clamp(cached.nx - 0.10, 0.0, 0.85),
                clamp(cached.ny - 0.12, 0.0, 0.80),
                0.20,
                0.24
            )
            val cHit = findMatch(ocrDetect(frame, cRoi, maxSideLen = 640, upscaleForLowRes = true), "离开")
            if (cHit != null) return cHit
        }

        val lHit = findMatch(ocrDetect(frame, frame.normRect(0.0, 0.38, 0.38, 0.56), maxSideLen = 640, upscaleForLowRes = true), "离开")
        if (lHit != null) {
            c.leaveBtn = NormPt(lHit.cx.toDouble() / screenW, lHit.cy.toDouble() / screenH)
            saveCalib()
            return lHit
        }
        if (preferLeftOnly) return null

        val rHit = findMatch(ocrDetect(frame, frame.normRect(0.55, 0.38, 0.45, 0.56), maxSideLen = 640, upscaleForLowRes = true), "离开")
        if (rHit != null) {
            c.leaveBtn = NormPt(rHit.cx.toDouble() / screenW, rHit.cy.toDouble() / screenH)
            saveCalib()
            return rHit
        }
        return null
    }

    private fun findCancelFollowButton(frame: FrameBuffer): OcrBox? {
        return findMatch(
            ocrDetect(frame, frame.normRect(0.0, 0.35, 0.38, 0.55), maxSideLen = 640, upscaleForLowRes = true),
            "取消跟随"
        ) ?: findMatch(
            ocrDetect(frame, frame.normRect(0.62, 0.35, 0.38, 0.55), maxSideLen = 640, upscaleForLowRes = true),
            "取消跟随"
        )
    }

    private fun quitMatchToLobby(): Boolean {
        stopSprintThread()
        tip("落陆地，退出本局重开")
        log("[GROUND] confirmed on land, quitting match to lobby")
        val returnRoi = normRect(0.02, 0.85, 0.26, 0.14)
        val confirmRoi = normRect(0.25, 0.30, 0.50, 0.50)

        for (attempt in 0..1) {
            if (shouldStop()) return false
            val frame = capture() ?: return false
            var retBtn = findMatch(ocrDetect(frame, returnRoi, maxSideLen = 640, upscaleForLowRes = true), "返回大厅")

            if (retBtn == null) {
                val gearX = if (attempt == 0) {
                    val mmLeft = resolveMinimapLeftX(frame)
                    clamp(mmLeft - screenW * 0.032, screenW * 0.62, screenW * 0.76)
                } else {
                    screenW * 0.690
                }
                val gearY = screenH * 0.062
                log("[GROUND] opening in-game settings gear at (${gearX.roundToInt()},${gearY.roundToInt()}) attempt=${attempt + 1}")
                clickPoint(gearX, gearY, maxOffset = 4, clickTime = 70)
                sleepCancelable(650L)

                val sFrame = capture() ?: continue
                retBtn = findMatch(ocrDetect(sFrame, returnRoi, maxSideLen = 640, upscaleForLowRes = true), "返回大厅")
                if (retBtn == null) {
                    val topRes = ocrDetect(sFrame, sFrame.normRect(0.04, 0.02, 0.94, 0.22), maxSideLen = 960)
                    if (findMatch(topRes, "高频设置|基础设置|云端方案管理|辅助瞄准") != null) {
                        // Settings is open, use bottom-left fallback coordinate for 返回大厅
                        clickNormalized(0.110, 0.935, maxOffset = 4, clickTime = 70)
                    } else {
                        continue
                    }
                } else {
                    clickMatch(retBtn, maxOffset = 6, clickTime = 70)
                }
            } else {
                clickMatch(retBtn, maxOffset = 6, clickTime = 70)
            }

            sleepCancelable(650L)
            val cFrame = capture() ?: continue
            val cRes = ocrDetect(cFrame, confirmRoi, maxSideLen = 640, upscaleForLowRes = true)
            val isExitApp = findMatch(cRes, "退出游戏|离开游戏") != null
            val okBtn = findMatch(cRes, "确定")
            if (!isExitApp && okBtn != null) {
                log("[GROUND] confirming quit match dialog at (${okBtn.cx},${okBtn.cy})")
                clickMatch(okBtn, maxOffset = 6, clickTime = 70)
                hasActiveMatch = false
                groundStreak = 0
                activePlan = null
                sleepCancelable(1500L)
                return true
            }
            if (!isExitApp && findMatch(cRes, "退出本局|逃跑|返回大厅") != null) {
                log("[GROUND] confirming quit match dialog via fallback coord")
                clickNormalized(0.572, 0.708, maxOffset = 5, clickTime = 70)
                hasActiveMatch = false
                groundStreak = 0
                activePlan = null
                sleepCancelable(1500L)
                return true
            }
        }
        log("[WARN] quitMatchToLobby did not see confirmation dialog")
        return false
    }

    private fun isLobbyScreen(topLeftResults: List<OcrBox>, frame: FrameBuffer?): Boolean {
        val startBtn = findMatch(topLeftResults, "开始游戏") ?: return false
        if (findMatch(topLeftResults, "匹配中") != null) return false
        if (frame != null) {
            val checkRect = IntRect(
                x = max(0, startBtn.left),
                y = max(0, startBtn.top),
                w = max(8, startBtn.width),
                h = max(8, startBtn.height)
            )
            if (frame.isRegionBright(checkRect, 160) < 0.35) return false
        }
        return true
    }

    private fun dismissShareRankingOverlay(frame: FrameBuffer): Point2i {
        val shareX = VisionPrimitives.findBrightCloseX(frame, frame.normRect(0.83, 0.01, 0.14, 0.12))
            ?: Point2i((screenW * 0.862).roundToInt(), (screenH * 0.056).roundToInt())
        tip("关闭分享名次页")
        clickPoint(shareX.x, shareX.y, maxOffset = 4, clickTime = 70)
        log("[STARTUP] closed share ranking overlay at (${shareX.x},${shareX.y})")
        return shareX
    }

    private fun findTopLeftHudMatch(boxes: List<OcrBox>, pattern: String): OcrBox? {
        val re = Regex(pattern)
        return boxes.firstOrNull { isTopLeftHudBox(it, screenW, screenH) && re.containsMatchIn(it.label) }
    }

    private fun hasBottomWhiteYellowModal(frame: FrameBuffer): Boolean {
        val leftBright = frame.isRegionBright(frame.normRect(0.32, 0.82, 0.12, 0.16), 190)
        val rightYellow = frame.countYellowRatio(frame.normRect(0.57, 0.82, 0.12, 0.16))
        return leftBright >= 0.20 && rightYellow >= 0.15
    }

    private fun hasCenterWhiteYellowOkModal(frame: FrameBuffer): Boolean {
        val bodyBright = frame.isRegionBright(frame.normRect(0.32, 0.26, 0.36, 0.38), 175)
        val okYellow = frame.countYellowRatio(frame.normRect(0.45, 0.66, 0.10, 0.09))
        return bodyBright >= 0.35 && okYellow >= 0.12
    }

    private fun dismissBlackRoomInfoModalIfAny(frame: FrameBuffer, skipPixelPrefilter: Boolean = false): Boolean {
        if (!skipPixelPrefilter && !hasCenterWhiteYellowOkModal(frame)) return false
        val modalRes = ocrDetect(frame, frame.normRect(0.28, 0.21, 0.44, 0.58), maxSideLen = 640, upscaleForLowRes = true)
        if (!isBlackRoomInfoModal(modalRes)) return false
        val okBtn = findMatch(modalRes, "确定")
        tip("关闭小黑屋说明弹窗")
        if (okBtn != null) {
            clickMatch(okBtn, maxOffset = 6, clickTime = 70)
            log("[BLACKROOM] dismissed info modal via 确定 at (${okBtn.cx},${okBtn.cy})")
        } else {
            clickNormalized(0.500, 0.705, maxOffset = 6, clickTime = 70)
            log("[BLACKROOM] dismissed info modal via fallback (0.500,0.705)")
        }
        activityPopupClicks = 0
        sleepCancelable(450L)
        return true
    }

    private fun logStuckScreenSummary(frame: FrameBuffer, tag: String) {
        val top = ocrDetect(frame, frame.normRect(0.0, 0.0, 1.0, 0.18), maxSideLen = 640, upscaleForLowRes = true)
        val mid = ocrDetect(frame, frame.normRect(0.15, 0.25, 0.70, 0.50), maxSideLen = 640, upscaleForLowRes = true)
        val bot = ocrDetect(frame, frame.normRect(0.0, 0.78, 1.0, 0.22), maxSideLen = 640, upscaleForLowRes = true)
        val summary = (top + mid + bot)
            .map { it.label.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(16)
            .joinToString(" | ")
        log("[$tag] round=$overlayEscapeRound backExit=$backTriggeredExitGame texts=${summary.ifEmpty { "(none)" }}")
    }

    private fun requestStuckRecoveryIfExpired(frame: FrameBuffer, reason: String): Boolean {
        val now = nowMs()
        if (detectStuckSinceMs == 0L) {
            detectStuckSinceMs = now
            return false
        }
        val stuckMs = now - detectStuckSinceMs
        if (stuckMs >= DETECT_STUCK_RECOVERY_MS && overlayEscapeRound >= DETECT_STUCK_MIN_ROUNDS) {
            logStuckScreenSummary(frame, "STUCK_RECOVER")
            log("[RECOVER] $reason stuck=${stuckMs / 1000L}s rounds=$overlayEscapeRound -> requesting game relaunch")
            tip("界面卡死，正在重拉游戏")
            detectStuckSinceMs = now
            overlayEscapeRound = 0
            backTriggeredExitGame = false
            callbacks.onStuckRecoveryRequested("$reason (${stuckMs / 1000L}s)")
            sleepCancelable(2500L)
            return true
        }
        return false
    }

    private fun runProgressiveEscapeStep(frame: FrameBuffer, reason: String) {
        if (detectStuckSinceMs == 0L) detectStuckSinceMs = nowMs()
        if (requestStuckRecoveryIfExpired(frame, reason)) return

        val round = overlayEscapeRound++
        if (round == 0 || round % 3 == 0) {
            logStuckScreenSummary(frame, "STUCK_DIAG")
        }
        val action = selectEscapeAction(round, backTriggeredExitGame)
        when (action) {
            EscapeAction.TOP_RIGHT_CLOSE_X -> {
                val fbClose = VisionPrimitives.findBrightCloseX(frame, frame.normRect(0.75, 0.01, 0.24, 0.18))
                if (fbClose != null) {
                    tip("尝试关闭未知覆盖页")
                    clickPoint(fbClose.x, fbClose.y, maxOffset = 4, clickTime = 70)
                    log("[ESCAPE] $reason round=$round action=TOP_RIGHT_CLOSE_X at (${fbClose.x},${fbClose.y})")
                } else {
                    val tlBack = VisionPrimitives.findBrightCloseX(frame, frame.normRect(0.01, 0.01, 0.13, 0.14))
                        ?: Point2i((screenW * 0.045).roundToInt(), (screenH * 0.055).roundToInt())
                    tip("尝试左上返回关闭页面")
                    clickPoint(tlBack.x, tlBack.y, maxOffset = 4, clickTime = 70)
                    log("[ESCAPE] $reason round=$round action=TOP_LEFT_BACK_FALLBACK at (${tlBack.x},${tlBack.y})")
                }
            }
            EscapeAction.SEND_BACK -> {
                runCatching { activeClient?.sendKey(4) }
                tip("尝试返回关闭未知页")
                log("[ESCAPE] $reason round=$round action=SEND_BACK")
            }
            EscapeAction.TOP_LEFT_BACK -> {
                val tlBack = VisionPrimitives.findBrightCloseX(frame, frame.normRect(0.01, 0.01, 0.13, 0.14))
                    ?: Point2i((screenW * 0.045).roundToInt(), (screenH * 0.055).roundToInt())
                tip("尝试左上返回关闭页面")
                clickPoint(tlBack.x, tlBack.y, maxOffset = 4, clickTime = 70)
                log("[ESCAPE] $reason round=$round action=TOP_LEFT_BACK at (${tlBack.x},${tlBack.y})")
            }
            EscapeAction.BOTTOM_CANCEL_OR_EDGE -> {
                if (hasBottomWhiteYellowModal(frame)) {
                    tip("尝试关闭未知弹窗")
                    clickNormalized(0.370, 0.905, maxOffset = 4, clickTime = 70)
                    log("[ESCAPE] $reason round=$round action=BOTTOM_LEFT_CANCEL")
                } else {
                    val nx = if ((round / 6) % 2 == 0) 0.965 else 0.035
                    tip("点击边缘关闭浮窗")
                    clickNormalized(nx, 0.500, maxOffset = 4, clickTime = 70)
                    log("[ESCAPE] $reason round=$round action=EDGE_TAP nx=$nx")
                }
            }
            EscapeAction.DOUBLE_BACK_OR_CORNER_X -> {
                if (!backTriggeredExitGame) {
                    runCatching { activeClient?.sendKey(4) }
                    sleepCancelable(320L)
                    runCatching { activeClient?.sendKey(4) }
                    tip("连续返回退出覆盖页")
                    log("[ESCAPE] $reason round=$round action=DOUBLE_BACK")
                } else {
                    tip("尝试右上角关闭页面")
                    clickNormalized(0.946, 0.052, maxOffset = 4, clickTime = 70)
                    log("[ESCAPE] $reason round=$round action=CORNER_X_FALLBACK")
                }
            }
            EscapeAction.STANDARD_CLOSE_X -> {
                val useOuter = (round / 6) % 2 == 0
                val nx = if (useOuter) 0.946 else 0.851
                val ny = if (useOuter) 0.045 else 0.100
                tip("尝试关闭覆盖页")
                clickNormalized(nx, ny, maxOffset = 4, clickTime = 70)
                log("[ESCAPE] $reason round=$round action=STANDARD_CLOSE_X ($nx,$ny)")
            }
        }
    }

    private fun dismissChatOrAssistantIfAny(
        frame: FrameBuffer,
        tlRes: List<OcrBox>,
        bannerRes: List<OcrBox>,
        popRes: List<OcrBox>
    ): Boolean {
        val chatBotRes = ocrDetect(frame, frame.normRect(0.05, 0.78, 0.90, 0.22), maxSideLen = 640, upscaleForLowRes = true)
        val combined = ArrayList<OcrBox>(tlRes.size + bannerRes.size + popRes.size + chatBotRes.size)
        combined.addAll(tlRes)
        combined.addAll(bannerRes)
        combined.addAll(popRes)
        combined.addAll(chatBotRes)
        if (!isChatOrAssistantScreen(combined)) return false

        if (detectStuckSinceMs == 0L) detectStuckSinceMs = nowMs()
        if (requestStuckRecoveryIfExpired(frame, "chat_assistant_overlay")) return true

        val topBarRes = ocrDetect(frame, frame.normRect(0.0, 0.0, 1.0, 0.16), maxSideLen = 640, upscaleForLowRes = true)
        val closeTextBtn = findMatch(topBarRes, "返回大厅|退出对话|结束对话|关闭|退出|返回")
        if (closeTextBtn != null && overlayEscapeRound < 2) {
            overlayEscapeRound++
            tip("关闭聊天助手: ${closeTextBtn.label}")
            clickMatch(closeTextBtn, maxOffset = 4, clickTime = 70)
            log("[CHAT] dismissed via top button '${closeTextBtn.label}' at (${closeTextBtn.cx},${closeTextBtn.cy}) round=$overlayEscapeRound")
            return true
        }

        // Chat/AI pages typically have top-left back arrow or close via BACK key (double-BACK if IME is up)
        val round = overlayEscapeRound++
        if (round == 0 || round % 3 == 0) {
            logStuckScreenSummary(frame, "CHAT_OVERLAY")
        }
        when (round % 5) {
            0 -> {
                if (!backTriggeredExitGame) {
                    runCatching { activeClient?.sendKey(4) }
                    tip("返回关闭聊天助手")
                    log("[CHAT] sent BACK to dismiss chat/assistant round=$round")
                } else {
                    val tlBack = VisionPrimitives.findBrightCloseX(frame, frame.normRect(0.01, 0.01, 0.13, 0.14))
                        ?: Point2i((screenW * 0.045).roundToInt(), (screenH * 0.055).roundToInt())
                    tip("点击左上返回关闭聊天")
                    clickPoint(tlBack.x, tlBack.y, maxOffset = 4, clickTime = 70)
                    log("[CHAT] clicked top-left back at (${tlBack.x},${tlBack.y}) round=$round")
                }
            }
            1 -> {
                val tlBack = VisionPrimitives.findBrightCloseX(frame, frame.normRect(0.01, 0.01, 0.13, 0.14))
                    ?: Point2i((screenW * 0.045).roundToInt(), (screenH * 0.055).roundToInt())
                tip("点击左上返回关闭聊天")
                clickPoint(tlBack.x, tlBack.y, maxOffset = 4, clickTime = 70)
                log("[CHAT] clicked top-left back at (${tlBack.x},${tlBack.y}) round=$round")
            }
            2 -> {
                val trClose = VisionPrimitives.findBrightCloseX(frame, frame.normRect(0.84, 0.01, 0.15, 0.14))
                    ?: Point2i((screenW * 0.946).roundToInt(), (screenH * 0.052).roundToInt())
                tip("点击右上关闭聊天")
                clickPoint(trClose.x, trClose.y, maxOffset = 4, clickTime = 70)
                log("[CHAT] clicked top-right close at (${trClose.x},${trClose.y}) round=$round")
            }
            3 -> {
                if (!backTriggeredExitGame) {
                    runCatching { activeClient?.sendKey(4) }
                    sleepCancelable(320L)
                    runCatching { activeClient?.sendKey(4) }
                    tip("连续返回关闭聊天与键盘")
                    log("[CHAT] sent double BACK to dismiss IME + chat round=$round")
                } else {
                    tip("点击右侧空白关闭聊天")
                    clickNormalized(0.965, 0.500, maxOffset = 4, clickTime = 70)
                    log("[CHAT] clicked right edge fallback round=$round")
                }
            }
            else -> {
                tip("点击边缘收起聊天窗口")
                clickNormalized(0.965, 0.500, maxOffset = 4, clickTime = 70)
                log("[CHAT] clicked right edge to close chat drawer round=$round")
            }
        }
        return true
    }

    private fun dismissStartupOverlayIfAny(
        frame: FrameBuffer,
        tlRes: List<OcrBox>,
        bannerRes: List<OcrBox> = emptyList()
    ): BotState? {
        if (detectStuckSinceMs == 0L) detectStuckSinceMs = nowMs()

        // 1. Foreground modal dialog FIRST (before promo-btn check so dimmed background "立即前往" cannot swallow it)
        val popRes = ocrDetect(frame, frame.normRect(0.22, 0.21, 0.56, 0.62), maxSideLen = 640, upscaleForLowRes = true)
        val confirmBtn = findMatch(popRes, "确定")
        val cancelBtn = findMatch(popRes, "取消")
        if (isBlackRoomInfoModal(popRes)) {
            activityPopupClicks = 0
            tip("关闭小黑屋说明弹窗")
            if (confirmBtn != null) {
                clickMatch(confirmBtn, maxOffset = 6, clickTime = 70)
                log("[STARTUP] dismissed black-room info modal via 确定 at (${confirmBtn.cx},${confirmBtn.cy})")
            } else {
                clickNormalized(0.500, 0.705, maxOffset = 6, clickTime = 70)
                log("[STARTUP] dismissed black-room info modal via fallback (0.500,0.705)")
            }
            return BotState.DETECT
        }
        val isExitMatchPrompt = findMatch(popRes, "退出本局|逃跑") != null
        val isExitGamePrompt = !isExitMatchPrompt && findMatch(popRes, "退出游戏|离开游戏|确认退出") != null
        if (isExitGamePrompt && cancelBtn != null) {
            activityPopupClicks = 0
            backTriggeredExitGame = true
            tip("取消退出游戏弹窗")
            clickMatch(cancelBtn, maxOffset = 6, clickTime = 70)
            log("[STARTUP] cancelled exit-game prompt (backTriggeredExitGame=true, escapeRound=$overlayEscapeRound)")
            return BotState.DETECT
        }
        val isReconnectPrompt = findMatch(popRes, "重新进入竞赛|重新连接|重连|重新进入") != null
        if (isReconnectPrompt) {
            if (isBlackRoomMode() && confirmBtn != null) {
                activityPopupClicks = 0
                tip("重连小黑屋对局继续刷时长")
                clickMatch(confirmBtn, maxOffset = 6, clickTime = 70)
                log("[STARTUP] accepted reconnect modal in black-room mode to preserve match duration")
                return BotState.DETECT
            }
            if (cancelBtn != null) {
                activityPopupClicks = 0
                tip("放弃残局重连，直接开新局")
                clickMatch(cancelBtn, maxOffset = 6, clickTime = 70)
                log("[STARTUP] declined reconnect modal via 取消 to start fresh match")
                hasActiveMatch = false
                return BotState.DETECT
            }
        }
        val centerBright = if (cancelBtn != null && confirmBtn != null) {
            frame.isRegionBright(frame.normRect(0.32, 0.30, 0.36, 0.32), 170)
        } else {
            0.0
        }
        if (!isExitGamePrompt && confirmBtn != null && (isReconnectPrompt || isExitMatchPrompt || (cancelBtn != null && centerBright > 0.4))) {
            activityPopupClicks = 0
            overlayEscapeRound++
            tip("处理弹窗: ${confirmBtn.label}")
            clickMatch(confirmBtn, maxOffset = 6, clickTime = 70)
            log("[STARTUP] dismissed foreground modal: ${confirmBtn.label} reconnect=$isReconnectPrompt exitMatch=$isExitMatchPrompt centerBright=${fmt(centerBright, 2)}")
            return BotState.DETECT
        }

        // 1.5 Chat / AI assistant / robot conversation overlay (before dimmed-lobby / promo checks!)
        if (dismissChatOrAssistantIfAny(frame, tlRes, bannerRes, popRes)) {
            return BotState.DETECT
        }

        // 2. Left side of share ranking bar (right 0.35..1.0 was already checked by handleDetect's botRes)
        val shareLeftRes = ocrDetect(frame, frame.normRect(0.10, 0.84, 0.28, 0.16), maxSideLen = 640, upscaleForLowRes = true)
        if (findMatch(shareLeftRes, SHARE_KEYWORDS) != null) {
            activityPopupClicks = 0
            dismissShareRankingOverlay(frame)
            return BotState.SETTLEMENT
        }

        // 3. Announcement popup
        val annRes = ocrDetect(frame, frame.normRect(0.15, 0.08, 0.35, 0.38), maxSideLen = 640, upscaleForLowRes = true)
        if (findMatch(annRes, "更新公告|历史修复公告|公告") != null) {
            if (overlayEscapeRound >= 3) {
                runProgressiveEscapeStep(frame, "announcement_stuck")
                return BotState.DETECT
            }
            activityPopupClicks = 0
            overlayEscapeRound++
            val annX = VisionPrimitives.findBrightCloseX(frame, frame.normRect(0.75, 0.11, 0.10, 0.10))
                ?: Point2i((screenW * 0.797).roundToInt(), (screenH * 0.157).roundToInt())
            tip("关闭公告弹窗")
            clickPoint(annX.x, annX.y, maxOffset = 4, clickTime = 70)
            log("[STARTUP] closed announcement popup at (${annX.x},${annX.y}) round=$overlayEscapeRound")
            return BotState.DETECT
        }

        // 3.5 Tournament livestream promo popup (no top-right X, bottom white/yellow buttons)
        val isTournamentLive = findMatch(bannerRes, "总决赛|比赛时间|全国大赛|赛事直播|冠军赛|职业联赛") != null
        if (isTournamentLive) {
            activityPopupClicks++
            if (overlayEscapeRound >= 3) {
                runProgressiveEscapeStep(frame, "tournament_live_stuck")
                return BotState.DETECT
            }
            overlayEscapeRound++
            if (hasBottomWhiteYellowModal(frame) && activityPopupClicks % 2 == 1) {
                tip("关闭赛事弹窗")
                clickNormalized(0.370, 0.905, maxOffset = 4, clickTime = 70)
                log("[STARTUP] closed tournament live popup via left button clicks=$activityPopupClicks")
            } else {
                val closeX = VisionPrimitives.findBrightCloseX(frame, frame.normRect(0.75, 0.01, 0.24, 0.18))
                if (closeX != null) {
                    tip("关闭赛事弹窗")
                    clickPoint(closeX.x, closeX.y, maxOffset = 4, clickTime = 70)
                    log("[STARTUP] closed tournament live popup at (${closeX.x},${closeX.y}) clicks=$activityPopupClicks")
                } else {
                    runCatching { activeClient?.sendKey(4) }
                    tip("返回关闭赛事弹窗")
                    log("[STARTUP] sent BACK to close tournament live popup clicks=$activityPopupClicks")
                }
            }
            return BotState.DETECT
        }

        // 4. Generic prompt (suppressed by promo buttons unless activity close-X already looped >= 3 times)
        val hasPromoBtn = findMatch(popRes, "立即前往|立即抢号|立即参与|立即领取|前往查看") != null
        val ignorePromo = activityPopupClicks >= 3
        if (!hasPromoBtn || ignorePromo) {
            val pattern = if (ignorePromo) {
                "确定|取消|我知道了|知道了|暂不需要|返回大厅|退出观战|继续|同意|跳过|重新连接|重连|重新进入|稍后再说"
            } else {
                "暂不需要|返回大厅|退出观战|继续|确定|我知道了|知道了|同意|跳过|重新连接|重连|重新进入|稍后再说"
            }
            val popupBtn = findMatch(popRes, pattern)
            if (popupBtn != null) {
                activityPopupClicks = 0
                overlayEscapeRound++
                tip("处理弹窗: ${popupBtn.label}")
                clickMatch(popupBtn, maxOffset = 6, clickTime = 70)
                log("[STARTUP] dismissed prompt: ${popupBtn.label} ignorePromo=$ignorePromo round=$overlayEscapeRound")
                val isSettleAction = Regex("返回大厅|退出观战|继续").containsMatchIn(popupBtn.label)
                return if (hasActiveMatch && !isReconnectPrompt && isSettleAction && settlementNoProgressRounds < 2) {
                    BotState.SETTLEMENT
                } else {
                    BotState.DETECT
                }
            }
        }

        // 5. Dimmed lobby activity popup
        val isDimmedLobby = findMatch(tlRes, "开始游戏") != null && !isLobbyScreen(tlRes, frame)
        val brRes = ocrDetect(frame, frame.normRect(0.62, 0.80, 0.36, 0.18), maxSideLen = 640, upscaleForLowRes = true)
        val hasNoMoreToday = findMatch(brRes, "今日内不再弹出|不再提示|点击空白处关闭") != null
        if (isDimmedLobby || hasNoMoreToday || hasPromoBtn) {
            activityPopupClicks++
            if (activityPopupClicks >= 4 || overlayEscapeRound >= 3) {
                runProgressiveEscapeStep(frame, "dimmed_lobby_popup")
                return BotState.DETECT
            }
            overlayEscapeRound++
            val actX = VisionPrimitives.findBrightCloseX(frame, frame.normRect(0.78, 0.04, 0.16, 0.16))
                ?: Point2i((screenW * 0.851).roundToInt(), (screenH * 0.100).roundToInt())
            tip("关闭活动弹窗")
            clickPoint(actX.x, actX.y, maxOffset = 4, clickTime = 70)
            log("[STARTUP] closed lobby activity popup at (${actX.x},${actX.y}) dimmed=$isDimmedLobby noMore=$hasNoMoreToday promo=$hasPromoBtn clicks=$activityPopupClicks")
            return BotState.DETECT
        }

        val rightTabRes = ocrDetect(frame, frame.normRect(0.88, 0.08, 0.12, 0.45), maxSideLen = 640, upscaleForLowRes = true)
        var isActCenter = findMatch(rightTabRes, "活动|资讯") != null
        if (!isActCenter) {
            val welfareRes = ocrDetect(frame, frame.normRect(0.80, 0.08, 0.20, 0.55), maxSideLen = 640, upscaleForLowRes = true)
            isActCenter = findMatch(welfareRes, "重磅福利|玩法福利") != null
        }
        if (isActCenter) {
            if (overlayEscapeRound >= 3) {
                runProgressiveEscapeStep(frame, "activity_center_stuck")
                return BotState.DETECT
            }
            activityPopupClicks = 0
            overlayEscapeRound++
            val fullX = VisionPrimitives.findBrightCloseX(frame, frame.normRect(0.91, 0.01, 0.08, 0.09))
                ?: Point2i((screenW * 0.946).roundToInt(), (screenH * 0.042).roundToInt())
            tip("关闭活动中心")
            clickPoint(fullX.x, fullX.y, maxOffset = 4, clickTime = 70)
            log("[STARTUP] closed fullscreen activity center at (${fullX.x},${fullX.y}) round=$overlayEscapeRound")
            return BotState.DETECT
        }

        if (closeSettingsIfOpened(frame)) {
            activityPopupClicks = 0
            overlayEscapeRound++
            log("[STARTUP] closed stray settings page round=$overlayEscapeRound")
            return BotState.DETECT
        }

        val mapLeftRes = ocrDetect(frame, frame.normRect(0.02, 0.12, 0.30, 0.35), maxSideLen = 640, upscaleForLowRes = true)
        if (findMatch(mapLeftRes, "经典吃鸡") != null) {
            activityPopupClicks = 0
            overlayEscapeRound++
            clickNormalized(0.946, 0.042, maxOffset = 4, clickTime = 70)
            log("[STARTUP] closed stray map selector round=$overlayEscapeRound")
            return BotState.DETECT
        }

        return null
    }

    // =========================================================================
    // Lobby startup setup (lowest FPS + classic Erangel 4-player auto-match off)
    // =========================================================================

    private fun waitBackToCleanLobby(maxCloseTries: Int = 2): Boolean {
        val tlRoi = normRect(0.0, 0.0, 0.34, 0.36)
        for (i in 0..maxCloseTries) {
            if (shouldStop()) return false
            val frame = capture()
            if (frame != null) {
                val tlRes = ocrDetect(frame, tlRoi, maxSideLen = 640, upscaleForLowRes = true)
                if (isLobbyScreen(tlRes, frame)) return true
            }
            if (i < maxCloseTries) {
                clickNormalized(0.946, 0.045, maxOffset = 4, clickTime = 65)
                sleepCancelable(750L)
            }
        }
        return false
    }

    private fun ensureLowestFrameRate() {
        tip("自动切换最低帧率")
        var settingsHit: OcrBox? = null
        for (mt in 0..1) {
            if (shouldStop()) return
            clickNormalized(0.940, 0.966, maxOffset = 4, clickTime = 65)
            sleepCancelable(750L)
            val mFrame = capture() ?: continue
            val drawerRes = ocrDetect(mFrame, mFrame.normRect(0.70, 0.05, 0.30, 0.45), maxSideLen = 640, upscaleForLowRes = true)
            settingsHit = findMatch(drawerRes, "设置")
            if (settingsHit != null) break
        }
        if (settingsHit != null) {
            clickMatch(settingsHit, maxOffset = 5, clickTime = 65)
        } else {
            clickNormalized(0.905, 0.145, maxOffset = 5, clickTime = 65)
        }
        sleepCancelable(900L)

        var gfxHit: OcrBox? = null
        var inSettings = false
        capture()?.let { sFrame ->
            val sideRes = ocrDetect(sFrame, sFrame.normRect(0.87, 0.06, 0.13, 0.70), maxSideLen = 640, upscaleForLowRes = true)
            gfxHit = findMatch(sideRes, "画面")
            inSettings = gfxHit != null || findMatch(sideRes, "基础") != null
        }
        if (!inSettings) {
            log("[SETUP] settings page did not open, returning to lobby")
            waitBackToCleanLobby(2)
            return
        }
        if (gfxHit != null) {
            clickMatch(gfxHit, maxOffset = 5, clickTime = 65)
        } else {
            clickNormalized(0.930, 0.280, maxOffset = 5, clickTime = 65)
        }
        sleepCancelable(750L)

        var inGraphics = false
        var lowHit: OcrBox? = null
        capture()?.let { gFrame ->
            val hdrRes = ocrDetect(gFrame, gFrame.normRect(0.04, 0.12, 0.55, 0.45), maxSideLen = 640, upscaleForLowRes = true)
            val fpsLabel = findMatch(hdrRes, "帧数设置")
            inGraphics = fpsLabel != null || findMatch(hdrRes, "画面品质") != null
            if (inGraphics) {
                val rowY = if (fpsLabel != null) clamp(fpsLabel.bottom.toDouble() / screenH, 0.30, 0.50) else 0.40
                val lowRes = ocrDetect(gFrame, gFrame.normRect(0.04, rowY, 0.26, 0.14), maxSideLen = 640, upscaleForLowRes = true)
                lowHit = findMatch(lowRes, "低", exact = true)
            }
        }
        val via = when {
            lowHit != null -> {
                clickMatch(lowHit, maxOffset = 4, clickTime = 65)
                "ocr"
            }
            inGraphics -> {
                clickNormalized(0.098, 0.470, maxOffset = 4, clickTime = 65)
                "fallback"
            }
            else -> {
                log("[SETUP] graphics tab not detected, skipping frame rate click")
                waitBackToCleanLobby(2)
                return
            }
        }
        sleepCancelable(550L)

        capture()?.let { cFrame ->
            val cRes = ocrDetect(cFrame, cFrame.normRect(0.25, 0.35, 0.50, 0.40), maxSideLen = 640, upscaleForLowRes = true)
            val cOk = findMatch(cRes, "确定")
            if (cOk != null) {
                clickMatch(cOk, maxOffset = 5, clickTime = 65)
                sleepCancelable(400L)
            }
        }

        log("[SETUP] switched frame rate to 低 (via $via)")
        clickNormalized(0.946, 0.045, maxOffset = 4, clickTime = 65)
        sleepCancelable(750L)
        waitBackToCleanLobby(1)
    }

    private fun ensureClassicErangelSoloSquad(switchToRanked: Boolean = true) {
        tip("选择经典海岛四人关匹配")
        var entered = false
        var classicBtn: OcrBox? = null
        for (ot in 0..1) {
            if (shouldStop()) return
            clickNormalized(0.110, 0.190, maxOffset = 6, clickTime = 65)
            sleepCancelable(950L)
            val mFrame = capture() ?: continue
            if (dismissBlackRoomInfoModalIfAny(mFrame)) continue
            val leftRes = ocrDetect(mFrame, mFrame.normRect(0.02, 0.12, 0.32, 0.35), maxSideLen = 640, upscaleForLowRes = true)
            classicBtn = findMatch(leftRes, "经典吃鸡")
            val topRes = ocrDetect(mFrame, mFrame.normRect(0.55, 0.00, 0.35, 0.10), maxSideLen = 640, upscaleForLowRes = true)
            if (classicBtn != null || findMatch(topRes, "自动匹配队友") != null) {
                entered = true
                break
            }
            val tabRes = ocrDetect(mFrame, mFrame.normRect(0.02, 0.00, 0.35, 0.10), maxSideLen = 640, upscaleForLowRes = true)
            val peaceTab = findMatch(tabRes, "和平精英")
            if (peaceTab != null) {
                clickMatch(peaceTab, maxOffset = 5, clickTime = 65)
                sleepCancelable(600L)
                entered = true
                break
            }
        }
        if (!entered) {
            log("[SETUP] map selector did not open, returning to lobby")
            waitBackToCleanLobby(1)
            return
        }

        if (classicBtn != null) {
            clickMatch(classicBtn, maxOffset = 5, clickTime = 65)
        } else {
            clickNormalized(0.115, 0.255, maxOffset = 5, clickTime = 65)
        }
        sleepCancelable(650L)

        if (switchToRanked) {
            capture()?.let { rFrame ->
                val swRes = ocrDetect(rFrame, rFrame.normRect(0.50, 0.00, 0.20, 0.10), maxSideLen = 640, upscaleForLowRes = true)
                val swRank = findMatch(swRes, "切换经典排位")
                if (swRank != null) {
                    clickMatch(swRank, maxOffset = 4, clickTime = 65)
                    sleepCancelable(600L)
                    log("[SETUP] switched to classic ranked mode")
                }
            }
        }

        // Ensure ONLY "经典海岛" is checked in the 2x3 multi-select map grid
        data class MapSlot(val tag: String, val x0: Double, val x1: Double, val y0: Double, val y1: Double) {
            val cx: Double get() = (x0 + x1) * 0.5
            val cy: Double get() = (y0 + y1) * 0.5
            fun cornerRect(f: FrameBuffer): IntRect = f.normRect(x0, y0, 0.042, 0.082)
        }
        val mapSlots = listOf(
            MapSlot("r0c0", 0.547, 0.748, 0.080, 0.320),
            MapSlot("r0c1", 0.753, 0.955, 0.080, 0.320),
            MapSlot("r1c0", 0.547, 0.748, 0.335, 0.575),
            MapSlot("r1c1", 0.753, 0.955, 0.335, 0.575),
            MapSlot("r2c0", 0.547, 0.748, 0.590, 0.830),
            MapSlot("r2c1", 0.753, 0.955, 0.590, 0.830)
        )

        var erangelSlotIdx = 1 // Default r0c1 (top-right card)
        var erangelHit: OcrBox? = null
        capture()?.let { mapFrame ->
            val mapRes = ocrDetect(mapFrame, mapFrame.normRect(0.52, 0.08, 0.46, 0.80), maxSideLen = 960, upscaleForLowRes = true)
            erangelHit = findMatch(mapRes, "经典海岛", exact = true) ?: findMatch(mapRes, "经典海岛")
            erangelHit?.let { hit ->
                val nx = hit.cx.toDouble() / screenW
                val ny = hit.cy.toDouble() / screenH
                val matchedIdx = mapSlots.indexOfFirst { nx in (it.x0 - 0.03)..(it.x1 + 0.03) && ny in (it.y0 - 0.03)..(it.y1 + 0.03) }
                if (matchedIdx >= 0) erangelSlotIdx = matchedIdx
            }
            // Step A: check 经典海岛 first ONLY if it isn't already checked (avoids unchecking it!)
            val erSlot = mapSlots[erangelSlotIdx]
            val erYellow = mapFrame.countYellowRatio(erSlot.cornerRect(mapFrame))
            if (erYellow < 0.10) {
                if (erangelHit != null) {
                    clickMatch(erangelHit, maxOffset = 6, clickTime = 65)
                } else {
                    clickNormalized(erSlot.cx, erSlot.cy, maxOffset = 6, clickTime = 65)
                }
                log("[SETUP] selected 经典海岛 slot=${erSlot.tag} prevYellow=${fmt(erYellow, 3)}")
                sleepCancelable(450L)
            } else {
                log("[SETUP] 经典海岛 already checked slot=${erSlot.tag} yellow=${fmt(erYellow, 3)}")
            }
        }

        // Step B: uncheck any OTHER checked map cards (e.g. 冰雪新疆:阿勒泰-海岛 in r0c0)
        capture()?.let { uFrame ->
            for ((idx, slot) in mapSlots.withIndex()) {
                if (idx == erangelSlotIdx || shouldStop()) continue
                val yRatio = uFrame.countYellowRatio(slot.cornerRect(uFrame))
                if (yRatio >= 0.10) {
                    clickNormalized(slot.cx, slot.cy, maxOffset = 6, clickTime = 65)
                    log("[SETUP] unchecked other map slot=${slot.tag} yellow=${fmt(yRatio, 3)}")
                    sleepCancelable(400L)
                }
            }
        }

        var needSquad4 = false
        capture()?.let { sqFrame ->
            val sqRes = ocrDetect(sqFrame, sqFrame.normRect(0.76, 0.00, 0.18, 0.10), maxSideLen = 640, upscaleForLowRes = true)
            needSquad4 = findMatch(sqRes, "四人|4人") == null
        }
        if (needSquad4) {
            clickNormalized(0.862, 0.042, maxOffset = 4, clickTime = 65)
            sleepCancelable(550L)
            clickNormalized(0.869, 0.309, maxOffset = 4, clickTime = 65)
            sleepCancelable(450L)
            clickNormalized(0.862, 0.042, maxOffset = 4, clickTime = 65)
            sleepCancelable(400L)
            log("[SETUP] selected 4-player squad")
        }

        var autoMatchOff = false
        for (at in 0..2) {
            if (shouldStop()) return
            val aFrame = capture() ?: break
            val amRes = ocrDetect(aFrame, aFrame.normRect(0.60, 0.00, 0.25, 0.10), maxSideLen = 640, upscaleForLowRes = true)
            val matchHit = findMatch(amRes, "自动匹配队友")
            val boxW = (screenW * 0.028).roundToInt()
            val boxRect = if (matchHit != null) {
                IntRect(
                    x = max(0, matchHit.left - boxW),
                    y = max(0, (matchHit.top - screenH * 0.012).roundToInt()),
                    w = max(4, boxW),
                    h = max(4, (screenH * 0.052).roundToInt())
                )
            } else {
                IntRect(
                    x = (screenW * 0.680).roundToInt(),
                    y = (screenH * 0.015).roundToInt(),
                    w = max(4, (screenW * 0.030).roundToInt()),
                    h = max(4, (screenH * 0.052).roundToInt())
                )
            }
            val ratio = aFrame.countYellowRatio(boxRect)
            if (ratio >= 0.012) {
                val tx = if (at == 0 && matchHit != null) {
                    (boxRect.x + boxRect.w * 0.5).coerceAtLeast(4.0)
                } else {
                    screenW * 0.695
                }
                val ty = if (at == 0 && matchHit != null) {
                    matchHit.cy.toDouble()
                } else {
                    screenH * 0.040
                }
                clickPoint(tx, ty, maxOffset = 2, clickTime = 65)
                log("[SETUP] toggled auto-match off try=${at + 1} yellow=${fmt(ratio, 3)} pt=(${tx.roundToInt()},${ty.roundToInt()})")
                sleepCancelable(550L)
            } else {
                autoMatchOff = true
                log("[SETUP] auto-match off confirmed try=${at + 1} yellow=${fmt(ratio, 3)}")
                break
            }
        }

        var cfHit: OcrBox? = null
        capture()?.let { fFrame ->
            val cfRes = ocrDetect(fFrame, fFrame.normRect(0.80, 0.86, 0.19, 0.13), maxSideLen = 640, upscaleForLowRes = true)
            cfHit = findMatch(cfRes, "确定")
        }
        if (cfHit != null) {
            clickMatch(cfHit, maxOffset = 5, clickTime = 65)
        } else {
            clickNormalized(0.900, 0.938, maxOffset = 5, clickTime = 65)
        }
        sleepCancelable(850L)
        if (!waitBackToCleanLobby(1)) {
            clickNormalized(0.946, 0.042, maxOffset = 4, clickTime = 65)
            sleepCancelable(600L)
        }

        if (autoMatchOff) {
            mapSetupDone = true
            log("[SETUP] classic Erangel 4-player + auto-match off confirmed")
        } else {
            log("[WARN] classic Erangel setup finished, auto-match off unconfirmed")
        }
    }

    private fun runLobbyStartupSetup() {
        if (currentSettings()?.autoLobbySetupEnabled != true) return
        if (!fpsSetupDone) {
            fpsSetupDone = true
            try {
                ensureLowestFrameRate()
            } catch (t: Throwable) {
                log("[WARN] ensureLowestFrameRate failed: ${t.message}")
                waitBackToCleanLobby(2)
            }
        }
        if (shouldStop()) return
        if (!mapSetupDone) {
            try {
                ensureClassicErangelSoloSquad(switchToRanked = !isBlackRoomMode())
            } catch (t: Throwable) {
                log("[WARN] ensureClassicErangelSoloSquad failed: ${t.message}")
                waitBackToCleanLobby(2)
            }
        }
    }

    // =========================================================================
    // Map profile & water button helpers
    // =========================================================================

    private fun detectMapProfile(frame: FrameBuffer, mapRoi: IntRect): MapProfile {
        val innerRoi = frame.clampRect(
            IntRect(
                x = (mapRoi.x + mapRoi.w * 0.05).roundToInt(),
                y = (mapRoi.y + mapRoi.h * 0.05).roundToInt(),
                w = (mapRoi.w * 0.90).roundToInt(),
                h = (mapRoi.h * 0.82).roundToInt()
            )
        )
        val res = ocrDetect(frame, innerRoi, maxSideLen = 960)
        val allText = res.joinToString(" ") { it.label }
        val prof = FlightPlanner.detectMapProfileFromText(allText)
        log("[MAP] profile=${prof.name} vPlane=${prof.vPlane} driftPx=${prof.driftPx} maxGlidePx=${prof.maxGlidePx}")
        return prof
    }

    private data class WaterButtons(val diveHit: OcrBox?, val floatHit: OcrBox?, val raw: List<OcrBox>)

    private fun detectWaterButtons(frame: FrameBuffer, actRoi: IntRect? = null): WaterButtons {
        val roi = actRoi ?: frame.normRect(0.65, 0.50, 0.35, 0.45)
        val raw = ocrDetect(frame, roi, maxSideLen = 960, upscaleForLowRes = true)
        val diveHit = findMatch(raw, "下潜")
        val floatHit = findMatch(raw, "上浮")
        if (diveHit != null) {
            val c = ensureCalib()
            c.diveBtn = NormPt(diveHit.cx.toDouble() / screenW, diveHit.cy.toDouble() / screenH)
            saveCalib()
        }
        return WaterButtons(diveHit, floatHit, raw)
    }

    private fun hasPositiveAirborneHud(frame: FrameBuffer): Boolean {
        val airRes = ocrDetect(frame, frame.normRect(0.26, 0.20, 0.50, 0.62), maxSideLen = 640, upscaleForLowRes = true)
        if (findMatch(airRes, "海拔|千米|开伞") != null) return true
        val wRes = detectWaterButtons(frame, frame.normRect(0.65, 0.50, 0.35, 0.45))
        return wRes.diveHit != null || wRes.floatHit != null || findMatch(wRes.raw, "开伞") != null
    }

    // =========================================================================
    // 8-State Finite State Machine
    // =========================================================================

    private fun handleDetect(): BotState {
        val t0 = nowMs()
        val frame = capture() ?: run {
            sleepCancelable(500L)
            return BotState.DETECT
        }

        val tlRoi = frame.normRect(0.0, 0.0, 0.34, 0.36)
        val botRoi = frame.normRect(0.35, 0.85, 0.65, 0.15)
        val actRoi = frame.normRect(0.65, 0.50, 0.35, 0.45)
        val bannerRoi = frame.normRect(0.28, 0.00, 0.44, 0.20)

        // 0. Fast-path center black-room info modal (can pop up anytime during login/lobby/in-match over dimmed HUD)
        if (dismissBlackRoomInfoModalIfAny(frame)) {
            unknownDetectTicks = 0
            return BotState.DETECT
        }

        // 1. Check bottom settlement/share bar first (with low-res 2x upscale)
        val botRes = ocrDetect(frame, botRoi, maxSideLen = 640, upscaleForLowRes = true)
        val strongSettleHit = findMatch(botRes, "返回大厅|退出观战")
        val softSettleHit = if (strongSettleHit == null && settlementNoProgressRounds < 2) {
            findMatch(botRes, if (hasActiveMatch) "继续|暂不需要|确定" else "继续|暂不需要")
        } else {
            null
        }
        if ((strongSettleHit != null || softSettleHit != null) && !isChatOrAssistantScreen(botRes)) {
            unknownDetectTicks = 0
            activityPopupClicks = 0
            log("[STATE] DETECT -> SETTLEMENT (${nowMs() - t0}ms)")
            return BotState.SETTLEMENT
        }
        if (findMatch(botRes, SHARE_KEYWORDS) != null) {
            unknownDetectTicks = 0
            activityPopupClicks = 0
            dismissShareRankingOverlay(frame)
            sleepCancelable(500L)
            return BotState.SETTLEMENT
        }

        // 2. Check top-left anchors (with low-res 2x upscale)
        val tlRes = ocrDetect(frame, tlRoi, maxSideLen = 640, upscaleForLowRes = true)
        if (findMatch(tlRes, "匹配中") != null) {
            clearDetectStuckState()
            settlementNoProgressRounds = 0
            log("[STATE] DETECT -> MATCHING (${nowMs() - t0}ms)")
            return BotState.MATCHING
        }
        if (isLobbyScreen(tlRes, frame)) {
            clearDetectStuckState()
            settlementNoProgressRounds = 0
            log("[STATE] DETECT -> LOBBY (${nowMs() - t0}ms)")
            tip("已识别大厅")
            if (!startupGraceDone) {
                startupGraceDone = true
                sleepCancelable(INIT_STARTUP_GRACE_MS)
            }
            return BotState.LOBBY
        }

        // 3. Check water buttons
        val wRes = detectWaterButtons(frame, actRoi)
        if (wRes.diveHit != null || wRes.floatHit != null) {
            clearDetectStuckState()
            settlementNoProgressRounds = 0
            markProgress()
            if (isBlackRoomMode()) {
                log("[STATE] DETECT -> SURVIVING (black-room water recovery, ${nowMs() - t0}ms)")
                return BotState.SURVIVING
            }
            log("[STATE] DETECT -> DIVING (${nowMs() - t0}ms)")
            return BotState.DIVING
        }

        // 4. Plane / Flying / Spawn anchors (restricted to real top-left HUD so embedded video popups cannot trigger)
        if (findTopLeftHudMatch(tlRes, "舱内") != null) {
            clearDetectStuckState()
            settlementNoProgressRounds = 0
            groundStreak = 0
            markProgress()
            log("[STATE] DETECT -> ON_PLANE (${nowMs() - t0}ms)")
            return BotState.ON_PLANE
        }
        val inMatchHudPattern = if (isBlackRoomMode()) "剩余|小黑屋" else "剩余"
        if (findTopLeftHudMatch(tlRes, inMatchHudPattern) != null) {
            clearDetectStuckState()
            settlementNoProgressRounds = 0
            val midCabinRes = ocrDetect(frame, frame.normRect(0.15, 0.30, 0.40, 0.25), maxSideLen = 640, upscaleForLowRes = true)
            val followBtn = findCancelFollowButton(frame)
            if (findMatch(midCabinRes, "舱内") != null || findLeaveButton(frame, false) != null || followBtn != null) {
                groundStreak = 0
                markProgress()
                if (followBtn != null) {
                    clickMatch(followBtn, maxOffset = 6, clickTime = 70)
                    log("[STATE] DETECT cancelled teammate follow -> ON_PLANE")
                    sleepCancelable(250L)
                } else {
                    log("[STATE] DETECT -> ON_PLANE (${nowMs() - t0}ms)")
                }
                return BotState.ON_PLANE
            }
            if (hasPositiveAirborneHud(frame)) {
                groundStreak = 0
                markProgress()
                log("[STATE] DETECT -> FLYING (${nowMs() - t0}ms)")
                return BotState.FLYING
            }
            if (isBlackRoomMode()) {
                groundStreak = 0
                markProgress()
                log("[STATE] DETECT -> SURVIVING (black-room ground active, ${nowMs() - t0}ms)")
                return BotState.SURVIVING
            }
            groundStreak++
            log("[STATE] DETECT: on ground streak=$groundStreak (剩余 without 舱内/离开/airborne)")
            if (groundStreak >= 3) {
                quitMatchToLobby()
                return BotState.DETECT
            }
            tip("疑似落陆地，复核后退出重开")
            sleepCancelable(1500L)
            return BotState.DETECT
        }
        groundStreak = 0
        if (findTopLeftHudMatch(tlRes, "人数") != null) {
            clearDetectStuckState()
            settlementNoProgressRounds = 0
            markProgress()
            log("[STATE] DETECT -> SPAWN_ISLAND (${nowMs() - t0}ms)")
            return BotState.SPAWN_ISLAND
        }

        // 5. Figure-1 fix: fast center-top banner check BEFORE heavy multi-ROI popup dismissal
        val bannerRes = ocrDetect(frame, bannerRoi, maxSideLen = 640, upscaleForLowRes = true)
        if (bannerRes.any { SPAWN_BANNER_RE.containsMatchIn(it.label) }) {
            clearDetectStuckState()
            settlementNoProgressRounds = 0
            markProgress()
            log("[STATE] DETECT -> SPAWN_ISLAND (banner, ${nowMs() - t0}ms)")
            return BotState.SPAWN_ISLAND
        }

        // 6. Startup overlays / popups / chat assistant / stray pages
        if (detectStuckSinceMs == 0L) detectStuckSinceMs = nowMs()
        val overlayAction = dismissStartupOverlayIfAny(frame, tlRes, bannerRes)
        if (overlayAction == BotState.SETTLEMENT) {
            unknownDetectTicks = 0
            sleepCancelable(400L)
            return BotState.SETTLEMENT
        }
        if (overlayAction == BotState.DETECT) {
            unknownDetectTicks = 0
            sleepCancelable(1200L)
            return BotState.DETECT
        }

        // 7. Unknown fallback progressive escape every 6 ticks
        unknownDetectTicks++
        if (unknownDetectTicks >= 6) {
            unknownDetectTicks = 0
            runProgressiveEscapeStep(frame, "unknown_screen")
            sleepCancelable(700L)
            return BotState.DETECT
        }

        tip("等待识别界面...")
        sleepCancelable(DETECT_POLL_MS)
        return BotState.DETECT
    }

    private fun handleLobby(): BotState {
        groundStreak = 0
        if (isBlackRoomMode()) {
            finalizeBlackRoomAliveClock()
        }
        if (currentSettings()?.autoLobbySetupEnabled == true && (!fpsSetupDone || !mapSetupDone)) {
            runLobbyStartupSetup()
            sleepCancelable(300L)
        }

        activePlan = null
        pendingWaterButtons = null
        scoreRecordedForMatch = false
        levelRecordedForMatch = false
        tip(if (isBlackRoomMode()) "准备开始小黑屋匹配" else "准备开始游戏")

        val frame = capture() ?: run {
            sleepCancelable(400L)
            return BotState.DETECT
        }
        if (dismissBlackRoomInfoModalIfAny(frame)) {
            return BotState.DETECT
        }
        val tlRes = ocrDetect(frame, frame.normRect(0.0, 0.0, 0.34, 0.36), maxSideLen = 640, upscaleForLowRes = true)
        if (findMatch(tlRes, "匹配中") != null) {
            hasActiveMatch = true
            return BotState.MATCHING
        }
        if (!isLobbyScreen(tlRes, frame)) {
            log("[LOBBY] lobby obscured or dimmed before clicking start -> DETECT")
            return BotState.DETECT
        }
        val startBtn = findMatch(tlRes, "开始游戏")
        if (startBtn != null) {
            clickMatch(startBtn, maxOffset = 8, clickTime = 70)
            sleepCancelable(750L)
            return BotState.MATCHING
        }
        return BotState.DETECT
    }

    private fun handleMatching(): BotState {
        tip("等待匹配")
        var matchStartAt = nowMs()
        val enterAt = matchStartAt
        var startClicks = 0
        var missedFrames = 0
        val tlRoi = normRect(0.0, 0.0, 0.34, 0.36)
        val prevTlSig = ByteArray(128)
        val curTlSig = ByteArray(128)
        var hasSig = false
        var cachedTlRes: List<OcrBox> = emptyList()
        var diffSkips = 0
        var inMatchingQueue = false

        while (!shouldStop()) {
            if (nowMs() - enterAt > 180_000L) {
                log("[MATCH] total timeout 180s -> DETECT")
                return BotState.DETECT
            }
            val frame = capture() ?: run {
                sleepCancelable(400L)
                continue
            }
            if (dismissBlackRoomInfoModalIfAny(frame)) {
                hasSig = false
                continue
            }
            frame.sampleRoiLuma(tlRoi, out = curTlSig)
            val tlRes = if (inMatchingQueue && hasSig && diffSkips < 3 &&
                FrameBuffer.meanAbsDiff(prevTlSig, curTlSig) < ROI_DIFF_THRESH
            ) {
                diffSkips++
                cachedTlRes
            } else {
                ocrDetect(frame, tlRoi, maxSideLen = 640, upscaleForLowRes = true).also {
                    cachedTlRes = it
                    System.arraycopy(curTlSig, 0, prevTlSig, 0, curTlSig.size)
                    hasSig = true
                    diffSkips = 0
                }
            }
            if (findTopLeftHudMatch(tlRes, "剩余|舱内|小黑屋") != null) return BotState.ON_PLANE
            if (findTopLeftHudMatch(tlRes, "人数") != null) return BotState.SPAWN_ISLAND

            val startBtn = findMatch(tlRes, "开始游戏")
            val matchingBtn = findMatch(tlRes, "匹配中")
            if (startBtn != null && matchingBtn == null) {
                if (!isLobbyScreen(tlRes, frame) || startClicks >= 3) {
                    log("[MATCH] dimmed lobby or startClicks=$startClicks without matching -> DETECT")
                    return BotState.DETECT
                }
                startClicks++
                tip("重触开始游戏 ($startClicks/3)")
                clickMatch(startBtn, maxOffset = 8, clickTime = 70)
                matchStartAt = nowMs()
                missedFrames = 0
                hasSig = false
                inMatchingQueue = false
                sleepCancelable(1200L)
            } else if (matchingBtn != null) {
                startClicks = 0
                missedFrames = 0
                hasActiveMatch = true
                if (!inMatchingQueue) {
                    markProgress()
                }
                inMatchingQueue = true
                if (nowMs() - matchStartAt > REMATCH_TIMEOUT_MS) {
                    tip("匹配超时重排")
                    clickMatch(matchingBtn, maxOffset = 6, clickTime = 70)
                    sleepCancelable(500L)
                    capture()?.let { f2 ->
                        val r2 = ocrDetect(f2, tlRoi, maxSideLen = 640, upscaleForLowRes = true)
                        findMatch(r2, "开始游戏")?.let { clickMatch(it, maxOffset = 8, clickTime = 70) }
                    }
                    matchStartAt = nowMs()
                    hasSig = false
                    inMatchingQueue = false
                    sleepCancelable(400L)
                }
            } else {
                inMatchingQueue = false
                missedFrames++
                if (missedFrames >= 8) return BotState.DETECT
            }
            sleepCancelable(MATCH_POLL_MS)
        }
        return BotState.DETECT
    }

    private fun handleSpawnIsland(): BotState {
        tip("出生岛等待登机")
        hasActiveMatch = true
        markProgress()
        scoreRecordedForMatch = false
        levelRecordedForMatch = false
        val enterAt = nowMs()
        val tlRoi = normRect(0.0, 0.0, 0.34, 0.30)
        val botRoi = normRect(0.35, 0.85, 0.65, 0.15)
        val prevTlSig = ByteArray(128)
        val curTlSig = ByteArray(128)
        var hasSig = false
        var cachedTlRes: List<OcrBox> = emptyList()
        var diffSkips = 0
        var lastTlHadPeople = false

        if (ensureCalib().joystick == null) {
            calibrateJoystickOnSpawn()
        }

        var emoteAttempts = 0
        var lastEmoteTryAt = 0L
        var emoteDone = isBlackRoomMode() || currentSettings()?.spawnEmoteEnabled != true
        var lastMicroMoveAt = nowMs()

        while (!shouldStop()) {
            if (nowMs() - enterAt > 120_000L) {
                log("[WARN] spawn island timeout -> DETECT")
                return BotState.DETECT
            }
            val frame = capture() ?: run {
                sleepCancelable(500L)
                continue
            }
            if (dismissBlackRoomInfoModalIfAny(frame)) {
                hasSig = false
                continue
            }
            frame.sampleRoiLuma(tlRoi, out = curTlSig)
            val tlRes = if (emoteDone && lastTlHadPeople && hasSig && diffSkips < 2 &&
                FrameBuffer.meanAbsDiff(prevTlSig, curTlSig) < ROI_DIFF_THRESH
            ) {
                diffSkips++
                cachedTlRes
            } else {
                ocrDetect(frame, tlRoi, maxSideLen = 640, upscaleForLowRes = true).also {
                    cachedTlRes = it
                    System.arraycopy(curTlSig, 0, prevTlSig, 0, curTlSig.size)
                    hasSig = true
                    diffSkips = 0
                }
            }
            if (findMatch(tlRes, "剩余|舱内") != null) return BotState.ON_PLANE
            if (isLobbyScreen(tlRes, frame)) return BotState.LOBBY

            val hasPeople = findMatch(tlRes, "人数") != null
            lastTlHadPeople = hasPeople
            if (!hasPeople) {
                val botRes = ocrDetect(frame, botRoi, maxSideLen = 640, upscaleForLowRes = true)
                if (findMatch(botRes, "继续|返回大厅|退出观战") != null) return BotState.SETTLEMENT
            }

            val sinceEnter = nowMs() - enterAt
            if (!emoteDone &&
                currentSettings()?.spawnEmoteEnabled == true &&
                emoteAttempts < SPAWN_EMOTE_MAX_ATTEMPTS &&
                sinceEnter >= SPAWN_EMOTE_INIT_DELAY_MS &&
                sinceEnter < 40_000L &&
                (lastEmoteTryAt == 0L || nowMs() - lastEmoteTryAt >= SPAWN_EMOTE_RETRY_INTERVAL_MS)
            ) {
                emoteAttempts++
                lastEmoteTryAt = nowMs()
                when (triggerSpawnEmoteDance()) {
                    "ON_PLANE" -> return BotState.ON_PLANE
                    "DANCING", "DISABLED" -> emoteDone = true
                }
                hasSig = false
                lastTlHadPeople = false
                diffSkips = 0
            }

            if (isBlackRoomMode() && nowMs() - lastMicroMoveAt >= 9_000L) {
                lastMicroMoveAt = nowMs()
                pushJoystickForDuration(1200, randRange(-40.0, 40.0), preferSprint = false)
            }

            sleepCancelable(SPAWN_POLL_MS)
        }
        return BotState.DETECT
    }

    private fun handleOnPlane(): BotState {
        if (isBlackRoomMode()) {
            return handleOnPlaneBlackRoom()
        }
        tip("上飞机，开图规划航线")
        activePlan = null
        pendingWaterButtons = null
        scoreRecordedForMatch = false
        levelRecordedForMatch = false
        hasActiveMatch = true
        markProgress()

        // 1. Pre-map compass heading sampling
        val cpSamples = ArrayList<Double>(4)
        var cpStable = false
        var planeCompassDeg: Double? = null
        var hadLeaveBeforeMap = false

        capture()?.let { pre0 ->
            hadLeaveBeforeMap = findLeaveButton(pre0, false) != null
            if (hadLeaveBeforeMap) {
                readCompassHeading(pre0)?.let { cpSamples.add(it) }
            }
        }
        if (hadLeaveBeforeMap && cpSamples.isNotEmpty()) {
            // LEAVE is already active; avoid wasting 1-2s on extra compass samples.
            planeCompassDeg = cpSamples.last()
            cpStable = true
        } else {
            if (!hadLeaveBeforeMap) {
                sleepCancelable(500L)
            }
            for (cpIdx in 0 until 3) {
                if (shouldStop()) return BotState.DETECT
                if (cpSamples.size >= 2) {
                    val lastA = cpSamples[cpSamples.size - 2]
                    val lastB = cpSamples[cpSamples.size - 1]
                    if (abs(wrap180(lastB - lastA)) <= 15.0) {
                        planeCompassDeg = lastB
                        cpStable = true
                        break
                    }
                }
                if (cpIdx > 0) sleepCancelable(if (cpSamples.size >= 2) 320L else 280L)
                capture()?.let { pre ->
                    readCompassHeading(pre)?.let { cpSamples.add(it) }
                }
            }
            if (!cpStable && cpSamples.size >= 2) {
                val sLast = cpSamples.last()
                cpStable = cpSamples.dropLast(1).any { abs(wrap180(sLast - it)) <= 15.0 }
            }
            if (planeCompassDeg == null && cpSamples.isNotEmpty()) {
                planeCompassDeg = cpSamples.last()
            }
        }
        log("[PLANE] pre-map compass=${planeCompassDeg?.let { "${fmt(it, 1)}deg" } ?: "null"} stable=$cpStable samples=${cpSamples.joinToString(",") { fmt(it, 0) }} hadLeave=$hadLeaveBeforeMap")

        // 2. Open full map, run native segmentation + flight line + jump planner, close immediately
        val mapMeta = openFullMapAndVerify()
        var plan: JumpPlan? = null
        var mapClosed = false
        var mapCapturedAt = 0L

        if (mapMeta != null && mapMeta.isFullMap) {
            try {
                var deepWater: ByteArray? = null
                var fl1: FlightLineInfo? = null
                var mapProfile: MapProfile = FlightPlanner.MAP_PROFILES["ERANGEL"]!!

                val mapFrame = capture()
                if (mapFrame != null) {
                    mapCapturedAt = nowMs()
                    val tPlan = mapCapturedAt
                    mapProfile = detectMapProfile(mapFrame, mapMeta.roi)
                    val mapRgb320 = mapFrame.extractAreaDownscaledRgb(mapMeta.roi, MAP_WORK_SIZE, MAP_WORK_SIZE)
                    val dw = FlightPlanner.segmentDeepWater(mapRgb320, MAP_WORK_SIZE, 5) { log(it) }
                    deepWater = dw
                    val dwCount = dw.count { it != 0.toByte() }
                    val dwRatio = dwCount.toDouble() / (MAP_WORK_SIZE * MAP_WORK_SIZE)
                    if (dwRatio > 0.65) {
                        log("[WARN] abnormally high deepWater=${fmt(dwRatio * 100.0, 1)}%")
                    }
                    fl1 = FlightPlanner.detectFlightLineAndPlane(mapRgb320, MAP_WORK_SIZE, planeCompassDeg)

                    val needUnbiased = if (planeCompassDeg != null) {
                        if (fl1 == null) {
                            true
                        } else {
                            val rawAxisDiff = abs(wrap180(fl1.headingDeg - planeCompassDeg))
                            min(rawAxisDiff, 180.0 - rawAxisDiff) > 25.0
                        }
                    } else {
                        false
                    }
                    if (needUnbiased) {
                        val flUnbiased = FlightPlanner.detectFlightLineAndPlane(mapRgb320, MAP_WORK_SIZE, null)
                        if (flUnbiased != null && flUnbiased.redPx >= 35 && (fl1 == null || flUnbiased.redPx >= fl1.redPx)) {
                            log("[MAP] using unbiased flight line hdg=${fmt(flUnbiased.headingDeg, 1)} redPx=${flUnbiased.redPx} over biased prior")
                            fl1 = flUnbiased
                        }
                    }
                    log("[MAP] native analyze finished in ${nowMs() - tPlan}ms")
                }

                if (deepWater != null && fl1 != null && planeCompassDeg != null) {
                    var hdgDiff = abs(wrap180(fl1.headingDeg - planeCompassDeg))
                    if (hdgDiff > 90.0) {
                        val oldHdg = fl1.headingDeg
                        fl1.flipDirection()
                        log("[MAP] aligned flight direction by pre-map compass (${fmt(planeCompassDeg, 1)}): ${fmt(oldHdg, 1)} -> ${fmt(fl1.headingDeg, 1)}")
                        hdgDiff = abs(wrap180(fl1.headingDeg - planeCompassDeg))
                    }
                    if (hdgDiff > 25.0) {
                        log("[WARN] flight line (${fmt(fl1.headingDeg, 1)}) disagrees with pre-map compass (${fmt(planeCompassDeg, 1)}), checking post-map compass")
                        closeFullMapIfOpen(mapMeta.closePt)
                        mapClosed = true
                        sleepCancelable(450L)

                        var postCompassDeg: Double? = null
                        for (pcTry in 0..1) {
                            if (postCompassDeg != null || shouldStop()) break
                            capture()?.let { postFrame ->
                                postCompassDeg = readCompassHeading(postFrame)
                            }
                            if (postCompassDeg == null && pcTry == 0) sleepCancelable(250L)
                        }
                        if (postCompassDeg != null) {
                            var postDiff = abs(wrap180(fl1.headingDeg - postCompassDeg!!))
                            if (postDiff > 90.0) {
                                val oldPostHdg = fl1.headingDeg
                                fl1.flipDirection()
                                log("[MAP] aligned flight direction by post-map compass (${fmt(postCompassDeg!!, 1)}): ${fmt(oldPostHdg, 1)} -> ${fmt(fl1.headingDeg, 1)}")
                                postDiff = abs(wrap180(fl1.headingDeg - postCompassDeg!!))
                            }
                            if (postDiff <= 25.0) {
                                log("[MAP] recovered flight direction via post-map compass (${fmt(postCompassDeg!!, 1)}) hdg=${fmt(fl1.headingDeg, 1)} diff=${fmt(postDiff, 1)}")
                            } else {
                                log("[WARN] flight line (${fmt(fl1.headingDeg, 1)}) still disagrees with post-map compass (${fmt(postCompassDeg!!, 1)}), discarding plan")
                                fl1 = null
                            }
                        } else {
                            log("[WARN] post-map compass unreadable, discarding conflicting flight plan")
                            fl1 = null
                        }
                    }
                }

                if (deepWater != null && fl1 != null) {
                    val rawSNow = fl1.sNow
                    fl1.sNow = FlightPlanner.estimateEarliestLeaveS(fl1.L, rawSNow, hadLeaveBeforeMap)
                    if (!hadLeaveBeforeMap) {
                        fl1.planePt = null
                    }
                    val p = FlightPlanner.planMinTimeWaterJump(deepWater, MAP_WORK_SIZE, fl1, mapProfile)
                    plan = p
                    activePlan = p
                    log(
                        "[MAP] plan mode=${p.mode} planeHdg=${fmt(fl1.headingDeg, 1)} L=${fmt(fl1.L, 1)} " +
                            "pStart=(${fmt(fl1.pStart.first, 0)},${fmt(fl1.pStart.second, 0)})->pEnd=(${fmt(fl1.pEnd.first, 0)},${fmt(fl1.pEnd.second, 0)}) " +
                            "rawSNow=${fmt(rawSNow, 1)} sNow=${fmt(p.sNow, 1)} sStar=${fmt(p.sStar, 1)} dist=${fmt(p.distPx, 1)}px effDist=${fmt(p.effDistPx, 1)}px " +
                            "clearDist=${fmt(p.clearDistPx, 1)}px openSeaSpan=${fmt(p.openSeaSpan, 1)}px " +
                            "tWait=${fmt(p.tWait, 1)}s tAir=${fmt(p.tAir, 1)}s tTotal=${fmt(p.tTotal, 1)}s diveAfter=${fmt(p.diveAfterSec, 1)}s " +
                            "targetHdg=${fmt(p.targetHeadingDeg, 1)} rel=${fmt(p.relTurnDeg, 1)}"
                    )
                }
            } catch (t: Throwable) {
                log("[WARN] map planning failed: ${t.message}")
            } finally {
                if (!mapClosed) {
                    closeFullMapIfOpen(mapMeta.closePt)
                }
            }
        } else {
            log("[WARN] full map failed to open, fallback to immediate jump")
        }

        // 3. Wait for LEAVE button on clean HUD
        tip(if (plan != null) "等待离开 -> ${plan.targetHeadingDeg.roundToInt()}°" else "等待离开")
        var hardCap = nowMs() + 75_000L
        var firstLeaveAt = 0L
        val elapsedSinceMapMs = if (hadLeaveBeforeMap && mapCapturedAt > 0L) max(0L, nowMs() - mapCapturedAt) else 0L
        val waitAfterLeaveMs = computeWaitAfterLeaveMs(plan, hadLeaveBeforeMap, elapsedSinceMapMs)
        var airborneStreak = 0
        var pollIdx = 0
        var lastWaitTipAt = 0L

        while (!shouldStop() && nowMs() < hardCap) {
            val jFrame = capture() ?: run {
                sleepCancelable(200L)
                continue
            }
            val leaveHit = findLeaveButton(jFrame, false)
            if (leaveHit != null) {
                airborneStreak = 0
                if (firstLeaveAt == 0L) {
                    firstLeaveAt = nowMs()
                    lastWaitTipAt = firstLeaveAt
                    hardCap = max(hardCap, firstLeaveAt + waitAfterLeaveMs + 12_000L)
                    if (waitAfterLeaveMs > 0L) {
                        log("[PLANE] LEAVE appeared, waiting ${fmt(waitAfterLeaveMs / 1000.0, 1)}s for sStar=${fmt(plan!!.sStar, 1)} (sNow=${fmt(plan.sNow, 1)})")
                        tip("等机 ${fmt(waitAfterLeaveMs / 1000.0, 1)}s 后跳伞")
                    }
                } else if (waitAfterLeaveMs > 0L && nowMs() - lastWaitTipAt >= 2000L) {
                    val remainMs = max(0L, waitAfterLeaveMs - (nowMs() - firstLeaveAt))
                    if (remainMs > 0L) {
                        lastWaitTipAt = nowMs()
                        tip("等机 ${fmt(remainMs / 1000.0, 1)}s 后跳伞")
                    }
                }
                if (nowMs() - firstLeaveAt >= waitAfterLeaveMs) {
                    clickMatch(leaveHit, maxOffset = 8, clickTime = 70)
                    sleepCancelable(200L)
                    var retried = false
                    capture()?.let { confirmFrame ->
                        findLeaveButton(confirmFrame, false)?.let { again ->
                            retried = true
                            clickMatch(again, maxOffset = 6, clickTime = 75)
                        }
                    }
                    log("[PLANE] clicked LEAVE afterLeave=${fmt((nowMs() - firstLeaveAt) / 1000.0, 1)}s retried=$retried")
                    break
                }
            } else if (firstLeaveAt == 0L && (pollIdx % 4) == 2) {
                // If auto-match somehow paired teammates, cancel follow so LEAVE appears immediately
                val followHit = findCancelFollowButton(jFrame)
                if (followHit != null) {
                    tip("取消跟随队友")
                    clickMatch(followHit, maxOffset = 6, clickTime = 70)
                    log("[PLANE] cancelled teammate follow at (${followHit.cx},${followHit.cy})")
                    sleepCancelable(300L)
                }
            } else if ((pollIdx % 2) == 1) {
                if (hasPositiveAirborneHud(jFrame)) {
                    airborneStreak++
                    if (airborneStreak >= 2) {
                        log("[PLANE] positive airborne HUD confirmed (auto-eject), clearing start-based plan")
                        activePlan = null
                        break
                    }
                } else {
                    airborneStreak = 0
                }
            }
            pollIdx++
            sleepCancelable(220L)
        }
        return BotState.FLYING
    }

    private fun handleFlying(): BotState {
        if (isBlackRoomMode()) {
            return handleFlyingBlackRoom()
        }
        tip("离机等待动画 1.0s")
        scoreRecordedForMatch = false
        levelRecordedForMatch = false
        pendingWaterButtons = null
        sleepCancelable(EXIT_PLANE_ANIM_WAIT_MS)

        val plan = activePlan
        var divedToSea = false
        var diveTriggerMs = -1L
        if (plan != null) {
            tip("闭环转向 ${plan.targetHeadingDeg.roundToInt()}°")
            val tol = if (plan.mode == "A_VERTICAL_DIVE") 14.0 else 8.0
            turnToHeading(
                targetDeg = plan.targetHeadingDeg,
                tol = tol,
                maxSteps = 4,
                fallbackPlaneHeading = plan.planeHeadingDeg
            )
            when (plan.mode) {
                "A_VERTICAL_DIVE" -> {
                    tip("深海上空垂直俯冲速降")
                    lookDown()
                    divedToSea = true
                }
                "B_GLIDE_THEN_DIVE" -> {
                    diveTriggerMs = (plan.diveAfterSec * 1000.0).roundToInt().toLong()
                    tip("抬头冲海 ${fmt(plan.diveAfterSec, 1)}s 后垂直速降")
                    lookUp()
                }
                else -> {
                    tip("全程抬头滑翔飞向深海")
                    lookUp()
                }
            }
        } else {
            tip("无航线计划，抬头前飞")
            lookUp()
        }

        startSprintThread()

        val flyStartAt = nowMs()
        var headingChecksDone = 0
        var nextHeadingCheckAt = 3_200L
        var botTick = 0
        var landCheckTick = 0
        var landedOnGroundStreak = 0
        val actRoi = normRect(0.65, 0.50, 0.35, 0.45)
        val botRoi = normRect(0.35, 0.85, 0.65, 0.15)
        val tlRoi = normRect(0.0, 0.0, 0.34, 0.25)

        try {
            while (!shouldStop()) {
                val flyElapsed = nowMs() - flyStartAt
                if (flyElapsed > 105_000L) {
                    log("[WARN] flying timeout 105s -> DETECT")
                    return BotState.DETECT
                }
                val frame = capture() ?: run {
                    sleepCancelable(400L)
                    continue
                }
                val wRes = detectWaterButtons(frame, actRoi)
                if (wRes.diveHit != null || wRes.floatHit != null) {
                    pendingWaterButtons = wRes
                    markProgress()
                    log("[FLY] water detected in ${fmt((nowMs() - flyStartAt) / 1000.0, 1)}s dive=${wRes.diveHit != null} float=${wRes.floatHit != null} -> DIVING")
                    return BotState.DIVING
                }
                if (flyElapsed >= 15_000L && (botTick++ % 2 == 0)) {
                    val botRes = ocrDetect(frame, botRoi, maxSideLen = 640, upscaleForLowRes = true)
                    if (findMatch(botRes, "继续|分享名次|退出观战|返回大厅") != null) {
                        log("[FLY] settlement detected -> SETTLEMENT")
                        return BotState.SETTLEMENT
                    }
                }

                // Early land-landing detection: only check AFTER parachute descent would have completed
                // (during open-chute glide 30-55s, 海拔/千米/开伞 disappear even while still airborne!)
                val landCheckAfterMs = landCheckThresholdMs(plan?.mode)
                if (flyElapsed >= landCheckAfterMs && (landCheckTick++ % 2 == 0)) {
                    val airborne = hasPositiveAirborneHud(frame)
                    if (airborne) {
                        landedOnGroundStreak = 0
                    } else {
                        val tlRes = ocrDetect(frame, tlRoi, maxSideLen = 640, upscaleForLowRes = true)
                        if (findTopLeftHudMatch(tlRes, "剩余") != null) {
                            landedOnGroundStreak++
                            log("[FLY] possible land landing streak=$landedOnGroundStreak at ${fmt(flyElapsed / 1000.0, 1)}s (thresh=${landCheckAfterMs / 1000L}s)")
                            if (landedOnGroundStreak >= 2) {
                                stopSprintThread()
                                quitMatchToLobby()
                                return BotState.DETECT
                            }
                        } else {
                            landedOnGroundStreak = 0
                        }
                    }
                }

                if (plan != null && !divedToSea && headingChecksDone < 2 && flyElapsed >= nextHeadingCheckAt) {
                    stopSprintThread()
                    sleepCancelable(150L)
                    val hNow = capture()?.let { readCompassHeading(it) }
                    headingChecksDone++
                    nextHeadingCheckAt = 8_000L
                    if (hNow != null) {
                        val hErr = wrap180(plan.targetHeadingDeg - hNow)
                        log("[FLY] mid-air check #$headingChecksDone cur=${fmt(hNow, 1)} target=${fmt(plan.targetHeadingDeg, 1)} err=${fmt(hErr, 1)}")
                        if (abs(hErr) > 18.0) {
                            tip("空中修正航向 ${plan.targetHeadingDeg.roundToInt()}°")
                            turnToHeading(plan.targetHeadingDeg, tol = 10.0, maxSteps = 3)
                            if (diveTriggerMs > 0L) {
                                // Compensate horizontal distance lost during mid-air re-turn
                                diveTriggerMs += 2_000L
                            }
                            if (plan.mode != "A_VERTICAL_DIVE" && (diveTriggerMs <= 0L || (nowMs() - flyStartAt) < diveTriggerMs - 1_000L)) {
                                lookUp()
                            }
                        }
                    } else {
                        log("[FLY] mid-air check #$headingChecksDone compass unreadable")
                    }
                    // Seamlessly transition to vertical dive right after mid-air check if dive window arrived
                    val afterCheckElapsed = nowMs() - flyStartAt
                    if (!divedToSea && diveTriggerMs > 0L && afterCheckElapsed >= diveTriggerMs - 1_000L) {
                        tip("已进深海上空，低头垂直速降")
                        lookDown()
                        divedToSea = true
                        log("[FLY] B_GLIDE_THEN_DIVE switched to vertical dive at ${fmt(afterCheckElapsed / 1000.0, 1)}s (planned=${fmt(diveTriggerMs / 1000.0, 1)}s)")
                    }
                    startSprintThread()
                }

                if (plan != null && !divedToSea && diveTriggerMs > 0L && (nowMs() - flyStartAt) >= diveTriggerMs) {
                    stopSprintThread()
                    sleepCancelable(120L)
                    tip("已进深海上空，低头垂直速降")
                    lookDown()
                    divedToSea = true
                    log("[FLY] B_GLIDE_THEN_DIVE switched to vertical dive at ${fmt((nowMs() - flyStartAt) / 1000.0, 1)}s (planned=${fmt(diveTriggerMs / 1000.0, 1)}s)")
                    startSprintThread()
                }

                if (flyElapsed > 105_000L) {
                    log("[WARN] flying timeout 105s -> DETECT")
                    return BotState.DETECT
                }
                val basePollMs = if (flyElapsed >= 16_000L) FLY_FAST_POLL_MS else FLY_POLL_MS
                val pollMs = if (!divedToSea && diveTriggerMs > 0L) {
                    val remainToDive = diveTriggerMs - (nowMs() - flyStartAt)
                    if (remainToDive in 1L until basePollMs) max(200L, remainToDive) else basePollMs
                } else {
                    basePollMs
                }
                sleepCancelable(pollMs)
            }
        } finally {
            stopSprintThread()
        }
        return BotState.DETECT
    }

    private fun isSprintLocked(frame: FrameBuffer, blRoi: IntRect, pixelOnly: Boolean = false): Boolean {
        if (VisionPrimitives.detectYellowSprintDisk(frame, blRoi) != null) return true
        if (pixelOnly) return false
        val blRes = ocrDetect(frame, blRoi, maxSideLen = 640, upscaleForLowRes = true)
        return findMatch(blRes, "冲刺") != null
    }

    private fun unlockSprintJoystick(jc: JoystickCoords, pullRatio: Double) {
        val yEnd = min(screenH - 16, jc.joyY + (screenH * pullRatio).roundToInt())
        swipePath(200, floatArrayOf(jc.joyX.toFloat(), jc.joyY.toFloat(), jc.joyX.toFloat(), yEnd.toFloat()))
        sleepCancelable(160L)
    }

    private fun unlockSprintAndVerify(jc: JoystickCoords, blRoi: IntRect, fastPixelFirst: Boolean = true): Boolean {
        stopSprintThread()
        sleepCancelable(160L)
        for (i in 0 until 3) {
            if (shouldStop()) return false
            unlockSprintJoystick(jc, if (i == 0) 0.13 else 0.16)
            if (i > 0) {
                clickPoint(jc.joyX, jc.joyY, maxOffset = 0, clickTime = 70)
                sleepCancelable(140L)
            }
            val uFrame = capture() ?: continue
            if (!isSprintLocked(uFrame, blRoi, pixelOnly = fastPixelFirst && i == 0)) {
                log("[DIVE] sprint lock cleared try=${i + 1}")
                return true
            }
            log("[DIVE] sprint lock still active try=${i + 1}")
        }
        return false
    }

    private fun pressDiveTarget(diveHit: OcrBox?, floatHit: OcrBox?): String {
        if (diveHit != null) {
            clickMatch(diveHit, maxOffset = 6, clickTime = DIVE_HOLD_MS)
            return "ocr"
        }
        val cachedDive = ensureCalib().diveBtn
        if (cachedDive != null) {
            clickNormalized(cachedDive.nx, cachedDive.ny, maxOffset = 6, clickTime = DIVE_HOLD_MS)
            return "calib"
        }
        if (floatHit != null) {
            val fy = clamp(floatHit.cy + screenH * 0.22, screenH * 0.60, screenH * 0.90)
            clickPoint(floatHit.cx.toDouble(), fy, maxOffset = 6, clickTime = DIVE_HOLD_MS)
            return "float_rel"
        }
        clickNormalized(0.835, 0.805, maxOffset = 6, clickTime = DIVE_HOLD_MS)
        return "default_norm"
    }

    private fun performSubmergeOnce() {
        val jc = getJoystickCoords()
        val actRoi = normRect(0.65, 0.50, 0.35, 0.45)
        val botRoi = normRect(0.35, 0.85, 0.65, 0.15)
        val blRoi = normRect(0.04, 0.35, 0.38, 0.58)
        var initialWater = pendingWaterButtons
        pendingWaterButtons = null

        for (attempt in 0 until 3) {
            if (shouldStop()) return
            unlockSprintAndVerify(jc, blRoi, fastPixelFirst = attempt == 0)

            var diveHit: OcrBox? = null
            var floatHit: OcrBox? = null
            if (attempt == 0 && initialWater != null) {
                diveHit = initialWater.diveHit
                floatHit = initialWater.floatHit
                initialWater = null
            } else {
                capture()?.let { frame ->
                    val wRes = detectWaterButtons(frame, actRoi)
                    diveHit = wRes.diveHit
                    floatHit = wRes.floatHit
                }
            }

            tip(if (attempt == 0) "下潜沉入水下" else "补按下潜确认入水(${attempt + 1})")
            val mode = pressDiveTarget(diveHit, floatHit)
            log("[DIVE] hold dive via $mode attempt=${attempt + 1} dive=${diveHit != null} float=${floatHit != null}")
            sleepCancelable(200L)

            val vFrame = capture() ?: return
            val vBot = ocrDetect(vFrame, botRoi, maxSideLen = 480, upscaleForLowRes = true)
            if (findMatch(vBot, "继续|返回大厅|退出观战|确定") != null) return

            val sprintStillOn = isSprintLocked(vFrame, blRoi, pixelOnly = false)
            val vWater = detectWaterButtons(vFrame, actRoi)
            val hasFloat = vWater.floatHit != null
            val hasDive = vWater.diveHit != null
            if (!sprintStillOn && (hasFloat || !hasDive)) {
                log("[DIVE] submerge verified attempt=${attempt + 1} hasFloat=$hasFloat hasDive=$hasDive sprint=false")
                return
            }
            log("[DIVE] attempt ${attempt + 1} incomplete hasFloat=$hasFloat hasDive=$hasDive sprint=$sprintStillOn, retrying")
        }
    }

    private fun handleDiving(): BotState {
        markProgress()
        performSubmergeOnce()
        tip("水下静止等待成盒")
        val diveStartAt = nowMs()
        var recheckStage = 0
        val recheckTimes = longArrayOf(50_000L, 75_000L)
        val jc = getJoystickCoords()
        val botRoi = normRect(0.35, 0.85, 0.65, 0.15)
        val actRoi = normRect(0.65, 0.50, 0.35, 0.45)
        val blRoi = normRect(0.04, 0.35, 0.38, 0.58)
        val prevBotSig = ByteArray(128)
        val curBotSig = ByteArray(128)
        var hasSig = false
        var diffSkips = 0

        while (!shouldStop()) {
            val elapsed = nowMs() - diveStartAt
            if (elapsed > 110_000L) {
                log("[WARN] diving timeout 110s -> DETECT")
                return BotState.DETECT
            }
            val frame = capture() ?: run {
                sleepCancelable(600L)
                continue
            }
            val maxSkips = when {
                elapsed < 25_000L -> 2
                elapsed < 45_000L -> 1
                else -> 0
            }
            frame.sampleRoiLuma(botRoi, out = curBotSig)
            if (!(hasSig && diffSkips < maxSkips && FrameBuffer.meanAbsDiff(prevBotSig, curBotSig) < 2.5)) {
                val botRes = ocrDetect(frame, botRoi, maxSideLen = 640, upscaleForLowRes = true)
                System.arraycopy(curBotSig, 0, prevBotSig, 0, curBotSig.size)
                hasSig = true
                diffSkips = 0
                if (findMatch(botRes, "继续|分享名次|退出观战|返回大厅|确定") != null) {
                    log("[DIVE] box reached in ${fmt(elapsed / 1000.0, 1)}s -> SETTLEMENT")
                    return BotState.SETTLEMENT
                }
            } else {
                diffSkips++
            }
            if (recheckStage < recheckTimes.size && elapsed > recheckTimes[recheckStage]) {
                val isFirstStage = recheckStage == 0
                val elapsedS = (recheckTimes[recheckStage] / 1000L).toInt()
                recheckStage++
                val sLocked = isSprintLocked(frame, blRoi, pixelOnly = false)
                val wRes = detectWaterButtons(frame, actRoi)
                // At 50s (just before normal ~54s drowning), only resubmerge if still on surface (diveHit/sprint).
                // Having floatHit alone means the character is already submerged and suffocating normally.
                val needResubmerge = if (isFirstStage) {
                    sLocked || wRes.diveHit != null
                } else {
                    sLocked || wRes.diveHit != null || wRes.floatHit != null
                }
                if (needResubmerge) {
                    log("[DIVE] recheck ${elapsedS}s triggered resubmerge sprint=$sLocked dive=${wRes.diveHit != null} float=${wRes.floatHit != null}")
                    unlockSprintAndVerify(jc, blRoi, fastPixelFirst = false)
                    val rm = pressDiveTarget(wRes.diveHit, wRes.floatHit)
                    log("[DIVE] resubmerge hold via $rm")
                    hasSig = false
                    diffSkips = 0
                }
            }
            if (elapsed > 110_000L) {
                log("[WARN] diving timeout 110s -> DETECT")
                return BotState.DETECT
            }
            val pollMs = when {
                elapsed < 25_000L -> DIVE_EARLY_POLL_MS
                elapsed < 45_000L -> DIVE_IDLE_POLL_MS
                else -> DIVE_LATE_POLL_MS
            }
            sleepCancelable(pollMs)
        }
        return BotState.DETECT
    }

    private fun pushJoystickForDuration(durMs: Int, angleDegFromUp: Double, preferSprint: Boolean) {
        val jc = getJoystickCoords()
        val jx = clampInt((jc.joyX + randRange(-6.0, 6.0)).roundToInt(), 12, max(12, screenW - 12))
        val jy = clampInt((jc.joyY + randRange(-6.0, 6.0)).roundToInt(), 12, max(12, screenH - 12))
        val rad = Math.toRadians(angleDegFromUp)
        val radius = if (preferSprint) (screenH * 0.32).roundToInt() else (screenH * 0.21).roundToInt()
        val maxTx = max(12, (screenW * 0.45).roundToInt())
        val minTy = (screenH * 0.16).roundToInt()
        val tx = clampInt((jx + kotlin.math.sin(rad) * radius).roundToInt(), 12, maxTx)
        val ty = clampInt((jy - kotlin.math.cos(rad) * radius).roundToInt(), minTy, max(minTy, screenH - 12))
        val tx2 = clampInt((tx + randRange(-14.0, 14.0)).roundToInt(), 12, maxTx)
        val ty2 = clampInt((ty + randRange(-10.0, 10.0)).roundToInt(), minTy, max(minTy, screenH - 12))
        val totalDur = clampInt(durMs, 800, 7500)
        swipePath(
            totalDur,
            floatArrayOf(
                jx.toFloat(), jy.toFloat(),
                tx.toFloat(), ty.toFloat(),
                tx2.toFloat(), ty2.toFloat(),
                tx.toFloat(), ty.toFloat(),
                tx2.toFloat(), ty2.toFloat()
            )
        )
    }

    private fun handleOnPlaneBlackRoom(): BotState {
        tip("上飞机，准备中段跳伞入陆")
        activePlan = null
        pendingWaterButtons = null
        hasActiveMatch = true
        startBlackRoomAliveClockIfNeeded()
        markProgress()

        val waitAfterLeaveMs = Random.nextLong(10_000L, 18_001L)
        var hardCap = nowMs() + 75_000L
        var firstLeaveAt = 0L
        var airborneStreak = 0
        var pollIdx = 0
        var lastTipAt = 0L

        while (!shouldStop() && nowMs() < hardCap) {
            val jFrame = capture() ?: run {
                sleepCancelable(250L)
                continue
            }
            if (dismissBlackRoomInfoModalIfAny(jFrame)) {
                continue
            }
            val leaveHit = findLeaveButton(jFrame, false)
            if (leaveHit != null) {
                airborneStreak = 0
                if (firstLeaveAt == 0L) {
                    firstLeaveAt = nowMs()
                    lastTipAt = firstLeaveAt
                    hardCap = max(hardCap, firstLeaveAt + waitAfterLeaveMs + 12_000L)
                    log("[BLACKROOM][PLANE] LEAVE appeared, waiting ${fmt(waitAfterLeaveMs / 1000.0, 1)}s for inland drop")
                    tip("等机 ${fmt(waitAfterLeaveMs / 1000.0, 1)}s 后跳陆地")
                } else if (nowMs() - lastTipAt >= 2000L) {
                    val rem = max(0L, waitAfterLeaveMs - (nowMs() - firstLeaveAt))
                    if (rem > 0L) {
                        lastTipAt = nowMs()
                        tip("等机 ${fmt(rem / 1000.0, 1)}s 后跳陆地")
                    }
                }
                if (nowMs() - firstLeaveAt >= waitAfterLeaveMs) {
                    clickMatch(leaveHit, maxOffset = 8, clickTime = 70)
                    sleepCancelable(240L)
                    capture()?.let { cFrame ->
                        findLeaveButton(cFrame, false)?.let { again ->
                            clickMatch(again, maxOffset = 6, clickTime = 75)
                        }
                    }
                    log("[BLACKROOM][PLANE] clicked LEAVE for inland drop")
                    break
                }
            } else if (firstLeaveAt == 0L && (pollIdx % 4) == 2) {
                findCancelFollowButton(jFrame)?.let { followHit ->
                    tip("取消跟随队友")
                    clickMatch(followHit, maxOffset = 6, clickTime = 70)
                    sleepCancelable(300L)
                }
            } else if ((pollIdx % 2) == 1) {
                if (hasPositiveAirborneHud(jFrame)) {
                    airborneStreak++
                    if (airborneStreak >= 2) break
                } else {
                    airborneStreak = 0
                }
            }
            pollIdx++
            sleepCancelable(250L)
        }
        return BotState.FLYING
    }

    private fun handleFlyingBlackRoom(): BotState {
        tip("跳伞平飞分散落点")
        startBlackRoomAliveClockIfNeeded()
        markProgress()
        sleepCancelable(EXIT_PLANE_ANIM_WAIT_MS)

        val sideSign = if (Random.nextBoolean()) 1.0 else -1.0
        swipeCameraHorizontal(sideSign * screenW * randRange(0.08, 0.18))
        sleepCancelable(160L)
        lookUp()

        val flyStartAt = nowMs()
        var landedStreak = 0
        val tlRoi = normRect(0.0, 0.0, 0.34, 0.25)
        val botRoi = normRect(0.35, 0.85, 0.65, 0.15)
        val actRoi = normRect(0.65, 0.50, 0.35, 0.45)

        while (!shouldStop()) {
            val elapsed = nowMs() - flyStartAt
            if (elapsed >= 65_000L) {
                log("[BLACKROOM][FLY] max flight duration reached -> SURVIVING")
                return BotState.SURVIVING
            }

            pushJoystickForDuration(2400, randRange(-10.0, 10.0), preferSprint = true)
            if (shouldStop()) break

            val frame = capture() ?: run {
                sleepCancelable(400L)
                continue
            }
            if (dismissBlackRoomInfoModalIfAny(frame)) {
                continue
            }
            val wRes = detectWaterButtons(frame, actRoi)
            if (wRes.diveHit != null || wRes.floatHit != null) {
                log("[BLACKROOM][FLY] landed in water -> SURVIVING swim-back")
                return BotState.SURVIVING
            }
            val botRes = ocrDetect(frame, botRoi, maxSideLen = 640, upscaleForLowRes = true)
            if (findMatch(botRes, "继续|分享名次|退出观战|返回大厅") != null) {
                return BotState.SETTLEMENT
            }
            if (elapsed >= 28_000L) {
                if (hasPositiveAirborneHud(frame)) {
                    landedStreak = 0
                } else {
                    val tlRes = ocrDetect(frame, tlRoi, maxSideLen = 640, upscaleForLowRes = true)
                    if (findTopLeftHudMatch(tlRes, "剩余|小黑屋") != null) {
                        landedStreak++
                        if (landedStreak >= 2) {
                            log("[BLACKROOM][FLY] landed safely in ${fmt(elapsed / 1000.0, 1)}s -> SURVIVING")
                            return BotState.SURVIVING
                        }
                    } else if (isLobbyScreen(tlRes, frame)) {
                        return BotState.LOBBY
                    }
                }
            }
            sleepCancelable(300L)
        }
        return BotState.DETECT
    }

    private fun handleSurviving(): BotState {
        hasActiveMatch = true
        startBlackRoomAliveClockIfNeeded()
        markProgress()
        tip("小黑屋局内活跃移动")

        val jc = getJoystickCoords()
        val tlRoi = normRect(0.0, 0.0, 0.34, 0.25)
        val botRoi = normRect(0.35, 0.85, 0.65, 0.15)
        val actRoi = normRect(0.65, 0.50, 0.35, 0.45)
        var missingHudStreak = 0
        var cycleIdx = 0
        var lastTurnSign = if (Random.nextBoolean()) 1.0 else -1.0

        while (!shouldStop()) {
            cycleIdx++
            val frame = capture() ?: run {
                sleepCancelable(500L)
                continue
            }
            if (dismissBlackRoomInfoModalIfAny(frame)) {
                markProgress()
                continue
            }

            val botRes = ocrDetect(frame, botRoi, maxSideLen = 640, upscaleForLowRes = true)
            if (findMatch(botRes, "返回大厅|退出观战|继续|分享名次") != null) {
                log("[BLACKROOM][SURVIVE] settlement detected")
                return BotState.SETTLEMENT
            }
            if (findMatch(botRes, SHARE_KEYWORDS) != null) {
                dismissShareRankingOverlay(frame)
                return BotState.SETTLEMENT
            }

            val tlRes = ocrDetect(frame, tlRoi, maxSideLen = 640, upscaleForLowRes = true)
            if (isLobbyScreen(tlRes, frame)) {
                finalizeBlackRoomAliveClock()
                return BotState.LOBBY
            }
            var inWater = false
            if (findTopLeftHudMatch(tlRes, "剩余|小黑屋") != null) {
                missingHudStreak = 0
                markProgress()
                callbacks.onBlackRoomStatsUpdated(getLiveBlackRoomAliveMs(), blackRoomMatchCount)
                val wRes = detectWaterButtons(frame, actRoi)
                inWater = wRes.diveHit != null || wRes.floatHit != null
            } else {
                missingHudStreak++
                if (missingHudStreak >= 3) {
                    log("[BLACKROOM][SURVIVE] in-match HUD absent x3 -> DETECT")
                    return BotState.DETECT
                }
            }

            if (inWater) {
                tip("检测到水域，调头游回岸边")
                log("[BLACKROOM][SURVIVE] water detected, turning around to swim back")
                swipeCameraHorizontal(lastTurnSign * screenW * 0.26)
                sleepCancelable(180L)
                lookUp()
                pushJoystickForDuration(4800, 0.0, preferSprint = true)
                sleepCancelable(300L)
                continue
            }

            tip("小黑屋活跃移动 (第${cycleIdx}轮)")
            if (cycleIdx % 2 == 0) {
                if (Random.nextDouble() < 0.30) {
                    lastTurnSign = -lastTurnSign
                    swipeCameraHorizontal(lastTurnSign * screenW * randRange(0.16, 0.28))
                } else {
                    swipeCameraHorizontal(lastTurnSign * screenW * randRange(0.05, 0.14))
                }
                sleepCancelable(Random.nextLong(140L, 281L))
            }

            val moveDur = Random.nextInt(3200, 6201)
            val moveAngle = randRange(-32.0, 32.0)
            val useSprint = (cycleIdx % 3) != 0
            pushJoystickForDuration(moveDur, moveAngle, preferSprint = useSprint)

            if (cycleIdx % 2 == 1) {
                sleepCancelable(Random.nextLong(120L, 261L))
                clickNormalized(0.935, 0.720, maxOffset = 8, clickTime = 65)
            } else if (cycleIdx % 6 == 0) {
                sleepCancelable(Random.nextLong(150L, 301L))
                clickNormalized(0.840, 0.910, maxOffset = 8, clickTime = 65)
                sleepCancelable(Random.nextLong(450L, 851L))
                clickNormalized(0.840, 0.910, maxOffset = 8, clickTime = 65)
                unlockSprintJoystick(jc, 0.14)
            }

            sleepCancelable(Random.nextLong(600L, 1801L))
        }
        return BotState.DETECT
    }

    private fun handleSettlement(): BotState {
        if (isBlackRoomMode()) {
            finalizeBlackRoomAliveClock()
        }
        tip("自动结算回大厅")
        val settleStartAt = nowMs()
        val botRoi = normRect(0.35, 0.85, 0.65, 0.15)
        val tlRoi = normRect(0.0, 0.0, 0.34, 0.36)
        val scoreRoi = normRect(0.0, 0.0, 1.0, 0.85)
        val scoreMaxSide = max(1280, screenW)
        val popupRoi = normRect(0.22, 0.28, 0.56, 0.52)
        var idleTicks = 0
        var sawRealSettlement = false

        while (!shouldStop()) {
            val settleElapsed = nowMs() - settleStartAt
            val settleLimit = if (sawRealSettlement) 90_000L else 35_000L
            if (settleElapsed > settleLimit) {
                if (!sawRealSettlement) {
                    settlementNoProgressRounds++
                    log("[WARN] settlement timeout (${settleLimit / 1000L}s) without progress rounds=$settlementNoProgressRounds -> DETECT")
                    if (settlementNoProgressRounds >= 2) {
                        settlementNoProgressRounds = 0
                        callbacks.onStuckRecoveryRequested("settlement loop without progress")
                        sleepCancelable(2500L)
                    }
                } else {
                    log("[WARN] settlement timeout -> DETECT")
                }
                return BotState.DETECT
            }
            val frame = capture() ?: run {
                sleepCancelable(300L)
                continue
            }
            if (dismissBlackRoomInfoModalIfAny(frame)) {
                continue
            }
            val botRes = ocrDetect(frame, botRoi, maxSideLen = 640, upscaleForLowRes = true)
            val btn = findMatch(botRes, "继续")
                ?: findMatch(botRes, "返回大厅")
                ?: findMatch(botRes, "确定")
                ?: findMatch(botRes, "退出观战")
                ?: findMatch(botRes, "暂不需要")

            if (btn != null) {
                idleTicks = 0
                if (Regex("返回大厅|退出观战").containsMatchIn(btn.label)) {
                    sawRealSettlement = true
                    markProgress()
                }
                if (!scoreRecordedForMatch || !levelRecordedForMatch) {
                    val infoRes = ocrDetect(frame, scoreRoi, maxSideLen = scoreMaxSide, upscaleForLowRes = false)
                    logSettleOcr(infoRes)
                    var updated = false

                    if (!levelRecordedForMatch) {
                        val lvl = extractRankLevel(infoRes)
                        if (lvl != null) {
                            currentLevel = lvl
                            levelRecordedForMatch = true
                            updated = true
                            log("[RANK] level=$currentLevel")
                        }
                    }

                    if (!scoreRecordedForMatch) {
                        var bestSc = extractMatchScore(infoRes)
                        val hasScoreAnchor = findMatch(infoRes, "总积分") != null
                        if (bestSc != null || hasScoreAnchor) {
                            var stable = false
                            for (attempt in 1..2) {
                                sleepCancelable(380L)
                                if (shouldStop()) break
                                val f2 = capture() ?: break
                                val infoRes2 = ocrDetect(f2, scoreRoi, maxSideLen = scoreMaxSide, upscaleForLowRes = false)
                                if (!levelRecordedForMatch) {
                                    val lvl2 = extractRankLevel(infoRes2)
                                    if (lvl2 != null) {
                                        currentLevel = lvl2
                                        levelRecordedForMatch = true
                                        updated = true
                                        log("[RANK] level=$currentLevel")
                                    }
                                }
                                val sc2 = extractMatchScore(infoRes2)
                                if (sc2 != null) {
                                    if (bestSc != null && sc2 == bestSc) {
                                        stable = true
                                        break
                                    }
                                    bestSc = sc2
                                }
                            }
                            if (bestSc != null) {
                                totalLostScore += bestSc
                                scoreRecordedForMatch = true
                                updated = true
                                log("[SCORE] match=$bestSc total=$totalLostScore stable=$stable")
                            }
                        }
                    }

                    if (updated) {
                        sawRealSettlement = true
                        markProgress()
                        callbacks.onScoreUpdated(totalLostScore, currentLevel)
                    }
                }
                tip("结算: ${btn.label}")
                clickMatch(btn, maxOffset = 8, clickTime = 70)
                // Give the settlement page transition time to settle so we don't re-OCR the old page
                sleepCancelable(480L)
            } else if (findMatch(botRes, SHARE_KEYWORDS) != null) {
                idleTicks = 0
                dismissShareRankingOverlay(frame)
                sleepCancelable(280L)
            } else {
                val tlRes = ocrDetect(frame, tlRoi, maxSideLen = 640, upscaleForLowRes = true)
                if (isLobbyScreen(tlRes, frame)) {
                    clearDetectStuckState()
                    settlementNoProgressRounds = 0
                    hasActiveMatch = false
                    tip("已回到大厅")
                    return BotState.LOBBY
                }
                idleTicks++
                if (idleTicks >= 2) {
                    idleTicks = 0
                    val popRes = ocrDetect(frame, popupRoi, maxSideLen = 640, upscaleForLowRes = true)
                    val popBtn = findMatch(popRes, "继续")
                        ?: findMatch(popRes, "返回大厅")
                        ?: findMatch(popRes, "暂不需要")
                        ?: findMatch(popRes, "确定")
                        ?: findMatch(popRes, "退出观战")
                    if (popBtn != null) {
                        tip("结算弹窗: ${popBtn.label}")
                        clickMatch(popBtn, maxOffset = 8, clickTime = 70)
                    } else {
                        val tlAcc = ocrDetect(frame, tlRoi, maxSideLen = 640, upscaleForLowRes = true)
                        if (isLobbyScreen(tlAcc, frame)) {
                            clearDetectStuckState()
                            settlementNoProgressRounds = 0
                            hasActiveMatch = false
                            tip("已回到大厅")
                            return BotState.LOBBY
                        }
                    }
                }
            }
            sleepCancelable(SETTLE_POLL_MS)
        }
        return BotState.DETECT
    }

    private fun fmt(v: Double, decimals: Int): String =
        String.format(Locale.US, "%.${decimals}f", v)

    companion object {
        private const val MAP_WORK_SIZE = 320
        private const val REMATCH_TIMEOUT_MS = 35_000L
        private const val DETECT_POLL_MS = 1000L
        private const val MATCH_POLL_MS = 1500L
        private const val SPAWN_POLL_MS = 1600L
        private const val FLY_POLL_MS = 1500L
        private const val FLY_FAST_POLL_MS = 700L
        private const val DIVE_HOLD_MS = 1850
        private const val DIVE_IDLE_POLL_MS = 2800L
        private const val DIVE_LATE_POLL_MS = 1200L
        private const val DIVE_EARLY_POLL_MS = 4500L
        private const val ROI_DIFF_THRESH = 2.2
        private const val SETTLE_POLL_MS = 320L
        private const val EXIT_PLANE_ANIM_WAIT_MS = 1000L
        private const val DETECT_STUCK_RECOVERY_MS = 120_000L
        private const val DETECT_STUCK_MIN_ROUNDS = 8

        private val CHAT_STRONG_RE = Regex(
            "吉事通|智能助手|AI助手|和平小助手|问问吉莉|随便聊聊|清空对话|开启新对话|新对话|快捷提问|" +
                "输入消息|输入聊天内容|输入.*问题|按住说话|语音转文字|智能客服|人工客服|猜你想问"
        )
        private val CHAT_SOFT_TOKENS = listOf(
            "吉莉", "光子鸡", "机器人", "发送", "聊天", "回复", "提问", "对话", "助手", "说点什么", "语音输入", "换一换"
        )

        private val BLACK_ROOM_INFO_RE = Regex(
            "小黑屋说明|已被移入小黑屋|因多次违规|匹配的玩家均为小黑屋|不计算积分和战绩|不触发晋级赛|可对队友造成伤害"
        )

        internal fun isBlackRoomInfoModal(boxes: List<OcrBox>): Boolean {
            if (boxes.isEmpty()) return false
            val joined = boxes.joinToString(" ") { it.label }
            return BLACK_ROOM_INFO_RE.containsMatchIn(joined)
        }

        internal fun isChatOrAssistantScreen(boxes: List<OcrBox>): Boolean {
            if (boxes.isEmpty()) return false
            val joined = boxes.joinToString(" ") { it.label }
            if (CHAT_STRONG_RE.containsMatchIn(joined)) return true
            var softHits = 0
            for (tok in CHAT_SOFT_TOKENS) {
                if (joined.contains(tok)) {
                    softHits++
                    if (softHits >= 2) return true
                }
            }
            return false
        }

        internal fun selectEscapeAction(round: Int, backTriggeredExitGame: Boolean): EscapeAction {
            val base = when (round % 6) {
                0 -> EscapeAction.TOP_RIGHT_CLOSE_X
                1 -> EscapeAction.SEND_BACK
                2 -> EscapeAction.TOP_LEFT_BACK
                3 -> EscapeAction.BOTTOM_CANCEL_OR_EDGE
                4 -> EscapeAction.DOUBLE_BACK_OR_CORNER_X
                else -> EscapeAction.STANDARD_CLOSE_X
            }
            return if (backTriggeredExitGame && base == EscapeAction.SEND_BACK) {
                EscapeAction.TOP_LEFT_BACK
            } else {
                base
            }
        }

        internal fun landCheckThresholdMs(planMode: String?): Long = when (planMode) {
            "A_VERTICAL_DIVE" -> 38_000L
            "B_GLIDE_THEN_DIVE" -> 52_000L
            else -> 62_000L
        }

        internal fun computeWaitAfterLeaveMs(
            plan: JumpPlan?,
            hadLeaveBeforeMap: Boolean,
            elapsedSinceMapMs: Long
        ): Long {
            if (plan == null) return 0L
            val vPlane = if (plan.vPlane > 0.0) plan.vPlane else 4.6
            val rawWaitDist = max(0.0, plan.sStar - plan.sNow)
            val compensatedDist = if (hadLeaveBeforeMap && elapsedSinceMapMs > 0L) {
                max(0.0, rawWaitDist - (elapsedSinceMapMs / 1000.0) * vPlane)
            } else {
                rawWaitDist
            }
            return if (compensatedDist > 6.0) {
                min(62_000L, ((compensatedDist / vPlane) * 1000.0).roundToInt().toLong())
            } else {
                0L
            }
        }
        private const val DEFAULT_PX_PER_DEG_RATIO = 0.00144
        private const val SPRINT_CYCLE_MS = 2000
        private const val INIT_STARTUP_GRACE_MS = 800L

        private const val SPAWN_EMOTE_NAME = "打歌舞"
        private const val SPAWN_EMOTE_KEYWORDS = "打歌舞|打歌"
        private const val SPAWN_EMOTE_MAX_ATTEMPTS = 4
        private const val SPAWN_EMOTE_INIT_DELAY_MS = 3000L
        private const val SPAWN_EMOTE_RETRY_INTERVAL_MS = 4000L
        private const val SPAWN_EMOTE_FALLBACK_NY = 0.160

        private const val SHARE_KEYWORDS = "保存至手机|和平营地|QQ空间|朋友圈|分享战绩"
        private val SPAWN_BANNER_RE = Regex("军事竞赛|距离.*开始|即将登机")
        private val SCORE_SINGLE_TOTAL_DELTA_RE = Regex("总积分\\s*[:：]?\\s*\\d{3,5}\\s*[(（]\\s*([+\\-–—−一－])\\s*(\\d{1,3})\\s*[)）]")
        private val SCORE_SINGLE_DIRECT_RE = Regex("总积分\\s*[:：]?\\s*[(（]?\\s*([+\\-–—−一－])\\s*(\\d{1,3})\\s*[)）]?")
        private val SCORE_DELTA_RE = Regex("^[(（]?\\s*([+\\-–—−一－])\\s*(\\d{1,3})\\s*[)）]?$")
        private val SCORE_TOTAL_DELTA_RE = Regex("^\\d{3,5}\\s*[(（]\\s*([+\\-–—−一－])\\s*(\\d{1,3})\\s*[)）]$")
        private val DECOY_SCORE_RE = Regex("排名分|淘汰分|击败分|表现分|活跃分|基础分|加分|生存分|支援分|物资分")
        private val RANK_FULL_RE = Regex("(热血青铜|不屈白银|英勇黄金|坚韧铂金|不朽星钻|荣耀皇冠|超级王牌|卓越王牌|传奇王牌|绝世王牌|无敌战神)\\s*(\\d+星|[IVXⅠⅡⅢⅣⅤ1-5l|]{1,3})?")
        private val RANK_SHORT_RE = Regex("(青铜|白银|黄金|铂金|星钻|皇冠|王牌|战神)\\s*(\\d+星|[IVXⅠⅡⅢⅣⅤ1-5l|]{1,3})")
        private val RANK_SUFFIX_RE = Regex("^(\\d+星|[IVXⅠⅡⅢⅣⅤ1-5l|]{1,3})$")
        private val VALID_ROMAN_TIERS = setOf("I", "II", "III", "IV", "V")
        private val SHORT_TIER_NAMES = listOf("青铜", "白银", "黄金", "铂金", "星钻", "皇冠", "王牌", "战神")
        private val SETTLE_LOG_RE = Regex("总积分|排名|淘汰|击败|分|青铜|白银|黄金|铂金|星钻|皇冠|王牌|战神|段位|^[+\\-–—−一－(（]?\\d")

        internal fun parseMatchScore(results: List<OcrBox>, screenW: Int, screenH: Int): Int? {
            if (results.isEmpty()) return null
            for (box in results) {
                SCORE_SINGLE_TOTAL_DELTA_RE.find(box.label)?.let { m ->
                    val sign = if (m.groupValues[1] == "+") 1 else -1
                    return sign * m.groupValues[2].toInt()
                }
                SCORE_SINGLE_DIRECT_RE.find(box.label)?.let { m ->
                    val sign = if (m.groupValues[1] == "+") 1 else -1
                    return sign * m.groupValues[2].toInt()
                }
            }
            val anchor = NativeOcr.findMatch(results, "总积分") ?: return null
            val decoys = results.filter { it !== anchor && DECOY_SCORE_RE.containsMatchIn(it.label) }
            val maxDx = max(anchor.width * 1.4, screenW * 0.11)
            var bestVal: Int? = null
            var bestDist = Double.MAX_VALUE
            for (box in results) {
                if (box === anchor) continue
                val m = SCORE_TOTAL_DELTA_RE.find(box.label) ?: SCORE_DELTA_RE.find(box.label) ?: continue
                val dx = abs(box.cx - anchor.cx).toDouble()
                val dy = (box.cy - anchor.cy).toDouble()
                if (dx < maxDx && dy >= -screenH * 0.05 && dy < screenH * 0.16) {
                    val anchorDist = dx + 0.5 * abs(dy)
                    val closerToDecoy = decoys.any { d ->
                        val dDist = abs(box.cx - d.cx) + 0.5 * abs(box.cy - d.cy)
                        dDist < anchorDist
                    }
                    if (closerToDecoy) continue
                    if (anchorDist < bestDist) {
                        bestDist = anchorDist
                        val sign = if (m.groupValues[1] == "+") 1 else -1
                        bestVal = sign * m.groupValues[2].toInt()
                    }
                }
            }
            return bestVal
        }

        internal fun normalizeRankTierSuffix(raw: String): String {
            val s = raw.trim().replace(" ", "")
            if (s.isEmpty()) return ""
            if (s.endsWith("星")) return s
            val normalized = buildString(s.length) {
                for (ch in s) {
                    when (ch) {
                        'Ⅰ', '1', 'l', 'L', '|' -> append('I')
                        'Ⅱ', '2' -> append("II")
                        'Ⅲ', '3' -> append("III")
                        'Ⅳ', '4' -> append("IV")
                        'Ⅴ', '5' -> append('V')
                        else -> append(ch.uppercaseChar())
                    }
                }
            }
            return if (normalized in VALID_ROMAN_TIERS) normalized else ""
        }

        internal fun parseRankLevel(results: List<OcrBox>, screenW: Int, screenH: Int): String? {
            if (results.isEmpty()) return null
            for (box in results) {
                val m = RANK_FULL_RE.find(box.label) ?: continue
                val full = m.groupValues[1]
                val tierShort = if (full.length >= 4) full.substring(2) else full
                val inlineSuffix = normalizeRankTierSuffix(m.groupValues[2])
                if (inlineSuffix.isNotEmpty() || full == "无敌战神") {
                    return tierShort + inlineSuffix
                }
                val adjSuffix = findAdjacentRankSuffix(results, box, screenW, screenH)
                return tierShort + adjSuffix
            }
            for (box in results) {
                val m = RANK_SHORT_RE.find(box.label) ?: continue
                val tier = m.groupValues[1]
                val suffix = normalizeRankTierSuffix(m.groupValues[2])
                if (suffix.isNotEmpty()) {
                    return tier + suffix
                }
            }
            for (box in results) {
                val tier = SHORT_TIER_NAMES.firstOrNull { box.label.trim() == it } ?: continue
                if (tier == "战神") return tier
                val adjSuffix = findAdjacentRankSuffix(results, box, screenW, screenH)
                if (adjSuffix.isNotEmpty()) {
                    return tier + adjSuffix
                }
            }
            return null
        }

        private fun findAdjacentRankSuffix(
            results: List<OcrBox>,
            anchor: OcrBox,
            screenW: Int,
            screenH: Int
        ): String {
            var bestSuffix = ""
            var bestDist = Double.MAX_VALUE
            for (other in results) {
                if (other === anchor) continue
                val m = RANK_SUFFIX_RE.find(other.label.trim()) ?: continue
                val dx = abs(other.cx - anchor.cx).toDouble()
                val dy = (other.cy - anchor.cy).toDouble()
                if (dx < screenW * 0.14 && dy >= -screenH * 0.04 && dy < screenH * 0.10) {
                    val norm = normalizeRankTierSuffix(m.groupValues[1])
                    if (norm.isEmpty()) continue
                    val d = dx + abs(dy)
                    if (d < bestDist) {
                        bestDist = d
                        bestSuffix = norm
                    }
                }
            }
            return bestSuffix
        }

        internal fun isTopLeftHudBox(box: OcrBox, screenW: Int, screenH: Int): Boolean {
            return box.cx < screenW * 0.28 && box.cy < screenH * 0.14
        }

        internal fun formatDurationShort(ms: Long): String {
            val totalSec = max(0L, ms / 1000L)
            val mins = totalSec / 60L
            val secs = totalSec % 60L
            return if (mins >= 60L) {
                val hrs = mins / 60L
                val remMin = mins % 60L
                String.format(Locale.US, "%dh%02dm", hrs, remMin)
            } else {
                String.format(Locale.US, "%dm%02ds", mins, secs)
            }
        }
    }
}
