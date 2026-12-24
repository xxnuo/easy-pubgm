package com.easypubgm.autoeasypubgm.engine

import android.content.Context
import org.json.JSONObject

class CalibrationStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    data class NormBox(val nx: Double, val ny: Double, val nw: Double, val nh: Double)
    data class FullMapCalib(
        val nx: Double,
        val ny: Double,
        val ns: Double,
        val closeNx: Double,
        val closeNy: Double
    )
    data class JoystickCalib(
        val joyNx: Double,
        val joyNy: Double,
        val sprintNx: Double,
        val sprintNy: Double
    )
    data class CameraCalib(var pxPerDeg: Double, var turnSign: Int = 1, var samples: Int = 0)
    data class CompassCalib(var degPerPx: Double = 0.0)
    data class NormPt(val nx: Double, val ny: Double)
    data class EmoteTargetCalib(val name: String, val nx: Double, val ny: Double)

    data class CalibData(
        val version: Int = CALIB_VERSION,
        val w: Int,
        val h: Int,
        var minimap: NormBox? = null,
        var fullMap: FullMapCalib? = null,
        var joystick: JoystickCalib? = null,
        var emoteBtn: NormPt? = null,
        var emoteTarget: EmoteTargetCalib? = null,
        var leaveBtn: NormPt? = null,
        var diveBtn: NormPt? = null,
        var camera: CameraCalib = CameraCalib(w * DEFAULT_PX_PER_DEG_RATIO),
        var compass: CompassCalib = CompassCalib()
    )

    private fun keyFor(w: Int, h: Int): String = "${w}x${h}"

    private fun findReferencePxPerDeg(targetW: Int): Pair<Double, Int>? {
        val refs = listOf(3200 to 1440, 2400 to 1080, 1920 to 864, 1600 to 720)
        for ((rw, rh) in refs) {
            if (rw <= targetW) continue
            val raw = prefs.getString(keyFor(rw, rh), null) ?: continue
            val cam = try {
                JSONObject(raw).optJSONObject("camera")
            } catch (_: Exception) {
                null
            } ?: continue
            val samples = cam.optInt("samples", 0)
            val turnSign = cam.optInt("turnSign", 1)
            val pxPerDeg = cam.optDouble("pxPerDeg", 0.0)
            if (samples >= 10 && turnSign == 1 && pxPerDeg > 0.0) {
                return Pair(pxPerDeg * (targetW.toDouble() / rw), rw)
            }
        }
        return null
    }

    @Synchronized
    fun load(w: Int, h: Int): CalibData {
        val raw = prefs.getString(keyFor(w, h), null)
        if (raw != null) {
            try {
                val obj = JSONObject(raw)
                if (obj.optInt("version", -1) == CALIB_VERSION &&
                    obj.optInt("w", -1) == w &&
                    obj.optInt("h", -1) == h
                ) {
                    val data = fromJson(obj, w, h)
                    if (data.camera.turnSign < 0 || data.camera.pxPerDeg <= 0.0) {
                        val ref = findReferencePxPerDeg(w)
                        data.camera.turnSign = 1
                        data.camera.samples = 0
                        data.camera.pxPerDeg = ref?.first ?: (w * DEFAULT_PX_PER_DEG_RATIO)
                        save(data)
                    }
                    return data
                }
            } catch (_: Exception) {
                // Fall through to fresh profile
            }
        }
        val ref = findReferencePxPerDeg(w)
        val fresh = CalibData(
            w = w,
            h = h,
            camera = CameraCalib(pxPerDeg = ref?.first ?: (w * DEFAULT_PX_PER_DEG_RATIO), turnSign = 1, samples = 0)
        )
        save(fresh)
        return fresh
    }

    @Synchronized
    fun save(data: CalibData) {
        prefs.edit().putString(keyFor(data.w, data.h), toJson(data).toString()).apply()
    }

    private fun toJson(d: CalibData): JSONObject = JSONObject().apply {
        put("version", d.version)
        put("w", d.w)
        put("h", d.h)
        d.minimap?.let {
            put("minimap", JSONObject().apply {
                put("nx", it.nx); put("ny", it.ny); put("nw", it.nw); put("nh", it.nh)
            })
        }
        d.fullMap?.let {
            put("fullMap", JSONObject().apply {
                put("nx", it.nx); put("ny", it.ny); put("ns", it.ns)
                put("closeNx", it.closeNx); put("closeNy", it.closeNy)
            })
        }
        d.joystick?.let {
            put("joystick", JSONObject().apply {
                put("joyNx", it.joyNx); put("joyNy", it.joyNy)
                put("sprintNx", it.sprintNx); put("sprintNy", it.sprintNy)
            })
        }
        d.emoteBtn?.let {
            put("emoteBtn", JSONObject().apply { put("nx", it.nx); put("ny", it.ny) })
        }
        d.emoteTarget?.let {
            put("emoteTarget", JSONObject().apply {
                put("name", it.name); put("nx", it.nx); put("ny", it.ny)
            })
        }
        d.leaveBtn?.let {
            put("leaveBtn", JSONObject().apply { put("nx", it.nx); put("ny", it.ny) })
        }
        d.diveBtn?.let {
            put("diveBtn", JSONObject().apply { put("nx", it.nx); put("ny", it.ny) })
        }
        put("camera", JSONObject().apply {
            put("pxPerDeg", d.camera.pxPerDeg)
            put("turnSign", d.camera.turnSign)
            put("samples", d.camera.samples)
        })
        put("compass", JSONObject().apply {
            put("degPerPx", d.compass.degPerPx)
        })
    }

    private fun fromJson(obj: JSONObject, w: Int, h: Int): CalibData {
        val camObj = obj.optJSONObject("camera")
        val cmpObj = obj.optJSONObject("compass")
        return CalibData(
            version = obj.optInt("version", CALIB_VERSION),
            w = w,
            h = h,
            minimap = obj.optJSONObject("minimap")?.let {
                NormBox(it.getDouble("nx"), it.getDouble("ny"), it.getDouble("nw"), it.getDouble("nh"))
            },
            fullMap = obj.optJSONObject("fullMap")?.let {
                FullMapCalib(
                    it.getDouble("nx"), it.getDouble("ny"), it.getDouble("ns"),
                    it.getDouble("closeNx"), it.getDouble("closeNy")
                )
            },
            joystick = obj.optJSONObject("joystick")?.let {
                JoystickCalib(
                    it.getDouble("joyNx"), it.getDouble("joyNy"),
                    it.getDouble("sprintNx"), it.getDouble("sprintNy")
                )
            },
            emoteBtn = obj.optJSONObject("emoteBtn")?.let {
                NormPt(it.getDouble("nx"), it.getDouble("ny"))
            },
            emoteTarget = obj.optJSONObject("emoteTarget")?.let {
                EmoteTargetCalib(it.getString("name"), it.getDouble("nx"), it.getDouble("ny"))
            },
            leaveBtn = obj.optJSONObject("leaveBtn")?.let {
                NormPt(it.getDouble("nx"), it.getDouble("ny"))
            },
            diveBtn = obj.optJSONObject("diveBtn")?.let {
                NormPt(it.getDouble("nx"), it.getDouble("ny"))
            },
            camera = CameraCalib(
                pxPerDeg = camObj?.optDouble("pxPerDeg", w * DEFAULT_PX_PER_DEG_RATIO) ?: (w * DEFAULT_PX_PER_DEG_RATIO),
                turnSign = camObj?.optInt("turnSign", 1) ?: 1,
                samples = camObj?.optInt("samples", 0) ?: 0
            ),
            compass = CompassCalib(degPerPx = cmpObj?.optDouble("degPerPx", 0.0) ?: 0.0)
        )
    }

    companion object {
        const val PREF_NAME = "easy_pubgm_v2_calib"
        const val CALIB_VERSION = 2
        const val DEFAULT_PX_PER_DEG_RATIO = 0.00144
    }
}
