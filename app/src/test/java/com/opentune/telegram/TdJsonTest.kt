package com.opentune.telegram

import com.opentune.data.telegram.TgAuth
import com.opentune.data.telegram.TgChatKind
import com.opentune.data.telegram.TgConnection
import com.opentune.data.telegram.TgError
import com.opentune.data.telegram.TgFileType
import com.opentune.data.telegram.TgFilter
import com.opentune.data.telegram.TgParameters
import com.opentune.data.telegram.TgStorageRequest
import com.opentune.data.telegram.TgUpdate
import com.opentune.telegram.TdJson.long
import com.opentune.telegram.TdJson.str
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * TDLib's JSON as the Telegram client speaks it: requests named and shaped as td_api.tl has them,
 * answers and updates read back (64-bit numbers as strings, bytes as base64), and each answer
 * finding its request and each update its client. The values are invented.
 */
class TdJsonTest {
    private fun obj(text: String) = Json.parseToJsonElement(text).jsonObject

    @Test fun parametersAreSentAsTdlibNamesThem() {
        val key = ByteArray(32) { it.toByte() }
        val o = TdJson.setParameters(TgParameters(12345678, "0123456789abcdef0123456789abcdef", "/data/td/db", "/data/td/files", key, "en", "Example Phone", "Android 15", "1.1.0"))
        assertEquals("setTdlibParameters", o.str("@type"))
        assertEquals(12345678L, o.long("api_id"))
        assertEquals(Base64.getEncoder().encodeToString(key), o.str("database_encryption_key"))
        assertEquals("false", o.str("use_secret_chats"))
        assertEquals("true", o.str("use_message_database"))
        assertEquals("false", o.str("use_test_dc"))
        assertEquals(setOf("@type", "use_test_dc", "database_directory", "files_directory", "database_encryption_key", "use_file_database",
            "use_chat_info_database", "use_message_database", "use_secret_chats", "api_id", "api_hash", "system_language_code",
            "device_model", "system_version", "application_version"), o.keys)
    }

    @Test fun requestsAreShapedAsTdApi() {
        val search = TdJson.search(-1001234, 77, 100, TgFilter.DOCUMENT)
        assertEquals("searchChatMessages", search.str("@type"))
        assertEquals(-1001234L, search.long("chat_id"))
        assertEquals("searchMessagesFilterDocument", (search["filter"] as JsonObject).str("@type"))
        val storage = TdJson.optimizeStorage(TgStorageRequest(512L shl 20, 604_800, Int.MAX_VALUE, 3600, listOf(TgFileType.AUDIO, TgFileType.THUMBNAIL), listOf(-5L, -9L)))
        assertEquals(536_870_912L, storage.long("size"))
        assertEquals(604_800L, storage.long("ttl"))
        assertEquals(3600L, storage.long("immunity_delay"))
        assertEquals("[{\"@type\":\"fileTypeAudio\"},{\"@type\":\"fileTypeThumbnail\"}]", storage["file_types"].toString())
        assertEquals("[-5,-9]", storage["exclude_chat_ids"].toString())
        assertEquals("[]", storage["chat_ids"].toString())
        val download = TdJson.download(42, 1_048_576, 0, 99, synchronous = false)
        assertEquals(32L, download.long("priority"))
        assertEquals("""{"@type":"setOption","name":"online","value":{"@type":"optionValueBoolean","value":false}}""", TdJson.stayOffline().toString())
        assertEquals(listOf("setLogVerbosityLevel", "setLogStream"), TdJson.logOff.map { it.str("@type") })
    }

    @Test fun signInStepsAreRead() {
        assertEquals(TgAuth.WaitParameters, TdJson.auth(obj("""{"@type":"authorizationStateWaitTdlibParameters"}""")))
        val code = TdJson.auth(obj("""{"@type":"authorizationStateWaitCode","code_info":{"@type":"authenticationCodeInfo","phone_number":"+995550100",
            "type":{"@type":"authenticationCodeTypeTelegramMessage","length":5},"next_type":{"@type":"authenticationCodeTypeSms","length":5},"timeout":60}}"""))
        assertEquals(TgAuth.WaitCode(viaTelegram = true, length = 5, nextInSeconds = 60, canResend = true), code)
        assertEquals(TgAuth.WaitPassword("the usual"), TdJson.auth(obj("""{"@type":"authorizationStateWaitPassword","password_hint":"the usual","has_recovery_email_address":false}""")))
        assertEquals(TgAuth.WaitQr("tg://login?token=abc"), TdJson.auth(obj("""{"@type":"authorizationStateWaitOtherDeviceConfirmation","link":"tg://login?token=abc"}""")))
        assertEquals(TgAuth.WaitOther, TdJson.auth(obj("""{"@type":"authorizationStateWaitEmailAddress","allow_apple_id":false,"allow_google_id":false}""")))
        assertEquals(TgAuth.Closed, TdJson.auth(obj("""{"@type":"authorizationStateClosed"}""")))
        val error = TdJson.error(obj("""{"@type":"error","code":420,"message":"FLOOD_WAIT_75"}"""))!!
        assertEquals(420, error.code)
        assertEquals("FLOOD_WAIT_75", error.message)
        assertNull(TdJson.error(obj("""{"@type":"ok"}""")))
    }

    private val audioMessage = """{"@type":"message","id":1048576,"chat_id":-1001234,"date":1700000000,"media_album_id":"9007199254740993",
        "content":{"@type":"messageAudio","caption":{"@type":"formattedText","text":"","entities":[]},
        "audio":{"@type":"audio","duration":241,"title":"First Light","performer":"Ada Example","file_name":"01 First Light.flac","mime_type":"audio/flac",
          "album_cover_thumbnail":{"@type":"thumbnail","format":{"@type":"thumbnailFormatJpeg"},"width":320,"height":320,
            "file":{"@type":"file","id":8,"size":12000,"expected_size":12000,"local":{"@type":"localFile","path":"","can_be_downloaded":true,"can_be_deleted":false,
              "is_downloading_active":false,"is_downloading_completed":false,"download_offset":0,"downloaded_prefix_size":0,"downloaded_size":0},
              "remote":{"@type":"remoteFile","id":"x","unique_id":"thumb-8","is_uploading_active":false,"is_uploading_completed":true,"uploaded_size":12000}}},
          "external_album_covers":[],
          "audio":{"@type":"file","id":7,"size":31457280,"expected_size":31457280,"local":{"@type":"localFile","path":"/data/td/files/music/a.flac","can_be_downloaded":true,"can_be_deleted":true,
              "is_downloading_active":true,"is_downloading_completed":false,"download_offset":0,"downloaded_prefix_size":524288,"downloaded_size":786432},
              "remote":{"@type":"remoteFile","id":"y","unique_id":"AgADexample","is_uploading_active":false,"is_uploading_completed":true,"uploaded_size":31457280}}}}}"""

    @Test fun messagesAndFilesAreRead() {
        val m = TdJson.message(obj(audioMessage))
        assertEquals(-1001234L, m.chatId)
        assertEquals(1048576L, m.id)
        val media = m.media!!
        assertTrue(media.isAudio)
        assertEquals("First Light", media.title)
        assertEquals("Ada Example", media.performer)
        assertEquals(241, media.durationSeconds)
        assertEquals("audio/flac", media.mimeType)
        assertEquals(7, media.file.id)
        assertEquals(31_457_280L, media.file.size)
        assertEquals("AgADexample", media.file.uniqueId)
        assertEquals(524_288L, media.file.downloadedPrefix)
        assertTrue(media.file.downloading)
        assertFalse(media.file.complete)
        assertEquals("thumb-8", media.thumbnail!!.uniqueId)
        assertFalse(media.thumbnail!!.canBeDeleted)
        // Anything else in a message isn't music.
        assertNull(TdJson.message(obj("""{"@type":"message","id":2,"chat_id":5,"date":1,"content":{"@type":"messageText","text":{"@type":"formattedText","text":"hi"}}}""")).media)
        val doc = TdJson.media(obj("""{"@type":"messageDocument","document":{"@type":"document","file_name":"Live set.wv","mime_type":"application/octet-stream",
            "document":{"@type":"file","id":9,"size":1000,"expected_size":1000,"local":{"@type":"localFile","path":""},"remote":{"@type":"remoteFile","unique_id":"u9"}}}}"""))!!
        assertFalse(doc.isAudio)
        assertEquals("Live set.wv", doc.fileName)
        assertNull(doc.thumbnail)
    }

    @Test fun chatsAreSortedIntoKinds() {
        assertEquals(TgChatKind.SAVED, TdJson.chatKind(obj("""{"type":{"@type":"chatTypePrivate","user_id":424242}}"""), 424242))
        assertEquals(TgChatKind.PRIVATE, TdJson.chatKind(obj("""{"type":{"@type":"chatTypePrivate","user_id":7}}"""), 424242))
        assertEquals(TgChatKind.GROUP, TdJson.chatKind(obj("""{"type":{"@type":"chatTypeSupergroup","supergroup_id":3,"is_channel":false}}"""), 1))
        assertEquals(TgChatKind.CHANNEL, TdJson.chatKind(obj("""{"type":{"@type":"chatTypeSupergroup","supergroup_id":3,"is_channel":true}}"""), 1))
        assertEquals(TgChatKind.GROUP, TdJson.chatKind(obj("""{"type":{"@type":"chatTypeBasicGroup","basic_group_id":3}}"""), 1))
        assertNull(TdJson.chatKind(obj("""{"type":{"@type":"chatTypeSecret","secret_chat_id":1,"user_id":7}}"""), 1))
    }

    @Test fun updatesAreRead() {
        assertEquals(TgUpdate.Deleted(-5, listOf(10L, 11L)), TdJson.update(obj("""{"@type":"updateDeleteMessages","chat_id":-5,"message_ids":[10,11],"is_permanent":true,"from_cache":false}""")))
        assertNull("dropped from the cache only", TdJson.update(obj("""{"@type":"updateDeleteMessages","chat_id":-5,"message_ids":[10],"is_permanent":false,"from_cache":true}""")))
        assertEquals(TgUpdate.Connection(TgConnection.WAITING_FOR_NETWORK), TdJson.update(obj("""{"@type":"updateConnectionState","state":{"@type":"connectionStateWaitingForNetwork"}}""")))
        assertEquals(TgUpdate.ContentChanged(-5, 3, null), TdJson.update(obj("""{"@type":"updateMessageContent","chat_id":-5,"message_id":3,"new_content":{"@type":"messageText"}}""")))
        assertTrue(TdJson.update(obj("""{"@type":"updateNewMessage","message":$audioMessage}""")) is TgUpdate.NewMessage)
        assertNull(TdJson.update(obj("""{"@type":"updateUserStatus","user_id":1}""")))
    }

    /** TDLib in a box: answers each request with what [answer] says, and lets the test push updates. */
    private class FakeTransport(val answer: (JsonObject) -> String?) : TdTransport {
        val out = LinkedBlockingQueue<String>()
        val sent = CopyOnWriteArrayList<Pair<Int, JsonObject>>()
        val executed = CopyOnWriteArrayList<String>()
        private var ids = 0
        override fun createClientId() = ++ids
        override fun send(clientId: Int, request: String) {
            val o = Json.parseToJsonElement(request).jsonObject
            sent += clientId to o
            answer(o)?.let { out.put(it.dropLast(1) + ""","@extra":"${o.str("@extra")}","@client_id":$clientId}""") }
        }
        override fun receive(timeout: Double): String? = out.poll((timeout * 1000).toLong(), TimeUnit.MILLISECONDS)
        override fun execute(request: String): String? { executed += request; return """{"@type":"ok"}""" }
    }

    @Test fun answersFindTheirRequestsAndUpdatesTheirClient() = runBlocking {
        val transport = FakeTransport { o ->
            when (o.str("@type")) {
                "getFileDownloadedPrefixSize" -> """{"@type":"fileDownloadedPrefixSize","size":4096}"""
                "readFilePart" -> """{"@type":"data","data":"${Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3))}"}"""
                "checkAuthenticationCode" -> """{"@type":"error","code":400,"message":"PHONE_CODE_INVALID"}"""
                "getStorageStatisticsFast" -> """{"@type":"storageStatisticsFast","files_size":"9007199254740993","file_count":3}"""
                else -> """{"@type":"ok"}"""
            }
        }
        val engine = TdEngine(transport)
        assertEquals("TDLib's log is off before anything else", 2, transport.executed.size)
        val a = TdlTelegramClient(engine)
        val b = TdlTelegramClient(engine)
        assertEquals(4096L, a.downloadedPrefix(5, 100))
        assertArrayEquals(byteArrayOf(1, 2, 3), b.readPart(5, 0, 3))
        assertEquals(9_007_199_254_740_993L, a.storageSize())
        try {
            a.checkCode("13579")
            fail("a wrong code should throw")
        } catch (e: TgError) {
            assertEquals("PHONE_CODE_INVALID", e.message)
        }
        assertEquals(listOf(1, 2, 1, 1), transport.sent.map { it.first })
        // An update goes to its own client only.
        val next = async(start = CoroutineStart.UNDISPATCHED) { withTimeout(5_000) { b.updates.first() } }
        transport.out.put("""{"@type":"updateAuthorizationState","authorization_state":{"@type":"authorizationStateWaitPhoneNumber"},"@client_id":2}""")
        val got = next.await()
        assertEquals(TgUpdate.Auth(TgAuth.WaitPhoneNumber), got)
    }
}
