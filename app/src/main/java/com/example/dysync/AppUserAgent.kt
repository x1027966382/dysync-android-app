package com.example.dysync

import android.content.Context

/**
 * 统一 User-Agent：版本从 PackageInfo 生成，不再各处写死过期版本号
 * （播放流/抽帧/WebView 共用同一串，服务端日志能对上真实版本）。
 */
object AppUserAgent {

    @Volatile private var cached: String? = null

    fun of(context: Context): String {
        cached?.let { return it }
        val version = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull()
        return format(version).also { cached = it }
    }

    /** 纯逻辑，可测：版本缺失时不带假版本号。 */
    fun format(versionName: String?): String =
        if (versionName.isNullOrBlank()) "DysyncApp (Android)"
        else "DysyncApp/$versionName (Android)"
}
