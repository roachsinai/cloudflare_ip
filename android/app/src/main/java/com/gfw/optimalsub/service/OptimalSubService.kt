package com.gfw.optimalsub.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.gfw.optimalsub.MainActivity
import com.gfw.optimalsub.OptimalSubApp
import com.gfw.optimalsub.core.LogCategory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * 前台服务：负责在「点击优选测速」与「开启本地 /sub 服务」期间保活，
 * 并在通知栏实时展示测速阶段进度与一键停止按钮。
 * 当测速空闲且本地服务关闭时自动退出，平时零后台耗电。
 */
class OptimalSubService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var optimizeJob: Job? = null
    private var progressObserverJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private val app: OptimalSubApp
        get() = application as OptimalSubApp

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        observeProgress()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureForeground(buildNotification("服务运行中", "等待操作"))

        when (intent?.action) {
            ACTION_START_OPTIMIZE -> {
                val forceFull = intent.getBooleanExtra(EXTRA_FORCE_FULL, false)
                val autoStartServer = intent.getBooleanExtra(EXTRA_AUTO_START_SERVER, true)
                startOptimization(forceFull, autoStartServer)
            }

            ACTION_STOP_OPTIMIZE -> {
                app.cfstRunner.cancel()
            }

            ACTION_START_SERVER -> {
                app.localSubServer.start()
                refreshNotificationAndLifecycle()
            }

            ACTION_STOP_SERVER -> {
                app.localSubServer.stop()
                refreshNotificationAndLifecycle()
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        releaseWakeLock()
        progressObserverJob?.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startOptimization(forceFull: Boolean, autoStartServer: Boolean) {
        if (optimizeJob?.isActive == true) {
            app.logRepo.warn(LogCategory.SYSTEM, "已有优选任务在运行中")
            return
        }
        optimizeJob = serviceScope.launch {
            acquireWakeLock()
            try {
                val ok = app.cfstRunner.runOptimization(forceFull = forceFull)
                if (ok && autoStartServer && !app.localSubServer.isRunning) {
                    app.localSubServer.start()
                }
            } finally {
                releaseWakeLock()
                refreshNotificationAndLifecycle()
            }
        }
    }

    private fun observeProgress() {
        progressObserverJob = serviceScope.launch {
            app.cfstRunner.progress.collectLatest { p ->
                if (p.running) {
                    val content = if (p.detailText.isNotEmpty()) p.detailText else "正在测速..."
                    updateNotification(
                        title = p.phase.label,
                        text = content,
                        progress = if (p.total > 0) p.current else -1,
                        max = p.total,
                        showStopOptimize = true,
                    )
                } else {
                    refreshNotificationAndLifecycle()
                }
            }
        }
    }

    private fun refreshNotificationAndLifecycle() {
        val testing = app.cfstRunner.isRunning
        val serving = app.localSubServer.isRunning
        if (!testing && !serving) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        if (!testing && serving) {
            val best = app.stateRepo.current.bestIp.ifEmpty { "尚未优选" }
            val port = app.localSubServer.status.value.port
            updateNotification(
                title = "本地订阅服务运行中 (:$port)",
                text = "当前优选 IP: $best · 可在 Clash 中刷新订阅",
                showStopOptimize = false,
            )
        }
    }

    private fun ensureForeground(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(
        title: String,
        text: String,
        progress: Int = -1,
        max: Int = 0,
        showStopOptimize: Boolean = false,
    ) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(title, text, progress, max, showStopOptimize))
    }

    private fun buildNotification(
        title: String,
        text: String,
        progress: Int = -1,
        max: Int = 0,
        showStopOptimize: Boolean = false,
    ): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPending)

        if (progress >= 0 && max > 0) {
            builder.setProgress(max, progress.coerceAtMost(max), false)
        } else if (showStopOptimize) {
            builder.setProgress(0, 0, true)
        }

        if (showStopOptimize) {
            val stopIntent = Intent(this, OptimalSubService::class.java).apply {
                action = ACTION_STOP_OPTIMIZE
            }
            val stopPending = PendingIntent.getService(
                this,
                1,
                stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(android.R.drawable.ic_menu_close_clear_cancel, "停止测速", stopPending)
        }

        return builder.build()
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "CF 优选与本地订阅服务",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "用于展示优选测速进度及保持本地订阅服务运行"
        }
        nm.createNotificationChannel(channel)
    }

    private fun acquireWakeLock() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OptimalSub::CfstWakeLock").apply {
                acquire(25 * 60 * 1000L)
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.takeIf { it.isHeld }?.release()
        } catch (_: Exception) {
        } finally {
            wakeLock = null
        }
    }

    companion object {
        private const val CHANNEL_ID = "optimal_sub_channel"
        private const val NOTIFICATION_ID = 9986

        const val ACTION_START_OPTIMIZE = "com.gfw.optimalsub.action.START_OPTIMIZE"
        const val ACTION_STOP_OPTIMIZE = "com.gfw.optimalsub.action.STOP_OPTIMIZE"
        const val ACTION_START_SERVER = "com.gfw.optimalsub.action.START_SERVER"
        const val ACTION_STOP_SERVER = "com.gfw.optimalsub.action.STOP_SERVER"

        const val EXTRA_FORCE_FULL = "force_full"
        const val EXTRA_AUTO_START_SERVER = "auto_start_server"

        fun startOptimize(context: Context, forceFull: Boolean = false, autoStartServer: Boolean = true) {
            val intent = Intent(context, OptimalSubService::class.java).apply {
                action = ACTION_START_OPTIMIZE
                putExtra(EXTRA_FORCE_FULL, forceFull)
                putExtra(EXTRA_AUTO_START_SERVER, autoStartServer)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stopOptimize(context: Context) {
            val intent = Intent(context, OptimalSubService::class.java).apply {
                action = ACTION_STOP_OPTIMIZE
            }
            context.startService(intent)
        }

        fun startLocalServer(context: Context) {
            val intent = Intent(context, OptimalSubService::class.java).apply {
                action = ACTION_START_SERVER
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stopLocalServer(context: Context) {
            val intent = Intent(context, OptimalSubService::class.java).apply {
                action = ACTION_STOP_SERVER
            }
            context.startService(intent)
        }
    }
}
