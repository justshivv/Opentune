package com.opentune.tv

import android.app.Application
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import coil3.memory.MemoryCache
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.crossfade
import com.opentune.data.Core
import com.opentune.data.Http
import com.opentune.data.MusicRepository
import com.opentune.data.subsonic.Subsonic
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okio.Path.Companion.toOkioPath

class TvApp : Application(), SingletonImageLoader.Factory {
    /** Work that outlives any one screen: reading the audio add-on catalog at start-up. */
    private val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Covers are drawn large on a TV, so they get a fair share of memory and
     * disk, on the shared HTTP client the rest of OpenTune uses.
     */
    override fun newImageLoader(context: PlatformContext): ImageLoader =
        ImageLoader.Builder(context)
            .components {
                add(OkHttpNetworkFetcherFactory(callFactory = { Http.client }))
                add(coil3.map.Mapper<String, String> { data, _ -> com.opentune.data.library.LibraryArtwork.local(data) })
                add(coil3.map.Mapper<String, String> { data, _ -> if (Subsonic.isCoverRef(data)) Subsonic.resolveCover(data) else null })
            }
            .memoryCache { MemoryCache.Builder().maxSizePercent(context, 0.15).build() }
            .diskCache {
                DiskCache.Builder()
                    .directory(context.cacheDir.resolve("image_cache").toOkioPath())
                    .maxSizeBytes(150L * 1024 * 1024)
                    .build()
            }
            // Short: a long fade is a redraw every frame for each cover coming in. Rows ask for none.
            .crossfade(100)
            .build()

    override fun onCreate() {
        super.onCreate()
        com.opentune.data.CrashLog.install(this)
        Core.init(this, phone = false)
        // The words on every screen, in the TV's own language.
        com.opentune.i18n.Tr.use(this, "")
        MusicRepository.init(this)
        // The TV has no add-on editor, and the catalog is not something a sign-in carries over:
        // reading it here, as the phone does, is how lossless sources reach the TV. Behind
        // the store lane: refreshing before the installed list is read fetches the
        // catalog against an empty list and loses the time it records.
        Core.afterStartup { background.launch { com.opentune.data.addons.AddonRefresh.refresh() } }
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        com.opentune.i18n.Tr.use(this, "")
    }
}
