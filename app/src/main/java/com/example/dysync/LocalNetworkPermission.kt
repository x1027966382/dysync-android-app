package com.example.dysync

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import java.net.URI

/**
 * Android 17（API 37）局域网权限。
 *
 * targetSdk 37 的 App 未获 ACCESS_LOCAL_NETWORK 时，系统在网络栈里直接
 * 拦掉到局域网地址的连接，TCP 表现为连接超时（不报错、不弹窗）。
 * 公网域名（如 IPv6 DDNS）不受影响，所以会出现「域名能连、192.168
 * 局域网 IP 超时、浏览器能打开」的假象。连局域网服务器前必须先申请。
 */
object LocalNetworkPermission {

    const val PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK"

    /** 当前服务器是局域网地址且权限未授予时为 true，调用方应先申请再联网。 */
    fun needsRequest(context: Context, serverUrl: String): Boolean {
        if (Build.VERSION.SDK_INT < 37) return false
        if (!isLocalServerUrl(serverUrl)) return false
        return ContextCompat.checkSelfPermission(context, PERMISSION) !=
            PackageManager.PERMISSION_GRANTED
    }

    /** 服务器地址主机是否为局域网地址（私网/链路本地 IPv4、.local、IPv6 本地地址）。 */
    fun isLocalServerUrl(raw: String): Boolean {
        val host = runCatching {
            URI(ServerAddressUtils.normalizeTargetUrl(raw)).host
        }.getOrNull()?.trim('[', ']')?.lowercase() ?: return false
        if (host.endsWith(".local")) return true
        if (host.contains(':')) return isLocalIpv6(host)
        val parts = host.split('.')
        if (parts.size != 4) return false
        val octets = parts.map { it.toIntOrNull() ?: return false }
        if (octets.any { it !in 0..255 }) return false
        val (a, b) = octets
        return a == 10 ||
            (a == 172 && b in 16..31) ||
            (a == 192 && b == 168) ||
            (a == 169 && b == 254) ||
            (a == 100 && b in 64..127)
    }

    private fun isLocalIpv6(host: String): Boolean {
        val first = host.substringBefore(':').toIntOrNull(16) ?: return false
        // fe80::/10 链路本地、fc00::/7 唯一本地地址
        return first in 0xfe80..0xfebf || first in 0xfc00..0xfdff
    }
}
