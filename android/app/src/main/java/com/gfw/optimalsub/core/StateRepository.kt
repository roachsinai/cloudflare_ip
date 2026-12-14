package com.gfw.optimalsub.core

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.File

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

    fun formatSummary(): String {
        val regionPart = if (region.isNotBlank() && region != "N/A") " $region" else ""
        return "$ip  延迟 ${latencyMs}ms  速度 ${speedMb}MB/s  丢包 $loss$regionPart"
    }
}

data class OptimizeState(
    val bestIp: String = "",
    val bestLatency: String = "",
    val bestSpeed: String = "",
    val bestRegion: String = "",
    val updatedAtMs: Long = 0L,
    val lastStartedAtMs: Long = 0L,
    val lastFinishedAtMs: Long = 0L,
    val lastError: String = "",
    val lastRound: String = "", // "seed" | "full" | "manual"
    val lastReason: String = "",
    val fetchMethod: String = "", // "cf_ip" | "direct" | "proxy"
    val seeds: List<String> = emptyList(),
    val resultRows: List<CfstResultRow> = emptyList(),
    val ipRangeCount: Int = 0,
)

class StateRepository(private val context: Context) {
    private val appContext = context.applicationContext
    val workDir: File = File(appContext.filesDir, "optimal_ip").apply { mkdirs() }
    val stateFile: File = File(workDir, "state.json")
    val bestIpFile: File = File(workDir, "best_ip.txt")
    val resultFile: File = File(workDir, "result.csv")
    val resultTmpFile: File = File(workDir, "result.csv.tmp")
    val ipListFile: File = File(workDir, "ip.txt")
    val seedFile: File = File(workDir, "seed_ips.txt")
    val caCertFile: File = File(workDir, "cacert.pem")

    private val lock = Any()
    private val _state = MutableStateFlow(OptimizeState())
    val state: StateFlow<OptimizeState> = _state.asStateFlow()

    val current: OptimizeState
        get() = _state.value

    init {
        ensureBundledAssets()
        reloadFromDisk()
    }

    /** 将打包在 assets 里的默认 ip.txt 与 cacert.pem 释放到 workDir */
    fun ensureBundledAssets() {
        if (!ipListFile.exists() || ipListFile.length() == 0L) {
            copyAssetIfPresent("ip.txt", ipListFile)
        }
        // 每次启动若 cacert.pem 不存在或为空则释放，供 Go 二进制 SSL_CERT_FILE 使用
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

    fun reloadFromDisk() {
        synchronized(lock) {
            var bestIp = ""
            var updatedAtMs = 0L
            var lastStartedAtMs = 0L
            var lastFinishedAtMs = 0L
            var lastError = ""
            var lastRound = ""
            var lastReason = ""
            var fetchMethod = ""

            if (stateFile.exists()) {
                try {
                    val obj = JSONObject(stateFile.readText())
                    bestIp = obj.optString("best_ip", "").trim()
                    updatedAtMs = obj.optLong("updated_at_ms", 0L)
                    lastStartedAtMs = obj.optLong("last_started_at_ms", 0L)
                    lastFinishedAtMs = obj.optLong("last_finished_at_ms", 0L)
                    lastError = obj.optString("last_error", "")
                    lastRound = obj.optString("last_round", "")
                    lastReason = obj.optString("last_reason", "")
                    fetchMethod = obj.optString("fetch_method", "")
                } catch (_: Exception) {
                }
            }
            if (bestIp.isEmpty() && bestIpFile.exists()) {
                bestIp = runCatching { bestIpFile.readText().trim() }.getOrDefault("")
            }

            val rows = readResultRows()
            val bestRow = rows.firstOrNull { it.ip == bestIp } ?: rows.firstOrNull()
            val seeds = loadSeeds()
            val ipCount = countIpRanges()

            _state.value = OptimizeState(
                bestIp = bestIp,
                bestLatency = bestRow?.takeIf { it.ip == bestIp }?.latencyMs.orEmpty(),
                bestSpeed = bestRow?.takeIf { it.ip == bestIp }?.speedMb.orEmpty(),
                bestRegion = bestRow?.takeIf { it.ip == bestIp }?.region.orEmpty(),
                updatedAtMs = updatedAtMs,
                lastStartedAtMs = lastStartedAtMs,
                lastFinishedAtMs = lastFinishedAtMs,
                lastError = lastError,
                lastRound = lastRound,
                lastReason = lastReason,
                fetchMethod = fetchMethod,
                seeds = seeds,
                resultRows = rows,
                ipRangeCount = ipCount,
            )
        }
    }

    fun markStarted(reason: String) {
        synchronized(lock) {
            val next = _state.value.copy(
                lastStartedAtMs = System.currentTimeMillis(),
                lastReason = reason,
            )
            _state.value = next
            persistState(next)
        }
    }

    fun commitRoundSuccess(
        bestRow: CfstResultRow,
        rows: List<CfstResultRow>,
        roundType: String,
        seedCapacity: Int,
        performers: List<String>,
    ): List<String> {
        synchronized(lock) {
            val now = System.currentTimeMillis()
            val updatedSeeds = refreshSeedsLocked(performers, seedCapacity)
            val next = _state.value.copy(
                bestIp = bestRow.ip,
                bestLatency = bestRow.latencyMs,
                bestSpeed = bestRow.speedMb,
                bestRegion = bestRow.region,
                updatedAtMs = now,
                lastFinishedAtMs = now,
                lastError = "",
                lastRound = roundType,
                seeds = updatedSeeds,
                resultRows = rows,
            )
            _state.value = next
            persistState(next)
            return updatedSeeds
        }
    }

    fun commitRoundFailure(error: String) {
        synchronized(lock) {
            val next = _state.value.copy(
                lastFinishedAtMs = System.currentTimeMillis(),
                lastError = error,
            )
            _state.value = next
            persistState(next)
        }
    }

    fun pinManualBestIp(row: CfstResultRow) {
        synchronized(lock) {
            val now = System.currentTimeMillis()
            val next = _state.value.copy(
                bestIp = row.ip,
                bestLatency = row.latencyMs,
                bestSpeed = row.speedMb,
                bestRegion = row.region,
                updatedAtMs = now,
                lastRound = "manual",
                lastError = "",
            )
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

    fun clearSeeds() {
        synchronized(lock) {
            saveSeedsLocked(emptyList())
            _state.value = _state.value.copy(seeds = emptyList())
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

    fun readResultRows(file: File = resultFile): List<CfstResultRow> {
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
        return rows
    }

    fun loadSeeds(): List<String> {
        if (!seedFile.exists()) return emptyList()
        return runCatching {
            seedFile.readLines(Charsets.UTF_8)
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

    /** 按「先进先出」维护种子池，与 server.py _refresh_seeds 保持一致 */
    private fun refreshSeedsLocked(performers: List<String>, capacity: Int): List<String> {
        if (capacity <= 0) {
            saveSeedsLocked(emptyList())
            return emptyList()
        }
        val existing = loadSeeds()
        val perfSet = performers.toSet()
        val rest = existing.filterNot { it in perfSet }
        val merged = (rest + performers.distinct()).takeLast(capacity)
        if (merged != existing) {
            saveSeedsLocked(merged)
        }
        return merged
    }

    private fun saveSeedsLocked(seeds: List<String>) {
        try {
            val tmp = File(workDir, "seed_ips.txt.tmp")
            val content = if (seeds.isEmpty()) "" else seeds.joinToString("\n") + "\n"
            tmp.writeText(content)
            tmp.renameTo(seedFile)
        } catch (_: Exception) {
        }
    }

    private fun persistState(s: OptimizeState) {
        try {
            val obj = JSONObject().apply {
                put("best_ip", s.bestIp)
                put("updated_at_ms", s.updatedAtMs)
                put("last_started_at_ms", s.lastStartedAtMs)
                put("last_finished_at_ms", s.lastFinishedAtMs)
                put("last_error", s.lastError)
                put("last_round", s.lastRound)
                put("last_reason", s.lastReason)
                put("fetch_method", s.fetchMethod)
            }
            val tmp = File(workDir, "state.json.tmp")
            tmp.writeText(obj.toString(2))
            tmp.renameTo(stateFile)

            bestIpFile.writeText(if (s.bestIp.isNotEmpty()) "${s.bestIp}\n" else "")
        } catch (_: Exception) {
        }
    }

    companion object {
        val IPV4_REGEX = Regex("""\d{1,3}(?:\.\d{1,3}){3}""")
        val CIDR_REGEX = Regex("""\d{1,3}(?:\.\d{1,3}){3}/\d{1,2}""")
    }
}
