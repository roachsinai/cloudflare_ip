package com.gfw.optimalsub.ui

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.gfw.optimalsub.OptimalSubApp
import com.gfw.optimalsub.core.AppConfig
import com.gfw.optimalsub.core.CfstResultRow
import com.gfw.optimalsub.core.LogCategory
import com.gfw.optimalsub.net.VpnStatus
import com.gfw.optimalsub.service.OptimalSubService
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class PendingOptimizeRequest(
    val forceFull: Boolean,
)

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as OptimalSubApp

    val config = app.configRepo.config
    val state = app.stateRepo.state
    val logs = app.logRepo.logs
    val network = app.networkMonitor.snapshot
    val progress = app.cfstRunner.progress
    val serverStatus = app.localSubServer.status

    private val _pendingVpnDialog = MutableStateFlow<PendingOptimizeRequest?>(null)
    val pendingVpnDialog: StateFlow<PendingOptimizeRequest?> = _pendingVpnDialog.asStateFlow()

    private val _updatingIpRanges = MutableStateFlow(false)
    val updatingIpRanges: StateFlow<Boolean> = _updatingIpRanges.asStateFlow()

    private val _waitingVpnStop = MutableStateFlow(false)
    val waitingVpnStop: StateFlow<Boolean> = _waitingVpnStop.asStateFlow()

    val isClashInstalled: Boolean
        get() = app.clashController.isInstalled()

    fun refreshNetwork() {
        app.networkMonitor.refresh()
    }

    /** 用户点击「开始优选」或「强制全量」 */
    fun requestOptimize(forceFull: Boolean) {
        app.networkMonitor.refresh()
        val net = app.networkMonitor.inspectNow()
        if (net.vpnStatus == VpnStatus.ROUTED_THROUGH_VPN) {
            _pendingVpnDialog.value = PendingOptimizeRequest(forceFull = forceFull)
            return
        }
        startOptimizeDirect(forceFull)
    }

    fun dismissVpnDialog() {
        _pendingVpnDialog.value = null
    }

    /** 弹窗选择「忽略并继续」 */
    fun confirmOptimizeIgnoreVpn() {
        val req = _pendingVpnDialog.value ?: return
        _pendingVpnDialog.value = null
        startOptimizeDirect(req.forceFull)
    }

    /** 弹窗选择「停止 Clash 并开始优选」 */
    fun stopClashAndOptimize(caller: Context) {
        val req = _pendingVpnDialog.value ?: return
        _pendingVpnDialog.value = null
        if (_waitingVpnStop.value) return

        viewModelScope.launch {
            _waitingVpnStop.value = true
            try {
                val sent = app.clashController.stopClash(caller)
                if (!sent) {
                    app.logRepo.warn(LogCategory.CLASH, "未能自动停止 Clash，请手动关闭代理后再点开始优选")
                    return@launch
                }
                app.logRepo.info(LogCategory.NETWORK, "正在等待 Clash VPN 断开（最多 6 秒）...")
                var directReady = false
                for (i in 1..12) {
                    delay(500)
                    app.networkMonitor.refresh()
                    if (app.networkMonitor.inspectNow().vpnStatus != VpnStatus.ROUTED_THROUGH_VPN) {
                        directReady = true
                        break
                    }
                }
                if (directReady) {
                    app.logRepo.success(LogCategory.NETWORK, "VPN 已断开，直连就绪，自动启动优选测速")
                    startOptimizeDirect(req.forceFull)
                } else {
                    app.logRepo.warn(LogCategory.NETWORK, "等待 6 秒后仍检测到 VPN，已取消自动测速；请确认关闭代理后重试")
                }
            } finally {
                _waitingVpnStop.value = false
            }
        }
    }

    private fun startOptimizeDirect(forceFull: Boolean) {
        OptimalSubService.startOptimize(app, forceFull = forceFull, autoStartServer = true)
    }

    fun stopOptimize() {
        OptimalSubService.stopOptimize(app)
    }

    fun setLocalServerEnabled(enabled: Boolean) {
        if (enabled) {
            OptimalSubService.startLocalServer(app)
        } else {
            OptimalSubService.stopLocalServer(app)
        }
    }

    fun startClash(caller: Context) {
        app.clashController.startClash(caller)
        scheduleNetworkRecheck()
    }

    fun stopClash(caller: Context) {
        app.clashController.stopClash(caller)
        scheduleNetworkRecheck()
    }

    fun openClash(caller: Context) {
        // 打开 Clash 更新订阅前，确保本地 /sub 服务已开启
        if (!app.localSubServer.isRunning) {
            OptimalSubService.startLocalServer(app)
        }
        app.clashController.openClashApp(caller)
    }

    fun importSubToClash(caller: Context) {
        if (!app.localSubServer.isRunning) {
            OptimalSubService.startLocalServer(app)
        }
        app.clashController.importSubscription(caller, app.configRepo.current.localSubUrl)
    }

    fun updateCloudflareIpRanges() {
        if (_updatingIpRanges.value) return
        viewModelScope.launch {
            _updatingIpRanges.value = true
            try {
                app.cfstRunner.refreshCloudflareIpList()
            } finally {
                _updatingIpRanges.value = false
            }
        }
    }

    fun pinManualBestIp(row: CfstResultRow) {
        app.stateRepo.pinManualBestIp(row)
        app.logRepo.success(LogCategory.CFST, "已手动指定当前优选 IP: ${row.ip}（延迟 ${row.latencyMs}ms，速度 ${row.speedMb}MB/s）")
    }

    fun clearSeeds() {
        app.stateRepo.clearSeeds()
        app.logRepo.info(LogCategory.SEED, "已清空种子池（下次优选将执行全量测速）")
    }

    fun clearLogs() {
        app.logRepo.clear()
    }

    fun exportLogsText(): String = app.logRepo.exportText()

    fun saveConfig(newConfig: AppConfig) {
        val oldPort = app.configRepo.current.serverPort
        val wasRunning = app.localSubServer.isRunning
        app.configRepo.save(newConfig)
        app.upstreamFetcher.invalidateCache()
        app.logRepo.success(
            LogCategory.SYSTEM,
            "配置已保存（测速端口=${newConfig.effectiveTestPort}，原IP=${newConfig.effectiveOrigIp.ifEmpty { "未解析" }}，-dn ${newConfig.downloadCount} -dt ${newConfig.downloadTimeSec}）"
        )
        if (wasRunning && oldPort != newConfig.serverPort) {
            OptimalSubService.stopLocalServer(app)
            OptimalSubService.startLocalServer(app)
        }
    }

    private fun scheduleNetworkRecheck() {
        viewModelScope.launch {
            delay(800)
            app.networkMonitor.refresh()
            delay(1200)
            app.networkMonitor.refresh()
        }
    }
}
