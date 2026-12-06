package com.codleander.gamebooster

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject

/**
 * One-file backup of every setting plus the session history, written through the system
 * document picker so nothing leaves the device unless the user picks a destination.
 *
 * Imported files are untrusted input: size is capped, only known setting keys with the
 * expected type are accepted, and the private DNS switch is never turned on by a backup.
 */
object Backup {

    const val FILE_NAME = "flash-booster-backup.json"
    const val MIME = "application/json"

    private const val SETTINGS_FILE = "booster_settings"
    private const val HISTORY_FILE = "booster_history"
    private const val MAX_HISTORY = 2000
    private const val MAX_IMPORT_BYTES = 2 * 1024 * 1024
    private const val MAX_STRING_LENGTH = 256

    private val booleanKeys = setOf(
        "auto_boost", "game_mode", "notify_boosts", "amoled", "fps_hud",
        "ambient_audio", "refresh_lock", "liquid_glass", "thermal_guard_optin"
    )
    private val intKeys = setOf(
        "boost_mode", "accent", "sound_pack", "backdrop", "break_minutes", "dns_preset"
    )
    private val stringKeys = setOf("language", "display_name", "dns_ip", "dns_host")

    fun export(context: Context, uri: Uri): Boolean {
        val settings = context.getSharedPreferences(SETTINGS_FILE, Context.MODE_PRIVATE).all
            .filterKeys { it in booleanKeys || it in intKeys || it in stringKeys }
        val history = context.getSharedPreferences(HISTORY_FILE, Context.MODE_PRIVATE)
            .getString("sessions", "[]") ?: "[]"
        val payload = JSONObject().apply {
            put("app", "FLASH BOOSTER")
            put("format", 1)
            put("exported_at", System.currentTimeMillis())
            put("version", BuildConfig.VERSION_NAME)
            put("settings", JSONObject(settings))
            put("history", runCatching { JSONArray(history) }.getOrDefault(JSONArray()))
        }
        return runCatching {
            context.contentResolver.openOutputStream(uri)?.use { stream ->
                stream.write(payload.toString(2).toByteArray())
            } != null
        }.getOrDefault(false)
    }

    fun import(context: Context, uri: Uri): Boolean {
        val text = runCatching {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                val bytes = stream.readNBytesCompat(MAX_IMPORT_BYTES + 1)
                if (bytes.size > MAX_IMPORT_BYTES) null else bytes.decodeToString()
            }
        }.getOrNull() ?: return false
        val payload = runCatching { JSONObject(text) }.getOrNull() ?: return false
        if (payload.optString("app") != "FLASH BOOSTER") return false
        val settings = payload.optJSONObject("settings") ?: return false

        val editor = context.getSharedPreferences(SETTINGS_FILE, Context.MODE_PRIVATE).edit()
        val keys = settings.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val value = settings.opt(key)
            when {
                key in booleanKeys && value is Boolean -> editor.putBoolean(key, value)
                key in intKeys && value is Int -> editor.putInt(key, value.coerceIn(-1, 1000))
                key in stringKeys && value is String ->
                    editor.putString(key, value.trim().take(MAX_STRING_LENGTH))
            }
        }
        // A restored file must never switch the VPN-backed DNS on by itself.
        editor.putBoolean("dns_enabled", false)
        editor.apply()

        val history = payload.optJSONArray("history")
        if (history != null) {
            val capped = JSONArray()
            val from = (history.length() - MAX_HISTORY).coerceAtLeast(0)
            for (index in from until history.length()) {
                history.optJSONObject(index)?.let { capped.put(it) }
            }
            context.getSharedPreferences(HISTORY_FILE, Context.MODE_PRIVATE).edit()
                .putString("sessions", capped.toString())
                .apply()
        }
        return true
    }

    private fun java.io.InputStream.readNBytesCompat(limit: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (out.size() < limit) {
            val count = read(buffer, 0, minOf(buffer.size, limit - out.size()))
            if (count < 0) break
            out.write(buffer, 0, count)
        }
        return out.toByteArray()
    }
}
