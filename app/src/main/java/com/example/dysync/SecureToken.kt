package com.example.dysync

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 登录 token 的本地加密存储：Android Keystore 托管的 AES-256-GCM 密钥，
 * 密文以 `v1:<base64 iv>:<base64 密文>` 存 SharedPreferences。
 * 密钥不出 Keystore；备份规则已排除 sharedpref，密文也不会进备份。
 */
object SecureToken {
    private const val KEY_ALIAS = "dysync_token_key"
    private const val PREFIX = "v1:"

    /** 是否已是加密格式（纯逻辑，可单测）；旧版明文 token 返回 false 走迁移。 */
    fun isEncrypted(value: String?): Boolean {
        if (value.isNullOrBlank() || !value.startsWith(PREFIX)) return false
        val parts = value.removePrefix(PREFIX).split(":")
        return parts.size == 2 && parts.all { it.isNotBlank() }
    }

    fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val iv = cipher.iv
        val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return PREFIX +
            Base64.encodeToString(iv, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(ct, Base64.NO_WRAP)
    }

    /** 解密失败（密钥被清/数据损坏）返回 null，上层按未登录处理，不崩溃。 */
    fun decrypt(stored: String): String? = runCatching {
        val parts = stored.removePrefix(PREFIX).split(":")
        require(parts.size == 2)
        val iv = Base64.decode(parts[0], Base64.NO_WRAP)
        val ct = Base64.decode(parts[1], Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
        String(cipher.doFinal(ct), Charsets.UTF_8)
    }.getOrNull()

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }
}
