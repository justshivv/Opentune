package com.opentune.data.addons

import com.opentune.data.connect.AddonSyncRules
import com.opentune.data.connect.SyncedAddon
import com.opentune.data.connect.SyncedAddonList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** [AddonStore]'s list as the person's devices share it over Connect (see [com.opentune.data.connect.AddonMail]). */
class AddonSyncList(
    private val manifest: suspend (String) -> AddonManifest = { AddonClient.forBase(it).manifest() },
) : SyncedAddonList {
    override fun shared(): List<SyncedAddon> = sharedOf(AddonStore.addons.value)

    override val changes: Flow<Unit> = AddonStore.addons.map { sharedOf(it) }.distinctUntilChanged().drop(1).map { }

    override suspend fun take(incoming: List<SyncedAddon>) {
        // The manifests of the add-ons new here, read first; one that doesn't answer is added all
        // the same, by the name it was shared with, and read again on the next refresh.
        val known = AddonStore.addons.value.mapTo(HashSet()) { it.base }
        val wanted = AddonSyncRules.clean(incoming).mapNotNull { it.url }.filter { it !in known && usable(it) }
        val read = withContext(Dispatchers.IO) {
            coroutineScope {
                wanted.map { url ->
                    async {
                        url to try { manifest(url) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
                    }
                }.awaitAll().toMap()
            }
        }
        AddonStore.take(incoming) { s ->
            val url = s.url?.takeIf(::usable) ?: return@take null
            val m = read[url] ?: AddonManifest(url, s.name?.take(120)?.ifBlank { null } ?: url.toHttpUrlOrNull()?.host ?: url, "")
            AudioAddon(java.util.UUID.randomUUID().toString(), url, m, enabled = s.on)
        }
    }

    private fun usable(url: String): Boolean = runCatching {
        AddonProtocol.normalize(url) == url && !AddonProtocol.onThisDevice(AddonProtocol.url(url)) && !RetiredSources.matches(AudioAddon("", url, AddonManifest("", "", "")))
    }.getOrDefault(false)

    companion object {
        /** An add-on on this device itself (http://127.0.0.1, say) is never shared: elsewhere it's another device. */
        internal fun refOf(a: AudioAddon): String? = when {
            a.admin -> a.key
            runCatching { AddonProtocol.onThisDevice(AddonProtocol.url(a.base)) }.getOrDefault(true) -> null
            else -> "url:${a.base}"
        }

        internal fun sharedOf(list: List<AudioAddon>): List<SyncedAddon> = list.mapNotNull { a ->
            when {
                refOf(a) == null -> null
                a.admin -> SyncedAddon(admin = a.key.removePrefix("admin:"), on = a.enabled)
                else -> SyncedAddon(url = a.base, name = a.manifest.name, on = a.enabled)
            }
        }
    }
}
