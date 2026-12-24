package com.easypubgm.autoeasypubgm.engine

import com.easypubgm.autoeasypubgm.engine.VisionPrimitives.clamp
import com.easypubgm.autoeasypubgm.engine.VisionPrimitives.clampInt
import com.easypubgm.autoeasypubgm.engine.VisionPrimitives.connectedComponents8
import com.easypubgm.autoeasypubgm.engine.VisionPrimitives.distanceTransformL2
import com.easypubgm.autoeasypubgm.engine.VisionPrimitives.erodeEllipse
import com.easypubgm.autoeasypubgm.engine.VisionPrimitives.hypot2
import com.easypubgm.autoeasypubgm.engine.VisionPrimitives.morphCloseEllipse
import com.easypubgm.autoeasypubgm.engine.VisionPrimitives.morphOpenEllipse
import com.easypubgm.autoeasypubgm.engine.VisionPrimitives.wrap180
import com.easypubgm.autoeasypubgm.engine.VisionPrimitives.wrap360
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

object FlightPlanner {
    private val ON = (-1).toByte()
    private val OFF = 0.toByte()

    data class MapProfile(
        val name: String,
        val vPlane: Double,
        val driftPx: Double,
        val maxGlidePx: Double,
        val vertAirTime: Double,
        val glideBaseTime: Double,
        val maxDiveGlidePx: Double = 26.0
    )

    data class FlightLineInfo(
        var pStart: Pair<Double, Double>,
        var pEnd: Pair<Double, Double>,
        var uVec: Pair<Double, Double>,
        val L: Double,
        var headingDeg: Double,
        var planePt: Pair<Double, Double>?,
        var sNow: Double,
        val edgeA: Pair<Double, Double>,
        val edgeB: Pair<Double, Double>,
        val redPx: Int
    ) {
        fun flipDirection() {
            val tmp = pStart
            pStart = pEnd
            pEnd = tmp
            uVec = Pair(-uVec.first, -uVec.second)
            headingDeg = wrap360(headingDeg + 180.0)
            sNow = planePt?.let {
                (it.first - pStart.first) * uVec.first + (it.second - pStart.second) * uVec.second
            } ?: 0.0
        }
    }

    data class OpenSeaRay(
        val thetaDeg: Double,
        val dLastLand: Double,
        val openSeaSpan: Double,
        val waterPt: Pair<Double, Double>
    )

    data class JumpPlan(
        val sNow: Double,
        val sStar: Double,
        val sEff: Double,
        val jumpPt: Pair<Int, Int>,
        val effPt: Pair<Int, Int>,
        val waterPt: Pair<Double, Double>,
        val distPx: Double,
        val effDistPx: Double,
        val clearDistPx: Double,
        val openSeaSpan: Double,
        val tWait: Double,
        val tAir: Double,
        val tTotal: Double,
        val mode: String,
        val targetHeadingDeg: Double,
        val planeHeadingDeg: Double,
        val relTurnDeg: Double,
        val vPlane: Double,
        val diveAfterSec: Double = -1.0
    )

    // ERANGEL uses maxGlidePx=48.0 (1200m, ~300m safety margin below max glide) and
    // supports B_GLIDE_THEN_DIVE (up to 26px / 650m) so near-coast jumps dive fast into sea
    // instead of floating 50s in full-glide.
    val MAP_PROFILES: Map<String, MapProfile> = linkedMapOf(
        "ERANGEL" to MapProfile("ERANGEL", 4.6, 14.0, 48.0, 24.0, 42.0, 26.0),
        "NUSA" to MapProfile("NUSA", 10.5, 30.0, 140.0, 17.0, 24.0, 45.0),
        "LIVIK" to MapProfile("LIVIK", 8.5, 24.0, 100.0, 20.0, 28.0, 36.0),
        "SANHOK" to MapProfile("SANHOK", 6.5, 18.0, 80.0, 22.0, 30.0, 32.0),
        "KARAKIN" to MapProfile("KARAKIN", 8.5, 24.0, 100.0, 20.0, 28.0, 36.0),
        "VIKENDI" to MapProfile("VIKENDI", 5.5, 16.0, 70.0, 23.0, 34.0, 28.0)
    )

    private val ERANGEL_RE = Regex("军事基地|核电站|战地医院|天文台|G港|P城|R城|Y城|Z城|S城|M城|N港|G镇|渔村|矿场|洋房|研究所|废墟|靶场|船坞|监狱|防空洞|农场")
    private val NUSA_RE = Regex("火焰村|海角镇|蓝海湾|芭蕉路|粉红沙滩|科学馆|爱心岛|溶洞")
    private val LIVIK_RE = Regex("冰港|石心城|布鲁姆斯特|物流中心|东港|温泉|伐木场|格罗努斯|米德斯坦|瀑布|螃蟹村")
    private val SANHOK_RE = Regex("天堂度假村|训练基地|派南|祭坛|采石场|一号营地|二号营地|三号营地|椰树林|塔姆帮")
    private val KARAKIN_RE = Regex("旧矿区|绿洲|黑岩镇|风车山")
    private val VIKENDI_RE = Regex("恐龙乐园|航天基地|城堡|水泥厂|双桥镇|凛冬城")

    fun detectMapProfileFromText(allText: String): MapProfile = when {
        ERANGEL_RE.containsMatchIn(allText) -> MAP_PROFILES.getValue("ERANGEL")
        NUSA_RE.containsMatchIn(allText) || (allText.contains("船厂") && allText.contains("新城")) ->
            MAP_PROFILES.getValue("NUSA")
        LIVIK_RE.containsMatchIn(allText) -> MAP_PROFILES.getValue("LIVIK")
        SANHOK_RE.containsMatchIn(allText) -> MAP_PROFILES.getValue("SANHOK")
        KARAKIN_RE.containsMatchIn(allText) -> MAP_PROFILES.getValue("KARAKIN")
        VIKENDI_RE.containsMatchIn(allText) -> MAP_PROFILES.getValue("VIKENDI")
        else -> MAP_PROFILES.getValue("ERANGEL")
    }

    private fun rgbToHsvArray(mapRgb: ByteArray, nPix: Int): ByteArray {
        val hsv = ByteArray(nPix * 3)
        val tmp = IntArray(3)
        for (i in 0 until nPix) {
            val o = i * 3
            FrameBuffer.rgbToOpenCvHsv(
                mapRgb[o].toInt() and 0xFF,
                mapRgb[o + 1].toInt() and 0xFF,
                mapRgb[o + 2].toInt() and 0xFF,
                tmp
            )
            hsv[o] = tmp[0].toByte()
            hsv[o + 1] = tmp[1].toByte()
            hsv[o + 2] = tmp[2].toByte()
        }
        return hsv
    }

    private fun maskOutMapUiOverlays(mask: ByteArray, size: Int) {
        val botY = floor(size * 0.88).toInt()
        for (y in botY until size) {
            val rowOff = y * size
            for (x in 0 until size) mask[rowOff + x] = OFF
        }
        val legW = floor(size * 0.28).toInt()
        val legY = floor(size * 0.65).toInt()
        for (y in legY until size) {
            val rowOff = y * size
            for (x in 0 until legW) mask[rowOff + x] = OFF
        }
    }

    private fun medianInt(list: MutableList<Int>): Int {
        if (list.isEmpty()) return 0
        list.sort()
        return list[list.size / 2]
    }

    fun segmentDeepWater(
        mapRgb320: ByteArray,
        size: Int = 320,
        erodeRadius: Int = 5,
        onLog: ((String) -> Unit)? = null
    ): ByteArray {
        val nPix = size * size
        val hsv = rgbToHsvArray(mapRgb320, nPix)

        val bw = max(8, floor(size * 0.05).toInt())
        val bH = ArrayList<Int>()
        val bS = ArrayList<Int>()
        val bV = ArrayList<Int>()
        for (y in 0 until size) {
            val isTopOrBot = (y < bw) || (y >= size - bw)
            val rowOff = y * size
            for (x in 0 until size) {
                if (!isTopOrBot && x >= bw && x < size - bw) continue
                val o = (rowOff + x) * 3
                val hv = hsv[o].toInt() and 0xFF
                val sv = hsv[o + 1].toInt() and 0xFF
                val vv = hsv[o + 2].toInt() and 0xFF
                if (hv in 80..135 && sv >= 25 && vv in 25..235) {
                    bH.add(hv)
                    bS.add(sv)
                    bV.add(vv)
                }
            }
        }

        var loH = 82
        var loS = 35
        var loV = 30
        var hiH = 126
        val hiS = 255
        var hiV = 180
        if (bH.size > 80) {
            val hMed = medianInt(bH)
            val sMed = medianInt(bS)
            val vMed = medianInt(bV)
            loH = max(78, hMed - 18)
            loS = max(28, sMed - 80)
            loV = max(25, vMed - 55)
            hiH = min(138, hMed + 18)
            hiV = min(235, max(135, vMed + 80))
        }

        val rawWater = ByteArray(nPix)
        for (i in 0 until nPix) {
            val o = i * 3
            val hv = hsv[o].toInt() and 0xFF
            val sv = hsv[o + 1].toInt() and 0xFF
            val vv = hsv[o + 2].toInt() and 0xFF
            if (hv in loH..hiH && sv in loS..hiS && vv in loV..hiV) {
                rawWater[i] = ON
            }
        }

        val closed = morphCloseEllipse(rawWater, size, size, 3)
        val water = morphOpenEllipse(closed, size, size, 4)

        val (labels, stats) = connectedComponents8(water, size, size)
        val seaMask = ByteArray(nPix)
        val minArea = floor(nPix * 0.012).toInt()

        if (stats.isNotEmpty()) {
            val keepIds = BooleanArray(stats.size + 1)
            var outerFound = false
            var largestId = stats[0].id
            var largestArea = -1
            for (st in stats) {
                if (st.area > largestArea) {
                    largestArea = st.area
                    largestId = st.id
                }
                val touchesBorder = st.left <= 3 || st.top <= 3 ||
                    (st.left + st.width >= size - 3) || (st.top + st.height >= size - 3)
                if (st.area >= minArea && touchesBorder) {
                    keepIds[st.id] = true
                    outerFound = true
                }
            }
            if (!outerFound && largestArea >= floor(nPix * 0.005).toInt()) {
                keepIds[largestId] = true
            }
            for (p in 0 until nPix) {
                val lbl = labels[p]
                if (lbl > 0 && keepIds[lbl]) seaMask[p] = ON
            }
        }

        var deepWater = erodeEllipse(seaMask, size, size, erodeRadius)
        var nz = countNonZero(deepWater)
        if (nz < 50) {
            deepWater = seaMask
            nz = countNonZero(deepWater)
        }
        val ratioPct = (nz.toDouble() / nPix) * 100.0
        onLog?.invoke("[MAP] sea HSV=[$loH,$loS,$loV]..[$hiH,$hiS,$hiV] deepWater=${"%.1f".format(ratioPct)}%")
        return deepWater
    }

    private fun countNonZero(mask: ByteArray): Int {
        var c = 0
        for (b in mask) if (b != OFF) c++
        return c
    }

    private fun clipInfiniteLine(
        px0: Double,
        py0: Double,
        vx: Double,
        vy: Double,
        size: Int
    ): Pair<Pair<Double, Double>, Pair<Double, Double>> {
        val pts = ArrayList<Pair<Double, Double>>(4)
        val eps = 1e-6
        val sMax = size - 1.0
        if (abs(vx) > eps) {
            for (x in doubleArrayOf(0.0, sMax)) {
                val y = py0 + ((x - px0) / vx) * vy
                if (y >= -1.0 && y <= size.toDouble()) pts.add(Pair(x, clamp(y, 0.0, sMax)))
            }
        }
        if (abs(vy) > eps) {
            for (y in doubleArrayOf(0.0, sMax)) {
                val x = px0 + ((y - py0) / vy) * vx
                if (x >= -1.0 && x <= size.toDouble()) pts.add(Pair(clamp(x, 0.0, sMax), y))
            }
        }
        if (pts.size < 2) return Pair(Pair(0.0, 0.0), Pair(sMax, sMax))
        var bestD = -1.0
        var bestPair = Pair(pts[0], pts[1])
        for (a in 0 until pts.size) {
            for (b in a + 1 until pts.size) {
                val d = hypot2(pts[a].first - pts[b].first, pts[a].second - pts[b].second)
                if (d > bestD) {
                    bestD = d
                    bestPair = Pair(pts[a], pts[b])
                }
            }
        }
        return bestPair
    }

    private fun pointToSegmentDist(
        px: Double,
        py: Double,
        ax: Double,
        ay: Double,
        bx: Double,
        by: Double
    ): Double {
        val vx = bx - ax
        val vy = by - ay
        val len2 = vx * vx + vy * vy
        if (len2 <= 1e-9) return hypot2(px - ax, py - ay)
        val t = clamp(((px - ax) * vx + (py - ay) * vy) / len2, 0.0, 1.0)
        return hypot2(px - (ax + t * vx), py - (ay + t * vy))
    }

    private fun findYellowPlaneInCorridor(
        hsv: ByteArray,
        edgeA: Pair<Double, Double>,
        edgeB: Pair<Double, Double>,
        size: Int
    ): Pair<Double, Double>? {
        val nPix = size * size
        val yellowMask = ByteArray(nPix)
        for (i in 0 until nPix) {
            val o = i * 3
            val hv = hsv[o].toInt() and 0xFF
            val sv = hsv[o + 1].toInt() and 0xFF
            val vv = hsv[o + 2].toInt() and 0xFF
            if (hv in 20..40 && sv >= 110 && vv >= 150) {
                yellowMask[i] = ON
            }
        }
        maskOutMapUiOverlays(yellowMask, size)

        val planeYellow = ByteArray(nPix)
        for (y in 0 until size) {
            val rowOff = y * size
            for (x in 0 until size) {
                val idx = rowOff + x
                if (yellowMask[idx] != OFF &&
                    pointToSegmentDist(x.toDouble(), y.toDouble(), edgeA.first, edgeA.second, edgeB.first, edgeB.second) <= 14.0
                ) {
                    planeYellow[idx] = ON
                }
            }
        }

        val (_, stats) = connectedComponents8(planeYellow, size, size)
        var best = stats.firstOrNull { it.area >= 18 }
        for (st in stats) {
            if (st.area >= 18 && (best == null || st.area > best.area)) best = st
        }
        return best?.let { Pair(it.cx, it.cy) }
    }

    private data class HoughLine(val nx: Double, val ny: Double, val rho: Double, val votes: Int)

    private const val HOUGH_THETA_COUNT = 180
    private val HOUGH_COS = DoubleArray(HOUGH_THETA_COUNT) { cos(it * PI / 180.0) }
    private val HOUGH_SIN = DoubleArray(HOUGH_THETA_COUNT) { sin(it * PI / 180.0) }

    private fun houghTopLines(
        xs: IntArray,
        ys: IntArray,
        count: Int,
        size: Int,
        minVotes: Int,
        expectedHeadingDeg: Double?
    ): List<HoughLine> {
        if (count == 0) return emptyList()
        val maxRho = ceil(hypot2(size.toDouble(), size.toDouble())).toInt() + 1
        val rhoBins = 2 * maxRho + 1
        val acc = IntArray(HOUGH_THETA_COUNT * rhoBins)

        // Subsample evenly if extremely dense to keep Hough fast (< 5ms)
        val step = if (count > 3500) max(1, count / 2500) else 1
        var pi = 0
        while (pi < count) {
            val px = xs[pi].toDouble()
            val py = ys[pi].toDouble()
            for (t in 0 until HOUGH_THETA_COUNT) {
                val r = (px * HOUGH_COS[t] + py * HOUGH_SIN[t]).roundToInt() + maxRho
                acc[t * rhoBins + r]++
            }
            pi += step
        }

        // Scale minVotes when subsampled
        val effMin = max(4, (minVotes.toDouble() / step).roundToInt())

        val allPeaks = ArrayList<HoughLine>()
        val alignedPeaks = ArrayList<HoughLine>()
        for (t in 0 until HOUGH_THETA_COUNT) {
            val tOff = t * rhoBins
            var isAligned = true
            if (expectedHeadingDeg != null) {
                // Normal angle theta matches headingDeg mod 180
                val axisErr = min(
                    abs(wrap180(t.toDouble() - expectedHeadingDeg)),
                    abs(wrap180(t.toDouble() + 180.0 - expectedHeadingDeg))
                )
                isAligned = axisErr <= 22.0
            }
            var bestR = -1
            var bestV = effMin - 1
            for (r in 0 until rhoBins) {
                val v = acc[tOff + r]
                if (v > bestV) {
                    bestV = v
                    bestR = r
                }
            }
            if (bestR >= 0) {
                val line = HoughLine(HOUGH_COS[t], HOUGH_SIN[t], (bestR - maxRho).toDouble(), bestV)
                allPeaks.add(line)
                if (isAligned) alignedPeaks.add(line)
            }
        }

        val chosen = if (expectedHeadingDeg != null && alignedPeaks.isNotEmpty()) alignedPeaks else allPeaks
        chosen.sortByDescending { it.votes }
        return chosen.take(36)
    }

    private fun extractMaskCoords(mask: ByteArray, size: Int): Triple<IntArray, IntArray, Int> {
        var total = 0
        for (b in mask) if (b != OFF) total++
        val xs = IntArray(total)
        val ys = IntArray(total)
        var k = 0
        for (y in 0 until size) {
            val rowOff = y * size
            for (x in 0 until size) {
                if (mask[rowOff + x] != OFF) {
                    xs[k] = x
                    ys[k] = y
                    k++
                }
            }
        }
        return Triple(xs, ys, total)
    }

    fun detectFlightLineAndPlane(
        mapRgb320: ByteArray,
        size: Int = 320,
        expectedHeadingDeg: Double? = null
    ): FlightLineInfo? {
        val nPix = size * size
        val hsv = rgbToHsvArray(mapRgb320, nPix)

        val redRaw = ByteArray(nPix)
        val whiteMask = ByteArray(nPix)
        for (i in 0 until nPix) {
            val o = i * 3
            val hv = hsv[o].toInt() and 0xFF
            val sv = hsv[o + 1].toInt() and 0xFF
            val vv = hsv[o + 2].toInt() and 0xFF
            if ((hv <= 12 || hv >= 166) && sv >= 75 && vv >= 75) redRaw[i] = ON
            if (sv <= 50 && vv >= 200) whiteMask[i] = ON
        }

        val redMask = redRaw.copyOf()
        maskOutMapUiOverlays(redMask, size)
        maskOutMapUiOverlays(whiteMask, size)

        val rwMask = ByteArray(nPix) { i -> if (redMask[i] != OFF || whiteMask[i] != OFF) ON else OFF }
        val (redXs, redYs, redCount) = extractMaskCoords(redMask, size)
        val (whiteXs, whiteYs, whiteCount) = extractMaskCoords(whiteMask, size)

        var candidates = if (redCount >= 35) {
            houghTopLines(redXs, redYs, redCount, size, 12, expectedHeadingDeg)
        } else {
            houghTopLines(whiteXs, whiteYs, whiteCount, size, 12, expectedHeadingDeg)
        }
        if (candidates.isEmpty()) {
            val (rwXs, rwYs, rwCount) = extractMaskCoords(rwMask, size)
            candidates = houghTopLines(rwXs, rwYs, rwCount, size, 18, expectedHeadingDeg)
        }
        if (candidates.isEmpty()) return null

        val wStep = if (whiteCount > 2000) ceil(whiteCount / 1500.0).toInt() else 1
        var bestScore = -1.0
        var bestNx = 0.0
        var bestNy = 1.0
        var bestRho = 0.0

        for (c in candidates) {
            var rInCnt = 0
            for (r in 0 until redCount) {
                if (abs(redXs[r] * c.nx + redYs[r] * c.ny - c.rho) <= 3.5) rInCnt++
            }
            var wInCnt = 0
            var wi = 0
            while (wi < whiteCount) {
                if (abs(whiteXs[wi] * c.nx + whiteYs[wi] * c.ny - c.rho) <= 3.5) wInCnt++
                wi += wStep
            }
            val estW = wInCnt * wStep
            val sc = rInCnt * 5.0 + min(estW, 500) * 1.0
            if (sc > bestScore) {
                bestScore = sc
                bestNx = c.nx
                bestNy = c.ny
                bestRho = c.rho
            }
        }

        val rOnlyX = ArrayList<Int>()
        val rOnlyY = ArrayList<Int>()
        for (ri in 0 until redCount) {
            if (abs(redXs[ri] * bestNx + redYs[ri] * bestNy - bestRho) <= 3.5) {
                rOnlyX.add(redXs[ri])
                rOnlyY.add(redYs[ri])
            }
        }
        val inX: MutableList<Int>
        val inY: MutableList<Int>
        if (rOnlyX.size >= 35) {
            inX = rOnlyX
            inY = rOnlyY
        } else {
            inX = ArrayList(rOnlyX)
            inY = ArrayList(rOnlyY)
            for (wi in 0 until whiteCount) {
                if (abs(whiteXs[wi] * bestNx + whiteYs[wi] * bestNy - bestRho) <= 3.5) {
                    inX.add(whiteXs[wi])
                    inY.add(whiteYs[wi])
                }
            }
        }
        if (inX.size < 20) return null

        var meanX = 0.0
        var meanY = 0.0
        for (k in inX.indices) {
            meanX += inX[k]
            meanY += inY[k]
        }
        meanX /= inX.size
        meanY /= inY.size

        var cxx = 0.0
        var cyy = 0.0
        var cxy = 0.0
        for (k in inX.indices) {
            val vx = inX[k] - meanX
            val vy = inY[k] - meanY
            cxx += vx * vx
            cyy += vy * vy
            cxy += vx * vy
        }
        val theta = 0.5 * atan2(2.0 * cxy, cxx - cyy)
        val ux = cos(theta)
        val uy = sin(theta)
        val fnx = -uy
        val fny = ux
        val fRho = fnx * meanX + fny * meanY

        val (edgeA, edgeB) = clipInfiniteLine(meanX, meanY, ux, uy, size)
        val planePt = findYellowPlaneInCorridor(hsv, edgeA, edgeB, size)

        // Broad white + raw red mask; only bottom button text row (y >= 0.945S) is cleared to preserve endpoints.
        val endMaskY = floor(size * 0.945).toInt()
        val endCutoff = endMaskY * size
        val allRwMask = ByteArray(nPix)
        for (i in 0 until endCutoff) {
            val o = i * 3
            val sv = hsv[o + 1].toInt() and 0xFF
            val vv = hsv[o + 2].toInt() and 0xFF
            if (redRaw[i] != OFF || (sv <= 60 && vv >= 165)) {
                allRwMask[i] = ON
            }
        }

        val projs = ArrayList<Double>()
        var pMin = 1e9
        var pMax = -1e9
        for (y in 0 until endMaskY) {
            val rowOff = y * size
            for (x in 0 until size) {
                if (allRwMask[rowOff + x] != OFF && abs(x * fnx + y * fny - fRho) <= 4.5) {
                    val pr = (x - meanX) * ux + (y - meanY) * uy
                    projs.add(pr)
                    if (pr < pMin) pMin = pr
                    if (pr > pMax) pMax = pr
                }
            }
        }
        if (projs.size < 15 || pMax - pMin < 10.0) return null

        val nBins = 80
        val hist = IntArray(nBins)
        val span = pMax - pMin
        for (pr in projs) {
            val bin = min(nBins - 1, floor(((pr - pMin) / span) * nBins).toInt())
            hist[bin]++
        }

        var bestRunS = 0
        var bestRunE = nBins - 1
        var bestLen = -1
        var runS = -1
        var gap = 0
        for (b in 0 until nBins) {
            if (hist[b] >= 4) {
                if (runS == -1) runS = b
                gap = 0
                if (b - runS > bestLen) {
                    bestLen = b - runS
                    bestRunS = runS
                    bestRunE = b
                }
            } else {
                gap++
                if (gap > 4) runS = -1
            }
        }
        val s0 = pMin + (bestRunS.toDouble() / nBins) * span
        val s1 = pMin + ((bestRunE + 1).toDouble() / nBins) * span
        val pa = Pair(meanX + ux * s0, meanY + uy * s0)
        val pb = Pair(meanX + ux * s1, meanY + uy * s1)

        var pStart = pa
        var pEnd = pb
        if (planePt != null && redCount >= 20) {
            val planeS = (planePt.first - meanX) * ux + (planePt.second - meanY) * uy
            var redAheadB = 0
            var redAheadA = 0
            for (rk in 0 until redCount) {
                val rx = redXs[rk].toDouble()
                val ry = redYs[rk].toDouble()
                if (abs(rx * fnx + ry * fny - fRho) <= 6.0) {
                    val rp = (rx - meanX) * ux + (ry - meanY) * uy
                    if (rp > planeS + 4.0) redAheadB++
                    else if (rp < planeS - 4.0) redAheadA++
                }
            }
            if (redAheadA > redAheadB) {
                pStart = pb
                pEnd = pa
            }
        }

        val length = hypot2(pEnd.first - pStart.first, pEnd.second - pStart.second)
        val dux = (pEnd.first - pStart.first) / max(1e-6, length)
        val duy = (pEnd.second - pStart.second) / max(1e-6, length)
        val headingDeg = wrap360(atan2(dux, -duy) * 180.0 / PI)
        val sNow = planePt?.let { (it.first - pStart.first) * dux + (it.second - pStart.second) * duy } ?: 0.0

        return FlightLineInfo(
            pStart = pStart,
            pEnd = pEnd,
            uVec = Pair(dux, duy),
            L = length,
            headingDeg = headingDeg,
            planePt = planePt,
            sNow = sNow,
            edgeA = edgeA,
            edgeB = edgeB,
            redPx = redCount
        )
    }

    private const val OPEN_SEA_RAY_COUNT = 72
    private val OPEN_SEA_RAY_DX = DoubleArray(OPEN_SEA_RAY_COUNT) { sin((it * 5.0) * PI / 180.0) }
    private val OPEN_SEA_RAY_DY = DoubleArray(OPEN_SEA_RAY_COUNT) { -cos((it * 5.0) * PI / 180.0) }

    fun findBestOpenSeaRay(waterMask: ByteArray, size: Int, x0: Int, y0: Int): OpenSeaRay? {
        val step = 1.5
        val valid = BooleanArray(OPEN_SEA_RAY_COUNT)
        val clearD = DoubleArray(OPEN_SEA_RAY_COUNT) { 1e9 }
        val spanD = DoubleArray(OPEN_SEA_RAY_COUNT)
        val endD = DoubleArray(OPEN_SEA_RAY_COUNT)
        var anyValid = false

        for (i in 0 until OPEN_SEA_RAY_COUNT) {
            val dx = OPEN_SEA_RAY_DX[i]
            val dy = OPEN_SEA_RAY_DY[i]
            var d = 0.0
            var dEnd = 0.0
            var dLastLand = -1.0
            var lastWater = false

            for (st in 0 until 400) {
                val ix = (x0 + dx * d).roundToInt()
                val iy = (y0 + dy * d).roundToInt()
                if (ix < 0 || ix >= size || iy < 0 || iy >= size) break
                val isWater = waterMask[iy * size + ix] != OFF
                dEnd = d
                lastWater = isWater
                if (!isWater) dLastLand = d
                d += step
            }

            if (lastWater) {
                val clr = if (dLastLand < 0.0) 0.0 else dLastLand
                val sp = dEnd - clr
                if (sp >= 4.0) {
                    valid[i] = true
                    clearD[i] = clr
                    spanD[i] = sp
                    endD[i] = dEnd
                    anyValid = true
                }
            }
        }
        if (!anyValid) return null

        val coneValid = BooleanArray(OPEN_SEA_RAY_COUNT)
        val coneClear = DoubleArray(OPEN_SEA_RAY_COUNT) { 1e9 }
        var anyCone = false
        for (j in 0 until OPEN_SEA_RAY_COUNT) {
            val jm1 = (j + OPEN_SEA_RAY_COUNT - 1) % OPEN_SEA_RAY_COUNT
            val jp1 = (j + 1) % OPEN_SEA_RAY_COUNT
            if (valid[jm1] && valid[j] && valid[jp1]) {
                coneValid[j] = true
                coneClear[j] = max(clearD[jm1], max(clearD[j], clearD[jp1]))
                anyCone = true
            }
        }

        val useValid = if (anyCone) coneValid else valid
        val useClear = if (anyCone) coneClear else clearD

        var minClr = 1e9
        for (k in 0 until OPEN_SEA_RAY_COUNT) {
            if (useValid[k] && useClear[k] < minClr) minClr = useClear[k]
        }

        var bestI = -1
        var bestWideOk = -1
        var bestWideBucket = -1e9
        var bestCapSpan = -1.0
        var bestNegClear = -1e9
        var bestRawSpan = -1.0

        for (m in 0 until OPEN_SEA_RAY_COUNT) {
            if (!useValid[m] || useClear[m] > minClr + 2.0) continue
            val mm2 = (m + OPEN_SEA_RAY_COUNT - 2) % OPEN_SEA_RAY_COUNT
            val mp2 = (m + 2) % OPEN_SEA_RAY_COUNT
            val wideOk = if (valid[mm2] && valid[mp2]) 1 else 0
            val wideClr = if (wideOk == 1) max(useClear[m], max(clearD[mm2], clearD[mp2])) else 1e9
            val wideBucket = -Math.round(min(wideClr, minClr + 12.0) / 3.0).toDouble()
            val capSpan = min(spanD[m], 45.0)
            val negClear = -clearD[m]
            val rawSpan = spanD[m]

            val better = when {
                bestI == -1 -> true
                wideOk != bestWideOk -> wideOk > bestWideOk
                wideBucket != bestWideBucket -> wideBucket > bestWideBucket
                abs(capSpan - bestCapSpan) > 1e-6 -> capSpan > bestCapSpan
                abs(negClear - bestNegClear) > 1e-6 -> negClear > bestNegClear
                else -> rawSpan > bestRawSpan
            }
            if (better) {
                bestI = m
                bestWideOk = wideOk
                bestWideBucket = wideBucket
                bestCapSpan = capSpan
                bestNegClear = negClear
                bestRawSpan = rawSpan
            }
        }
        if (bestI == -1) return null

        val bClr = clearD[bestI]
        val bSpan = spanD[bestI]
        val bEnd = endD[bestI]
        val dPt = min(bEnd, bClr + min(bSpan * 0.5, 12.0))
        val wx = clampInt((x0 + OPEN_SEA_RAY_DX[bestI] * dPt).roundToInt(), 0, size - 1).toDouble()
        val wy = clampInt((y0 + OPEN_SEA_RAY_DY[bestI] * dPt).roundToInt(), 0, size - 1).toDouble()
        return OpenSeaRay(
            thetaDeg = bestI * 5.0,
            dLastLand = bClr,
            openSeaSpan = bSpan,
            waterPt = Pair(wx, wy)
        )
    }

    internal const val GLIDE_THEN_DIVE_MIN_OPEN_SEA_PX = 18.0
    internal const val GLIDE_THEN_DIVE_SPEED_PX_PER_SEC = 1.35
    internal const val GLIDE_THEN_DIVE_SAFETY_PX = 7.0
    internal const val GLIDE_THEN_DIVE_MAX_WAIT_SEC = 10.0

    internal fun calcGlideThenDiveSec(dGlide: Double): Double =
        clamp((dGlide + GLIDE_THEN_DIVE_SAFETY_PX) / GLIDE_THEN_DIVE_SPEED_PX_PER_SEC, 4.0, 22.0)

    internal fun calcGlideThenDiveAirTime(dGlide: Double, profile: MapProfile): Double {
        val glideSec = calcGlideThenDiveSec(dGlide)
        return profile.vertAirTime + 0.55 * glideSec
    }

    internal fun estimateEarliestLeaveS(flightLength: Double, rawSNow: Double, hadLeaveBeforeMap: Boolean): Double {
        val safeRaw = max(0.0, rawSNow)
        if (hadLeaveBeforeMap) return safeRaw
        // Before LEAVE appears, pStart sits near the outer ocean edge; plane travels ~8% (up to 22px)
        // along the red line before the jump button activates.
        val minLeaveFloor = min(flightLength * 0.08, 22.0)
        return min(flightLength * 0.85, max(safeRaw, minLeaveFloor))
    }

    internal fun calcGlideAirTime(dGlide: Double, profile: MapProfile): Double {
        val maxGlide = if (profile.maxGlidePx > 0.0) profile.maxGlidePx else 60.0
        val base = if (profile.glideBaseTime > 0.0) profile.glideBaseTime else 32.0
        return if (dGlide <= maxGlide) {
            base + 0.25 * max(0.0, dGlide - 10.0)
        } else {
            base + 0.25 * max(0.0, maxGlide - 10.0) + 4.0 * (dGlide - maxGlide)
        }
    }

    fun planMinTimeWaterJump(
        deepWaterMask: ByteArray,
        size: Int,
        flInfo: FlightLineInfo,
        profile: MapProfile
    ): JumpPlan {
        val nPix = size * size
        // Invert deep water so land pixels get positive distance to nearest deep water, water gets 0f.
        val nonWater = ByteArray(nPix) { if (deepWaterMask[it] == OFF) ON else OFF }
        val distFloats = distanceTransformL2(nonWater, size, size)

        val pStart = flInfo.pStart
        val dux = flInfo.uVec.first
        val duy = flInfo.uVec.second
        val length = flInfo.L
        val sNow = max(0.0, flInfo.sNow)
        val vPlane = max(2.5, profile.vPlane)
        val driftPx = profile.driftPx
        val vertAirTime = profile.vertAirTime

        var sBegin = sNow
        val sEnd = length * 0.96
        if (sBegin >= sEnd) sBegin = max(0.0, sEnd - 4.0)

        var bestS = sBegin
        var bestSEff = min(length, sBegin + driftPx)
        var bestJumpPt = Pair(0, 0)
        var bestEffPt = Pair(0, 0)
        var bestD = 0.0
        var bestDEff = 0.0
        var bestClearDist = 0.0
        var bestOpenSpan = 0.0
        var bestTWait = 0.0
        var bestTAir = Double.POSITIVE_INFINITY
        var bestTTotal = Double.POSITIVE_INFINITY
        var bestMode = "C_FULL_GLIDE"
        var bestDiveAfterSec = -1.0
        var bestRay: OpenSeaRay? = null
        var hasBest = false

        var s = sBegin
        while (s <= sEnd) {
            val px = clampInt((pStart.first + s * dux).roundToInt(), 0, size - 1)
            val py = clampInt((pStart.second + s * duy).roundToInt(), 0, size - 1)
            val d = distFloats[py * size + px].toDouble()

            val sEff = min(length, s + driftPx)
            val ex = clampInt((pStart.first + sEff * dux).roundToInt(), 0, size - 1)
            val ey = clampInt((pStart.second + sEff * duy).roundToInt(), 0, size - 1)
            val dEff = distFloats[ey * size + ex].toDouble()

            val sEffExtra = min(length, s + driftPx * 1.35)
            val ex2 = clampInt((pStart.first + sEffExtra * dux).roundToInt(), 0, size - 1)
            val ey2 = clampInt((pStart.second + sEffExtra * duy).roundToInt(), 0, size - 1)
            val dEffExtra = distFloats[ey2 * size + ex2].toDouble()

            val tWait = max(0.0, (s - sNow) / vPlane)
            val isVert = (d == 0.0 && dEff == 0.0 && dEffExtra == 0.0)

            if (hasBest) {
                val lbDist = max(d, max(0.0, dEff - 2.0))
                val lbAir = when {
                    isVert -> vertAirTime
                    tWait <= GLIDE_THEN_DIVE_MAX_WAIT_SEC && lbDist <= profile.maxDiveGlidePx -> min(
                        calcGlideThenDiveAirTime(lbDist, profile),
                        calcGlideAirTime(lbDist, profile)
                    )
                    else -> calcGlideAirTime(lbDist, profile)
                }
                if (tWait + lbAir >= bestTTotal) {
                    s += 3.0
                    continue
                }
            }

            val effRay = findBestOpenSeaRay(deepWaterMask, size, ex, ey)
            val effClearDist = effRay?.dLastLand ?: dEff
            val openSeaSpan = effRay?.openSeaSpan ?: 0.0

            val mode: String
            val tAir: Double
            val diveAfterSec: Double
            if (isVert) {
                mode = "A_VERTICAL_DIVE"
                tAir = vertAirTime
                diveAfterSec = 0.0
            } else {
                val extraTurnDrift = if (effRay != null) {
                    (abs(wrap180(effRay.thetaDeg - flInfo.headingDeg)) / 180.0) * 6.0
                } else 0.0
                val dGlide = max(d, effClearDist + extraTurnDrift)
                val fullAir = calcGlideAirTime(dGlide, profile)
                if (effRay != null &&
                    tWait <= GLIDE_THEN_DIVE_MAX_WAIT_SEC &&
                    dGlide <= profile.maxDiveGlidePx &&
                    openSeaSpan >= GLIDE_THEN_DIVE_MIN_OPEN_SEA_PX
                ) {
                    val diveSec = calcGlideThenDiveSec(dGlide)
                    val hybridAir = calcGlideThenDiveAirTime(dGlide, profile)
                    if (hybridAir < fullAir) {
                        mode = "B_GLIDE_THEN_DIVE"
                        tAir = hybridAir
                        diveAfterSec = diveSec
                    } else {
                        mode = "C_FULL_GLIDE"
                        tAir = fullAir
                        diveAfterSec = -1.0
                    }
                } else {
                    mode = "C_FULL_GLIDE"
                    tAir = fullAir
                    diveAfterSec = -1.0
                }
            }

            val tTotal = tWait + tAir
            if (!hasBest || tTotal < bestTTotal) {
                hasBest = true
                bestS = s
                bestSEff = sEff
                bestJumpPt = Pair(px, py)
                bestEffPt = Pair(ex, ey)
                bestD = d
                bestDEff = dEff
                bestClearDist = effClearDist
                bestOpenSpan = openSeaSpan
                bestTWait = tWait
                bestTAir = tAir
                bestTTotal = tTotal
                bestMode = mode
                bestDiveAfterSec = diveAfterSec
                bestRay = effRay
            }
            s += 3.0
        }

        val waterPt: Pair<Double, Double>
        val targetHeadingDeg: Double
        if (bestRay != null) {
            waterPt = bestRay.waterPt
            targetHeadingDeg = bestRay.thetaDeg
        } else {
            val refPt = if (bestDEff > 0.0) bestEffPt else bestJumpPt
            val jx = refPt.first
            val jy = refPt.second
            var bestD2 = Long.MAX_VALUE
            var qx = jx
            var qy = jy
            if (bestD > 0.0 || bestDEff > 0.0) {
                for (wy in 0 until size) {
                    val rowOff = wy * size
                    val dy = (wy - jy).toLong()
                    val dy2 = dy * dy
                    for (wx in 0 until size) {
                        if (deepWaterMask[rowOff + wx] != OFF) {
                            val dx = (wx - jx).toLong()
                            val d2 = dx * dx + dy2
                            if (d2 < bestD2) {
                                bestD2 = d2
                                qx = wx
                                qy = wy
                            }
                        }
                    }
                }
            }
            waterPt = Pair(qx.toDouble(), qy.toDouble())
            targetHeadingDeg = if (qx == jx && qy == jy) {
                flInfo.headingDeg
            } else {
                wrap360(atan2((qx - jx).toDouble(), -(qy - jy).toDouble()) * 180.0 / PI)
            }
        }

        return JumpPlan(
            sNow = sNow,
            sStar = bestS,
            sEff = bestSEff,
            jumpPt = bestJumpPt,
            effPt = bestEffPt,
            waterPt = waterPt,
            distPx = bestD,
            effDistPx = bestDEff,
            clearDistPx = bestClearDist,
            openSeaSpan = bestOpenSpan,
            tWait = bestTWait,
            tAir = bestTAir,
            tTotal = bestTTotal,
            mode = bestMode,
            targetHeadingDeg = targetHeadingDeg,
            planeHeadingDeg = flInfo.headingDeg,
            relTurnDeg = wrap180(targetHeadingDeg - flInfo.headingDeg),
            vPlane = vPlane,
            diveAfterSec = bestDiveAfterSec
        )
    }
}
