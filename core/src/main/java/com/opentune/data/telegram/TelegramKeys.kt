package com.opentune.data.telegram

import android.content.SharedPreferences
import androidx.core.content.edit
import com.opentune.data.DebugLog as Log
import com.opentune.data.SecretSealer
import java.security.SecureRandom
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * The listener's own Telegram API ID and API hash (from my.telegram.org), and the key TDLib
 * encrypts its database with. All three are kept as one blob sealed by [sealer] (on the phone,
 * AES-GCM with a key that stays in the AndroidKeyStore), never as readable text: when the
 * blob can't be sealed or opened (a key the system dropped, a backup restored onto another
 * phone) it is cleared and the listener connects again. The preferences file is left out of
 * backups and device transfers too (res/xml/backup_rules.xml, data_extraction_rules.xml).
 */
class TelegramKeys(private val prefs: SharedPreferences, private val sealer: SecretSealer) {
    class Keys(val apiId: Int, val apiHash: String, val databaseKey: ByteArray) {
        override fun toString() = "Keys(…)"
    }

    @Serializable
    private class Stored(val apiId: Int, val apiHash: String, val databaseKey: String)

    private val json = Json { ignoreUnknownKeys = true }

    /** Whether anything is stored, opened or not. */
    fun stored(): Boolean = prefs.contains(K_SEALED)

    /** The stored keys, or null when there are none or they can't be opened (they're cleared then). */
    fun load(): Keys? {
        val blob = prefs.getString(K_SEALED, null) ?: return null
        return runCatching { decode(sealer.open(blob)) }
            .onFailure { Log.w(TAG, "The stored Telegram keys can't be opened (${it.javaClass.simpleName}); cleared, connect again") }
            .getOrNull() ?: run { clear(); null }
    }

    /**
     * Stores [apiId] and [apiHash], with the database key already stored or a new random one.
     * Checks the stored copy opens to the same; null, with nothing kept, when it doesn't.
     */
    fun save(apiId: Int, apiHash: String): Keys? {
        val key = load()?.databaseKey ?: ByteArray(DATABASE_KEY_BYTES).also { SecureRandom().nextBytes(it) }
        val text = json.encodeToString(Stored.serializer(), Stored(apiId, apiHash, java.util.Base64.getEncoder().encodeToString(key)))
        return try {
            check(prefs.edit().putString(K_SEALED, sealer.seal(text)).commit()) { "not written" }
            check(sealer.open(prefs.getString(K_SEALED, null)!!) == text) { "didn't read back" }
            Keys(apiId, apiHash, key)
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't seal the Telegram keys (${e.javaClass.simpleName}); nothing kept")
            prefs.edit(commit = true) { remove(K_SEALED) }
            null
        }
    }

    /** Forgets the keys and the sealing key itself. */
    fun clear() {
        prefs.edit(commit = true) { remove(K_SEALED) }
        sealer.forget()
    }

    private fun decode(text: String): Keys {
        val s = json.decodeFromString(Stored.serializer(), text)
        return Keys(s.apiId, s.apiHash, java.util.Base64.getDecoder().decode(s.databaseKey))
    }

    companion object {
        private const val TAG = "Telegram"
        private const val K_SEALED = "keys_sealed_v1"
        const val DATABASE_KEY_BYTES = 32
        /** The preferences file the sealed keys live in. */
        const val PREFS = "telegram"

        /** An API ID is a positive number; an API hash is 32 hex digits, as my.telegram.org gives them. */
        fun validId(text: String): Int? = text.trim().toIntOrNull()?.takeIf { it > 0 }
        fun validHash(text: String): String? = text.trim().lowercase().takeIf { it.matches(Regex("[0-9a-f]{32}")) }
    }
}
