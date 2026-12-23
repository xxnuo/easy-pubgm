package com.easypubgm.autoeasypubgm

import android.content.Context

enum class PrivilegeMode(val value: String, val label: String) {
    AUTO("auto", "自动（优先 Shizuku，回退 Root）"),
    ROOT("root", "仅 Root (UID 0)"),
    SHIZUKU("shizuku", "仅 Shizuku (免 Root)");

    companion object {
        fun fromValue(v: String?): PrivilegeMode =
            entries.firstOrNull { it.value == v } ?: AUTO
    }
}

enum class TouchBackend(val value: String, val label: String) {
    A11Y("a11y", "无障碍跨屏手势（推荐，与 V2 同源）"),
    INJECT("inject", "系统注入（免开启 AutoJS6 无障碍）");

    companion object {
        fun fromValue(v: String?): TouchBackend =
            entries.firstOrNull { it.value == v } ?: A11Y
    }
}

data class ResolutionPreset(
    val id: String,
    val label: String,
    val width: Int,
    val height: Int,
    val dpi: Int,
    val defaultFps: Float = 20f
) {
    companion object {
        const val ID_AUTO_POWER_SAVE = "auto_power_save"

        val ALL = listOf(
            ResolutionPreset(
                ID_AUTO_POWER_SAVE,
                "自动省电（1920×864 @ 336dpi / 20fps，推荐）",
                1920, 864, 336, 20f
            ),
            ResolutionPreset("1600x720", "1600×720 @ 280dpi / 20fps（极限省电）", 1600, 720, 280, 20f),
            ResolutionPreset("2400x1080", "2400×1080 @ 420dpi / 30fps（高清）", 2400, 1080, 420, 30f),
            ResolutionPreset("3200x1440", "3200×1440 @ 560dpi / 30fps（原屏高分）", 3200, 1440, 560, 30f)
        )

        fun fromId(id: String?): ResolutionPreset = when (id) {
            "1920x864", ID_AUTO_POWER_SAVE, null, "" -> ALL.first()
            else -> ALL.firstOrNull { it.id == id } ?: ALL.first()
        }
    }
}

data class AppSettings(
    val privilegeMode: PrivilegeMode,
    val touchBackend: TouchBackend,
    val resolution: ResolutionPreset,
    val fps: Float,
    val muteGameAudio: Boolean,
    val autoStartScript: Boolean,
    val autoPauseOnManualTouch: Boolean,
    val targetScriptPath: String
)

class AppConfig(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): AppSettings {
        val preset = ResolutionPreset.fromId(
            prefs.getString(KEY_RESOLUTION, ResolutionPreset.ID_AUTO_POWER_SAVE)
        )
        return AppSettings(
            privilegeMode = PrivilegeMode.fromValue(prefs.getString(KEY_PRIVILEGE_MODE, PrivilegeMode.AUTO.value)),
            touchBackend = TouchBackend.fromValue(prefs.getString(KEY_TOUCH_BACKEND, TouchBackend.A11Y.value)),
            resolution = preset,
            fps = preset.defaultFps,
            muteGameAudio = prefs.getBoolean(KEY_MUTE_AUDIO, true),
            autoStartScript = prefs.getBoolean(KEY_AUTO_START_SCRIPT, true),
            autoPauseOnManualTouch = prefs.getBoolean(KEY_AUTO_PAUSE_TOUCH, true),
            targetScriptPath = prefs.getString(KEY_TARGET_SCRIPT, DEFAULT_SCRIPT_PATH)
                ?.takeIf { it.isNotBlank() } ?: DEFAULT_SCRIPT_PATH
        )
    }

    fun save(settings: AppSettings) {
        prefs.edit()
            .putString(KEY_PRIVILEGE_MODE, settings.privilegeMode.value)
            .putString(KEY_TOUCH_BACKEND, settings.touchBackend.value)
            .putString(KEY_RESOLUTION, settings.resolution.id)
            .putFloat(KEY_FPS, settings.resolution.defaultFps)
            .putBoolean(KEY_MUTE_AUDIO, settings.muteGameAudio)
            .putBoolean(KEY_AUTO_START_SCRIPT, settings.autoStartScript)
            .putBoolean(KEY_AUTO_PAUSE_TOUCH, settings.autoPauseOnManualTouch)
            .putString(KEY_TARGET_SCRIPT, settings.targetScriptPath.trim())
            .apply()
    }

    fun isAudioMutedDirty(): Boolean = prefs.getBoolean(KEY_AUDIO_MUTED_DIRTY, false)

    fun setAudioMutedDirty(dirty: Boolean) {
        prefs.edit().putBoolean(KEY_AUDIO_MUTED_DIRTY, dirty).commit()
    }

    companion object {
        private const val PREFS_NAME = "autoeasypubgm_prefs"
        private const val KEY_PRIVILEGE_MODE = "privilege_mode"
        private const val KEY_TOUCH_BACKEND = "touch_backend"
        private const val KEY_RESOLUTION = "resolution"
        private const val KEY_FPS = "fps"
        private const val KEY_MUTE_AUDIO = "mute_audio"
        private const val KEY_AUTO_START_SCRIPT = "auto_start_script"
        private const val KEY_AUTO_PAUSE_TOUCH = "auto_pause_touch"
        private const val KEY_TARGET_SCRIPT = "target_script_path"
        private const val KEY_AUDIO_MUTED_DIRTY = "audio_muted_dirty"

        const val PUBGM_PKG = "com.tencent.tmgp.pubgmhd"
        const val PUBGM_ACTIVITY = "com.epicgames.ue4.GameActivity"
        const val PUBGM_COMPONENT = "$PUBGM_PKG/$PUBGM_ACTIVITY"
        const val AUTOJS_PKG = "org.autojs.autojs6"
        const val RAPIDOCR_PKG = "io.github.supermonster003.autojs6.plugin.rapidocr.ppocrv6"
        const val DEFAULT_SCRIPT_PATH = "/storage/emulated/0/Documents/脚本/easypubgmv2.js"
        const val RUNNER_SCRIPT_NAME = "easypubgmv2_vd_runner.js"
        const val BRIDGE_PORT = 28765
    }
}
