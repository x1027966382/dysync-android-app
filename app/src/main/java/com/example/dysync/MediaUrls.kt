package com.example.dysync

/**
 * 媒体地址解析（纯逻辑，可单测）：
 * - bridge 返回相对路径（/api/video/{id}/play 等），拼服务器地址，
 *   并带 ?token= 鉴权（ExoPlayer/Coil/系统下载都走这个地址，无需请求头）；
 * - 直连模式媒体接口匿名，绝对 URL 原样返回，相对路径只拼地址不带 token。
 */
object MediaUrls {

    fun resolve(baseUrl: String, raw: String, token: String?, bridge: Boolean): String {
        val value = raw.trim()
        if (value.isEmpty() || value == "null") return ""
        val absolute = when {
            value.startsWith("http://") || value.startsWith("https://") -> value
            value.startsWith("/") -> baseUrl.trimEnd('/') + value
            else -> baseUrl.trimEnd('/') + "/" + value
        }
        if (!bridge || token.isNullOrBlank()) return absolute
        // 只给本服务器的地址带 token，第三方 CDN 地址不带（也避免泄露）
        if (!sameOrigin(baseUrl, absolute)) return absolute
        if (absolute.contains("token=")) return absolute
        val sep = if (absolute.contains('?')) "&" else "?"
        return absolute + sep + "token=" + encodeQueryValue(token)
    }

    /**
     * 头像地址加版本参数：bridge 旧版把上游 SPA 网页当头像缓存并带了
     * Cache-Control，Coil/OkHttp 可能继续用那份坏缓存；换 URL 绕开。
     * 只处理本服务器的 /avatar 地址，第三方 CDN 不动。
     */
    fun withAvatarVersion(url: String, baseUrl: String): String {
        if (url.isBlank() || !sameOrigin(baseUrl, url)) return url
        if (!url.contains("/avatar") || url.contains("v=")) return url
        val sep = if (url.contains('?')) "&" else "?"
        return url + sep + "v=2"
    }

    /**
     * 同源判断按 scheme/host/port 三元组比较，不能用字符串前缀：
     * http://<base主机:端口>@evil.com/ 前缀相同但实际主机是 evil.com，
     * 前缀判断会把 token 发到第三方。
     * 只解析 scheme://authority 段：path/query 里有未编码字符（空格、中文等）
     * 时整串 URI 解析会抛异常，把同源地址误判成异源（头像不加版本参数、
     * 媒体不带 token）；authority 段仍走 URI 解析，userinfo 绕过照样识破，
     * authority 本身不合法则解析失败、按异源处理（fail-closed）。
     */
    internal fun sameOrigin(baseUrl: String, url: String): Boolean {
        fun originOf(u: String): Triple<String, String, Int>? {
            return try {
                val trimmed = u.trim()
                val schemeEnd = trimmed.indexOf("://")
                if (schemeEnd <= 0) return null
                val authorityStart = schemeEnd + 3
                val authorityEnd = trimmed.indexOfAny(charArrayOf('/', '?', '#'), authorityStart)
                    .let { if (it == -1) trimmed.length else it }
                val uri = java.net.URI(trimmed.substring(0, authorityEnd))
                val scheme = uri.scheme?.lowercase() ?: return null
                val host = uri.host?.lowercase() ?: return null
                val port = if (uri.port != -1) uri.port else if (scheme == "https") 443 else 80
                Triple(scheme, host, port)
            } catch (e: Exception) { null }
        }
        val a = originOf(baseUrl) ?: return false
        val b = originOf(url) ?: return false
        return a == b
    }

    /** JWT 只含 URL 安全字符，这里仍做保守编码，空格用 %20 而不是 +。 */
    private fun encodeQueryValue(value: String): String {
        val sb = StringBuilder()
        for (byte in value.toByteArray(Charsets.UTF_8)) {
            val c = byte.toInt().toChar()
            if (c.isLetterOrDigit() || c in "-._~") sb.append(c)
            else sb.append('%').append("%02X".format(byte.toInt() and 0xFF))
        }
        return sb.toString()
    }
}
