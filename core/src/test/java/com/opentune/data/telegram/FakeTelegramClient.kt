package com.opentune.data.telegram

import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow

/**
 * Telegram as the tests need it: a sign-in that goes phone → code → password, chats holding
 * made-up messages, files whose bytes arrive when asked for (at once, or later with [deferDownloads]),
 * and a record of every call. The numbers, names and codes are invented.
 */
class FakeTelegramClient : TelegramClient {
    val calls = CopyOnWriteArrayList<String>()
    private val _updates = MutableSharedFlow<TgUpdate>(extraBufferCapacity = 256)
    override val updates: SharedFlow<TgUpdate> = _updates

    // ---- Sign-in ----
    var auth: TgAuth = TgAuth.WaitParameters
        private set
    var code = "24680"
    var password: String? = "correct horse"
    var passwordHint = "the usual"
    var floodSeconds: Int? = null
    /** Telegram refuses the API ID and hash, as it does only once sign-in starts. */
    @Volatile var refuseKeys = false
    var parameters: TgParameters? = null
    var user = TgUser(424242, "Ada Example")
    var offline = false

    private fun move(to: TgAuth) { auth = to; _updates.tryEmit(TgUpdate.Auth(to)) }

    fun emit(update: TgUpdate) { _updates.tryEmit(update) }

    override suspend fun authorizationState(): TgAuth { calls += "authorizationState"; return auth }
    override suspend fun setParameters(parameters: TgParameters) { calls += "setParameters"; this.parameters = parameters; move(TgAuth.WaitPhoneNumber) }
    override suspend fun setPhoneNumber(phoneNumber: String) {
        calls += "setPhoneNumber"
        floodSeconds?.let { throw TgError(429, "Too Many Requests: retry after $it") }
        if (refuseKeys) throw TgError(400, "API_ID_INVALID")
        if (!phoneNumber.startsWith("+99")) throw TgError(400, "PHONE_NUMBER_INVALID")
        move(TgAuth.WaitCode(viaTelegram = true, length = 5, nextInSeconds = 60, canResend = true))
    }
    override suspend fun resendCode() { calls += "resendCode" }
    override suspend fun checkCode(code: String) {
        calls += "checkCode"
        floodSeconds?.let { throw TgError(420, "FLOOD_WAIT_$it") }
        if (code != this.code) throw TgError(400, "PHONE_CODE_INVALID")
        move(if (password != null) TgAuth.WaitPassword(passwordHint) else TgAuth.Ready)
    }
    override suspend fun checkPassword(password: String) {
        calls += "checkPassword"
        if (password != this.password) throw TgError(400, "PASSWORD_HASH_INVALID")
        move(TgAuth.Ready)
    }
    override suspend fun requestQrCode() { calls += "requestQrCode"; move(TgAuth.WaitQr("tg://login?token=made-up-token")) }
    override suspend fun logOut() { calls += "logOut"; move(TgAuth.LoggingOut); move(TgAuth.Closed) }
    override suspend fun close() { calls += "close"; move(TgAuth.Closing); move(TgAuth.Closed) }
    /** The account signed this device out from elsewhere. */
    fun endedElsewhere() { move(TgAuth.LoggingOut); move(TgAuth.Closed) }
    fun ready() = move(TgAuth.Ready)

    override suspend fun me(): TgUser { calls += "me"; return user }
    override suspend fun stayOffline() { calls += "stayOffline"; offline = true }

    // ---- Chats and messages ----
    val chatList = mutableListOf<TgChat>()
    /** Each chat's messages, any order. */
    val messages = HashMap<Long, MutableList<TgMessage>>()
    /** A search fails after this many more pages (a connection lost mid-read). */
    var failAfterPages: Int? = null
    val searches = CopyOnWriteArrayList<Triple<Long, Long, TgFilter>>()
    /** Something happening while a page is on its way. */
    var onSearch: () -> Unit = {}

    fun post(message: TgMessage) { messages.getOrPut(message.chatId) { mutableListOf() } += message }
    fun delete(chatId: Long, id: Long) { messages[chatId]?.removeAll { it.id == id } }

    override suspend fun chats(limit: Int): List<TgChat> { calls += "chats"; return chatList.take(limit) }
    override suspend fun chat(chatId: Long): TgChat? { calls += "chat"; return chatList.firstOrNull { it.id == chatId } }

    override suspend fun search(chatId: Long, fromMessageId: Long, limit: Int, filter: TgFilter): TgPage {
        calls += "search"
        failAfterPages?.let { if (it <= 0) throw TgError(500, "Connection closed") else failAfterPages = it - 1 }
        searches += Triple(chatId, fromMessageId, filter)
        onSearch()
        val all = messages[chatId].orEmpty()
            .filter { m -> m.media != null && (m.media!!.isAudio == (filter == TgFilter.AUDIO)) }
            .sortedByDescending { it.id }
            .filter { fromMessageId == 0L || it.id < fromMessageId }
        val page = all.take(limit)
        return TgPage(page, if (all.size > limit) page.last().id else 0L)
    }

    override suspend fun message(chatId: Long, messageId: Long): TgMessage? {
        calls += "message"
        return messages[chatId]?.firstOrNull { it.id == messageId }?.let { m ->
            m.media?.takeIf { contents.containsKey(it.file.id) }?.let { media -> m.copy(media = media.copy(file = state(media.file.id))) } ?: m
        }
    }

    // ---- Files ----
    private val contents = HashMap<Int, ByteArray>()
    private val uniques = HashMap<Int, String>()
    private val have = HashMap<Int, BooleanArray>()
    /** Downloads asked for: file, offset, limit. */
    val downloads = CopyOnWriteArrayList<Triple<Int, Long, Long>>()
    /** Downloads wait for [deliver] instead of arriving at once. */
    @Volatile var deferDownloads = false
    private val pending = CopyOnWriteArrayList<Triple<Int, Long, Long>>()
    val deleted = CopyOnWriteArrayList<Int>()
    val cancelled = CopyOnWriteArrayList<Int>()
    val storageRequests = CopyOnWriteArrayList<TgStorageRequest>()

    fun addFile(id: Int, uniqueId: String, bytes: ByteArray): TgFile {
        contents[id] = bytes; uniques[id] = uniqueId; have[id] = BooleanArray(bytes.size)
        return state(id)
    }

    /** A file as TDLib would describe it now. */
    fun state(id: Int): TgFile {
        val bytes = contents[id] ?: return TgFile(id, 0, 0, uniques[id].orEmpty())
        val got = have.getValue(id)
        val downloaded = got.count { it }.toLong()
        return TgFile(id, bytes.size.toLong(), bytes.size.toLong(), uniques.getValue(id),
            downloadedPrefix = prefix(id, 0), downloadedSize = downloaded, complete = downloaded == bytes.size.toLong(),
            downloading = pending.any { it.first == id })
    }

    fun downloadedBytes(id: Int) = have[id]?.count { it } ?: 0

    private fun prefix(id: Int, offset: Long): Long {
        val got = have[id] ?: return 0
        var i = offset.toInt()
        while (i < got.size && got[i]) i++
        return (i - offset).coerceAtLeast(0)
    }

    private fun mark(id: Int, offset: Long, limit: Long) {
        val got = have[id] ?: return
        val end = if (limit <= 0) got.size else minOf(got.size.toLong(), offset + limit).toInt()
        for (i in offset.toInt() until end) got[i] = true
        _updates.tryEmit(TgUpdate.FileChanged(state(id)))
    }

    /** Lets the downloads waiting under [deferDownloads] arrive. */
    fun deliver() {
        val now = pending.toList()
        pending.clear()
        now.forEach { (id, offset, limit) -> mark(id, offset, limit) }
    }

    override suspend fun file(fileId: Int): TgFile { calls += "file"; return state(fileId) }

    override suspend fun download(fileId: Int, offset: Long, limit: Long, priority: Int, synchronous: Boolean): TgFile {
        calls += "download"
        downloads += Triple(fileId, offset, limit)
        if (deferDownloads && !synchronous) pending += Triple(fileId, offset, limit) else mark(fileId, offset, limit)
        return state(fileId)
    }

    override suspend fun downloadedPrefix(fileId: Int, offset: Long): Long { calls += "downloadedPrefix"; return prefix(fileId, offset) }

    override suspend fun readPart(fileId: Int, offset: Long, count: Int): ByteArray {
        calls += "readPart"
        if (prefix(fileId, offset) < count) throw TgError(400, "Not enough data available")
        return contents.getValue(fileId).copyOfRange(offset.toInt(), offset.toInt() + count)
    }

    override suspend fun cancelDownload(fileId: Int) { calls += "cancelDownload"; cancelled += fileId; pending.removeAll { it.first == fileId } }
    override suspend fun deleteFile(fileId: Int) { calls += "deleteFile"; deleted += fileId; have[fileId]?.fill(false) }

    override suspend fun optimizeStorage(request: TgStorageRequest): Long {
        calls += "optimizeStorage"
        storageRequests += request
        return storageSize()
    }

    var reportedSize: Long? = null
    override suspend fun storageSize(): Long = reportedSize ?: have.values.sumOf { a -> a.count { it }.toLong() }
}

/** A made-up music message. */
fun audioMessage(
    chatId: Long, id: Long, file: TgFile, title: String = "", performer: String = "", fileName: String = "song$id.mp3",
    mime: String = "audio/mpeg", seconds: Int = 200, date: Int = 1_700_000_000 + id.toInt(), isAudio: Boolean = true,
) = TgMessage(chatId, id, date, TgMedia(isAudio, file, fileName, mime, title, performer, seconds, null))

/** A made-up file for a message whose bytes the tests never read. */
fun fileOf(id: Int, uniqueId: String, size: Long = 4_000_000) = TgFile(id, size, size, uniqueId)
