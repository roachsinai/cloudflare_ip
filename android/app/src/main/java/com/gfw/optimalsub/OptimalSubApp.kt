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

class OptimalSubApp : Application() {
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
        val best = stateRepo.current.bestIp.ifEmpty { "尚无" }
        val clashReady = if (clashController.isInstalled()) "已安装" else "未检测到"
        logRepo.info(
            LogCategory.SYSTEM,
            "应用就绪 · 当前优选 IP: $best · ${net.statusText} · Clash Meta: $clashReady"
        )
    }
}
