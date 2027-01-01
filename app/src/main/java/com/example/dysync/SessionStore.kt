package com.example.dysync

import android.content.Context
import androidx.preference.PreferenceManager

/** 登录会话与服务器地址，存默认 SharedPreferences（与设置页 target_url 共用）。 */
object SessionStore {
    private const val KEY_TOKEN = "auth_token"
    private const val KEY_USER = "auth_user"
    private const val KEY_TARGET_URL = "target_url"

    fun baseUrl(context: Context): String {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        return ServerAddressUtils.normalizeTargetUrl(
            prefs.getString(KEY_TARGET_URL, ServerAddressUtils.DEFAULT_TARGET_URL)
                ?: ServerAddressUtils.DEFAULT_TARGET_URL
        )
    }

    fun saveBaseUrl(context: Context, url: String) {
        PreferenceManager.getDefaultSharedPreferences(context).edit()
            .putString(KEY_TARGET_URL, ServerAddressUtils.normalizeTargetUrl(url)).apply()
    }

    fun token(context: Context): String? {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val stored = prefs.getString(KEY_TOKEN, null) ?: return null
        if (SecureToken.isEncrypted(stored)) return SecureToken.decrypt(stored)
        // 旧版明文 token：读到即加密迁移，明文不再落盘（迁移失败也不影响本次使用）
        runCatching { prefs.edit().putString(KEY_TOKEN, SecureToken.encrypt(stored)).apply() }
        return stored
    }

    fun userName(context: Context): String? =
        PreferenceManager.getDefaultSharedPreferences(context).getString(KEY_USER, null)

    fun saveSession(context: Context, token: String, userName: String) {
        PreferenceManager.getDefaultSharedPreferences(context).edit()
            .putString(KEY_TOKEN, SecureToken.encrypt(token)).putString(KEY_USER, userName).apply()
    }

    fun clearSession(context: Context) {
        PreferenceManager.getDefaultSharedPreferences(context).edit()
            .remove(KEY_TOKEN).remove(KEY_USER).apply()
    }

    /**
     * 旧版服务端标记（按服务器地址分别记录）：没有 feed 系列接口的旧版 dysync.net，
     * 数据改走 POST /api/video/paged。探测到一次后记住，下次直接走旧接口。
     */
    private fun legacyKey(baseUrl: String) = "legacy_server_$baseUrl"

    fun isLegacyServer(context: Context, baseUrl: String): Boolean =
        PreferenceManager.getDefaultSharedPreferences(context)
            .getBoolean(legacyKey(baseUrl), false)

    fun setLegacyServer(context: Context, baseUrl: String, legacy: Boolean) {
        PreferenceManager.getDefaultSharedPreferences(context).edit()
            .putBoolean(legacyKey(baseUrl), legacy).apply()
    }

    private fun modeKey(baseUrl: String) = "server_mode_$baseUrl"

    /** 该地址上次探测到的模式；从未探测过返回直连（老用户升级行为不变）。 */
    fun serverMode(context: Context, baseUrl: String): ServerMode =
        ServerMode.fromStorage(
            PreferenceManager.getDefaultSharedPreferences(context)
                .getString(modeKey(baseUrl), null)
        )

    fun setServerMode(context: Context, baseUrl: String, mode: ServerMode) {
        PreferenceManager.getDefaultSharedPreferences(context).edit()
            .putString(modeKey(baseUrl), mode.storageValue).apply()
    }
}
