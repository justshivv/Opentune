package com.opentune.telegram

import com.opentune.data.telegram.TgAuth
import com.opentune.data.telegram.TgChatKind
import com.opentune.data.telegram.TgConnection
import com.opentune.data.telegram.TgError
import com.opentune.data.telegram.TgFile
import com.opentune.data.telegram.TgFileType
import com.opentune.data.telegram.TgFilter
import com.opentune.data.telegram.TgMedia
import com.opentune.data.telegram.TgMessage
import com.opentune.data.telegram.TgParameters
import com.opentune.data.telegram.TgStorageRequest
import com.opentune.data.telegram.TgUpdate
import java.util.Base64
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * TDLib's JSON interface, as far as the read-only Telegram client goes: the requests it sends,
 * built as TDLib names them in td_api.tl (at the pinned commit, see third_party/tdlib), and the
 * objects and updates it reads back, turned into the core's Telegram types. Nothing here is
 * generated: only the ~25 calls and ~40 types the client uses are mapped, by hand.
 *
 * TDLib writes 64-bit integers as strings and 53-bit ones as numbers, and bytes as base64;
 * numbers are read here from either form.
 */
internal object TdJson {
    // ---- Requests ----

    fun request(type: String, fill: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit = {}): JsonObject =
        buildJsonObject { put("@type", type); fill() }

    private fun typed(type: String) = buildJsonObject { put("@type", type) }

    fun setParameters(p: TgParameters) = request("setTdlibParameters") {
        put("use_test_dc", false)
        put("database_directory", p.databaseDirectory)
        put("files_directory", p.filesDirectory)
        put("database_encryption_key", Base64.getEncoder().encodeToString(p.databaseKey))
        put("use_file_database", true)
        put("use_chat_info_database", true)
        put("use_message_database", true)
        put("use_secret_chats", false)
        put("api_id", p.apiId)
        put("api_hash", p.apiHash)
        put("system_language_code", p.systemLanguage)
        put("device_model", p.deviceModel)
        put("system_version", p.systemVersion)
        put("application_version", p.appVersion)
    }

    fun setPhoneNumber(phone: String) = request("setAuthenticationPhoneNumber") { put("phone_number", phone) }
    fun checkCode(code: String) = request("checkAuthenticationCode") { put("code", code) }
    fun checkPassword(password: String) = request("checkAuthenticationPassword") { put("password", password) }
    fun requestQrCode() = request("requestQrCodeAuthentication") { putJsonArray("other_user_ids") {} }
    fun stayOffline() = request("setOption") {
        put("name", "online")
        putJsonObject("value") { put("@type", "optionValueBoolean"); put("value", false) }
    }

    /** TDLib's own log off: nothing it logs (numbers, codes) is written anywhere. */
    val logOff: List<JsonObject> = listOf(
        request("setLogVerbosityLevel") { put("new_verbosity_level", 0) },
        request("setLogStream") { putJsonObject("log_stream") { put("@type", "logStreamEmpty") } },
    )

    fun chatList(archive: Boolean) = typed(if (archive) "chatListArchive" else "chatListMain")
    fun loadChats(archive: Boolean, limit: Int) = request("loadChats") { put("chat_list", chatList(archive)); put("limit", limit) }
    fun getChats(archive: Boolean, limit: Int) = request("getChats") { put("chat_list", chatList(archive)); put("limit", limit) }
    fun getChat(chatId: Long) = request("getChat") { put("chat_id", chatId) }
    fun createPrivateChat(userId: Long) = request("createPrivateChat") { put("user_id", userId); put("force", false) }

    fun search(chatId: Long, fromMessageId: Long, limit: Int, filter: TgFilter) = request("searchChatMessages") {
        put("chat_id", chatId)
        put("query", "")
        put("from_message_id", fromMessageId)
        put("offset", 0)
        put("limit", limit)
        put("filter", typed(if (filter == TgFilter.AUDIO) "searchMessagesFilterAudio" else "searchMessagesFilterDocument"))
    }

    fun getMessage(chatId: Long, messageId: Long) = request("getMessage") { put("chat_id", chatId); put("message_id", messageId) }
    fun getFile(fileId: Int) = request("getFile") { put("file_id", fileId) }
    fun download(fileId: Int, offset: Long, limit: Long, priority: Int, synchronous: Boolean) = request("downloadFile") {
        put("file_id", fileId)
        put("priority", priority.coerceIn(1, 32))
        put("offset", offset)
        put("limit", limit)
        put("synchronous", synchronous)
    }
    fun downloadedPrefix(fileId: Int, offset: Long) = request("getFileDownloadedPrefixSize") { put("file_id", fileId); put("offset", offset) }
    fun readPart(fileId: Int, offset: Long, count: Int) = request("readFilePart") { put("file_id", fileId); put("offset", offset); put("count", count) }
    fun cancelDownload(fileId: Int) = request("cancelDownloadFile") { put("file_id", fileId); put("only_if_pending", false) }
    fun deleteFile(fileId: Int) = request("deleteFile") { put("file_id", fileId) }

    fun optimizeStorage(r: TgStorageRequest) = request("optimizeStorage") {
        put("size", r.sizeBytes)
        put("ttl", r.ttlSeconds)
        put("count", r.count)
        put("immunity_delay", r.immunitySeconds)
        putJsonArray("file_types") {
            r.fileTypes.forEach {
                add(typed(when (it) {
                    TgFileType.AUDIO -> "fileTypeAudio"
                    TgFileType.DOCUMENT -> "fileTypeDocument"
                    TgFileType.THUMBNAIL -> "fileTypeThumbnail"
                }))
            }
        }
        putJsonArray("chat_ids") {}
        put("exclude_chat_ids", buildJsonArray { r.excludeChatIds.forEach { add(JsonPrimitive(it)) } })
        put("return_deleted_file_statistics", false)
        put("chat_limit", 0)
    }

    // ---- Reading ----

    fun JsonElement?.obj(): JsonObject? = this as? JsonObject
    fun JsonObject.type(): String? = str("@type")
    fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content
    fun JsonObject.long(key: String): Long = str(key)?.toLongOrNull() ?: str(key)?.toDoubleOrNull()?.toLong() ?: 0L
    fun JsonObject.int(key: String): Int = long(key).toInt()
    fun JsonObject.bool(key: String): Boolean = str(key) == "true"
    fun JsonObject.array(key: String): List<JsonElement> = (this[key] as? JsonArray).orEmpty()

    /** An error answer as a [TgError]; null for any other object. */
    fun error(o: JsonObject): TgError? = if (o.type() == "error") TgError(o.int("code"), o.str("message").orEmpty()) else null

    fun bytes(o: JsonObject): ByteArray = Base64.getDecoder().decode(o.str("data").orEmpty())

    fun auth(o: JsonObject): TgAuth = when (o.type()) {
        "authorizationStateWaitTdlibParameters" -> TgAuth.WaitParameters
        "authorizationStateWaitPhoneNumber" -> TgAuth.WaitPhoneNumber
        "authorizationStateWaitCode" -> {
            val info = o["code_info"].obj()
            val type = info?.get("type").obj()
            TgAuth.WaitCode(
                viaTelegram = type?.type() == "authenticationCodeTypeTelegramMessage",
                length = type?.int("length") ?: 0,
                nextInSeconds = info?.int("timeout") ?: 0,
                canResend = info?.get("next_type").obj() != null,
            )
        }
        "authorizationStateWaitPassword" -> TgAuth.WaitPassword(o.str("password_hint").orEmpty())
        "authorizationStateWaitOtherDeviceConfirmation" -> TgAuth.WaitQr(o.str("link").orEmpty())
        "authorizationStateWaitRegistration" -> TgAuth.WaitRegistration
        "authorizationStateReady" -> TgAuth.Ready
        "authorizationStateLoggingOut" -> TgAuth.LoggingOut
        "authorizationStateClosing" -> TgAuth.Closing
        "authorizationStateClosed" -> TgAuth.Closed
        // An email address or code, or a purchase: steps only Telegram's own apps take.
        else -> TgAuth.WaitOther
    }

    fun file(o: JsonObject): TgFile {
        val local = o["local"].obj()
        val remote = o["remote"].obj()
        return TgFile(
            id = o.int("id"),
            size = o.long("size"),
            expectedSize = o.long("expected_size"),
            uniqueId = remote?.str("unique_id").orEmpty(),
            localPath = local?.str("path").orEmpty(),
            downloadedPrefix = local?.long("downloaded_prefix_size") ?: 0,
            downloadedSize = local?.long("downloaded_size") ?: 0,
            complete = local?.bool("is_downloading_completed") == true,
            downloading = local?.bool("is_downloading_active") == true,
            canBeDeleted = local?.bool("can_be_deleted") != false,
        )
    }

    /** An audio message's or a document's file and what Telegram says about it; null for any other content. */
    fun media(content: JsonObject?): TgMedia? = when (content?.type()) {
        "messageAudio" -> content["audio"].obj()?.let { a ->
            val file = a["audio"].obj() ?: return null
            TgMedia(
                isAudio = true, file = file(file),
                fileName = a.str("file_name").orEmpty(), mimeType = a.str("mime_type").orEmpty(),
                title = a.str("title").orEmpty(), performer = a.str("performer").orEmpty(),
                durationSeconds = a.int("duration"),
                thumbnail = a["album_cover_thumbnail"].obj()?.get("file").obj()?.let(::file),
            )
        }
        "messageDocument" -> content["document"].obj()?.let { d ->
            val file = d["document"].obj() ?: return null
            TgMedia(
                isAudio = false, file = file(file),
                fileName = d.str("file_name").orEmpty(), mimeType = d.str("mime_type").orEmpty(),
                title = "", performer = "", durationSeconds = 0,
                thumbnail = d["thumbnail"].obj()?.get("file").obj()?.let(::file),
            )
        }
        else -> null
    }

    fun message(o: JsonObject) = TgMessage(o.long("chat_id"), o.long("id"), o.int("date"), media(o["content"].obj()))

    /** What kind of chat [o] is to the listener ([me]); null for one that's left out (secret chats). */
    fun chatKind(o: JsonObject, me: Long?): TgChatKind? {
        val t = o["type"].obj() ?: return null
        return when (t.type()) {
            "chatTypePrivate" -> if (me != null && t.long("user_id") == me) TgChatKind.SAVED else TgChatKind.PRIVATE
            "chatTypeBasicGroup" -> TgChatKind.GROUP
            "chatTypeSupergroup" -> if (t.bool("is_channel")) TgChatKind.CHANNEL else TgChatKind.GROUP
            else -> null
        }
    }

    /** The updates the client follows; null for the many it doesn't. */
    fun update(o: JsonObject): TgUpdate? = when (o.type()) {
        "updateAuthorizationState" -> o["authorization_state"].obj()?.let { TgUpdate.Auth(auth(it)) }
        "updateNewMessage" -> o["message"].obj()?.let { TgUpdate.NewMessage(message(it)) }
        "updateMessageContent" -> TgUpdate.ContentChanged(o.long("chat_id"), o.long("message_id"), media(o["new_content"].obj()))
        // Dropped from TDLib's cache only, they're still in the chat.
        "updateDeleteMessages" -> if (o.bool("from_cache")) null
            else TgUpdate.Deleted(o.long("chat_id"), o.array("message_ids").mapNotNull { (it as? JsonPrimitive)?.content?.toLongOrNull() })
        "updateFile" -> o["file"].obj()?.let { TgUpdate.FileChanged(file(it)) }
        "updateConnectionState" -> when (o["state"].obj()?.type()) {
            "connectionStateWaitingForNetwork" -> TgConnection.WAITING_FOR_NETWORK
            "connectionStateConnecting", "connectionStateConnectingToProxy" -> TgConnection.CONNECTING
            "connectionStateUpdating" -> TgConnection.UPDATING
            "connectionStateReady" -> TgConnection.READY
            else -> null
        }?.let { TgUpdate.Connection(it) }
        else -> null
    }
}
