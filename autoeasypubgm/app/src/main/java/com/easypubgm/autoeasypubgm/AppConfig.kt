package com.easypubgm.autoeasypubgm

import android.content.Context

enum class BotMode(val value: String, val label: String, val shortLabel: String) {
    DROP_SCORE("drop_score", "常规掉分（海岛速沉降段）", "掉分模式"),
    BLACK_ROOM("black_room", "小黑屋刷时长（局内活跃移动）", "小黑屋模式");

    companion object {
        fun fromValue(v: String?): BotMode =
            entries.firstOrNull { it.value == v } ?: DROP_SCORE
    }
}

enum class PrivilegeMode(val value: String, val label: String) {
    AUTO("auto", "自动（优先 Shizuku，回退 Root）"),
    ROOT("root", "仅 Root (UID 0)"),
    SHIZUKU("shizuku", "仅 Shizuku (免 Root)");

    companion object {
        fun fromValue(v: String?): PrivilegeMode =
            entries.firstOrNull { it.value == v } ?: AUTO
    }
}

enum class TouchBackend(val value: String, val label: String, val shortLabel: String) {
    AUTO("auto", "自动（Root 优先 uinput，否则无障碍，最后回退注入）", "自动触控"),
    UINPUT("uinput", "内核 uinput 硬件虚拟屏（仅 Root，推荐）", "uinput"),
    A11Y("a11y", "系统无障碍手势（免 Root，需开无障碍）", "无障碍"),
    INJECT("inject", "IInputManager 注入（兜底兼容）", "传统注入");

    companion object {
        fun fromValue(v: String?): TouchBackend =
            entries.firstOrNull { it.value == v } ?: AUTO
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
        const val ID_ULTRA_POWER_SAVE = "1280x576"
        const val ID_AUTO_POWER_SAVE = "auto_power_save"

        val ALL = listOf(
            ResolutionPreset(
                ID_ULTRA_POWER_SAVE,
                "超低占用（1280×576 @ 224dpi / 8fps，推荐挂机）",
                1280, 576, 224, 8f
            ),
            ResolutionPreset("1600x720", "1600×720 @ 280dpi / 12fps（省电清晰）", 1600, 720, 280, 12f),
            ResolutionPreset(
                ID_AUTO_POWER_SAVE,
                "1920×864 @ 336dpi / 15fps（均衡）",
                1920, 864, 336, 15f
            ),
            ResolutionPreset("2400x1080", "2400×1080 @ 420dpi / 30fps（高清）", 2400, 1080, 420, 30f),
            ResolutionPreset("3200x1440", "3200×1440 @ 560dpi / 30fps（原屏高分）", 3200, 1440, 560, 30f)
        )

        fun fromId(id: String?): ResolutionPreset = when (id) {
            null, "" -> ALL.first()
            "1920x864", ID_AUTO_POWER_SAVE -> ALL.first { it.id == ID_AUTO_POWER_SAVE }
            else -> ALL.firstOrNull { it.id == id } ?: ALL.first()
        }
    }
}

data class AppSettings(
    val privilegeMode: PrivilegeMode,
    val resolution: ResolutionPreset,
    val fps: Float,
    val muteGameAudio: Boolean,
    val autoStartBot: Boolean,
    val autoPauseOnManualTouch: Boolean,
    val spawnEmoteEnabled: Boolean = true,
    val autoLobbySetupEnabled: Boolean = true,
    val throttleGameCpu: Boolean = false,
    val botMode: BotMode = BotMode.DROP_SCORE,
    val touchBackend: TouchBackend = TouchBackend.AUTO
)

class AppConfig(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): AppSettings {
        val preset = ResolutionPreset.fromId(
            prefs.getString(KEY_RESOLUTION, ResolutionPreset.ID_ULTRA_POWER_SAVE)
        )
        return AppSettings(
            privilegeMode = PrivilegeMode.fromValue(prefs.getString(KEY_PRIVILEGE_MODE, PrivilegeMode.AUTO.value)),
            resolution = preset,
            fps = preset.defaultFps,
            muteGameAudio = prefs.getBoolean(KEY_MUTE_AUDIO, true),
            autoStartBot = prefs.getBoolean(KEY_AUTO_START_SCRIPT, true),
            autoPauseOnManualTouch = prefs.getBoolean(KEY_AUTO_PAUSE_TOUCH, true),
            spawnEmoteEnabled = prefs.getBoolean(KEY_SPAWN_EMOTE_ENABLED, true),
            autoLobbySetupEnabled = prefs.getBoolean(KEY_AUTO_LOBBY_SETUP_ENABLED, true),
            throttleGameCpu = prefs.getBoolean(KEY_THROTTLE_GAME_CPU, false),
            botMode = BotMode.fromValue(prefs.getString(KEY_BOT_MODE, BotMode.DROP_SCORE.value)),
            touchBackend = TouchBackend.fromValue(prefs.getString(KEY_TOUCH_BACKEND, TouchBackend.AUTO.value))
        )
    }

    fun save(settings: AppSettings) {
        prefs.edit()
            .putString(KEY_PRIVILEGE_MODE, settings.privilegeMode.value)
            .putString(KEY_RESOLUTION, settings.resolution.id)
            .putFloat(KEY_FPS, settings.resolution.defaultFps)
            .putBoolean(KEY_MUTE_AUDIO, settings.muteGameAudio)
            .putBoolean(KEY_AUTO_START_SCRIPT, settings.autoStartBot)
            .putBoolean(KEY_AUTO_PAUSE_TOUCH, settings.autoPauseOnManualTouch)
            .putBoolean(KEY_SPAWN_EMOTE_ENABLED, settings.spawnEmoteEnabled)
            .putBoolean(KEY_AUTO_LOBBY_SETUP_ENABLED, settings.autoLobbySetupEnabled)
            .putBoolean(KEY_THROTTLE_GAME_CPU, settings.throttleGameCpu)
            .putString(KEY_BOT_MODE, settings.botMode.value)
            .putString(KEY_TOUCH_BACKEND, settings.touchBackend.value)
            .apply()
    }

    fun isAudioMutedDirty(): Boolean = prefs.getBoolean(KEY_AUDIO_MUTED_DIRTY, false)

    fun setAudioMutedDirty(dirty: Boolean) {
        prefs.edit().putBoolean(KEY_AUDIO_MUTED_DIRTY, dirty).commit()
    }

    companion object {
        private const val PREFS_NAME = "autoeasypubgm_prefs"
        private const val KEY_PRIVILEGE_MODE = "privilege_mode"
        private const val KEY_RESOLUTION = "resolution"
        private const val KEY_FPS = "fps"
        private const val KEY_MUTE_AUDIO = "mute_audio"
        // Keep legacy key name so existing user preference migrates cleanly.
        private const val KEY_AUTO_START_SCRIPT = "auto_start_script"
        private const val KEY_AUTO_PAUSE_TOUCH = "auto_pause_touch"
        private const val KEY_SPAWN_EMOTE_ENABLED = "spawn_emote_enabled"
        private const val KEY_AUTO_LOBBY_SETUP_ENABLED = "auto_lobby_setup_enabled"
        private const val KEY_THROTTLE_GAME_CPU = "throttle_game_cpu"
        private const val KEY_BOT_MODE = "bot_mode"
        private const val KEY_TOUCH_BACKEND = "touch_backend_v2"
        private const val KEY_AUDIO_MUTED_DIRTY = "audio_muted_dirty"

        const val PUBGM_PKG = "com.tencent.tmgp.pubgmhd"
        const val PUBGM_ACTIVITY = "com.epicgames.ue4.GameActivity"
        const val PUBGM_COMPONENT = "$PUBGM_PKG/$PUBGM_ACTIVITY"
    }
}
