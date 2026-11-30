package com.opentune.data.telegram

import kotlinx.coroutines.flow.Flow

/**
 * The few things NepTune asks of Telegram, and nothing else: sign in as the listener, list
 * their chats, read the music in the chats they pick, fetch parts of those files to play
 * them, and keep the files it fetched within a size. It never sends, edits, forwards or
 * reads aloud a message, never joins or leaves a chat, and never marks anything read: there
 * is no call here that could.
 *
 * The phone app implements it with TDLib (Telegram's own client library); everything above
 * it (sign-in steps, syncing, streaming, the cache) only knows this interface, so it is
 * tested against a fake. Every call throws [TgError] when Telegram answers with an error.
 */
interface TelegramClient {
    /** What changes on its own: sign-in steps, new and deleted messages, file progress, the connection. */
    val updates: Flow<TgUpdate>

    /** The sign-in step TDLib is at now (also how a fresh client gets going). */
    suspend fun authorizationState(): TgAuth

    suspend fun setParameters(parameters: TgParameters)
    suspend fun setPhoneNumber(phoneNumber: String)
    suspend fun resendCode()
    suspend fun checkCode(code: String)
    suspend fun checkPassword(password: String)
    /** Asks to sign in by scanning a QR code with a phone already signed in, instead of a code. */
    suspend fun requestQrCode()

    /** Signs this device out of the account; TDLib then closes and its local data can be deleted. */
    suspend fun logOut()
    /** Closes TDLib, keeping the sign-in for next time. */
    suspend fun close()

    suspend fun me(): TgUser
    /** Keeps the listener shown as offline: a music player has no business saying they're on Telegram. */
    suspend fun stayOffline()

    /** The listener's chats: Saved Messages, then private chats, groups and channels, as Telegram orders them. */
    suspend fun chats(limit: Int): List<TgChat>
    suspend fun chat(chatId: Long): TgChat?

    /** One page of [chatId]'s messages matching [filter], newest first, starting below [fromMessageId] (0: the newest). */
    suspend fun search(chatId: Long, fromMessageId: Long, limit: Int, filter: TgFilter): TgPage
    /** One message, or null when it's gone or out of reach. */
    suspend fun message(chatId: Long, messageId: Long): TgMessage?

    suspend fun file(fileId: Int): TgFile
    /**
     * Starts fetching [fileId] from [offset] ([limit] bytes, 0 for the rest of it). With
     * [synchronous] the answer comes once that part is in; otherwise at once.
     */
    suspend fun download(fileId: Int, offset: Long, limit: Long, priority: Int, synchronous: Boolean): TgFile
    /** How many bytes from [offset] on are already here, without a gap. */
    suspend fun downloadedPrefix(fileId: Int, offset: Long): Long
    /** [count] bytes of the file from [offset]; they must be here already. */
    suspend fun readPart(fileId: Int, offset: Long, count: Int): ByteArray
    suspend fun cancelDownload(fileId: Int)
    /** Deletes what's been fetched of a file from this phone (the message and file on Telegram stay). */
    suspend fun deleteFile(fileId: Int)

    /** Deletes fetched files as [request] says (TDLib's optimizeStorage); answers the size kept. */
    suspend fun optimizeStorage(request: TgStorageRequest): Long
    /** The size of every file TDLib keeps on this phone, quickly. */
    suspend fun storageSize(): Long
}

/** An error Telegram answered with: its code and its message (FLOOD_WAIT_X, PHONE_CODE_INVALID…). */
class TgError(val code: Int, override val message: String) : Exception(message)

/** What TDLib is started with. The hash and the key are never written anywhere readable; see [TelegramKeys]. */
class TgParameters(
    val apiId: Int,
    val apiHash: String,
    val databaseDirectory: String,
    val filesDirectory: String,
    /** TDLib encrypts its database with this. */
    val databaseKey: ByteArray,
    val systemLanguage: String,
    val deviceModel: String,
    val systemVersion: String,
    val appVersion: String,
) {
    override fun toString() = "TgParameters(apiId=…, directories set)"
}

/** The sign-in step TDLib is at. */
sealed interface TgAuth {
    data object WaitParameters : TgAuth
    data object WaitPhoneNumber : TgAuth
    /** A code was sent; [viaTelegram] when it went to the listener's other Telegram apps rather than by SMS or a call. */
    data class WaitCode(val viaTelegram: Boolean, val length: Int, val nextInSeconds: Int, val canResend: Boolean) : TgAuth
    data class WaitPassword(val hint: String) : TgAuth
    /** Scan [link] as a QR code in Telegram on a phone that's signed in (Settings › Devices › Link Desktop Device). */
    data class WaitQr(val link: String) : TgAuth
    /** The number has no Telegram account; NepTune doesn't make one. */
    data object WaitRegistration : TgAuth
    /** Telegram wants something only its own apps can do here (an email address, a purchase). */
    data object WaitOther : TgAuth
    data object Ready : TgAuth
    data object LoggingOut : TgAuth
    data object Closing : TgAuth
    data object Closed : TgAuth
}

data class TgUser(val id: Long, val name: String)

enum class TgChatKind { SAVED, PRIVATE, GROUP, CHANNEL }

data class TgChat(val id: Long, val title: String, val kind: TgChatKind)

enum class TgFilter { AUDIO, DOCUMENT }

data class TgPage(val messages: List<TgMessage>, val nextFromMessageId: Long)

/** A message as far as music goes: its place, when it came, and its audio or document if it has one. */
data class TgMessage(val chatId: Long, val id: Long, val date: Int, val media: TgMedia?)

/** An audio file, or any document, in a message, with what Telegram knows of it. */
data class TgMedia(
    /** Sent as music (Telegram's audio type) rather than as a plain file. */
    val isAudio: Boolean,
    val file: TgFile,
    val fileName: String,
    val mimeType: String,
    val title: String,
    val performer: String,
    val durationSeconds: Int,
    /** The album cover Telegram shows for it, or a document's preview picture. */
    val thumbnail: TgFile?,
)

/** A file and how much of it is on this phone. [uniqueId] is the same for every copy of the same file. */
data class TgFile(
    val id: Int,
    val size: Long,
    val expectedSize: Long,
    val uniqueId: String,
    val localPath: String = "",
    val downloadedPrefix: Long = 0,
    val downloadedSize: Long = 0,
    val complete: Boolean = false,
    val downloading: Boolean = false,
    val canBeDeleted: Boolean = true,
) {
    val length: Long get() = if (size > 0) size else expectedSize
}

enum class TgConnection { WAITING_FOR_NETWORK, CONNECTING, UPDATING, READY }

sealed interface TgUpdate {
    data class Auth(val state: TgAuth) : TgUpdate
    data class NewMessage(val message: TgMessage) : TgUpdate
    /** A message's content changed (an edit replaced its file, or took it away). */
    data class ContentChanged(val chatId: Long, val messageId: Long, val media: TgMedia?) : TgUpdate
    /** Messages gone: deleted, or out of reach (a chat left). Not sent for ones only dropped from the local cache. */
    data class Deleted(val chatId: Long, val messageIds: List<Long>) : TgUpdate
    data class FileChanged(val file: TgFile) : TgUpdate
    data class Connection(val state: TgConnection) : TgUpdate
}

enum class TgFileType { AUDIO, DOCUMENT, THUMBNAIL }

/**
 * What [TelegramClient.optimizeStorage] may delete: files of [fileTypes] beyond [sizeBytes]
 * in all, or unused for [ttlSeconds], or beyond [count] files, oldest first; none newer than
 * [immunitySeconds], none in [excludeChatIds].
 */
data class TgStorageRequest(
    val sizeBytes: Long,
    val ttlSeconds: Int,
    val count: Int,
    val immunitySeconds: Int,
    val fileTypes: List<TgFileType>,
    val excludeChatIds: List<Long>,
)
