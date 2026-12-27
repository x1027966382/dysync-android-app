package com.example.dysync

import android.content.Context
import androidx.preference.PreferenceManager
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI

/**
 * 代理与目标地址配置。
 *
 * 代理本身通过 androidx.webkit 的 ProxyController 应用到整个 WebView
 * （见 MainActivity.applyProxyConfig），这样 POST、Cookie、流媒体、
 * WebSocket 都走同一条通道，不再用 shouldInterceptRequest 手动转发
 * 请求——手动转发拿不到 POST body 和请求头，会让登录、上传、视频
 * 播放全部失效。
 */
object ProxyUtils {

    private const val PREFS_PROXY_ENABLED = "proxy_enabled"
    private const val PREFS_PROXY_HOST = "proxy_host"
    private const val PREFS_PROXY_PORT = "proxy_port"
    private const val PREFS_TARGET_URL = "target_url"

    const val DEFAULT_TARGET_URL = "http://192.168.5.9:10101"
    const val DEFAULT_PROXY_HOST = "192.168.5.9"
    const val DEFAULT_PROXY_PORT = 7890

    data class ProxyConfig(
        val enabled: Boolean = false,
        val host: String = DEFAULT_PROXY_HOST,
        val port: Int = DEFAULT_PROXY_PORT,
        val targetUrl: String = DEFAULT_TARGET_URL
    ) {
        /** 代理是否真的可用（开关打开且主机/端口合法）。 */
        val isUsable: Boolean
            get() = enabled && isValidHost(host) && isValidPort(port)
    }

    fun getProxyConfig(context: Context): ProxyConfig {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        return ProxyConfig(
            enabled = prefs.getBoolean(PREFS_PROXY_ENABLED, false),
            host = prefs.getString(PREFS_PROXY_HOST, DEFAULT_PROXY_HOST)?.trim()
                ?: DEFAULT_PROXY_HOST,
            port = prefs.getString(PREFS_PROXY_PORT, DEFAULT_PROXY_PORT.toString())
                ?.toIntOrNull() ?: DEFAULT_PROXY_PORT,
            targetUrl = normalizeTargetUrl(
                prefs.getString(PREFS_TARGET_URL, DEFAULT_TARGET_URL) ?: DEFAULT_TARGET_URL
            )
        )
    }

    /** 代理配置标识：任一字段变化 key 都变，供客户端缓存失效判断。 */
    fun proxyKey(config: ProxyConfig): String =
        "${config.enabled}/${config.host.trim()}/${config.port}"

    fun saveProxyConfig(context: Context, config: ProxyConfig) {
        PreferenceManager.getDefaultSharedPreferences(context).edit()
            .putBoolean(PREFS_PROXY_ENABLED, config.enabled)
            .putString(PREFS_PROXY_HOST, config.host.trim())
            .putString(PREFS_PROXY_PORT, config.port.toString())
            .putString(PREFS_TARGET_URL, normalizeTargetUrl(config.targetUrl))
            .apply()
    }

    /** 生成 java.net.Proxy（设置页“测试连接”用；WebView 代理走 ProxyController）。 */
    fun createProxy(config: ProxyConfig): Proxy? {
        if (!config.isUsable) return null
        return Proxy(Proxy.Type.HTTP, InetSocketAddress(config.host, config.port))
    }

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

    fun isValidHost(host: String): Boolean {
        val h = host.trim()
        return h.isNotEmpty() && !h.contains("://") && !h.contains("/") &&
            !h.contains(":") && h.none { it.isWhitespace() }
    }

    fun isValidPort(port: Int): Boolean = port in 1..65535
}
