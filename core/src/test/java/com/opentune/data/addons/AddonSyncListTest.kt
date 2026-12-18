package com.opentune.data.addons

import androidx.test.core.app.ApplicationProvider
import com.opentune.data.connect.SyncedAddon
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class AddonSyncListTest {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()

    @Before fun clean() {
        context.getSharedPreferences("audio_addons", 0).edit().clear().commit()
        AddonStore.init(context)
        AddonStore.onChanged = {}
    }

    @Test fun theListIsSharedWithoutAddOnsOnThisDevice() {
        AddonStore.syncCommunity(listOf(AudioAddon("admin:one", "https://community.example/", AddonManifest("c", "Community", "1"), admin = true)))
        AddonStore.add("https://mine.example/key/abc/manifest.json", AddonManifest("mine", "Mine", "1"))
        AddonStore.add("http://127.0.0.1:8787/", AddonManifest("local", "Termux", "1"))
        assertEquals(
            listOf(SyncedAddon(admin = "one"), SyncedAddon(url = "https://mine.example/key/abc/", name = "Mine")),
            AddonSyncList().shared(),
        )
    }

    @Test fun takingAListReadsTheNewAddOnsAndKeepsOnesOnThisDevice() = runBlocking {
        AddonStore.syncCommunity(listOf(AudioAddon("admin:one", "https://community.example/", AddonManifest("c", "Community", "1"), admin = true)))
        AddonStore.add("https://old.example/", AddonManifest("old", "Old", "1"))
        AddonStore.add("http://127.0.0.1:8787/", AddonManifest("local", "Termux", "1"))
        // Read from two coroutines on the IO pool at once: a plain list could lose one of them.
        val read = java.util.Collections.synchronizedList(mutableListOf<String>())
        val list = AddonSyncList { url ->
            read += url
            if (url.contains("down")) error("offline") else AddonManifest("new", "New add-on", "2", qualities = listOf("LOSSLESS"))
        }
        list.take(listOf(
            SyncedAddon(url = "https://new.example/t/1/", name = "Shared name", on = false),
            SyncedAddon(url = "https://down.example/", name = "Down"),
            SyncedAddon(admin = "one", on = false),
        ))
        val now = AddonStore.addons.value
        assertEquals(listOf("https://new.example/t/1/", "https://down.example/", "https://community.example/", "http://127.0.0.1:8787/"), now.map { it.base })
        assertEquals(listOf(false, true, false, true), now.map { it.enabled })
        // Read from the add-on itself; one that didn't answer is kept by the name it was shared with.
        assertEquals("New add-on", now[0].manifest.name)
        assertEquals(listOf("LOSSLESS"), now[0].manifest.qualities)
        assertEquals("Down", now[1].manifest.name)
        assertEquals(setOf("https://new.example/t/1/", "https://down.example/"), read.toSet())
    }
}
