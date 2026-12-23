// Copyright © 2026 Starlight
// SPDX-License-Identifier: Apache-2.0

package app.bystarlight.blizko.tailscale

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class TailscaleConfig(
    val enabled: Boolean = false,
    val authKey: String = "",
    val hostname: String = "",
    val controlUrl: String = "",
)

/** Stores Tailscale settings, sealing the auth key with an Android Keystore AES-GCM key. */
class TailscaleStore(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("tailscale_config", Context.MODE_PRIVATE)
    private val cipher = AuthKeyCipher()

    fun stateDir(): File = File(appContext.filesDir, "tailscale")

    fun hasPersistedNodeState(): Boolean {
        val dir = stateDir()
        if (!dir.isDirectory) return false
        val stateFile = File(dir, "tailscaled.state")
        return stateFile.isFile && stateFile.length() > 0L
    }

    fun defaultHostname(): String {
        val model = Build.MODEL.orEmpty().trim()
        return TailscaleRouting.sanitizeHostname(
            if (model.isNotEmpty()) "blizko-$model" else "blizko-android"
        )
    }

    fun load(): TailscaleConfig {
        val storedHost = prefs.getString(KEY_HOSTNAME, "").orEmpty().trim()
        return TailscaleConfig(
            enabled = prefs.getBoolean(KEY_ENABLED, false),
            authKey = cipher.decrypt(prefs.getString(KEY_AUTH_KEY, "").orEmpty()),
            hostname = storedHost.ifEmpty { defaultHostname() },
            controlUrl = prefs.getString(KEY_CONTROL_URL, "").orEmpty().trim(),
        )
    }

    fun save(config: TailscaleConfig) {
        val safeHost = TailscaleRouting.sanitizeHostname(config.hostname.ifBlank { defaultHostname() })
        prefs.edit()
            .putBoolean(KEY_ENABLED, config.enabled)
            .putString(KEY_AUTH_KEY, cipher.encrypt(config.authKey.trim()))
            .putString(KEY_HOSTNAME, safeHost)
            .putString(KEY_CONTROL_URL, config.controlUrl.trim())
            .apply()
    }

    fun clear() {
        prefs.edit().clear().apply()
    }

    fun isConfigured(): Boolean {
        val cfg = load()
        return cfg.authKey.isNotBlank() || hasPersistedNodeState()
    }

    fun isConfiguredAndEnabled(): Boolean {
        val cfg = load()
        return cfg.enabled && (cfg.authKey.isNotBlank() || hasPersistedNodeState())
    }

    private class AuthKeyCipher {
        private val alias = "app.bystarlight.blizko.tailscale-auth-key"

        private fun key(): SecretKey? = try {
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (store.getKey(alias, null) as? SecretKey) ?: run {
                val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
                generator.init(
                    KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setKeySize(256)
                        .build()
                )
                generator.generateKey()
            }
        } catch (_: Exception) {
            null
        }

        fun encrypt(plain: String): String {
            if (plain.isEmpty()) return ""
            val k = key() ?: return "plain:" + Base64.encodeToString(plain.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            return try {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, k)
                val encrypted = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
                "enc:" + Base64.encodeToString(cipher.iv + encrypted, Base64.NO_WRAP)
            } catch (_: Exception) {
                "plain:" + Base64.encodeToString(plain.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            }
        }

        fun decrypt(stored: String): String {
            if (stored.isEmpty()) return ""
            return try {
                when {
                    stored.startsWith("plain:") ->
                        String(Base64.decode(stored.removePrefix("plain:"), Base64.NO_WRAP), Charsets.UTF_8)
                    stored.startsWith("enc:") -> {
                        val bytes = Base64.decode(stored.removePrefix("enc:"), Base64.NO_WRAP)
                        val k = key() ?: return ""
                        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                        cipher.init(Cipher.DECRYPT_MODE, k, GCMParameterSpec(128, bytes, 0, 12))
                        String(cipher.doFinal(bytes, 12, bytes.size - 12), Charsets.UTF_8)
                    }
                    else -> ""
                }
            } catch (_: Exception) {
                ""
            }
        }
    }

    companion object {
        private const val KEY_ENABLED = "enabled"
        private const val KEY_AUTH_KEY = "auth_key"
        private const val KEY_HOSTNAME = "hostname"
        private const val KEY_CONTROL_URL = "control_url"
    }
}
