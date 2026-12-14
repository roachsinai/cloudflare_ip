package com.gfw.optimalsub.proxy

import com.gfw.optimalsub.core.AppConfig
import com.gfw.optimalsub.core.ConfigRepository
import com.gfw.optimalsub.core.LogCategory
import com.gfw.optimalsub.core.LogRepository
import com.gfw.optimalsub.core.NetworkProfile
import com.gfw.optimalsub.core.StateRepository
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import java.util.concurrent.TimeUnit

data class UpstreamResponse(
    val body: ByteArray,
    val headers: Map<String, String>,
    val contentType: String,
    val method: String,
    val fromCache: Boolean,
)

/**
 * 上游订阅拉取器（带缓存与三级自动回退）：
 * - cf_ip : 通过当前优选 IP（或原节点 IP）+ 正确 SNI 直连 Cloudflare 边缘
 * - direct: 普通 DNS 直连
 * - proxy : 可选本地代理（配置 upstream_proxy 后优先尝试）
 */
class UpstreamFetcher(
    private val configRepo: ConfigRepository,
    private val stateRepo: StateRepository,
    private val logRepo: LogRepository,
) {
    private val lock = Any()
    private var cachedUrl: String = ""
    private var cachedBody: ByteArray? = null
    private var cachedHeaders: Map<String, String> = emptyMap()
    private var cachedContentType: String = "text/yaml; charset=utf-8"
    private var cachedMethod: String = ""
    private var cachedAtMs: Long = 0L

    fun invalidateCache() {
        synchronized(lock) {
            cachedBody = null
            cachedAtMs = 0L
        }
    }

    fun fetch(userAgent: String, profile: NetworkProfile = stateRepo.current.activeProfile): UpstreamResponse {
        val cfg = configRepo.current
        val subUrl = cfg.subUrl.trim()
        if (subUrl.isEmpty()) {
            throw IllegalStateException("尚未配置上游订阅地址 sub_url，请先在「设置」中填入")
        }

        synchronized(lock) {
            val now = System.currentTimeMillis()
            val bodyHit = cachedBody
            if (bodyHit != null && cachedUrl == subUrl && cfg.upstreamCacheSeconds > 0 &&
                (now - cachedAtMs) < cfg.upstreamCacheSeconds * 1000L
            ) {
                return UpstreamResponse(
                    body = bodyHit,
                    headers = cachedHeaders,
                    contentType = cachedContentType,
                    method = cachedMethod,
                    fromCache = true,
                )
            }

            val order = buildMethodOrder(cfg)
            var lastErr = ""

            for (method in order) {
                try {
                    val result = when (method) {
                        METHOD_CF_IP -> fetchViaCfIp(cfg, userAgent, profile)
                        METHOD_PROXY -> fetchViaProxy(cfg, userAgent)
                        else -> fetchDirect(cfg, userAgent)
                    }
                    cachedUrl = subUrl
                    cachedBody = result.body
                    cachedHeaders = result.headers
                    cachedContentType = result.contentType
                    cachedMethod = method
                    cachedAtMs = System.currentTimeMillis()
                    stateRepo.updateFetchMethod(method)
                    return result
                } catch (e: Exception) {
                    lastErr = "$method: ${e.message}"
                    logRepo.warn(LogCategory.SUB, "上游拉取（$method 方式）失败: ${e.message}")
                }
            }
            throw RuntimeException("所有拉取方式均失败（$lastErr）")
        }
    }

    private fun buildMethodOrder(cfg: AppConfig): List<String> {
        val hasProxy = cfg.upstreamProxy.isNotBlank()
        var preferred = stateRepo.current.fetchMethod
        if (preferred !in listOf(METHOD_CF_IP, METHOD_DIRECT, METHOD_PROXY)) preferred = ""
        if (preferred == METHOD_PROXY && !hasProxy) preferred = ""

        val order = mutableListOf<String>()
        if (preferred.isNotEmpty()) order.add(preferred)
        if (hasProxy && METHOD_PROXY !in order) {
            order.add(0, METHOD_PROXY)
        }
        for (m in listOf(METHOD_CF_IP, METHOD_DIRECT)) {
            if (m !in order) order.add(m)
        }
        return order
    }

    private fun fetchViaCfIp(cfg: AppConfig, userAgent: String, profile: NetworkProfile): UpstreamResponse {
        val state = stateRepo.current
        val edgeIp = state.profileState(profile).bestIp
            .ifEmpty { state.bestIp }
            .ifEmpty { cfg.effectiveOrigIp }
        if (edgeIp.isEmpty()) {
            throw RuntimeException("无可用 CF 边缘 IP（尚未测速且未解析出原 IP）")
        }
        val parsed = cfg.parsed
        val subHost = parsed.subHost ?: throw RuntimeException("无法解析订阅域名")
        val sniCandidates = listOfNotNull(subHost, parsed.origSni).distinct()
        val errors = mutableListOf<String>()

        for (sni in sniCandidates) {
            try {
                val targetUrl = if (sni == subHost) {
                    cfg.subUrl
                } else {
                    "${parsed.scheme}://$sni:${parsed.subPort}${parsed.subPath}"
                }
                val pinnedDns = object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> {
                        return listOf(InetAddress.getByName(edgeIp))
                    }
                }
                val client = OkHttpClient.Builder()
                    .dns(pinnedDns)
                    .proxy(Proxy.NO_PROXY)
                    .connectTimeout(FETCH_TIMEOUT_SEC, TimeUnit.SECONDS)
                    .readTimeout(FETCH_TIMEOUT_SEC, TimeUnit.SECONDS)
                    .build()
                return executeRequest(client, targetUrl, userAgent, METHOD_CF_IP)
            } catch (e: Exception) {
                errors.add("$sni@$edgeIp: ${e.message}")
            }
        }
        throw RuntimeException(errors.joinToString("; ").ifEmpty { "无可用边缘 IP/SNI" })
    }

    private fun fetchDirect(cfg: AppConfig, userAgent: String): UpstreamResponse {
        val client = OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .connectTimeout(FETCH_TIMEOUT_SEC, TimeUnit.SECONDS)
            .readTimeout(FETCH_TIMEOUT_SEC, TimeUnit.SECONDS)
            .build()
        return executeRequest(client, cfg.subUrl, userAgent, METHOD_DIRECT)
    }

    private fun fetchViaProxy(cfg: AppConfig, userAgent: String): UpstreamResponse {
        val proxySpec = parseProxy(cfg.upstreamProxy)
        val client = OkHttpClient.Builder()
            .proxy(proxySpec)
            .connectTimeout(FETCH_TIMEOUT_SEC, TimeUnit.SECONDS)
            .readTimeout(FETCH_TIMEOUT_SEC, TimeUnit.SECONDS)
            .build()
        return executeRequest(client, cfg.subUrl, userAgent, METHOD_PROXY)
    }

    private fun executeRequest(
        client: OkHttpClient,
        url: String,
        userAgent: String,
        method: String,
    ): UpstreamResponse {
        val ua = userAgent.ifBlank { "ClashMetaForAndroid/2.11" }
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", ua)
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw RuntimeException("HTTP ${resp.code}")
            }
            val bytes = resp.body?.bytes() ?: ByteArray(0)
            if (bytes.isEmpty()) {
                throw RuntimeException("响应为空")
            }
            val headers = mutableMapOf<String, String>()
            for (name in resp.headers.names()) {
                headers[name.lowercase()] = resp.headers[name].orEmpty()
            }
            val ctype = headers["content-type"] ?: "text/yaml; charset=utf-8"
            return UpstreamResponse(
                body = bytes,
                headers = headers,
                contentType = ctype,
                method = method,
                fromCache = false,
            )
        }
    }

    private fun parseProxy(raw: String): Proxy {
        val text = raw.trim()
        val withScheme = if ("://" in text) text else "http://$text"
        val uri = URI(withScheme)
        val host = uri.host ?: throw IllegalArgumentException("代理地址格式无效: $raw")
        val port = if (uri.port > 0) uri.port else 7890
        val type = if (uri.scheme?.lowercase()?.startsWith("socks") == true) {
            Proxy.Type.SOCKS
        } else {
            Proxy.Type.HTTP
        }
        return Proxy(type, InetSocketAddress(host, port))
    }

    companion object {
        const val METHOD_CF_IP = "cf_ip"
        const val METHOD_DIRECT = "direct"
        const val METHOD_PROXY = "proxy"
        private const val FETCH_TIMEOUT_SEC = 20L
    }
}
