package com.opentune.desktop

import com.opentune.data.connect.AddonMail
import com.opentune.data.connect.AddonSyncChoice
import com.opentune.data.connect.AddonSyncQuestion
import com.opentune.data.connect.AddonSyncStore
import com.opentune.data.connect.AddonsSync
import com.opentune.data.connect.CTrack
import com.opentune.data.connect.SyncedAddonList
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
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
 * - Runs [ConnectSession] and all state watchers on a single thread ([Dispatchers.Main]),
 *   matching the phone's single-threaded contract.
 * - Never opens a local listening port.
 * - Keeps the group secret sealed at rest in [SecretVault] (`~/.opentune/connect.json`).
 * - Deep links require explicit user confirmation before joining (and never move other devices).
 */
internal object DesktopConnect {
    private const val PREFS_NAME = "connect_desktop"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_DEVICE_ID = "device_id"
    private const val KEY_NAME = "name"
    private const val KEY_SYNC_ADDONS = "sync_addons"

    private val mainScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val prefs by lazy { appContext.getSharedPreferences(PREFS_NAME, 0) }
    private val secretFile by lazy { File(appContext.getFilesDir().parentFile, "connect.json") }
    /** Groups this computer was in before, newest first, sealed like the group itself. */
    private val formerFile by lazy { File(appContext.getFilesDir().parentFile, "connect-former.json") }
    private const val MAX_FORMER = 3
    /** How long a notice ("Your phone took the music") stays in Settings. */
    private const val NOTICE_MS = 8_000L

    private val _enabled = MutableStateFlow(true)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val _group = MutableStateFlow<ConnectGroup?>(null)
    val group: StateFlow<ConnectGroup?> = _group.asStateFlow()

    private val _view = MutableStateFlow<ConnectView?>(null)
    val view: StateFlow<ConnectView?> = _view.asStateFlow()

    private val _lastNotice = MutableStateFlow<String?>(null)
    val lastNotice: StateFlow<String?> = _lastNotice.asStateFlow()
    private var noticeJob: Job? = null

    private val _name = MutableStateFlow("Desktop")
    /** What the other devices call this computer. */
    val name: StateFlow<String> = _name.asStateFlow()

    private val _syncAddons = MutableStateFlow(false)
    /** The person's devices share their audio add-on list (see AddonMail). Off unless turned on. */
    val syncAddons: StateFlow<Boolean> = _syncAddons.asStateFlow()

    private val _addonQuestion = MutableStateFlow<AddonSyncQuestion?>(null)
    /** Set when this computer starts sharing its add-ons and its list isn't the group's: which to keep. */
    val addonQuestion: StateFlow<AddonSyncQuestion?> = _addonQuestion.asStateFlow()

    /** A Connect group opened via an `opentune://connect/#…` link, awaiting user confirmation. */
    private val _pendingLink = MutableStateFlow<ConnectGroup?>(null)
    val pendingLink: StateFlow<ConnectGroup?> = _pendingLink.asStateFlow()

    private var myId: String = ""
    private var myName: String
        get() = _name.value
        set(v) { _name.value = v }
    /**
     * When this computer last took the music, kept from one session to the next: Connect
     * starting over (a group joined, the switch flipped) isn't taking it.
     */
    private var took = 0L
    private var session: ConnectSession? = null
    private var starting: Job? = null
    private var viewJob: Job? = null
    private var watchJob: Job? = null
    private var addonsSync: AddonsSync? = null
    private var addonQuestionJob: Job? = null

    fun start() {
        myId = prefs.getString(KEY_DEVICE_ID, null)?.takeIf { it.isNotBlank() }
            ?: UUID.randomUUID().toString().replace("-", "").take(12).also {
                prefs.edit().putString(KEY_DEVICE_ID, it).apply()
            }
        val savedName = prefs.getString(KEY_NAME, null)?.takeIf { it.isNotBlank() }
        myName = savedName ?: "Desktop"
        _enabled.value = prefs.getBoolean(KEY_ENABLED, true)
        _syncAddons.value = prefs.getBoolean(KEY_SYNC_ADDONS, false)
        _group.value = ConnectGroup.parse(SecretVault.read(secretFile))

        mainScope.launch {
            if (_enabled.value && _group.value != null) startSessionOnMain()
            if (savedName == null) {
                // Resolve hostname off the startup path (InetAddress.getLocalHost() can block on macOS).
                val host = withContext(Dispatchers.IO) {
                    runCatching { InetAddress.getLocalHost().hostName }.getOrNull()?.takeIf { it.isNotBlank() }
                }
                // Unless the person named it meanwhile.
                if (host != null && host != myName && prefs.getString(KEY_NAME, null) == null) {
                    myName = host
                    prefs.edit().putString(KEY_NAME, host).apply()
                    session?.rename(host)
                }
            }
        }
    }

    /**
     * Stops Connect. When [waitForLeave] is true (e.g. from the JVM shutdown hook), waits briefly
     * after queuing the `leave` event so relays receive the goodbye before the process exits.
     */
    fun stop(waitForLeave: Boolean = false) {
        if (!waitForLeave) {
            mainScope.launch { stopSessionOnMain() }
            return
        }
        val hadSession = session != null
        val stopped = CountDownLatch(1)
        mainScope.launch {
            try {
                stopSessionOnMain()
            } finally {
                stopped.countDown()
            }
        }
        val completed = runCatching { stopped.await(300, TimeUnit.MILLISECONDS) }.getOrDefault(false)
        // ConnectSession.stop() sends the leave message and closes sockets 600 ms later.
        if (hadSession && completed) runCatching { Thread.sleep(700) }
    }

    fun setEnabled(on: Boolean) {
        mainScope.launch {
            _enabled.value = on
            prefs.edit().putBoolean(KEY_ENABLED, on).apply()
            if (on && _group.value != null) startSessionOnMain() else stopSessionOnMain()
        }
    }

    fun setSyncAddons(on: Boolean) {
        mainScope.launch {
            if (_syncAddons.value == on) return@launch
            _syncAddons.value = on
            // Turned on again, the lists are compared again: the group's may have changed meanwhile. Turned
            // off, the add-ons held only for the other devices go too, and stop counting against the 20.
            prefs.edit().putBoolean(KEY_SYNC_ADDONS, on).apply()
            DesktopAddonSyncStore.forget()
            if (_enabled.value && _group.value != null) startSessionOnMain()
        }
    }

    /** The person's pick when [addonQuestion] asked. */
    fun answerAddons(choice: AddonSyncChoice) {
        mainScope.launch {
            _addonQuestion.value = null
            addonsSync?.answer(choice)
        }
    }

    /** Creates a new Connect group on this computer so phones can pair via link. */
    fun createGroup(): ConnectGroup {
        val next = ConnectGroup.generate()
        join(next, bring = true)
        return next
    }

    /** Joins a group from a manually pasted `opentune://connect/#…` link, web link, or raw 43-char secret. */
    fun joinLink(text: String): Boolean {
        val parsed = ConnectGroup.parse(text) ?: return false
        join(parsed, bring = true)
        return true
    }

    /** Stages a group opened via an OS deep link for explicit user confirmation; ignores new links while one is pending. */
    fun requestJoinFromLink(group: ConnectGroup) {
        if (_pendingLink.value != null || _group.value == group) return
        _pendingLink.value = group
    }

    /** Confirms pairing from an OS deep link; passes `bring = false` so other devices aren't moved. */
    fun confirmPendingLink() {
        val g = _pendingLink.value ?: return
        _pendingLink.value = null
        join(g, bring = false)
    }

    fun dismissPendingLink() {
        _pendingLink.value = null
    }

    fun join(next: ConnectGroup, bring: Boolean = true) {
        mainScope.launch {
            val prev = _group.value
            if (prev == next && session != null) return@launch
            stopSessionOnMain(next = if (bring && prev != null && prev != next) next.encoded else null)
            // The old group is listened to for a while longer, for its devices that were off just now.
            val former = (listOfNotNull(prev?.encoded) + formerSecrets()).filter { it != next.encoded }.distinct().take(MAX_FORMER)
            SecretVault.write(formerFile, former.joinToString(",").ifEmpty { null })
            SecretVault.write(secretFile, next.encoded)
            if (prev != next) DesktopAddonSyncStore.forget()
            _group.value = next
            _enabled.value = true
            prefs.edit().putBoolean(KEY_ENABLED, true).apply()
            startSessionOnMain()
        }
    }

    fun leave() {
        mainScope.launch {
            stopSessionOnMain()
            SecretVault.write(secretFile, null)
            SecretVault.write(formerFile, null)
            _group.value = null
            _lastNotice.value = null
        }
    }

    /** Names this computer for the other devices; kept for the next start. */
    fun setDeviceName(name: String) {
        val clean = name.trim().take(40).ifBlank { return }
        mainScope.launch {
            myName = clean
            prefs.edit().putString(KEY_NAME, clean).apply()
            session?.rename(clean)
        }
    }

    private fun formerSecrets(): List<String> =
        SecretVault.read(formerFile)?.split(',')?.filter { it.isNotBlank() }.orEmpty()

    private fun notice(text: String) {
        _lastNotice.value = text
        noticeJob?.cancel()
        noticeJob = mainScope.launch {
            kotlinx.coroutines.delay(NOTICE_MS)
            if (_lastNotice.value == text) _lastNotice.value = null
        }
    }

    /** Transfers this computer's current playback and queue to [deviceId]. */
    fun transferTo(deviceId: String) {
        mainScope.launch { session?.transferTo(deviceId) }
    }

    @OptIn(FlowPreview::class)
    private fun startSessionOnMain() {
        val g = _group.value ?: return
        stopSessionOnMain()
        val former = formerSecrets().mapNotNull(ConnectGroup::parse).filter { it != g }
        val inbox = ConnectSession.newInbox()
        val filter = buildJsonObject {
            put("kinds", JsonArray(listOf(JsonPrimitive(ConnectSession.KIND))))
            put("#t", JsonArray(ConnectSession.listenTags(g, inbox, former).map { JsonPrimitive(it) }))
            put("since", System.currentTimeMillis() / 1000 - 10)
        }
        val stateFlow = MutableStateFlow(ConnectView(myId, myName))
        val nameAtStart = myName
        val carried = took
        viewJob = mainScope.launch { stateFlow.collect { _view.value = it } }
        // Not while the add-on list couldn't be opened: what would be said is an empty list, not the person's.
        val sharingAddons = _syncAddons.value && !Addons.unreadable
        starting = mainScope.launch {
            // Key generation runs off the main thread; the session itself runs on mainScope (Dispatchers.Main).
            var addonMail: AddonMail? = null
            var relays: RelayPool? = null
            val made = withContext(Dispatchers.Default) {
                addonMail = if (sharingAddons) AddonMail(g.secret) else null
                val pool = RelayPool(Together.RELAYS, listOfNotNull(filter, addonMail?.filter()))
                relays = pool
                ConnectSession(
                    group = g,
                    myId = myId,
                    myName = nameAtStart,
                    form = "desktop",
                    player = DesktopConnectPlayer,
                    transport = pool,
                    view = stateFlow,
                    notice = { template, deviceName -> notice(Tr.f(template, deviceName)) },
                    scope = mainScope,
                    moved = { secret -> ConnectGroup.parse(secret)?.let { join(it, bring = false) } },
                    former = former,
                    took = carried,
                    inbox = inbox,
                )
            }
            session = made
            made.start()
            val mail = addonMail
            val pool = relays
            if (mail != null && pool != null) {
                addonsSync = AddonsSync(mail, myId, pool, DesktopAddonList, DesktopAddonSyncStore, mainScope, myName = { myName }).also { sync ->
                    sync.start()
                    addonQuestionJob = mainScope.launch {
                        // One of the person's own add-ons came here from another device: said, so one nobody here added is noticed.
                        launch {
                            sync.arrivals.collect { a ->
                                notice(if (a.from != null) Tr.f("New audio add-on from {0}: {1}", a.from, a.name) else Tr.f("New audio add-on: {0}", a.name))
                            }
                        }
                        sync.question.collect { _addonQuestion.value = it }
                    }
                }
            }
            if (myName != nameAtStart) made.rename(myName)
            watchJob = mainScope.launch {
                merge(
                    Player.queue.map { Unit },
                    Player.index.map { Unit },
                    Player.playing.map { Unit },
                    Player.wantsPlay.map { Unit },
                    Player.volume.map { Unit },
                    Player.shuffled.map { Unit },
                    Player.repeat.map { Unit },
                    Player.durationOf.map { Unit },
                    Player.seeks.map { Unit },
                    AppSettings.playback.map { Unit },
                ).debounce(150).collect {
                    session?.localChanged()
                }
            }
        }
    }

    private fun stopSessionOnMain(next: String? = null) {
        starting?.cancel(); starting = null
        watchJob?.cancel(); watchJob = null
        viewJob?.cancel(); viewJob = null
        addonsSync?.stop(); addonsSync = null
        addonQuestionJob?.cancel(); addonQuestionJob = null
        _addonQuestion.value = null
        session?.let { took = it.tookAt }
        session?.stop(next)
        session = null
        _view.value = null
    }
}

/** [Addons]' list as the devices share it. */
private object DesktopAddonList : SyncedAddonList {
    override fun shared() = Addons.shared()
    override val editedAt: Long get() = Addons.editedAt
    override val changes: Flow<Unit> = Addons.edits
    override suspend fun take(incoming: List<com.opentune.data.connect.SyncedAddon>) = Addons.take(incoming)
}

/** What this computer remembers about the add-on list it shares, beside Connect's own settings. */
internal object DesktopAddonSyncStore : AddonSyncStore {
    init { Addons.keptForOthers = { kept.count { it.addon.url != null } } }
    private val prefs by lazy { appContext.getSharedPreferences("connect_desktop", 0) }
    private val KEPT = kotlinx.serialization.builtins.ListSerializer(com.opentune.data.connect.KeptAddon.serializer())
    /**
     * What the sync knows of the list ([at], [settled] and the rest), kept by [SecretVault] beside the list
     * itself ([Addons]' sources.json): where the list lives only in memory (no keyring, and the person chose
     * not to save it), so does this. Kept in the plain settings, it outlived a list that didn't, and the
     * first add-on after a restart went out as the newest list, dropping the others' add-ons.
     */
    @kotlinx.serialization.Serializable
    data class SyncState(val at: Long = 0, val seenEdit: Long = 0, val settled: Boolean = false, val alone: Boolean = false, val aloneAt: Long = 0, val freshSaid: Set<String> = emptySet())
    private val stateFile get() = java.io.File(System.getProperty("user.home"), ".opentune/addons-sync.json")
    private fun state(): SyncState {
        SecretVault.read(stateFile)?.let { text -> return runCatching { com.opentune.data.connect.AddonMail.json.decodeFromString(SyncState.serializer(), text) }.getOrDefault(SyncState()) }
        // Once, from where a build before this one kept it, in the plain settings. Only where the list is on
        // disk: one kept in memory is gone after a restart, and so is what was known of it.
        val old = prefs.contains("addons_at") || prefs.contains("addons_settled")
        if (!old) return SyncState()
        val onDisk = SecretVault.mode.value == SecretVault.Mode.Keystore || SecretVault.mode.value == SecretVault.Mode.Unencrypted
        val migrated = if (onDisk) SyncState(prefs.getLong("addons_at", 0L), prefs.getLong("addons_seen_edit", 0L), prefs.getBoolean("addons_settled", false), prefs.getBoolean("addons_alone", false), prefs.getLong("addons_alone_at", 0L)) else SyncState()
        prefs.edit().remove("addons_at").remove("addons_seen_edit").remove("addons_settled").remove("addons_alone").remove("addons_alone_at").apply()
        save(migrated)
        return migrated
    }
    private fun save(s: SyncState) = SecretVault.write(stateFile, if (s == SyncState()) null else com.opentune.data.connect.AddonMail.json.encodeToString(SyncState.serializer(), s))

    override var at: Long
        get() = state().at
        set(value) { save(state().copy(at = value)) }
    override var seenEdit: Long
        get() = state().seenEdit
        set(value) { save(state().copy(seenEdit = value)) }
    override var settled: Boolean
        get() = state().settled
        set(value) { save(state().copy(settled = value)) }
    override var alone: Boolean
        get() = state().alone
        set(value) { save(state().copy(alone = value)) }
    override var aloneAt: Long
        get() = state().aloneAt
        set(value) { save(state().copy(aloneAt = value)) }
    override var freshSaid: Set<String>
        get() = state().freshSaid
        set(value) { save(state().copy(freshSaid = value)) }
    /**
     * Add-ons kept for the other devices hold their whole address, which can carry a token: sealed
     * by [SecretVault] beside the computer's own list, not in the plain settings file.
     */
    private val keptFile get() = java.io.File(System.getProperty("user.home"), ".opentune/addons-kept.json")

    override var kept: List<com.opentune.data.connect.KeptAddon>
        get() {
            // Once, from where a build before this one kept them in the clear.
            prefs.getString("addons_kept", null)?.let { old ->
                if (SecretVault.read(keptFile) == null) SecretVault.write(keptFile, old)
                prefs.edit().remove("addons_kept").apply()
            }
            return SecretVault.read(keptFile)?.let { text ->
                runCatching { com.opentune.data.connect.AddonMail.json.decodeFromString(KEPT, text) }.getOrNull()
            }.orEmpty()
        }
        set(value) { SecretVault.write(keptFile, if (value.isEmpty()) null else com.opentune.data.connect.AddonMail.json.encodeToString(KEPT, value)) }

    fun forget() {
        prefs.edit().apply {
            listOf("addons_taken_at", "addons_said", "addons_settled", "addons_at", "addons_seen_edit", "addons_alone", "addons_alone_at", "addons_kept").forEach { remove(it) }
        }.apply()
        SecretVault.write(keptFile, null)
        SecretVault.write(stateFile, null)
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
        val rawTrack = CTrack.of(cur)
        val track = if (rawTrack != null && rawTrack.length.isNullOrBlank()) {
            val (durId, durMs) = Player.durationOf.value
            val fallbackMs = if (durId == cur.videoId && durMs > 0L) durMs else Player.durationMs()
            if (fallbackMs > 0L) rawTrack.copy(length = formatLength(fallbackMs)) else rawTrack
        } else {
            rawTrack
        }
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

    private fun formatLength(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return if (h > 0L) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    }

    override fun play() = Player.play()
    override fun pause() = Player.pause()
    // As the buttons here: a guest in a Listen Together room asks the room's host instead.
    override fun next() = Player.next()
    override fun previous() = Player.previous()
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

    override fun moveQueued(from: Int, to: Int, id: String): Boolean {
        val q = Player.queue.value
        val cur = Player.index.value
        if (cur !in q.indices) return false
        val ytIndices = upcomingYouTubeIndices(q, cur)
        if (ytIndices.isEmpty()) return false
        val fromIdx = resolveUpcomingIndex(from, id) ?: return false
        val toIdx = ytIndices[to.coerceIn(ytIndices.indices)]
        Player.move(fromIdx, toIdx)
        return true
    }

    override fun load(queue: List<CTrack>, index: Int, pos: Long, playing: Boolean): Boolean {
        val songs = queue.filter { isYouTubeId(it.id) }.map(CTrack::toSong)
        if (songs.isEmpty()) return false
        val start = index.coerceIn(songs.indices)
        // Opened paused, not paused after: on the bit-perfect path the engine waits for the device,
        // and a pause before it exists would start the song over from 0:00.
        Player.playAll(songs, start, atMs = pos.coerceAtLeast(0L), paused = !playing)
        return true
    }

    private fun upcomingYouTubeIndices(q: List<com.opentune.data.model.Song>, cur: Int): List<Int> =
        ((cur + 1) until q.size).filter { isYouTubeId(q[it].videoId) }

    private fun resolveUpcomingIndex(at: Int, id: String): Int? {
        val q = Player.queue.value
        val cur = Player.index.value
        if (cur !in q.indices) return null
        val ytIndices = upcomingYouTubeIndices(q, cur)
        val direct = ytIndices.getOrNull(at)
        if (direct != null && q[direct].videoId == id) return direct
        return ytIndices.firstOrNull { q[it].videoId == id }
    }
}
