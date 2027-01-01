package com.opentune.data.connect

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import androidx.core.content.edit
import com.opentune.data.model.Song
import com.opentune.data.together.RelayPool
import com.opentune.data.together.Together
import com.opentune.i18n.Tr
import com.opentune.playback.PlayerConnection
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import com.opentune.playback.next
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Connect: this person's devices see what the others play, control it, and
 * hand playback between them, like Spotify Connect. It runs over the same
 * public Nostr relays as Listen Together, in a group of their own devices
 * that shares one secret (see [ConnectGroup]).
 *
 * The phone is in the group while the app's player is attached: open, or
 * in the background with the app still running. Closing the app leaves it.
 */
object Connect {
    /** What this device is to the others: "phone", or "watch" on the watch (see [init]). */
    private var form = "phone"

    private val main by lazy { CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate) }
    @Volatile private var prefs: SharedPreferences? = null
    private var connection: PlayerConnection? = null
    private var session: ConnectSession? = null
    private var watching: Job? = null

    private val _enabled = MutableStateFlow(true)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val _group = MutableStateFlow<ConnectGroup?>(null)
    val group: StateFlow<ConnectGroup?> = _group.asStateFlow()

    private val _accountSync = MutableStateFlow<Boolean?>(null)
    /**
     * Whether Connect may keep its key in the YouTube account (a private
     * playlist): null until the person has been asked, once, after signing
     * in. Nothing is read or written there before a yes.
     */
    val accountSync: StateFlow<Boolean?> = _accountSync.asStateFlow()

    private val _name = MutableStateFlow("")
    val deviceName: StateFlow<String> = _name.asStateFlow()

    private val _sendPicks = MutableStateFlow(false)
    /**
     * While this phone controls another device that plays, music started on its screens
     * (a song, an album, Play next, Add to queue) plays on that device instead of here.
     * Off unless the person turns it on in Your devices.
     */
    val sendPicks: StateFlow<Boolean> = _sendPicks.asStateFlow()

    private val _syncPodcasts = MutableStateFlow(false)
    val syncPodcasts: StateFlow<Boolean> = _syncPodcasts.asStateFlow()

    private val _syncPlays = MutableStateFlow(true)
    /**
     * The person's devices share their plays (see [PlayMail]), sealed with the group's key, so
     * Replay and Wrapped count the listening on each of them. On unless turned off in Your devices.
     */
    val syncPlays: StateFlow<Boolean> = _syncPlays.asStateFlow()

    private val _syncAddons = MutableStateFlow(false)
    /**
     * The person's devices share their audio add-on list (see [AddonMail]): which add-ons, their
     * order and their switches, sealed with the group's key. Off unless turned on in Your devices.
     */
    val syncAddons: StateFlow<Boolean> = _syncAddons.asStateFlow()

    private val _addonQuestion = MutableStateFlow<AddonSyncQuestion?>(null)
    /**
     * Set when this device starts sharing its add-ons and its list isn't the group's: the
     * person picks which to keep ([answerAddons]); nothing is shared or taken meanwhile.
     */
    val addonQuestion: StateFlow<AddonSyncQuestion?> = _addonQuestion.asStateFlow()
    private val _addonArrivals = kotlinx.coroutines.flow.MutableSharedFlow<AddonArrival>(extraBufferCapacity = 16)
    /** The person's own add-ons that came here from another device, to tell the listener. */
    val addonArrivals: kotlinx.coroutines.flow.SharedFlow<AddonArrival> = _addonArrivals

    private val _keepInBackground = MutableStateFlow(false)
    /**
     * While music plays here with the app closed, Connect keeps going, so the person's other
     * devices still see and control this one (a player connection and the relays' sockets,
     * until a while after the music stops). Off unless the person turns it on.
     */
    val keepInBackground: StateFlow<Boolean> = _keepInBackground.asStateFlow()

    private val _view = MutableStateFlow<ConnectView?>(null)
    /** The group as this device sees it; null while Connect isn't running. */
    val view: StateFlow<ConnectView?> = _view.asStateFlow()

    /** The other device whose playback this one shows and controls, if any. */
    val controlling: StateFlow<Device?> by lazy {
        _view.map { it?.controlling }.let { flow ->
            // Starts from what's known now: the copy is kept up on the main thread, so a first
            // read before that ran said "nobody" while the phone was playing.
            val out = MutableStateFlow(target())
            main.launch { flow.collect { out.value = it } }
            out.asStateFlow()
        }
    }

    /**
     * The device the buttons act on, read from the group as it is now. [controlling] is a
     * copy that follows a moment later: a press seen through it as "nobody" played here.
     */
    private fun target(): Device? = _view.value?.controlling

    private val _notices = MutableSharedFlow<String>(extraBufferCapacity = 8)
    /** Short messages for the UI to show, already translated. */
    val notices: SharedFlow<String> = _notices.asSharedFlow()

    lateinit var myId: String
        private set

    fun init(context: Context, form: String = "phone") {
        this.form = form
        val p = context.getSharedPreferences("connect", Context.MODE_PRIVATE)
        prefs = p
        myId = p.getString("device_id", null) ?: UUID.randomUUID().toString().replace("-", "").take(12).also { p.edit { putString("device_id", it) } }
        _enabled.value = p.getBoolean("enabled", true)
        // Asked for, never assumed ("account_sync" was a default-on switch before).
        _accountSync.value = if (p.contains("account_consent")) p.getBoolean("account_consent", false) else null
        _group.value = ConnectGroup.parse(sealedGet("secret"))
        _name.value = p.getString("name", null) ?: defaultName(context)
        _sendPicks.value = p.getBoolean("send_picks", false)
        _keepInBackground.value = p.getBoolean("keep_in_background", false)
        _syncPodcasts.value = _group.value != null && p.getBoolean("sync_podcasts", false)
        if (form == "phone") {
            podcastErasure = PodcastCleanupQueue(p, sealer, myId, Together.RELAYS) { urls ->
                RelayPool(urls, emptyList())
            }
        }
        _syncPlays.value = p.getBoolean("sync_plays", true)
        _syncAddons.value = p.getBoolean("sync_addons", false)
        rememberWatches()
        // A player attached before this was read (see restart): Connect starts now, with its group and invites.
        main.launch {
            if (connection != null) {
                restart()
                syncAccount()
            }
        }
    }

    /**
     * The group's secret, the former ones and the invite links, sealed with a key the phone's
     * keystore keeps (and out of backups): a backup, or someone reading the app's files, doesn't
     * carry them off. What a build before this kept in the clear is sealed on first read.
     */
    private val sealer by lazy { com.opentune.data.KeystoreSealer("opentune.connect.secrets") }

    /** What couldn't be sealed (the keystore failed) and the person hasn't let be kept in the clear: held until the app closes. */
    private val unsealed = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val _askUnsealed = MutableStateFlow(false)
    /**
     * The keystore couldn't seal the group's secret: whether to keep it unencrypted is the person's
     * to say ([keepUnsealed]). Until then, and if they say no, it's held only while the app runs.
     */
    val askUnsealed: StateFlow<Boolean> = _askUnsealed.asStateFlow()

    private fun sealedGet(key: String): String? {
        val p = prefs ?: return null
        unsealed[key]?.let { return it }
        p.getString("${key}_sealed", null)?.let { return runCatching { sealer.open(it) }.getOrNull() }
        val plain = p.getString(key, null) ?: return null
        sealedPut(key, plain)
        return plain
    }

    private fun sealedPut(key: String, value: String?) {
        val p = prefs ?: return
        val sealed = value?.let { runCatching { sealer.seal(it) }.getOrNull() }
        if (value != null && sealed == null) {
            // No keystore to seal with: kept in the clear only if the person said so; asked once.
            when (p.getString("unsealed_ok", null)) {
                "yes" -> { unsealed.remove(key); p.edit { remove("${key}_sealed"); putString(key, value) } }
                "no" -> { unsealed[key] = value; p.edit { remove(key); remove("${key}_sealed") } }
                // Not asked yet: held, and nothing older left on disk, sealed or not: after a restart, an
                // old secret there (one left because it got out, perhaps) would be taken up again.
                else -> { unsealed[key] = value; p.edit { remove(key); remove("${key}_sealed") }; _askUnsealed.value = true }
            }
            return
        }
        unsealed.remove(key)
        p.edit {
            remove(key)
            if (sealed != null) putString("${key}_sealed", sealed) else remove("${key}_sealed")
        }
    }

    /**
     * The person's answer to [askUnsealed]: [keep] saves what couldn't be sealed unencrypted, as
     * before; otherwise it's held only while the app runs, and devices are linked again next time.
     */
    fun keepUnsealed(keep: Boolean) {
        val p = prefs ?: return
        p.edit { putString("unsealed_ok", if (keep) "yes" else "no") }
        _askUnsealed.value = false
        val held = unsealed.toMap()
        p.edit {
            for ((key, value) in held) {
                remove("${key}_sealed")
                if (keep) putString(key, value) else remove(key)
            }
        }
        if (keep) unsealed.clear()
    }

    private fun defaultName(context: Context): String =
        runCatching { android.provider.Settings.Global.getString(context.contentResolver, "device_name") }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL}"

    // ---- The player ------------------------------------------------------------------------

    /** The app's screens' player, while they're open. */
    private var fromUi: PlayerConnection? = null
    /** The playback service's own, while music plays with the app closed (see PlaybackService). */
    private var fromService: PlayerConnection? = null
    private var accountWatch: Job? = null
    private var screenWatch: Job? = null

    /** The app's player, when its screens open; Connect runs with it. */
    fun attach(player: PlayerConnection) {
        fromUi = player
        use(fromUi ?: fromService)
    }

    /** The screens went away; Connect carries on with the service's player while music plays. */
    fun detach() {
        fromUi = null
        use(fromService)
    }

    /** The playback service's player while music plays (null once it stops): Connect keeps going with the app closed. */
    fun keepWith(player: PlayerConnection?) {
        fromService = player
        use(fromUi ?: fromService)
    }

    /** Runs with [player], or stops with none. Moving to another player keeps the session: the others see no change. */
    @OptIn(FlowPreview::class)
    private fun use(player: PlayerConnection?) {
        if (player === connection) return
        if (player == null) {
            watching?.cancel()
            watching = null
            stopSession()
            connection = null
            return
        }
        val had = connection != null && session != null
        connection = player
        watching?.cancel()
        // The player's changes go out a moment after they settle.
        watching = main.launch {
            merge(
                merge(
                    combine(player.currentSong, player.isPlaying, player.queue, player.upNext, player.volume) { _, _, _, _, _ -> Unit },
                    // A stall starting or ending too: other devices' clocks for this one stop and start with it.
                    combine(player.shuffleMode, player.repeatMode, player.audioFormat, com.opentune.data.NerdStats.playbackSource, player.isSounding) { _, _, _, _, _ -> Unit },
                    // The song's length once the player knows it (see snapshot), for others' seek bars.
                    player.durationOf.map { (id, ms) -> id to (ms > 0) }.distinctUntilChanged().map { },
                    combine(player.smartShuffleAvailable, com.opentune.data.settings.AppSettings.playback.map { it.autoplay }.distinctUntilChanged()) { _, _ -> Unit },
                ).debounce(300),
                // A seek goes out at once: held back with the rest, the other devices ran on from the old
                // place meanwhile, and a stall or a quality label changing kept putting it off.
                player.seeks,
            ).collect { session?.localChanged() }
        }
        if (!had) restart()
        // Back on screen: relays lost while it was off are reached at once, so the first press isn't held up.
        if (screenWatch == null) screenWatch = main.launch {
            com.opentune.playback.AppOnScreen.shown.collect { if (it) session?.wake() }
        }
        // Once signed in (at start, or later), the account's group is looked for.
        if (accountWatch == null) accountWatch = main.launch { com.opentune.data.account.AccountStore.signedIn.collect { if (it) syncAccount() } }
    }

    // ---- Settings --------------------------------------------------------------------------

    fun setEnabled(on: Boolean) {
        _enabled.value = on
        prefs?.edit { putBoolean("enabled", on) }
        restart()
    }

    fun setSyncPodcasts(on: Boolean) {
        if (_syncPodcasts.value == on || (on && _group.value == null)) return
        if (on) {
            _group.value?.let { group ->
                podcastCleanupJob?.cancel()
                podcastErasure?.forget(group.tag)
                podcastErasure?.parts(group.tag)?.forgetWaits()
            }
        } else retirePodcastParts()
        _syncPodcasts.value = on
        prefs?.edit { putBoolean("sync_podcasts", on) }
        restart()
    }

    fun setSyncPlays(on: Boolean) {
        if (_syncPlays.value == on) return
        _syncPlays.value = on
        prefs?.edit { putBoolean("sync_plays", on) }
        restart()
    }

    fun setSyncAddons(on: Boolean) {
        if (_syncAddons.value == on) return
        _syncAddons.value = on
        // Turned on again, the lists are compared again: the group's may have changed meanwhile. Turned off,
        // the add-ons held only for the other devices go too, and stop counting against the 20.
        prefs?.edit { putBoolean("sync_addons", on); forgetAddonSync() }
        restart()
    }

    /** The person's pick when [addonQuestion] asked. */
    fun answerAddons(choice: AddonSyncChoice) {
        _addonQuestion.value = null
        addonsSync?.answer(choice)
    }

    private fun android.content.SharedPreferences.Editor.forgetAddonSync() {
        listOf("addons_taken_at", "addons_said", "addons_settled", "addons_at", "addons_seen_edit", "addons_alone", "addons_alone_at", "addons_kept", "addons_fresh_said", "addons_fresh_seen").forEach(::remove)
    }

    fun setDeviceName(name: String) {
        val clean = name.trim().take(40).ifBlank { return }
        _name.value = clean
        prefs?.edit { putString("name", clean) }
        session?.rename(clean)
    }

    fun setSendPicks(on: Boolean) {
        _sendPicks.value = on
        prefs?.edit { putBoolean("send_picks", on) }
    }

    fun setKeepInBackground(on: Boolean) {
        _keepInBackground.value = on
        prefs?.edit { putBoolean("keep_in_background", on) }
    }

    fun setAccountSync(on: Boolean) {
        _accountSync.value = on
        prefs?.edit { putBoolean("account_consent", on) }
        // The account's door opens, or closes, with it.
        restart()
        if (on) syncAccount()
    }

    /**
     * With account sync on and signed in: joins the group the account keeps the invite
     * of, by knocking at its door (a device of the group lets this one in once the person
     * says so there), or keeps this device's group's invite there when the account has none
     * yet. [push] puts this device's group there even when the account has one (a new secret
     * after "Disconnect all").
     *
     * A secret kept there from before invites (`v1`, which a device not updated yet writes back)
     * is joined only by a device in no group yet; a device in another group stays in its own,
     * and the account gets this one's invite again. Where it was this group's own secret, the
     * secret is changed once every device here is new enough ([secretSeen]).
     */
    fun syncAccount(push: Boolean = false) {
        if (_accountSync.value != true || !com.opentune.data.account.AccountStore.signedIn.value) return
        main.launch {
            // The groups the account names as left, as read this time: whether this device leaves one is told
            // from them, not from what other devices said.
            var readLeft: List<String> = emptyList()
            runCatching {
                kotlinx.coroutines.withContext(Dispatchers.IO) {
                    val read = ConnectAccountSync.read()
                    readLeft = (read as? ConnectAccountSync.Kept.Invite)?.left.orEmpty().toList()
                    // Which of the account's invites the group uses never goes down: a device that just
                    // joined (by a link, at 0) takes the group's, rather than putting an old one back.
                    (read as? ConnectAccountSync.Kept.Invite)?.let { k ->
                        val epoch = k.invite.accountEpoch ?: 0
                        val mine = _group.value
                        if (mine != null && epoch > accountEpoch && ConnectInvite.forAccount(mine, epoch) == k.invite) {
                            kotlinx.coroutines.withContext(Dispatchers.Main) { setAccountEpoch(epoch) }
                        }
                    }
                    (read as? ConnectAccountSync.Kept.Invite)?.left?.let(::noteLeft)
                    when (val kept = if (push) null else read) {
                        null -> { ensureGroupOff().takeIf { it.tag !in leftTags() }?.let { ConnectAccountSync.write(it, accountEpoch, leftTags()) }; null }
                        is ConnectAccountSync.Kept.Secret -> {
                            val step = ConnectAccountSync.afterOldSecret(ensureGroupOff(), kept.group)
                            // Kept for that group only: once this device is in another, it's nothing to change.
                            if (step.seen) prefs?.edit { putString("secret_seen_tag", kept.group.tag); remove("secret_seen") }
                            // A group left because its secret got out doesn't go back in: this device waits for the others' invite.
                            if (step.write.tag !in leftTags()) ConnectAccountSync.write(step.write, accountEpoch, leftTags())
                            null
                        }
                        is ConnectAccountSync.Kept.Invite -> {
                            val mine = _group.value
                            val epoch = kept.invite.accountEpoch ?: 0
                            // The invite of a group left because its secret got out (written by a device of it
                            // that missed the change): not knocked at. This device's own goes back, unless its
                            // group was left too (then it waits for the invite of the group the others went to).
                            if (kept.group != null && kept.group in leftTags()) {
                                if (mine != null && mine.tag !in leftTags()) ConnectAccountSync.write(mine, accountEpoch, leftTags())
                                return@withContext null
                            }
                            if (mine != null && ConnectInvite.forAccount(mine, epoch) == kept.invite) {
                                // An older invite of this group's, put back by a device that missed the change
                                // (it may be the one that got out): the newer one goes back.
                                if (epoch < accountEpoch) ConnectAccountSync.write(mine, accountEpoch, leftTags())
                                null
                            }
                            // Nobody letting it in (the others asleep) leaves this device as it is, to knock next time.
                            // Let in, it takes the group's invite number with the group.
                            else knocking(kept.invite)?.group?.also { prefs?.edit { putInt("account_epoch", epoch) } }
                        }
                    }
                }
            }.onSuccess { kept ->
                if (kept == null || kept == _group.value) return@onSuccess
                // Away from a group left because its secret got out: nothing is said under it (whoever has
                // that secret would hear where everyone went), and it isn't listened to any more.
                // This group, or one it came from (where someone with a leaked secret may have moved it to a
                // group of their own): the devices there aren't brought along, and nothing goes back.
                val leaving = cameFromLeft(readLeft + leftTags())
                join(kept, bring = !leaving, remember = !leaving)
            }
                .onFailure { com.opentune.data.DebugLog.w("Connect", "account sync: ${it.message}") }
        }
    }

    // ---- Invites -------------------------------------------------------------------------------

    /**
     * Whether this device lets others in (the phone app says so: it has the screens to ask the
     * person). A TV or a watch doesn't answer knocks: nobody would be asked.
     */
    @Volatile var answersKnocks = false
        set(value) { field = value; main.launch { restart() } }

    private val _knockRequests = MutableStateFlow<List<KnockRequest>>(emptyList())
    /** Devices knocking at this one's doors, waiting for the person to let them in. */
    val knockRequests: StateFlow<List<KnockRequest>> = _knockRequests.asStateFlow()

    private val _offers = MutableStateFlow<List<KnockOffer>>(emptyList())
    /** While this device knocks: the devices offering to let it in, with the code each shows. */
    val offers: StateFlow<List<KnockOffer>> = _offers.asStateFlow()

    private fun asked(request: KnockRequest) {
        val decide = KnockRequest(request.id, request.name, request.code) { yes ->
            _knockRequests.value = _knockRequests.value.filterNot { it.id == request.id }
            request.decide(yes)
        }
        _knockRequests.value = _knockRequests.value.filterNot { it.id == request.id } + decide
        // Gone unanswered with the offer.
        main.launch {
            kotlinx.coroutines.delay(ConnectDoors.KEPT_MS)
            _knockRequests.value = _knockRequests.value.filterNot { it.id == request.id }
        }
    }

    /**
     * Whether the last knock heard that its link leads to a group the device that made it is no
     * longer in (the group's secret changed since): a new link is needed, rather than another try.
     */
    @Volatile var lastLinkOutdated = false
        private set

    /** Knocks at [invite]'s door, the codes offered shown meanwhile ([offers]). */
    private suspend fun knocking(invite: ConnectInvite): Joined? = try {
        lastLinkOutdated = false
        ConnectDoor.knock(invite, _name.value, outdated = { lastLinkOutdated = true }) { offer -> _offers.value = _offers.value + offer }
            // The groups the device letting this one in knows were left: nothing is said under them on the way in.
            ?.also { noteHeard(it.left) }
    } finally {
        _offers.value = emptyList()
    }

    /** Which of the account's invites this group uses (see [ConnectInvite.forAccount]): a new one after [newAccountInvite]. */
    private val accountEpoch: Int get() = prefs?.getInt("account_epoch", 0) ?: 0

    private fun setAccountEpoch(epoch: Int) {
        prefs?.edit { putInt("account_epoch", epoch) }
        restart()
    }

    /**
     * A new invite in the account, for when the old one may have got out: devices that find
     * the account's playlist from now on knock at the new one's door. The devices in stay in.
     */
    fun newAccountInvite() {
        main.launch {
            // Past the account's too: on a device that missed an earlier change, its own number + 1 could
            // be the account's, and the "new" invite would be the same one.
            val kept = runCatching { kotlinx.coroutines.withContext(Dispatchers.IO) { ConnectAccountSync.read() } }.getOrNull()
            val there = (kept as? ConnectAccountSync.Kept.Invite)?.invite?.accountEpoch ?: 0
            setAccountEpoch(maxOf(accountEpoch, there) + 1)
            syncAccount(push = true)
        }
    }

    /** The invite links this device made, and the door they're answered at. */
    private val invites by lazy {
        InviteLinks(
            group = { _group.value }, myName = { _name.value }, enabled = { _enabled.value && answersKnocks }, joined = ::joinedNotice,
            saved = sealedGet("invites"), save = { text -> sealedPut("invites", text) }, ask = ::asked, left = ::heedLeft,
        )
    }

    /**
     * A link for another device to join this one's devices, made now: it lets one device in,
     * within an hour, once the person lets it in here. The group (made now if there's none)
     * isn't in it, so a chat that keeps the link can't read what the devices say.
     */
    fun newInvite(): ConnectInvite {
        ensureGroup()
        return invites.create()
    }

    /**
     * Joins the devices behind [invite]: knocks until one of them lets this device in (the
     * codes to check are in [offers] meanwhile). This device's own devices come along, as with
     * a scanned code. Who let it in, or null.
     */
    suspend fun join(invite: ConnectInvite): Joined? {
        val joined = knocking(invite) ?: return null
        // Refused (a group left because its secret got out): not joined, and not said to be.
        if (kotlinx.coroutines.withContext(Dispatchers.Main) { pair(joined.group, joined.left) }) return joined
        lastLinkOutdated = true
        return null
    }

    private fun joinedNotice(knock: Knock) {
        com.opentune.data.Pills.info(Tr.f("{0} is one of your devices now", knock.name.ifBlank { Tr.t("A new device") }))
    }

    /**
     * Adds a watch whose pairing code was scanned: sends it this device's
     * group (made now if there is none), and the YouTube Music session too
     * when [withAccount]. The watch's name once it answers, or null.
     */
    suspend fun addWatch(code: WatchCode, withAccount: Boolean): String? {
        val group = kotlinx.coroutines.withContext(Dispatchers.Main) { ensureGroup() }
        val cookie = if (withAccount) com.opentune.data.innertube.Innertube.cookie?.takeIf { com.opentune.data.account.AccountStore.signedIn.value } else null
        return WatchPairing.send(code, WatchOffer(group.encoded, cookie, _name.value, heedLeft().takeLast(ConnectSession.MAX_LEFT)))
    }

    /** The watch's side of [addWatch]: joins the group it was sent, and signs in with the session if one came. */
    fun accept(offer: WatchOffer) {
        noteHeard(offer.left)
        ConnectGroup.parse(offer.group)?.let { join(it, bring = false, knownLeft = offer.left) }
        offer.cookie?.let { com.opentune.data.account.AccountStore.signIn(it) }
    }

    /** Leaves the group altogether: this device forgets it, and is in no group until paired again. */
    fun leave() {
        retirePodcastParts()
        prefs?.edit { remove("heard_left"); remove("moved_from") }
        stopSession()
        _group.value = null
        _syncPodcasts.value = false
        prefs?.edit { remove("sync_podcasts") }
        sealedPut("secret", null); sealedPut("former", null)
        resumePodcastCleanup()
    }

    /** [ensureGroup] from a background thread: the group is made, its restart left to the main one. */
    private suspend fun ensureGroupOff(): ConnectGroup =
        _group.value ?: kotlinx.coroutines.withContext(Dispatchers.Main) { ensureGroup() }

    /** The group, made now if this device has none yet. */
    fun ensureGroup(): ConnectGroup = _group.value ?: ConnectGroup.generate().also { join(it) }

    /**
     * Makes this device one of [group]'s. With [bring], the devices of its
     * old group come along: pairing only ever adds devices, it never leaves
     * some behind.
     */
    /**
     * [followed]: another device said where it went, and this one follows. [knownLeft]: groups the device
     * letting this one in named as left, heeded at once (see [cameFromLeft]).
     */
    fun join(group: ConnectGroup, bring: Boolean = true, remember: Boolean = true, followed: Boolean = false, knownLeft: Collection<String> = emptyList()) {
        if (group == _group.value) return
        // A group left because its secret got out (an old link, or a device that missed the change): never again.
        if (group.tag in leftTags()) return com.opentune.data.DebugLog.w("Connect", "not joining a group left because its secret got out")
        val old = _group.value
        // Coming from a group known to be left, now or where it first followed others from (a holder of the
        // leaked secret can move a device on to groups of their own with a "follow me"): nothing of the old
        // ones is brought or kept.
        // What is heeded before this join changes it: the heard tags are dropped below, so the former groups they name are too.
        val heeded = heedLeft() + knownLeft
        val tainted = cameFromLeft(heeded)
        val bring = bring && !tainted
        val remember = remember && !tainted
        // Followed there: where it first followed others from is remembered, however many times it follows
        // on, for when that group turns out to have been left. Joined on purpose, it goes with the groups
        // reached by following, while they're kept as former ones; once they aren't, it's behind it.
        val origin = when {
            followed && old != null -> movedFrom() ?: old.tag
            remember -> movedFrom()
            else -> null
        }
        prefs?.edit {
            if (origin == null) remove("moved_from") else putString("moved_from", origin)
            // What was heard in the old group stays behind: only what the device letting this one in named comes along.
            putString("heard_left", LeftGroups.onJoin(knownLeft, leftTags(), group.tag, origin, heeded).joinToString(","))
        }
        retirePodcastParts()
        _group.value = group
        // A new Connect group must get fresh consent before it can see private feeds.
        if (_syncPodcasts.value) com.opentune.data.Pills.info(Tr.t("Podcast sharing is off in the new group. Turn it on again under Your devices."))
        _syncPodcasts.value = false
        // The old group is listened to for a while longer, for its devices that were off just now.
        val former = if (remember) LeftGroups.formerKept((listOfNotNull(old?.encoded) + formerSecrets()).filter { it != group.encoded }.distinct(), heeded) { ConnectGroup.parse(it)?.tag }.take(MAX_FORMER) else emptyList()
        prefs?.edit { remove("sync_podcasts") }
        sealedPut("secret", group.encoded); sealedPut("former", former.joinToString(","))
        prefs?.edit { forgetAddonSync() }
        // The old group's devices are told where this one went only once the new session hears another
        // device there (ConnectSession's bring): that one may know the old group was left because its
        // secret got out, and then nothing is said under it. Not remembered, it isn't listened to at all.
        bringOld = bring && remember && old != null
        if (bring) session?.let { took = it.tookAt; it.stop(); session = null }
        restart()
    }

    /** [join] asked for the old group's devices to come along: taken by the next session started. */
    @Volatile private var bringOld = false

    private const val MAX_FORMER = 3
    /** How often a held remote key repeats through Connect. */
    private const val HELD_EVERY_MS = 150L

    private fun formerSecrets(): List<String> = sealedGet("former")?.split(',')?.filter { it.isNotBlank() }.orEmpty()

    /** Pairing with another device's code: its group, with this one's devices brought along and kept in the account. */
    fun pair(group: ConnectGroup, knownLeft: Collection<String> = emptyList()): Boolean {
        join(group, knownLeft = knownLeft)
        if (_group.value != group) return false
        syncAccount(push = true)
        return true
    }

    /**
     * Whether this device's code to scan is an invite rather than the group's secret: once a group was left
     * because its secret got out. A device still in that group, too old to know, would scan the secret and
     * tell the old group where the new one is; an invite it can't use, and a new one knocks.
     */
    val pairsByInvite: Boolean get() = heedLeft().isNotEmpty()

    /**
     * The invite the code to scan shows ([pairsByInvite]): the same one while it can still let a device in
     * and is young enough, so opening the screen again doesn't push out a link sent meanwhile.
     */
    fun codeInvite(): ConnectInvite {
        val now = System.currentTimeMillis()
        codeInvite?.takeIf { (it, at) -> now - at < CODE_INVITE_MS && invites.open(it) && _group.value?.let { g -> it.leadsTo(g) } == true }?.let { return it.first }
        return newInvite().also { codeInvite = it to now }
    }
    private var codeInvite: Pair<ConnectInvite, Long>? = null
    /** How long the code's invite is shown before another: well within the hour an invite lasts. */
    private const val CODE_INVITE_MS = 30 * 60_000L

    /** The tags of groups left because their secret got out, as the account named them (newest last). */
    private fun leftTags(): List<String> = prefs?.getString("left_tags", null)?.split(',')?.filter { it.isNotBlank() }.orEmpty()

    /** The group this device first followed others out of, to get where it is: none once it joined one on purpose. */
    private fun movedFrom(): String? = prefs?.getString("moved_from", null)?.ifBlank { null }

    /**
     * Whether this device's group, or the one it first followed others out of to get here, is among [left].
     * Former groups among them aren't: the session tells those nothing anyway.
     */
    private fun cameFromLeft(left: Collection<String>): Boolean = listOfNotNull(_group.value?.tag, movedFrom()).any { it in left }

    /** Groups other devices said were left ([Presence.left], or the answer letting this device in): see [LeftGroups]. */
    private fun heardTags(): List<String> = prefs?.getString("heard_left", null)?.split(',')?.filter { it.isNotBlank() }.orEmpty()

    private fun noteHeard(tags: Collection<String>) {
        if (tags.isEmpty()) return
        val all = LeftGroups.heard(heardTags(), tags, leftTags())
        if (all != heardTags()) prefs?.edit { putString("heard_left", all.joinToString(",")) }
    }

    /** Every group known to be left, to heed and say: what others said first, the account's and this device's own last. */
    private fun heedLeft(): List<String> = LeftGroups.heed(heardTags(), leftTags())

    /** Groups the account names as left ([ConnectAccountSync.Kept.Invite.left]), kept here to write back with the invite. */
    private fun noteLeft(tags: Collection<String>) {
        val all = (leftTags() + tags).distinct().takeLast(ConnectAccountSync.MAX_LEFT)
        if (all == leftTags()) return
        prefs?.edit {
            putString("left_tags", all.joinToString(","))
            // This device's group was left (another device changed the secret): it follows, and doesn't change it too.
            if (prefs?.getString("secret_seen_tag", null) in all) remove("secret_seen_tag")
        }
        // A former group among them isn't listened to again (from the next session on): nothing more goes there.
        val former = formerSecrets()
        val kept = former.filter { s -> ConnectGroup.parse(s)?.tag?.let { it !in all } != false }
        if (kept != former) sealedPut("former", kept.joinToString(","))
    }

    /** A new secret: every other device falls out until it's added again. */
    fun disconnectAll(): ConnectGroup {
        val fresh = ConnectGroup.generate()
        prefs?.edit { remove("heard_left"); remove("moved_from") }
        // Nobody is told where it went: the devices left behind stay out.
        join(fresh, bring = false, remember = false)
        syncAccount(push = true)
        return fresh
    }

    // ---- Acting on the device playing --------------------------------------------------------

    /**
     * The player's play/pause, next, previous and seek, sent to the other
     * device when it's the one playing. True when it went there, so the
     * caller does nothing here.
     */
    fun togglePlayPause(): Boolean {
        val target = target() ?: return false
        // By what it's meant to do: one stalled to load is playing, and Pause pauses it.
        return session?.intercept(if (target.state?.meant == true) "pause" else "play") ?: false
    }
    fun skipNext(): Boolean = session?.intercept("next") ?: false

    /**
     * What's started here while another device plays goes there: [songs]
     * from [index]. Songs only this phone can play (its own files) stay out;
     * false when the one to start is such a song, or no other device plays.
     */
    fun playOnRemote(songs: List<com.opentune.data.model.Song>, index: Int): Boolean {
        val target = target() ?: return false
        val start = songs.getOrNull(index)?.let(CTrack::of) ?: return false
        // From the song started on, as a hand-over sends it (see ConnectSession.playOn).
        val after = songs.asSequence().drop(index + 1).mapNotNull(CTrack::of).take(ConnectMsg.MAX_QUEUE - 1).toList()
        session?.playOn(target.id, listOf(start) + after, 0) ?: return false
        return true
    }
    /** "Play next" while another device plays: there. */
    fun playNextOnRemote(songs: List<com.opentune.data.model.Song>): Boolean {
        val target = target() ?: return false
        val tracks = songs.mapNotNull(CTrack::of).ifEmpty { return false }
        val live = session ?: return false
        queueBatches(tracks, ConnectMsg.MAX_QUEUE, next = true).forEach { live.playNextOn(target.id, it) }
        return true
    }
    /** "Add to queue" while another device plays: there. */
    fun addToQueueOnRemote(songs: List<com.opentune.data.model.Song>): Boolean {
        val target = target() ?: return false
        val tracks = songs.mapNotNull(CTrack::of).ifEmpty { return false }
        val live = session ?: return false
        queueBatches(tracks, ConnectMsg.MAX_QUEUE, next = false).forEach { live.addToQueueOn(target.id, it) }
        return true
    }
    /** Plays entry [at] ([track]) of the Up Next on the device playing elsewhere. */
    fun playQueued(at: Int, track: CTrack): Boolean {
        val target = target() ?: return false
        session?.jumpOn(target.id, at, track) ?: return false
        return true
    }
    /** Moves entry [from] ([track]) of the Up Next on the device playing elsewhere to place [to]. */
    fun moveQueued(from: Int, track: CTrack, to: Int): Boolean {
        val target = target() ?: return false
        session?.moveOn(target.id, from, to, track) ?: return false
        return true
    }
    /** Takes entry [at] ([track]) out of the Up Next on the device playing elsewhere. */
    fun removeQueued(at: Int, track: CTrack): Boolean {
        val target = target() ?: return false
        session?.removeOn(target.id, at, track) ?: return false
        return true
    }
    fun skipPrevious(): Boolean = session?.intercept("previous") ?: false
    fun seekTo(positionMs: Long): Boolean = session?.intercept("seek", pos = positionMs) ?: false
    fun setVolume(value: Float): Boolean = session?.intercept("volume", value = value) ?: false
    /**
     * The shuffle button for the device playing elsewhere: off, shuffle, then
     * smart shuffle where it can, then off. The mode it goes to, or null when
     * no other device is playing.
     */
    fun cycleShuffle(): com.opentune.playback.ShuffleMode? {
        val target = target() ?: return null
        val s = target.state
        val from = when {
            s?.smart == true -> com.opentune.playback.ShuffleMode.SMART
            s?.shuffle == true -> com.opentune.playback.ShuffleMode.ON
            else -> com.opentune.playback.ShuffleMode.OFF
        }
        val next = from.next(s?.canSmart == true)
        session?.intercept(
            "shuffle",
            value = if (next == com.opentune.playback.ShuffleMode.OFF) 0f else 1f,
            mode = if (next == com.opentune.playback.ShuffleMode.SMART) "smart" else null,
        ) ?: return null
        return next
    }
    /** Shuffle on or off on the device playing elsewhere (smart shuffle goes off too). */
    fun toggleShuffle(): Boolean {
        val target = target() ?: return false
        return session?.intercept("shuffle", value = if (target.state?.shuffle == true) 0f else 1f) ?: false
    }
    /** Autoplay on or off on the device playing elsewhere; false when none is (or it has no autoplay to say). */
    fun toggleAutoplay(): Boolean {
        val target = target() ?: return false
        val on = target.state?.autoplay ?: return false
        return session?.intercept("autoplay", value = if (on) 0f else 1f) ?: false
    }
    /** Off, all, one, as this player's own repeat button goes, on the device playing elsewhere. */
    fun cycleRepeat(): Boolean {
        val target = target() ?: return false
        val next = when (target.state?.repeat) { "off" -> "all"; "all" -> "one"; else -> "off" }
        return session?.intercept("repeat", mode = next) ?: false
    }

    /** How the music sounds here, in the player's words ("Lossless · 16-bit/44.1 kHz"); set by the app. */
    @Volatile var qualityLabel: () -> String? = { null }

    // ---- Remote control through Connect ------------------------------------------------------

    /**
     * On a TV, where remote-control keys and text sent through Connect go (its own remote's
     * input). Called on the main thread. Null elsewhere, and those are then refused.
     */
    @Volatile var remoteInput: ((com.opentune.data.remote.RemoteMessage) -> Unit)? = null

    private fun takeRemote(action: String, word: String): Boolean {
        val input = remoteInput ?: return false
        val message = when (action) {
            ConnectSession.REMOTE_KEY -> {
                val key = runCatching { com.opentune.data.remote.RemoteKey.valueOf(word.removeSuffix(":r")) }.getOrNull() ?: return false
                com.opentune.data.remote.RemoteMessage.Key(key, repeat = word.endsWith(":r"))
            }
            ConnectSession.REMOTE_TEXT -> com.opentune.data.remote.RemoteMessage.Text(word.take(ConnectSession.REMOTE_TEXT_MAX))
            else -> return false
        }
        input(message)
        return true
    }

    private var lastHeld = 0L

    /**
     * A remote-control key for the TV [deviceId], through Connect: from anywhere, a moment slower
     * than the remote on the same Wi-Fi. A held key's repeats go a few times a second at most,
     * which relays take without dropping any.
     */
    fun sendRemoteKey(deviceId: String, key: com.opentune.data.remote.RemoteKey, repeat: Boolean = false) {
        val now = System.currentTimeMillis()
        if (repeat && now - lastHeld < HELD_EVERY_MS) return
        if (repeat) lastHeld = now
        session?.remoteTo(deviceId, ConnectSession.REMOTE_KEY, key.name + if (repeat) ":r" else "")
    }

    /** Text typed on this phone for the TV [deviceId]'s search box, through Connect. */
    fun sendRemoteText(deviceId: String, text: String) {
        val t = text.take(ConnectSession.REMOTE_TEXT_MAX).ifEmpty { return }
        session?.remoteTo(deviceId, ConnectSession.REMOTE_TEXT, t)
    }

    /** Moves playback to [deviceId]; this device's own id brings it here. */
    fun transferTo(deviceId: String) = session?.transferTo(deviceId)

    // ---- Send my settings ------------------------------------------------------------------

    /** How a device answered settings sent to it. */
    enum class SettingsAnswer { APPLIED, DECLINED, UNSUPPORTED, NO_ANSWER }

    private val _sendingSettings = MutableStateFlow<Set<String>>(emptySet())
    /** The devices settings were sent to that haven't answered yet. */
    val sendingSettings: StateFlow<Set<String>> = _sendingSettings.asStateFlow()
    private val settingsWaits = HashMap<String, (SettingsAnswer) -> Unit>()

    /**
     * Sends this phone's settings (see [SharedSettings]) to [deviceId], a computer or the web
     * player, whose person is asked there. [onAnswer] is called once, on the main thread, with
     * its answer; [SettingsAnswer.NO_ANSWER] after a minute without one, which is no error: they
     * may not have decided yet. False when Connect isn't running, or it was sent there already
     * and is still waiting.
     */
    fun sendSettings(deviceId: String, onAnswer: (SettingsAnswer) -> Unit): Boolean {
        val s = session ?: return false
        if (deviceId in settingsWaits) return false
        settingsWaits[deviceId] = onAnswer
        _sendingSettings.value = _sendingSettings.value + deviceId
        val doc = SharedSettings.document(com.opentune.data.settings.AppSettings.state.value)
        s.sendSettings(deviceId, doc) { ack ->
            settingsAnswered(deviceId, when {
                ack.ok -> SettingsAnswer.APPLIED
                ack.reason == ConnectSession.DECLINED -> SettingsAnswer.DECLINED
                ack.reason == ConnectSession.TIMEOUT -> SettingsAnswer.NO_ANSWER
                else -> SettingsAnswer.UNSUPPORTED
            })
        }
        return true
    }

    private fun settingsAnswered(deviceId: String, answer: SettingsAnswer) {
        val onAnswer = settingsWaits.remove(deviceId) ?: return
        _sendingSettings.value = _sendingSettings.value - deviceId
        onAnswer(answer)
    }

    // ---- Running ---------------------------------------------------------------------------

    private fun restart() {
        // Nothing read yet: the invites would be taken as none, and saved over. [init] starts it.
        if (prefs == null) return
        stopSession()
        invites.reopen()
        resumePodcastCleanup()
        val group = _group.value ?: return
        val player = connection ?: return
        if (!_enabled.value) return
        val left = leftTags()
        val former = formerSecrets().mapNotNull(ConnectGroup::parse).filter { it != group && it.tag !in left }
        val inbox = ConnectSession.newInbox()
        val filter = buildJsonObject {
            put("kinds", JsonArray(listOf(JsonPrimitive(ConnectSession.KIND))))
            put("#t", JsonArray(ConnectSession.listenTags(group, inbox, former).map { JsonPrimitive(it) }))
            put("since", System.currentTimeMillis() / 1000 - 10)
        }
        val view = MutableStateFlow(ConnectView(myId, _name.value))
        val startedAt = System.currentTimeMillis()
        main.launch {
            launch { kotlinx.coroutines.delay(SETTLE_MS + 1_000); secretSeen(view.value, startedAt, group) }
            view.collect { _view.value = it; secretSeen(it, startedAt, group) }
        }.also { viewJob = it }
        val name = _name.value
        val carried = took
        val bringing = bringOld
        bringOld = false
        starting = main.launch {
            // The keys are made off the main thread: the first one builds an elliptic-curve table,
            // seconds on a watch, and the app stood still meanwhile (the menu froze as it opened).
            // A watch keeps no history of its own to count.
            val sharing = _syncPlays.value && form != "watch"
            val podcasts = _syncPodcasts.value && form == "phone"
            val cleanup = if (podcasts) podcastErasure?.parts(group.tag) else null
            val addonSharing = _syncAddons.value && form != "watch"
            // With account sync on, the account's door is listened at on the same connections.
            // Only where someone can be asked to let a device in.
            val accountDoor = if (_accountSync.value == true && answersKnocks) ConnectInvite.forAccount(group, accountEpoch) else null
            val (mail, pool, made, podcastMail) = withContext(Dispatchers.Default) {
                // The watches' mailbox rides on the same relay connections, under a filter of its own,
                // as do the plays the devices share.
                val mail = WatchMail(group.secret)
                val plays = if (sharing) PlayMail(group.secret) else null
                playMail = plays
                val podcastMail = if (podcasts) PodcastMail(group.secret) else null
                val addons = if (addonSharing) AddonMail(group.secret) else null
                addonMail = addons
                val pool = RelayPool(Together.CONNECT_RELAYS, listOfNotNull(filter, mail.filter(), plays?.filter(), podcastMail?.filter(), addons?.filter(), accountDoor?.let { ConnectDoor.filter(listOf(it.tag)) }), spread = group.tag,
                    // Open all day, screen off too, on every relay: checked every 8 seconds, as in a listening
                    // room, they kept the phone's radio awake. Back on screen they're checked at once (wake).
                    pingS = 30)
                val made = ConnectSession(
                    group, myId, name, form, ConnectionConnectPlayer { connection ?: player }, pool, view,
                    { template, name -> _notices.tryEmit(Tr.f(template, name)) }, main,
                    moved = { secret -> ConnectGroup.parse(secret)?.let { main.launch { join(it, bring = false, followed = true) } } },
                    former = former,
                    took = carried,
                    remoteInput = ::takeRemote,
                    metered = { com.opentune.data.settings.AppSettings.onMeteredNetwork() },
                    inbox = inbox,
                    secretSeen = { prefs?.getString("secret_seen_tag", null) == group.tag },
                    left = ::heedLeft,
                    heardLeft = ::noteHeard,
                    bring = bringing,
                )
                SessionParts(mail, pool, made, podcastMail)
            }
            val jobs = mailScope()
            val box = WatchMailbox(mail, myId, isWatch = form == "watch", pool, mailStore(), jobs, takeRequests)
            mailbox = box
            box.start()
            playMail?.let { plays ->
                playsSync = PlaysSync(plays, myId, pool, PrefsPlaysStore(prefs ?: error("Connect not initialised"), group.tag), jobs).also { it.start() }
            }
            podcastMail?.let {
                podcastSync = PodcastSync(it, myId, pool, cleanup = cleanup, metered = { com.opentune.data.settings.AppSettings.onMeteredNetwork() }, ready = {
                    // Read after the opening, which this session doesn't wait for.
                    com.opentune.data.podcasts.Podcasts.loaded.first { read -> read }
                }).also { sync -> sync.start(jobs) }
            }
            addonMail?.let { addons ->
                addonsSync = AddonsSync(addons, myId, pool, com.opentune.data.addons.AddonSyncList(), PrefsAddonSyncStore(prefs ?: error("Connect not initialised")), mailJobs ?: mailScope(),
                    myName = { _name.value }).also { sync ->
                    sync.start()
                    main.launch {
                        launch { sync.arrivals.collect { _addonArrivals.emit(it) } }
                        sync.question.collect { _addonQuestion.value = it }
                    }.also { addonQuestionJob = it }
                }
            }
            main.launch { box.waiting.collect { _waiting.value = it } }.also { waitingJob = it }
            accountDoorJob = accountDoor?.let { door ->
                ConnectDoors(pool, { listOf(door) }, { _group.value }, { _name.value }, ask = { _, request -> asked(request) }, left = ::heedLeft, letIn = { _, knock -> joinedNotice(knock) })
                    .start(jobs)
            }
            session = made.also { it.start() }
        }
    }

    /** The network changed under the app (a watch taking Wi-Fi to download): relays lost are reached again at once. */
    fun wake() { session?.wake() }

    /** A session being made (its keys, off the main thread); stopping cancels it. */
    private var starting: Job? = null

    private var viewJob: Job? = null

    /** Devices heard this run that don't know invites with a code (see [ConnectMsg.Presence.doors]). */
    private val oldDevices = mutableSetOf<String>()
    /** The group [oldDevices] were heard in. */
    private var oldDevicesIn: String? = null

    /**
     * The group's secret got into the account in the clear (a device not updated wrote it there,
     * or the group came from there): it's changed for a new one once every device heard is new
     * enough not to write it there again, a minute into the session. Of the devices that found it
     * there (each says so in its presence), the one whose id comes first does it.
     *
     * Whoever copied the old secret can read anything said under it, so the new one isn't: the old
     * group is let go of as with [disconnectAll], and the account gets the new group's invite. The
     * other devices find it there and knock, and the person lets each in with its code.
     */
    private fun secretSeen(view: ConnectView, startedAt: Long, group: ConnectGroup) {
        // What was heard in another group says nothing of this one.
        if (oldDevicesIn != group.tag) { oldDevices.clear(); oldDevicesIn = group.tag }
        // A device counts as old once its presence says so, and new again once one says otherwise (updated);
        // one only heard in a state so far isn't counted either way.
        for (d in view.devices) {
            val doors = d.doors ?: continue
            if (doors < ConnectSession.DOORS) oldDevices += d.id else oldDevices -= d.id
        }
        if (prefs?.getString("secret_seen_tag", null) != group.tag || group != _group.value) return
        if (System.currentTimeMillis() - startedAt < SETTLE_MS || oldDevices.isNotEmpty()) return
        if (view.devices.any { it.seen && it.id < myId }) return
        if (rotating) return
        rotating = true
        main.launch {
            try { rotate(group) } finally { rotating = false }
        }
    }

    @Volatile private var rotating = false

    /**
     * Changes the secret of [group], which got into the account in the clear. The account is read
     * first: when another device already left the group (it names it as left), this one follows that
     * device's group rather than making one more. Otherwise the account gets the new group's invite
     * and names [group] as left *before* this device goes, so a device of [group] that comes back
     * (or wakes when this one leaves) reads that and follows instead of changing it again.
     */
    private suspend fun rotate(group: ConnectGroup) {
        val read = runCatching { kotlinx.coroutines.withContext(Dispatchers.IO) { ConnectAccountSync.read() } }
            .onFailure { com.opentune.data.DebugLog.w("Connect", "secret change: ${it.message}") }.getOrNull() ?: return
        (read as? ConnectAccountSync.Kept.Invite)?.left?.let(::noteLeft)
        if (group.tag in leftTags()) {
            prefs?.edit { remove("secret_seen_tag") }
            syncAccount()
            return
        }
        if (_group.value != group) return
        val fresh = ConnectGroup.generate()
        val left = (leftTags() + group.tag).distinct().takeLast(ConnectAccountSync.MAX_LEFT)
        val written = runCatching { kotlinx.coroutines.withContext(Dispatchers.IO) { ConnectAccountSync.write(fresh, accountEpoch, left) } }
            .onFailure { com.opentune.data.DebugLog.w("Connect", "secret change: ${it.message}") }.isSuccess
        // Not in the account (offline, signed out): tried again next session, rather than leaving the others no way to follow.
        if (!written || _group.value != group) return
        prefs?.edit { putString("left_tags", left.joinToString(",")); remove("secret_seen_tag") }
        com.opentune.data.DebugLog.i("Connect", "the secret was in the account in the clear: changed for a new one")
        // Nobody is told where it went: the devices left behind find the new group's invite in the account.
        join(fresh, bring = false, remember = false)
        com.opentune.data.Pills.info(Tr.t("Your devices' key was in your YouTube account in the clear, so it was changed. Let your other devices in again when they knock."))
    }

    private const val SETTLE_MS = 60_000L
    /** Answers knocks at the account's door, on the session's relay connections. */
    private var accountDoorJob: Job? = null

    // ---- Send to watch ---------------------------------------------------------------------

    private data class SessionParts(
        val mail: WatchMail,
        val pool: RelayPool,
        val session: ConnectSession,
        val podcasts: PodcastMail?,
    )

    private var podcastSync: PodcastSync? = null
    private var podcastCleanupJob: Job? = null
    private var podcastErasure: PodcastCleanupQueue? = null

    // Capture the outgoing group before leave/join drops its key, including while disabled.
    private fun retirePodcastParts() {
        val group = _group.value ?: return
        val queue = podcastErasure ?: return
        podcastSync?.stop()
        queue.enqueue(group)
    }

    private fun resumePodcastCleanup() {
        val queue = podcastErasure ?: return
        if (connection == null) return
        // With Connect off, sharing can still be turned off, and what was shared is erased.
        if (!_enabled.value && _syncPodcasts.value) return
        // Sharing turned off with the erasing never queued (the app was stopped in between).
        val group = _group.value
        if (group != null) {
            if (_syncPodcasts.value && group.tag in queue.pending()) queue.forget(group.tag)
            if (!_syncPodcasts.value && group.tag !in queue.pending()) retirePodcastParts()
        }
        if (queue.pending().isNotEmpty()) {
            podcastCleanupJob = main.launch(Dispatchers.IO) { queue.drain() }
        }
    }

    private var mailbox: WatchMailbox? = null
    @Volatile private var playMail: PlayMail? = null
    private var playsSync: PlaysSync? = null
    @Volatile private var addonMail: AddonMail? = null
    private var addonsSync: AddonsSync? = null
    private var addonQuestionJob: Job? = null
    private var waitingJob: Job? = null
    private var mailJobs: CoroutineScope? = null
    private fun mailScope(): CoroutineScope {
        mailJobs?.coroutineContext?.get(Job)?.cancel()
        return CoroutineScope(SupervisorJob() + Dispatchers.Default).also { mailJobs = it }
    }
    private fun mailStore(): MailStore = PrefsMailStore(prefs ?: error("Connect not initialised"))

    /**
     * On a watch: queues the downloads other devices asked for (see [WatchMail]) and gives back
     * the ids it managed. Set by the watch app before Connect starts.
     */
    @Volatile var takeRequests: (suspend (List<WatchRequest>) -> Set<String>)? = null

    private val _watches = MutableStateFlow<List<KnownWatch>>(emptyList())
    /** The watches in the group, here now or seen before, for "Send to watch". */
    val watches: StateFlow<List<KnownWatch>> = _watches.asStateFlow()

    private val _waiting = MutableStateFlow<Map<String, Int>>(emptyMap())
    /** How many sent requests each watch hasn't picked up yet. */
    val waiting: StateFlow<Map<String, Int>> = _waiting.asStateFlow()

    /** Asks [watch] to download a song or a playlist or album; it picks this up next time it's online. */
    fun sendToWatch(watch: String, kind: String, ytId: String, title: String, subtitle: String? = null, thumbnailUrl: String? = null, durationText: String? = null) {
        val request = WatchRequest(UUID.randomUUID().toString(), kind, ytId, title, subtitle, thumbnailUrl, System.currentTimeMillis(), durationText)
        val box = mailbox
        if (box != null) { box.send(watch, request); return }
        // Connect isn't running: kept, and put on the relays once it is.
        val store = mailStore()
        val boxes = store.wanted
        val mine = boxes[watch] ?: WantedBox(to = watch, from = myId)
        store.wanted = boxes + (watch to mine.copy(requests = mine.requests + request))
        _waiting.value = store.wanted.mapValues { it.value.requests.size }
    }

    private val watchesSer = kotlinx.serialization.builtins.ListSerializer(KnownWatch.serializer())

    /** Watches seen here are remembered, so they can be sent to while they're away. */
    private fun rememberWatches() {
        val p = prefs ?: return
        _watches.value = p.getString("watches", null)?.let { runCatching { WatchMail.json.decodeFromString(watchesSer, it) }.getOrNull() }.orEmpty()
        _waiting.value = mailStore().wanted.mapValues { it.value.requests.size }.filterValues { it > 0 }
        main.launch {
            _view.collect { v ->
                val seen = v?.devices?.filter { it.form == "watch" }?.map { KnownWatch(it.id, it.name) }.orEmpty()
                if (seen.isEmpty()) return@collect
                val next = (seen + _watches.value.filter { w -> seen.none { it.id == w.id } })
                if (next != _watches.value) {
                    _watches.value = next
                    p.edit { putString("watches", WatchMail.json.encodeToString(watchesSer, next)) }
                }
            }
        }
    }

    /**
     * When this phone last took the music, kept across sessions: Connect
     * starting over (the player screen made again, a group joined, the
     * switch flipped) isn't taking it. Counted as taking it, a paused phone
     * became the device shown everywhere, and Play pressed elsewhere played here.
     */
    private var took = 0L

    private fun stopSession() {
        starting?.cancel()
        starting = null
        accountDoorJob?.cancel()
        accountDoorJob = null
        // The session's waits go with it: nobody answered.
        settingsWaits.keys.toList().forEach { settingsAnswered(it, SettingsAnswer.NO_ANSWER) }
        session?.let { took = it.tookAt }
        mailbox?.stop()
        mailbox = null
        podcastCleanupJob?.cancel()
        podcastCleanupJob = null
        podcastSync?.stop()
        podcastSync = null
        playsSync?.stop()
        playsSync = null
        playMail = null
        addonsSync?.stop()
        addonsSync = null
        addonMail = null
        addonQuestionJob?.cancel()
        addonQuestionJob = null
        _addonQuestion.value = null
        waitingJob?.cancel()
        waitingJob = null
        session?.stop()
        session = null
        viewJob?.cancel()
        viewJob = null
        _view.value = null
    }
}

/** [ms] as a listing writes a length: "3:45", or "1:02:03" from an hour. */
internal fun lengthText(ms: Long): String {
    val total = ms / 1000
    val h = total / 3600
    val m = total % 3600 / 60
    val s = total % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}

/** The app's player, as Connect sees it. */
internal class ConnectionConnectPlayer(private val source: () -> PlayerConnection) : ConnectPlayer {
    /** Whichever player Connect runs with now: the app's, or the service's with the app closed. */
    private val c: PlayerConnection get() = source()
    override fun snapshot(): Snapshot? {
        val song = c.currentSong.value ?: return null
        val queue = c.queue.value
        // Many songs come without a length in their listing; the player's own, once it knows it,
        // goes in its place, or other devices showed no seek bar and a click on it went to 0:00.
        val track = CTrack.of(song)?.let { t ->
            val (id, ms) = c.durationOf.value
            if (t.length.isNullOrBlank() && id == song.videoId && ms > 0) t.copy(length = lengthText(ms)) else t
        }
        return Snapshot(
            track = track,
            private = track == null,
            // Moving, not just meant to: other devices run this one's clock on from its last report
            // while it says it's playing, so a stall said as playing ran their timestamp ahead of it.
            // Another player carrying the song through a quality switch counts as moving.
            playing = c.isPlaying.value && (c.isSounding.value || com.opentune.playback.MixState.showing.value != null),
            wants = c.isPlaying.value,
            pos = c.currentPositionMs(),
            queue = c.upNext.value.mapNotNull { queue.getOrNull(it)?.let(CTrack::of) },
            volume = c.volume.value,
            // The app's shuffle reorders the queue and leaves the player's own flag off.
            shuffle = c.shuffleMode.value != com.opentune.playback.ShuffleMode.OFF,
            smart = c.shuffleMode.value == com.opentune.playback.ShuffleMode.SMART,
            canSmart = c.smartShuffleAvailable.value,
            autoplay = com.opentune.data.settings.AppSettings.playback.value.autoplay,
            repeat = when (c.repeatMode.value) {
                androidx.media3.common.Player.REPEAT_MODE_ONE -> "one"
                androidx.media3.common.Player.REPEAT_MODE_ALL -> "all"
                else -> "off"
            },
            quality = runCatching { Connect.qualityLabel() }.getOrNull(),
        )
    }
    override fun setShuffle(on: Boolean, smart: Boolean) {
        val off = com.opentune.playback.ShuffleMode.OFF
        val plain = com.opentune.playback.ShuffleMode.ON
        val smartMode = com.opentune.playback.ShuffleMode.SMART
        val want = when {
            !on -> off
            smart && c.smartShuffleAvailable.value -> smartMode
            else -> plain
        }
        // Plain shuffle turns on and off by itself; smart shuffle comes after it, and goes off as its next step.
        if (c.shuffleMode.value == smartMode && want != smartMode) c.cycleShuffle()
        if (c.shuffleMode.value == off && want != off) c.toggleShuffle()
        if (c.shuffleMode.value == plain && want == off) c.toggleShuffle()
        if (c.shuffleMode.value == plain && want == smartMode) c.cycleShuffle()
    }
    override fun setAutoplay(on: Boolean) = com.opentune.data.settings.AppSettings.setAutoplay(on)
    override fun setRepeat(mode: String) {
        val want = when (mode) {
            "one" -> androidx.media3.common.Player.REPEAT_MODE_ONE
            "all" -> androidx.media3.common.Player.REPEAT_MODE_ALL
            else -> androidx.media3.common.Player.REPEAT_MODE_OFF
        }
        c.setRepeatMode(want)
    }
    override fun play() = c.play()
    override fun pause() = c.pause()
    override fun next() = c.skipNext()
    override fun previous() = c.skipPrevious()
    override fun seekTo(ms: Long) = c.seekTo(ms)
    override fun setVolume(v: Float) = c.setVolume(v)
    override fun playTrack(t: CTrack) {
        if (c.playNext(t.toSong())) c.skipNext()
    }
    override fun addToQueue(ts: List<CTrack>) = c.addToQueue(ts.map { it.toSong() })
    // Each goes right after the song playing, so the last one first keeps their order.
    override fun playNext(ts: List<CTrack>) = c.playNext(ts.map { it.toSong() })

    /** The queue row of entry [at] in [Snapshot.queue] (the shareable songs after this one), checked against [id]. */
    private fun row(at: Int, id: String): Int? {
        val queue = c.queue.value
        val rows = c.upNext.value.filter { queue.getOrNull(it)?.let(CTrack::of) != null }
        return rows.getOrNull(at)?.takeIf { queue[it].videoId == id } ?: rows.firstOrNull { queue[it].videoId == id }
    }
    override fun playQueued(at: Int, id: String): Boolean {
        c.playQueueItem(row(at, id) ?: return false)
        return true
    }
    override fun removeQueued(at: Int, id: String): Boolean {
        c.removeQueueItem(row(at, id) ?: return false)
        return true
    }
    override fun moveQueued(from: Int, to: Int, id: String): Boolean {
        val queue = c.queue.value
        val rows = c.upNext.value.filter { queue.getOrNull(it)?.let(CTrack::of) != null }
        val row = row(from, id) ?: return false
        val target = rows.getOrNull(to) ?: return false
        if (row != target) c.moveQueueItem(row, target)
        return true
    }
    override fun load(queue: List<CTrack>, index: Int, pos: Long, playing: Boolean): Boolean {
        if (queue.isEmpty() || index !in queue.indices) return false
        // Not yet joined to the player service (the app just opened): it would go nowhere, and the
        // device handing it over, told it was taken, would stop with nothing playing anywhere.
        if (!c.connected.value) return false
        val songs: List<Song> = queue.map { it.toSong() }
        // Nothing left to play with explicit songs hidden: refused, so that device plays on.
        if (com.opentune.data.ContentFilter.allowed(songs.drop(index)).isEmpty()) return false
        // That device's Up Next, as it was: songs left queued by hand here don't push in after its song.
        c.playAll(songs, index, shuffle = false, source = null, startPositionMs = pos, fromList = false, keepQueued = false)
        if (!playing) c.pause()
        return true
    }
}

/**
 * [items] as the commands that carry them, one holding at most [size] (the rest was dropped).
 * For Play next the last goes first: each lands right after the song playing, ahead of the one before.
 */
internal fun <T> queueBatches(items: List<T>, size: Int, next: Boolean): List<List<T>> =
    items.chunked(size).let { if (next) it.asReversed() else it }

/** [AddonSyncStore] in Connect's preferences. */
internal class PrefsAddonSyncStore(private val prefs: android.content.SharedPreferences) : AddonSyncStore {
    init { com.opentune.data.addons.AddonStore.keptForOthers = { kept.count { it.addon.url != null } } }
    override var at: Long
        get() = prefs.getLong("addons_at", 0L)
        set(value) { prefs.edit().putLong("addons_at", value).apply() }
    override var seenEdit: Long
        get() = prefs.getLong("addons_seen_edit", 0L)
        set(value) { prefs.edit().putLong("addons_seen_edit", value).apply() }
    override var settled: Boolean
        get() = prefs.getBoolean("addons_settled", false)
        set(value) { prefs.edit().putBoolean("addons_settled", value).apply() }
    override var alone: Boolean
        get() = prefs.getBoolean("addons_alone", false)
        set(value) { prefs.edit().putBoolean("addons_alone", value).apply() }
    override var aloneAt: Long
        get() = prefs.getLong("addons_alone_at", 0L)
        set(value) { prefs.edit().putLong("addons_alone_at", value).apply() }
    override var kept: List<KeptAddon>
        get() = prefs.getString("addons_kept", null)?.let { text ->
            runCatching { AddonMail.json.decodeFromString(KEPT, text) }.getOrNull()
        }.orEmpty()
        set(value) { prefs.edit().putString("addons_kept", AddonMail.json.encodeToString(KEPT, value)).apply() }
    override var freshSaid: Set<String>
        get() = prefs.getStringSet("addons_fresh_said", null)?.toSet().orEmpty()
        set(value) { prefs.edit().putStringSet("addons_fresh_said", value).apply() }
    override var freshSeen: Map<String, Long>
        get() = prefs.getString("addons_fresh_seen", null)?.let { text ->
            runCatching { AddonMail.json.decodeFromString(SEEN, text) }.getOrNull()
        }.orEmpty()
        set(value) { prefs.edit().putString("addons_fresh_seen", AddonMail.json.encodeToString(SEEN, value)).apply() }

    private companion object {
        val KEPT = kotlinx.serialization.builtins.ListSerializer(KeptAddon.serializer())
        val SEEN = kotlinx.serialization.serializer<Map<String, Long>>()
    }
}
