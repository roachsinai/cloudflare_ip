package com.gfw.optimalsub.clash

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.gfw.optimalsub.core.LogCategory
import com.gfw.optimalsub.core.LogRepository
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * 与 Clash Meta for Android (com.github.metacubex.clash.meta) 的官方 ExternalControlActivity 联动。
 * 无需 Root / 无障碍权限。
 */
class ClashMetaController(
    private val context: Context,
    private val logs: LogRepository,
) {
    private val appContext = context.applicationContext

    fun isInstalled(): Boolean {
        return try {
            appContext.packageManager.getPackageInfo(PACKAGE_NAME, 0)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun startClash(caller: Context = appContext): Boolean {
        return sendControlAction(caller, ACTION_START, "启动 Clash Meta 代理")
    }

    fun stopClash(caller: Context = appContext): Boolean {
        return sendControlAction(caller, ACTION_STOP, "停止 Clash Meta 代理")
    }

    fun toggleClash(caller: Context = appContext): Boolean {
        return sendControlAction(caller, ACTION_TOGGLE, "切换 Clash Meta 代理开关")
    }

    fun openClashApp(caller: Context = appContext): Boolean {
        val intent = appContext.packageManager.getLaunchIntentForPackage(PACKAGE_NAME)
        if (intent == null) {
            logs.warn(LogCategory.CLASH, "未检测到 Clash Meta for Android ($PACKAGE_NAME)")
            return false
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            caller.startActivity(intent)
            logs.info(LogCategory.CLASH, "已打开 Clash Meta for Android")
            true
        } catch (e: Exception) {
            logs.error(LogCategory.CLASH, "打开 Clash Meta 失败: ${e.message}")
            false
        }
    }

    fun importSubscription(caller: Context = appContext, localSubUrl: String, name: String = "CF优选订阅"): Boolean {
        val encodedUrl = URLEncoder.encode(localSubUrl, StandardCharsets.UTF_8.name())
        val encodedName = URLEncoder.encode(name, StandardCharsets.UTF_8.name())
        val uri = Uri.parse("clash://install-config?url=$encodedUrl&name=$encodedName")
        val intent = Intent(Intent.ACTION_VIEW, uri).apply {
            setPackage(PACKAGE_NAME)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            caller.startActivity(intent)
            logs.success(LogCategory.CLASH, "已唤起 Clash 导入本地订阅: $localSubUrl")
            true
        } catch (e: Exception) {
            logs.error(LogCategory.CLASH, "唤起 Clash 导入订阅失败: ${e.message}")
            false
        }
    }

    private fun sendControlAction(caller: Context, action: String, desc: String): Boolean {
        if (!isInstalled()) {
            logs.warn(LogCategory.CLASH, "未安装 Clash Meta for Android，无法$desc")
            return false
        }
        val intent = Intent(action).apply {
            setPackage(PACKAGE_NAME)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            caller.startActivity(intent)
            logs.info(LogCategory.CLASH, "已发送指令: $desc")
            true
        } catch (e: Exception) {
            logs.error(LogCategory.CLASH, "${desc}失败: ${e.message}")
            false
        }
    }

    companion object {
        const val PACKAGE_NAME = "com.github.metacubex.clash.meta"
        const val ACTION_START = "com.github.metacubex.clash.meta.action.START_CLASH"
        const val ACTION_STOP = "com.github.metacubex.clash.meta.action.STOP_CLASH"
        const val ACTION_TOGGLE = "com.github.metacubex.clash.meta.action.TOGGLE_CLASH"
    }
}
