package com.example.dysync

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.net.http.SslError
import android.os.Bundle
import android.os.Environment
import android.util.Log
import android.view.ContextMenu
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.webkit.CookieManager
import android.webkit.DownloadListener
import android.webkit.PermissionRequest
import android.webkit.SslErrorHandler
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.ProxyConfig as WebkitProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import com.example.dysync.databinding.ActivityMainBinding

class WebActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var proxyConfig: ProxyUtils.ProxyConfig = ProxyUtils.ProxyConfig()
    private var targetUrl: String = ProxyUtils.DEFAULT_TARGET_URL
    /** 本次启动由 Intent（Scheme 唤起等）指定的地址，优先于设置里的目标地址。 */
    private var sessionTargetUrl: String? = null
    private var lastUrl: String = ""
    private var failingUrl: String? = null

    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var pendingPermissionRequest: PermissionRequest? = null
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null

    companion object {
        const val EXTRA_TARGET_URL = "extra_target_url"
        private const val TAG = "WebActivity"
    }

    private val fileChooserLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val callback = filePathCallback
            filePathCallback = null
            if (callback == null) return@registerForActivityResult
            val uris = WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
            callback.onReceiveValue(uris)
        }

    private val webPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
            val request = pendingPermissionRequest
            pendingPermissionRequest = null
            if (request == null) return@registerForActivityResult
            if (grants.values.all { it }) {
                request.grant(request.resources)
            } else {
                request.deny()
                Toast.makeText(this, "未授予相机/麦克风权限，网页无法使用", Toast.LENGTH_LONG).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        proxyConfig = ProxyUtils.getProxyConfig(this)
        sessionTargetUrl = targetUrlFromIntent(intent)
        targetUrl = sessionTargetUrl ?: proxyConfig.targetUrl
        lastUrl = targetUrl

        setupToolbar()
        setupWebView()
        setupSwipeRefresh()
        setupErrorView()
        setupBackPressed()

        val restored = savedInstanceState?.let { binding.webView.restoreState(it) }
        applyProxyConfig(proxyConfig) {
            if (restored == null) loadUrl(targetUrl)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val url = targetUrlFromIntent(intent) ?: return
        sessionTargetUrl = url
        targetUrl = url
        loadUrl(url)
    }

    override fun onResume() {
        super.onResume()
        binding.webView.onResume()
        // 从设置页返回时重新读取配置；有变化才重新应用代理并加载，
        // 这样改目标地址/代理开关能立刻生效。
        val newConfig = ProxyUtils.getProxyConfig(this)
        if (newConfig != proxyConfig) {
            proxyConfig = newConfig
            targetUrl = sessionTargetUrl ?: newConfig.targetUrl
            applyProxyConfig(newConfig) { loadUrl(targetUrl) }
        }
    }

    override fun onPause() {
        binding.webView.onPause()
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        binding.webView.saveState(outState)
    }

    override fun onDestroy() {
        binding.webView.apply {
            stopLoading()
            webChromeClient = null
            webViewClient = WebViewClient()
            destroy()
        }
        super.onDestroy()
    }

    private fun targetUrlFromIntent(intent: Intent?): String? {
        intent ?: return null
        intent.getStringExtra(EXTRA_TARGET_URL)?.let {
            return ProxyUtils.dysyncUriToHttp(it) ?: ProxyUtils.normalizeTargetUrl(it)
        }
        return intent.data?.toString()?.let { ProxyUtils.dysyncUriToHttp(it) }
    }

    /**
     * 通过 ProxyController 把 HTTP 代理应用到整个 WebView。
     * 旧实现用 shouldInterceptRequest 手动转发同源请求：拿不到 POST
     * body/请求头/Cookie、每个请求发两遍、响应全量读进内存，登录、
     * 上传、视频流都会坏。ProxyController 是官方做法，全部请求
     * （含 WebSocket）统一走代理。
     */
    private fun applyProxyConfig(config: ProxyUtils.ProxyConfig, onDone: () -> Unit) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            if (config.enabled) {
                Toast.makeText(this, "当前设备 WebView 不支持代理，将直连", Toast.LENGTH_LONG).show()
            }
            onDone()
            return
        }
        val executor = ContextCompat.getMainExecutor(this)
        val controller = ProxyController.getInstance()
        if (config.isUsable) {
            val webkitConfig = WebkitProxyConfig.Builder()
                .addProxyRule("${config.host}:${config.port}")
                .addBypassRule("localhost")
                .build()
            controller.setProxyOverride(webkitConfig, executor) {
                Log.d(TAG, "Proxy applied: ${config.host}:${config.port}")
                onDone()
            }
        } else {
            if (config.enabled) {
                Toast.makeText(this, "代理地址或端口不合法，将直连", Toast.LENGTH_LONG).show()
            }
            controller.clearProxyOverride(executor) { onDone() }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val webView = binding.webView
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            @Suppress("DEPRECATION")
            databaseEnabled = true
            loadWithOverviewMode = true
            useWideViewPort = true
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            // NAS 多为局域网 HTTP；混合内容用兼容模式而不是无条件全放行
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            mediaPlaybackRequiresUserGesture = false
            userAgentString += " " + AppUserAgent.of(this@WebActivity)
            cacheMode = WebSettings.LOAD_DEFAULT
            allowFileAccess = false
            allowContentAccess = true
        }
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(webView, true)
        }
        registerForContextMenu(webView)

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest
            ): Boolean {
                val url = request.url.toString()
                val scheme = request.url.scheme?.lowercase()
                return when (scheme) {
                    "http", "https" -> {
                        if (ProxyUtils.isSameHost(url, targetUrl)) {
                            lastUrl = url
                            false
                        } else {
                            openExternal(Uri.parse(url))
                            true
                        }
                    }
                    "about", "data", "blob", "javascript" -> false
                    // tel: / mailto: / intent: 等交给系统处理
                    else -> {
                        openExternal(Uri.parse(url))
                        true
                    }
                }
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                binding.swipeRefresh.isRefreshing = true
                hideError()
                lastUrl = url ?: lastUrl
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                binding.swipeRefresh.isRefreshing = false
                lastUrl = url ?: lastUrl
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError
            ) {
                binding.swipeRefresh.isRefreshing = false
                if (request?.isForMainFrame == true) {
                    failingUrl = request.url.toString()
                    showError(error.description.toString())
                }
            }

            override fun onReceivedHttpError(
                view: WebView?,
                request: WebResourceRequest?,
                errorResponse: WebResourceResponse?
            ) {
                if (request?.isForMainFrame == true &&
                    (errorResponse?.statusCode == 401 || errorResponse?.statusCode == 403)
                ) {
                    Toast.makeText(this@WebActivity, "登录已过期，请重新登录", Toast.LENGTH_LONG).show()
                }
            }

            override fun onReceivedSslError(
                view: WebView?,
                handler: SslErrorHandler?,
                error: SslError?
            ) {
                // NAS 常用自签名证书：只对目标主机弹框让用户决定，其余直接取消。
                val url = error?.url ?: ""
                if (!ProxyUtils.isSameHost(url, targetUrl)) {
                    handler?.cancel()
                    return
                }
                AlertDialog.Builder(this@WebActivity)
                    .setTitle("证书不受信任")
                    .setMessage("目标服务的 HTTPS 证书无法验证（自签名证书常见）。\n$url\n\n确定要继续访问吗？")
                    .setPositiveButton("继续") { _, _ -> handler?.proceed() }
                    .setNegativeButton("取消") { _, _ -> handler?.cancel() }
                    .setOnCancelListener { handler?.cancel() }
                    .show()
            }
        }

        webView.setDownloadListener(DownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            startDownload(url, userAgent, contentDisposition, mimeType)
        })

        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                binding.progressBar.progress = newProgress
                binding.progressBar.visibility =
                    if (newProgress == 100) View.GONE else View.VISIBLE
            }

            override fun onReceivedTitle(view: WebView?, title: String?) {
                if (!title.isNullOrBlank()) supportActionBar?.title = title
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                // 网页里的 <input type="file">（上传视频/文件）靠这个回调，
                // 不实现就点了没反应。
                this@WebActivity.filePathCallback?.onReceiveValue(null)
                this@WebActivity.filePathCallback = filePathCallback
                val intent = fileChooserParams?.createIntent()
                    ?: Intent(Intent.ACTION_GET_CONTENT).apply { type = "*/*" }
                return try {
                    fileChooserLauncher.launch(intent)
                    true
                } catch (e: ActivityNotFoundException) {
                    this@WebActivity.filePathCallback = null
                    Toast.makeText(this@WebActivity, "没有可用的文件选择器", Toast.LENGTH_LONG).show()
                    false
                }
            }

            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                // HTML5 视频全屏
                if (customView != null) {
                    callback?.onCustomViewHidden()
                    return
                }
                customView = view
                customViewCallback = callback
                binding.fullscreenContainer.addView(view)
                binding.fullscreenContainer.visibility = View.VISIBLE
                WindowCompat.getInsetsController(window, window.decorView)
                    .hide(WindowInsetsCompat.Type.systemBars())
            }

            override fun onHideCustomView() {
                hideCustomView()
            }

            override fun onPermissionRequest(request: PermissionRequest?) {
                request ?: return
                // 只给目标主机、且只给相机/麦克风，并先走系统运行时权限。
                val origin = request.origin?.toString() ?: ""
                val wanted = request.resources.filter {
                    it == PermissionRequest.RESOURCE_VIDEO_CAPTURE ||
                        it == PermissionRequest.RESOURCE_AUDIO_CAPTURE
                }
                if (!ProxyUtils.isSameHost(origin, targetUrl) || wanted.isEmpty()) {
                    request.deny()
                    return
                }
                val androidPerms = wanted.map {
                    if (it == PermissionRequest.RESOURCE_VIDEO_CAPTURE) {
                        Manifest.permission.CAMERA
                    } else {
                        Manifest.permission.RECORD_AUDIO
                    }
                }.filter {
                    ContextCompat.checkSelfPermission(this@WebActivity, it) !=
                        PackageManager.PERMISSION_GRANTED
                }
                if (androidPerms.isEmpty()) {
                    request.grant(wanted.toTypedArray())
                } else {
                    pendingPermissionRequest = request
                    webPermissionLauncher.launch(androidPerms.toTypedArray())
                }
            }
        }
    }

    private fun hideCustomView() {
        val view = customView ?: return
        binding.fullscreenContainer.removeView(view)
        binding.fullscreenContainer.visibility = View.GONE
        customView = null
        customViewCallback?.onCustomViewHidden()
        customViewCallback = null
        WindowCompat.getInsetsController(window, window.decorView)
            .show(WindowInsetsCompat.Type.systemBars())
    }

    private fun startDownload(
        url: String,
        userAgent: String,
        contentDisposition: String?,
        mimeType: String?
    ) {
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            Toast.makeText(this, "该类型下载（blob/data）暂不支持，请在浏览器中打开", Toast.LENGTH_LONG).show()
            return
        }
        val fileName = URLUtil.guessFileName(url, contentDisposition, mimeType)
        val request = DownloadManager.Request(Uri.parse(url)).apply {
            setMimeType(mimeType)
            addRequestHeader("User-Agent", userAgent)
            // 带上登录 Cookie，否则需要登录的 NAS 下载下来的是登录页
            CookieManager.getInstance().getCookie(url)?.let {
                addRequestHeader("Cookie", it)
            }
            setTitle(fileName)
            setDescription("来自抖小云")
            setNotificationVisibility(
                DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
            )
            setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
        }
        val dm = getSystemService(DOWNLOAD_SERVICE) as DownloadManager
        dm.enqueue(request)
        Toast.makeText(
            this,
            if (proxyConfig.isUsable) "开始下载（系统下载不走代理，外网可能失败）" else "开始下载…",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun openExternal(uri: Uri) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, "没有应用可以打开该链接", Toast.LENGTH_LONG).show()
        }
    }

    private fun setupToolbar() {
        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayShowTitleEnabled(true)
    }

    private fun setupSwipeRefresh() {
        binding.swipeRefresh.setOnRefreshListener { binding.webView.reload() }
        // 页面内部可滚动时不要误触下拉刷新
        binding.swipeRefresh.setOnChildScrollUpCallback { _, _ ->
            binding.webView.canScrollVertically(-1)
        }
        binding.swipeRefresh.setColorSchemeResources(
            android.R.color.holo_blue_bright,
            android.R.color.holo_green_light,
            android.R.color.holo_orange_light,
            android.R.color.holo_red_light
        )
    }

    private fun setupErrorView() {
        binding.errorRetry.setOnClickListener {
            hideError()
            loadUrl(failingUrl ?: targetUrl)
        }
        binding.errorSettings.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
    }

    private fun showError(msg: String) {
        binding.errorMessage.text = buildString {
            append(msg)
            append("\n\n请检查：\n")
            append("• NAS 是否在线\n")
            append("• 目标地址是否正确：$targetUrl\n")
            append(
                "• 代理是否可用：" +
                    if (proxyConfig.enabled) "${proxyConfig.host}:${proxyConfig.port}" else "未启用"
            )
            append("\n• 是否与 NAS 同一局域网，或已配置穿透/代理")
        }
        binding.errorContainer.visibility = View.VISIBLE
    }

    private fun hideError() {
        binding.errorContainer.visibility = View.GONE
    }

    private fun setupBackPressed() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    customView != null -> hideCustomView()
                    binding.webView.canGoBack() -> binding.webView.goBack()
                    else -> {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            }
        })
    }

    private fun loadUrl(url: String) {
        hideError()
        binding.webView.loadUrl(url)
    }

    override fun onCreateContextMenu(
        menu: ContextMenu?,
        v: View?,
        menuInfo: ContextMenu.ContextMenuInfo?
    ) {
        super.onCreateContextMenu(menu, v, menuInfo)
        val hitTest = binding.webView.hitTestResult
        val extra = hitTest.extra ?: return
        val isLink = hitTest.type == WebView.HitTestResult.SRC_ANCHOR_TYPE ||
            hitTest.type == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE ||
            hitTest.type == WebView.HitTestResult.ANCHOR_TYPE ||
            hitTest.type == WebView.HitTestResult.IMAGE_TYPE
        if (!isLink) return
        menu?.setHeaderTitle(extra)
        menu?.add(0, 1, 0, "复制链接")?.setOnMenuItemClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("url", extra))
            Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show()
            true
        }
        menu?.add(0, 2, 0, "在浏览器打开")?.setOnMenuItemClickListener {
            openExternal(Uri.parse(extra))
            true
        }
        menu?.add(0, 3, 0, "分享链接")?.setOnMenuItemClickListener {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, extra)
            }
            startActivity(Intent.createChooser(send, "分享链接"))
            true
        }
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.main_menu, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            R.id.action_refresh -> {
                binding.webView.reload()
                true
            }
            R.id.action_home -> {
                loadUrl(targetUrl)
                true
            }
            R.id.action_open_browser -> {
                openExternal(Uri.parse(lastUrl.ifBlank { targetUrl }))
                true
            }
            R.id.action_settings -> {
                startActivity(Intent(this, SettingsActivity::class.java))
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }
}
