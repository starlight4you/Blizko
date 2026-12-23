// Copyright © 2026 Starlight
// SPDX-License-Identifier: Apache-2.0

package app.bystarlight.blizko.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import app.bystarlight.blizko.protocol.BandwidthProfile
import app.bystarlight.blizko.session.ConnectionMode
import app.bystarlight.blizko.session.DisplaySource
import app.bystarlight.blizko.session.HidpiMode
import app.bystarlight.blizko.session.SessionOptions
import app.bystarlight.blizko.session.VideoCodecPreference
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import kotlin.math.roundToInt

data class Computer(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val host: String,
    val port: Int = 5900,
    val username: String,
    val password: String = "",
    val connectionMode: ConnectionMode = ConnectionMode.AUTO,
    val codec: VideoCodecPreference = VideoCodecPreference.HEVC,
    val hidpi: HidpiMode = HidpiMode.AUTO,
    val hdr: Boolean = false,
    val bandwidthProfile: BandwidthProfile = BandwidthProfile.FULL,
    val displaySource: DisplaySource = DisplaySource.DEVICE,
    val useTailscale: Boolean = false,
) {
    fun toSessionOptions(): SessionOptions = SessionOptions(
        host = host.trim(), port = port, username = username, password = password,
        connectionMode = connectionMode, codec = codec, hidpi = hidpi, hdr = hdr,
        bandwidthProfile = bandwidthProfile, displaySource = displaySource,
    )
}

/** Saves computers as JSON, encrypting passwords with an AES-GCM key held by Android Keystore. */
class ComputerStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("computers", Context.MODE_PRIVATE)
    private val thumbnailsDir = File(context.applicationContext.filesDir, "thumbnails")
    private val secret = SecretCipher()

    fun all(): List<Computer> {
        val raw = prefs.getString("items", "[]") ?: "[]"
        return try {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { index ->
                val o = array.optJSONObject(index) ?: return@mapNotNull null
                runCatching { fromJson(o) }.getOrNull()
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun find(id: String?): Computer? = all().firstOrNull { it.id == id }

    fun save(computer: Computer) {
        val items = all().toMutableList()
        val index = items.indexOfFirst { it.id == computer.id }
        if (index >= 0) items[index] = computer else items.add(computer)
        write(items)
    }

    fun delete(id: String) {
        write(all().filterNot { it.id == id })
        deleteThumbnail(id)
    }

    fun thumbnailFile(id: String): File {
        val safe = id.replace(Regex("[^A-Za-z0-9._-]"), "_")
        return File(thumbnailsDir, "$safe.jpg")
    }

    fun loadThumbnail(id: String): Bitmap? {
        val file = thumbnailFile(id)
        if (!file.isFile) return null
        return try {
            BitmapFactory.decodeFile(file.absolutePath)
        } catch (_: Throwable) {
            null
        }
    }

    fun saveThumbnail(id: String, source: Bitmap) {
        if (source.isRecycled || source.width <= 0 || source.height <= 0) return
        try {
            if (!thumbnailsDir.exists()) thumbnailsDir.mkdirs()
            val maxWidth = 640
            val scaled = if (source.width > maxWidth) {
                val h = (source.height.toFloat() * maxWidth / source.width).roundToInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(source, maxWidth, h, true)
            } else {
                source
            }
            val target = thumbnailFile(id)
            val tmp = File(thumbnailsDir, "${target.name}.tmp")
            FileOutputStream(tmp).use { out ->
                scaled.compress(Bitmap.CompressFormat.JPEG, 82, out)
            }
            if (scaled !== source) scaled.recycle()
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        } catch (_: Throwable) {
        }
    }

    fun deleteThumbnail(id: String) {
        try {
            thumbnailFile(id).delete()
        } catch (_: Throwable) {
        }
    }

    private fun write(items: List<Computer>) {
        val array = JSONArray()
        for (item in items) array.put(toJson(item))
        prefs.edit().putString("items", array.toString()).apply()
    }

    private fun toJson(c: Computer): JSONObject = JSONObject().apply {
        put("id", c.id); put("name", c.name); put("host", c.host); put("port", c.port)
        put("username", c.username); put("password", secret.encrypt(c.password))
        put("connectionMode", c.connectionMode.name); put("codec", c.codec.name)
        put("hidpi", c.hidpi.name); put("hdr", c.hdr)
        put("bandwidth", c.bandwidthProfile.name); put("displaySource", c.displaySource.name)
        put("useTailscale", c.useTailscale)
    }

    private fun fromJson(o: JSONObject): Computer = Computer(
        id = o.optString("id", UUID.randomUUID().toString()),
        name = o.optString("name", "Mac"),
        host = o.optString("host", ""),
        port = o.optInt("port", 5900),
        username = o.optString("username", ""),
        password = secret.decrypt(o.optString("password", "")),
        connectionMode = enumOr(o.optString("connectionMode"), ConnectionMode.AUTO),
        codec = enumOr(o.optString("codec"), VideoCodecPreference.HEVC),
        hidpi = enumOr(o.optString("hidpi"), HidpiMode.AUTO),
        hdr = o.optBoolean("hdr", false),
        bandwidthProfile = enumOr(o.optString("bandwidth"), BandwidthProfile.FULL),
        displaySource = enumOr(o.optString("displaySource"), DisplaySource.DEVICE),
        useTailscale = o.optBoolean("useTailscale", false),
    )

    private inline fun <reified T : Enum<T>> enumOr(name: String, fallback: T): T =
        enumValues<T>().firstOrNull { it.name == name } ?: fallback

    private class SecretCipher {
        private val alias = "app.bystarlight.blizko.computer-passwords"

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
        } catch (e: Exception) {
            null
        }

        fun encrypt(plain: String): String {
            if (plain.isEmpty()) return ""
            val k = key() ?: return "plain:" + Base64.encodeToString(plain.toByteArray(), Base64.NO_WRAP)
            return try {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, k)
                val encrypted = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
                "enc:" + Base64.encodeToString(cipher.iv + encrypted, Base64.NO_WRAP)
            } catch (e: Exception) {
                "plain:" + Base64.encodeToString(plain.toByteArray(), Base64.NO_WRAP)
            }
        }

        fun decrypt(stored: String): String {
            if (stored.isEmpty()) return ""
            return try {
                when {
                    stored.startsWith("plain:") -> String(Base64.decode(stored.removePrefix("plain:"), Base64.NO_WRAP), Charsets.UTF_8)
                    stored.startsWith("enc:") -> {
                        val bytes = Base64.decode(stored.removePrefix("enc:"), Base64.NO_WRAP)
                        val k = key() ?: return ""
                        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                        cipher.init(Cipher.DECRYPT_MODE, k, GCMParameterSpec(128, bytes, 0, 12))
                        String(cipher.doFinal(bytes, 12, bytes.size - 12), Charsets.UTF_8)
                    }
                    else -> ""
                }
            } catch (e: Exception) { "" }
        }
    }
}
