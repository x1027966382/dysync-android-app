package com.example.dysync

import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar
import androidx.preference.EditTextPreference
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.SwitchPreferenceCompat
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

class SettingsActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.settings_activity)
        // 布局里有 Toolbar，必须 setSupportActionBar 标题/返回箭头才会生效
        setSupportActionBar(findViewById<Toolbar>(R.id.settings_toolbar))
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction()
                .replace(R.id.settings_container, SettingsFragment())
                .commit()
        }
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }
}

class SettingsFragment : PreferenceFragmentCompat() {

    private val ioExecutor = Executors.newSingleThreadExecutor()

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        setPreferencesFromResource(R.xml.preferences, rootKey)

        val proxyEnabledPref = findPreference<SwitchPreferenceCompat>("proxy_enabled")
        val proxyHostPref = findPreference<EditTextPreference>("proxy_host")
        val proxyPortPref = findPreference<EditTextPreference>("proxy_port")
        val targetUrlPref = findPreference<EditTextPreference>("target_url")

        fun syncProxyEnabled(enabled: Boolean) {
            proxyHostPref?.isEnabled = enabled
            proxyPortPref?.isEnabled = enabled
        }
        syncProxyEnabled(proxyEnabledPref?.isChecked == true)
        proxyEnabledPref?.setOnPreferenceChangeListener { _, newValue ->
            syncProxyEnabled(newValue as Boolean)
            AppLogger.i("Settings", "代理开关 -> $newValue")
            true
        }

        targetUrlPref?.setOnPreferenceChangeListener { _, newValue ->
            val url = newValue.toString().trim()
            val valid = (url.startsWith("http://") || url.startsWith("https://")) &&
                ProxyUtils.dysyncUriToHttp(url) != null
            if (!valid) {
                toast("目标地址不合法，需以 http:// 或 https:// 开头且包含主机名")
            } else {
                AppLogger.i("Settings", "服务器地址 -> $url")
            }
            valid
        }

        proxyHostPref?.setOnPreferenceChangeListener { _, newValue ->
            val valid = ProxyUtils.isValidHost(newValue.toString())
            if (!valid) toast("代理主机不合法，只填 IP 或域名，不要带协议和端口")
            else AppLogger.i("Settings", "代理主机 -> $newValue")
            valid
        }

        proxyPortPref?.setOnPreferenceChangeListener { _, newValue ->
            val port = newValue.toString().trim().toIntOrNull()
            val valid = port != null && ProxyUtils.isValidPort(port)
            if (!valid) toast("代理端口必须是 1–65535 的数字")
            else AppLogger.i("Settings", "代理端口 -> $port")
            valid
        }

        findPreference<Preference>("pref_test_connection")?.setOnPreferenceClickListener {
            testConnection(it)
            true
        }

        val baseUrl = SessionStore.baseUrl(requireContext())
        val mode = SessionStore.serverMode(requireContext(), baseUrl)
        findPreference<Preference>("pref_server_mode")?.summary =
            "${mode.label}（$baseUrl）" +
                if (mode == ServerMode.DIRECT &&
                    SessionStore.isLegacyServer(requireContext(), baseUrl)
                ) " · 旧版兼容" else ""

        findPreference<Preference>("pref_account")?.summary =
            SessionStore.userName(requireContext())
                ?.let { "$it（${mode.label} · $baseUrl）" }
                ?: "未登录"

        // bridge 没有 Web 管理页，抖小云的同步配置仍要直连原地址在网页里改
        findPreference<Preference>("pref_open_web")?.apply {
            if (mode == ServerMode.BRIDGE) {
                summary = "bridge 无 Web 管理页；同步配置请直连抖小云地址（:10101）操作"
            }
            setOnPreferenceClickListener {
                if (mode == ServerMode.BRIDGE) {
                    toast("bridge 没有 Web 管理页，同步配置请直连抖小云（:10101）")
                } else {
                    startActivity(Intent(requireContext(), WebActivity::class.java))
                }
                true
            }
        }

        findPreference<Preference>("pref_logout")?.setOnPreferenceClickListener {
            AppLogger.i("Settings", "退出登录")
            SessionStore.clearSession(requireContext())
            CookieManager.getInstance().removeAllCookies(null)
            CookieManager.getInstance().flush()
            WebStorage.getInstance().deleteAllData()
            toast("已退出登录")
            val intent = Intent(requireContext(), LoginActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
            true
        }

        findPreference<Preference>("pref_thumb_cache")?.apply {
            fun refreshSummary() {
                val (count, bytes) = ThumbCache.stats(requireContext())
                summary = "本地抽帧生成 $count 张，占用 ${bytes / 1024 / 1024} MB（上限 200 MB），点击清空"
            }
            refreshSummary()
            setOnPreferenceClickListener {
                AlertDialog.Builder(requireContext())
                    .setTitle("清空缩略图缓存？")
                    .setMessage("本地抽帧生成的封面图会被删除，之后刷到时重新生成。")
                    .setPositiveButton("清空") { _, _ ->
                        ThumbCache.clear(requireContext())
                        refreshSummary()
                        toast("缩略图缓存已清空")
                    }
                    .setNegativeButton("取消", null)
                    .show()
                true
            }
        }

        findPreference<Preference>("pref_clear_data")?.setOnPreferenceClickListener {
            AppLogger.i("Settings", "清除登录状态与网页数据")
            SessionStore.clearSession(requireContext())
            CookieManager.getInstance().removeAllCookies(null)
            CookieManager.getInstance().flush()
            WebStorage.getInstance().deleteAllData()
            toast("已清除登录状态与网页数据，下次打开需重新登录")
            true
        }

        findPreference<Preference>("pref_debug_view")?.setOnPreferenceClickListener {
            startActivity(Intent(requireContext(), DebugLogActivity::class.java))
            true
        }

        findPreference<Preference>("pref_debug_copy")?.setOnPreferenceClickListener {
            val ok = DebugLogExport.copyToClipboard(requireContext())
            toast(if (ok) "日志已复制，可直接粘贴发送" else "复制失败，可改用分享日志")
            true
        }

        findPreference<Preference>("pref_debug_share")?.setOnPreferenceClickListener {
            DebugLogExport.share(requireContext())
            true
        }

        findPreference<Preference>("pref_debug_clear")?.setOnPreferenceClickListener {
            AlertDialog.Builder(requireContext())
                .setTitle("清空调试日志？")
                .setMessage("内存与文件中的日志都会被删除，无法恢复。")
                .setPositiveButton("清空") { _, _ ->
                    AppLogger.clear()
                    toast("日志已清空")
                }
                .setNegativeButton("取消", null)
                .show()
            true
        }

        findPreference<Preference>("pref_github")?.setOnPreferenceClickListener {
            startActivity(
                Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("https://github.com/x1027966382/dysync-android-app")
                )
            )
            true
        }

        findPreference<Preference>("pref_check_update")?.setOnPreferenceClickListener { pref ->
            val act = activity ?: return@setOnPreferenceClickListener true
            val oldSummary = pref.summary
            pref.summary = "正在检查…"
            pref.isEnabled = false
            ioExecutor.execute {
                val outcome = UpdateChecker.check(act.applicationContext)
                act.runOnUiThread {
                    pref.summary = oldSummary
                    pref.isEnabled = true
                    if (act.isFinishing || act.isDestroyed) return@runOnUiThread
                    when (outcome) {
                        is UpdateChecker.Outcome.UpdateAvailable ->
                            UpdateUi.showUpdateDialog(act, outcome.release)
                        is UpdateChecker.Outcome.Latest ->
                            toast("已是最新版本 ${outcome.release.displayVersion}")
                        is UpdateChecker.Outcome.Failed ->
                            toast("检查更新失败：${outcome.reason}，稍后重试")
                    }
                }
            }
            true
        }

        findPreference<Preference>("pref_version")?.summary = runCatching {
            val ctx = requireContext()
            ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName
        }.getOrNull() ?: "未知"
    }

    override fun onDestroy() {
        ioExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun testConnection(pref: Preference) {
        val ctx = context ?: return
        val config = ProxyUtils.getProxyConfig(ctx)
        pref.summary = "正在测试 ${config.targetUrl} …"
        ioExecutor.execute {
            // bridge 根路径回 404，先探 /api/health 识别；瘦身响应只回 status+version，
            // 视频总量有才展示、没有也算 bridge。不是 bridge（直连抖小云 health
            // 回网页/404）再走原有根路径检查。
            val bridgeProbe = probeBridgeHealth(config)
            val result = if (bridgeProbe != null) {
                SessionStore.setServerMode(ctx, config.targetUrl, ServerMode.BRIDGE)
                "连接成功（dysync-bridge 中间层" +
                    (bridgeProbe.totalVideos?.let { "，视频 $it 条" } ?: "") + "）" +
                    if (config.isUsable) "（经代理 ${config.host}:${config.port}）" else ""
            } else try {
                val conn = openConnection(config, config.targetUrl)
                val code = conn.responseCode
                conn.disconnect()
                "连接成功，HTTP $code" +
                    if (config.isUsable) "（经代理 ${config.host}:${config.port}）" else "（直连）"
            } catch (e: Exception) {
                "连接失败：${e.message ?: e.javaClass.simpleName}"
            }
            AppLogger.i("Settings", "测试连接 ${config.targetUrl} -> $result")
            activity?.runOnUiThread {
                pref.summary = result
                if (bridgeProbe != null) {
                    findPreference<Preference>("pref_server_mode")?.summary =
                        "${ServerMode.BRIDGE.label}（${config.targetUrl}）"
                }
                toast(result)
            }
        }
    }

    private data class BridgeProbe(val totalVideos: Long?)

    /** 探活 bridge /api/health：是 bridge 返回探活结果（总量可缺失）；
     *  非 bridge/连不上返回 null 走直连检查。 */
    private fun probeBridgeHealth(config: ProxyUtils.ProxyConfig): BridgeProbe? = try {
        val conn = openConnection(config, "${config.targetUrl}/api/health")
        conn.connectTimeout = 3000
        conn.readTimeout = 3000
        val probe = if (conn.responseCode == 200) {
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            if (ApiParser.isBridgeHealth(body)) {
                BridgeProbe(ApiParser.bridgeHealthTotalVideos(body))
            } else null
        } else null
        conn.disconnect()
        probe
    } catch (e: Exception) {
        null
    }

    private fun openConnection(
        config: ProxyUtils.ProxyConfig,
        url: String
    ): HttpURLConnection {
        val proxy = ProxyUtils.createProxy(config)
        val conn = (if (proxy != null) {
            URL(url).openConnection(proxy)
        } else {
            URL(url).openConnection()
        }) as HttpURLConnection
        conn.connectTimeout = 5000
        conn.readTimeout = 5000
        conn.instanceFollowRedirects = false
        return conn
    }

    private fun toast(msg: String) {
        Toast.makeText(requireContext(), msg, Toast.LENGTH_LONG).show()
    }
}
