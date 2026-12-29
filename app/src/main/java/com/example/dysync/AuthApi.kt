package com.example.dysync

import org.json.JSONObject

/** 认证域（结构第 2 步从 ApiClient 拆出）：登录与会话校验，先探活识别服务器模式。 */
internal class AuthApi(
    private val transport: ApiTransport,
    private val legacy: LegacyFeedApi
) {

    fun login(username: String, password: String, onResult: (Result<LoginResult>) -> Unit) {
        // 只记用户名与服务器，绝不记密码
        AppLogger.i("Auth", "登录尝试 user=$username server=${transport.baseUrl}")
        val json = JSONObject().put("username", username).put("password", password)
        transport.async(onResult) {
            try {
                // 先探活识别模式：bridge 与直连登录接口同路径同字段，
                // 区别在后续数据接口与媒体鉴权，探测结果决定走哪套。
                val detected = transport.probeMode()
                val (token, userName) = ApiParser.parseLogin(
                    transport.execute(
                        transport.jsonPost("/api/auth/login", json, withAuth = false),
                        unauthorizedAsExpired = false
                    ),
                    username
                )
                // 探测没连上但登录成功：health 不通说明大概率不是 bridge，按直连记。
                val finalMode = detected ?: ServerMode.DIRECT
                transport.rememberMode(finalMode)
                AppLogger.i(
                    "Auth",
                    "登录成功 user=$userName mode=${finalMode.label} " +
                        "token=${LogCore.maskToken(token)}"
                )
                LoginResult(token, userName, finalMode)
            } catch (e: Exception) {
                AppLogger.w("Auth", "登录失败 user=$username: ${e.message}")
                throw e
            }
        }
    }

    fun session(onResult: (Result<String>) -> Unit) {
        transport.async(onResult) {
            // 地址没变但服务端换了（比如刚部署 bridge）也能识别：
            // 探活有明确结果就更新模式，网络不通则沿用记住的模式。
            transport.probeMode()?.let { transport.rememberMode(it) }
            AppLogger.d(
                "Auth",
                "校验登录态 server=${transport.baseUrl} mode=${transport.mode.label} legacy=${transport.isLegacy()}"
            )
            if (transport.isBridge) {
                // bridge 没有 session 接口，用 summary 验 token（401 即过期）
                ApiParser.parseSummary(transport.execute(transport.request("/api/summary").build()))
                AppLogger.i("Auth", "bridge 登录态有效 user=${SessionStore.userName(transport.appContext)}")
                SessionStore.userName(transport.appContext).orEmpty()
            } else {
                try {
                    ApiParser.parseEnvelope(transport.execute(transport.request("/api/auth/session").build()))
                        ?.optString("userName").orEmpty()
                        .ifBlank { SessionStore.userName(transport.appContext).orEmpty() }
                } catch (e: ApiException) {
                    if (!e.notJson) throw e
                    // 旧版没有 session 接口，用 paged 探活：401 说明 token 失效
                    transport.markLegacy()
                    legacy.paged(pageIndex = 1, pageSize = 1)
                    AppLogger.i("Auth", "旧版服务端探活成功 user=${SessionStore.userName(transport.appContext)}")
                    SessionStore.userName(transport.appContext).orEmpty()
                }
            }
        }
    }
}
