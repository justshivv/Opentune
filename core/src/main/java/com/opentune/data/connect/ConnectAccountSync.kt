package com.opentune.data.connect

import com.opentune.data.MusicRepository
import com.opentune.data.innertube.Innertube
import com.opentune.data.model.PlaylistPrivacy
import com.opentune.data.model.ShelfItem

/**
 * Lets every device signed in to the person's YouTube account join their group by itself:
 * the description of a private, empty playlist named [TITLE] keeps the group's account
 * invite ([ConnectInvite.forAccount]). Not the secret: a device that finds the invite
 * knocks, and a device of the group lets it in (see [ConnectDoor]). Playlists from
 * before kept the secret itself (`v1`); those are still read, and the invite replaces
 * the secret. The web player does the same (accountSync.ts).
 */
object ConnectAccountSync {
    const val TITLE = "NepTune Connect"

    /** The playlist's name before the rename; playlists already made keep it, and still count. */
    private const val LEGACY_TITLE = "OpenTune Connect"
    private const val PREFIX = "opentune-connect:v2:"
    /** The invite's bytes, and after a colon which of the account's invites it is (none: the first). */
    private val INVITE = Regex("""opentune-connect:v2:([A-Za-z0-9_-]{43})(?::([0-9]{1,6}))?""")
    private val SECRET = Regex("""opentune-connect:v1:([A-Za-z0-9_-]{43})""")
    /**
     * A group left because its secret got out ([ConnectGroup.tag], which says nothing of the secret): its
     * devices that come back follow without telling anyone under it, and don't change it again.
     * Older versions read only the lines above, and ignore this one.
     */
    private const val LEFT_PREFIX = "opentune-connect:left:"
    private val LEFT = Regex("""opentune-connect:left:([0-9a-f]{32}(?:,[0-9a-f]{32}){0,7})""")
    /**
     * The tag of the group whose invite it is, on a line of its own (older versions read only the
     * invite's line, and ignore it): a device that knows that group was left doesn't knock there, and a
     * device of a group left behind can't lead the others back into it through the account.
     */
    private const val GROUP_PREFIX = "opentune-connect:group:"
    private val GROUP = Regex("""opentune-connect:group:([0-9a-f]{32})""")
    /** How many left groups the account names (the newest). */
    const val MAX_LEFT = 8

    /** What the account keeps: the invite, or (from before invites) the group's secret itself. */
    sealed interface Kept {
        /** [left]: the tags of groups left because their secret got out. */
        class Invite(val invite: ConnectInvite, val left: Set<String> = emptySet(), val group: String? = null) : Kept
        class Secret(val group: ConnectGroup) : Kept
    }

    /** The description that carries [group]'s account invite ([epoch]: which one). */
    fun description(group: ConnectGroup, epoch: Int = 0, left: List<String> = emptyList()) =
        "Lets your NepTune devices find each other. Keep it private; deleting it only stops them joining by themselves.\n" +
            "$PREFIX${ConnectInvite.forAccount(group, epoch).bare}${if (epoch > 0) ":$epoch" else ""}" +
            "\n$GROUP_PREFIX${group.tag}" +
            left.filter { it.matches(TAG) }.distinct().takeLast(MAX_LEFT).let { if (it.isEmpty()) "" else "\n$LEFT_PREFIX${it.joinToString(",")}" }
    private val TAG = Regex("[0-9a-f]{32}")

    /** What any text from the playlist's page (its JSON as it came) keeps, or null. */
    fun keptIn(text: String): Kept? =
        INVITE.find(text)?.let { m -> ConnectInvite.ofAccount(m.groupValues[1], m.groupValues[2].ifEmpty { "0" }.toInt()) }
            ?.let { Kept.Invite(it, LEFT.find(text)?.groupValues?.get(1)?.split(',')?.toSet().orEmpty(), GROUP.find(text)?.groupValues?.get(1)) }
            ?: SECRET.find(text)?.groupValues?.get(1)?.let(ConnectGroup::parse)?.let(Kept::Secret)

    /**
     * What a device does on finding a secret from before invites ([kept], which a device not updated
     * yet writes back) where its own group is [mine] (made first if it had none): its own group's invite
     * goes back in the account, and whether this group's secret was in the account in the clear (to be
     * changed). The secret found is never joined: it was in the clear, and may be one left because of
     * that, written back by a device that missed the change.
     */
    data class OldSecret(val write: ConnectGroup, val seen: Boolean)

    fun afterOldSecret(mine: ConnectGroup, kept: ConnectGroup) = OldSecret(mine, mine == kept)

    /** Whether [item] is the playlist kept for Connect, which NepTune never shows. */
    fun isConnectPlaylist(item: ShelfItem): Boolean = item.title == TITLE || item.title == LEGACY_TITLE

    /** The playlist among the account's own, by its title. */
    fun pick(playlists: List<ShelfItem>): ShelfItem? = playlists.firstOrNull { isConnectPlaylist(it) && it.browseId != null }

    /** What the account keeps, or null when there's nothing yet. */
    suspend fun read(): Kept? {
        val playlist = pick(MusicRepository.libraryPlaylists(withConnect = true)) ?: return null
        val browseId = playlist.browseId!!.let { if (it.startsWith("VL")) it else "VL$it" }
        return keptIn(Innertube.browse(browseId).toString())
    }

    /** Puts [group]'s invite in the account: the playlist made if it isn't there, its description changed if it is. */
    suspend fun write(group: ConnectGroup, epoch: Int = 0, left: List<String> = emptyList()) {
        val playlist = pick(MusicRepository.libraryPlaylists(withConnect = true))
        if (playlist == null) Innertube.createPlaylist(TITLE, PlaylistPrivacy.PRIVATE, description(group, epoch, left))
        else Innertube.setPlaylistDescription(playlist.browseId!!, description(group, epoch, left))
    }
}
