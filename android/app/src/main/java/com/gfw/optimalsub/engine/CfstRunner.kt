package com.gfw.optimalsub.engine

import android.content.Context
import com.gfw.optimalsub.core.AppConfig
import com.gfw.optimalsub.core.CfstResultRow
import com.gfw.optimalsub.core.ConfigRepository
import com.gfw.optimalsub.core.LogCategory
import com.gfw.optimalsub.core.LogRepository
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
 */
class CfstRunner(
    private val context: Context,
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

        try {
            _progress.value = CfstProgress(running = true, phase = TestPhase.PREPARING, detailText = "检查运行环境...")
            stateRepo.ensureBundledAssets()

            val bin = cfstBinary
            if (!bin.exists()) {
                val msg = "未找到内置测速二进制: ${bin.absolutePath}"
                logRepo.error(LogCategory.CFST, msg)
                stateRepo.commitRoundFailure(msg)
                return@withContext false
            }

            val net = networkMonitor.inspectNow()
            networkMonitor.refresh()
            logRepo.info(LogCategory.NETWORK, "当前网络: ${net.statusText}")
            if (net.vpnStatus == VpnStatus.ROUTED_THROUGH_VPN) {
                logRepo.warn(LogCategory.NETWORK, "警告: 本 App 流量正经过 VPN，测速结果可能反映代理而非直连质量")
            }

            val cfg = configRepo.current
            val seeds = stateRepo.loadSeeds()
            stateRepo.markStarted(reason)
            logRepo.info(
                LogCategory.CFST,
                "开始优选（$reason，测速端口 ${cfg.effectiveTestPort}，参数 -t ${cfg.pingCount} -dn ${cfg.downloadCount} -dt ${cfg.downloadTimeSec}，种子数 ${seeds.size}）"
            )

            // 第一步：种子轮（除非强制全量或无种子）
            if (!forceFull && cfg.seedCount > 0 && seeds.isNotEmpty()) {
                logRepo.info(
                    LogCategory.SEED,
                    "进入种子轮：测试 ${seeds.size} 个历史优选 IP（达标门槛：延迟 <= ${cfg.seedMaxLatencyMs}ms 且 速度 >= ${cfg.seedMinSpeedMb} MB/s）"
                )
                val seedCmd = buildCommand(bin, cfg, seedIps = seeds)
                when (val outcome = executeCfstProcess(seedCmd, isSeedRound = true)) {
                    is ProcessOutcome.Success -> {
                        val performers = outcome.rows.map { it.ip }
                        val pool = stateRepo.commitRoundSuccess(
                            bestRow = outcome.best,
                            rows = outcome.rows,
                            roundType = "seed",
                            seedCapacity = cfg.seedCount,
                            performers = performers,
                        )
                        val elapsedSec = (System.currentTimeMillis() - startMs) / 1000
                        logTopResults(outcome.rows, "种子轮命中", outcome.best.ip, elapsedSec)
                        logRepo.info(LogCategory.SEED, "种子池已刷新：达标 ${performers.size} 个，当前池容量 ${pool.size}/${cfg.seedCount}")
                        return@withContext true
                    }

                    is ProcessOutcome.Cancelled -> {
                        logRepo.warn(LogCategory.CFST, "测速已手动终止，保留原有优选 IP: ${stateRepo.current.bestIp.ifEmpty { "无" }}")
                        return@withContext false
                    }

                    is ProcessOutcome.NoResult -> {
                        logRepo.warn(LogCategory.SEED, "种子轮 ${seeds.size} 个 IP 均未达标，自动转入全量测速")
                    }

                    is ProcessOutcome.Failure -> {
                        logRepo.warn(LogCategory.SEED, "种子轮异常（${outcome.message}），转入全量测速")
                    }
                }
            } else if (!forceFull && cfg.seedCount > 0) {
                logRepo.info(LogCategory.SEED, "种子池为空，直接进入全量测速")
            }

            if (cancelFlag.get()) {
                logRepo.warn(LogCategory.CFST, "测速已手动终止")
                return@withContext false
            }

            // 第二步：全量轮
            logRepo.info(LogCategory.CFST, "进入全量测速（IP 段数: ${stateRepo.current.ipRangeCount}，端口 ${cfg.effectiveTestPort}）")
            val fullCmd = buildCommand(bin, cfg, seedIps = null)
            when (val outcome = executeCfstProcess(fullCmd, isSeedRound = false)) {
                is ProcessOutcome.Success -> {
                    val ranked = outcome.rows.filter { it.speedValue > 0.0 }.map { it.ip }
                    val pool = stateRepo.commitRoundSuccess(
                        bestRow = outcome.best,
                        rows = outcome.rows,
                        roundType = "full",
                        seedCapacity = cfg.seedCount,
                        performers = ranked,
                    )
                    val elapsedSec = (System.currentTimeMillis() - startMs) / 1000
                    logTopResults(outcome.rows, "全量轮完成", outcome.best.ip, elapsedSec)
                    logRepo.info(LogCategory.SEED, "种子池已更新：新入选 ${ranked.size} 个，当前 ${pool.size}/${cfg.seedCount}")
                    true
                }

                is ProcessOutcome.Cancelled -> {
                    logRepo.warn(LogCategory.CFST, "全量测速已手动终止，保留原有优选 IP: ${stateRepo.current.bestIp.ifEmpty { "无" }}")
                    false
                }

                is ProcessOutcome.NoResult -> {
                    val msg = "全量测速未发现可用 IP（请检查网络直连状态或端口 ${cfg.effectiveTestPort}）"
                    logRepo.error(LogCategory.CFST, msg)
                    stateRepo.commitRoundFailure(msg)
                    false
                }

                is ProcessOutcome.Failure -> {
                    logRepo.error(LogCategory.CFST, "测速失败（保留旧 IP）: ${outcome.message}")
                    stateRepo.commitRoundFailure(outcome.message)
                    false
                }
            }
        } catch (e: Exception) {
            val msg = e.message ?: e.javaClass.simpleName
            logRepo.error(LogCategory.CFST, "测速发生未预期异常: $msg")
            stateRepo.commitRoundFailure(msg)
            false
        } finally {
            activeProcess = null
            runningFlag.set(false)
            _progress.value = CfstProgress(running = false, phase = TestPhase.IDLE)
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
            )
        } else if (stateRepo.ipListFile.exists()) {
            cmd += listOf("-f", stateRepo.ipListFile.absolutePath)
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

    private fun executeCfstProcess(cmd: List<String>, isSeedRound: Boolean): ProcessOutcome {
        val tmpFile = stateRepo.resultTmpFile
        if (tmpFile.exists()) tmpFile.delete()

        val pb = ProcessBuilder(cmd).apply {
            directory(stateRepo.workDir)
            redirectErrorStream(true)
        }
        // 剥离代理环境变量 + 指定 Android 可读的 CA 根证书路径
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

        // 立刻关闭 stdin，避免 cfst 结束时等待按回车卡住
        try {
            proc.outputStream.close()
        } catch (_: Exception) {
        }

        var currentPhase = if (isSeedRound) TestPhase.SEED_LATENCY else TestPhase.FULL_LATENCY
        _progress.value = CfstProgress(running = true, phase = currentPhase, detailText = "启动中...")

        var lastLoggedPct = -1
        var lastErrorLine = ""

        try {
            InputStreamReader(proc.inputStream, StandardCharsets.UTF_8).use { reader ->
                val buf = StringBuilder()
                val chunk = CharArray(1024)
                while (true) {
                    val n = reader.read(chunk)
                    if (n < 0) break
                    for (i in 0 until n) {
                        val ch = chunk[i]
                        if (ch == '\r' || ch == '\n') {
                            if (buf.isNotEmpty()) {
                                val segment = buf.toString().trim()
                                buf.setLength(0)
                                val parsedPhase = handleConsoleSegment(
                                    segment = segment,
                                    isSeedRound = isSeedRound,
                                    currentPhase = currentPhase,
                                    lastLoggedPct = lastLoggedPct,
                                    onPhaseChange = { newPhase ->
                                        currentPhase = newPhase
                                        lastLoggedPct = -1
                                    },
                                    onMilestoneLog = { pct -> lastLoggedPct = pct },
                                )
                                if (parsedPhase != null) {
                                    lastErrorLine = parsedPhase
                                }
                            }
                        } else {
                            buf.append(ch)
                        }
                    }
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

        // 原子替换 result.csv
        if (stateRepo.resultFile.exists()) {
            stateRepo.resultFile.delete()
        }
        if (!tmpFile.renameTo(stateRepo.resultFile)) {
            tmpFile.copyTo(stateRepo.resultFile, overwrite = true)
            tmpFile.delete()
        }

        return ProcessOutcome.Success(best = rows.first(), rows = rows)
    }

    /**
     * 解析 cfst 单行/单段控制台输出，更新进度状态并对关键里程碑做节流日志输出。
     * 若识别到错误提示行则返回该错误文本，否则返回 null。
     */
    private fun handleConsoleSegment(
        segment: String,
        isSeedRound: Boolean,
        currentPhase: TestPhase,
        lastLoggedPct: Int,
        onPhaseChange: (TestPhase) -> Unit,
        onMilestoneLog: (Int) -> Unit,
    ): String? {
        if (segment.isEmpty()) return null

        if (segment.contains("开始延迟测速")) {
            val phase = if (isSeedRound) TestPhase.SEED_LATENCY else TestPhase.FULL_LATENCY
            onPhaseChange(phase)
            _progress.value = CfstProgress(running = true, phase = phase, detailText = segment)
            logRepo.info(LogCategory.CFST, segment)
            return null
        }

        if (segment.contains("开始下载测速")) {
            val phase = if (isSeedRound) TestPhase.SEED_DOWNLOAD else TestPhase.FULL_DOWNLOAD
            onPhaseChange(phase)
            _progress.value = CfstProgress(running = true, phase = phase, detailText = segment)
            logRepo.info(LogCategory.CFST, segment)
            return null
        }

        val m = PROGRESS_REGEX.find(segment)
        if (m != null) {
            val cur = m.groupValues[1].toIntOrNull() ?: 0
            val tot = m.groupValues[2].toIntOrNull() ?: 0
            val avail = m.groupValues.getOrNull(3)?.toIntOrNull()
            val detail = if (avail != null) {
                "$cur / $tot · 可用 $avail"
            } else {
                "$cur / $tot"
            }
            _progress.value = CfstProgress(
                running = true,
                phase = currentPhase,
                current = cur,
                total = tot,
                available = avail,
                detailText = detail,
            )

            // 节流写关键日志：延迟测速每 25% 或完成时记一条；下载测速每完成 1 个或完成时记一条
            if (tot > 0) {
                val pct = (cur * 100) / tot
                val isDownload = currentPhase == TestPhase.SEED_DOWNLOAD || currentPhase == TestPhase.FULL_DOWNLOAD
                if (isDownload) {
                    if (cur > 0 && cur != lastLoggedPct) {
                        onMilestoneLog(cur)
                        logRepo.info(LogCategory.CFST, "${currentPhase.label}: $cur / $tot")
                    }
                } else {
                    val bucket = (pct / 25) * 25
                    if (bucket >= 25 && bucket > lastLoggedPct) {
                        onMilestoneLog(bucket)
                        val availTxt = avail?.let { "，可用 $it" }.orEmpty()
                        logRepo.info(LogCategory.CFST, "${currentPhase.label}: $cur / $tot ($pct%$availTxt)")
                    }
                }
            }
            return null
        }

        if (segment.contains("失败") || segment.contains("错误") || segment.contains("error", ignoreCase = true)) {
            logRepo.warn(LogCategory.CFST, segment)
            return segment
        }
        return null
    }

    private fun logTopResults(rows: List<CfstResultRow>, title: String, bestIp: String, elapsedSec: Long) {
        logRepo.success(LogCategory.CFST, "$title（耗时 ${elapsedSec}s）→ 最优 IP: $bestIp")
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
        private val PROGRESS_REGEX = Regex("""(\d+)\s*/\s*(\d+)(?:.*可用:\s*(\d+))?""")
    }
}
