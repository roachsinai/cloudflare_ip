package com.gfw.optimalsub.ui

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.gfw.optimalsub.OptimalSubApp
import com.gfw.optimalsub.core.AppConfig
import com.gfw.optimalsub.core.CfstResultRow
import com.gfw.optimalsub.core.LogCategory
import com.gfw.optimalsub.core.NetworkProfile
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

    private val _pendingNetworkMismatchDialog = MutableStateFlow<PendingOptimizeRequest?>(null)
    val pendingNetworkMismatchDialog: StateFlow<PendingOptimizeRequest?> = _pendingNetworkMismatchDialog.asStateFlow()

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
        if (!net.hasNetwork) {
            app.logRepo.error(LogCategory.NETWORK, "当前无网络连接，无法测速")
            return
        }
        val selectedProfile = app.stateRepo.current.activeProfile
        if (selectedProfile != net.detectedProfile) {
            _pendingNetworkMismatchDialog.value = PendingOptimizeRequest(forceFull = forceFull)
            return
        }
        proceedAfterMismatchCheck(forceFull)
    }

    fun dismissNetworkMismatchDialog() {
        _pendingNetworkMismatchDialog.value = null
    }

    fun confirmOptimizeCurrentPhysicalNetwork() {
        val req = _pendingNetworkMismatchDialog.value ?: return
        _pendingNetworkMismatchDialog.value = null
        proceedAfterMismatchCheck(req.forceFull)
    }

    private fun proceedAfterMismatchCheck(forceFull: Boolean) {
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

    fun selectProfile(profile: NetworkProfile) {
        val changed = app.stateRepo.selectActiveProfile(profile, disableAutoFollow = true)
        if (changed) {
            val ip = app.stateRepo.current.profileState(profile).bestIp.ifEmpty { "尚未优选" }
            app.logRepo.success(
                LogCategory.SYSTEM,
                "已手动切换优选档案 → 【${profile.label}】（IP: $ip），/sub 将使用该档案"
            )
        }
    }

    fun setAutoFollowNetwork(enabled: Boolean) {
        val snap = app.networkMonitor.inspectNow()
        app.stateRepo.setAutoFollowNetwork(enabled, if (snap.hasNetwork) snap.detectedProfile else null)
        val active = app.stateRepo.current.activeProfile
        val ip = app.stateRepo.current.bestIp.ifEmpty { "尚未优选" }
        val mode = if (enabled) "已开启「自动跟随网络」（当前【${active.label}】IP: $ip）" else "已关闭「自动跟随网络」（保持手动切换）"
        app.logRepo.info(LogCategory.NETWORK, mode)
    }

    fun pinManualBestIp(row: CfstResultRow) {
        val profile = app.stateRepo.current.activeProfile
        app.stateRepo.pinManualBestIp(profile, row)
        app.logRepo.success(
            LogCategory.CFST,
            "已手动指定【${profile.label}】优选 IP: ${row.ip}（延迟 ${row.latencyMs}ms，速度 ${row.speedMb}MB/s）"
        )
    }

    fun clearSeeds() {
        val profile = app.stateRepo.current.activeProfile
        app.stateRepo.clearSeeds(profile)
        app.logRepo.info(LogCategory.SEED, "已清空【${profile.label}】种子池（下次该网络优选将执行全量测速）")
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
