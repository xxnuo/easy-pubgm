package com.easypubgm.autoeasypubgm.backend

import android.content.Context
import android.content.pm.PackageManager
import com.easypubgm.autoeasypubgm.AppConfig
import java.io.File

object AutoJsLauncher {
    fun getRunnerPathFor(targetScriptPath: String): String {
        val parent = File(targetScriptPath).parent ?: "/storage/emulated/0/Documents/脚本"
        return "$parent/${AppConfig.RUNNER_SCRIPT_NAME}"
    }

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
        onLog("已校验原版脚本 ($size bytes): $targetScriptPath")

        // Write runner shell with embedded target path replacement
        val template = context.assets.open(AppConfig.RUNNER_SCRIPT_NAME).bufferedReader().use { it.readText() }
        val runnerSrc = template.replace("__TARGET_SCRIPT_PATH__", targetScriptPath.replace("\\", "\\\\").replace("'", "\\'"))
        val runnerPath = getRunnerPathFor(targetScriptPath)

        val wr = daemon.writeFile(runnerPath, runnerSrc.toByteArray(Charsets.UTF_8))
        if (wr.status != DaemonClient.STATUS_OK) {
            throw IllegalStateException("写入运行壳失败: ${wr.body}")
        }
        onLog("已同步运行壳: $runnerPath")

        // Headless whitelist & wake RapidOCR without foreground stealing
        val svcs = queryRapidOcrServices(context)
        daemon.wakeOcr(AppConfig.AUTOJS_PKG, AppConfig.RAPIDOCR_PKG, svcs)
        onLog("已预置 AutoJS6 & RapidOCR 后台白名单 (svcs=${svcs.size})")

        // Launch AutoJS6 runner
        val lr = daemon.startAutoJs(runnerPath, "view_file")
        if (lr.status != DaemonClient.STATUS_OK) {
            onLog("RunIntentActivity view_file 失败(${lr.body})，尝试带 extra 模式")
            val lr2 = daemon.startAutoJs(runnerPath, "run_intent_extra")
            if (lr2.status != DaemonClient.STATUS_OK) {
                throw IllegalStateException("启动 AutoJS6 脚本失败: ${lr2.body}")
            }
        }
        onLog("已发送 AutoJS6 启动指令: $runnerPath")
    }
}
