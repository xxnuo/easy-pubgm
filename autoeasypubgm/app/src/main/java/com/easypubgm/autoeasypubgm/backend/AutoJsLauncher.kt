package com.easypubgm.autoeasypubgm.backend

import android.content.Context
import android.content.pm.PackageManager
import com.easypubgm.autoeasypubgm.AppConfig

object AutoJsLauncher {
    fun queryRapidOcrServices(context: Context): List<String> {
        return runCatching {
            val info = context.packageManager.getPackageInfo(
                AppConfig.RAPIDOCR_PKG,
                PackageManager.GET_SERVICES
            )
            info.services?.mapNotNull { it.name }.orEmpty()
        }.getOrDefault(emptyList())
    }

    fun prepareAndLaunch(
        context: Context,
        daemon: DaemonClient,
        targetScriptPath: String,
        onLog: (String) -> Unit
    ) {
        val (exists, size) = daemon.fileExists(targetScriptPath)
        if (!exists) {
            throw IllegalStateException("找不到目标脚本: $targetScriptPath")
        }
        onLog("已校验脚本 ($size bytes): $targetScriptPath")

        // Headless whitelist & wake RapidOCR without foreground stealing
        val svcs = queryRapidOcrServices(context)
        daemon.wakeOcr(AppConfig.AUTOJS_PKG, AppConfig.RAPIDOCR_PKG, svcs)
        onLog("已预置 AutoJS6 & RapidOCR 后台白名单 (svcs=${svcs.size})")

        // Launch AutoJS6 script directly (auto-detects loopback virtual display bridge)
        val lr = daemon.startAutoJs(targetScriptPath, "view_file")
        if (lr.status != DaemonClient.STATUS_OK) {
            onLog("RunIntentActivity view_file 失败(${lr.body})，尝试带 extra 模式")
            val lr2 = daemon.startAutoJs(targetScriptPath, "run_intent_extra")
            if (lr2.status != DaemonClient.STATUS_OK) {
                throw IllegalStateException("启动 AutoJS6 脚本失败: ${lr2.body}")
            }
        }
        onLog("已发送 AutoJS6 启动指令: $targetScriptPath")
    }
}
