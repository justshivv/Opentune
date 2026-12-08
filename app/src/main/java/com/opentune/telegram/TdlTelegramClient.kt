package com.opentune.telegram

import com.opentune.data.telegram.TelegramClient
import com.opentune.data.telegram.TgAuth
import com.opentune.data.telegram.TgChat
import com.opentune.data.telegram.TgChatKind
import com.opentune.data.telegram.TgFile
import com.opentune.data.telegram.TgFilter
import com.opentune.data.telegram.TgMessage
import com.opentune.data.telegram.TgPage
import com.opentune.data.telegram.TgParameters
import com.opentune.data.telegram.TgStorageRequest
import com.opentune.data.telegram.TgUpdate
import com.opentune.data.telegram.TgUser
import com.opentune.telegram.TdJson.array
import com.opentune.telegram.TdJson.int
import com.opentune.telegram.TdJson.long
import com.opentune.telegram.TdJson.obj
import com.opentune.telegram.TdJson.str
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** TDLib's JSON JNI calls (org.drinkless.tdlib.JsonClient), so tests can stand in for them. */
internal interface TdTransport {
    fun createClientId(): Int
    fun send(clientId: Int, request: String)
    /** The next answer or update for any client, or null after [timeout] seconds. */
    fun receive(timeout: Double): String?
    fun execute(request: String): String?
}

/** The real one: TDLib's own JsonClient.java (third_party/tdlib/java) over libtdjsonjava.so. */
internal object JniTransport : TdTransport {
    override fun createClientId() = org.drinkless.tdlib.JsonClient.createClientId()
    override fun send(clientId: Int, request: String) = org.drinkless.tdlib.JsonClient.send(clientId, request)
    override fun receive(timeout: Double): String? = org.drinkless.tdlib.JsonClient.receive(timeout)
    override fun execute(request: String): String? = org.drinkless.tdlib.JsonClient.execute(request)
}

/** Whether this install carries TDLib's library for the phone's processor, without loading it. */
internal object TdlibPresence {
    fun packaged(context: android.content.Context): Boolean =
        (context.classLoader as? dalvik.system.BaseDexClassLoader)?.findLibrary("tdjsonjava") != null
}

/**
 * The one reader of TDLib's answers. TDLib hands every client's answers and updates out through
 * one receive call that must not run on two threads at once, so one thread reads them all and
 * passes each to its request (matched by "@extra") or its client's updates.
 */
internal class TdEngine(private val transport: TdTransport) {
    private val json = Json { ignoreUnknownKeys = true }
    private val nextExtra = AtomicLong()
    private val waiting = ConcurrentHashMap<String, CompletableDeferred<JsonObject>>()
    private val clients = ConcurrentHashMap<Int, MutableSharedFlow<TgUpdate>>()
    @Volatile private var thread: Thread? = null

    init {
        // TDLib's log off before anything else: nothing typed at sign-in is ever written to it.
        TdJson.logOff.forEach { transport.execute(it.toString()) }
    }

    fun newClient(): Pair<Int, MutableSharedFlow<TgUpdate>> {
        val id = transport.createClientId()
        val updates = MutableSharedFlow<TgUpdate>(extraBufferCapacity = Int.MAX_VALUE)
        clients[id] = updates
        start()
        return id to updates
    }

    @Synchronized private fun start() {
        if (thread != null) return
        thread = Thread({ while (true) runCatching { receiveOne() } }, "TDLib-receive").apply { isDaemon = true; start() }
    }

    /** Reads and passes on one answer or update; false when none came in time. */
    fun receiveOne(timeout: Double = 1.0): Boolean {
        val text = transport.receive(timeout) ?: return false
        val o = json.parseToJsonElement(text).obj() ?: return true
        val extra = o.str("@extra")
        if (extra != null) {
            waiting.remove(extra)?.complete(o)
            return true
        }
        val client = o.int("@client_id")
        val update = TdJson.update(o) ?: return true
        clients[client]?.tryEmit(update)
        if (update is TgUpdate.Auth && update.state == TgAuth.Closed) clients.remove(client)
        return true
    }

    /** Sends [request] for [clientId] and waits for its answer; an error answer throws [TgError]. */
    suspend fun send(clientId: Int, request: JsonObject): JsonObject {
        val extra = nextExtra.incrementAndGet().toString()
        val answer = CompletableDeferred<JsonObject>()
        waiting[extra] = answer
        val tagged = JsonObject(request + ("@extra" to JsonPrimitive(extra)))
        try {
            transport.send(clientId, tagged.toString())
            val o = answer.await()
            TdJson.error(o)?.let { throw it }
            return o
        } finally {
            waiting.remove(extra)
        }
    }

    companion object {
        /** One engine for the app, made when Telegram is first used (that's when TDLib's library loads). */
        val shared by lazy { TdEngine(JniTransport) }
    }
}

/**
 * [TelegramClient] on TDLib, through TDLib's own JSON interface ([TdJson] maps the few calls and
 * types it uses). Each instance is one TDLib client; after it closes, a new one is made for the
 * next sign-in. Only the calls [TelegramClient] names are ever made.
 */
internal class TdlTelegramClient(private val engine: TdEngine = TdEngine.shared) : TelegramClient {
    private val id: Int
    private val _updates: MutableSharedFlow<TgUpdate>

    init {
        val (clientId, flow) = engine.newClient()
        id = clientId
        _updates = flow
    }

    override val updates: Flow<TgUpdate> get() = _updates

    private suspend fun call(request: JsonObject) = engine.send(id, request)

    override suspend fun authorizationState(): TgAuth = TdJson.auth(call(TdJson.request("getAuthorizationState")))
    override suspend fun setParameters(parameters: TgParameters) { call(TdJson.setParameters(parameters)) }
    override suspend fun setPhoneNumber(phoneNumber: String) { call(TdJson.setPhoneNumber(phoneNumber)) }
    override suspend fun resendCode() { call(TdJson.request("resendAuthenticationCode")) }
    override suspend fun checkCode(code: String) { call(TdJson.checkCode(code)) }
    override suspend fun checkPassword(password: String) { call(TdJson.checkPassword(password)) }
    override suspend fun requestQrCode() { call(TdJson.requestQrCode()) }
    override suspend fun logOut() { call(TdJson.request("logOut")) }
    override suspend fun close() { call(TdJson.request("close")) }

    override suspend fun me(): TgUser {
        val u = call(TdJson.request("getMe"))
        return TgUser(u.long("id"), listOfNotNull(u.str("first_name"), u.str("last_name")).filter { it.isNotBlank() }.joinToString(" "))
    }

    override suspend fun stayOffline() { call(TdJson.stayOffline()) }

    override suspend fun chats(limit: Int): List<TgChat> {
        val me = runCatching { call(TdJson.request("getMe")).long("id") }.getOrNull()
        val ids = LinkedHashSet<Long>()
        for (archive in listOf(false, true)) {
            // loadChats answers 404 once every chat of the list is loaded.
            while (ids.size < limit) {
                if (runCatching { call(TdJson.loadChats(archive, 100)) }.isFailure) break
                val before = ids.size
                ids += chatIds(archive, limit)
                if (ids.size == before) break
            }
            ids += chatIds(archive, limit)
        }
        // Saved Messages is the chat with yourself; it's listed even when it has no messages yet.
        if (me != null) runCatching { call(TdJson.createPrivateChat(me)).long("id") }.getOrNull()?.let { ids.add(it) }
        return ids.take(limit).mapNotNull { chat(it, me) }.sortedBy { it.kind.ordinal }
    }

    private suspend fun chatIds(archive: Boolean, limit: Int): List<Long> =
        call(TdJson.getChats(archive, limit)).array("chat_ids").mapNotNull { (it as? JsonPrimitive)?.content?.toLongOrNull() }

    override suspend fun chat(chatId: Long): TgChat? = chat(chatId, runCatching { call(TdJson.request("getMe")).long("id") }.getOrNull())

    private suspend fun chat(chatId: Long, me: Long?): TgChat? {
        val c = runCatching { call(TdJson.getChat(chatId)) }.getOrNull() ?: return null
        // Secret chats live on one device only, and are off for this client.
        val kind = TdJson.chatKind(c, me) ?: return null
        return TgChat(c.long("id"), if (kind == TgChatKind.SAVED) "Saved Messages" else c.str("title").orEmpty(), kind)
    }

    override suspend fun search(chatId: Long, fromMessageId: Long, limit: Int, filter: TgFilter): TgPage {
        val found = call(TdJson.search(chatId, fromMessageId, limit, filter))
        return TgPage(found.array("messages").mapNotNull { it.obj()?.let(TdJson::message) }, found.long("next_from_message_id"))
    }

    override suspend fun message(chatId: Long, messageId: Long): TgMessage? =
        runCatching { call(TdJson.getMessage(chatId, messageId)) }.getOrNull()?.let(TdJson::message)

    override suspend fun file(fileId: Int): TgFile = TdJson.file(call(TdJson.getFile(fileId)))

    override suspend fun download(fileId: Int, offset: Long, limit: Long, priority: Int, synchronous: Boolean): TgFile =
        TdJson.file(call(TdJson.download(fileId, offset, limit, priority, synchronous)))

    override suspend fun downloadedPrefix(fileId: Int, offset: Long): Long = call(TdJson.downloadedPrefix(fileId, offset)).long("size")

    override suspend fun readPart(fileId: Int, offset: Long, count: Int): ByteArray = TdJson.bytes(call(TdJson.readPart(fileId, offset, count)))

    override suspend fun cancelDownload(fileId: Int) { call(TdJson.cancelDownload(fileId)) }

    override suspend fun deleteFile(fileId: Int) { call(TdJson.deleteFile(fileId)) }

    override suspend fun optimizeStorage(request: TgStorageRequest): Long = call(TdJson.optimizeStorage(request)).long("size")

    override suspend fun storageSize(): Long = call(TdJson.request("getStorageStatisticsFast")).long("files_size")
}
