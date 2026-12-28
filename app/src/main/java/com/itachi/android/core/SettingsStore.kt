package com.itachi.android.core

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

class SettingsStore(context: Context, private val db: ItachiDb) {

    private val fallbackPrefs: SharedPreferences =
        context.getSharedPreferences("itachi_secrets_local", Context.MODE_PRIVATE)

    private val securePrefs: SharedPreferences? = createSecurePrefs(context)

    private fun createSecurePrefs(context: Context): SharedPreferences? {
        return try {
            val masterKey = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                context,
                "itachi_secrets_enc",
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (_: Exception) {
            null
        }
    }

    fun get(key: String, default: String = ""): String {
        return runCatching {
            val dbHandle = db.readableDatabase
            dbHandle.rawQuery("SELECT value FROM settings WHERE key = ?", arrayOf(key)).use { c ->
                if (c.moveToFirst()) c.getString(0) else default
            }
        }.getOrDefault(default)
    }

    fun set(key: String, value: String) {
        runCatching {
            val dbHandle = db.writableDatabase
            dbHandle.execSQL(
                """
                INSERT INTO settings(key, value, updated) VALUES(?, ?, ?)
                ON CONFLICT(key) DO UPDATE SET value = excluded.value, updated = excluded.updated
                """.trimIndent(),
                arrayOf(key, value, System.currentTimeMillis())
            )
        }
    }

    fun flag(key: String, default: Boolean = false): Boolean {
        val v = get(key, if (default) "1" else "0").lowercase()
        return v == "1" || v == "true" || v == "yes"
    }

    fun setFlag(key: String, value: Boolean) {
        set(key, if (value) "1" else "0")
    }

    fun number(key: String, default: Int): Int {
        return get(key, default.toString()).toIntOrNull() ?: default
    }

    fun cleanKey(raw: String): String {
        return raw.trim()
            .removePrefix("Bearer ")
            .removePrefix("bearer ")
            .trim('"', '\'', ' ', '\n', '\r', '\t')
    }

    /**
     * Reliable secret storage: tries EncryptedSharedPreferences first,
     * and gracefully falls back to MODE_PRIVATE SharedPreferences so Keystore bugs
     * on Xiaomi/Oppo/Vivo/Samsung devices NEVER lose the user's API key.
     * Uses synchronous commit() so keys survive immediate app close.
     */
    fun getSecret(name: String): String? {
        val fromSecure = runCatching { securePrefs?.getString(name, null) }.getOrNull()
        if (!fromSecure.isNullOrBlank()) return cleanKey(fromSecure)
        val fromFallback = runCatching { fallbackPrefs.getString(name, null) }.getOrNull()
        if (!fromFallback.isNullOrBlank()) return cleanKey(fromFallback)
        return null
    }

    fun setSecret(name: String, value: String) {
        val cleaned = cleanKey(value)
        if (cleaned.isBlank()) {
            runCatching { securePrefs?.edit()?.remove(name)?.commit() }
            runCatching { fallbackPrefs.edit().remove(name).commit() }
            return
        }
        val wroteSecure = runCatching {
            securePrefs?.edit()?.putString(name, cleaned)?.commit() == true
        }.getOrDefault(false)
        if (!wroteSecure) {
            runCatching { fallbackPrefs.edit().putString(name, cleaned).commit() }
        } else {
            // Ensure no stale copy remains in fallback when secure store succeeded
            runCatching { fallbackPrefs.edit().remove(name).commit() }
        }
    }

    fun maskedSecret(name: String): String {
        val k = getSecret(name) ?: return ""
        return if (k.length <= 8) "••••••"
        else "${k.take(4)}••••••${k.takeLast(4)}"
    }

    fun hasSecret(name: String): Boolean = !getSecret(name).isNullOrBlank()

    // Usage tracking
    fun addUsage(provider: String, tokensIn: Long = 0, tokensOut: Long = 0) {
        val day = Phrase.dayKey()
        runCatching {
            db.writableDatabase.execSQL(
                """
                INSERT INTO usage(day, provider, requests, units_in, units_out) VALUES(?, ?, 1, ?, ?)
                ON CONFLICT(day, provider) DO UPDATE SET
                    requests = requests + 1,
                    units_in = units_in + excluded.units_in,
                    units_out = units_out + excluded.units_out
                """.trimIndent(),
                arrayOf(day, provider, tokensIn, tokensOut)
            )
        }
    }

    fun requestsToday(provider: String? = null): Long {
        val day = Phrase.dayKey()
        val sql = if (provider == null) {
            "SELECT COALESCE(SUM(requests), 0) FROM usage WHERE day = ?"
        } else {
            "SELECT COALESCE(SUM(requests), 0) FROM usage WHERE day = ? AND provider = ?"
        }
        val args = if (provider == null) arrayOf(day) else arrayOf(day, provider)
        return runCatching {
            db.readableDatabase.rawQuery(sql, args).use { c ->
                if (c.moveToFirst()) c.getLong(0) else 0L
            }
        }.getOrDefault(0L)
    }

    data class UsageRow(val day: String, val provider: String, val requests: Long, val tokensIn: Long, val tokensOut: Long)

    fun usageHistory(limit: Int = 30): List<UsageRow> {
        val list = mutableListOf<UsageRow>()
        runCatching {
            db.readableDatabase.rawQuery(
                "SELECT day, provider, requests, units_in, units_out FROM usage ORDER BY day DESC, requests DESC LIMIT ?",
                arrayOf(limit.toString())
            ).use { c ->
                while (c.moveToNext()) {
                    list.add(UsageRow(c.getString(0), c.getString(1), c.getLong(2), c.getLong(3), c.getLong(4)))
                }
            }
        }
        return list
    }

    fun clearSecretsAndReset() {
        runCatching { securePrefs?.edit()?.clear()?.commit() }
        runCatching { fallbackPrefs.edit().clear().commit() }
    }
}
