package com.gfw.optimalsub

import android.app.Application
import com.gfw.optimalsub.clash.ClashMetaController
import com.gfw.optimalsub.core.ConfigRepository
import com.gfw.optimalsub.core.LogCategory
import com.gfw.optimalsub.core.LogRepository
import com.gfw.optimalsub.core.StateRepository
import com.gfw.optimalsub.engine.CfstRunner
import com.gfw.optimalsub.net.NetworkMonitor
import com.gfw.optimalsub.proxy.LocalSubServer
import com.gfw.optimalsub.proxy.UpstreamFetcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class OptimalSubApp : Application() {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    lateinit var configRepo: ConfigRepository
        private set
    lateinit var stateRepo: StateRepository
        private set
    lateinit var logRepo: LogRepository
        private set
    lateinit var networkMonitor: NetworkMonitor
        private set
    lateinit var clashController: ClashMetaController
        private set
    lateinit var cfstRunner: CfstRunner
        private set
    lateinit var upstreamFetcher: UpstreamFetcher
        private set
    lateinit var localSubServer: LocalSubServer
        private set

    override fun onCreate() {
        super.onCreate()
        configRepo = ConfigRepository(this)
        stateRepo = StateRepository(this)
        logRepo = LogRepository(this)
        networkMonitor = NetworkMonitor(this)
        clashController = ClashMetaController(this, logRepo)
        cfstRunner = CfstRunner(this, configRepo, stateRepo, logRepo, networkMonitor)
        upstreamFetcher = UpstreamFetcher(configRepo, stateRepo, logRepo)
        localSubServer = LocalSubServer(configRepo, stateRepo, logRepo, upstreamFetcher, cfstRunner)

        val net = networkMonitor.inspectNow()
        val s = stateRepo.current
        val best = s.bestIp.ifEmpty { "尚无" }
        val clashReady = if (clashController.isInstalled()) "已安装" else "未检测到"
        logRepo.info(
            LogCategory.SYSTEM,
            "应用就绪 · 当前档案【${s.activeProfile.label}】优选 IP: $best · ${net.statusText} · Clash Meta: $clashReady"
        )

        // 当用户开启「自动跟随网络」时，Wi-Fi ↔ 移动网络切换自动同步生效档案
        appScope.launch {
            networkMonitor.snapshot.collectLatest { snap ->
                val cur = stateRepo.current
                if (snap.hasNetwork && cur.autoFollowNetwork && !cfstRunner.isRunning) {
                    val target = snap.detectedProfile
                    if (cur.activeProfile != target) {
                        stateRepo.selectActiveProfile(target, disableAutoFollow = false)
                        val ip = stateRepo.current.bestIp.ifEmpty { "尚未优选" }
                        logRepo.info(
                            LogCategory.NETWORK,
                            "网络变化(${snap.transportLabel}) → 自动切换档案【${target.label}】（优选 IP: $ip），/sub 已同步切换"
                        )
                    }
                }
            }
        }
    }
}
