package com.easypubgm.autoeasypubgm.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

class VisionAndPlannerTest {
    private val ON = (-1).toByte()
    private val OFF = 0.toByte()

    @Test
    fun angleAndClampHelpers() {
        assertEquals(0.0, VisionPrimitives.wrap180(0.0), 1e-6)
        assertEquals(179.0, VisionPrimitives.wrap180(179.0), 1e-6)
        assertEquals(-179.0, VisionPrimitives.wrap180(181.0), 1e-6)
        assertEquals(-180.0, VisionPrimitives.wrap180(180.0), 1e-6)
        assertEquals(120.0, VisionPrimitives.wrap180(-600.0), 1e-6)

        assertEquals(0.0, VisionPrimitives.wrap360(360.0), 1e-6)
        assertEquals(350.0, VisionPrimitives.wrap360(-10.0), 1e-6)
        assertEquals(90.0, VisionPrimitives.wrap360(450.0), 1e-6)

        assertEquals(2.0, VisionPrimitives.clamp(1.0, 2.0, 5.0), 1e-6)
        assertEquals(5.0, VisionPrimitives.clamp(9.0, 2.0, 5.0), 1e-6)
        assertEquals(3, VisionPrimitives.clampInt(3, 1, 5))
        assertEquals(5.0, VisionPrimitives.hypot2(3.0, 4.0), 1e-6)
    }

    @Test
    fun distanceTransformMatchesBruteForce() {
        val w = 13
        val h = 11
        val mask = ByteArray(w * h) { ON }
        val zeros = listOf(0 to 0, 6 to 5, 12 to 10, 2 to 9)
        for ((zx, zy) in zeros) mask[zy * w + zx] = OFF

        val dt = VisionPrimitives.distanceTransformL2(mask, w, h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                var bestD2 = Int.MAX_VALUE
                for ((zx, zy) in zeros) {
                    val dx = x - zx
                    val dy = y - zy
                    val d2 = dx * dx + dy * dy
                    if (d2 < bestD2) bestD2 = d2
                }
                assertEquals(sqrt(bestD2.toDouble()).toFloat(), dt[y * w + x], 1e-4f)
            }
        }
    }

    @Test
    fun morphologyAndConnectedComponents() {
        val w = 24
        val h = 24
        // Morph close fills a 1px gap inside a solid square
        val gapMask = ByteArray(w * h)
        for (y in 6..16) {
            for (x in 6..16) {
                if (x != 11) gapMask[y * w + x] = ON
            }
        }
        val closed = VisionPrimitives.morphCloseEllipse(gapMask, w, h, 2)
        assertEquals(ON, closed[11 * w + 11])

        // Morph open removes an isolated 1px speck while keeping a solid disk
        val speckMask = ByteArray(w * h)
        speckMask[2 * w + 2] = ON
        for (y in 10..18) for (x in 10..18) speckMask[y * w + x] = ON
        val opened = VisionPrimitives.morphOpenEllipse(speckMask, w, h, 2)
        assertEquals(OFF, opened[2 * w + 2])
        assertEquals(ON, opened[14 * w + 14])

        // Erode preserves edge-touching region along image boundary
        val borderMask = ByteArray(w * h) { if (it < w * 8) ON else OFF }
        val eroded = VisionPrimitives.erodeEllipse(borderMask, w, h, 2)
        assertEquals(ON, eroded[0])
        assertEquals(OFF, eroded[7 * w + 10])

        // 8-connectivity merges diagonal pixels into one component
        val ccMask = ByteArray(10 * 10)
        ccMask[1 * 10 + 1] = ON
        ccMask[2 * 10 + 2] = ON
        ccMask[3 * 10 + 3] = ON
        ccMask[8 * 10 + 8] = ON
        val (labels, stats) = VisionPrimitives.connectedComponents8(ccMask, 10, 10)
        assertEquals(2, stats.size)
        assertEquals(labels[11], labels[33])
        assertEquals(3, stats[0].area)
        assertEquals(2.0, stats[0].cx, 1e-6)
        assertEquals(2.0, stats[0].cy, 1e-6)
        assertEquals(1, stats[1].area)
        assertEquals(8, stats[1].left)
    }

    @Test
    fun parseCompassTokens() {
        assertEquals(45, VisionPrimitives.parseCompassToken("东北"))
        assertEquals(135, VisionPrimitives.parseCompassToken(" se "))
        assertEquals(225, VisionPrimitives.parseCompassToken("SW"))
        assertEquals(315, VisionPrimitives.parseCompassToken("西北"))
        assertEquals(0, VisionPrimitives.parseCompassToken("N"))
        assertEquals(90, VisionPrimitives.parseCompassToken("东"))
        assertEquals(180, VisionPrimitives.parseCompassToken("180"))
        assertEquals(0, VisionPrimitives.parseCompassToken("360°"))
        assertEquals(275, VisionPrimitives.parseCompassToken("275"))
        assertNull(VisionPrimitives.parseCompassToken("361"))
        assertNull(VisionPrimitives.parseCompassToken("abc"))
        assertNull(VisionPrimitives.parseCompassToken(null))
    }

    @Test
    fun mapProfileDetectionPrioritizesErangel() {
        val erangel = FlightPlanner.detectMapProfileFromText("滑雪场 军事基地 P城")
        assertEquals("ERANGEL", erangel.name)
        assertEquals(48.0, erangel.maxGlidePx, 1e-6)
        assertEquals(26.0, erangel.maxDiveGlidePx, 1e-6)
        assertEquals("NUSA", FlightPlanner.detectMapProfileFromText("粉红沙滩 蓝海湾").name)
        assertEquals("LIVIK", FlightPlanner.detectMapProfileFromText("冰港 米德斯坦").name)
        assertEquals("SANHOK", FlightPlanner.detectMapProfileFromText("天堂度假村 派南").name)
        assertEquals("KARAKIN", FlightPlanner.detectMapProfileFromText("黑岩镇 绿洲").name)
        assertEquals("VIKENDI", FlightPlanner.detectMapProfileFromText("恐龙乐园 凛冬城").name)
    }

    private fun setRgb(rgb: ByteArray, size: Int, x: Int, y: Int, r: Int, g: Int, b: Int) {
        if (x < 0 || x >= size || y < 0 || y >= size) return
        val o = (y * size + x) * 3
        rgb[o] = r.toByte()
        rgb[o + 1] = g.toByte()
        rgb[o + 2] = b.toByte()
    }

    private fun drawThickLine(
        rgb: ByteArray,
        size: Int,
        x0: Double,
        y0: Double,
        x1: Double,
        y1: Double,
        halfWidth: Int,
        r: Int,
        g: Int,
        b: Int
    ) {
        val steps = 450
        for (i in 0..steps) {
            val t = i.toDouble() / steps
            val cx = (x0 + (x1 - x0) * t).roundToInt()
            val cy = (y0 + (y1 - y0) * t).roundToInt()
            for (dy in -halfWidth..halfWidth) {
                for (dx in -halfWidth..halfWidth) {
                    setRgb(rgb, size, cx + dx, cy + dy, r, g, b)
                }
            }
        }
    }

    private fun buildSyntheticErangelRgb(size: Int = 320): ByteArray {
        val rgb = ByteArray(size * size * 3)
        // Deep blue ocean background: RGB(28, 86, 140) -> OpenCV HSV ~ (105, 204, 140)
        for (y in 0 until size) {
            for (x in 0 until size) {
                setRgb(rgb, size, x, y, 28, 86, 140)
            }
        }
        // Main Erangel-like landmass covering interior [70..250, 65..235]
        for (y in 65..235) {
            for (x in 70..250) {
                setRgb(rgb, size, x, y, 108, 122, 82)
            }
        }
        // Inland lake [145..175, 130..160] — must NOT be kept as outer sea
        for (y in 130..160) {
            for (x in 145..175) {
                setRgb(rgb, size, x, y, 28, 86, 140)
            }
        }
        // Fake yellow UI badge inside bottom-left legend area (x<0.28S, y>=0.65S) — must be masked out
        for (y in 230..248) {
            for (x in 20..38) {
                setRgb(rgb, size, x, y, 250, 225, 30)
            }
        }
        // Flight path: horizontal-ish west->east at y=100, start=(30,100), plane=(110,100), end=(280,100)
        // Already flown white segment [30..110], unflown brick-red segment [110..280]
        drawThickLine(rgb, size, 30.0, 100.0, 110.0, 100.0, 2, 240, 240, 240)
        drawThickLine(rgb, size, 110.0, 100.0, 280.0, 100.0, 2, 195, 55, 45)
        // Bright yellow player #1 plane dot at (110, 100) radius 5
        for (dy in -5..5) {
            for (dx in -5..5) {
                if (dx * dx + dy * dy <= 25) setRgb(rgb, size, 110 + dx, 100 + dy, 255, 225, 20)
            }
        }
        return rgb
    }

    @Test
    fun syntheticErangelSegmentationFlightLineAndOpenSeaRay() {
        val size = 320
        val rgb = buildSyntheticErangelRgb(size)
        val deepWater = FlightPlanner.segmentDeepWater(rgb, size = size, erodeRadius = 5)

        // Outer sea pixel is deep water; interior land and inland lake are NOT
        assertEquals(ON, deepWater[20 * size + 20])
        assertEquals(OFF, deepWater[100 * size + 160])
        assertEquals(OFF, deepWater[145 * size + 160]) // inland lake filtered out

        val fl = FlightPlanner.detectFlightLineAndPlane(rgb, size = size)
        assertNotNull(fl)
        fl!!
        // Plane heading ~90 deg (east) because red lies to the right of yellow plane dot
        assertTrue("heading=${fl.headingDeg}", abs(VisionPrimitives.wrap180(fl.headingDeg - 90.0)) < 5.0)
        assertNotNull(fl.planePt)
        assertTrue("planeX=${fl.planePt!!.first}", abs(fl.planePt!!.first - 110.0) < 6.0)
        assertTrue("planeY=${fl.planePt!!.second}", abs(fl.planePt!!.second - 100.0) < 6.0)
        assertTrue("sNow=${fl.sNow}", fl.sNow > 50.0)

        // Flip direction verification
        val origHdg = fl.headingDeg
        fl.flipDirection()
        assertEquals(180.0, abs(VisionPrimitives.wrap180(fl.headingDeg - origHdg)), 1e-4)
        fl.flipDirection()

        // Ray from (110, 100) should point north (0 deg) directly to open sea (~40px north vs >135px south)
        val ray = FlightPlanner.findBestOpenSeaRay(deepWater, size, 110, 100)
        assertNotNull(ray)
        ray!!
        assertTrue("rayDeg=${ray.thetaDeg}", abs(VisionPrimitives.wrap180(ray.thetaDeg - 0.0)) <= 10.0)
        assertTrue("openSeaSpan=${ray.openSeaSpan}", ray.openSeaSpan > 30.0)
    }

    @Test
    fun jumpPlannerVerticalDiveAndFullGlideWithErangelCap() {
        val size = 320
        val erangel = FlightPlanner.MAP_PROFILES.getValue("ERANGEL")
        assertEquals(48.0, erangel.maxGlidePx, 1e-6)

        // Case 1: A_VERTICAL_DIVE when flight path starts and drifts over deep water
        val allWater = ByteArray(size * size) { ON }
        val flWater = FlightPlanner.FlightLineInfo(
            pStart = Pair(20.0, 40.0),
            pEnd = Pair(280.0, 40.0),
            uVec = Pair(1.0, 0.0),
            L = 260.0,
            headingDeg = 90.0,
            planePt = Pair(50.0, 40.0),
            sNow = 30.0,
            edgeA = Pair(0.0, 40.0),
            edgeB = Pair(319.0, 40.0),
            redPx = 200
        )
        val vertPlan = FlightPlanner.planMinTimeWaterJump(allWater, size, flWater, erangel)
        assertEquals("A_VERTICAL_DIVE", vertPlan.mode)
        assertEquals(30.0, vertPlan.sStar, 1e-6)
        assertEquals(0.0, vertPlan.diveAfterSec, 1e-6)
        assertEquals(24.0, vertPlan.tAir, 1e-6)
        assertEquals(24.0, vertPlan.tTotal, 1e-6)

        // Case 2: C_FULL_GLIDE across a land strip beyond maxDiveGlidePx=26px
        val deepWater = ByteArray(size * size) { ON }
        for (y in 80..240) {
            for (x in 0 until size) {
                deepWater[y * size + x] = OFF
            }
        }
        // Flight line travels west->east inside northern edge of land strip at y=112 (32px from sea)
        val flCoast = FlightPlanner.FlightLineInfo(
            pStart = Pair(20.0, 112.0),
            pEnd = Pair(280.0, 112.0),
            uVec = Pair(1.0, 0.0),
            L = 260.0,
            headingDeg = 90.0,
            planePt = Pair(40.0, 112.0),
            sNow = 20.0,
            edgeA = Pair(0.0, 112.0),
            edgeB = Pair(319.0, 112.0),
            redPx = 220
        )
        val glidePlan = FlightPlanner.planMinTimeWaterJump(deepWater, size, flCoast, erangel)
        assertEquals("C_FULL_GLIDE", glidePlan.mode)
        assertEquals(-1.0, glidePlan.diveAfterSec, 1e-6)
        assertTrue("target=${glidePlan.targetHeadingDeg}", abs(VisionPrimitives.wrap180(glidePlan.targetHeadingDeg - 0.0)) <= 15.0)

        val expectedExtra = (abs(VisionPrimitives.wrap180(glidePlan.targetHeadingDeg - 90.0)) / 180.0) * 6.0
        val expectedDGlide = maxOf(glidePlan.distPx, glidePlan.clearDistPx + expectedExtra)
        val expectedTAir = FlightPlanner.calcGlideAirTime(expectedDGlide, erangel)
        assertEquals(expectedTAir, glidePlan.tAir, 1e-6)
        assertTrue(glidePlan.tAir > erangel.glideBaseTime)

        // Verify steep penalty beyond ERANGEL maxGlidePx=48.0
        val t48 = FlightPlanner.calcGlideAirTime(48.0, erangel)
        val t52 = FlightPlanner.calcGlideAirTime(52.0, erangel)
        assertEquals(16.0, t52 - t48, 1e-6) // 4.0 * (52 - 48)
    }

    @Test
    fun glideThenDiveSelectedForNearCoastAndFallsBackWhenNarrowSea() {
        val size = 320
        val erangel = FlightPlanner.MAP_PROFILES.getValue("ERANGEL")

        // Wide open sea on top [0..79], land [80..240]
        val wideSea = ByteArray(size * size) { ON }
        for (y in 80..240) {
            for (x in 0 until size) wideSea[y * size + x] = OFF
        }
        // Flight line at y=94 (14px from deep sea, openSeaSpan ~80px >= 18px) -> B_GLIDE_THEN_DIVE
        val flNear = FlightPlanner.FlightLineInfo(
            pStart = Pair(20.0, 94.0),
            pEnd = Pair(280.0, 94.0),
            uVec = Pair(1.0, 0.0),
            L = 260.0,
            headingDeg = 90.0,
            planePt = Pair(40.0, 94.0),
            sNow = 20.0,
            edgeA = Pair(0.0, 94.0),
            edgeB = Pair(319.0, 94.0),
            redPx = 220
        )
        val hybridPlan = FlightPlanner.planMinTimeWaterJump(wideSea, size, flNear, erangel)
        assertEquals("B_GLIDE_THEN_DIVE", hybridPlan.mode)
        assertTrue("diveAfter=${hybridPlan.diveAfterSec}", hybridPlan.diveAfterSec in 12.0..22.0)
        assertTrue("hybrid tAir=${hybridPlan.tAir} should beat full glide", hybridPlan.tAir < erangel.glideBaseTime)

        // Long wait (>10s) must NOT select B_GLIDE_THEN_DIVE due to open-loop vPlane drift risk
        val farCoast = ByteArray(size * size) { OFF }
        for (y in 0..79) {
            for (x in 140 until size) farCoast[y * size + x] = ON
        }
        val flLongWait = FlightPlanner.FlightLineInfo(
            pStart = Pair(20.0, 94.0),
            pEnd = Pair(280.0, 94.0),
            uVec = Pair(1.0, 0.0),
            L = 260.0,
            headingDeg = 90.0,
            planePt = Pair(20.0, 94.0),
            sNow = 0.0,
            edgeA = Pair(0.0, 94.0),
            edgeB = Pair(319.0, 94.0),
            redPx = 220
        )
        val longWaitPlan = FlightPlanner.planMinTimeWaterJump(farCoast, size, flLongWait, erangel)
        assertTrue("tWait=${longWaitPlan.tWait} should be >10s", longWaitPlan.tWait > 10.0)
        assertEquals("C_FULL_GLIDE", longWaitPlan.mode)
        assertEquals(-1.0, longWaitPlan.diveAfterSec, 1e-6)

        // Land-check thresholds must sit safely past open-parachute glide times
        assertEquals(38_000L, NativeBotEngine.landCheckThresholdMs("A_VERTICAL_DIVE"))
        assertEquals(52_000L, NativeBotEngine.landCheckThresholdMs("B_GLIDE_THEN_DIVE"))
        assertEquals(62_000L, NativeBotEngine.landCheckThresholdMs("C_FULL_GLIDE"))
        assertEquals(62_000L, NativeBotEngine.landCheckThresholdMs(null))

        // Narrow sea strip only [0..10] (openSeaSpan <= 11px < 18px) -> must NOT dive early, fallback C_FULL_GLIDE
        val narrowSea = ByteArray(size * size) { OFF }
        for (y in 0..10) {
            for (x in 0 until size) narrowSea[y * size + x] = ON
        }
        val flNarrow = FlightPlanner.FlightLineInfo(
            pStart = Pair(20.0, 22.0),
            pEnd = Pair(280.0, 22.0),
            uVec = Pair(1.0, 0.0),
            L = 260.0,
            headingDeg = 90.0,
            planePt = Pair(40.0, 22.0),
            sNow = 20.0,
            edgeA = Pair(0.0, 22.0),
            edgeB = Pair(319.0, 22.0),
            redPx = 220
        )
        val narrowPlan = FlightPlanner.planMinTimeWaterJump(narrowSea, size, flNarrow, erangel)
        assertEquals("C_FULL_GLIDE", narrowPlan.mode)
        assertEquals(-1.0, narrowPlan.diveAfterSec, 1e-6)
    }

    @Test
    fun earliestLeaveEstimateAndWaitCompensation() {
        // Pre-leave map capture shifts search start past the no-jump edge segment
        assertEquals(22.0, FlightPlanner.estimateEarliestLeaveS(275.0, 0.0, false), 1e-6)
        assertEquals(30.0, FlightPlanner.estimateEarliestLeaveS(275.0, 30.0, false), 1e-6)
        assertEquals(16.0, FlightPlanner.estimateEarliestLeaveS(200.0, 0.0, false), 1e-6)
        assertEquals(5.0, FlightPlanner.estimateEarliestLeaveS(275.0, 5.0, true), 1e-6)

        val samplePlan = FlightPlanner.JumpPlan(
            sNow = 22.0,
            sStar = 68.0,
            sEff = 82.0,
            jumpPt = 0 to 0,
            effPt = 0 to 0,
            waterPt = 0.0 to 0.0,
            distPx = 10.0,
            effDistPx = 10.0,
            clearDistPx = 10.0,
            openSeaSpan = 40.0,
            tWait = 10.0,
            tAir = 32.0,
            tTotal = 42.0,
            mode = "B_GLIDE_THEN_DIVE",
            targetHeadingDeg = 90.0,
            planeHeadingDeg = 90.0,
            relTurnDeg = 0.0,
            vPlane = 4.6,
            diveAfterSec = 11.0
        )
        // Pre-leave: wait distance is sStar - sNow = 46px / 4.6 = 10000ms (not 68/4.6 = 14783ms!)
        assertEquals(10_000L, NativeBotEngine.computeWaitAfterLeaveMs(samplePlan, false, 3_000L))
        // Post-leave: deducts 2000ms elapsed since map capture -> 8000ms remaining
        assertEquals(8_000L, NativeBotEngine.computeWaitAfterLeaveMs(samplePlan, true, 2_000L))
        // Small remaining distance (<= 6px) jumps immediately
        assertEquals(0L, NativeBotEngine.computeWaitAfterLeaveMs(samplePlan.copy(sStar = 27.0), false, 0L))
    }

    @Test
    fun sampleRoiLumaAndMeanAbsDiff() {
        val w = 160
        val h = 80
        val rgbaA = ByteArray(w * h * 4) { 60.toByte() }
        val rgbaB = rgbaA.copyOf()
        val roi = IntRect(10, 10, 80, 40)

        val fbA = FrameBuffer(w, h, rgbaA)
        val fbB = FrameBuffer(w, h, rgbaB)
        val sigA = fbA.sampleRoiLuma(roi)
        val sigB = fbB.sampleRoiLuma(roi)
        assertEquals(128, sigA.size)
        assertEquals(0.0, FrameBuffer.meanAbsDiff(sigA, sigB), 1e-9)

        // Modify a visible patch inside the ROI
        for (y in 12 until 38) {
            for (x in 15 until 55) {
                val off = (y * w + x) * 4
                rgbaB[off] = 220.toByte()
                rgbaB[off + 1] = 220.toByte()
                rgbaB[off + 2] = 220.toByte()
            }
        }
        val sigB2 = fbB.sampleRoiLuma(roi)
        assertTrue(FrameBuffer.meanAbsDiff(sigA, sigB2) > 2.2)
    }

    @Test
    fun parseMatchScoreAndRankLevel() {
        val sw = 1280
        val sh = 576
        fun box(label: String, x: Int, y: Int, w: Int = 80, h: Int = 24) =
            OcrBox(label, 0.99f, x, y, x + w, y + h)

        // Single-line, total+delta, and Unicode minus
        assertEquals(-25, NativeBotEngine.parseMatchScore(listOf(box("总积分 -25", 100, 100)), sw, sh))
        assertEquals(-22, NativeBotEngine.parseMatchScore(listOf(box("总积分 2450 (-22)", 100, 100)), sw, sh))
        assertEquals(-18, NativeBotEngine.parseMatchScore(listOf(box("总积分 −18", 100, 100)), sw, sh))
        assertEquals(12, NativeBotEngine.parseMatchScore(listOf(box("总积分 +12", 100, 100)), sw, sh))

        // Split-box with decoy 排名分 (-9) closer to decoy than 总积分 (-25)
        val splitDecoy = listOf(
            box("总积分", 180, 200, w = 80),
            box("排名分", 320, 200, w = 80),
            box("-9", 320, 232, w = 50),
            box("-25", 180, 232, w = 50),
        )
        assertEquals(-25, NativeBotEngine.parseMatchScore(splitDecoy, sw, sh))

        // Rank level formats
        assertEquals("铂金II", NativeBotEngine.parseRankLevel(listOf(box("坚韧铂金 II", 500, 320)), sw, sh))
        assertEquals("黄金IV", NativeBotEngine.parseRankLevel(listOf(box("英勇黄金lV", 500, 320)), sw, sh))
        assertEquals(
            "星钻III",
            NativeBotEngine.parseRankLevel(listOf(box("不朽星钻", 500, 320, w = 90), box("Ⅲ", 595, 320, w = 30)), sw, sh)
        )
        assertEquals("铂金II", NativeBotEngine.parseRankLevel(listOf(box("铂金2", 500, 320)), sw, sh))
        assertEquals("王牌3星", NativeBotEngine.parseRankLevel(listOf(box("超级王牌 3星", 500, 320)), sw, sh))
        assertEquals("战神", NativeBotEngine.parseRankLevel(listOf(box("无敌战神", 500, 320)), sw, sh))
    }

    @Test
    fun topLeftHudBoxRejectsEmbeddedLivestreamRemain() {
        assertTrue(NativeBotEngine.isTopLeftHudBox(OcrBox("剩余 98", 0.99f, 70, 12, 120, 32), 1280, 576))
        assertTrue(NativeBotEngine.isTopLeftHudBox(OcrBox("人数 90", 0.99f, 85, 16, 135, 36), 1280, 576))
        assertFalse(NativeBotEngine.isTopLeftHudBox(OcrBox("剩余 21", 0.99f, 328, 108, 366, 124), 1280, 576))
    }

    @Test
    fun chatOrAssistantDetectionMatchesStrongAndComboSignals() {
        fun box(label: String) = OcrBox(label, 0.95f, 100, 100, 220, 130)

        assertTrue(NativeBotEngine.isChatOrAssistantScreen(listOf(box("吉事通"))))
        assertTrue(NativeBotEngine.isChatOrAssistantScreen(listOf(box("按住说话"))))
        assertTrue(NativeBotEngine.isChatOrAssistantScreen(listOf(box("清空对话"))))
        assertTrue(NativeBotEngine.isChatOrAssistantScreen(listOf(box("智能助手"))))
        assertTrue(NativeBotEngine.isChatOrAssistantScreen(listOf(box("吉莉"), box("发送"))))
        assertTrue(NativeBotEngine.isChatOrAssistantScreen(listOf(box("机器人"), box("聊天"))))

        assertFalse(NativeBotEngine.isChatOrAssistantScreen(listOf(box("开始游戏"), box("经典海岛"))))
        assertFalse(NativeBotEngine.isChatOrAssistantScreen(listOf(box("继续"), box("返回大厅"))))
        assertFalse(NativeBotEngine.isChatOrAssistantScreen(listOf(box("换一换"), box("立即前往"))))
    }

    @Test
    fun progressiveEscapeRotatesStrategiesAndSkipsBackAfterExitPrompt() {
        assertEquals(NativeBotEngine.EscapeAction.TOP_RIGHT_CLOSE_X, NativeBotEngine.selectEscapeAction(0, false))
        assertEquals(NativeBotEngine.EscapeAction.SEND_BACK, NativeBotEngine.selectEscapeAction(1, false))
        assertEquals(NativeBotEngine.EscapeAction.TOP_LEFT_BACK, NativeBotEngine.selectEscapeAction(2, false))
        assertEquals(NativeBotEngine.EscapeAction.BOTTOM_CANCEL_OR_EDGE, NativeBotEngine.selectEscapeAction(3, false))
        assertEquals(NativeBotEngine.EscapeAction.DOUBLE_BACK_OR_CORNER_X, NativeBotEngine.selectEscapeAction(4, false))
        assertEquals(NativeBotEngine.EscapeAction.STANDARD_CLOSE_X, NativeBotEngine.selectEscapeAction(5, false))

        // Once BACK triggered an exit-game modal, round 1 switches to TOP_LEFT_BACK instead of looping on BACK
        assertEquals(NativeBotEngine.EscapeAction.TOP_LEFT_BACK, NativeBotEngine.selectEscapeAction(1, true))
        assertEquals(NativeBotEngine.EscapeAction.TOP_LEFT_BACK, NativeBotEngine.selectEscapeAction(7, true))
    }

    @Test
    fun blackRoomDurationFormattingAndHudBounds() {
        assertEquals("0m00s", NativeBotEngine.formatDurationShort(0L))
        assertEquals("0m45s", NativeBotEngine.formatDurationShort(45_000L))
        assertEquals("12m05s", NativeBotEngine.formatDurationShort(725_000L))
        assertEquals("1h05m", NativeBotEngine.formatDurationShort(3_900_000L))

        // Top-left 小黑屋 badge next to 和平精英 at ~0.24W must be accepted, while livestream overlay below is rejected
        assertTrue(NativeBotEngine.isTopLeftHudBox(OcrBox("小黑屋", 0.98f, 280, 12, 330, 32), 1280, 576))
        assertFalse(NativeBotEngine.isTopLeftHudBox(OcrBox("剩余 21", 0.99f, 328, 108, 366, 124), 1280, 576))

        // Black-room info modal text detection
        assertTrue(NativeBotEngine.isBlackRoomInfoModal(listOf(OcrBox("小黑屋说明", 0.99f, 420, 150, 560, 180))))
        assertTrue(NativeBotEngine.isBlackRoomInfoModal(listOf(OcrBox("因多次违规，已被移入小黑屋", 0.98f, 420, 200, 700, 225))))
        assertTrue(NativeBotEngine.isBlackRoomInfoModal(listOf(OcrBox("不计算积分和战绩", 0.97f, 420, 260, 620, 285))))
        assertFalse(NativeBotEngine.isBlackRoomInfoModal(listOf(OcrBox("小黑屋", 0.99f, 280, 12, 330, 32))))
    }
}
