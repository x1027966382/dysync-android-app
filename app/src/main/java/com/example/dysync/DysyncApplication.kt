package com.example.dysync

import android.app.Application
import android.os.Build
import android.webkit.CookieManager
import android.webkit.WebView

class DysyncApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WebView.setDataDirectorySuffix("dysync")
        }
        CookieManager.getInstance().setAcceptCookie(true)
        // 第三方 Cookie 必须针对具体 WebView 实例设置（在 MainActivity 里做），
        // 这里传 null 是无效调用。
    }
}
