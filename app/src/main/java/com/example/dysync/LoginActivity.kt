package com.example.dysync

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import java.util.concurrent.atomic.AtomicBoolean

class LoginActivity : AppCompatActivity() {

    private lateinit var serverInput: EditText
    private lateinit var usernameInput: EditText
    private lateinit var passwordInput: EditText
    private lateinit var loginButton: Button
    private lateinit var progress: ProgressBar
    private lateinit var errorText: TextView
    private val loginInFlight = AtomicBoolean(false)
    private var pendingAfterLocalPermission: (() -> Unit)? = null
    private val localPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val pending = pendingAfterLocalPermission
            pendingAfterLocalPermission = null
            AppLogger.i("Auth", "局域网权限申请结果 granted=$granted")
            if (granted) {
                pending?.invoke()
            } else {
                showError("连局域网服务器需要允许「附近设备」权限，否则系统会拦掉连接（表现为超时）")
            }
        }

    /** 局域网地址先申请 Android 17 局域网权限，授予后再执行联网动作。 */
    private fun withLocalPermission(serverUrl: String, action: () -> Unit) {
        if (LocalNetworkPermission.needsRequest(this, serverUrl)) {
            pendingAfterLocalPermission = action
            localPermissionLauncher.launch(LocalNetworkPermission.PERMISSION)
        } else {
            action()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_login)

        serverInput = findViewById(R.id.serverInput)
        usernameInput = findViewById(R.id.usernameInput)
        passwordInput = findViewById(R.id.passwordInput)
        loginButton = findViewById(R.id.loginButton)
        progress = findViewById(R.id.loginProgress)
        errorText = findViewById(R.id.loginError)

        val savedBaseUrl = SessionStore.baseUrl(this)
        serverInput.setText(savedBaseUrl)
        // 上次是 bridge 模式且没存账号时默认 admin（ADMIN_USER 常见值），直连默认 douyin
        val defaultUser = if (
            SessionStore.serverMode(this, savedBaseUrl) == ServerMode.BRIDGE
        ) "admin" else "douyin"
        usernameInput.setText(SessionStore.userName(this) ?: defaultUser)

        loginButton.setOnClickListener { doLogin() }
        passwordInput.setOnEditorActionListener { _, _, _ -> doLogin(); true }

        // 已有 token 时先验证会话，有效直接进播放页
        if (SessionStore.token(this) != null) {
            withLocalPermission(savedBaseUrl) { validateSession() }
        }
    }

    private fun validateSession() {
        setLoading(true)
        ApiClient.get(this).session { result ->
            runOnUiThread {
                setLoading(false)
                if (result.isSuccess) {
                    AppLogger.i("Auth", "登录态有效，自动进入 user=${result.getOrNull()}")
                    openFeed()
                } else if ((result.exceptionOrNull() as? ApiException)?.unauthorized == true) {
                    AppLogger.w("Auth", "登录态已过期")
                    SessionStore.clearSession(this)
                    showError("登录已过期，请重新登录")
                } else {
                    AppLogger.w("Auth", "登录态校验失败: ${result.exceptionOrNull()?.message}")
                }
                // 网络错误时留在登录页，让用户改地址或重试
            }
        }
    }

    private fun doLogin() {
        val server = serverInput.text.toString().trim()
        val username = usernameInput.text.toString().trim()
        val password = passwordInput.text.toString()
        if (server.isEmpty() || username.isEmpty() || password.isEmpty()) {
            showError("服务器地址、用户名、密码都要填")
            return
        }
        withLocalPermission(server) { performLogin(server, username, password) }
    }

    private fun performLogin(server: String, username: String, password: String) {
        if (!loginInFlight.compareAndSet(false, true)) return
        SessionStore.saveBaseUrl(this, server)
        setLoading(true)
        errorText.visibility = View.GONE
        ApiClient.get(this).login(username, password) { result ->
            runOnUiThread {
                loginInFlight.set(false)
                setLoading(false)
                result.onSuccess { login ->
                    SessionStore.saveSession(
                        this, login.token, login.userName.ifBlank { username }
                    )
                    android.widget.Toast.makeText(
                        this, "已连接：${login.mode.label}", android.widget.Toast.LENGTH_SHORT
                    ).show()
                    openFeed()
                }.onFailure { e ->
                    showError(e.message ?: "登录失败")
                }
            }
        }
    }

    private fun openFeed() {
        startActivity(Intent(this, MainActivity::class.java))
        finish()
    }

    private fun setLoading(loading: Boolean) {
        progress.visibility = if (loading) View.VISIBLE else View.GONE
        loginButton.isEnabled = !loading
    }

    private fun showError(msg: String) {
        errorText.text = msg
        errorText.visibility = View.VISIBLE
    }
}
