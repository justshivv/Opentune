package com.opentune.data.connect

import com.opentune.data.model.ShelfItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class ConnectAccountSyncTest {
    private fun page(description: String) =
        """{"header":{"description":{"runs":[{"text":${kotlinx.serialization.json.JsonPrimitive(description)}}]}}}"""

    @Test fun thePlaylistKeepsTheAccountsInviteAndNotTheSecret() {
        val g = ConnectGroup.generate()
        // As a browse response carries a description: JSON-escaped, the line break as \n.
        val kept = ConnectAccountSync.keptIn(page(ConnectAccountSync.description(g)))
        assertEquals(ConnectInvite.forAccount(g), (kept as ConnectAccountSync.Kept.Invite).invite)
        assertFalse(g.encoded in ConnectAccountSync.description(g))
        assertNull(ConnectAccountSync.keptIn("""{"header":{"description":"just a playlist"}}"""))
    }

    @Test fun aSecretKeptFromBeforeInvitesIsStillRead() {
        val g = ConnectGroup.generate()
        val old = "Lets your NepTune devices find each other.\nopentune-connect:v1:${g.encoded}"
        assertEquals(g, (ConnectAccountSync.keptIn(page(old)) as ConnectAccountSync.Kept.Secret).group)
    }

    @Test fun onlyThePlaylistWithItsNameIsTaken() {
        val mine = ShelfItem("NepTune Connect", "Playlist", null, null, "VLPL123")
        val others = listOf(ShelfItem("OpenTune Connect fans", "", null, null, "VLPL9"), ShelfItem("Liked Music", "", null, null, "VLLM"))
        assertEquals(mine, ConnectAccountSync.pick(others + mine))
        assertNull(ConnectAccountSync.pick(others))
    }

    @Test fun aPlaylistMadeBeforeTheRenameIsStillTaken() {
        val legacy = ShelfItem("OpenTune Connect", "Playlist", null, null, "VLPL456")
        assertEquals(legacy, ConnectAccountSync.pick(listOf(legacy)))
    }
}
