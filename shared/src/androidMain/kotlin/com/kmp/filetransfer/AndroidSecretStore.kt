package com.kmp.filetransfer

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private var appContext: Context? = null

/**
 * Android 平台初始化，需在 Application/Activity 创建时调用一次
 * （当前由 MainActivity.onCreate 调用），供需要 Context 的平台实现使用。
 */
fun initAndroidPlatform(context: Context) {
    appContext = context.applicationContext
}

/** 供共享模块 Android 实现获取应用 Context（未初始化时抛错，提示调用 initAndroidPlatform） */
internal fun requireAndroidAppContext(): Context = appContext
    ?: error("Android 平台未初始化：请先调用 initAndroidPlatform(context)")

actual fun createSecretStore(): SecretStore {
    val ctx = appContext
        ?: error("createSecretStore() 使用前需先调用 initAndroidPlatform(context)")
    return AndroidSecretStore(ctx)
}

/**
 * Android 端机密存储：AndroidKeystore 中生成不可导出的 AES 密钥，
 * 加密后以 `iv:密文`（Base64）写入私有 SharedPreferences。
 */
internal class AndroidSecretStore(context: Context) : SecretStore {

    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun read(key: String): String? {
        val packed = prefs.getString(key, null) ?: return null
        return runCatching { decrypt(packed) }.getOrNull()
    }

    override fun write(key: String, value: String) {
        prefs.edit().putString(key, encrypt(value)).apply()
    }

    override fun clear(key: String) {
        prefs.edit().remove(key).apply()
    }

    private fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val iv = cipher.iv
        val body = cipher.doFinal(plain.encodeToByteArray())
        return Base64.encodeToString(iv, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(body, Base64.NO_WRAP)
    }

    private fun decrypt(packed: String): String {
        val sep = packed.indexOf(':')
        require(sep > 0) { "密文格式错误" }
        val iv = Base64.decode(packed.substring(0, sep), Base64.NO_WRAP)
        val body = Base64.decode(packed.substring(sep + 1), Base64.NO_WRAP)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, iv))
        return cipher.doFinal(body).decodeToString()
    }

    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)
            ?.let { return it.secretKey }

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build()
        )
        return generator.generateKey()
    }

    private companion object {
        const val PREFS_NAME = "agent_secrets"
        const val KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "kmp_filetransfer_agent_secrets"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}