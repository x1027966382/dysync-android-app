package com.example.dysync

import java.net.URI

/** 服务器地址规范化与 dysync:// 深链转换。 */
object ServerAddressUtils {

    const val DEFAULT_TARGET_URL = "http://192.168.5.9:10101"

    /**
     * 规范化目标地址：去空白、缺 scheme 时补 http://、去掉末尾的 "/"。
     * 末尾斜杠会让字符串前缀式的同源判断失效，所以统一在这里处理。
     */
    fun normalizeTargetUrl(raw: String): String {
        var url = raw.trim()
        if (url.isEmpty()) return DEFAULT_TARGET_URL
        if (!url.contains("://")) url = "http://$url"
        while (url.endsWith("/")) url = url.dropLast(1)
        return url
    }

    /**
     * 把 dysync:// 唤起链接转换成可加载的 http(s) 地址。
     * dysync://192.168.5.9:10101/path -> http://192.168.5.9:10101/path
     * dysyncs://... -> https://...
     * 无法解析或没有主机名时返回 null。
     */
    fun dysyncUriToHttp(raw: String): String? {
        val trimmed = raw.trim()
        val converted = when {
            trimmed.startsWith("dysyncs://", ignoreCase = true) ->
                "https://" + trimmed.substring("dysyncs://".length)
            trimmed.startsWith("dysync://", ignoreCase = true) ->
                "http://" + trimmed.substring("dysync://".length)
            trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true) -> trimmed
            else -> return null
        }
        val host = runCatching { URI(converted).host }.getOrNull()
        return if (host.isNullOrBlank()) null else normalizeTargetUrl(converted)
    }

    /** 两个 URL 是否同一主机（忽略 scheme/端口，NAS 经常跨端口跳转）。 */
    fun isSameHost(url: String, targetUrl: String): Boolean {
        val a = runCatching { URI(url).host }.getOrNull() ?: return false
        val b = runCatching { URI(targetUrl).host }.getOrNull() ?: return false
        return a.equals(b, ignoreCase = true)
    }
}
