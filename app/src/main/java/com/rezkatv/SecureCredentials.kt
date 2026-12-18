package com.rezkatv

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec

/** Encrypted local credentials. AES key is non-exportable and protected by Android Keystore. */
object SecureCredentials {
    private const val PREFS = "cinemax_secure_credentials"
    private const val KEY_ALIAS = "cinemax_credentials_aes_v1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    @Volatile private var appContext: Context? = null

    fun initialize(context: Context) { appContext = context.applicationContext }
    private fun prefs() = requireNotNull(appContext) { "SecureCredentials not initialized" }
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Synchronized fun save(service: String, login: String, password: String) {
        val editor = prefs().edit()
        if (login.isBlank() && password.isBlank()) {
            editor.remove("${service}_login").remove("${service}_password").apply()
            return
        }
        editor.putString("${service}_login", encrypt(login))
            .putString("${service}_password", encrypt(password)).apply()
    }

    // === DEV FALLBACKS (Astra UPDATE#10 §10) ===
    // Значения инжектятся через BuildConfig ТОЛЬКО в debug-сборке (из local.properties,
    // git-ignored); в релизе — пустые строки. Сохранённое в настройках всегда имеет
    // приоритет. ВНИМАНИЕ: старые значения уже попали в публичную историю git
    // (коммит 8c11997) — их нужно ротировать на стороне сервисов, а не просто убрать.
    private val DEV_FILMIX_LOGIN = BuildConfig.DEV_FILMIX_LOGIN
    private val DEV_FILMIX_PASSWORD = BuildConfig.DEV_FILMIX_PASSWORD
    private val DEV_REZKA_LOGIN = BuildConfig.DEV_REZKA_LOGIN
    private val DEV_REZKA_PASSWORD = BuildConfig.DEV_REZKA_PASSWORD
    // === END DEV FALLBACKS ===

    fun login(service: String): String {
        val v = read("${service}_login")
        if (v.isNotBlank()) return v
        return when (service) {
            "filmix" -> DEV_FILMIX_LOGIN
            "rezka" -> DEV_REZKA_LOGIN
            else -> ""
        }
    }

    fun password(service: String): String {
        val v = read("${service}_password")
        if (v.isNotBlank()) return v
        return when (service) {
            "filmix" -> DEV_FILMIX_PASSWORD
            "rezka" -> DEV_REZKA_PASSWORD
            else -> ""
        }
    }

    fun has(service: String): Boolean = login(service).isNotBlank() || password(service).isNotBlank()

    private fun read(name: String): String = try {
        prefs().getString(name, null)?.let(::decrypt).orEmpty()
    } catch (_: Exception) { "" }

    @Synchronized private fun encrypt(value: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getKey())
        val encrypted = cipher.doFinal(value.toByteArray(StandardCharsets.UTF_8))
        return Base64.encodeToString(cipher.iv + encrypted, Base64.NO_WRAP)
    }

    private fun decrypt(value: String): String {
        val data = Base64.decode(value, Base64.NO_WRAP)
        require(data.size > 12) { "Invalid encrypted credential" }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, getKey(), GCMParameterSpec(128, data, 0, 12))
        return String(cipher.doFinal(data, 12, data.size - 12), StandardCharsets.UTF_8)
    }

    @Synchronized private fun getKey(): java.security.Key {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        store.getKey(KEY_ALIAS, null)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true).build())
        return generator.generateKey()
    }
}
