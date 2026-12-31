package com.opentune.data.addons

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Reads a community registry and installs from it. The registry only
 * ever supplies addresses: installing fetches the add-on's own manifest
 * through the existing client and hands it to the existing store, so
 * every guard that applies to a pasted URL applies here unchanged.
 */
object AddonRegistryClient {

    private const val MAX_REGISTRY_BYTES = 262_144

    suspend fun fetch(registryUrl: String): List<AddonRegistry.Entry> = withContext(Dispatchers.IO) {
        val url = AddonProtocol.url(registryUrl.trim())
        val text = AddonHttp.bytes(url.toString(), MAX_REGISTRY_BYTES, false).toString(Charsets.UTF_8)
        AddonRegistry.parse(text)
    }

    /** Installs one entry; returns the manifest name actually installed. */
    suspend fun install(entry: AddonRegistry.Entry): String {
        val manifest = AddonClient.forBase(entry.url).manifest()
        AddonStore.add(entry.url, manifest)
        return manifest.name
    }
}
