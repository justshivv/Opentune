package com.opentune.data.together

import android.content.Context
import androidx.core.content.edit
import com.opentune.data.model.Song
import com.opentune.playback.PlayerConnection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Listening together: one phone hosts a room and the others play what it
 * plays, in step. Rooms run over public Nostr relays. Each message is
 * encrypted with a key that comes from the room code, signed with a key
 * made fresh for the session, and sent as an ephemeral event, which relays
 * pass to whoever is listening and don't keep.
 *
 * Every phone fetches its own audio; only "what, where, playing or not"
 * travels. Guests follow the host's state, correcting when they drift more
 * than a second, and can add songs to the host's queue. When the host lets
 * them, they can also play, pause, seek and skip for everyone.
 */
object Together {
    const val KIND = 21420
    /**
     * The relays every pool connects to, the ones least likely to be out of reach first. It's only
     * where a device starts: each one then ranks them by what it meets itself, wherever in the world
     * it is (see RelayHealth), Connect's groups each in an order of their own so the traffic is spread, and where only some of them are needed (Connect's state, see
     * ConnectSession.route) the devices pick the ones that suit them all.
     *
     * The order, as of December 2026, measured from 31 places in Europe, the Americas, Africa, Asia
     * and Oceania: relay.primal.net and relay.snort.social took these events and answered in under a
     * second from nearly all of them, and no antivirus flags them; offchain.pub took them from all
     * but one (it turns away keys it doesn't trust now and then); nos.lol is up nearly always and
     * flagged by none, but shares its address with nostr.mom, so antivirus software that blocks that
     * one blocks it too; relay.damus.io is flagged as malicious by several antivirus vendors and bans
     * an address that sends a lot; nostr.mom is flagged by a few; nostr-pub.wellorder.net answered from nowhere.
     * A device connects to all of them, so older versions, which have the same ones, are heard and
     * hear it.
     *
     * relay.nostr.net was the eighth until its operator asked for it to go and blocked Connect's
     * events (issue 318). Don't add it back.
     */
    val RELAYS = listOf(
        "wss://relay.primal.net",
        "wss://relay.snort.social",
        "wss://offchain.pub",
        "wss://nos.lol",
        "wss://relay.damus.io",
        "wss://nostr.mom",
        "wss://nostr-pub.wellorder.net",
    )

    /**
     * The relays for Connect and pairing. offchain.pub stopped passing their messages on for free on
     * 28 December 2026 (issue 318): it turns down a pool that asks for them alone, which would have it
     * dropped for rooms too, and says nothing to one that also asks for stored events, which would go
     * on counting it as heard. Rooms and sign-in are still free there.
     */
    val CONNECT_RELAYS = RELAYS - "wss://offchain.pub"

    enum class Phase { Connecting, FindingHost, Waiting, Live, LostHost, Ended }

    data class ChatLine(
        val name: String,
        val text: String,
        val mine: Boolean = false,
        val system: Boolean = false,
        val at: Long = System.currentTimeMillis(),
        val fromId: String? = null,
        /** A voice note or a piece of talk, instead of text. */
        val voice: VoiceClip? = null,
    )

    /** A voice clip as it arrives: AAC frames with the codec's setup, see [VoiceFrames]. */
    class VoiceClip(val id: String, val cfg: ByteArray?, val frames: List<ByteArray>, val ms: Long, val complete: Boolean, val live: Boolean)

    data class Room(
        val code: RoomCode,
        val hosting: Boolean,
        val myName: String,
        val phase: Phase = Phase.Connecting,
        val relays: Int = 0,
        val members: List<Member> = emptyList(),
        val hostName: String? = null,
        val open: Boolean = false,
        val chat: List<ChatLine> = emptyList(),
        val track: Track? = null,
        val hostPrivate: Boolean = false,
        /** A guest who paused for themselves; the room plays on without them. */
        val holding: Boolean = false,
        val endedReason: String? = null,
        /** This phone's id in [members]. */
        val myId: String? = null,
        /** For the host: people who knocked, waiting to be let in or turned away. */
        val requests: List<Member> = emptyList(),
        /** For the host: knocking needs approval; off lets anyone with the code straight in. */
        val askToJoin: Boolean = true,
        /** Member ids of the people talking right now (others; this phone's own talk is [Together.speaking]). */
        val talking: List<String> = emptyList(),
    ) {
        val following get() = !hosting && phase == Phase.Live
        /**
         * A guest in a room that hasn't ended: following it, still joining, or
         * out of touch and reconnecting. Songs picked go to the room, never
         * quietly into this phone's own queue.
         */
        val guest get() = !hosting && phase != Phase.Ended
    }

    /** A playback control pressed on a guest's phone. */
    sealed interface Control {
        data object PlayPause : Control
        data object Next : Control
        data object Previous : Control
        data class Seek(val positionMs: Long) : Control
    }

    private val _room = MutableStateFlow<Room?>(null)
    val room: StateFlow<Room?> = _room.asStateFlow()

    /** Short messages for the UI to show, like "Only the host can skip". */
    private val _notices = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val notices: SharedFlow<String> = _notices.asSharedFlow()

    private val main by lazy { CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate) }
    private var player: RoomPlayer? = null
    private var session: RoomSession? = null
    private var prefs: android.content.SharedPreferences? = null

    private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext
        prefs = context.getSharedPreferences("together", Context.MODE_PRIVATE)
        _picksPlayNow.value = prefs?.getBoolean("picks_play_now", false) ?: false
        _talkMuted.value = prefs?.getBoolean("talk_muted", false) ?: false
        // Everyone answered, or the room gone: nobody to tell about any more.
        main.launch { _room.map { it?.requests.isNullOrEmpty() }.distinctUntilChanged().collect { if (it) KnockNotice.clear(context) } }
    }

    /** Whether people who knock wait for approval in rooms this phone hosts. */
    val askToJoin: Boolean
        get() = prefs?.getBoolean("ask_to_join", true) ?: true

    fun approve(id: String) = session?.approve(id)
    fun reject(id: String) = session?.reject(id)
    fun remove(id: String) = session?.remove(id)
    fun setAskToJoin(on: Boolean) {
        prefs?.edit { putBoolean("ask_to_join", on) }
        session?.setAskToJoin(on)
    }

    // ---- voice ----

    private val voicePlayer by lazy { appContext?.let { VoicePlayer(it).apply { onPlaying = { id -> _playingClip.value = id } } } }
    private val _playingClip = MutableStateFlow<String?>(null)
    /** The voice clip being heard now, by its chat id. */
    val playingClip: StateFlow<String?> = _playingClip.asStateFlow()

    private val _talkMuted = MutableStateFlow(false)
    /** Talk from others isn't played as it arrives (it still shows in the chat). */
    val talkMuted: StateFlow<Boolean> = _talkMuted.asStateFlow()

    fun setTalkMuted(on: Boolean) {
        _talkMuted.value = on
        prefs?.edit { putBoolean("talk_muted", on) }
        if (on) voicePlayer?.stop()
    }

    private val _recording = MutableStateFlow<Boolean?>(null)
    /** Recording now: true for talk, false for a voice note, null when not. */
    val recording: StateFlow<Boolean?> = _recording.asStateFlow()
    private var recorder: VoiceRecorder? = null

    /**
     * Starts recording: [live] talk, heard by everyone as it's said, or a
     * voice note sent when it's done. The caller has the microphone permission.
     */
    fun startVoice(live: Boolean): Boolean {
        val s = session ?: return false
        val context = appContext ?: return false
        if (recorder?.isRecording == true) return false
        val id = java.util.UUID.randomUUID().toString().take(12)
        var seq = 0
        val all = mutableListOf<ByteArray>()
        var cfg: ByteArray? = null
        val r = VoiceRecorder(context, if (live) 30_000 else 60_000) { pieceCfg, frames, ms, last ->
            main.launch {
                if (pieceCfg != null) cfg = pieceCfg
                // Talk is heard and gone; only a note keeps every frame, to show in the chat.
                if (!live) all += frames
                s.sendVoice(id, seq++, pieceCfg, frames, ms, last, live, all.toList(), cfg)
                if (last) { _recording.value = null; if (live) _speaking.value = false }
            }
        }
        if (!r.start()) { notice("Couldn't use the microphone"); return false }
        recorder = r
        _recording.value = live
        if (live) _speaking.value = true
        return true
    }

    fun stopVoice() {
        if (_inCall.value) return
        recorder?.stop()
        recorder = null
    }

    // ---- call: an open mic that sends only while you speak ----

    private val _inCall = MutableStateFlow(false)
    /** This phone is in the room's call: its mic is open and speech goes out as it's said. */
    val inCall: StateFlow<Boolean> = _inCall.asStateFlow()

    private val _callMuted = MutableStateFlow(false)
    val callMuted: StateFlow<Boolean> = _callMuted.asStateFlow()

    private val _speaking = MutableStateFlow(false)
    /** This phone's own voice is going out right now (talk held, or speech in a call). */
    val speaking: StateFlow<Boolean> = _speaking.asStateFlow()

    /**
     * Joins the call. Each stretch of speech goes out as live talk, so
     * everyone with Hear talk on hears it as it's said; silence sends
     * nothing. The caller has the microphone permission.
     */
    fun startCall(): Boolean {
        val s = session ?: return false
        val context = appContext ?: return false
        if (recorder?.isRecording == true) return false
        var id = newClipId()
        var seq = 0
        _callMuted.value = false
        val r = VoiceRecorder(
            context, maxMs = 6L * 60 * 60 * 1000, gate = true, duck = false,
            onSpeaking = { on -> main.launch { _speaking.value = on } },
        ) { cfg, frames, ms, last ->
            val clip = id
            val n = seq++
            if (last) { id = newClipId(); seq = 0 }
            main.launch { s.sendVoice(clip, n, cfg, frames, ms, last, live = true, allFrames = emptyList(), allCfg = null) }
        }
        if (!r.start()) { notice("Couldn't use the microphone"); return false }
        recorder = r
        _inCall.value = true
        return true
    }

    fun setCallMuted(on: Boolean) {
        _callMuted.value = on
        recorder?.muted = on
    }

    fun endCall() {
        if (!_inCall.value) return
        _inCall.value = false
        _speaking.value = false
        recorder?.stop()
        recorder = null
    }

    private fun newClipId() = java.util.UUID.randomUUID().toString().take(12)

    /** Plays a clip from the chat, or stops it if it's the one playing. */
    fun playClip(clip: VoiceClip) {
        val cfg = clip.cfg ?: return
        voicePlayer?.play(clip.id, cfg, clip.frames)
    }

    private val _picksPlayNow = MutableStateFlow(false)
    /** As a guest, a song picked starts for everyone (when the host allows it) rather than joining the queue. */
    val picksPlayNow: StateFlow<Boolean> = _picksPlayNow.asStateFlow()

    fun setPicksPlayNow(on: Boolean) {
        _picksPlayNow.value = on
        prefs?.edit { putBoolean("picks_play_now", on) }
    }

    fun attach(connection: PlayerConnection) {
        player = ConnectionPlayer(connection)
    }

    /** Leaves any room and lets go of the player, when the screen that owns it goes away. */
    fun detach() {
        leave()
        player = null
    }

    /** The name last used in a room, to fill in next time. */
    var savedName: String
        get() = prefs?.getString("name", null).orEmpty()
        private set(value) { prefs?.edit { putString("name", value) } }

    fun create(name: String): RoomCode {
        leave()
        val code = RoomCode.generate()
        start(code, name, hosting = true)
        return code
    }

    fun join(code: RoomCode, name: String) {
        if (session?.code == code && _room.value?.phase != Phase.Ended) return
        leave()
        start(code, name, hosting = false)
    }

    private fun start(code: RoomCode, name: String, hosting: Boolean) {
        val clean = name.trim().take(30).ifBlank { "Someone" }
        savedName = clean
        _room.value = Room(code, hosting, clean)
        val p = player ?: return
        val filter = liveFilter(KIND, listOf(code.tag))
        val talk = TalkSink { id, _, cfg, frames, done -> if (!_talkMuted.value) voicePlayer?.talk(id, cfg, frames, done) }
        session = RoomSession(code, clean, hosting, p, RelayPool(RELAYS, filter), _room, ::notice, main, askToJoin, talk, knocked = { id, who -> knocked(code, id, who) }).also { it.start() }
    }

    fun leave() {
        endCall()
        stopVoice()
        voicePlayer?.stop()
        session?.stop(saying = true)
        session = null
        _room.value = null
    }

    fun setOpen(open: Boolean) = session?.setOpen(open)

    fun say(text: String) = session?.say(text)

    /**
     * Adds [song] to the room's queue: straight in for the host, as a request
     * for a guest; or, for a guest who chose [picksPlayNow], plays it for everyone.
     */
    fun suggest(song: Song): Boolean = session?.suggest(song, now = _picksPlayNow.value) ?: false

    /**
     * For a guest following a room, sends [control] to the host instead of
     * acting on it here. True when the room took it, so the caller does
     * nothing locally.
     */
    fun intercept(control: Control): Boolean = session?.intercept(control) ?: false

    /**
     * Someone waits to be let in, and hears nothing until they are. On screen it's a note with the
     * answer on it; with the app behind another (the one the code was sent from, say) a notification.
     */
    private fun knocked(code: RoomCode, id: String, who: String) {
        val text = com.opentune.i18n.Tr.f("{0} wants to join", who)
        val context = appContext
        when {
            com.opentune.data.Pills.showing -> com.opentune.data.Pills.withAction(text, com.opentune.i18n.Tr.t("Let in"), com.opentune.data.Pills.Kind.INFO) { approve(id) }
            context == null -> notice(text)
            !KnockNotice.show(context, code, text) -> com.opentune.data.Pills.info(text, context)
        }
    }

    private fun notice(text: String) {
        _notices.tryEmit(text)
    }


}
