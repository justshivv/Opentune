package com.opentune.data.telegram

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.opentune.data.account.FakeSealer
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Connecting Telegram: the API ID and hash are kept sealed, never readable; the sign-in goes
 * phone → code → password with a plain problem for each way it goes wrong; signing out logs out
 * and deletes TDLib's data and the keys.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class TelegramSessionTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val prefs get() = context.getSharedPreferences(TelegramKeys.PREFS, Context.MODE_PRIVATE)
    private val sealer = FakeSealer()
    private val keys get() = TelegramKeys(prefs, sealer)
    private lateinit var root: File
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val clients = mutableListOf<FakeTelegramClient>()
    @Volatile private var readyCount = 0
    @Volatile private var signedOutCount = 0

    private val hash = "0123456789abcdef0123456789abcdef"

    @Before fun setUp() {
        prefs.edit().clear().commit()
        root = File(context.noBackupFilesDir, "telegram-test").apply { deleteRecursively() }
    }

    @After fun tearDown() = scope.cancel()

    private fun session(available: Boolean = true) = TelegramSession(
        scope, if (available) ({ FakeTelegramClient().also { clients += it } }) else null, keys, root,
        TelegramSession.Device("Example Phone", "Android 15", "1.1.0", "en"),
        onReady = { readyCount++ }, onSignedOut = { signedOutCount++ },
    )

    private fun eventually(what: String, check: () -> Boolean) {
        val until = System.currentTimeMillis() + 5_000
        while (!check()) {
            if (System.currentTimeMillis() > until) throw AssertionError("Timed out waiting for $what")
            Thread.sleep(10)
        }
    }

    @Test fun keysAreStoredSealedAndNeverReadable() {
        val saved = keys.save(12345678, hash)
        assertNotNull(saved)
        assertEquals(TelegramKeys.DATABASE_KEY_BYTES, saved!!.databaseKey.size)
        val stored = prefs.all.values.joinToString("\n") { it.toString() }
        assertFalse("the API hash is readable", hash in stored)
        assertFalse("the API ID is readable", "12345678" in stored)
        assertFalse("the database key is readable", java.util.Base64.getEncoder().encodeToString(saved.databaseKey) in stored)
        val loaded = keys.load()!!
        assertEquals(12345678, loaded.apiId)
        assertEquals(hash, loaded.apiHash)
        assertTrue(saved.databaseKey.contentEquals(loaded.databaseKey))
        // Saving new keys keeps the database key: the database stays readable.
        assertTrue(saved.databaseKey.contentEquals(keys.save(87654321, hash.reversed())!!.databaseKey))
    }

    @Test fun keysThatCantBeOpenedAreClearedNotKept() {
        keys.save(12345678, hash)
        sealer.key = 2 // another phone's key, as after a backup restored elsewhere
        assertNull(keys.load())
        assertFalse(keys.stored())
        assertTrue(sealer.forgotten > 0)
        sealer.key = 1
        sealer.unavailable = true
        assertNull(keys.save(12345678, hash))
        assertFalse(keys.stored())
    }

    @Test fun keysAreCheckedBeforeAnythingStarts() {
        assertEquals(12345, TelegramKeys.validId(" 12345 "))
        assertNull(TelegramKeys.validId("abc"))
        assertNull(TelegramKeys.validId("-5"))
        assertEquals(hash, TelegramKeys.validHash(hash.uppercase()))
        assertNull(TelegramKeys.validHash("not-a-hash"))
        val s = session()
        assertFalse(s.connect("12345", "short"))
        assertEquals(TelegramProblem.BadKeys, s.problem.value)
        assertTrue(clients.isEmpty())
        assertFalse(keys.stored())
    }

    @Test fun signsInThroughPhoneCodeAndPassword() {
        val s = session()
        assertEquals(TelegramState.NeedsKeys, s.state.value)
        assertTrue(s.connect("12345678", hash))
        eventually("the phone step") { s.state.value == TelegramState.EnterPhone }
        val client = clients.single()
        val p = client.parameters!!
        assertEquals(12345678, p.apiId)
        assertTrue(p.databaseDirectory.startsWith(root.path) && p.filesDirectory.startsWith(root.path))
        assertEquals(TelegramKeys.DATABASE_KEY_BYTES, p.databaseKey.size)
        assertFalse("parameters print no secrets", hash in p.toString())

        // A number that can't be one is refused before Telegram is asked.
        s.submitPhone("call me")
        assertEquals(TelegramProblem.BadPhoneNumber, s.problem.value)
        assertFalse("setPhoneNumber" in client.calls)

        s.submitPhone("+99 555 0100 123")
        eventually("the code step") { s.state.value is TelegramState.EnterCode }
        eventually("idle") { !s.busy.value }
        assertEquals(5, (s.state.value as TelegramState.EnterCode).length)

        s.submitCode("13579")
        eventually("the wrong-code problem") { s.problem.value == TelegramProblem.WrongCode }
        eventually("idle") { !s.busy.value }
        assertTrue(s.state.value is TelegramState.EnterCode)

        s.submitCode("24 680")
        eventually("the password step") { s.state.value == TelegramState.EnterPassword("the usual") }
        eventually("idle") { !s.busy.value }
        assertNull(s.problem.value)

        s.submitPassword("wrong")
        eventually("the wrong-password problem") { s.problem.value == TelegramProblem.WrongPassword }
        eventually("idle") { !s.busy.value }

        s.submitPassword("correct horse")
        eventually("signed in") { s.state.value == TelegramState.Ready("Ada Example") }
        assertTrue("shown offline", client.offline)
        assertEquals(1, readyCount)
    }

    @Test fun tooManyTriesSaysHowLongToWait() {
        val s = session()
        s.connect("12345678", hash)
        eventually("the phone step") { s.state.value == TelegramState.EnterPhone }
        clients.single().floodSeconds = 120
        s.submitPhone("+99 555 0100 123")
        eventually("the flood problem") { s.problem.value == TelegramProblem.FloodWait(120) }
    }

    @Test fun keysTelegramRefusesAreForgottenAndAskedForAgain() {
        val s = session()
        s.connect("12345678", hash)
        eventually("the phone step") { s.state.value == TelegramState.EnterPhone }
        val client = clients.single()
        client.refuseKeys = true
        s.submitPhone("+99 555 0100 123")
        eventually("back at the keys") { s.state.value == TelegramState.NeedsKeys }
        eventually("idle") { !s.busy.value }
        assertEquals(TelegramProblem.BadKeys, s.problem.value)
        assertTrue("logOut" in client.calls)
        assertFalse("the refused keys are deleted", keys.stored())
        assertFalse("TDLib's data is deleted", root.exists())
        assertNull(s.client)
    }

    @Test fun errorsAreNamedPlainly() {
        assertEquals(TelegramProblem.FloodWait(75), TelegramAuth.problemOf(TgError(420, "FLOOD_WAIT_75")))
        assertEquals(TelegramProblem.FloodWait(30), TelegramAuth.problemOf(TgError(429, "Too Many Requests: retry after 30")))
        assertEquals(TelegramProblem.CodeExpired, TelegramAuth.problemOf(TgError(400, "PHONE_CODE_EXPIRED")))
        assertEquals(TelegramProblem.BadKeys, TelegramAuth.problemOf(TgError(400, "API_ID_INVALID")))
        assertEquals(TelegramProblem.Network, TelegramAuth.problemOf(java.io.IOException("offline")))
        assertTrue(TelegramAuth.problemOf(TgError(400, "SOMETHING_ELSE")) is TelegramProblem.Other)
        assertEquals("+995550100", TelegramAuth.normalizePhone(" +99 (555) 01-00 "))
        assertNull(TelegramAuth.normalizePhone("12"))
        assertEquals("24680", TelegramAuth.normalizeCode("2 4 6 8 0"))
    }

    @Test fun signingOutLogsOutAndDeletesEverything() {
        val s = session()
        s.connect("12345678", hash)
        eventually("the phone step") { s.state.value == TelegramState.EnterPhone }
        val client = clients.single()
        client.ready()
        eventually("signed in") { s.state.value is TelegramState.Ready }
        File(root, "db").mkdirs()
        File(root, "db/td.binlog").writeText("encrypted data")
        s.signOut()
        eventually("signed out") { s.state.value == TelegramState.NeedsKeys }
        assertTrue("logOut" in client.calls)
        assertFalse("TDLib's data is deleted", root.exists())
        assertFalse("the keys are deleted", keys.stored())
        assertEquals(1, signedOutCount)
        assertNull(s.client)
    }

    @Test fun aSessionEndedElsewhereSignsInAgainWithTheSameKeys() {
        val s = session()
        s.connect("12345678", hash)
        eventually("the phone step") { s.state.value == TelegramState.EnterPhone }
        clients.single().ready()
        eventually("signed in") { s.state.value is TelegramState.Ready }
        clients.single().endedElsewhere()
        eventually("a fresh sign-in") { clients.size == 2 && s.state.value == TelegramState.EnterPhone }
        assertTrue("the keys stay", keys.stored())
        assertEquals(1, signedOutCount)
    }

    @Test fun aClientThatClosesBeforeSignInStopsInsteadOfGoingRound() {
        val s = session()
        s.connect("12345678", hash)
        eventually("the phone step") { s.state.value == TelegramState.EnterPhone }
        clients.single().endedElsewhere()
        eventually("back at the keys") { s.state.value == TelegramState.NeedsKeys }
        Thread.sleep(100)
        assertEquals(1, clients.size)
        assertTrue(s.problem.value is TelegramProblem.Other)
        assertFalse(keys.stored())
    }

    @Test fun aStartWithKeysThatCantOpenDeletesTheOldDatabase() {
        keys.save(12345678, hash)
        File(root, "db").mkdirs()
        sealer.key = 7
        val s = session()
        s.start()
        assertTrue(clients.isEmpty())
        assertFalse(root.exists())
        assertEquals(TelegramState.NeedsKeys, s.state.value)
    }

    @Test fun withoutAClientTelegramIsUnavailable() {
        val s = session(available = false)
        assertEquals(TelegramState.Unavailable, s.state.value)
        assertFalse(s.connect("12345678", hash))
    }

    /** The client can't do anything but read: no call sends, edits, joins or marks anything. */
    @Test fun theClientInterfaceIsReadOnly() {
        val names = TelegramClient::class.java.methods.map { it.name }
        val writes = Regex("send|forward|join|leave|view|edit|post|react|pin|block|report|addChat|createChat|setChat|markAs|toggle", RegexOption.IGNORE_CASE)
        // Asking Telegram to send the login code again is part of signing in.
        assertEquals(emptyList<String>(), names.filter { writes.containsMatchIn(it) } - "resendCode")
    }
}
