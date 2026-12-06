package com.opentune.desktop

import com.opentune.data.connect.CTrack
import com.opentune.data.connect.ConnectGroup
import com.opentune.data.connect.ConnectPlayer
import com.opentune.data.connect.ConnectSession
import com.opentune.data.connect.ConnectView
import com.opentune.data.connect.Snapshot
import com.opentune.data.isYouTubeId
import com.opentune.data.settings.AppSettings
import com.opentune.data.together.RelayPool
import com.opentune.data.together.Together
import com.opentune.i18n.Tr
import java.io.File
import java.net.InetAddress
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Connect on Desktop: registers this computer as a Connect device in the listener's
 * encrypted device group ([ConnectGroup]) over the same Nostr relays as Listen Together.
 *
 * - Never opens a local listening port.
 * - Keeps the group secret sealed at rest in [SecretVault] (`~/.opentune/connect.json`).
 * - Supports receiving transfers, Play Next, Add to Queue, and remote playback controls
 *   from OpenTune/NepTune on Android or Web, as well as handing playback back to them.
 */
internal object DesktopConnect {
    private const val PREFS_NAME = "connect_desktop"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_DEVICE_ID = "device_id"
    private const val KEY_NAME = "name"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val prefs by lazy { appContext.getSharedPreferences(PREFS_NAME, 0) }
    private val secretFile by lazy { File(appContext.getFilesDir().parentFile, "connect.json") }

    private val _enabled = MutableStateFlow(true)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val _group = MutableStateFlow<ConnectGroup?>(null)
    val group: StateFlow<ConnectGroup?> = _group.asStateFlow()

    private val _view = MutableStateFlow<ConnectView?>(null)
    val view: StateFlow<ConnectView?> = _view.asStateFlow()

    private val _lastNotice = MutableStateFlow<String?>(null)
    val lastNotice: StateFlow<String?> = _lastNotice.asStateFlow()

    private var myId: String = ""
    private var myName: String = "Desktop"
    private var session: ConnectSession? = null
    private var starting: Job? = null
    private var viewJob: Job? = null
    private var watchJob: Job? = null

    fun start() {
        myId = prefs.getString(KEY_DEVICE_ID, null)?.takeIf { it.isNotBlank() }
            ?: UUID.randomUUID().toString().replace("-", "").take(12).also {
                prefs.edit().putString(KEY_DEVICE_ID, it).apply()
            }
        myName = prefs.getString(KEY_NAME, null)?.takeIf { it.isNotBlank() }
            ?: runCatching { InetAddress.getLocalHost().hostName }.getOrDefault("Desktop")
        _enabled.value = prefs.getBoolean(KEY_ENABLED, true)
        _group.value = ConnectGroup.parse(SecretVault.read(secretFile))
        if (_enabled.value && _group.value != null) startSession()
    }

    fun stop() {
        stopSession()
    }

    fun setEnabled(on: Boolean) {
        _enabled.value = on
        prefs.edit().putBoolean(KEY_ENABLED, on).apply()
        if (on && _group.value != null) startSession() else stopSession()
    }

    /** Creates a new Connect group on this computer so phones can pair via link. */
    fun createGroup(): ConnectGroup {
        val next = ConnectGroup.generate()
        join(next)
        return next
    }

    /** Joins a group from an `opentune://connect/#…` link, web link, or raw 43-char secret. */
    fun joinLink(text: String): Boolean {
        val parsed = ConnectGroup.parse(text) ?: return false
        join(parsed)
        return true
    }

    fun join(next: ConnectGroup, bring: Boolean = true) {
        val prev = _group.value
        if (prev == next && session != null) return
        stopSession(next = if (bring && prev != null && prev != next) next.encoded else null)
        SecretVault.write(secretFile, next.encoded)
        _group.value = next
        _enabled.value = true
        prefs.edit().putBoolean(KEY_ENABLED, true).apply()
        startSession()
    }

    fun leave() {
        stopSession()
        SecretVault.write(secretFile, null)
        _group.value = null
        _lastNotice.value = null
    }

    /** Transfers this computer's current playback and queue to [deviceId]. */
    fun transferTo(deviceId: String) {
        session?.transferTo(deviceId)
    }

    @OptIn(FlowPreview::class)
    @Synchronized
    private fun startSession() {
        val g = _group.value ?: return
        stopSession()
        val filter = buildJsonObject {
            put("kinds", JsonArray(listOf(JsonPrimitive(ConnectSession.KIND))))
            put("#t", JsonArray(listOf(JsonPrimitive(g.tag))))
            put("since", System.currentTimeMillis() / 1000 - 10)
        }
        val stateFlow = MutableStateFlow(ConnectView(myId, myName))
        viewJob = scope.launch { stateFlow.collect { _view.value = it } }
        starting = scope.launch {
            val made = withContext(Dispatchers.Default) {
                val pool = RelayPool(Together.RELAYS, listOf(filter))
                ConnectSession(
                    group = g,
                    myId = myId,
                    myName = myName,
                    form = "desktop",
                    player = DesktopConnectPlayer,
                    transport = pool,
                    view = stateFlow,
                    notice = { template, deviceName -> _lastNotice.value = Tr.f(template, deviceName) },
                    scope = scope,
                    moved = { secret -> ConnectGroup.parse(secret)?.let { scope.launch { join(it, bring = false) } } },
                )
            }
            session = made
            made.start()
            watchJob = scope.launch {
                merge(
                    Player.queue.map { Unit },
                    Player.index.map { Unit },
                    Player.playing.map { Unit },
                    Player.wantsPlay.map { Unit },
                    Player.volume.map { Unit },
                    Player.shuffled.map { Unit },
                    Player.repeat.map { Unit },
                    Player.seeks.map { Unit },
                    AppSettings.playback.map { Unit },
                ).debounce(150).collect {
                    session?.localChanged()
                }
            }
        }
    }

    @Synchronized
    private fun stopSession(next: String? = null) {
        starting?.cancel(); starting = null
        watchJob?.cancel(); watchJob = null
        viewJob?.cancel(); viewJob = null
        session?.stop(next)
        session = null
        _view.value = null
    }
}

/**
 * Bridges Desktop's [Player] to [ConnectPlayer] so Connect commands and handovers
 * drive playback natively on this computer.
 */
private object DesktopConnectPlayer : ConnectPlayer {
    override fun snapshot(): Snapshot? {
        val q = Player.queue.value
        val idx = Player.index.value
        val cur = q.getOrNull(idx) ?: return null
        val track = CTrack.of(cur)
        val upcoming = q.drop(idx + 1).mapNotNull(CTrack::of)
        val repeat = when (Player.repeat.value) {
            Player.Repeat.OFF -> "off"
            Player.Repeat.ALL -> "all"
            Player.Repeat.ONE -> "one"
        }
        return Snapshot(
            track = track,
            private = track == null,
            playing = Player.playing.value,
            pos = Player.positionMs(),
            queue = upcoming,
            volume = Player.volume.value.toFloat(),
            shuffle = Player.shuffled.value,
            repeat = repeat,
            autoplay = AppSettings.playback.value.autoplay,
            quality = Player.quality.value?.detail,
            wants = Player.wantsPlay.value,
        )
    }

    override fun play() = Player.play()
    override fun pause() = Player.pause()
    override fun next() = Player.skipNext()
    override fun previous() = Player.skipPrevious()
    override fun seekTo(ms: Long) = Player.seekTo(ms, byHand = false)
    override fun setVolume(v: Float) = Player.setVolume(v.toDouble())

    override fun setShuffle(on: Boolean, smart: Boolean) {
        if (Player.shuffled.value != on) Player.toggleShuffle()
    }

    override fun setAutoplay(on: Boolean) = AppSettings.setAutoplay(on)

    override fun setRepeat(mode: String) {
        val target = when (mode.lowercase()) {
            "all" -> Player.Repeat.ALL
            "one" -> Player.Repeat.ONE
            else -> Player.Repeat.OFF
        }
        var guard = 0
        while (Player.repeat.value != target && guard++ < 3) Player.cycleRepeat()
    }

    override fun playTrack(t: CTrack) {
        if (!isYouTubeId(t.id)) return
        val song = t.toSong()
        if (Player.queue.value.isEmpty() || Player.index.value !in Player.queue.value.indices) {
            Player.playAll(listOf(song), 0)
        } else {
            Player.playNext(listOf(song))
            Player.skipNext()
        }
    }

    override fun addToQueue(ts: List<CTrack>) {
        val songs = ts.filter { isYouTubeId(it.id) }.map(CTrack::toSong)
        if (songs.isNotEmpty()) Player.addToQueue(songs)
    }

    override fun playNext(ts: List<CTrack>) {
        val songs = ts.filter { isYouTubeId(it.id) }.map(CTrack::toSong)
        if (songs.isNotEmpty()) Player.playNext(songs)
    }

    override fun playQueued(at: Int, id: String): Boolean {
        val idx = resolveUpcomingIndex(at, id) ?: return false
        Player.playAt(idx)
        return true
    }

    override fun removeQueued(at: Int, id: String): Boolean {
        val idx = resolveUpcomingIndex(at, id) ?: return false
        Player.removeAt(idx)
        return true
    }

    override fun load(queue: List<CTrack>, index: Int, pos: Long, playing: Boolean): Boolean {
        val songs = queue.filter { isYouTubeId(it.id) }.map(CTrack::toSong)
        if (songs.isEmpty()) return false
        val start = index.coerceIn(songs.indices)
        Player.playAll(songs, start, atMs = pos.coerceAtLeast(0L))
        if (!playing) Player.pause()
        return true
    }

    private fun resolveUpcomingIndex(at: Int, id: String): Int? {
        val q = Player.queue.value
        val cur = Player.index.value
        if (cur !in q.indices) return null
        val direct = cur + 1 + at
        if (direct in q.indices && q[direct].videoId == id) return direct
        for (i in (cur + 1) until q.size) {
            if (q[i].videoId == id) return i
        }
        return null
    }
}
