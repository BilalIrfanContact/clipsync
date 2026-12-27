package dev.biloo.clipsync

import android.util.Base64
import org.json.JSONObject
import java.security.MessageDigest

/**
 * Wire payload shared with Ubuntu's clipsyncd daemon.
 */
data class ClipMessage(
    val mime: String,
    val hash: String,
    val data: String,
    val ts: Long,
)

object ClipProtocol {
    const val MAX_BYTES = 15 * 1024 * 1024

    /**
     * Compute SHA-256 hex digest of "<canonicalMime>:<rawBytes>", identical to clipsyncd & GNOME extension.
     */
    fun computeHash(canonicalMime: String, rawBytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update("$canonicalMime:".toByteArray(Charsets.UTF_8))
        digest.update(rawBytes)
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun normalizeMime(raw: String?): String? {
        val base = raw?.substringBefore(';')?.trim()?.lowercase() ?: return null
        return when (base) {
            "text/plain", "text/html" -> "text/plain"
            "image/png" -> "image/png"
            "image/jpeg", "image/jpg" -> "image/jpeg"
            "image/webp" -> "image/webp"
            else -> null
        }
    }

    fun encodeClipJson(clip: ClipMessage): String {
        return JSONObject()
            .put("type", "clip")
            .put("mime", clip.mime)
            .put("hash", clip.hash)
            .put("data", clip.data)
            .put("ts", clip.ts)
            .toString()
    }

    fun encodeHelloJson(device: String): String {
        return JSONObject()
            .put("type", "hello")
            .put("device", device)
            .put("version", 1)
            .toString()
    }

    fun decodeClipJson(raw: String): ClipMessage? {
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        if (obj.optString("type") != "clip") return null
        val mime = obj.optString("mime")
        val hash = obj.optString("hash")
        val data = obj.optString("data")
        val ts = obj.optLong("ts", System.currentTimeMillis())
        if (mime.isBlank() || data.isEmpty() || hash.isBlank()) return null
        return ClipMessage(mime = mime, hash = hash, data = data, ts = ts)
    }

    fun encodeBase64(bytes: ByteArray): String =
        Base64.encodeToString(bytes, Base64.NO_WRAP)

    fun decodeBase64(b64: String): ByteArray =
        Base64.decode(b64, Base64.DEFAULT)
}
