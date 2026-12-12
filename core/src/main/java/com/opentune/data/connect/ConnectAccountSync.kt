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
    private val INVITE = Regex("""opentune-connect:v2:([A-Za-z0-9_-]{43})""")
    private val SECRET = Regex("""opentune-connect:v1:([A-Za-z0-9_-]{43})""")

    /** What the account keeps: the invite, or (from before invites) the group's secret itself. */
    sealed interface Kept {
        class Invite(val invite: ConnectInvite) : Kept
        class Secret(val group: ConnectGroup) : Kept
    }

    /** The description that carries [group]'s account invite. */
    fun description(group: ConnectGroup) =
        "Lets your NepTune devices find each other. Keep it private; deleting it only stops them joining by themselves.\n$PREFIX${ConnectInvite.forAccount(group).encoded}"

    /** What any text from the playlist's page (its JSON as it came) keeps, or null. */
    fun keptIn(text: String): Kept? =
        INVITE.find(text)?.groupValues?.get(1)?.let { ConnectInvite.parse(ConnectInvite.APP_LINK + it) }?.let(Kept::Invite)
            ?: SECRET.find(text)?.groupValues?.get(1)?.let(ConnectGroup::parse)?.let(Kept::Secret)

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

    /** Puts [group] in the account: the playlist made if it isn't there, its description changed if it is. */
    suspend fun write(group: ConnectGroup) {
        val playlist = pick(MusicRepository.libraryPlaylists(withConnect = true))
        if (playlist == null) Innertube.createPlaylist(TITLE, PlaylistPrivacy.PRIVATE, description(group))
        else Innertube.setPlaylistDescription(playlist.browseId!!, description(group))
    }
}
