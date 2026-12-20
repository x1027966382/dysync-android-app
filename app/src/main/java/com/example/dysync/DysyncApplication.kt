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
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WebView.setDataDirectorySuffix("dysync")
        }
        CookieManager.getInstance().setAcceptCookie(true)
        // 第三方 Cookie 必须针对具体 WebView 实例设置（在 WebActivity 里做），
        // 这里传 null 是无效调用。
    }

    /** 封面/头像图片与 API、播放流共用同一个 OkHttpClient（代理设置一致）。 */
    override fun newImageLoader(): ImageLoader =
        ImageLoader.Builder(this)
            .okHttpClient { ApiClient.buildClient(this) }
            .crossfade(true)
            .build()
}
