package com.example.dysync

import android.app.Application
import android.os.Build
import android.webkit.CookieManager
import android.webkit.WebView
import coil.ImageLoader
import coil.ImageLoaderFactory

class DysyncApplication : Application(), ImageLoaderFactory {
    override fun onCreate() {
        super.onCreate()
        AppLogger.init(this)
        installCrashLogger()
        val version = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrNull() ?: "?"
        val baseUrl = SessionStore.baseUrl(this)
        AppLogger.i(
            "App",
            "启动 version=$version android=${Build.VERSION.RELEASE}(API ${Build.VERSION.SDK_INT}) " +
                "device=${Build.MANUFACTURER} ${Build.MODEL} server=$baseUrl " +
                "mode=${SessionStore.serverMode(this, baseUrl).label} " +
                "legacy=${SessionStore.isLegacyServer(this, baseUrl)} " +
                "user=${SessionStore.userName(this) ?: "未登录"} " +
                "token=${LogCore.maskToken(SessionStore.token(this))}"
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WebView.setDataDirectorySuffix("dysync")
        }
        CookieManager.getInstance().setAcceptCookie(true)
        // 第三方 Cookie 必须针对具体 WebView 实例设置（在 WebActivity 里做），
        // 这里传 null 是无效调用。
    }

    /** 崩溃日志先落盘再交给系统默认处理，重启后仍可在设置里复制。 */
    private fun installCrashLogger() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching { AppLogger.logCrash(thread, throwable) }
            previous?.uncaughtException(thread, throwable)
        }
    }

    /** 封面/头像图片与 API、播放流共用同一个 OkHttpClient（代理设置一致）。 */
    override fun newImageLoader(): ImageLoader =
        ImageLoader.Builder(this)
            .okHttpClient { ApiClient.buildClient(this) }
            .crossfade(true)
            .build()
}
