package com.gfw.optimalsub.proxy

import com.gfw.optimalsub.core.ConfigRepository
import com.gfw.optimalsub.core.LogCategory
import com.gfw.optimalsub.core.LogRepository
import com.gfw.optimalsub.core.NetworkProfile
import com.gfw.optimalsub.core.StateRepository
import com.gfw.optimalsub.engine.CfstRunner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.nio.charset.StandardCharsets

data class LocalServerStatus(
    val running: Boolean = false,
    val port: Int = 9986,
    val lastError: String = "",
) {
    val subUrl: String
        get() = "http://127.0.0.1:$port/sub"
}

/**
 * 轻量本地 HTTP/1.1 订阅重写服务器（仅绑定 127.0.0.1），
 * 实现与桌面端 server.py 兼容的 /sub、/status、/best、/ip、/result.csv。
 * 按用户需求：/sub 只负责拉取并替换优选 IP，不会自动触发测速。
 */
class LocalSubServer(
    private val configRepo: ConfigRepository,
    private val stateRepo: StateRepository,
    private val logRepo: LogRepository,
    private val upstreamFetcher: UpstreamFetcher,
    private val cfstRunner: CfstRunner,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null

    private val _status = MutableStateFlow(LocalServerStatus(port = configRepo.current.serverPort))
    val status: StateFlow<LocalServerStatus> = _status.asStateFlow()

    val isRunning: Boolean
        get() = _status.value.running

    fun start(): Boolean {
        synchronized(lock) {
            val port = configRepo.current.serverPort
            if (_status.value.running && _status.value.port == port && serverSocket?.isClosed == false) {
                return true
            }
            stopLocked()
            return try {
                val ss = ServerSocket(port, 32, InetAddress.getByName("127.0.0.1")).apply {
                    reuseAddress = true
                }
                serverSocket = ss
                _status.value = LocalServerStatus(running = true, port = port, lastError = "")
                logRepo.success(LogCategory.SUB, "本地订阅服务已启动: http://127.0.0.1:$port/sub")
                acceptJob = scope.launch { acceptLoop(ss) }
                true
            } catch (e: Exception) {
                val msg = "无法监听 127.0.0.1:$port: ${e.message}"
                _status.value = LocalServerStatus(running = false, port = port, lastError = msg)
                logRepo.error(LogCategory.SUB, msg)
                false
            }
        }
    }

    fun stop() {
        synchronized(lock) {
            val wasRunning = _status.value.running
            stopLocked()
            if (wasRunning) {
                logRepo.info(LogCategory.SUB, "本地订阅服务已停止")
            }
        }
    }

    private fun stopLocked() {
        acceptJob?.cancel()
        acceptJob = null
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        _status.value = LocalServerStatus(running = false, port = configRepo.current.serverPort)
    }

    private suspend fun acceptLoop(ss: ServerSocket) {
        while (scope.isActive && !ss.isClosed) {
            try {
                val client = ss.accept()
                scope.launch { handleClient(client) }
            } catch (_: SocketException) {
                break
            } catch (e: Exception) {
                if (!ss.isClosed) {
                    logRepo.warn(LogCategory.SUB, "接收本地连接异常: ${e.message}")
                }
            }
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { sock ->
            try {
                sock.soTimeout = 30_000
                val input = BufferedInputStream(sock.getInputStream())
                val output = BufferedOutputStream(sock.getOutputStream())

                val reqLine = readLineAscii(input) ?: return
                val parts = reqLine.trim().split(' ')
                if (parts.size < 2) {
                    sendText(output, 400, "Bad Request", "invalid request")
                    return
                }
                val method = parts[0].uppercase()
                val rawTarget = parts[1]

                val headers = mutableMapOf<String, String>()
                while (true) {
                    val line = readLineAscii(input) ?: break
                    if (line.isEmpty()) break
                    val colon = line.indexOf(':')
                    if (colon > 0) {
                        headers[line.substring(0, colon).trim().lowercase()] =
                            line.substring(colon + 1).trim()
                    }
                }

                val pathOnly = rawTarget.substringBefore('?').trimEnd('/').ifEmpty { "/" }
                val query = rawTarget.substringAfter('?', "")
                val profile = resolveProfile(query)
                val isHead = method == "HEAD"

                when (pathOnly) {
                    "/sub" -> handleSub(output, headers["user-agent"].orEmpty(), profile, isHead)
                    "/", "/status" -> handleStatus(output, isHead)
                    "/best" -> handleBest(output, profile, isHead)
                    "/ip" -> handleIp(output, profile, isHead)
                    "/result.csv" -> handleResultCsv(output, profile, isHead)
                    else -> sendJson(
                        output,
                        404,
                        JSONObject().apply {
                            put("error", "not found")
                            put("endpoints", JSONArray(listOf("/sub", "/status", "/best", "/ip", "/result.csv")))
                        },
                        isHead,
                    )
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun resolveProfile(query: String): NetworkProfile {
        if (query.isNotEmpty()) {
            query.split('&').forEach { pair ->
                val eq = pair.indexOf('=')
                if (eq > 0 && pair.substring(0, eq).equals("profile", ignoreCase = true)) {
                    NetworkProfile.fromId(pair.substring(eq + 1))?.let { return it }
                }
            }
        }
        return stateRepo.current.activeProfile
    }

    private fun handleSub(
        output: BufferedOutputStream,
        userAgent: String,
        profile: NetworkProfile,
        isHead: Boolean,
    ) {
        val cfg = configRepo.current
        val startMs = System.currentTimeMillis()
        val upstream = try {
            upstreamFetcher.fetch(userAgent, profile)
        } catch (e: Exception) {
            val msg = "上游订阅获取失败: ${e.message}"
            logRepo.error(LogCategory.SUB, "/sub[${profile.label}] 拉取失败: ${e.message}")
            sendText(output, 502, "Bad Gateway", msg, isHead = isHead)
            return
        }

        val bestIp = stateRepo.current.profileState(profile).bestIp
        val origIp = cfg.effectiveOrigIp
        var bodyBytes = upstream.body
        var replaced = false

        if (bestIp.isNotEmpty() && origIp.isNotEmpty()) {
            val bodyText = String(bodyBytes, StandardCharsets.UTF_8)
            if (bodyText.contains(origIp)) {
                bodyBytes = bodyText.replace(origIp, bestIp).toByteArray(StandardCharsets.UTF_8)
                replaced = true
            } else {
                logRepo.warn(LogCategory.SUB, "上游订阅内容中未找到原服务器地址 $origIp，未执行替换")
            }
        } else if (bestIp.isNotEmpty() && origIp.isEmpty()) {
            val bodyText = String(bodyBytes, StandardCharsets.UTF_8)
            val detected = YAML_SERVER_REGEX.findAll(bodyText)
                .map { it.groupValues[1].trim() }
                .filter { it.isNotEmpty() && it != "127.0.0.1" && it != "localhost" }
                .distinct()
                .take(4)
                .toList()
            val hint = if (detected.isNotEmpty()) {
                "；订阅内探测到节点 server: ${detected.joinToString(", ")}，可到「设置 → 要替换的原服务器地址」填入"
            } else {
                "；请到「设置 → 要替换的原服务器地址」手动填写原节点 IP/域名"
            }
            logRepo.warn(LogCategory.SUB, "未识别到原服务器地址，本次透传未替换$hint")
        }

        val extraHeaders = linkedMapOf<String, String>()
        for (key in FORWARD_HEADERS) {
            upstream.headers[key]?.let { extraHeaders[key] = it }
        }
        if (cfg.profileUpdateHours > 0) {
            extraHeaders["profile-update-interval"] = cfg.profileUpdateHours.toString()
        } else {
            extraHeaders.remove("profile-update-interval")
        }

        sendBytes(
            output = output,
            code = 200,
            reason = "OK",
            body = bodyBytes,
            contentType = upstream.contentType,
            extraHeaders = extraHeaders,
            isHead = isHead,
        )

        val costMs = System.currentTimeMillis() - startMs
        val cacheTag = if (upstream.fromCache) "缓存命中" else "方式=${upstream.method}"
        val ipTag = if (replaced) "$origIp → $bestIp" else (bestIp.ifEmpty { "该档案尚无优选，透传原IP" })
        logRepo.success(
            LogCategory.SUB,
            "/sub 响应成功（档案=${profile.label}，$cacheTag，替换=$replaced，$ipTag，${bodyBytes.size}B，${costMs}ms）"
        )
    }

    private fun handleStatus(output: BufferedOutputStream, isHead: Boolean) {
        val cfg = configRepo.current
        val s = stateRepo.current
        fun profileJson(p: NetworkProfile): JSONObject {
            val ps = s.profileState(p)
            return JSONObject().apply {
                put("best_ip", ps.bestIp)
                put("latency_ms", ps.bestLatency)
                put("speed_mb", ps.bestSpeed)
                put("region", ps.bestRegion)
                put("last_round", ps.lastRound)
                put("updated_at_ms", ps.updatedAtMs)
                put("last_error", ps.lastError)
                put("seeds", JSONArray(ps.seeds))
            }
        }
        val json = JSONObject().apply {
            put("active_profile", s.activeProfile.id)
            put("auto_follow_network", s.autoFollowNetwork)
            put("best_ip", s.bestIp)
            put("orig_ip", cfg.effectiveOrigIp)
            put("test_port", cfg.effectiveTestPort)
            put("running", cfstRunner.isRunning)
            put("last_round", s.lastRound)
            put("last_reason", s.lastReason)
            put("updated_at_ms", s.updatedAtMs)
            put("last_error", s.lastError)
            put("fetch_method", s.fetchMethod)
            put("sub_url_for_clash", cfg.localSubUrl)
            put("seeds", JSONArray(s.seeds))
            put("seed_count", cfg.seedCount)
            put("profiles", JSONObject().apply {
                put(NetworkProfile.WIFI.id, profileJson(NetworkProfile.WIFI))
                put(NetworkProfile.CELLULAR.id, profileJson(NetworkProfile.CELLULAR))
            })
        }
        sendJson(output, 200, json, isHead)
    }

    private fun handleBest(output: BufferedOutputStream, profile: NetworkProfile, isHead: Boolean) {
        val best = stateRepo.current.profileState(profile).bestIp
        if (best.isNotEmpty()) {
            sendText(output, 200, "OK", best, isHead = isHead)
        } else {
            sendText(output, 503, "Service Unavailable", "${profile.label} 档案尚无优选结果", isHead = isHead)
        }
    }

    private fun handleIp(output: BufferedOutputStream, profile: NetworkProfile, isHead: Boolean) {
        val ps = stateRepo.current.profileState(profile)
        val rowsArray = JSONArray()
        ps.resultRows.forEach { row ->
            rowsArray.put(JSONObject().apply {
                put("rank", row.rank)
                put("ip", row.ip)
                put("latency", row.latencyMs)
                put("loss", row.loss)
                put("speed", row.speedMb)
                put("region", row.region)
            })
        }
        val json = JSONObject().apply {
            put("profile", profile.id)
            put("best_ip", ps.bestIp)
            put("running", cfstRunner.isRunning)
            put("round_type", ps.lastRound)
            put("count", ps.resultRows.size)
            put("rows", rowsArray)
        }
        sendJson(output, 200, json, isHead)
    }

    private fun handleResultCsv(output: BufferedOutputStream, profile: NetworkProfile, isHead: Boolean) {
        val file = stateRepo.resultFile(profile)
        if (!file.exists()) {
            sendText(output, 404, "Not Found", "${profile.label} 档案尚未生成测速结果", isHead = isHead)
            return
        }
        sendBytes(output, 200, "OK", file.readBytes(), "text/csv; charset=utf-8", isHead = isHead)
    }

    private fun sendJson(output: BufferedOutputStream, code: Int, obj: JSONObject, isHead: Boolean) {
        val reason = if (code == 200) "OK" else "Not Found"
        sendBytes(
            output = output,
            code = code,
            reason = reason,
            body = obj.toString(2).toByteArray(StandardCharsets.UTF_8),
            contentType = "application/json; charset=utf-8",
            isHead = isHead,
        )
    }

    private fun sendText(
        output: BufferedOutputStream,
        code: Int,
        reason: String,
        text: String,
        contentType: String = "text/plain; charset=utf-8",
        isHead: Boolean = false,
    ) {
        sendBytes(
            output = output,
            code = code,
            reason = reason,
            body = text.toByteArray(StandardCharsets.UTF_8),
            contentType = contentType,
            isHead = isHead,
        )
    }

    private fun sendBytes(
        output: BufferedOutputStream,
        code: Int,
        reason: String,
        body: ByteArray,
        contentType: String,
        extraHeaders: Map<String, String> = emptyMap(),
        isHead: Boolean = false,
    ) {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n")
        sb.append("Content-Type: ").append(contentType).append("\r\n")
        sb.append("Content-Length: ").append(body.size).append("\r\n")
        sb.append("Connection: close\r\n")
        sb.append("Server: OptimalSub-Android/1.0\r\n")
        extraHeaders.forEach { (k, v) ->
            sb.append(k).append(": ").append(v).append("\r\n")
        }
        sb.append("\r\n")
        output.write(sb.toString().toByteArray(StandardCharsets.ISO_8859_1))
        if (!isHead) {
            output.write(body)
        }
        output.flush()
    }

    private fun readLineAscii(input: BufferedInputStream): String? {
        val baos = ByteArrayOutputStream()
        var prev = -1
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (baos.size() == 0) null else baos.toString("ISO-8859-1")
            }
            if (b == '\n'.code) {
                val bytes = baos.toByteArray()
                val len = if (prev == '\r'.code && bytes.isNotEmpty()) bytes.size - 1 else bytes.size
                return String(bytes, 0, len, StandardCharsets.ISO_8859_1)
            }
            baos.write(b)
            prev = b
        }
    }

    companion object {
        private val YAML_SERVER_REGEX = Regex("""\bserver:\s*['"]?([A-Za-z0-9._-]+)['"]?""")
        private val FORWARD_HEADERS = listOf(
            "subscription-userinfo",
            "content-disposition",
            "profile-web-page-url",
            "profile-update-interval",
        )
    }
}
