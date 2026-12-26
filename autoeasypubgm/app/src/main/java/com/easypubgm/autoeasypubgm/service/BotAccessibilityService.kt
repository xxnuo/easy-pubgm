package com.easypubgm.autoeasypubgm.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Build
import android.view.accessibility.AccessibilityEvent
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.hypot

/**
 * Pure gesture-only AccessibilityService for dispatching taps and swipes to the VirtualDisplay
 * via Android's official AccessibilityService.dispatchGesture() + setDisplayId() API (API 30+).
 * Does not inspect window trees or capture accessibility events.
 */
class BotAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Intentionally no-op: pure gesture dispatcher.
    }

    override fun onInterrupt() {
        // Intentionally no-op.
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        if (instance === this) {
            instance = null
        }
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
        }
        super.onDestroy()
    }

    fun dispatchTap(displayId: Int, x: Float, y: Float, durMs: Int, width: Int, height: Int): Boolean {
        val clampedDur = durMs.coerceIn(10, 30_000).toLong()
        val cx = clampCoord(x, width)
        val cy = clampCoord(y, height)
        val path = Path().apply {
            moveTo(cx, cy)
            if (clampedDur >= 45L) {
                val dx = (rng.nextFloat() - 0.5f) * 1.8f
                val dy = (rng.nextFloat() - 0.5f) * 1.8f
                lineTo(clampCoord(cx + dx, width), clampCoord(cy + dy, height))
            }
        }
        return runGestureSync(displayId, path, clampedDur)
    }

    fun dispatchPath(displayId: Int, durMs: Int, points: FloatArray, width: Int, height: Int): Boolean {
        val count = points.size / 2
        if (count <= 0) return false
        if (count == 1) {
            return dispatchTap(displayId, points[0], points[1], durMs, width, height)
        }
        val clampedDur = durMs.coerceIn(20, 30_000).toLong()
        val path = Path()
        var prevX = clampCoord(points[0], width)
        var prevY = clampCoord(points[1], height)
        path.moveTo(prevX, prevY)

        for (i in 1 until count) {
            val ex = clampCoord(points[i * 2], width)
            val ey = clampCoord(points[i * 2 + 1], height)
            val dx = ex - prevX
            val dy = ey - prevY
            val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat()
            if (dist > 24f) {
                val bow = minOf(5.5f, dist * 0.035f) * if (rng.nextBoolean()) 1f else -1f
                val nx = -dy / dist
                val ny = dx / dist
                val qx = clampCoord((prevX + ex) * 0.5f + nx * bow, width)
                val qy = clampCoord((prevY + ey) * 0.5f + ny * bow, height)
                path.quadTo(qx, qy, ex, ey)
            } else if (dist > 0.25f) {
                path.lineTo(ex, ey)
            } else {
                // Keep path non-zero length so multi-point holds remain valid
                path.lineTo(clampCoord(ex + 0.5f, width), ey)
            }
            prevX = ex
            prevY = ey
        }
        return runGestureSync(displayId, path, clampedDur)
    }

    private fun runGestureSync(displayId: Int, path: Path, durMs: Long): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R && displayId != 0) {
            return false
        }
        return gestureLock.withLock {
            val builder = GestureDescription.Builder()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && displayId >= 0) {
                builder.setDisplayId(displayId)
            }
            builder.addStroke(GestureDescription.StrokeDescription(path, 0L, durMs))
            val desc = builder.build()

            val latch = CountDownLatch(1)
            val completed = AtomicBoolean(false)
            val dispatched = dispatchGesture(desc, object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    completed.set(true)
                    latch.countDown()
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    // Treat cancelled gesture (e.g., interrupted by next command) as delivered.
                    completed.set(true)
                    latch.countDown()
                }
            }, null)
            if (!dispatched) {
                return@withLock false
            }
            try {
                latch.await(durMs + 2000L, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            completed.get()
        }
    }

    private fun clampCoord(v: Float, maxExclusive: Int): Float {
        if (v < 0f) return 0f
        val hi = (maxExclusive - 1).coerceAtLeast(1).toFloat()
        return if (v > hi) hi else v
    }

    companion object {
        @Volatile
        var instance: BotAccessibilityService? = null
            private set

        private val gestureLock = ReentrantLock()
        private val rng = Random()

        fun isConnected(): Boolean = instance != null
    }
}
