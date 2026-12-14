package com.gfw.optimalsub.core

import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/**
 * 解析上游 sub_url（subconverter 格式），与桌面端 server.py 逻辑保持一致：
 * - 提取 vless://uuid@IP:PORT 中的原始 IP 与端口
 * - 提取 ws host / sni 作为 CF 边缘直连的备选 SNI
 * - 提取订阅本身的 scheme / host / port / path+query
 */
data class ParsedSubUrl(
    val scheme: String = "https",
    val subHost: String? = null,
    val subPort: Int = 443,
    val subPath: String = "/",
    val autoOrigIp: String? = null,
    val autoProxyPort: Int? = null,
    val origSni: String? = null,
)

object SubUrlParser {
    private val IP_PORT_AT_REGEX = Regex("""@(\d{1,3}(?:\.\d{1,3}){3}):(\d{1,5})""")
    private val IP_PORT_ENCODED_REGEX = Regex("""(\d{1,3}(?:\.\d{1,3}){3})%3A(\d{1,5})""", RegexOption.IGNORE_CASE)
    private val DOMAIN_REGEX = Regex("""[A-Za-z0-9.-]+\.[A-Za-z]{2,}""")

    fun parse(rawUrl: String): ParsedSubUrl {
        val url = rawUrl.trim()
        if (url.isEmpty()) return ParsedSubUrl()

        var scheme = "https"
        var subHost: String? = null
        var subPort = 443
        var subPath = "/"
        var query = ""

        try {
            val uri = URI(url)
            if (!uri.scheme.isNullOrBlank()) {
                scheme = uri.scheme.lowercase()
            }
            subHost = uri.host
            subPort = when {
                uri.port > 0 -> uri.port
                scheme == "http" -> 80
                else -> 443
            }
            val pathPart = uri.rawPath.orEmpty().ifEmpty { "/" }
            val queryPart = uri.rawQuery.orEmpty()
            query = queryPart
            subPath = if (queryPart.isNotEmpty()) "$pathPart?$queryPart" else pathPart
        } catch (_: Exception) {
            // 保留默认值
        }

        val (autoIp, autoPort) = extractOrigin(url, query)
        val origSni = extractWsHost(url, query)

        return ParsedSubUrl(
            scheme = scheme,
            subHost = subHost,
            subPort = subPort,
            subPath = subPath,
            autoOrigIp = autoIp,
            autoProxyPort = autoPort,
            origSni = origSni,
        )
    }

    private fun extractOrigin(subUrl: String, rawQuery: String): Pair<String?, Int?> {
        for (value in queryParamValues(rawQuery, "url")) {
            val inner = safeUrlDecode(value)
            val m = IP_PORT_AT_REGEX.find(inner)
            if (m != null) {
                return m.groupValues[1] to m.groupValues[2].toIntOrNull()
            }
        }
        val fallback = IP_PORT_ENCODED_REGEX.find(subUrl)
        if (fallback != null) {
            return fallback.groupValues[1] to fallback.groupValues[2].toIntOrNull()
        }
        val directAt = IP_PORT_AT_REGEX.find(safeUrlDecode(subUrl))
        if (directAt != null) {
            return directAt.groupValues[1] to directAt.groupValues[2].toIntOrNull()
        }
        return null to null
    }

    private fun extractWsHost(subUrl: String, rawQuery: String): String? {
        val candidates = mutableListOf<String>()
        for (value in queryParamValues(rawQuery, "url")) {
            candidates.add(safeUrlDecode(value))
        }
        candidates.add(safeUrlDecode(subUrl))

        for (inner in candidates) {
            val qIndex = inner.indexOf('?')
            if (qIndex < 0) continue
            val params = mutableMapOf<String, String>()
            inner.substring(qIndex + 1).split('&').forEach { part ->
                val eq = part.indexOf('=')
                if (eq > 0) {
                    val k = part.substring(0, eq).lowercase()
                    val v = safeUrlDecode(part.substring(eq + 1))
                    if (v.isNotEmpty()) params[k] = v
                }
            }
            for (key in listOf("host", "sni")) {
                var value = params[key]?.trim().orEmpty()
                if (value.count { it == ':' } == 1) {
                    value = value.substringBeforeLast(':')
                }
                if (DOMAIN_REGEX.matches(value)) {
                    return value
                }
            }
        }
        return null
    }

    private fun queryParamValues(rawQuery: String, targetKey: String): List<String> {
        if (rawQuery.isEmpty()) return emptyList()
        return rawQuery.split('&').mapNotNull { part ->
            val eq = part.indexOf('=')
            if (eq <= 0) return@mapNotNull null
            val key = safeUrlDecode(part.substring(0, eq))
            if (key == targetKey) part.substring(eq + 1) else null
        }
    }

    private fun safeUrlDecode(s: String): String {
        return try {
            URLDecoder.decode(s, StandardCharsets.UTF_8.name())
        } catch (_: Exception) {
            s
        }
    }
}
