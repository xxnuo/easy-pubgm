package com.easypubgm.autoeasypubgm.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.easypubgm.autoeasypubgm.AppConfig
import com.easypubgm.autoeasypubgm.backend.PrivilegeHelper

class BootRestoreReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        val cfg = AppConfig(context)
        if (!cfg.isAudioMutedDirty()) return

        val pending = goAsync()
        Thread({
            try {
                if (PrivilegeHelper.restoreGameAudioRootBlocking(AppConfig.PUBGM_PKG)) {
                    cfg.setAudioMutedDirty(false)
                }
            } finally {
                pending.finish()
            }
        }, "ae-boot-audio-restore").start()
    }
}
