package com.example.dysync

import android.app.Application
import android.os.Build
import android.webkit.CookieManager
import android.webkit.WebView
import androidx.core.content.ContextCompat
import androidx.preference.PreferenceManager
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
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
        clearLegacyProxy()
        CookieManager.getInstance().setAcceptCookie(true)
        // 第三方 Cookie 必须针对具体 WebView 实例设置（在 WebActivity 里做），
        // 这里传 null 是无效调用。
    }

    /**
     * 代理功能已移除：清掉旧版残留的代理设置与 WebView 代理覆盖，
     * 避免升级后 WebView 仍被旧配置劫走。清完即无事可做，后续版本可删。
     */
    private fun clearLegacyProxy() {
        PreferenceManager.getDefaultSharedPreferences(this).edit()
            .remove("proxy_enabled").remove("proxy_host").remove("proxy_port")
            .apply()
        if (WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            runCatching {
                ProxyController.getInstance()
                    .clearProxyOverride(ContextCompat.getMainExecutor(this)) {}
            }
        }
    }

    /** 崩溃日志先落盘再交给系统默认处理，重启后仍可在设置里复制。 */
    private fun installCrashLogger() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching { AppLogger.logCrash(thread, throwable) }
            previous?.uncaughtException(thread, throwable)
        }
    }

    /** 封面/头像图片与 API、播放流共用同一个直连 OkHttpClient。 */
    override fun newImageLoader(): ImageLoader =
        ImageLoader.Builder(this)
            .okHttpClient { ApiClient.buildClient(this) }
            .crossfade(true)
            .build()
}
