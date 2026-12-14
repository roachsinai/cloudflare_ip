package com.gfw.optimalsub.core

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.File

enum class NetworkProfile(val id: String, val label: String) {
    WIFI("wifi", "Wi-Fi"),
    CELLULAR("cellular", "移动网络");

    companion object {
        fun fromId(raw: String?): NetworkProfile? {
            return when (raw?.trim()?.lowercase()) {
                "wifi", "wlan" -> WIFI
                "cellular", "mobile", "4g", "5g" -> CELLULAR
                else -> null
            }
        }
    }
}

data class CfstResultRow(
    val rank: Int,
    val ip: String,
    val sent: String,
    val received: String,
    val loss: String,
    val latencyMs: String,
    val speedMb: String,
    val region: String,
) {
    val speedValue: Double
        get() = speedMb.toDoubleOrNull() ?: 0.0

    val lossValue: Double
        get() = (loss.toDoubleOrNull() ?: 1.0).coerceIn(0.0, 1.0)

    val latencyValue: Double
        get() = latencyMs.toDoubleOrNull() ?: 99999.0

    /** 综合有效速度 = 下载速度 * (1 - 丢包率)^2 */
    val effectiveSpeed: Double
        get() = speedValue * (1.0 - lossValue) * (1.0 - lossValue)

    fun formatSummary(): String {
        val regionPart = if (region.isNotBlank() && region != "N/A") " $region" else ""
        val effPart = if (lossValue > 0.0 && speedValue > 0.0) {
            String.format(java.util.Locale.US, " 有效 %.2f", effectiveSpeed)
        } else ""
        return "$ip  延迟 ${latencyMs}ms  速度 ${speedMb}MB/s  丢包 $loss$effPart$regionPart"
    }
}

data class ProfileOptimizeState(
    val profile: NetworkProfile,
    val bestIp: String = "",
    val bestLatency: String = "",
    val bestSpeed: String = "",
    val bestLoss: String = "",
    val bestRegion: String = "",
    val updatedAtMs: Long = 0L,
    val lastStartedAtMs: Long = 0L,
    val lastFinishedAtMs: Long = 0L,
    val lastError: String = "",
    val lastRound: String = "", // "seed" | "full" | "manual"
    val lastReason: String = "",
    val seeds: List<String> = emptyList(),
    val resultRows: List<CfstResultRow> = emptyList(),
)

data class OptimizeState(
    val activeProfile: NetworkProfile = NetworkProfile.WIFI,
    val autoFollowNetwork: Boolean = false,
    val fetchMethod: String = "", // "cf_ip" | "direct" | "proxy"
    val ipRangeCount: Int = 0,
    val wifi: ProfileOptimizeState = ProfileOptimizeState(NetworkProfile.WIFI),
    val cellular: ProfileOptimizeState = ProfileOptimizeState(NetworkProfile.CELLULAR),
) {
    fun profileState(profile: NetworkProfile): ProfileOptimizeState = when (profile) {
        NetworkProfile.WIFI -> wifi
        NetworkProfile.CELLULAR -> cellular
    }

    val current: ProfileOptimizeState
        get() = profileState(activeProfile)

    val bestIp: String get() = current.bestIp
    val bestLatency: String get() = current.bestLatency
    val bestSpeed: String get() = current.bestSpeed
    val bestLoss: String get() = current.bestLoss
    val bestRegion: String get() = current.bestRegion
    val updatedAtMs: Long get() = current.updatedAtMs
    val lastStartedAtMs: Long get() = current.lastStartedAtMs
    val lastFinishedAtMs: Long get() = current.lastFinishedAtMs
    val lastError: String get() = current.lastError
    val lastRound: String get() = current.lastRound
    val lastReason: String get() = current.lastReason
    val seeds: List<String> get() = current.seeds
    val resultRows: List<CfstResultRow> get() = current.resultRows
}

class StateRepository(context: Context) {
    private val appContext = context.applicationContext
    val workDir: File = File(appContext.filesDir, "optimal_ip").apply { mkdirs() }
    private val profilesStateFile: File = File(workDir, "profiles_state.json")
    private val legacyStateFile: File = File(workDir, "state.json")
    private val legacyBestIpFile: File = File(workDir, "best_ip.txt")
    private val legacyResultFile: File = File(workDir, "result.csv")
    private val legacySeedFile: File = File(workDir, "seed_ips.txt")

    val resultTmpFile: File = File(workDir, "result.csv.tmp")
    val ipListFile: File = File(workDir, "ip.txt")
    val caCertFile: File = File(workDir, "cacert.pem")

    fun resultFile(profile: NetworkProfile): File = File(workDir, "result_${profile.id}.csv")
    fun seedFile(profile: NetworkProfile): File = File(workDir, "seed_ips_${profile.id}.txt")
    fun bestIpFile(profile: NetworkProfile): File = File(workDir, "best_ip_${profile.id}.txt")

    private val lock = Any()
    private val _state = MutableStateFlow(OptimizeState())
    val state: StateFlow<OptimizeState> = _state.asStateFlow()

    val current: OptimizeState
        get() = _state.value

    init {
        ensureBundledAssets()
        migrateLegacyIfNeeded()
        reloadFromDisk()
    }

    /** 将打包在 assets 里的默认 ip.txt 与 cacert.pem 释放到 workDir */
    fun ensureBundledAssets() {
        if (!ipListFile.exists() || ipListFile.length() == 0L) {
            copyAssetIfPresent("ip.txt", ipListFile)
        }
        if (!caCertFile.exists() || caCertFile.length() == 0L) {
            copyAssetIfPresent("cacert.pem", caCertFile)
        }
    }

    private fun copyAssetIfPresent(assetName: String, target: File) {
        try {
            appContext.assets.open(assetName).use { input ->
                val tmp = File(target.parentFile, "${target.name}.tmp")
                tmp.outputStream().use { output -> input.copyTo(output) }
                tmp.renameTo(target)
            }
        } catch (_: Exception) {
        }
    }

    /** 将早期单档案 state.json / result.csv / seed_ips.txt 平滑迁移到 Wi-Fi 档案 */
    private fun migrateLegacyIfNeeded() {
        if (profilesStateFile.exists()) return
        if (!legacyStateFile.exists() && !legacyResultFile.exists() && !legacySeedFile.exists()) return

        synchronized(lock) {
            try {
                if (legacyResultFile.exists() && !resultFile(NetworkProfile.WIFI).exists()) {
                    legacyResultFile.copyTo(resultFile(NetworkProfile.WIFI), overwrite = false)
                }
                if (legacySeedFile.exists() && !seedFile(NetworkProfile.WIFI).exists()) {
                    legacySeedFile.copyTo(seedFile(NetworkProfile.WIFI), overwrite = false)
                }
                if (legacyBestIpFile.exists() && !bestIpFile(NetworkProfile.WIFI).exists()) {
                    legacyBestIpFile.copyTo(bestIpFile(NetworkProfile.WIFI), overwrite = false)
                }
                val legacyObj = if (legacyStateFile.exists()) {
                    runCatching { JSONObject(legacyStateFile.readText()) }.getOrNull()
                } else null

                val wifiMeta = JSONObject().apply {
                    put("best_ip", legacyObj?.optString("best_ip", "").orEmpty())
                    put("updated_at_ms", legacyObj?.optLong("updated_at_ms", 0L) ?: 0L)
                    put("last_started_at_ms", legacyObj?.optLong("last_started_at_ms", 0L) ?: 0L)
                    put("last_finished_at_ms", legacyObj?.optLong("last_finished_at_ms", 0L) ?: 0L)
                    put("last_error", legacyObj?.optString("last_error", "").orEmpty())
                    put("last_round", legacyObj?.optString("last_round", "").orEmpty())
                    put("last_reason", legacyObj?.optString("last_reason", "").orEmpty())
                }
                val root = JSONObject().apply {
                    put("active_profile", NetworkProfile.WIFI.id)
                    put("auto_follow_network", false)
                    put("fetch_method", legacyObj?.optString("fetch_method", "").orEmpty())
                    put("profiles", JSONObject().apply {
                        put(NetworkProfile.WIFI.id, wifiMeta)
                        put(NetworkProfile.CELLULAR.id, JSONObject())
                    })
                }
                profilesStateFile.writeText(root.toString(2))
            } catch (_: Exception) {
            }
        }
    }

    fun reloadFromDisk() {
        synchronized(lock) {
            var activeProfile = NetworkProfile.WIFI
            var autoFollow = false
            var fetchMethod = ""
            var profilesJson: JSONObject? = null

            if (profilesStateFile.exists()) {
                try {
                    val obj = JSONObject(profilesStateFile.readText())
                    activeProfile = NetworkProfile.fromId(obj.optString("active_profile")) ?: NetworkProfile.WIFI
                    autoFollow = obj.optBoolean("auto_follow_network", false)
                    fetchMethod = obj.optString("fetch_method", "")
                    profilesJson = obj.optJSONObject("profiles")
                } catch (_: Exception) {
                }
            }

            val wifiState = loadProfileState(NetworkProfile.WIFI, profilesJson?.optJSONObject(NetworkProfile.WIFI.id))
            val cellularState = loadProfileState(NetworkProfile.CELLULAR, profilesJson?.optJSONObject(NetworkProfile.CELLULAR.id))
            val ipCount = countIpRanges()

            _state.value = OptimizeState(
                activeProfile = activeProfile,
                autoFollowNetwork = autoFollow,
                fetchMethod = fetchMethod,
                ipRangeCount = ipCount,
                wifi = wifiState,
                cellular = cellularState,
            )
        }
    }

    private fun loadProfileState(profile: NetworkProfile, meta: JSONObject?): ProfileOptimizeState {
        var bestIp = meta?.optString("best_ip", "")?.trim().orEmpty()
        val bestFile = bestIpFile(profile)
        if (bestIp.isEmpty() && bestFile.exists()) {
            bestIp = runCatching { bestFile.readText().trim() }.getOrDefault("")
        }
        val rows = readResultRows(resultFile(profile))
        val bestRow = rows.firstOrNull { it.ip == bestIp } ?: rows.firstOrNull()
        val seeds = loadSeeds(profile)

        return ProfileOptimizeState(
            profile = profile,
            bestIp = bestIp,
            bestLatency = bestRow?.takeIf { it.ip == bestIp }?.latencyMs.orEmpty(),
            bestSpeed = bestRow?.takeIf { it.ip == bestIp }?.speedMb.orEmpty(),
            bestLoss = bestRow?.takeIf { it.ip == bestIp }?.loss.orEmpty(),
            bestRegion = bestRow?.takeIf { it.ip == bestIp }?.region.orEmpty(),
            updatedAtMs = meta?.optLong("updated_at_ms", 0L) ?: 0L,
            lastStartedAtMs = meta?.optLong("last_started_at_ms", 0L) ?: 0L,
            lastFinishedAtMs = meta?.optLong("last_finished_at_ms", 0L) ?: 0L,
            lastError = meta?.optString("last_error", "").orEmpty(),
            lastRound = meta?.optString("last_round", "").orEmpty(),
            lastReason = meta?.optString("last_reason", "").orEmpty(),
            seeds = seeds,
            resultRows = rows,
        )
    }

    fun selectActiveProfile(profile: NetworkProfile, disableAutoFollow: Boolean = false): Boolean {
        synchronized(lock) {
            val cur = _state.value
            val nextFollow = if (disableAutoFollow) false else cur.autoFollowNetwork
            if (cur.activeProfile == profile && cur.autoFollowNetwork == nextFollow) {
                return false
            }
            val next = cur.copy(
                activeProfile = profile,
                autoFollowNetwork = nextFollow,
            )
            _state.value = next
            persistState(next)
            return true
        }
    }

    fun setAutoFollowNetwork(enabled: Boolean, currentDetected: NetworkProfile? = null) {
        synchronized(lock) {
            val cur = _state.value
            val nextProfile = if (enabled && currentDetected != null) currentDetected else cur.activeProfile
            val next = cur.copy(
                activeProfile = nextProfile,
                autoFollowNetwork = enabled,
            )
            _state.value = next
            persistState(next)
        }
    }

    fun markStarted(profile: NetworkProfile, reason: String) {
        synchronized(lock) {
            val cur = _state.value
            val updatedProfile = cur.profileState(profile).copy(
                lastStartedAtMs = System.currentTimeMillis(),
                lastReason = reason,
            )
            val next = cur.withProfile(updatedProfile).copy(activeProfile = profile)
            _state.value = next
            persistState(next)
        }
    }

    fun commitRoundSuccess(
        profile: NetworkProfile,
        bestRow: CfstResultRow,
        rows: List<CfstResultRow>,
        roundType: String,
        seedCapacity: Int,
        performers: List<String>,
        replaceSeeds: Boolean = false,
    ): List<String> {
        synchronized(lock) {
            val now = System.currentTimeMillis()
            val updatedSeeds = refreshSeedsLocked(profile, performers, seedCapacity, replaceSeeds)
            val cur = _state.value
            val updatedProfile = cur.profileState(profile).copy(
                bestIp = bestRow.ip,
                bestLatency = bestRow.latencyMs,
                bestSpeed = bestRow.speedMb,
                bestLoss = bestRow.loss,
                bestRegion = bestRow.region,
                updatedAtMs = now,
                lastFinishedAtMs = now,
                lastError = "",
                lastRound = roundType,
                seeds = updatedSeeds,
                resultRows = rows,
            )
            val next = cur.withProfile(updatedProfile).copy(activeProfile = profile)
            _state.value = next
            persistState(next)
            return updatedSeeds
        }
    }

    fun commitRoundFailure(profile: NetworkProfile, error: String) {
        synchronized(lock) {
            val cur = _state.value
            val updatedProfile = cur.profileState(profile).copy(
                lastFinishedAtMs = System.currentTimeMillis(),
                lastError = error,
            )
            val next = cur.withProfile(updatedProfile)
            _state.value = next
            persistState(next)
        }
    }

    fun pinManualBestIp(profile: NetworkProfile, row: CfstResultRow) {
        synchronized(lock) {
            val now = System.currentTimeMillis()
            val cur = _state.value
            val updatedProfile = cur.profileState(profile).copy(
                bestIp = row.ip,
                bestLatency = row.latencyMs,
                bestSpeed = row.speedMb,
                bestLoss = row.loss,
                bestRegion = row.region,
                updatedAtMs = now,
                lastRound = "manual",
                lastError = "",
            )
            val next = cur.withProfile(updatedProfile).copy(activeProfile = profile)
            _state.value = next
            persistState(next)
        }
    }

    fun updateFetchMethod(method: String) {
        synchronized(lock) {
            if (_state.value.fetchMethod == method) return
            val next = _state.value.copy(fetchMethod = method)
            _state.value = next
            persistState(next)
        }
    }

    fun clearSeeds(profile: NetworkProfile) {
        synchronized(lock) {
            saveSeedsLocked(profile, emptyList())
            val cur = _state.value
            val updated = cur.profileState(profile).copy(seeds = emptyList())
            _state.value = cur.withProfile(updated)
        }
    }

    fun saveIpRanges(cidrs: List<String>) {
        synchronized(lock) {
            val tmp = File(workDir, "ip.txt.tmp")
            tmp.writeText(cidrs.joinToString("\n") + "\n")
            tmp.renameTo(ipListFile)
            _state.value = _state.value.copy(ipRangeCount = cidrs.size)
        }
    }

    fun readResultRows(file: File): List<CfstResultRow> {
        if (!file.exists()) return emptyList()
        val rows = mutableListOf<CfstResultRow>()
        try {
            file.readLines(Charsets.UTF_8).forEach { rawLine ->
                val line = rawLine.removePrefix("\uFEFF").trim()
                if (line.isEmpty()) return@forEach
                val parts = line.split(',').map { it.trim() }
                val ip = parts.getOrNull(0).orEmpty()
                if (!IPV4_REGEX.matches(ip)) return@forEach
                rows.add(
                    CfstResultRow(
                        rank = rows.size + 1,
                        ip = ip,
                        sent = parts.getOrNull(1).orEmpty(),
                        received = parts.getOrNull(2).orEmpty(),
                        loss = parts.getOrNull(3).orEmpty(),
                        latencyMs = parts.getOrNull(4).orEmpty(),
                        speedMb = parts.getOrNull(5).orEmpty(),
                        region = parts.getOrNull(6).orEmpty(),
                    )
                )
            }
        } catch (_: Exception) {
        }
        // 按综合有效速度 = 速度*(1-丢包率)^2 降序重排（有下载速度的排前面，同分比丢包和延迟）
        val sorted = rows.sortedWith(
            compareBy<CfstResultRow> { if (it.speedValue > 0.0) 0 else 1 }
                .thenByDescending { it.effectiveSpeed }
                .thenBy { it.lossValue }
                .thenBy { it.latencyValue }
        )
        return sorted.mapIndexed { idx, row -> row.copy(rank = idx + 1) }
    }

    fun loadSeeds(profile: NetworkProfile): List<String> {
        val file = seedFile(profile)
        if (!file.exists()) return emptyList()
        return runCatching {
            file.readLines(Charsets.UTF_8)
                .map { it.trim() }
                .filter { IPV4_REGEX.matches(it) }
                .distinct()
        }.getOrDefault(emptyList())
    }

    private fun countIpRanges(): Int {
        if (!ipListFile.exists()) return 0
        return runCatching {
            ipListFile.readLines(Charsets.UTF_8)
                .count { CIDR_REGEX.matches(it.trim()) }
        }.getOrDefault(0)
    }

    private fun refreshSeedsLocked(
        profile: NetworkProfile,
        performers: List<String>,
        capacity: Int,
        replace: Boolean = false,
    ): List<String> {
        if (capacity <= 0) {
            saveSeedsLocked(profile, emptyList())
            return emptyList()
        }
        val existing = loadSeeds(profile)
        val merged = if (replace) {
            performers.distinct().take(capacity)
        } else {
            val perfSet = performers.toSet()
            val rest = existing.filterNot { it in perfSet }
            (rest + performers.distinct()).takeLast(capacity)
        }
        if (merged != existing) {
            saveSeedsLocked(profile, merged)
        }
        return merged
    }

    private fun saveSeedsLocked(profile: NetworkProfile, seeds: List<String>) {
        try {
            val target = seedFile(profile)
            val tmp = File(workDir, "${target.name}.tmp")
            val content = if (seeds.isEmpty()) "" else seeds.joinToString("\n") + "\n"
            tmp.writeText(content)
            tmp.renameTo(target)
        } catch (_: Exception) {
        }
    }

    private fun OptimizeState.withProfile(p: ProfileOptimizeState): OptimizeState = when (p.profile) {
        NetworkProfile.WIFI -> copy(wifi = p)
        NetworkProfile.CELLULAR -> copy(cellular = p)
    }

    private fun persistState(s: OptimizeState) {
        try {
            fun profileToJson(p: ProfileOptimizeState) = JSONObject().apply {
                put("best_ip", p.bestIp)
                put("updated_at_ms", p.updatedAtMs)
                put("last_started_at_ms", p.lastStartedAtMs)
                put("last_finished_at_ms", p.lastFinishedAtMs)
                put("last_error", p.lastError)
                put("last_round", p.lastRound)
                put("last_reason", p.lastReason)
            }
            val root = JSONObject().apply {
                put("active_profile", s.activeProfile.id)
                put("auto_follow_network", s.autoFollowNetwork)
                put("fetch_method", s.fetchMethod)
                put("profiles", JSONObject().apply {
                    put(NetworkProfile.WIFI.id, profileToJson(s.wifi))
                    put(NetworkProfile.CELLULAR.id, profileToJson(s.cellular))
                })
            }
            val tmp = File(workDir, "profiles_state.json.tmp")
            tmp.writeText(root.toString(2))
            tmp.renameTo(profilesStateFile)

            bestIpFile(NetworkProfile.WIFI).writeText(if (s.wifi.bestIp.isNotEmpty()) "${s.wifi.bestIp}\n" else "")
            bestIpFile(NetworkProfile.CELLULAR).writeText(if (s.cellular.bestIp.isNotEmpty()) "${s.cellular.bestIp}\n" else "")
        } catch (_: Exception) {
        }
    }

    companion object {
        val IPV4_REGEX = Regex("""\d{1,3}(?:\.\d{1,3}){3}""")
        val CIDR_REGEX = Regex("""\d{1,3}(?:\.\d{1,3}){3}/\d{1,2}""")
    }
}
