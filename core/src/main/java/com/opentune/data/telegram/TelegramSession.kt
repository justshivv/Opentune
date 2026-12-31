package com.opentune.data.telegram

import com.opentune.data.DebugLog as Log
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Signing in to Telegram and staying signed in: the API ID and hash, then TDLib's own steps
 * (phone number, the code Telegram sends, the two-step password when there is one, or a QR code
 * scanned in Telegram instead), each with a plain [problem] when it goes wrong.
 *
 * Signing out logs this device out of the account (TDLib's logOut), then deletes TDLib's
 * database and files and the sealed keys, so nothing of the account stays on the phone.
 *
 * Nothing typed here is logged: not the number, the code, the password or the hash. The log
 * says which step it's at.
 */
class TelegramSession(
    private val scope: CoroutineScope,
    private val factory: (() -> TelegramClient)?,
    private val keys: TelegramKeys,
    /** TDLib's database and files: in the app's no-backup storage. */
    private val root: File,
    private val device: Device,
    /** Signed in: the library may sync. */
    private val onReady: (TelegramClient) -> Unit = {},
    /** Signed out, or the session ended: the library is emptied. */
    private val onSignedOut: () -> Unit = {},
) {
    class Device(val model: String, val system: String, val appVersion: String, val language: String)

    private val _state = MutableStateFlow<TelegramState>(if (factory == null) TelegramState.Unavailable else TelegramState.NeedsKeys)
    val state: StateFlow<TelegramState> = _state.asStateFlow()
    private val _problem = MutableStateFlow<TelegramProblem?>(null)
    val problem: StateFlow<TelegramProblem?> = _problem.asStateFlow()
    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()
    private val _connection = MutableStateFlow<TgConnection?>(null)
    val connection: StateFlow<TgConnection?> = _connection.asStateFlow()

    @Volatile var client: TelegramClient? = null
        private set
    private var current: TelegramKeys.Keys? = null
    private var watching: Job? = null
    /** The listener asked to sign out (or to start over): a close that follows ends everything. */
    @Volatile private var leaving = false
    private var name: String? = null

    /** At app start: opens Telegram again when it was connected. */
    fun start() {
        if (factory == null || client != null) return
        val stored = keys.load()
        if (stored == null) {
            // A database whose key is gone can't be opened again: nothing of it is kept.
            if (root.exists()) root.deleteRecursively()
            return
        }
        open(stored)
    }

    /** The first step: the listener's own API ID and hash. False (with [problem] set) when they don't look right or can't be kept. */
    fun connect(apiId: String, apiHash: String): Boolean {
        if (factory == null) return false
        val id = TelegramKeys.validId(apiId)
        val hash = TelegramKeys.validHash(apiHash)
        if (id == null || hash == null) { _problem.value = TelegramProblem.BadKeys; return false }
        val saved = keys.save(id, hash) ?: run { _problem.value = TelegramProblem.CantStoreKeys; return false }
        _problem.value = null
        open(saved)
        return true
    }

    private fun open(stored: TelegramKeys.Keys) {
        val f = factory ?: return
        val c = try {
            f()
        } catch (e: Throwable) {
            // The native library didn't load: a processor this build has no TDLib for.
            Log.w(TAG, "Telegram can't start on this phone (${e.javaClass.simpleName})")
            _state.value = TelegramState.Unavailable
            return
        }
        current = stored
        client = c
        leaving = false
        _state.value = TelegramState.Starting
        Log.i(TAG, "Starting")
        watching?.cancel()
        lastAuth = null
        signedInOnce = false
        watching = scope.launch {
            // Listening before TDLib is asked anything: its updates aren't kept for late listeners.
            launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                c.updates.collect { u ->
                    when (u) {
                        is TgUpdate.Auth -> onAuth(c, u.state)
                        is TgUpdate.Connection -> _connection.value = u.state
                        else -> Unit
                    }
                }
            }
            runCatching { onAuth(c, c.authorizationState()) }.onFailure { fail(it) }
        }
    }

    /** The last step handled: the same step reported twice (an update and an ask) is handled once. */
    private var lastAuth: TgAuth? = null
    /** This client got as far as being signed in: a close after that is the account ending this session. */
    @Volatile private var signedInOnce = false

    private suspend fun onAuth(c: TelegramClient, auth: TgAuth) {
        synchronized(this) {
            if (c !== client || auth == lastAuth) return
            lastAuth = auth
        }
        Log.i(TAG, "Sign-in step: ${auth.javaClass.simpleName}")
        when (auth) {
            TgAuth.WaitParameters -> {
                val k = current ?: return
                runCatching {
                    c.setParameters(TgParameters(
                        apiId = k.apiId, apiHash = k.apiHash,
                        databaseDirectory = File(root, "db").path, filesDirectory = File(root, "files").path,
                        databaseKey = k.databaseKey,
                        systemLanguage = device.language, deviceModel = device.model, systemVersion = device.system, appVersion = device.appVersion,
                    ))
                }.onFailure { fail(it) }
            }
            TgAuth.Ready -> {
                signedInOnce = true
                name = runCatching { c.me().name }.getOrNull() ?: name
                runCatching { c.stayOffline() }
                _problem.value = null
                _state.value = TelegramState.Ready(name.orEmpty())
                onReady(c)
            }
            TgAuth.Closed -> closed(c)
            else -> _state.value = TelegramAuth.stateOf(auth, name)
        }
    }

    /** TDLib closed: after a sign-out, everything goes; after the account signed this device out elsewhere, sign in again. */
    private fun closed(c: TelegramClient) {
        if (c !== client) return
        client = null
        watching?.cancel()
        val wasLeaving = leaving
        // Only a session that was signed in starts over by itself; a TDLib that closes on its own
        // before that would close again, so it stops here instead of going round.
        val again = !wasLeaving && signedInOnce
        val stored = current
        wipeData()
        name = null
        onSignedOut()
        if (!again || stored == null) {
            keys.clear()
            current = null
            if (!wasLeaving) _problem.value = TelegramProblem.Other("Telegram closed before signing in finished")
            _state.value = TelegramState.NeedsKeys
            Log.i(TAG, "Signed out; local data deleted")
        } else {
            // Signed out from another device: the same keys, a fresh sign-in.
            Log.i(TAG, "The session ended; signing in again")
            open(stored)
        }
    }

    private fun wipeData() {
        if (root.exists() && !root.deleteRecursively()) Log.w(TAG, "Some of Telegram's local files couldn't be deleted")
    }

    /** The listener's number; one that can't be a number is refused here, before Telegram is asked. */
    fun submitPhone(text: String) {
        val phone = TelegramAuth.normalizePhone(text) ?: run { _problem.value = TelegramProblem.BadPhoneNumber; return }
        step { it.setPhoneNumber(phone) }
    }

    fun submitCode(text: String) {
        val code = TelegramAuth.normalizeCode(text) ?: run { _problem.value = TelegramProblem.WrongCode; return }
        step { it.checkCode(code) }
    }

    fun submitPassword(password: String) = step { it.checkPassword(password) }
    fun resendCode() = step { it.resendCode() }
    fun useQrCode() = step { it.requestQrCode() }

    /** Runs one sign-in step, busy meanwhile, saying what went wrong. */
    private fun step(block: suspend (TelegramClient) -> Unit) {
        val c = client ?: return
        if (_busy.value) return
        _busy.value = true
        _problem.value = null
        scope.launch {
            try {
                block(c)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                fail(e)
            } finally {
                _busy.value = false
            }
        }
    }

    private fun fail(e: Throwable) {
        val p = TelegramAuth.problemOf(e)
        // Only the kind: a message could quote what was typed.
        Log.w(TAG, "Sign-in step failed: ${p.javaClass.simpleName}${if (p is TelegramProblem.FloodWait) " (${p.seconds} s)" else ""}")
        // Keys Telegram refuses before anyone signed in with them: forgotten, TDLib closed, and
        // back to the keys with the reason, so they can be typed again (Telegram checks them only now).
        if (p == TelegramProblem.BadKeys && client != null && !signedInOnce && !leaving) signOut()
        _problem.value = p
    }

    fun dismissProblem() { _problem.value = null }

    /**
     * Signs out: TDLib logs this device out of the account, then its data, the library and the
     * keys are deleted. Before sign-in is finished, it starts over at the API ID and hash.
     */
    fun signOut() {
        val c = client
        leaving = true
        if (c == null) { keys.clear(); wipeData(); onSignedOut(); _state.value = if (factory == null) TelegramState.Unavailable else TelegramState.NeedsKeys; return }
        _state.value = TelegramState.SigningOut
        scope.launch {
            runCatching { c.logOut() }.onFailure { runCatching { c.close() } }
            // TDLib closes once it has logged out. Without a connection that can wait: after a
            // while it's closed here, and everything on the phone is deleted all the same.
            kotlinx.coroutines.delay(SIGN_OUT_WAIT_MS)
            if (client === c) {
                Log.w(TAG, "Sign-out didn't finish in time; closing and deleting local data anyway")
                runCatching { kotlinx.coroutines.withTimeout(5_000) { c.close() } }
                closed(c)
            }
        }
    }

    private companion object {
        const val TAG = "Telegram"
        const val SIGN_OUT_WAIT_MS = 20_000L
    }
}
