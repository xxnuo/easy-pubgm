package com.easypubgm.autoeasypubgm.ui

import android.annotation.SuppressLint
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.easypubgm.autoeasypubgm.R
import com.easypubgm.autoeasypubgm.databinding.ActivityFullscreenViewerBinding
import com.easypubgm.autoeasypubgm.service.VirtualDisplayService
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch

class FullscreenViewerActivity : AppCompatActivity() {
    private lateinit var binding: ActivityFullscreenViewerBinding
    private var barCollapsed = false

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityFullscreenViewerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        hideSystemBars()

        binding.fullscreenScreen.onTouchMapped = { action, index, ids, xs, ys ->
            VirtualDisplayService.instance?.sendTouch(action, index, ids, xs, ys)
        }

        // Draggable floating bar handle
        var downX = 0f
        var downY = 0f
        var startX = 0f
        var startY = 0f
        var moved = false
        binding.btnBarHandle.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX
                    downY = ev.rawY
                    startX = binding.floatingBar.x
                    startY = binding.floatingBar.y
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downX
                    val dy = ev.rawY - downY
                    if (!moved && (dx * dx + dy * dy > 100f)) moved = true
                    if (moved) {
                        binding.floatingBar.x = startX + dx
                        binding.floatingBar.y = startY + dy
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        barCollapsed = !barCollapsed
                        binding.barActions.visibility = if (barCollapsed) View.GONE else View.VISIBLE
                        binding.ivBarHandle.setImageResource(
                            if (barCollapsed) R.drawable.ic_expand else R.drawable.ic_collapse
                        )
                        binding.tvBarHandle.text = if (barCollapsed) "工具栏" else "收起"
                    }
                    true
                }
                else -> false
            }
        }

        binding.btnFsBack.setOnClickListener {
            VirtualDisplayService.dispatch(this, VirtualDisplayService.ACTION_SEND_BACK)
        }
        binding.btnFsPause.setOnClickListener {
            VirtualDisplayService.dispatch(this, VirtualDisplayService.ACTION_TOGGLE_PAUSE)
        }
        binding.btnFsMute.setOnClickListener {
            VirtualDisplayService.dispatch(this, VirtualDisplayService.ACTION_TOGGLE_MUTE)
        }
        binding.btnFsRelaunch.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle("确认重新拉起游戏？")
                .setMessage("将把和平精英重新切回副屏前台，正在对局中时可能短暂打断画面。")
                .setNegativeButton("取消", null)
                .setPositiveButton("确认重拉") { _, _ ->
                    VirtualDisplayService.dispatch(this, VirtualDisplayService.ACTION_RELAUNCH_GAME)
                }
                .show()
        }
        binding.btnFsExit.setOnClickListener { finish() }

        lifecycleScope.launch {
            VirtualDisplayService.state.collect { s ->
                binding.fullscreenScreen.virtualWidth = s.width
                binding.fullscreenScreen.virtualHeight = s.height
                binding.tvFsStatus.text = when {
                    s.scriptPaused -> "已暂停"
                    s.lostScore.isNotBlank() -> "${s.lostScore} · ${s.currentLevel}"
                    s.scriptStatusText.isNotBlank() -> s.scriptStatusText
                    else -> "副屏 #${s.displayId}"
                }
                binding.ivFsPause.setImageResource(
                    if (s.scriptPaused) R.drawable.ic_play else R.drawable.ic_pause
                )
                val pColor = ContextCompat.getColor(
                    this@FullscreenViewerActivity,
                    if (s.scriptPaused) R.color.accent_green else R.color.accent_amber
                )
                binding.ivFsPause.setColorFilter(pColor)
                binding.tvFsPause.setTextColor(pColor)
                binding.tvFsPause.text = if (s.scriptPaused) "恢复托管" else "暂停托管"

                binding.ivFsMute.setImageResource(
                    if (s.gameMuted) R.drawable.ic_unmute else R.drawable.ic_mute
                )
                binding.tvFsMute.text = if (s.gameMuted) "取消静音" else "静音游戏"
            }
        }
    }

    override fun onStart() {
        super.onStart()
        VirtualDisplayService.registerPreviewConsumer("fullscreen", 1080)
    }

    override fun onStop() {
        VirtualDisplayService.unregisterPreviewConsumer("fullscreen")
        super.onStop()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    private fun hideSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, binding.root)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }
}
