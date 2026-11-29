package com.opentune.data.account

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import com.opentune.data.DebugLog as Log
import com.opentune.data.SecretSealer
import com.opentune.data.innertube.Innertube
import com.opentune.data.innertube.InnertubeParser
import com.opentune.data.innertube.StreamResolver
import com.opentune.data.model.Account
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** One saved account as the switcher shows it. [active] marks the one playing now. */
data class SavedAccount(val id: String, val name: String, val email: String, val thumbnailUrl: String?, val active: Boolean)

/**
 * The signed-in YouTube Music sessions: the login cookie for each, and the
 * profile it belongs to. Several can be saved at once and switched between;
 * one is active and signs every request.
 *
 * Cookies are live credentials. The saved accounts (cookies, profiles and
 * the profile listened as) are stored as one blob sealed by the [SecretSealer]
 * given to [init]: on Android, AES-GCM with a key that stays in the
 * AndroidKeyStore. Never as readable text: if the blob can't be sealed or
 * opened (no keystore, a key the system dropped, a backup restored onto
 * another phone) the stored sign-in is cleared and the listener signs in
 * again. The preferences are also kept out of Android backups and device
 * transfers (res/xml/backup_rules.xml, data_extraction_rules.xml).
 * [Innertube] signs requests with the active one; no other token is minted.
 */
object AccountStore {
    private const val TAG = "AccountStore"
    /** Every saved account as JSON, sealed. */
    private const val K_SEALED = "accounts_sealed_v1"
    /** The id of the active account: a random id, nothing secret. */
    private const val K_ACTIVE = "active_id"
    // Readable keys of earlier versions, sealed and removed on first run:
    // the account list, and before it a single account.
    private const val K_LIST = "accounts_v2"
    private const val K_COOKIE = "cookie"
    private const val K_NAME = "profile_name"
    private const val K_EMAIL = "profile_email"
    private const val K_PHOTO = "profile_photo"
    private var prefs: SharedPreferences? = null
    private var sealer: SecretSealer? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Serializable
    private data class Stored(
        val id: String, val cookie: String, val name: String = "", val email: String = "", val photo: String? = null,
        /** The profile listened as ("Listen as"): a Brand channel's ids, or none for the account's own. */
        val pageId: String? = null,
        val dataSyncId: String? = null,
        val channelName: String? = null,
    )

    private val saved = mutableListOf<Stored>()
    private var activeId: String? = null

    private val _signedIn = MutableStateFlow(false)
    val signedIn: StateFlow<Boolean> = _signedIn.asStateFlow()

    private val _account = MutableStateFlow<Account?>(null)
    val account: StateFlow<Account?> = _account.asStateFlow()

    private val _listeningAs = MutableStateFlow<String?>(null)
    /** The Brand profile the active account listens as, by name; null for the account's own. */
    val listeningAs: StateFlow<String?> = _listeningAs.asStateFlow()

    /**
     * The profiles the active account can listen as: its own and any Brand
     * channel it owns, each with its own library, likes and history. Asked of
     * youtube.com's switcher first, then of YouTube Music's own list.
     */
    suspend fun profiles(): List<com.opentune.data.model.AccountChannel> {
        if (!_signedIn.value) return emptyList()
        val fromSwitcher = runCatching { InnertubeParser.parseAccountChannels(Innertube.accountSwitcher()) }.getOrDefault(emptyList())
        if (fromSwitcher.isNotEmpty()) return fromSwitcher
        return runCatching { InnertubeParser.parseAccountChannels(Innertube.accountsList()) }.getOrDefault(emptyList())
    }

    /** Listens as [channel] from now on, on the active account; remembered for it. */
    fun listenAs(channel: com.opentune.data.model.AccountChannel, own: Boolean) {
        val id = activeId ?: return
        val i = saved.indexOfFirst { it.id == id }.takeIf { it >= 0 } ?: return
        saved[i] = if (own) saved[i].copy(pageId = null, dataSyncId = null, channelName = null)
            else saved[i].copy(pageId = channel.pageId, dataSyncId = channel.dataSyncId, channelName = channel.name)
        persist()
        loading?.cancel()
        applyActive(announce = true)
        publish()
        refreshProfile()
    }

    /** Takes a saved account off this phone; the active one is signed out as [signOut] does. */
    fun remove(id: String) {
        if (id == activeId) { signOut(); return }
        if (saved.removeAll { it.id == id }) { persist(); publish() }
    }

    private val _accounts = MutableStateFlow<List<SavedAccount>>(emptyList())
    /** Every saved account, newest sign-in last, with the active one flagged. */
    val accounts: StateFlow<List<SavedAccount>> = _accounts.asStateFlow()

    /** [sealer] keeps the saved accounts unreadable at rest; the phone's is a [com.opentune.data.KeystoreSealer]. */
    fun init(context: Context, sealer: SecretSealer) {
        val p = context.getSharedPreferences("account", Context.MODE_PRIVATE)
        prefs = p
        this.sealer = sealer
        saved.clear()
        saved.addAll(load(p, sealer))
        activeId = p.getString(K_ACTIVE, null)?.takeIf { id -> saved.any { it.id == id } } ?: saved.firstOrNull()?.id
        applyActive(announce = false)
        publish()
        if (_signedIn.value) refreshProfile()
    }

    private fun decode(text: String): List<Stored> = json.decodeFromString<List<Stored>>(text).filter { hasSession(it.cookie) }

    private fun load(p: SharedPreferences, sealer: SecretSealer): List<Stored> {
        val blob = p.getString(K_SEALED, null)
        if (blob != null) {
            val opened = runCatching { decode(sealer.open(blob)) }
            opened.getOrNull()?.let { accounts ->
                // Readable copies left by an update cut short go now that the sealed one opens.
                if (hasPlaintext(p)) dropPlaintext(p)
                return accounts
            }
            // Only the exception's type: its message could quote the text it failed on.
            Log.w(TAG, "The saved sign-in can't be opened (${opened.exceptionOrNull()?.javaClass?.simpleName}); it was cleared, sign in again")
            clearStored(p, sealer)
            return emptyList()
        }
        if (!hasPlaintext(p)) return emptyList()
        // First run after the update: seal what earlier versions kept readable, check it
        // reads back, and only then remove the readable copy.
        val accounts = p.getString(K_LIST, null)?.let { runCatching { decode(it) }.getOrNull() }?.takeIf { it.isNotEmpty() }
            ?: listOfNotNull(legacyAccount(p))
        if (accounts.isNotEmpty() && !writeSealed(p, sealer, accounts))
            Log.w(TAG, "Couldn't move the saved sign-in to sealed storage; it lasts until the app closes, then sign in again")
        dropPlaintext(p)
        return accounts
    }

    private fun legacyAccount(p: SharedPreferences): Stored? {
        val cookie = p.getString(K_COOKIE, null)?.takeIf { hasSession(it) } ?: return null
        return Stored(UUID.randomUUID().toString(), cookie, p.getString(K_NAME, null).orEmpty(), p.getString(K_EMAIL, null).orEmpty(), p.getString(K_PHOTO, null))
    }

    private fun hasPlaintext(p: SharedPreferences) = listOf(K_LIST, K_COOKIE, K_NAME, K_EMAIL, K_PHOTO).any { p.contains(it) }

    private fun dropPlaintext(p: SharedPreferences) {
        p.edit(commit = true) { remove(K_LIST); remove(K_COOKIE); remove(K_NAME); remove(K_EMAIL); remove(K_PHOTO) }
    }

    /** Forgets every stored account and the key, so a new key is made at the next sign-in. */
    private fun clearStored(p: SharedPreferences, sealer: SecretSealer) {
        p.edit(commit = true) { remove(K_SEALED); remove(K_ACTIVE) }
        dropPlaintext(p)
        sealer.forget()
    }

    /**
     * Writes [accounts] sealed and checks the stored copy opens to the same text.
     * On failure nothing is left stored: no readable fallback.
     */
    private fun writeSealed(p: SharedPreferences, sealer: SecretSealer, accounts: List<Stored>): Boolean {
        val text = json.encodeToString(accounts)
        return try {
            check(p.edit().putString(K_SEALED, sealer.seal(text)).commit()) { "not written" }
            check(sealer.open(p.getString(K_SEALED, null)!!) == text) { "didn't read back" }
            true
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't seal the sign-in (${e.javaClass.simpleName}); it isn't kept on this device")
            p.edit(commit = true) { remove(K_SEALED) }
            false
        }
    }

    /** A Google cookie only signs requests if it carries one of the SAPISID cookies. */
    fun hasSession(cookie: String): Boolean =
        cookie.split(';').any { it.trim().substringBefore('=') in SESSION_COOKIES }

    /** Signs in a freshly captured cookie as a new active account. */
    fun signIn(cookie: String) {
        val id = UUID.randomUUID().toString()
        saved.add(Stored(id, cookie))
        activeId = id
        fresh = false
        Innertube.cookie = cookie
        Innertube.selectChannel(null, null)
        _listeningAs.value = null
        // Verdicts and client stand-downs made under another session don't hold now.
        StreamResolver.onSessionChanged()
        _signedIn.value = true
        _account.value = null
        persist()
        publish()
        refreshProfile()
    }

    /** Makes a saved account the active one. */
    fun switchTo(id: String) {
        if (id == activeId || saved.none { it.id == id }) return
        loading?.cancel()
        activeId = id
        fresh = false
        applyActive(announce = true)
        persist()
        publish()
        if (_signedIn.value) refreshProfile()
    }

    /** Signs out the active account; another saved account takes over if there is one. */
    fun signOut() {
        loading?.cancel()
        fresh = false
        saved.removeAll { it.id == activeId }
        activeId = saved.firstOrNull()?.id
        applyActive(announce = true)
        persist()
        publish()
        if (_signedIn.value) refreshProfile()
    }

    /** Points [Innertube] at the active account's cookie and shows its last-known profile. */
    private fun applyActive(announce: Boolean) {
        val a = saved.firstOrNull { it.id == activeId && hasSession(it.cookie) }
        if (a == null) {
            activeId = null
            Innertube.cookie = null
            Innertube.selectChannel(null, null)
            _listeningAs.value = null
            if (announce) StreamResolver.onSessionChanged()
            _signedIn.value = false
            _account.value = null
            return
        }
        Innertube.cookie = a.cookie
        // The account's chosen profile; its own when none was chosen.
        Innertube.selectChannel(a.pageId, a.dataSyncId)
        _listeningAs.value = a.channelName
        if (announce) StreamResolver.onSessionChanged()
        _signedIn.value = true
        _account.value = if (a.name.isNotBlank()) Account(a.name, a.email, a.photo) else null
    }

    private fun publish() {
        _accounts.value = saved.map { SavedAccount(it.id, it.name, it.email, it.photo, it.id == activeId) }
    }

    private fun persist() {
        val p = prefs ?: return
        val s = sealer ?: return
        val accounts = saved.toList()
        if (accounts.isEmpty()) p.edit(commit = true) { remove(K_SEALED) } else writeSealed(p, s, accounts)
        p.edit { if (activeId != null) putString(K_ACTIVE, activeId) else remove(K_ACTIVE) }
    }

    private var loading: Job? = null
    /** Whether this run of the app has read the profile from YouTube Music, not only from last time. */
    @Volatile private var fresh = false

    /**
     * Reads the active account's profile, trying again a few times if the
     * network isn't there yet. The process can start in the background (the
     * widget refreshes after an update, say) before the phone lets it go
     * online, and that process then lives on into the next time the app opens.
     */
    fun refreshProfile() {
        loading?.cancel()
        val target = activeId
        loading = scope.launch {
            for ((attempt, wait) in RETRY_MS.withIndex()) {
                delay(wait)
                val result = runCatching {
                    Innertube.ensureSessionScope()
                    InnertubeParser.parseAccount(Innertube.accountMenu())
                }
                if (!_signedIn.value || activeId != target) return@launch
                // No profile in the answer is treated like no answer: the one from last time stays.
                val a = result.getOrNull()
                if (a != null) {
                    _account.value = a
                    fresh = true
                    record(target, a)
                    return@launch
                }
                val why = com.opentune.i18n.Tr.f("Couldn't read the account profile (try {0})", attempt + 1)
                result.exceptionOrNull()?.let { Log.w(TAG, why, it) } ?: Log.w(TAG, "$why: no profile in the answer")
            }
        }
    }

    /** Stores the loaded profile on its account and drops any duplicate of the same email. */
    private fun record(id: String?, a: Account) {
        var changed = false
        for (i in saved.indices) if (saved[i].id == id) {
            saved[i] = saved[i].copy(name = a.name, email = a.email, photo = a.thumbnailUrl)
            changed = true
        }
        if (a.email.isNotBlank() && saved.removeAll { it.id != id && it.email == a.email }) changed = true
        if (changed) { persist(); publish() }
    }

    /** Called when the app comes to the front: a signed-in session whose profile didn't load this run tries again. */
    fun ensureProfile() {
        if (_signedIn.value && !fresh && loading?.isActive != true) refreshProfile()
    }

    private val SESSION_COOKIES = setOf("SAPISID", "__Secure-3PAPISID", "__Secure-1PAPISID")

    /** Waits before each try at the profile: now, then after 3 s, 10 s and 30 s. */
    private val RETRY_MS = listOf(0L, 3_000L, 10_000L, 30_000L)
}
