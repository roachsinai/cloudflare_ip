package com.gfw.optimalsub.engine

import android.content.Context
import com.gfw.optimalsub.core.AppConfig
import com.gfw.optimalsub.core.CfstResultRow
import com.gfw.optimalsub.core.ConfigRepository
import com.gfw.optimalsub.core.LogCategory
import com.gfw.optimalsub.core.LogRepository
import com.gfw.optimalsub.core.NetworkProfile
import com.gfw.optimalsub.core.StateRepository
import com.gfw.optimalsub.net.NetworkMonitor
import com.gfw.optimalsub.net.VpnStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

enum class TestPhase(val label: String) {
    IDLE("空闲"),
    PREPARING("准备中"),
    SEED_LATENCY("种子轮 · 延迟测速"),
    SEED_DOWNLOAD("种子轮 · 下载测速"),
    FULL_LATENCY("全量轮 · 延迟测速"),
    FULL_DOWNLOAD("全量轮 · 下载测速"),
}

data class CfstProgress(
    val running: Boolean = false,
    val targetProfile: NetworkProfile = NetworkProfile.WIFI,
    val phase: TestPhase = TestPhase.IDLE,
    val current: Int = 0,
    val total: Int = 0,
    val available: Int? = null,
    val detailText: String = "",
) {
    val fraction: Float
        get() = if (total > 0) (current.toFloat() / total.toFloat()).coerceIn(0f, 1f) else 0f
}

/**
 * 封装 nativeLibraryDir/libcfst.so 的执行与两步测速逻辑（种子池优先 → 自动回退全量）。
 * 按当前真实物理网络（Wi-Fi / 移动网络）自动隔离测速结果与种子池，互不污染。
 */
class CfstRunner(
    context: Context,
    private val configRepo: ConfigRepository,
    private val stateRepo: StateRepository,
    private val logRepo: LogRepository,
    private val networkMonitor: NetworkMonitor,
) {
    private val appContext = context.applicationContext
    private val _progress = MutableStateFlow(CfstProgress())
    val progress: StateFlow<CfstProgress> = _progress.asStateFlow()

    private val runningFlag = AtomicBoolean(false)
    private val cancelFlag = AtomicBoolean(false)

    @Volatile
    private var activeProcess: Process? = null

    val isRunning: Boolean
        get() = runningFlag.get()

    private val cfstBinary: File
        get() = File(appContext.applicationInfo.nativeLibraryDir, "libcfst.so")

    fun cancel() {
        if (!runningFlag.get()) return
        cancelFlag.set(true)
        logRepo.warn(LogCategory.CFST, "用户请求停止当前测速...")
        try {
            activeProcess?.destroy()
            activeProcess?.destroyForcibly()
        } catch (_: Exception) {
        }
    }

    suspend fun runOptimization(forceFull: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        if (!runningFlag.compareAndSet(false, true)) {
            logRepo.warn(LogCategory.CFST, "测速已在运行中，忽略重复点击")
            return@withContext false
        }
        cancelFlag.set(false)
        val startMs = System.currentTimeMillis()
        val reason = if (forceFull) "手动强制全量" else "手动点击优选"

        val net = networkMonitor.inspectNow()
        networkMonitor.refresh()
        val targetProfile = net.detectedProfile

        try {
            _progress.value = CfstProgress(
                running = true,
                targetProfile = targetProfile,
                phase = TestPhase.PREPARING,
                detailText = "检查运行环境...",
            )
            stateRepo.ensureBundledAssets()

            val bin = cfstBinary
            if (!bin.exists()) {
                val msg = "未找到内置测速二进制: ${bin.absolutePath}"
                logRepo.error(LogCategory.CFST, msg)
                stateRepo.commitRoundFailure(targetProfile, msg)
                return@withContext false
            }

            logRepo.info(LogCategory.NETWORK, "当前网络: ${net.statusText} → 本轮归属档案【${targetProfile.label}】")
            if (net.vpnStatus == VpnStatus.ROUTED_THROUGH_VPN) {
                logRepo.warn(LogCategory.NETWORK, "警告: 本 App 流量正经过 VPN，测速结果可能反映代理而非直连质量")
            }

            val cfg = configRepo.current
            val seeds = stateRepo.loadSeeds(targetProfile)
            stateRepo.markStarted(targetProfile, reason)
            logRepo.info(
                LogCategory.CFST,
                "开始优选[${targetProfile.label}]（$reason，端口 ${cfg.effectiveTestPort}，-t ${cfg.pingCount} -dn ${cfg.downloadCount} -dt ${cfg.downloadTimeSec}，种子数 ${seeds.size}）"
            )

            // 第一步：种子轮
            var seedRoundFailed = false
            if (!forceFull && cfg.seedCount > 0 && seeds.isNotEmpty()) {
                logRepo.info(
                    LogCategory.SEED,
                    "[${targetProfile.label}] 进入种子轮：测试 ${seeds.size} 个历史优选 IP（延迟 <= ${cfg.seedMaxLatencyMs}ms，速度 >= ${cfg.seedMinSpeedMb} MB/s，丢包 <= ${cfg.seedMaxLossRate}）"
                )
                val seedCmd = buildCommand(bin, cfg, seedIps = seeds)
                when (val outcome = executeCfstProcess(seedCmd, targetProfile, isSeedRound = true)) {
                    is ProcessOutcome.Success -> {
                        val performers = outcome.rows
                            .filter { it.lossValue <= cfg.seedMaxLossRate }
                            .map { it.ip }
                        if (performers.isNotEmpty()) {
                            val pool = stateRepo.commitRoundSuccess(
                                profile = targetProfile,
                                bestRow = outcome.best,
                                rows = outcome.rows,
                                roundType = "seed",
                                seedCapacity = cfg.seedCount,
                                performers = performers,
                                replaceSeeds = false,
                            )
                            val elapsedSec = (System.currentTimeMillis() - startMs) / 1000
                            logTopResults(targetProfile, outcome.rows, "种子轮命中", outcome.best.ip, elapsedSec)
                            logRepo.info(LogCategory.SEED, "[${targetProfile.label}] 种子池已刷新：达标 ${performers.size} 个，当前 ${pool.size}/${cfg.seedCount}")
                            return@withContext true
                        }
                        seedRoundFailed = true
                        logRepo.warn(LogCategory.SEED, "[${targetProfile.label}] 种子轮结果丢包率超标（>${cfg.seedMaxLossRate}），自动转入全量测速")
                    }

                    is ProcessOutcome.Cancelled -> {
                        val oldIp = stateRepo.current.profileState(targetProfile).bestIp.ifEmpty { "无" }
                        logRepo.warn(LogCategory.CFST, "测速已手动终止，保留【${targetProfile.label}】原优选 IP: $oldIp")
                        return@withContext false
                    }

                    is ProcessOutcome.NoResult -> {
                        seedRoundFailed = true
                        logRepo.warn(LogCategory.SEED, "[${targetProfile.label}] 种子轮 ${seeds.size} 个 IP 均未达标（延迟/速度/丢包），自动转入全量测速")
                    }

                    is ProcessOutcome.Failure -> {
                        seedRoundFailed = true
                        logRepo.warn(LogCategory.SEED, "[${targetProfile.label}] 种子轮异常（${outcome.message}），转入全量测速")
                    }
                }
            } else if (!forceFull && cfg.seedCount > 0) {
                logRepo.info(LogCategory.SEED, "[${targetProfile.label}] 种子池为空，直接进入全量测速")
            }

            if (cancelFlag.get()) {
                logRepo.warn(LogCategory.CFST, "测速已手动终止")
                return@withContext false
            }

            // 第二步：全量轮
            logRepo.info(
                LogCategory.CFST,
                "[${targetProfile.label}] 进入全量测速（IP 段数: ${stateRepo.current.ipRangeCount}，端口 ${cfg.effectiveTestPort}，丢包上限 ${cfg.maxLossRate}）"
            )
            val fullCmd = buildCommand(bin, cfg, seedIps = null)
            when (val outcome = executeCfstProcess(fullCmd, targetProfile, isSeedRound = false)) {
                is ProcessOutcome.Success -> {
                    val rankedClean = outcome.rows
                        .filter { it.speedValue > 0.0 && it.lossValue <= cfg.seedMaxLossRate }
                        .map { it.ip }
                    val pool = stateRepo.commitRoundSuccess(
                        profile = targetProfile,
                        bestRow = outcome.best,
                        rows = outcome.rows,
                        roundType = "full",
                        seedCapacity = cfg.seedCount,
                        performers = rankedClean,
                        replaceSeeds = seedRoundFailed,
                    )
                    val elapsedSec = (System.currentTimeMillis() - startMs) / 1000
                    logTopResults(targetProfile, outcome.rows, "全量轮完成", outcome.best.ip, elapsedSec)
                    if (seedRoundFailed) {
                        logRepo.info(
                            LogCategory.SEED,
                            "[${targetProfile.label}] 种子池已换血：淘汰旧失效种子，新入选 ${rankedClean.size} 个（丢包<=${cfg.seedMaxLossRate}），当前 ${pool.size}/${cfg.seedCount}"
                        )
                    } else {
                        logRepo.info(
                            LogCategory.SEED,
                            "[${targetProfile.label}] 种子池已更新：新入选 ${rankedClean.size} 个（丢包<=${cfg.seedMaxLossRate}），当前 ${pool.size}/${cfg.seedCount}"
                        )
                    }
                    true
                }

                is ProcessOutcome.Cancelled -> {
                    val oldIp = stateRepo.current.profileState(targetProfile).bestIp.ifEmpty { "无" }
                    logRepo.warn(LogCategory.CFST, "全量测速已手动终止，保留【${targetProfile.label}】原优选 IP: $oldIp")
                    false
                }

                is ProcessOutcome.NoResult -> {
                    val msg = "全量测速未发现可用 IP（请检查网络直连状态或端口 ${cfg.effectiveTestPort}）"
                    logRepo.error(LogCategory.CFST, msg)
                    stateRepo.commitRoundFailure(targetProfile, msg)
                    false
                }

                is ProcessOutcome.Failure -> {
                    logRepo.error(LogCategory.CFST, "测速失败（保留旧 IP）: ${outcome.message}")
                    stateRepo.commitRoundFailure(targetProfile, outcome.message)
                    false
                }
            }
        } catch (e: Exception) {
            val msg = e.message ?: e.javaClass.simpleName
            logRepo.error(LogCategory.CFST, "测速发生未预期异常: $msg")
            stateRepo.commitRoundFailure(targetProfile, msg)
            false
        } finally {
            activeProcess = null
            runningFlag.set(false)
            _progress.value = CfstProgress(running = false, targetProfile = targetProfile, phase = TestPhase.IDLE)
        }
    }

    suspend fun refreshCloudflareIpList(): Boolean = withContext(Dispatchers.IO) {
        logRepo.info(LogCategory.NETWORK, "正在从 Cloudflare 官方更新 IPv4 段列表...")
        val client = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
        try {
            val req = Request.Builder()
                .url(CF_IPV4_URL)
                .header("User-Agent", "Mozilla/5.0")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw RuntimeException("HTTP ${resp.code}")
                }
                val body = resp.body?.string().orEmpty()
                val cidrs = body.lines()
                    .map { it.trim() }
                    .filter { StateRepository.CIDR_REGEX.matches(it) }
                if (cidrs.size < 5) {
                    throw RuntimeException("返回 IPv4 段数量异常（${cidrs.size}）")
                }
                stateRepo.saveIpRanges(cidrs)
                logRepo.success(LogCategory.NETWORK, "Cloudflare IPv4 段列表更新成功（共 ${cidrs.size} 段）")
                true
            }
        } catch (e: Exception) {
            logRepo.error(LogCategory.NETWORK, "更新 Cloudflare IPv4 段失败（继续使用本地列表）: ${e.message}")
            false
        }
    }

    private fun buildCommand(bin: File, cfg: AppConfig, seedIps: List<String>?): List<String> {
        val cmd = mutableListOf(
            bin.absolutePath,
            "-t", cfg.pingCount.toString(),
            "-dn", cfg.downloadCount.toString(),
            "-dt", cfg.downloadTimeSec.toString(),
            "-tp", cfg.effectiveTestPort.toString(),
            "-p", "10",
            "-o", stateRepo.resultTmpFile.absolutePath,
        )
        if (!seedIps.isNullOrEmpty()) {
            cmd += listOf(
                "-ip", seedIps.joinToString(","),
                "-tl", cfg.seedMaxLatencyMs.toString(),
                "-sl", cfg.seedMinSpeedMb.toString(),
                "-tlr", cfg.seedMaxLossRate.toString(),
            )
        } else {
            if (stateRepo.ipListFile.exists()) {
                cmd += listOf("-f", stateRepo.ipListFile.absolutePath)
            }
            cmd += listOf("-tlr", cfg.maxLossRate.toString())
        }
        val extra = splitArgs(cfg.cfstExtraArgs)
        if (extra.isNotEmpty()) {
            cmd += extra
        }
        return cmd
    }

    private sealed class ProcessOutcome {
        data class Success(val best: CfstResultRow, val rows: List<CfstResultRow>) : ProcessOutcome()
        object NoResult : ProcessOutcome()
        object Cancelled : ProcessOutcome()
        data class Failure(val message: String) : ProcessOutcome()
    }

    private fun executeCfstProcess(
        cmd: List<String>,
        targetProfile: NetworkProfile,
        isSeedRound: Boolean,
    ): ProcessOutcome {
        val tmpFile = stateRepo.resultTmpFile
        if (tmpFile.exists()) tmpFile.delete()

        val pb = ProcessBuilder(cmd).apply {
            directory(stateRepo.workDir)
            redirectErrorStream(true)
        }
        val env = pb.environment()
        listOf("http_proxy", "https_proxy", "all_proxy", "no_proxy", "HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY", "NO_PROXY")
            .forEach { env.remove(it) }
        if (stateRepo.caCertFile.exists()) {
            env["SSL_CERT_FILE"] = stateRepo.caCertFile.absolutePath
        }

        val proc = try {
            pb.start()
        } catch (e: Exception) {
            return ProcessOutcome.Failure("启动 cfst 进程失败: ${e.message}")
        }
        activeProcess = proc

        try {
            proc.outputStream.close()
        } catch (_: Exception) {
        }

        var currentPhase = if (isSeedRound) TestPhase.SEED_LATENCY else TestPhase.FULL_LATENCY
        _progress.value = CfstProgress(
            running = true,
            targetProfile = targetProfile,
            phase = currentPhase,
            detailText = "启动中...",
        )

        var lastLoggedBucket = -1
        var lastErrorLine = ""

        fun handleProgressInSlice(slice: String, phase: TestPhase) {
            val latestProgress = PROGRESS_REGEX.findAll(slice).lastOrNull() ?: return
            val cur = latestProgress.groupValues[1].toIntOrNull() ?: 0
            val tot = latestProgress.groupValues[2].toIntOrNull() ?: 0
            val avail = latestProgress.groupValues.getOrNull(3)?.toIntOrNull()
            val detail = if (avail != null) "$cur / $tot · 可用 $avail" else "$cur / $tot"
            _progress.value = CfstProgress(
                running = true,
                targetProfile = targetProfile,
                phase = phase,
                current = cur,
                total = tot,
                available = avail,
                detailText = detail,
            )

            if (tot > 0) {
                val isDownload = phase == TestPhase.SEED_DOWNLOAD || phase == TestPhase.FULL_DOWNLOAD
                if (isDownload) {
                    if (cur > 0 && cur > lastLoggedBucket) {
                        lastLoggedBucket = cur
                        logRepo.info(LogCategory.CFST, "${phase.label}: $cur / $tot")
                    }
                } else {
                    val pct = (cur * 100) / tot
                    val bucket = (pct / 25) * 25
                    if (bucket >= 25 && bucket > lastLoggedBucket) {
                        lastLoggedBucket = bucket
                        val availTxt = avail?.let { "，可用 $it" }.orEmpty()
                        logRepo.info(LogCategory.CFST, "${phase.label}: $cur / $tot ($pct%$availTxt)")
                    }
                }
            }
        }

        fun processSegment(raw: String) {
            val cleaned = ANSI_REGEX.replace(raw, "").trim()
            if (cleaned.isEmpty()) return

            // 按出现顺序分段处理，避免延迟收尾 5955/5955 被错算到紧随其后的下载阶段
            val banners = PHASE_BANNER_REGEX.findAll(cleaned).toList()
            if (banners.isNotEmpty()) {
                var cursor = 0
                for (match in banners) {
                    if (match.range.first > cursor) {
                        handleProgressInSlice(cleaned.substring(cursor, match.range.first), currentPhase)
                    }
                    val banner = match.value.trim()
                    val newPhase = when {
                        banner.startsWith("开始延迟测速") -> if (isSeedRound) TestPhase.SEED_LATENCY else TestPhase.FULL_LATENCY
                        banner.startsWith("开始下载测速") -> if (isSeedRound) TestPhase.SEED_DOWNLOAD else TestPhase.FULL_DOWNLOAD
                        else -> currentPhase
                    }
                    currentPhase = newPhase
                    lastLoggedBucket = -1
                    _progress.value = CfstProgress(
                        running = true,
                        targetProfile = targetProfile,
                        phase = newPhase,
                        detailText = banner,
                    )
                    logRepo.info(LogCategory.CFST, banner)
                    cursor = match.range.last + 1
                }
                if (cursor < cleaned.length) {
                    handleProgressInSlice(cleaned.substring(cursor), currentPhase)
                }
                return
            }

            if (PROGRESS_REGEX.containsMatchIn(cleaned)) {
                handleProgressInSlice(cleaned, currentPhase)
                return
            }

            // 3. 记录短错误行（过滤掉含 ASCII 进度条的大段）
            if (!cleaned.contains("[__") && !cleaned.contains("[--") && cleaned.length <= 240) {
                if (cleaned.contains("失败") || cleaned.contains("错误") || cleaned.contains("error", ignoreCase = true)) {
                    logRepo.warn(LogCategory.CFST, cleaned)
                    lastErrorLine = cleaned
                }
            }
        }

        try {
            InputStreamReader(proc.inputStream, StandardCharsets.UTF_8).use { reader ->
                val buf = StringBuilder()
                val chunk = CharArray(1024)
                while (true) {
                    val n = reader.read(chunk)
                    if (n < 0) break
                    for (i in 0 until n) {
                        val ch = chunk[i]
                        if (ch == '\r' || ch == '\n' || ch == '\b') {
                            if (buf.isNotEmpty()) {
                                processSegment(buf.toString())
                                buf.setLength(0)
                            }
                        } else {
                            buf.append(ch)
                            // 仅在不在「开始...测速（...）」半句中、且缓冲区达到一定长度时切分，避免截断中文阶段提示
                            val str = if (buf.length >= 260) buf.toString() else null
                            if (str != null) {
                                val bannerStart = str.lastIndexOf("开始")
                                val incompleteBanner = bannerStart >= 0 &&
                                    !str.substring(bannerStart).contains('）') &&
                                    !str.substring(bannerStart).contains(')') &&
                                    buf.length < 512
                                if (!incompleteBanner) {
                                    processSegment(str)
                                    buf.setLength(0)
                                }
                            }
                        }
                    }
                }
                if (buf.isNotEmpty()) {
                    processSegment(buf.toString())
                }
            }
        } catch (_: Exception) {
        }

        val exitCode = try {
            val finished = proc.waitFor(RUN_TIMEOUT_MIN, TimeUnit.MINUTES)
            if (!finished) {
                proc.destroyForcibly()
                return ProcessOutcome.Failure("cfst 运行超时（>${RUN_TIMEOUT_MIN} 分钟）")
            }
            proc.exitValue()
        } catch (_: InterruptedException) {
            proc.destroyForcibly()
            return ProcessOutcome.Cancelled
        } finally {
            activeProcess = null
        }

        if (cancelFlag.get()) {
            tmpFile.delete()
            return ProcessOutcome.Cancelled
        }

        if (!tmpFile.exists() || tmpFile.length() == 0L) {
            return if (exitCode == 0) {
                ProcessOutcome.NoResult
            } else {
                val hint = if (lastErrorLine.isNotEmpty()) "（$lastErrorLine）" else ""
                ProcessOutcome.Failure("cfst 未生成结果文件，退出码 $exitCode$hint")
            }
        }

        val rows = stateRepo.readResultRows(tmpFile)
        if (rows.isEmpty()) {
            tmpFile.delete()
            return ProcessOutcome.NoResult
        }

        val targetResultFile = stateRepo.resultFile(targetProfile)
        if (targetResultFile.exists()) {
            targetResultFile.delete()
        }
        if (!tmpFile.renameTo(targetResultFile)) {
            tmpFile.copyTo(targetResultFile, overwrite = true)
            tmpFile.delete()
        }

        return ProcessOutcome.Success(best = rows.first(), rows = rows)
    }

    private fun logTopResults(
        profile: NetworkProfile,
        rows: List<CfstResultRow>,
        title: String,
        bestIp: String,
        elapsedSec: Long,
    ) {
        logRepo.success(LogCategory.CFST, "[${profile.label}] $title（耗时 ${elapsedSec}s）→ 最优 IP: $bestIp")
        rows.take(3).forEachIndexed { idx, row ->
            logRepo.info(LogCategory.CFST, "  Top ${idx + 1}: ${row.formatSummary()}")
        }
    }

    private fun splitArgs(raw: String): List<String> {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return emptyList()
        return trimmed.split(Regex("""\s+""")).filter { it.isNotEmpty() }
    }

    companion object {
        private const val CF_IPV4_URL = "https://www.cloudflare.com/ips-v4"
        private const val RUN_TIMEOUT_MIN = 20L
        private val ANSI_REGEX = Regex("""\u001B\[[0-9;]*[A-Za-z]""")
        private val PHASE_BANNER_REGEX = Regex("""开始(?:延迟|下载)测速[（(][^）)\r\n]*[）)]""")
        private val PROGRESS_REGEX = Regex("""(\d+)\s*/\s*(\d+)\s*\[[^\]]*](?:\s*可用:\s*(\d+))?""")
    }
}
