package com.gfw.optimalsub.core

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class AppConfig(
    val subUrl: String = "",
    val originalIpOverride: String = "",
    val testPortOverride: Int? = null,
    val serverPort: Int = 9986,
    val seedCount: Int = 10,
    val seedMaxLatencyMs: Int = 400,
    val seedMinSpeedMb: Double = 2.0,
    val seedMaxLossRate: Double = 0.0,
    val maxLossRate: Double = 0.25,
    val pingCount: Int = 4,
    val downloadCount: Int = 5,
    val downloadTimeSec: Int = 5,
    val cfstExtraArgs: String = "",
    val upstreamCacheSeconds: Int = 60,
    val profileUpdateHours: Int = 0,
    val upstreamProxy: String = "",
) {
    val parsed: ParsedSubUrl by lazy { SubUrlParser.parse(subUrl) }

    val effectiveOrigIp: String
        get() = originalIpOverride.trim().ifEmpty { parsed.autoOrigIp.orEmpty() }

    val effectiveTestPort: Int
        get() = testPortOverride?.takeIf { it in 1..65535 }
            ?: parsed.autoProxyPort?.takeIf { it in 1..65535 }
            ?: 443

    val localSubUrl: String
        get() = "http://127.0.0.1:$serverPort/sub"
}

class ConfigRepository(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val _config = MutableStateFlow(load())
    val config: StateFlow<AppConfig> = _config.asStateFlow()

    val current: AppConfig
        get() = _config.value

    private fun load(): AppConfig {
        val portOverride = prefs.getInt(KEY_TEST_PORT_OVERRIDE, -1).takeIf { it in 1..65535 }
        return AppConfig(
            subUrl = prefs.getString(KEY_SUB_URL, "").orEmpty(),
            originalIpOverride = prefs.getString(KEY_ORIG_IP_OVERRIDE, "").orEmpty(),
            testPortOverride = portOverride,
            serverPort = prefs.getInt(KEY_SERVER_PORT, 9986).coerceIn(1024, 65535),
            seedCount = prefs.getInt(KEY_SEED_COUNT, 10).coerceIn(0, 50),
            seedMaxLatencyMs = prefs.getInt(KEY_SEED_MAX_LATENCY, 400).coerceIn(50, 5000),
            seedMinSpeedMb = prefs.getFloat(KEY_SEED_MIN_SPEED, 2.0f).toDouble().coerceAtLeast(0.0),
            seedMaxLossRate = prefs.getFloat(KEY_SEED_MAX_LOSS, 0.0f).toDouble().coerceIn(0.0, 1.0),
            maxLossRate = prefs.getFloat(KEY_MAX_LOSS, 0.25f).toDouble().coerceIn(0.0, 1.0),
            pingCount = prefs.getInt(KEY_PING_COUNT, 4).coerceIn(1, 20),
            downloadCount = prefs.getInt(KEY_DOWNLOAD_COUNT, 5).coerceIn(1, 30),
            downloadTimeSec = prefs.getInt(KEY_DOWNLOAD_TIME, 5).coerceIn(2, 30),
            cfstExtraArgs = prefs.getString(KEY_EXTRA_ARGS, "").orEmpty(),
            upstreamCacheSeconds = prefs.getInt(KEY_UPSTREAM_CACHE, 60).coerceAtLeast(0),
            profileUpdateHours = prefs.getInt(KEY_PROFILE_UPDATE_HOURS, 0).coerceAtLeast(0),
            upstreamProxy = prefs.getString(KEY_UPSTREAM_PROXY, "").orEmpty(),
        )
    }

    fun update(transform: (AppConfig) -> AppConfig) {
        val updated = transform(_config.value)
        save(updated)
    }

    fun save(cfg: AppConfig) {
        prefs.edit()
            .putString(KEY_SUB_URL, cfg.subUrl.trim())
            .putString(KEY_ORIG_IP_OVERRIDE, cfg.originalIpOverride.trim())
            .putInt(KEY_TEST_PORT_OVERRIDE, cfg.testPortOverride ?: -1)
            .putInt(KEY_SERVER_PORT, cfg.serverPort.coerceIn(1024, 65535))
            .putInt(KEY_SEED_COUNT, cfg.seedCount.coerceIn(0, 50))
            .putInt(KEY_SEED_MAX_LATENCY, cfg.seedMaxLatencyMs.coerceIn(50, 5000))
            .putFloat(KEY_SEED_MIN_SPEED, cfg.seedMinSpeedMb.toFloat().coerceAtLeast(0f))
            .putFloat(KEY_SEED_MAX_LOSS, cfg.seedMaxLossRate.toFloat().coerceIn(0f, 1f))
            .putFloat(KEY_MAX_LOSS, cfg.maxLossRate.toFloat().coerceIn(0f, 1f))
            .putInt(KEY_PING_COUNT, cfg.pingCount.coerceIn(1, 20))
            .putInt(KEY_DOWNLOAD_COUNT, cfg.downloadCount.coerceIn(1, 30))
            .putInt(KEY_DOWNLOAD_TIME, cfg.downloadTimeSec.coerceIn(2, 30))
            .putString(KEY_EXTRA_ARGS, cfg.cfstExtraArgs.trim())
            .putInt(KEY_UPSTREAM_CACHE, cfg.upstreamCacheSeconds.coerceAtLeast(0))
            .putInt(KEY_PROFILE_UPDATE_HOURS, cfg.profileUpdateHours.coerceAtLeast(0))
            .putString(KEY_UPSTREAM_PROXY, cfg.upstreamProxy.trim())
            .apply()
        _config.value = load()
    }

    companion object {
        private const val PREFS_NAME = "optimal_sub_config"
        private const val KEY_SUB_URL = "sub_url"
        private const val KEY_ORIG_IP_OVERRIDE = "original_ip_override"
        private const val KEY_TEST_PORT_OVERRIDE = "test_port_override"
        private const val KEY_SERVER_PORT = "server_port"
        private const val KEY_SEED_COUNT = "seed_count"
        private const val KEY_SEED_MAX_LATENCY = "seed_max_latency_ms"
        private const val KEY_SEED_MIN_SPEED = "seed_min_speed_mb"
        private const val KEY_SEED_MAX_LOSS = "seed_max_loss_rate"
        private const val KEY_MAX_LOSS = "max_loss_rate"
        private const val KEY_PING_COUNT = "ping_count"
        private const val KEY_DOWNLOAD_COUNT = "download_count"
        private const val KEY_DOWNLOAD_TIME = "download_time_sec"
        private const val KEY_EXTRA_ARGS = "cfst_extra_args"
        private const val KEY_UPSTREAM_CACHE = "upstream_cache_seconds"
        private const val KEY_PROFILE_UPDATE_HOURS = "profile_update_hours"
        private const val KEY_UPSTREAM_PROXY = "upstream_proxy"
    }
}
