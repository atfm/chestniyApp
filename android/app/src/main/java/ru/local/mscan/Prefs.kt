package ru.local.mscan

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Настройки приложения. Пароль хранится зашифрованным ключом из Android Keystore
 * (ключ не извлекается из устройства), резервное копирование приложения запрещено.
 */
class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("mscan", Context.MODE_PRIVATE)

    var url: String
        get() = sp.getString("url", "") ?: ""
        set(v) = sp.edit().putString("url", normalizeUrl(v)).apply()

    var login: String
        get() = sp.getString("login", "") ?: ""
        set(v) = sp.edit().putString("login", v.trim()).apply()

    var sound: Boolean
        get() = sp.getBoolean("sound", true)
        set(v) = sp.edit().putBoolean("sound", v).apply()

    var password: String
        get() = sp.getString("pwd", null)?.let { decrypt(it) } ?: ""
        set(v) = sp.edit().putString("pwd", encrypt(v)).apply()

    val hasPassword: Boolean get() = sp.contains("pwd")

    val isConfigured: Boolean get() = url.isNotEmpty() && login.isNotEmpty() && hasPassword

    fun api(): Api1C = Api1C(url, login, password)

    companion object {
        private const val KEY_ALIAS = "mscan_pwd_key"

        fun normalizeUrl(v: String): String = v.trim().trimEnd('/')

        private fun key(): SecretKey {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
            val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            gen.init(
                KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
            )
            return gen.generateKey()
        }

        private fun encrypt(plain: String): String {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, key())
            val ct = c.doFinal(plain.toByteArray(Charsets.UTF_8))
            return Base64.encodeToString(c.iv + ct, Base64.NO_WRAP)
        }

        private fun decrypt(enc: String): String? = try {
            val all = Base64.decode(enc, Base64.NO_WRAP)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, all, 0, 12))
            String(c.doFinal(all, 12, all.size - 12), Charsets.UTF_8)
        } catch (e: Exception) {
            null
        }
    }
}
