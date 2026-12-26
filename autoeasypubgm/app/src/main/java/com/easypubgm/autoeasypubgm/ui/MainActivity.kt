package com.easypubgm.autoeasypubgm.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.easypubgm.autoeasypubgm.AppConfig
import com.easypubgm.autoeasypubgm.BotMode
import com.easypubgm.autoeasypubgm.PrivilegeMode
import com.easypubgm.autoeasypubgm.R
import com.easypubgm.autoeasypubgm.ResolutionPreset
import com.easypubgm.autoeasypubgm.TouchBackend
import com.easypubgm.autoeasypubgm.backend.PrivilegeHelper
import com.easypubgm.autoeasypubgm.databinding.ActivityMainBinding
import com.easypubgm.autoeasypubgm.service.BotAccessibilityService
import com.easypubgm.autoeasypubgm.service.SessionUiState
import com.easypubgm.autoeasypubgm.service.VirtualDisplayService
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.switchmaterial.SwitchMaterial
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku

class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding
    private lateinit var config: AppConfig
    private var logsExpanded = false

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {}

    private val shizukuPermListener = Shizuku.OnRequestPermissionResultListener { _, grantResult ->
        val ok = grantResult == PackageManager.PERMISSION_GRANTED
        Toast.makeText(this, if (ok) "Shizuku 已授权" else "Shizuku 授权被拒绝", Toast.LENGTH_SHORT).show()
        refreshPrivilegeBadge()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val sysBars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(sysBars.left, sysBars.top, sysBars.right, sysBars.bottom)
            insets
        }
        config = AppConfig(this)

        runCatching { Shizuku.addRequestPermissionResultListener(shizukuPermListener) }
        requestNotificationPermissionIfNeeded()
        setupListeners()
        observeState()
        refreshPrivilegeBadge()
        autoRestoreDirtyAudioIfNeeded()
    }

    override fun onStart() {
        super.onStart()
        VirtualDisplayService.registerPreviewConsumer("main", 800)
    }

    override fun onStop() {
        VirtualDisplayService.unregisterPreviewConsumer("main")
        super.onStop()
    }

    override fun onDestroy() {
        runCatching { Shizuku.removeRequestPermissionResultListener(shizukuPermListener) }
        super.onDestroy()
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun setupListeners() {
        binding.btnSettings.setOnClickListener { showSettingsDialog() }
        binding.tvPrivilegeBadge.setOnClickListener { showSettingsDialog() }
        binding.tvProfileSummary.setOnClickListener { showSettingsDialog() }

        binding.previewView.onTouchMapped = { action, index, ids, xs, ys ->
            VirtualDisplayService.instance?.sendTouch(action, index, ids, xs, ys)
        }

        val openFullscreen = View.OnClickListener {
            if (!VirtualDisplayService.state.value.vdRunning) {
                Toast.makeText(this, "请先启动后台挂机", Toast.LENGTH_SHORT).show()
                return@OnClickListener
            }
            startActivity(Intent(this, FullscreenViewerActivity::class.java))
        }
        binding.btnFullscreen.setOnClickListener(openFullscreen)
        binding.btnEnterFullscreen.setOnClickListener(openFullscreen)

        binding.btnPrimaryToggle.setOnClickListener {
            val s = VirtualDisplayService.state.value
            if (s.vdRunning) {
                confirmAction(
                    title = "确认停止挂机？",
                    message = "将停止自动托管、销毁后台虚拟屏，并自动恢复游戏声音、CPU 调度与后台白名单。",
                    positiveText = "确认停止"
                ) {
                    VirtualDisplayService.dispatch(this, VirtualDisplayService.ACTION_STOP_ALL)
                }
            } else {
                VirtualDisplayService.dispatch(this, VirtualDisplayService.ACTION_START_ALL)
            }
        }

        binding.btnScriptToggle.setOnClickListener {
            val s = VirtualDisplayService.state.value
            if (!s.vdRunning) {
                VirtualDisplayService.dispatch(this, VirtualDisplayService.ACTION_START_ALL)
            } else if (s.botRunning) {
                confirmAction(
                    title = "确认停止自动托管？",
                    message = "将停止自动脚本，虚拟副屏和游戏会继续保留在后台运行。",
                    positiveText = "停止托管"
                ) {
                    VirtualDisplayService.dispatch(this, VirtualDisplayService.ACTION_STOP_SCRIPT)
                }
            } else {
                VirtualDisplayService.dispatch(this, VirtualDisplayService.ACTION_START_SCRIPT)
            }
        }

        binding.btnPauseToggle.setOnClickListener {
            VirtualDisplayService.dispatch(this, VirtualDisplayService.ACTION_TOGGLE_PAUSE)
        }

        binding.btnRelaunchGame.setOnClickListener {
            confirmAction(
                title = "确认重新拉起游戏？",
                message = "将把和平精英重新切回副屏前台，正在对局中时可能短暂打断画面。",
                positiveText = "确认重拉"
            ) {
                VirtualDisplayService.dispatch(this, VirtualDisplayService.ACTION_RELAUNCH_GAME)
            }
        }

        binding.btnMuteToggle.setOnClickListener {
            VirtualDisplayService.dispatch(this, VirtualDisplayService.ACTION_TOGGLE_MUTE)
        }

        binding.btnSendBack.setOnClickListener {
            VirtualDisplayService.dispatch(this, VirtualDisplayService.ACTION_SEND_BACK)
        }

        binding.btnToggleLogs.setOnClickListener {
            logsExpanded = !logsExpanded
            binding.scrollLogs.visibility = if (logsExpanded) View.VISIBLE else View.GONE
            binding.tvLogToggleHint.text = if (logsExpanded) "收起" else "展开"
        }
    }

    private fun observeState() {
        lifecycleScope.launch {
            VirtualDisplayService.state.collect { renderState(it) }
        }
    }

    private fun renderState(s: SessionUiState) {
        binding.previewView.virtualWidth = s.width
        binding.previewView.virtualHeight = s.height
        binding.previewView.touchEnabled = s.vdRunning

        binding.tvPreviewPlaceholder.visibility = if (s.vdRunning) View.GONE else View.VISIBLE
        binding.btnFullscreen.visibility = if (s.vdRunning) View.VISIBLE else View.GONE
        binding.tvMetaInfo.text = if (s.vdRunning) {
            "副屏 #${s.displayId} · ${s.width}×${s.height}"
        } else {
            "待机"
        }

        binding.btnPrimaryToggle.isEnabled = !s.busy
        if (s.vdRunning) {
            binding.btnPrimaryToggle.text = if (s.busy) "正在停止..." else "停止挂机并关闭副屏"
            binding.btnPrimaryToggle.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.accent_red))
            binding.btnPrimaryToggle.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
        } else {
            binding.btnPrimaryToggle.text = if (s.busy) "正在启动..." else "启动后台挂机"
            binding.btnPrimaryToggle.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.accent_green))
            binding.btnPrimaryToggle.setTextColor(ContextCompat.getColor(this, R.color.bg_root))
        }

        val controlsEnabled = s.vdRunning && !s.busy
        binding.btnEnterFullscreen.isEnabled = controlsEnabled
        binding.btnScriptToggle.isEnabled = controlsEnabled
        binding.btnPauseToggle.isEnabled = controlsEnabled
        binding.btnRelaunchGame.isEnabled = controlsEnabled
        binding.btnMuteToggle.isEnabled = controlsEnabled
        binding.btnSendBack.isEnabled = controlsEnabled

        binding.btnScriptToggle.text = if (s.botRunning) "停止托管" else "启动托管"
        binding.btnScriptToggle.setIconResource(
            if (s.botRunning) R.drawable.ic_close else R.drawable.ic_play
        )
        binding.btnScriptToggle.iconTint = ColorStateList.valueOf(
            ContextCompat.getColor(this, if (s.botRunning) R.color.accent_red else R.color.accent_green)
        )

        binding.btnPauseToggle.text = if (s.scriptPaused) "恢复托管" else "暂停托管"
        binding.btnPauseToggle.setIconResource(
            if (s.scriptPaused) R.drawable.ic_play else R.drawable.ic_pause
        )
        binding.btnPauseToggle.iconTint = ColorStateList.valueOf(
            ContextCompat.getColor(this, if (s.scriptPaused) R.color.accent_green else R.color.accent_amber)
        )

        binding.btnMuteToggle.text = if (s.gameMuted) "恢复声音" else "静音游戏"
        binding.btnMuteToggle.setIconResource(
            if (s.gameMuted) R.drawable.ic_unmute else R.drawable.ic_mute
        )

        when {
            !s.vdRunning && s.errorText.isNotBlank() -> {
                binding.tvScriptBadge.text = "异常"
                binding.tvScriptBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_red))
                binding.tvScriptStatus.text = s.errorText
            }
            s.scriptPaused -> {
                binding.tvScriptBadge.text = "已暂停"
                binding.tvScriptBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_amber))
            }
            s.botRunning -> {
                binding.tvScriptBadge.text = "运行中"
                binding.tvScriptBadge.setTextColor(ContextCompat.getColor(this, R.color.accent_green))
            }
            else -> {
                binding.tvScriptBadge.text = "待机"
                binding.tvScriptBadge.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            }
        }

        binding.tvScoreSummary.text = if (s.lostScore.isNotBlank()) {
            "${s.lostScore} · ${s.currentLevel}"
        } else {
            ""
        }
        if (s.scriptStatusText.isNotBlank()) {
            binding.tvScriptStatus.text = s.scriptStatusText
        } else if (s.vdRunning) {
            binding.tvScriptStatus.text = "可直接点击画面操作"
        } else {
            binding.tvScriptStatus.text = "可在预览画面直接点击操作"
        }

        binding.tvLogs.text = s.logs.joinToString("\n")
        if (logsExpanded) {
            binding.scrollLogs.post { binding.scrollLogs.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun autoRestoreDirtyAudioIfNeeded() {
        if (VirtualDisplayService.state.value.vdRunning || !config.isAudioMutedDirty()) return
        lifecycleScope.launch {
            val res = PrivilegeHelper.restoreGameAudioDirect(
                this@MainActivity,
                AppConfig.PUBGM_PKG,
                config.load().privilegeMode
            )
            if (res.isSuccess) {
                config.setAudioMutedDirty(false)
                Toast.makeText(
                    this@MainActivity,
                    "已自动恢复上次异常退出遗留的游戏声音",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun confirmAction(
        title: String,
        message: String,
        positiveText: String,
        onConfirm: () -> Unit
    ) {
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setMessage(message)
            .setNegativeButton("取消", null)
            .setPositiveButton(positiveText) { _, _ -> onConfirm() }
            .show()
    }

    private fun refreshProfileSummary() {
        val c = config.load()
        val parts = mutableListOf(
            c.botMode.shortLabel,
            "${c.resolution.width}×${c.resolution.height} ${c.fps.toInt()}fps"
        )
        parts.add(c.touchBackend.shortLabel)
        parts.add(if (c.muteGameAudio) "独立音量静音" else "保留游戏声音")
        parts.add(if (c.throttleGameCpu) "低功耗限频" else "不限频")
        binding.tvProfileSummary.text = parts.joinToString(" · ")
    }

    private fun refreshPrivilegeBadge() {
        refreshProfileSummary()
        lifecycleScope.launch {
            val avail = withContext(Dispatchers.IO) { PrivilegeHelper.checkAvailability() }
            binding.tvPrivilegeBadge.text = when {
                avail.rootAvailable && avail.shizukuGranted -> "Root · Shizuku 已就绪"
                avail.rootAvailable -> "Root 可用"
                avail.shizukuGranted -> "Shizuku 已授权"
                else -> "未授权，点此设置"
            }
        }
    }

    private fun showSettingsDialog() {
        val current = config.load()
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_settings, null)

        val rgPriv = view.findViewById<RadioGroup>(R.id.rgPrivilege)
        when (current.privilegeMode) {
            PrivilegeMode.AUTO -> rgPriv.check(R.id.rbPrivAuto)
            PrivilegeMode.SHIZUKU -> rgPriv.check(R.id.rbPrivShizuku)
            PrivilegeMode.ROOT -> rgPriv.check(R.id.rbPrivRoot)
        }

        val tvShizuku = view.findViewById<TextView>(R.id.tvShizukuState)
        val btnShizuku = view.findViewById<View>(R.id.btnRequestShizuku)
        lifecycleScope.launch {
            val avail = withContext(Dispatchers.IO) { PrivilegeHelper.checkAvailability() }
            tvShizuku.text = when {
                !avail.shizukuRunning -> "Shizuku 未运行（免 Root 需启动）"
                avail.shizukuGranted -> "Shizuku 已授权 (UID ${avail.shizukuUid})"
                else -> "Shizuku 运行中，点击右侧授权"
            }
            btnShizuku.isEnabled = avail.shizukuRunning && !avail.shizukuGranted
        }
        btnShizuku.setOnClickListener {
            val req = PrivilegeHelper.requestShizukuPermission()
            if (!req) Toast.makeText(this, "Shizuku 服务未运行", Toast.LENGTH_SHORT).show()
        }

        val rgTouch = view.findViewById<RadioGroup>(R.id.rgTouchBackend)
        when (current.touchBackend) {
            TouchBackend.AUTO -> rgTouch.check(R.id.rbTouchAuto)
            TouchBackend.UINPUT -> rgTouch.check(R.id.rbTouchUinput)
            TouchBackend.A11Y -> rgTouch.check(R.id.rbTouchA11y)
            TouchBackend.INJECT -> rgTouch.check(R.id.rbTouchInject)
        }
        val tvA11y = view.findViewById<TextView>(R.id.tvA11yState)
        val btnOpenA11y = view.findViewById<View>(R.id.btnOpenA11y)
        tvA11y.text = if (BotAccessibilityService.isConnected()) {
            "无障碍触控服务已连接"
        } else {
            "无障碍触控未开启（选无障碍或 Shizuku 时开启）"
        }
        btnOpenA11y.setOnClickListener {
            runCatching {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }.onFailure {
                Toast.makeText(this, "无法打开无障碍设置页", Toast.LENGTH_SHORT).show()
            }
        }

        val rgRes = view.findViewById<RadioGroup>(R.id.rgResolution)
        when (current.resolution.id) {
            ResolutionPreset.ID_ULTRA_POWER_SAVE -> rgRes.check(R.id.rbRes1280)
            "1600x720" -> rgRes.check(R.id.rbRes1600)
            ResolutionPreset.ID_AUTO_POWER_SAVE, "1920x864" -> rgRes.check(R.id.rbRes1920)
            "2400x1080" -> rgRes.check(R.id.rbRes2400)
            "3200x1440" -> rgRes.check(R.id.rbRes3200)
            else -> rgRes.check(R.id.rbRes1280)
        }

        val btnRestoreAudio = view.findViewById<View>(R.id.btnRestoreAudio)
        btnRestoreAudio.setOnClickListener {
            btnRestoreAudio.isEnabled = false
            lifecycleScope.launch {
                val daemonRes = VirtualDisplayService.instance?.restoreAudioIfRunning()
                val res = daemonRes ?: PrivilegeHelper.restoreGameAudioDirect(
                    this@MainActivity,
                    AppConfig.PUBGM_PKG,
                    config.load().privilegeMode
                )
                btnRestoreAudio.isEnabled = true
                if (res.isSuccess) {
                    config.setAudioMutedDirty(false)
                    Toast.makeText(this@MainActivity, "游戏声音已恢复 (${res.getOrNull()})", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this@MainActivity, "恢复失败: ${res.exceptionOrNull()?.message}", Toast.LENGTH_LONG).show()
                }
            }
        }

        val rgBotMode = view.findViewById<RadioGroup>(R.id.rgBotMode)
        when (current.botMode) {
            BotMode.DROP_SCORE -> rgBotMode.check(R.id.rbModeDropScore)
            BotMode.BLACK_ROOM -> rgBotMode.check(R.id.rbModeBlackRoom)
        }

        val swMute = view.findViewById<SwitchMaterial>(R.id.swMuteAudio).apply { isChecked = current.muteGameAudio }
        val swAutoBot = view.findViewById<SwitchMaterial>(R.id.swAutoStartScript).apply { isChecked = current.autoStartBot }
        val swAutoPause = view.findViewById<SwitchMaterial>(R.id.swAutoPauseTouch).apply { isChecked = current.autoPauseOnManualTouch }
        val swSpawnEmote = view.findViewById<SwitchMaterial>(R.id.swSpawnEmote).apply { isChecked = current.spawnEmoteEnabled }
        val swAutoLobbySetup = view.findViewById<SwitchMaterial>(R.id.swAutoLobbySetup).apply { isChecked = current.autoLobbySetupEnabled }
        val swThrottleGameCpu = view.findViewById<SwitchMaterial>(R.id.swThrottleGameCpu).apply { isChecked = current.throttleGameCpu }

        MaterialAlertDialogBuilder(this)
            .setTitle("设置")
            .setView(view)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存") { _, _ ->
                val chosenMode = when (rgBotMode.checkedRadioButtonId) {
                    R.id.rbModeBlackRoom -> BotMode.BLACK_ROOM
                    else -> BotMode.DROP_SCORE
                }
                val privMode = when (rgPriv.checkedRadioButtonId) {
                    R.id.rbPrivShizuku -> PrivilegeMode.SHIZUKU
                    R.id.rbPrivRoot -> PrivilegeMode.ROOT
                    else -> PrivilegeMode.AUTO
                }
                val chosenTouch = when (rgTouch.checkedRadioButtonId) {
                    R.id.rbTouchUinput -> TouchBackend.UINPUT
                    R.id.rbTouchA11y -> TouchBackend.A11Y
                    R.id.rbTouchInject -> TouchBackend.INJECT
                    else -> TouchBackend.AUTO
                }
                val resId = when (rgRes.checkedRadioButtonId) {
                    R.id.rbRes1280 -> ResolutionPreset.ID_ULTRA_POWER_SAVE
                    R.id.rbRes1600 -> "1600x720"
                    R.id.rbRes1920 -> ResolutionPreset.ID_AUTO_POWER_SAVE
                    R.id.rbRes2400 -> "2400x1080"
                    R.id.rbRes3200 -> "3200x1440"
                    else -> ResolutionPreset.ID_ULTRA_POWER_SAVE
                }
                val chosenRes = ResolutionPreset.fromId(resId)
                val needRestart = VirtualDisplayService.state.value.vdRunning &&
                    (privMode != current.privilegeMode || chosenRes.id != current.resolution.id)
                val modeChanged = chosenMode != current.botMode
                val touchChanged = chosenTouch != current.touchBackend
                config.save(
                    current.copy(
                        privilegeMode = privMode,
                        resolution = chosenRes,
                        fps = chosenRes.defaultFps,
                        muteGameAudio = swMute.isChecked,
                        autoStartBot = swAutoBot.isChecked,
                        autoPauseOnManualTouch = swAutoPause.isChecked,
                        spawnEmoteEnabled = swSpawnEmote.isChecked,
                        autoLobbySetupEnabled = swAutoLobbySetup.isChecked,
                        throttleGameCpu = swThrottleGameCpu.isChecked,
                        botMode = chosenMode,
                        touchBackend = chosenTouch
                    )
                )
                if (touchChanged) {
                    VirtualDisplayService.instance?.onTouchBackendChanged(chosenTouch)
                }
                if (modeChanged) {
                    VirtualDisplayService.instance?.onBotModeChanged(chosenMode)
                }
                refreshPrivilegeBadge()
                Toast.makeText(
                    this,
                    when {
                        needRestart -> "设置已保存，重启虚拟屏后生效"
                        modeChanged && VirtualDisplayService.state.value.botRunning -> "已切换至${chosenMode.shortLabel}并重启托管"
                        else -> "设置已保存"
                    },
                    Toast.LENGTH_SHORT
                ).show()
            }
            .show()
    }
}
