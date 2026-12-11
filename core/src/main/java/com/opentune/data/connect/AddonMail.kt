package com.opentune.data.connect

import com.opentune.data.together.NostrEvent
import com.opentune.data.together.Schnorr
import com.opentune.data.together.gcmOpen
import com.opentune.data.together.gcmSeal
import com.opentune.data.together.toHex
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/**
 * One audio add-on as the person's devices share it: one published by NepTune's owner by its
 * catalog [admin] id (its address comes from the catalog, never from here), or one of the
 * person's own by its [url], the add-on's base with a trailing slash. That address may carry a
 * private token: it only ever travels sealed (see [AddonMail]). [on] is the listener's switch.
 */
@Serializable
data class SyncedAddon(
    val admin: String? = null,
    val url: String? = null,
    val name: String? = null,
    val on: Boolean = true,
) {
    /** What the same add-on is on every device: "admin:<id>" or "url:<base>". */
    val ref: String get() = if (admin != null) "admin:$admin" else "url:$url"
}

/**
 * The person's add-on list, in the order sources are asked: the newest one any device saved.
 * [at] is when (the saving device's clock, ms), [by] that device's Connect id.
 */
@Serializable
data class AddonsBox(val v: Int = 1, val at: Long, val by: String, val sources: List<SyncedAddon>)

/**
 * The add-on list kept on the relays for every device in the group: one stored event (kind
 * [KIND], NIP-78 application data) that a relay keeps in its newest version. Built as
 * [PlayMail] is: a signing key the devices share, the `d` tag and a sealing key all come from
 * the group's secret, so a relay sees only ciphertext under a tag that says nothing. The
 * same on the desktop (compiled as it is) and the web player (web/app/src/connect/addonMail.ts).
 */
class AddonMail(secret: ByteArray) {
    private val signing = ConnectGroup.hkdf(secret, "opentune/addons/sign", 32)
    private val key = SecretKeySpec(ConnectGroup.hkdf(secret, "opentune/addons/key", 32), "AES")

    val author: String = Schnorr.publicKey(signing).toHex()

    /** The one box's `d` tag. */
    val tag: String = ConnectGroup.hkdf(secret, "opentune/addons/d", 16).toHex()

    fun filter(): JsonObject = buildJsonObject {
        put("kinds", JsonArray(listOf(JsonPrimitive(KIND))))
        put("authors", JsonArray(listOf(JsonPrimitive(author))))
    }

    fun event(box: AddonsBox, createdAt: Long): NostrEvent =
        NostrEvent.signed(signing, KIND, listOf(listOf("d", tag)), gcmSeal(key, tag, json.encodeToString(AddonsBox.serializer(), box)), createdAt)

    /** What the box says, or null if it isn't this group's add-on box. */
    fun open(event: NostrEvent): AddonsBox? {
        if (event.kind != KIND || event.pubkey != author) return null
        if (event.tags.none { it.size >= 2 && it[0] == "d" && it[1] == tag }) return null
        val plain = gcmOpen(key, tag, event.content) ?: return null
        return runCatching { json.decodeFromString(AddonsBox.serializer(), plain) }.getOrNull()?.takeIf { it.v == 1 }
    }

    companion object {
        const val KIND = 30078
        internal val json = Json { ignoreUnknownKeys = true; encodeDefaults = false; explicitNulls = false }
    }
}

/** The decisions about sharing the add-on list, apart from the relays and from each app's own list. */
object AddonSyncRules {
    /** The listener's own add-ons a device takes in, as many as one can add. */
    const val MAX_OWN = 20

    /** Whether [a] and [b] are the same list: the same add-ons, in the same order, switched the same. */
    fun same(a: List<SyncedAddon>, b: List<SyncedAddon>): Boolean =
        a.size == b.size && a.zip(b).all { (x, y) -> x.ref == y.ref && x.on == y.on }

    /** A list's fingerprint, to tell whether it changed since it was last said or taken. */
    fun fingerprint(list: List<SyncedAddon>): String = list.joinToString("\n") { "${it.ref}=${it.on}" }.hashCode().toString(16)

    /** The group's list with this device's add-ons it lacks after it, in this device's order. */
    fun merged(group: List<SyncedAddon>, mine: List<SyncedAddon>): List<SyncedAddon> {
        val refs = group.mapTo(HashSet()) { it.ref }
        return group + mine.filter { it.ref !in refs }
    }

    /** [box]'s add-ons as a device takes them: sound entries only, each once, at most [MAX_OWN] of its own. */
    fun clean(box: List<SyncedAddon>): List<SyncedAddon> {
        val seen = HashSet<String>()
        var own = 0
        return box.filter { s ->
            val sound = when {
                s.admin != null -> s.url == null && ADMIN_ID.matches(s.admin)
                s.url != null -> s.url.length <= 2000 && (s.url.startsWith("https://") || s.url.startsWith("http://"))
                else -> false
            }
            sound && seen.add(s.ref) && (s.admin != null || own++ < MAX_OWN)
        }
    }

    /**
     * [local], a device's list, made what [incoming] says: the add-ons in its order and switched
     * as it says; one of the person's own it doesn't name is removed, one it names and [local]
     * lacks is made by [make] (null: left out this time). A published add-on keeps to the
     * catalog: one [incoming] names and this device doesn't know yet is left out, one it doesn't
     * name stays, at the end. What [refOf] gives null for (an add-on on this device itself) is
     * never shared, and stays at the end.
     */
    fun <T> apply(
        local: List<T>,
        incoming: List<SyncedAddon>,
        refOf: (T) -> String?,
        isAdmin: (T) -> Boolean,
        switched: (T, Boolean) -> T,
        make: (SyncedAddon) -> T?,
    ): List<T> {
        val byRef = local.mapNotNull { item -> refOf(item)?.let { it to item } }.toMap()
        val named = HashSet<String>()
        val out = ArrayList<T>()
        for (s in clean(incoming)) {
            named += s.ref
            val here = byRef[s.ref]
            when {
                here != null -> out += switched(here, s.on)
                s.admin == null -> make(s)?.let(out::add)
            }
        }
        out += local.filter { item -> refOf(item).let { it != null && it !in named && isAdmin(item) } }
        out += local.filter { refOf(it) == null }
        return out
    }

    private val ADMIN_ID = Regex("[A-Za-z0-9_-]{1,64}")
}
