package com.easypubgm.autoeasypubgm.engine

import android.content.Context
import android.graphics.Bitmap
import com.benjaminwan.ocrlibrary.OcrEngine
import kotlin.math.roundToInt

data class OcrBox(
    val label: String,
    val confidence: Float,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    val cx: Int get() = (left + right) / 2
    val cy: Int get() = (top + bottom) / 2
    val width: Int get() = right - left
    val height: Int get() = bottom - top
}

class NativeOcr(private val context: Context, private val numThreads: Int = 2) {
    private val lock = Any()
    private var engine: OcrEngine? = null

    fun ensureInitialized() {
        synchronized(lock) {
            if (engine == null) {
                engine = OcrEngine(context.applicationContext, numThreads)
            }
        }
    }

    fun detect(
        frame: FrameBuffer,
        region: IntRect? = null,
        maxSideLen: Int = 640,
        upscaleForLowRes: Boolean = false,
        padding: Int = 24,
    ): List<OcrBox> {
        val r = if (region != null) frame.clampRect(region) else IntRect(0, 0, frame.width, frame.height)
        if (r.w <= 0 || r.h <= 0) return emptyList()
        val scale2x = upscaleForLowRes && region != null && frame.height < 1100
        val input = frame.cropToBitmap(r, scale2x = scale2x)
        return try {
            runDetect(
                input = input,
                padding = padding,
                maxSideLen = maxSideLen,
                offsetX = r.left,
                offsetY = r.top,
                scale = if (scale2x) 2.0 else 1.0,
                maxW = frame.width,
                maxH = frame.height,
            )
        } finally {
            if (!input.isRecycled) input.recycle()
        }
    }

    fun detectBitmap(
        bitmap: Bitmap,
        maxSideLen: Int = 640,
        padding: Int = 16,
    ): List<OcrBox> {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return emptyList()
        return runDetect(
            input = bitmap,
            padding = padding,
            maxSideLen = maxSideLen,
            offsetX = 0,
            offsetY = 0,
            scale = 1.0,
            maxW = bitmap.width,
            maxH = bitmap.height,
        )
    }

    private fun runDetect(
        input: Bitmap,
        padding: Int,
        maxSideLen: Int,
        offsetX: Int,
        offsetY: Int,
        scale: Double,
        maxW: Int,
        maxH: Int,
    ): List<OcrBox> {
        val output = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        return try {
            val result = synchronized(lock) {
                val eng = engine ?: OcrEngine(context.applicationContext, numThreads).also { engine = it }
                eng.detect(
                    input = input,
                    output = output,
                    padding = padding,
                    maxSideLen = maxSideLen,
                    boxScoreThresh = 0.45f,
                    boxThresh = 0.3f,
                    unClipRatio = 2.0f,
                    doAngle = false,
                    mostAngle = false,
                )
            }
            val blocks = result.textBlocks
            if (blocks.isEmpty()) return emptyList()
            val boxes = ArrayList<OcrBox>(blocks.size)
            for (block in blocks) {
                val label = block.text.trim()
                if (label.isEmpty() || label.contains("][")) continue
                val pts = block.boxPoint
                if (pts.isEmpty()) continue
                var minX = pts[0].x
                var minY = pts[0].y
                var maxX = minX
                var maxY = minY
                for (i in 1 until pts.size) {
                    val p = pts[i]
                    if (p.x < minX) minX = p.x
                    if (p.y < minY) minY = p.y
                    if (p.x > maxX) maxX = p.x
                    if (p.y > maxY) maxY = p.y
                }
                val left = (offsetX + (minX / scale).roundToInt()).coerceIn(0, maxW)
                val top = (offsetY + (minY / scale).roundToInt()).coerceIn(0, maxH)
                val right = (offsetX + (maxX / scale).roundToInt()).coerceIn(left, maxW)
                val bottom = (offsetY + (maxY / scale).roundToInt()).coerceIn(top, maxH)
                boxes.add(
                    OcrBox(
                        label = label,
                        confidence = block.boxScore,
                        left = left,
                        top = top,
                        right = right,
                        bottom = bottom,
                    )
                )
            }
            boxes
        } finally {
            if (!output.isRecycled) output.recycle()
        }
    }

    companion object {
        fun findMatch(results: List<OcrBox>, pattern: String, exact: Boolean = false): OcrBox? {
            if (results.isEmpty() || pattern.isEmpty()) return null
            val terms = pattern.split('|').filter { it.isNotEmpty() }
            if (terms.isEmpty()) return null
            var best: OcrBox? = null
            for (box in results) {
                val matched = if (exact) {
                    terms.any { box.label == it }
                } else {
                    terms.any { box.label.contains(it) }
                }
                if (!matched) continue
                if (best == null ||
                    box.confidence > best.confidence ||
                    (box.confidence == best.confidence && box.label.length > best.label.length)
                ) {
                    best = box
                }
            }
            return best
        }

        fun containsAny(str: String, keywords: String): Boolean {
            if (str.isEmpty() || keywords.isEmpty()) return false
            return keywords.split('|').any { it.isNotEmpty() && str.contains(it) }
        }
    }
}
