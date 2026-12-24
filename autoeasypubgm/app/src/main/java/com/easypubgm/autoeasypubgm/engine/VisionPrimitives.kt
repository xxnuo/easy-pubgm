package com.easypubgm.autoeasypubgm.engine

import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

object VisionPrimitives {
    const val HUD_SCAN_H = 360

    data class Point2i(
        val x: Int,
        val y: Int,
        val area: Int = 0,
        val score: Double = 0.0,
        val source: String = ""
    )

    data class MinimapCand(
        val x: Int,
        val y: Int,
        val w: Int,
        val h: Int,
        val score: Double
    )

    data class FullMapMarkers(
        val matched: Boolean,
        val singleMark: OcrBox? = null,
        val delMark: OcrBox? = null,
        val selfMark: OcrBox? = null,
        val labels: List<String> = emptyList(),
        val xRange: Pair<Double, Double>? = null,
        val anchorXs: List<Double> = emptyList()
    )

    data class FullMapMeta(
        val roi: IntRect,
        val closePt: Point2i,
        val score: Double,
        val seaRatio: Double,
        val isFullMap: Boolean,
        val markers: FullMapMarkers
    )

    data class CcStat(
        val id: Int,
        val left: Int,
        val top: Int,
        val width: Int,
        val height: Int,
        val area: Int,
        val cx: Double,
        val cy: Double
    )

    private val ON = (-1).toByte()
    private val OFF = 0.toByte()

    fun clamp(v: Double, lo: Double, hi: Double): Double =
        if (v < lo) lo else if (v > hi) hi else v

    fun clampInt(v: Int, lo: Int, hi: Int): Int =
        if (v < lo) lo else if (v > hi) hi else v

    fun wrap180(deg: Double): Double {
        var d = (deg + 180.0) % 360.0
        if (d < 0.0) d += 360.0
        return d - 180.0
    }

    fun wrap360(deg: Double): Double {
        val d = deg % 360.0
        return if (d < 0.0) d + 360.0 else d
    }

    fun hypot2(a: Double, b: Double): Double = sqrt(a * a + b * b)

    private fun ellipseRowSpans(radius: Int): IntArray {
        val r2 = radius * radius
        val spans = IntArray(2 * radius + 1)
        for (dy in -radius..radius) {
            spans[dy + radius] = floor(sqrt((r2 - dy * dy).toDouble())).toInt()
        }
        return spans
    }

    /**
     * Elliptical erosion using OpenCV BORDER_CONSTANT semantics (out-of-bounds = foreground),
     * preserving water regions touching the map border.
     */
    fun erodeEllipse(mask: ByteArray, w: Int, h: Int, radius: Int): ByteArray {
        val n = w * h
        val out = ByteArray(n)
        if (radius <= 0) {
            for (i in 0 until n) out[i] = if (mask[i] != OFF) ON else OFF
            return out
        }
        val spans = ellipseRowSpans(radius)
        for (y in 0 until h) {
            val rowOff = y * w
            val yMin = max(0, y - radius)
            val yMax = min(h - 1, y + radius)
            for (x in 0 until w) {
                var allOn = true
                var ny = yMin
                while (ny <= yMax && allOn) {
                    val halfX = spans[ny - y + radius]
                    val nxMin = max(0, x - halfX)
                    val nxMax = min(w - 1, x + halfX)
                    val nRow = ny * w
                    var nx = nxMin
                    while (nx <= nxMax) {
                        if (mask[nRow + nx] == OFF) {
                            allOn = false
                            break
                        }
                        nx++
                    }
                    ny++
                }
                out[rowOff + x] = if (allOn) ON else OFF
            }
        }
        return out
    }

    /**
     * Elliptical dilation using OpenCV BORDER_CONSTANT semantics (out-of-bounds = background).
     */
    fun dilateEllipse(mask: ByteArray, w: Int, h: Int, radius: Int): ByteArray {
        val n = w * h
        val out = ByteArray(n)
        if (radius <= 0) {
            for (i in 0 until n) out[i] = if (mask[i] != OFF) ON else OFF
            return out
        }
        val spans = ellipseRowSpans(radius)
        for (y in 0 until h) {
            val rowOff = y * w
            val yMin = max(0, y - radius)
            val yMax = min(h - 1, y + radius)
            for (x in 0 until w) {
                var anyOn = false
                var ny = yMin
                while (ny <= yMax && !anyOn) {
                    val halfX = spans[ny - y + radius]
                    val nxMin = max(0, x - halfX)
                    val nxMax = min(w - 1, x + halfX)
                    val nRow = ny * w
                    var nx = nxMin
                    while (nx <= nxMax) {
                        if (mask[nRow + nx] != OFF) {
                            anyOn = true
                            break
                        }
                        nx++
                    }
                    ny++
                }
                out[rowOff + x] = if (anyOn) ON else OFF
            }
        }
        return out
    }

    fun morphCloseEllipse(mask: ByteArray, w: Int, h: Int, radius: Int): ByteArray =
        erodeEllipse(dilateEllipse(mask, w, h, radius), w, h, radius)

    fun morphOpenEllipse(mask: ByteArray, w: Int, h: Int, radius: Int): ByteArray =
        dilateEllipse(erodeEllipse(mask, w, h, radius), w, h, radius)

    fun connectedComponents8(mask: ByteArray, w: Int, h: Int): Pair<IntArray, List<CcStat>> {
        val n = w * h
        val labels = IntArray(n)
        val queue = IntArray(n)
        val stats = ArrayList<CcStat>()
        var nextId = 1

        for (y in 0 until h) {
            val rowOff = y * w
            for (x in 0 until w) {
                val startIdx = rowOff + x
                if (mask[startIdx] == OFF || labels[startIdx] != 0) continue

                val id = nextId++
                labels[startIdx] = id
                var qHead = 0
                var qTail = 0
                queue[qTail++] = startIdx

                var minX = x
                var maxX = x
                var minY = y
                var maxY = y
                var sumX = 0L
                var sumY = 0L
                var area = 0

                while (qHead < qTail) {
                    val cur = queue[qHead++]
                    val cy = cur / w
                    val cx = cur - cy * w
                    area++
                    sumX += cx
                    sumY += cy
                    if (cx < minX) minX = cx
                    if (cx > maxX) maxX = cx
                    if (cy < minY) minY = cy
                    if (cy > maxY) maxY = cy

                    val nyMin = if (cy > 0) cy - 1 else 0
                    val nyMax = if (cy < h - 1) cy + 1 else h - 1
                    val nxMin = if (cx > 0) cx - 1 else 0
                    val nxMax = if (cx < w - 1) cx + 1 else w - 1
                    for (ny in nyMin..nyMax) {
                        val nRow = ny * w
                        for (nx in nxMin..nxMax) {
                            val ni = nRow + nx
                            if (mask[ni] != OFF && labels[ni] == 0) {
                                labels[ni] = id
                                queue[qTail++] = ni
                            }
                        }
                    }
                }

                stats.add(
                    CcStat(
                        id = id,
                        left = minX,
                        top = minY,
                        width = maxX - minX + 1,
                        height = maxY - minY + 1,
                        area = area,
                        cx = sumX.toDouble() / area,
                        cy = sumY.toDouble() / area
                    )
                )
            }
        }
        return Pair(labels, stats)
    }

    /**
     * Exact Felzenszwalb-Huttenlocher 2D L2 distance transform.
     * Pixels where binaryMask[i] == 0 receive distance 0f;
     * foreground pixels (binaryMask[i] != 0) receive exact Euclidean distance to nearest 0 pixel.
     */
    fun distanceTransformL2(binaryMask: ByteArray, w: Int, h: Int): FloatArray {
        val n = w * h
        val inf = 1e14
        val buf = DoubleArray(n)
        for (i in 0 until n) {
            buf[i] = if (binaryMask[i] != OFF) inf else 0.0
        }

        val maxDim = max(w, h)
        val f = DoubleArray(maxDim)
        val d = DoubleArray(maxDim)
        val v = IntArray(maxDim)
        val z = DoubleArray(maxDim + 1)

        // 1D squared DT along columns
        for (x in 0 until w) {
            for (y in 0 until h) f[y] = buf[y * w + x]
            edt1d(f, d, v, z, h)
            for (y in 0 until h) buf[y * w + x] = d[y]
        }

        // 1D squared DT along rows
        val out = FloatArray(n)
        for (y in 0 until h) {
            val rowOff = y * w
            for (x in 0 until w) f[x] = buf[rowOff + x]
            edt1d(f, d, v, z, w)
            for (x in 0 until w) {
                val sq = d[x]
                out[rowOff + x] = if (sq <= 0.0) 0f else sqrt(sq).toFloat()
            }
        }
        return out
    }

    private fun edt1d(f: DoubleArray, d: DoubleArray, v: IntArray, z: DoubleArray, n: Int) {
        if (n == 0) return
        var k = 0
        v[0] = 0
        z[0] = Double.NEGATIVE_INFINITY
        z[1] = Double.POSITIVE_INFINITY
        for (q in 1 until n) {
            val fq = f[q] + (q.toDouble() * q)
            var s: Double
            while (true) {
                val r = v[k]
                s = (fq - (f[r] + r.toDouble() * r)) / (2.0 * (q - r))
                if (s <= z[k] && k > 0) {
                    k--
                } else {
                    break
                }
            }
            k++
            v[k] = q
            z[k] = s
            z[k + 1] = Double.POSITIVE_INFINITY
        }
        k = 0
        for (q in 0 until n) {
            while (z[k + 1] < q) k++
            val r = v[k]
            val diff = (q - r).toDouble()
            d[q] = diff * diff + f[r]
        }
    }

    fun findBrightCloseX(frame: FrameBuffer, roi: IntRect): Point2i? {
        val r = frame.clampRect(roi)
        if (r.w <= 0 || r.h <= 0) return null
        val mask = ByteArray(r.w * r.h)
        val hsv = IntArray(3)
        val rgba = frame.rgba
        val fw = frame.width
        for (dy in 0 until r.h) {
            val srcRow = (r.y + dy) * fw
            val dstRow = dy * r.w
            for (dx in 0 until r.w) {
                val p = (srcRow + r.x + dx) * 4
                FrameBuffer.rgbToOpenCvHsv(
                    rgba[p].toInt() and 0xFF,
                    rgba[p + 1].toInt() and 0xFF,
                    rgba[p + 2].toInt() and 0xFF,
                    hsv
                )
                if (hsv[1] <= 45 && hsv[2] >= 205) {
                    mask[dstRow + dx] = ON
                }
            }
        }
        val (_, stats) = connectedComponents8(mask, r.w, r.h)
        if (stats.isEmpty()) return null

        val minSide = max(10, (frame.height * 0.018).roundToInt())
        val maxSide = max(minSide + 4, (frame.height * 0.090).roundToInt())
        var best: CcStat? = null
        for (st in stats) {
            if (st.width < minSide || st.width > maxSide || st.height < minSide || st.height > maxSide) continue
            val ar = st.width.toDouble() / max(1, st.height)
            if (ar < 0.65 || ar > 1.50) continue
            val fill = st.area.toDouble() / max(1, st.width * st.height)
            if (fill < 0.08 || fill > 0.60) continue
            if (best == null || st.area > best.area) best = st
        }
        return best?.let {
            Point2i(
                x = (r.x + it.cx).roundToInt(),
                y = (r.y + it.cy).roundToInt(),
                area = it.area,
                source = "close_x"
            )
        }
    }

    fun detectYellowSprintDisk(frame: FrameBuffer, roi: IntRect): Point2i? {
        val r = frame.clampRect(roi)
        if (r.w <= 0 || r.h <= 0) return null
        val mask = ByteArray(r.w * r.h)
        val hsv = IntArray(3)
        val rgba = frame.rgba
        val fw = frame.width
        for (dy in 0 until r.h) {
            val srcRow = (r.y + dy) * fw
            val dstRow = dy * r.w
            for (dx in 0 until r.w) {
                val p = (srcRow + r.x + dx) * 4
                FrameBuffer.rgbToOpenCvHsv(
                    rgba[p].toInt() and 0xFF,
                    rgba[p + 1].toInt() and 0xFF,
                    rgba[p + 2].toInt() and 0xFF,
                    hsv
                )
                if (hsv[0] in 18..36 && hsv[1] >= 90 && hsv[2] >= 150) {
                    mask[dstRow + dx] = ON
                }
            }
        }
        val opened = morphOpenEllipse(mask, r.w, r.h, 1)
        val (_, stats) = connectedComponents8(opened, r.w, r.h)
        if (stats.isEmpty()) return null

        val minArea = max(40, (frame.width.toLong() * frame.height.toLong() * 0.00008).roundToInt())
        var best: CcStat? = null
        for (st in stats) {
            val ratio = st.width.toDouble() / max(1, st.height)
            if (st.area >= minArea && ratio >= 0.55 && ratio <= 1.7) {
                if (best == null || st.area > best.area) best = st
            }
        }
        return best?.let {
            Point2i(
                x = (r.x + it.cx).roundToInt(),
                y = (r.y + it.cy).roundToInt(),
                area = it.area,
                source = "yellow_sprint"
            )
        }
    }

    private fun computeGrayAndHsv(rgb: ByteArray, nPix: Int, gray: IntArray, hsv: ByteArray) {
        val tmp = IntArray(3)
        for (i in 0 until nPix) {
            val o = i * 3
            val r = rgb[o].toInt() and 0xFF
            val g = rgb[o + 1].toInt() and 0xFF
            val b = rgb[o + 2].toInt() and 0xFF
            gray[i] = (77 * r + 150 * g + 29 * b + 128) shr 8
            FrameBuffer.rgbToOpenCvHsv(r, g, b, tmp)
            hsv[o] = tmp[0].toByte()
            hsv[o + 1] = tmp[1].toByte()
            hsv[o + 2] = tmp[2].toByte()
        }
    }

    fun detectMinimapCandidates(frame: FrameBuffer): List<MinimapCand> {
        val w = frame.width
        val h = frame.height
        if (w <= 0 || h <= 0) return emptyList()

        val scale = HUD_SCAN_H.toDouble() / h
        val sw = max(16, (w * scale).roundToInt())
        val sh = HUD_SCAN_H
        val searchH = (sh * 0.45).toInt()
        val srcSearchH = min(h, max(1, (searchH / scale).roundToInt()))
        val rgb = frame.extractAreaDownscaledRgb(IntRect(0, 0, w, srcSearchH), sw, searchH)

        val nPix = sw * searchH
        val gray = IntArray(nPix)
        val hsv = ByteArray(nPix * 3)
        computeGrayAndHsv(rgb, nPix, gray, hsv)

        val stride = sw + 1
        val iiLen = (searchH + 1) * stride
        val intMag = DoubleArray(iiLen)
        val intGray = DoubleArray(iiLen)
        val intGray2 = DoubleArray(iiLen)
        val intSv = DoubleArray(iiLen)
        val intSh = DoubleArray(iiLen)

        for (y in 0 until searchH) {
            val ym = if (y > 0) y - 1 else 0
            val yp = if (y < searchH - 1) y + 1 else searchH - 1
            val rowOff = y * sw
            val iiRow = (y + 1) * stride
            val iiPrev = y * stride
            var sumMag = 0.0
            var sumG = 0.0
            var sumG2 = 0.0
            var sumSv = 0.0
            var sumSh = 0.0
            for (x in 0 until sw) {
                val xm = if (x > 0) x - 1 else 0
                val xp = if (x < sw - 1) x + 1 else sw - 1
                val tl = gray[ym * sw + xm]
                val tc = gray[ym * sw + x]
                val tr = gray[ym * sw + xp]
                val ml = gray[rowOff + xm]
                val mr = gray[rowOff + xp]
                val bl = gray[yp * sw + xm]
                val bc = gray[yp * sw + x]
                val br = gray[yp * sw + xp]
                val gx = ((tr + 2 * mr + br) - (tl + 2 * ml + bl)).toDouble()
                val gy = ((bl + 2 * bc + br) - (tl + 2 * tc + tr)).toDouble()
                val gVal = gray[rowOff + x].toDouble()
                sumMag += sqrt(gx * gx + gy * gy)
                sumG += gVal
                sumG2 += gVal * gVal
                if (abs(gx) > 45.0) sumSv += 1.0
                if (abs(gy) > 45.0) sumSh += 1.0

                val cIdx = iiRow + x + 1
                val pIdx = iiPrev + x + 1
                intMag[cIdx] = intMag[pIdx] + sumMag
                intGray[cIdx] = intGray[pIdx] + sumG
                intGray2[cIdx] = intGray2[pIdx] + sumG2
                intSv[cIdx] = intSv[pIdx] + sumSv
                intSh[cIdx] = intSh[pIdx] + sumSh
            }
        }

        fun boxSum(ii: DoubleArray, x1: Int, y1: Int, x2: Int, y2: Int): Double =
            ii[y2 * stride + x2] - ii[y1 * stride + x2] - ii[y2 * stride + x1] + ii[y1 * stride + x1]

        val candidates = ArrayList<MinimapCand>()
        val minX = floor(sw * 0.02).toInt()
        val maxYCap = floor(sh * 0.22).toInt()

        var s = 54
        while (s < 102) {
            val maxY = min(searchH - s - 10, maxYCap)
            val maxX = sw - s - minX
            val innerArea = ((s - 8) * (s - 8)).toDouble()
            val area = (s * s).toDouble()
            var cy = 0
            while (cy < maxY) {
                var cx = minX
                while (cx < maxX) {
                    val cxNorm = (cx + s * 0.5) / sw
                    if (cxNorm > 0.32 && cxNorm < 0.68 && cy < sh * 0.25) {
                        cx += 4
                        continue
                    }

                    val leftEdge = boxSum(intSv, max(0, cx - 1), cy + 4, min(sw, cx + 2), cy + s - 4) / (3.0 * (s - 8))
                    if (leftEdge < 0.28) {
                        cx += 4; continue
                    }
                    val rightEdge = boxSum(intSv, max(0, cx + s - 2), cy + 4, min(sw, cx + s + 1), cy + s - 4) / (3.0 * (s - 8))
                    if (rightEdge < 0.28) {
                        cx += 4; continue
                    }
                    val botEdge = boxSum(intSh, cx + 4, max(0, cy + s - 2), cx + s - 4, min(searchH, cy + s + 2)) / (4.0 * (s - 8))
                    if (botEdge < 0.25) {
                        cx += 4; continue
                    }

                    val meanMag = boxSum(intMag, cx + 4, cy + 4, cx + s - 4, cy + s - 4) / innerArea
                    if (meanMag < 30.0) {
                        cx += 4; continue
                    }
                    val meanG = boxSum(intGray, cx, cy, cx + s, cy + s) / area
                    val varG = boxSum(intGray2, cx, cy, cx + s, cy + s) / area - meanG * meanG
                    val stdG = sqrt(if (varG > 0.0) varG else 0.0)
                    if (stdG < 22.0) {
                        cx += 4; continue
                    }

                    val borderScore = (min(leftEdge, 0.9) + min(rightEdge, 0.9) + min(botEdge, 0.9)) / 3.0

                    val barY1 = cy + s + 1
                    val barY2 = min(searchH, cy + s + max(8, floor(s * 0.18).toInt()))
                    val barH = barY2 - barY1
                    var barDarkScore = 0.0
                    var warnIconScore = 0.0
                    if (barH >= 6) {
                        var darkCnt = 0
                        val barTotal = barH * s
                        val leftW = max(6, s / 4)
                        var redCnt = 0
                        val leftTotal = barH * leftW
                        for (by in barY1 until barY2) {
                            val bRow = by * sw
                            for (bx in cx until cx + s) {
                                val pIdx2 = bRow + bx
                                if (gray[pIdx2] < 75) darkCnt++
                                if (bx < cx + leftW) {
                                    val hOff = pIdx2 * 3
                                    val hVal = hsv[hOff].toInt() and 0xFF
                                    val sVal = hsv[hOff + 1].toInt() and 0xFF
                                    val vVal = hsv[hOff + 2].toInt() and 0xFF
                                    if ((hVal < 18 || hVal > 165) && sVal > 110 && vVal > 100) {
                                        redCnt++
                                    }
                                }
                            }
                        }
                        barDarkScore = darkCnt.toDouble() / barTotal
                        if (redCnt.toDouble() / leftTotal > 0.04) warnIconScore = 1.0
                    }

                    val pad = 4
                    val innerL = boxSum(intGray, cx + 1, cy + 4, cx + 1 + pad, cy + s - 4) / (pad * (s - 8))
                    val outerL = if (cx >= pad) {
                        boxSum(intGray, cx - pad, cy + 4, cx, cy + s - 4) / (pad * (s - 8))
                    } else innerL
                    val innerR = boxSum(intGray, cx + s - 1 - pad, cy + 4, cx + s - 1, cy + s - 4) / (pad * (s - 8))
                    val outerR = if (cx + s + pad <= sw) {
                        boxSum(intGray, cx + s, cy + 4, cx + s + pad, cy + s - 4) / (pad * (s - 8))
                    } else innerR
                    val jumpScore = min(1.0, (abs(innerL - outerL) + abs(innerR - outerR)) / 80.0)

                    val eY1 = max(0, cy + s - 4)
                    val eY2 = min(searchH, cy + s + 2)
                    var blueCnt = 0
                    val edgeTotal = max(1, (eY2 - eY1) * (s - 4))
                    for (ey in eY1 until eY2) {
                        val eRow = ey * sw
                        for (ex in cx + 2 until cx + s - 2) {
                            val ho = (eRow + ex) * 3
                            val hv = hsv[ho].toInt() and 0xFF
                            val sv = hsv[ho + 1].toInt() and 0xFF
                            if (hv in 90..130 && sv > 60) blueCnt++
                        }
                    }
                    val blueBarScore = min(1.0, (blueCnt.toDouble() / edgeTotal) * 3.0)

                    val score =
                        2.6 * borderScore +
                            1.0 * min(1.0, meanMag / 90.0) +
                            0.7 * min(1.0, stdG / 60.0) +
                            1.2 * barDarkScore +
                            0.8 * warnIconScore +
                            0.6 * blueBarScore +
                            0.5 * jumpScore +
                            (if (cy <= 10) 0.35 else 0.0)

                    candidates.add(
                        MinimapCand(
                            x = (cx / scale).roundToInt(),
                            y = (cy / scale).roundToInt(),
                            w = (s / scale).roundToInt(),
                            h = (s / scale).roundToInt(),
                            score = score
                        )
                    )
                    cx += 4
                }
                cy += 3
            }
            s += 4
        }

        candidates.sortByDescending { it.score }
        val kept = ArrayList<MinimapCand>(3)
        for (c in candidates) {
            var overlap = false
            for (k in kept) {
                val ix1 = max(c.x, k.x)
                val iy1 = max(c.y, k.y)
                val ix2 = min(c.x + c.w, k.x + k.w)
                val iy2 = min(c.y + c.h, k.y + k.h)
                val inter = max(0, ix2 - ix1) * max(0, iy2 - iy1)
                val union = c.w * c.h + k.w * k.h - inter
                if (union > 0 && inter.toDouble() / union > 0.25) {
                    overlap = true
                    break
                }
            }
            if (!overlap) {
                kept.add(c)
                if (kept.size >= 3) break
            }
        }
        return kept
    }

    fun locateFullMapRoi(frame: FrameBuffer, markers: FullMapMarkers): FullMapMeta {
        val w = frame.width
        val h = frame.height
        val fallbackS = h
        val fx = (w - fallbackS) / 2
        val defaultCloseX = min(w - 32, fx + fallbackS + (fallbackS * 0.055).roundToInt())
        val defaultCloseY = (fallbackS * 0.055).roundToInt()
        val fallbackRoi = IntRect(fx, 0, fallbackS, fallbackS)
        val fallbackClose = Point2i(defaultCloseX, defaultCloseY)

        if (!markers.matched || w <= 0 || h <= 0) {
            return FullMapMeta(fallbackRoi, fallbackClose, 0.0, 0.0, false, markers)
        }

        val scale = HUD_SCAN_H.toDouble() / h
        val sw = max(16, (w * scale).roundToInt())
        val sh = HUD_SCAN_H
        val rgb = frame.extractAreaDownscaledRgb(IntRect(0, 0, w, h), sw, sh)
        val nPix = sw * sh
        val gray = IntArray(nPix)
        val hsv = ByteArray(nPix * 3)
        computeGrayAndHsv(rgb, nPix, gray, hsv)

        val yStart = floor(sh * 0.08).toInt()
        val yEnd = floor(sh * 0.92).toInt()
        val ySpan = max(1, yEnd - yStart)

        val colVEdge = DoubleArray(sw)
        val colMeanV = DoubleArray(sw)
        val colBlue = DoubleArray(sw)

        for (x in 0 until sw) {
            val xm = if (x > 0) x - 1 else 0
            val xp = if (x < sw - 1) x + 1 else sw - 1
            var eCnt = 0
            var vSum = 0.0
            var bCnt = 0
            for (y in 0 until sh) {
                val ho = (y * sw + x) * 3
                val hv = hsv[ho].toInt() and 0xFF
                val sv = hsv[ho + 1].toInt() and 0xFF
                val vv = hsv[ho + 2].toInt() and 0xFF
                if (hv in 80..135 && sv >= 25) bCnt++
                if (y in yStart until yEnd) {
                    val ym = if (y > 0) y - 1 else 0
                    val yp = if (y < sh - 1) y + 1 else sh - 1
                    val gx = (gray[ym * sw + xp] + 2 * gray[y * sw + xp] + gray[yp * sw + xp]) -
                        (gray[ym * sw + xm] + 2 * gray[y * sw + xm] + gray[yp * sw + xm])
                    if (gx > 20 || gx < -20) eCnt++
                    vSum += vv
                }
            }
            colVEdge[x] = eCnt.toDouble() / ySpan
            colMeanV[x] = vSum / ySpan
            colBlue[x] = bCnt.toDouble() / sh
        }

        val pV = DoubleArray(sw + 1)
        val pB = DoubleArray(sw + 1)
        for (c in 0 until sw) {
            pV[c + 1] = pV[c] + colMeanV[c]
            pB[c + 1] = pB[c] + colBlue[c]
        }

        fun meanSlice(prefix: DoubleArray, a: Int, b: Int): Double {
            val a2 = clampInt(a, 0, sw)
            val b2 = clampInt(b, a2 + 1, sw)
            return (prefix[b2] - prefix[a2]) / max(1, b2 - a2)
        }

        fun maxEdge(a: Int, b: Int): Double {
            val a2 = clampInt(a, 0, sw - 1)
            val b2 = clampInt(b, a2 + 1, sw)
            var m = 0.0
            for (k in a2 until b2) if (colVEdge[k] > m) m = colVEdge[k]
            return m
        }

        val sizes = intArrayOf(sh, floor(sh * 0.96).toInt(), floor(sh * 0.92).toInt())
        val baseMinX = floor(sw * 0.04).toInt()
        val padR = floor(sw * 0.02).toInt()
        val rangeMinX = markers.xRange?.let { max(baseMinX, floor(it.first * scale).toInt()) } ?: baseMinX
        val rangeMaxX = markers.xRange?.let { ceil(it.second * scale).toInt() } ?: sw

        var bestScore = Double.NEGATIVE_INFINITY
        var bestSea = 0.0
        var bestRoi: IntRect? = null

        for (s in sizes) {
            val sy = (sh - s) / 2
            val minX = rangeMinX
            val maxX = min(sw - s - padR, rangeMaxX)
            if (minX > maxX) continue
            var sx = minX
            while (sx <= maxX) {
                val roiLeft = sx / scale
                val roiRight = (sx + s) / scale
                if (markers.xRange == null && markers.anchorXs.isNotEmpty()) {
                    var allInside = true
                    for (ax in markers.anchorXs) {
                        if (ax < roiLeft || ax > roiRight) {
                            allInside = false
                            break
                        }
                    }
                    if (!allInside) {
                        sx += 3; continue
                    }
                }

                val seaRatio = meanSlice(pB, sx, sx + s)
                if (seaRatio < 0.05 || seaRatio > 0.92) {
                    sx += 3; continue
                }
                val edgeL = maxEdge(sx - 2, sx + 3)
                val edgeR = maxEdge(sx + s - 2, sx + s + 3)
                val inV = meanSlice(pV, sx + 6, sx + s - 6)
                val outR = meanSlice(pV, min(sw - 1, sx + s + 2), min(sw, sx + s + 25))
                val edgeBonus = if (edgeL >= 0.60 && edgeR >= 0.40) 1.5 else 0.0
                val score =
                    2.2 * (edgeL + edgeR) +
                        0.015 * clamp(inV - outR, -20.0, 80.0) +
                        0.8 * min(0.5, seaRatio) +
                        (if (s == sh) 0.35 else 0.0) +
                        edgeBonus

                if (bestRoi == null || score > bestScore) {
                    bestScore = score
                    bestSea = seaRatio
                    bestRoi = IntRect(
                        x = roiLeft.roundToInt(),
                        y = (sy / scale).roundToInt(),
                        w = (s / scale).roundToInt(),
                        h = (s / scale).roundToInt()
                    )
                }
                sx += 3
            }
        }

        if (bestRoi == null) {
            return FullMapMeta(fallbackRoi, fallbackClose, 0.0, 0.0, false, markers)
        }
        val closeX = min(w - 32, bestRoi.x + bestRoi.w + (bestRoi.w * 0.055).roundToInt())
        val closeY = bestRoi.y + (bestRoi.w * 0.055).roundToInt()
        return FullMapMeta(
            roi = bestRoi,
            closePt = Point2i(closeX, closeY),
            score = bestScore,
            seaRatio = bestSea,
            isFullMap = true,
            markers = markers
        )
    }

    /**
     * Cloud-resistant compass digit enhancer: black digits on white background.
     * Upscales 2x when frame.height < 1000.
     */
    fun buildEnhancedCompassBitmap(frame: FrameBuffer, roi: IntRect): Bitmap {
        val r = frame.clampRect(roi)
        val cols = max(1, r.w)
        val rows = max(1, r.h)
        val n = cols * rows
        val sArr = IntArray(n)
        val vArr = IntArray(n)
        val hsv = IntArray(3)
        val rgba = frame.rgba
        val fw = frame.width

        for (dy in 0 until rows) {
            val srcRow = (r.y + dy) * fw
            val dstRow = dy * cols
            for (dx in 0 until cols) {
                val p = (srcRow + r.x + dx) * 4
                FrameBuffer.rgbToOpenCvHsv(
                    rgba[p].toInt() and 0xFF,
                    rgba[p + 1].toInt() and 0xFF,
                    rgba[p + 2].toInt() and 0xFF,
                    hsv
                )
                sArr[dstRow + dx] = hsv[1]
                vArr[dstRow + dx] = hsv[2]
            }
        }

        // Two-pass separable box blur approximating GaussianBlur with kernel ~max(9, round(H*0.015)|1)
        val blurK = max(9, (frame.height * 0.015).roundToInt() or 1)
        val half = max(2, blurK / 2)
        val blurTmp = IntArray(n)
        val blurV = IntArray(n)
        boxBlurPass(vArr, blurTmp, cols, rows, half)
        boxBlurPass(blurTmp, blurV, cols, rows, half)

        // 0 = black digit, 1 = white bg
        val isBg = BooleanArray(n)
        for (i in 0 until n) {
            val sv = sArr[i]
            val vv = vArr[i]
            val hv = max(0, vv - blurV[i])
            val isWhite = (hv > 18 && sv < 90 && vv > 145) || (vv > 235 && sv < 45 && hv > 6)
            isBg[i] = !isWhite
        }

        val pixels = IntArray(n)
        val black = 0xFF000000.toInt()
        val white = 0xFFFFFFFF.toInt()

        if (frame.height < 1000) {
            for (i in 0 until n) pixels[i] = if (isBg[i]) white else black
            val base = Bitmap.createBitmap(pixels, cols, rows, Bitmap.Config.ARGB_8888)
            val scaled = Bitmap.createScaledBitmap(base, cols * 2, rows * 2, true)
            if (scaled !== base) base.recycle()
            return scaled
        } else {
            // 2x2 morphological close on bright background (dilate then erode) matching OpenCV MORPH_RECT(2,2)
            val dil = BooleanArray(n)
            for (y in 0 until rows) {
                val y2 = min(rows - 1, y + 1)
                for (x in 0 until cols) {
                    val x2 = min(cols - 1, x + 1)
                    dil[y * cols + x] = isBg[y * cols + x] || isBg[y * cols + x2] || isBg[y2 * cols + x] || isBg[y2 * cols + x2]
                }
            }
            for (y in 0 until rows) {
                val y1 = max(0, y - 1)
                for (x in 0 until cols) {
                    val x1 = max(0, x - 1)
                    val bg = dil[y * cols + x] && dil[y * cols + x1] && dil[y1 * cols + x] && dil[y1 * cols + x1]
                    pixels[y * cols + x] = if (bg) white else black
                }
            }
            return Bitmap.createBitmap(pixels, cols, rows, Bitmap.Config.ARGB_8888)
        }
    }

    private fun boxBlurPass(src: IntArray, dst: IntArray, w: Int, h: Int, half: Int) {
        val hTmp = IntArray(w * h)
        for (y in 0 until h) {
            val rowOff = y * w
            var sum = 0
            for (x in -half..half) sum += src[rowOff + clampInt(x, 0, w - 1)]
            val win = 2 * half + 1
            for (x in 0 until w) {
                hTmp[rowOff + x] = sum / win
                val addIdx = clampInt(x + half + 1, 0, w - 1)
                val subIdx = clampInt(x - half, 0, w - 1)
                sum += src[rowOff + addIdx] - src[rowOff + subIdx]
            }
        }
        val win = 2 * half + 1
        for (x in 0 until w) {
            var sum = 0
            for (y in -half..half) sum += hTmp[clampInt(y, 0, h - 1) * w + x]
            for (y in 0 until h) {
                dst[y * w + x] = sum / win
                val addY = clampInt(y + half + 1, 0, h - 1)
                val subY = clampInt(y - half, 0, h - 1)
                sum += hTmp[addY * w + x] - hTmp[subY * w + x]
            }
        }
    }

    private val COMPASS_CARDINALS = listOf(
        "东北" to 45, "东南" to 135, "西南" to 225, "西北" to 315,
        "NE" to 45, "SE" to 135, "SW" to 225, "NW" to 315,
        "北" to 0, "东" to 90, "南" to 180, "西" to 270,
        "N" to 0, "E" to 90, "S" to 180, "W" to 270
    )
    private val COMPASS_DIGITS_REGEX = Regex("(\\d{1,3})")

    fun parseCompassToken(rawStr: String?): Int? {
        if (rawStr.isNullOrBlank()) return null
        val s = rawStr.replace(Regex("\\s+"), "").uppercase()
        for ((tok, deg) in COMPASS_CARDINALS) {
            if (s == tok) return deg
        }
        val m = COMPASS_DIGITS_REGEX.find(s)
        if (m != null) {
            val v = m.groupValues[1].toIntOrNull()
            if (v != null && v in 0..360) return v % 360
        }
        return null
    }

    private const val RING_SAMPLES = 16
    private val RING_COS = DoubleArray(RING_SAMPLES) { kotlin.math.cos(it * 2.0 * Math.PI / RING_SAMPLES) }
    private val RING_SIN = DoubleArray(RING_SAMPLES) { kotlin.math.sin(it * 2.0 * Math.PI / RING_SAMPLES) }

    /**
     * Fast symmetry/contrast circle-ring candidate detector (no OpenCV HoughCircles),
     * always appended with minimap-relative and normalized default fallback candidates.
     */
    fun detectEmoteButtonCandidates(frame: FrameBuffer, minimapLeftX: Int): List<Point2i> {
        val w = frame.width
        val h = frame.height
        val scale = HUD_SCAN_H.toDouble() / max(1, h)
        val sh = HUD_SCAN_H

        val rx0 = if (minimapLeftX >= w * 0.48) {
            max((w * 0.42).roundToInt(), minimapLeftX - (w * 0.22).roundToInt())
        } else {
            (w * 0.45).roundToInt()
        }
        val rx1 = if (minimapLeftX >= w * 0.48) {
            max(rx0 + 20, minimapLeftX - (w * 0.02).roundToInt())
        } else {
            (w * 0.70).roundToInt()
        }
        val ry0 = (h * 0.02).roundToInt()
        val ry1 = (h * 0.17).roundToInt()
        val rw = max(16, rx1 - rx0)
        val rh = max(16, ry1 - ry0)

        val srw = max(8, (rw * scale).roundToInt())
        val srh = max(8, (rh * scale).roundToInt())
        val rgb = frame.extractAreaDownscaledRgb(IntRect(rx0, ry0, rw, rh), srw, srh)
        val nPix = srw * srh
        val gray = IntArray(nPix)
        for (i in 0 until nPix) {
            val o = i * 3
            val rv = rgb[o].toInt() and 0xFF
            val gv = rgb[o + 1].toInt() and 0xFF
            val bv = rgb[o + 2].toInt() and 0xFF
            gray[i] = (77 * rv + 150 * gv + 29 * bv + 128) shr 8
        }

        // Sobel gradient magnitudes for ring-edge response
        val gMag = FloatArray(nPix)
        for (y in 1 until srh - 1) {
            for (x in 1 until srw - 1) {
                val gx = (gray[(y - 1) * srw + x + 1] + 2 * gray[y * srw + x + 1] + gray[(y + 1) * srw + x + 1]) -
                    (gray[(y - 1) * srw + x - 1] + 2 * gray[y * srw + x - 1] + gray[(y + 1) * srw + x - 1])
                val gy = (gray[(y + 1) * srw + x - 1] + 2 * gray[(y + 1) * srw + x] + gray[(y + 1) * srw + x + 1]) -
                    (gray[(y - 1) * srw + x - 1] + 2 * gray[(y - 1) * srw + x] + gray[(y - 1) * srw + x + 1])
                gMag[y * srw + x] = sqrt((gx * gx + gy * gy).toFloat())
            }
        }

        val minR = max(6, (sh * 0.022).roundToInt())
        val maxR = max(minR + 3, (sh * 0.042).roundToInt())
        val minGapFromMinimap = w * 0.060
        val scored = ArrayList<Point2i>()

        var iy = minR
        while (iy < srh - minR) {
            var ix = minR
            while (ix < srw - minR) {
                val fx = rx0 + ix / scale
                if (minimapLeftX >= w * 0.48 && (minimapLeftX - fx) < minGapFromMinimap) {
                    ix += 2; continue
                }
                val fy = ry0 + iy / scale

                var bestRingScore = 0.0
                var bestR = minR
                var rad = minR
                while (rad <= maxR) {
                    var ringSum = 0.0
                    var strongCnt = 0
                    for (k in 0 until RING_SAMPLES) {
                        val px = clampInt((ix + RING_COS[k] * rad).roundToInt(), 0, srw - 1)
                        val py = clampInt((iy + RING_SIN[k] * rad).roundToInt(), 0, srh - 1)
                        val mg = gMag[py * srw + px].toDouble()
                        ringSum += min(mg, 200.0)
                        if (mg >= 45.0) strongCnt++
                    }
                    val ringMean = ringSum / RING_SAMPLES
                    val ringVal = ringMean * (strongCnt.toDouble() / RING_SAMPLES)
                    if (ringVal > bestRingScore) {
                        bestRingScore = ringVal
                        bestR = rad
                    }
                    rad += 2
                }

                if (bestRingScore >= 22.0) {
                    val ir = max(4, bestR)
                    val xa = max(0, ix - ir)
                    val xb = min(srw - 1, ix + ir)
                    val ya = max(0, iy - ir)
                    val yb = min(srh - 1, iy + ir)
                    val pw = xb - xa + 1
                    if (pw >= 4 && yb >= ya) {
                        val half = pw / 2
                        var symSum = 0.0
                        var symCnt = 0
                        var innerSum = 0.0
                        var innerCnt = 0
                        var outerSum = 0.0
                        var outerCnt = 0
                        val rInner2 = (0.65 * ir) * (0.65 * ir)
                        val rOuter2 = (1.05 * ir) * (1.05 * ir)

                        for (py in ya..yb) {
                            val rowOff = py * srw
                            val dy = py - iy
                            for (dxOff in 0 until half) {
                                val lv = gray[rowOff + xa + dxOff]
                                val rv = gray[rowOff + xb - dxOff]
                                symSum += abs(lv - rv)
                                symCnt++
                            }
                            for (px in xa..xb) {
                                val dx = px - ix
                                val d2 = (dx * dx + dy * dy).toDouble()
                                val gv = gray[rowOff + px]
                                if (d2 <= rInner2) {
                                    innerSum += gv; innerCnt++
                                } else if (d2 <= rOuter2) {
                                    outerSum += gv; outerCnt++
                                }
                            }
                        }

                        val symScore = if (symCnt > 0) max(0.0, 1.0 - (symSum / symCnt) / 45.0) else 0.5
                        val innerMean = if (innerCnt > 0) innerSum / innerCnt else 0.0
                        val outerMean = if (outerCnt > 0) outerSum / outerCnt else 0.0
                        val centerContrast = max(0.0, (innerMean - outerMean) / 25.0)
                        val fr = bestR / scale
                        val rErr = abs(fr / h - 0.031) / 0.010
                        val yErr = abs(fy / h - 0.085) / 0.045
                        val ringBonus = min(1.0, bestRingScore / 100.0) * 0.8
                        val score = symScore * 2.2 + min(centerContrast, 1.5) + ringBonus - rErr * 0.9 - yErr * 1.2
                        scored.add(Point2i(fx.roundToInt(), fy.roundToInt(), score = score, source = "cv"))
                    }
                }
                ix += 2
            }
            iy += 2
        }

        scored.sortByDescending { it.score }

        val dedup = ArrayList<Point2i>()
        val dedupR = w * 0.03
        fun addUnique(px: Double, py: Double, src: String, score: Double = 0.0) {
            val rx = clampInt(px.roundToInt(), 10, max(10, w - 10))
            val ry = clampInt(py.roundToInt(), 10, max(10, h - 10))
            for (d in dedup) {
                if (hypot2((rx - d.x).toDouble(), (ry - d.y).toDouble()) < dedupR) return
            }
            dedup.add(Point2i(rx, ry, score = score, source = src))
        }

        val maxCv = min(2, scored.size)
        for (i in 0 until maxCv) {
            addUnique(scored[i].x.toDouble(), scored[i].y.toDouble(), scored[i].source, scored[i].score)
        }
        if (minimapLeftX >= w * 0.48) {
            addUnique(minimapLeftX - w * 0.110, h * 0.085, "minimap_rel")
        }
        addUnique(w * 0.606, h * 0.085, "default_norm")
        return dedup
    }
}
