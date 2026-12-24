package com.easypubgm.autoeasypubgm.engine

import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

data class IntRect(val x: Int, val y: Int, val w: Int, val h: Int) {
    val left: Int get() = x
    val top: Int get() = y
    val right: Int get() = x + w
    val bottom: Int get() = y + h
    val cx: Int get() = x + w / 2
    val cy: Int get() = y + h / 2
}

class FrameBuffer(val width: Int, val height: Int, val rgba: ByteArray) {

    fun clampRect(r: IntRect): IntRect {
        if (width <= 0 || height <= 0) return IntRect(0, 0, 0, 0)
        val maxX = (width - 4).coerceAtLeast(0)
        val maxY = (height - 4).coerceAtLeast(0)
        val x = r.x.coerceIn(0, maxX)
        val y = r.y.coerceIn(0, maxY)
        val maxW = (width - x).coerceAtLeast(1)
        val maxH = (height - y).coerceAtLeast(1)
        val minW = 4.coerceAtMost(maxW)
        val minH = 4.coerceAtMost(maxH)
        val w = r.w.coerceIn(minW, maxW)
        val h = r.h.coerceIn(minH, maxH)
        return IntRect(x, y, w, h)
    }

    fun normRect(nx: Double, ny: Double, nw: Double, nh: Double): IntRect {
        return clampRect(
            IntRect(
                (width * nx).roundToInt(),
                (height * ny).roundToInt(),
                (width * nw).roundToInt(),
                (height * nh).roundToInt(),
            )
        )
    }

    fun cropToBitmap(rect: IntRect, scale2x: Boolean = false): Bitmap {
        val r = clampRect(rect)
        require(r.w > 0 && r.h > 0) { "Cannot crop empty frame (${width}x${height})" }
        val pixels = IntArray(r.w * r.h)
        val src = rgba
        val rowStride = width * 4
        var dstIdx = 0
        for (y in r.top until r.bottom) {
            var srcIdx = y * rowStride + r.left * 4
            for (x in r.left until r.right) {
                val red = src[srcIdx].toInt() and 0xFF
                val green = src[srcIdx + 1].toInt() and 0xFF
                val blue = src[srcIdx + 2].toInt() and 0xFF
                val alpha = src[srcIdx + 3].toInt() and 0xFF
                pixels[dstIdx++] = (alpha shl 24) or (red shl 16) or (green shl 8) or blue
                srcIdx += 4
            }
        }
        val bmp = Bitmap.createBitmap(r.w, r.h, Bitmap.Config.ARGB_8888)
        bmp.setPixels(pixels, 0, r.w, 0, 0, r.w, r.h)
        if (!scale2x) return bmp
        val scaled = Bitmap.createScaledBitmap(bmp, r.w * 2, r.h * 2, true)
        if (scaled !== bmp) {
            bmp.recycle()
        }
        return scaled
    }

    fun isRegionBright(rect: IntRect, vThresh: Int = 160): Double {
        val r = clampRect(rect)
        if (r.w <= 0 || r.h <= 0) return 0.0
        val src = rgba
        val rowStride = width * 4
        var bright = 0
        var total = 0
        var y = r.top
        while (y < r.bottom) {
            val rowOff = y * rowStride
            var x = r.left
            while (x < r.right) {
                val idx = rowOff + x * 4
                val red = src[idx].toInt() and 0xFF
                val green = src[idx + 1].toInt() and 0xFF
                val blue = src[idx + 2].toInt() and 0xFF
                if (maxOf(red, maxOf(green, blue)) > vThresh) {
                    bright++
                }
                total++
                x += 2
            }
            y += 2
        }
        return if (total == 0) 0.0 else bright.toDouble() / total.toDouble()
    }

    fun countYellowRatio(rect: IntRect): Double {
        val r = clampRect(rect)
        if (r.w <= 0 || r.h <= 0) return 0.0
        val src = rgba
        val rowStride = width * 4
        var yellow = 0
        var total = 0
        for (y in r.top until r.bottom) {
            var idx = y * rowStride + r.left * 4
            for (x in r.left until r.right) {
                val red = src[idx].toInt() and 0xFF
                val green = src[idx + 1].toInt() and 0xFF
                val blue = src[idx + 2].toInt() and 0xFF
                if (red > 180 && green > 130 && blue < 95) {
                    yellow++
                }
                total++
                idx += 4
            }
        }
        return if (total == 0) 0.0 else yellow.toDouble() / total.toDouble()
    }

    fun extractAreaDownscaledRgb(rect: IntRect, dstW: Int, dstH: Int): ByteArray {
        if (dstW <= 0 || dstH <= 0) return ByteArray(0)
        val out = ByteArray(dstW * dstH * 3)
        val r = clampRect(rect)
        if (r.w <= 0 || r.h <= 0) return out
        val src = rgba
        val rowStride = width * 4
        val scaleX = r.w.toDouble() / dstW
        val scaleY = r.h.toDouble() / dstH
        var outIdx = 0
        for (dy in 0 until dstH) {
            val sy0 = r.top + dy * scaleY
            val sy1 = r.top + (dy + 1) * scaleY
            val iy0 = floor(sy0).toInt().coerceIn(r.top, r.bottom - 1)
            val iy1 = (ceil(sy1).toInt() - 1).coerceIn(iy0, r.bottom - 1)
            for (dx in 0 until dstW) {
                val sx0 = r.left + dx * scaleX
                val sx1 = r.left + (dx + 1) * scaleX
                val ix0 = floor(sx0).toInt().coerceIn(r.left, r.right - 1)
                val ix1 = (ceil(sx1).toInt() - 1).coerceIn(ix0, r.right - 1)
                var sumR = 0.0
                var sumG = 0.0
                var sumB = 0.0
                var wSum = 0.0
                for (sy in iy0..iy1) {
                    val wy = minOf(sy1, (sy + 1).toDouble()) - maxOf(sy0, sy.toDouble())
                    if (wy <= 0.0) continue
                    val rowOff = sy * rowStride
                    for (sx in ix0..ix1) {
                        val wx = minOf(sx1, (sx + 1).toDouble()) - maxOf(sx0, sx.toDouble())
                        if (wx <= 0.0) continue
                        val w = wx * wy
                        val idx = rowOff + sx * 4
                        sumR += (src[idx].toInt() and 0xFF) * w
                        sumG += (src[idx + 1].toInt() and 0xFF) * w
                        sumB += (src[idx + 2].toInt() and 0xFF) * w
                        wSum += w
                    }
                }
                if (wSum > 0.0) {
                    out[outIdx++] = (sumR / wSum).roundToInt().coerceIn(0, 255).toByte()
                    out[outIdx++] = (sumG / wSum).roundToInt().coerceIn(0, 255).toByte()
                    out[outIdx++] = (sumB / wSum).roundToInt().coerceIn(0, 255).toByte()
                } else {
                    val idx = iy0 * rowStride + ix0 * 4
                    out[outIdx++] = src[idx]
                    out[outIdx++] = src[idx + 1]
                    out[outIdx++] = src[idx + 2]
                }
            }
        }
        return out
    }

    fun sampleRoiLuma(
        rect: IntRect,
        gridW: Int = 16,
        gridH: Int = 8,
        out: ByteArray = ByteArray(gridW * gridH)
    ): ByteArray {
        val r = clampRect(rect)
        if (r.w <= 0 || r.h <= 0 || gridW <= 0 || gridH <= 0) return out
        val src = rgba
        val rowStride = width * 4
        var outIdx = 0
        val maxIdx = out.size
        for (gy in 0 until gridH) {
            val sy = r.top + ((gy + 0.5) * r.h / gridH).toInt().coerceIn(0, r.h - 1)
            val rowOff = sy * rowStride
            for (gx in 0 until gridW) {
                if (outIdx >= maxIdx) return out
                val sx = r.left + ((gx + 0.5) * r.w / gridW).toInt().coerceIn(0, r.w - 1)
                val idx = rowOff + sx * 4
                val red = src[idx].toInt() and 0xFF
                val green = src[idx + 1].toInt() and 0xFF
                val blue = src[idx + 2].toInt() and 0xFF
                out[outIdx++] = ((red * 77 + green * 150 + blue * 29) shr 8).toByte()
            }
        }
        return out
    }

    companion object {
        fun meanAbsDiff(a: ByteArray, b: ByteArray, len: Int = minOf(a.size, b.size)): Double {
            if (len <= 0) return 0.0
            var sum = 0
            for (i in 0 until len) {
                sum += abs((a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF))
            }
            return sum.toDouble() / len.toDouble()
        }

        fun rgbToOpenCvHsv(r: Int, g: Int, b: Int, outHsv: IntArray, off: Int = 0) {
            val maxVal = maxOf(r, maxOf(g, b))
            val minVal = minOf(r, minOf(g, b))
            val diff = maxVal - minVal
            val v = maxVal
            val s = if (maxVal == 0) 0 else ((diff * 255.0) / maxVal).roundToInt()
            var h = when {
                diff == 0 -> 0.0
                maxVal == r -> 30.0 * (g - b) / diff
                maxVal == g -> 60.0 + 30.0 * (b - r) / diff
                else -> 120.0 + 30.0 * (r - g) / diff
            }
            if (h < 0.0) h += 180.0
            val hi = h.roundToInt().let { if (it >= 180) 0 else it }
            outHsv[off] = hi.coerceIn(0, 179)
            outHsv[off + 1] = s.coerceIn(0, 255)
            outHsv[off + 2] = v.coerceIn(0, 255)
        }
    }
}
