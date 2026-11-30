package com.opentune.telegram

import com.opentune.data.telegram.TelegramClient
import com.opentune.data.telegram.TgAuth
import com.opentune.data.telegram.TgChat
import com.opentune.data.telegram.TgChatKind
import com.opentune.data.telegram.TgConnection
import com.opentune.data.telegram.TgError
import com.opentune.data.telegram.TgFile
import com.opentune.data.telegram.TgFileType
import com.opentune.data.telegram.TgFilter
import com.opentune.data.telegram.TgMedia
import com.opentune.data.telegram.TgMessage
import com.opentune.data.telegram.TgPage
import com.opentune.data.telegram.TgParameters
import com.opentune.data.telegram.TgStorageRequest
import com.opentune.data.telegram.TgUpdate
import com.opentune.data.telegram.TgUser
import dev.g000sha256.tdl.TdlClient
import dev.g000sha256.tdl.TdlResult
import dev.g000sha256.tdl.dto.AuthenticationCodeTypeCall
import dev.g000sha256.tdl.dto.AuthenticationCodeTypeFragment
import dev.g000sha256.tdl.dto.AuthenticationCodeTypeSms
import dev.g000sha256.tdl.dto.AuthenticationCodeTypeTelegramMessage
import dev.g000sha256.tdl.dto.AuthorizationState
import dev.g000sha256.tdl.dto.AuthorizationStateClosed
import dev.g000sha256.tdl.dto.AuthorizationStateClosing
import dev.g000sha256.tdl.dto.AuthorizationStateLoggingOut
import dev.g000sha256.tdl.dto.AuthorizationStateReady
import dev.g000sha256.tdl.dto.AuthorizationStateWaitCode
import dev.g000sha256.tdl.dto.AuthorizationStateWaitOtherDeviceConfirmation
import dev.g000sha256.tdl.dto.AuthorizationStateWaitPassword
import dev.g000sha256.tdl.dto.AuthorizationStateWaitPhoneNumber
import dev.g000sha256.tdl.dto.AuthorizationStateWaitRegistration
import dev.g000sha256.tdl.dto.AuthorizationStateWaitTdlibParameters
import dev.g000sha256.tdl.dto.ChatListArchive
import dev.g000sha256.tdl.dto.ChatListMain
import dev.g000sha256.tdl.dto.ChatTypeBasicGroup
import dev.g000sha256.tdl.dto.ChatTypePrivate
import dev.g000sha256.tdl.dto.ChatTypeSupergroup
import dev.g000sha256.tdl.dto.ConnectionStateConnecting
import dev.g000sha256.tdl.dto.ConnectionStateConnectingToProxy
import dev.g000sha256.tdl.dto.ConnectionStateReady
import dev.g000sha256.tdl.dto.ConnectionStateUpdating
import dev.g000sha256.tdl.dto.ConnectionStateWaitingForNetwork
import dev.g000sha256.tdl.dto.File
import dev.g000sha256.tdl.dto.FileTypeAudio
import dev.g000sha256.tdl.dto.FileTypeDocument
import dev.g000sha256.tdl.dto.FileTypeThumbnail
import dev.g000sha256.tdl.dto.Message
import dev.g000sha256.tdl.dto.MessageAudio
import dev.g000sha256.tdl.dto.MessageContent
import dev.g000sha256.tdl.dto.MessageDocument
import dev.g000sha256.tdl.dto.OptionValueBoolean
import dev.g000sha256.tdl.dto.SearchMessagesFilterAudio
import dev.g000sha256.tdl.dto.SearchMessagesFilterDocument
import dev.g000sha256.tdl.dto.UpdateAuthorizationState
import dev.g000sha256.tdl.dto.UpdateConnectionState
import dev.g000sha256.tdl.dto.UpdateDeleteMessages
import dev.g000sha256.tdl.dto.UpdateFile
import dev.g000sha256.tdl.dto.UpdateMessageContent
import dev.g000sha256.tdl.dto.UpdateNewMessage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.mapNotNull

/**
 * [TelegramClient] on TDLib, through the tdl-coroutines bindings (see third_party/tdlib). Each
 * instance is one TDLib client; after it closes, a new one is made for the next sign-in.
 *
 * Only the calls [TelegramClient] names are ever made. TDLib's own log is turned off by the
 * bindings (verbosity 0, an empty log stream), so nothing typed at sign-in reaches a log.
 */
class TdlTelegramClient : TelegramClient {
    private val tdl = TdlClient.create()

    override val updates: Flow<TgUpdate> = tdl.allUpdates.mapNotNull { u ->
        when (u) {
            is UpdateAuthorizationState -> TgUpdate.Auth(auth(u.authorizationState))
            is UpdateNewMessage -> TgUpdate.NewMessage(message(u.message))
            is UpdateMessageContent -> TgUpdate.ContentChanged(u.chatId, u.messageId, media(u.newContent))
            // Dropped from TDLib's cache only, they're still in the chat.
            is UpdateDeleteMessages -> if (u.fromCache) null else TgUpdate.Deleted(u.chatId, u.messageIds.toList())
            is UpdateFile -> TgUpdate.FileChanged(file(u.file))
            is UpdateConnectionState -> TgUpdate.Connection(
                when (u.state) {
                    is ConnectionStateWaitingForNetwork -> TgConnection.WAITING_FOR_NETWORK
                    is ConnectionStateConnecting, is ConnectionStateConnectingToProxy -> TgConnection.CONNECTING
                    is ConnectionStateUpdating -> TgConnection.UPDATING
                    is ConnectionStateReady -> TgConnection.READY
                },
            )
            else -> null
        }
    }

    private fun <T> TdlResult<T>.get(): T = when (this) {
        is TdlResult.Success -> result
        is TdlResult.Failure -> throw TgError(code, message)
    }

    override suspend fun authorizationState(): TgAuth = auth(tdl.getAuthorizationState().get())

    private fun auth(state: AuthorizationState): TgAuth = when (state) {
        is AuthorizationStateWaitTdlibParameters -> TgAuth.WaitParameters
        is AuthorizationStateWaitPhoneNumber -> TgAuth.WaitPhoneNumber
        is AuthorizationStateWaitCode -> {
            val type = state.codeInfo.type
            val length = when (type) {
                is AuthenticationCodeTypeTelegramMessage -> type.length
                is AuthenticationCodeTypeSms -> type.length
                is AuthenticationCodeTypeCall -> type.length
                is AuthenticationCodeTypeFragment -> type.length
                else -> 0
            }
            TgAuth.WaitCode(type is AuthenticationCodeTypeTelegramMessage, length, state.codeInfo.timeout, state.codeInfo.nextType != null)
        }
        is AuthorizationStateWaitPassword -> TgAuth.WaitPassword(state.passwordHint)
        is AuthorizationStateWaitOtherDeviceConfirmation -> TgAuth.WaitQr(state.link)
        is AuthorizationStateWaitRegistration -> TgAuth.WaitRegistration
        is AuthorizationStateReady -> TgAuth.Ready
        is AuthorizationStateLoggingOut -> TgAuth.LoggingOut
        is AuthorizationStateClosing -> TgAuth.Closing
        is AuthorizationStateClosed -> TgAuth.Closed
        // An email address or code, or a purchase: steps only Telegram's own apps take.
        else -> TgAuth.WaitOther
    }

    override suspend fun setParameters(parameters: TgParameters) {
        tdl.setTdlibParameters(
            useTestDc = false,
            databaseDirectory = parameters.databaseDirectory,
            filesDirectory = parameters.filesDirectory,
            databaseEncryptionKey = parameters.databaseKey,
            useFileDatabase = true,
            useChatInfoDatabase = true,
            useMessageDatabase = true,
            useSecretChats = false,
            apiId = parameters.apiId,
            apiHash = parameters.apiHash,
            systemLanguageCode = parameters.systemLanguage,
            deviceModel = parameters.deviceModel,
            systemVersion = parameters.systemVersion,
            applicationVersion = parameters.appVersion,
        ).get()
    }

    override suspend fun setPhoneNumber(phoneNumber: String) { tdl.setAuthenticationPhoneNumber(phoneNumber).get() }
    override suspend fun resendCode() { tdl.resendAuthenticationCode().get() }
    override suspend fun checkCode(code: String) { tdl.checkAuthenticationCode(code).get() }
    override suspend fun checkPassword(password: String) { tdl.checkAuthenticationPassword(password).get() }
    override suspend fun requestQrCode() { tdl.requestQrCodeAuthentication(LongArray(0)).get() }
    override suspend fun logOut() { tdl.logOut().get() }
    override suspend fun close() { tdl.close().get() }

    override suspend fun me(): TgUser {
        val u = tdl.getMe().get()
        return TgUser(u.id, listOf(u.firstName, u.lastName).filter { it.isNotBlank() }.joinToString(" "))
    }

    override suspend fun stayOffline() { tdl.setOption("online", OptionValueBoolean(false)).get() }

    override suspend fun chats(limit: Int): List<TgChat> {
        val me = runCatching { tdl.getMe().get().id }.getOrNull()
        val ids = LinkedHashSet<Long>()
        for (list in listOf(ChatListMain(), ChatListArchive())) {
            // loadChats answers 404 once every chat of the list is loaded.
            while (ids.size < limit) {
                if (tdl.loadChats(list, 100) is TdlResult.Failure) break
                val before = ids.size
                ids += tdl.getChats(list, limit).get().chatIds.toList()
                if (ids.size == before) break
            }
            ids += tdl.getChats(list, limit).get().chatIds.toList()
        }
        // Saved Messages is the chat with yourself; it's listed first even when it has no messages yet.
        if (me != null) runCatching { tdl.createPrivateChat(me, false).get() }.getOrNull()?.let { ids.add(it.id) }
        val chats = ids.take(limit).mapNotNull { id -> chat(id, me) }
        return chats.sortedBy { it.kind.ordinal }
    }

    override suspend fun chat(chatId: Long): TgChat? = chat(chatId, runCatching { tdl.getMe().get().id }.getOrNull())

    private suspend fun chat(chatId: Long, me: Long?): TgChat? {
        val c = (tdl.getChat(chatId) as? TdlResult.Success)?.result ?: return null
        val kind = when (val t = c.type) {
            is ChatTypePrivate -> if (t.userId == me) TgChatKind.SAVED else TgChatKind.PRIVATE
            is ChatTypeBasicGroup -> TgChatKind.GROUP
            is ChatTypeSupergroup -> if (t.isChannel) TgChatKind.CHANNEL else TgChatKind.GROUP
            // Secret chats live on one device only; secret chats are off for this client.
            else -> return null
        }
        return TgChat(c.id, if (kind == TgChatKind.SAVED) "Saved Messages" else c.title, kind)
    }

    override suspend fun search(chatId: Long, fromMessageId: Long, limit: Int, filter: TgFilter): TgPage {
        val found = tdl.searchChatMessages(
            chatId = chatId,
            query = "",
            fromMessageId = fromMessageId,
            offset = 0,
            limit = limit,
            filter = if (filter == TgFilter.AUDIO) SearchMessagesFilterAudio() else SearchMessagesFilterDocument(),
        ).get()
        return TgPage(found.messages.map(::message), found.nextFromMessageId)
    }

    override suspend fun message(chatId: Long, messageId: Long): TgMessage? =
        (tdl.getMessage(chatId, messageId) as? TdlResult.Success)?.result?.let(::message)

    private fun message(m: Message) = TgMessage(m.chatId, m.id, m.date, media(m.content))

    private fun media(content: MessageContent): TgMedia? = when (content) {
        is MessageAudio -> content.audio.let { a ->
            TgMedia(true, file(a.audio), a.fileName, a.mimeType, a.title, a.performer, a.duration, a.albumCoverThumbnail?.file?.let(::file))
        }
        is MessageDocument -> content.document.let { d ->
            TgMedia(false, file(d.document), d.fileName, d.mimeType, "", "", 0, d.thumbnail?.file?.let(::file))
        }
        else -> null
    }

    private fun file(f: File) = TgFile(
        id = f.id, size = f.size, expectedSize = f.expectedSize, uniqueId = f.remote.uniqueId,
        localPath = f.local.path, downloadedPrefix = f.local.downloadedPrefixSize, downloadedSize = f.local.downloadedSize,
        complete = f.local.isDownloadingCompleted, downloading = f.local.isDownloadingActive, canBeDeleted = f.local.canBeDeleted,
    )

    override suspend fun file(fileId: Int): TgFile = file(tdl.getFile(fileId).get())

    override suspend fun download(fileId: Int, offset: Long, limit: Long, priority: Int, synchronous: Boolean): TgFile =
        file(tdl.downloadFile(fileId, priority.coerceIn(1, 32), offset, limit, synchronous).get())

    override suspend fun downloadedPrefix(fileId: Int, offset: Long): Long = tdl.getFileDownloadedPrefixSize(fileId, offset).get().size

    override suspend fun readPart(fileId: Int, offset: Long, count: Int): ByteArray = tdl.readFilePart(fileId, offset, count.toLong()).get().data

    override suspend fun cancelDownload(fileId: Int) { tdl.cancelDownloadFile(fileId, false).get() }

    override suspend fun deleteFile(fileId: Int) { tdl.deleteFile(fileId).get() }

    override suspend fun optimizeStorage(request: TgStorageRequest): Long = tdl.optimizeStorage(
        size = request.sizeBytes,
        ttl = request.ttlSeconds,
        count = request.count,
        immunityDelay = request.immunitySeconds,
        fileTypes = request.fileTypes.map {
            when (it) {
                TgFileType.AUDIO -> FileTypeAudio()
                TgFileType.DOCUMENT -> FileTypeDocument()
                TgFileType.THUMBNAIL -> FileTypeThumbnail()
            }
        }.toTypedArray(),
        chatIds = LongArray(0),
        excludeChatIds = request.excludeChatIds.toLongArray(),
        returnDeletedFileStatistics = false,
        chatLimit = 0,
    ).get().size

    override suspend fun storageSize(): Long = tdl.getStorageStatisticsFast().get().filesSize
}
