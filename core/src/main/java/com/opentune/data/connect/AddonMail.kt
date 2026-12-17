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
    /** The name of the device it was first added on, shown where it arrives. */
    val from: String? = null,
) {
    /** What the same add-on is on every device: "admin:<id>" or "url:<base>". */
    val ref: String get() = if (admin != null) "admin:$admin" else "url:$url"
}

/**
 * An add-on of the group's list this device can't take (one published here later, say): kept
 * aside and said on as it is, after the add-on it came after ([after], a [SyncedAddon.ref];
 * null: first), so another device's list doesn't lose it through this one.
 */
@Serializable
data class KeptAddon(val after: String? = null, val addon: SyncedAddon)

/**
 * The person's add-on list, in the order sources are asked: the newest one any device saved.
 * [at] is when (the saving device's clock, ms), [by] that device's Connect id. [fresh]: said by a
 * device that never had the group's list (it heard none), so it was never merged with it: the
 * others don't take it as an edit, they combine it with theirs or ask, as a device does the
 * first time it shares. [over]: the fresh list ("by@at") this one answers, merged with it or picked over
 * it there: its device takes it as an edit (that list was seen), and stops saying its own is fresh.
 * Older versions don't say it, and ignore it.
 */
@Serializable
data class AddonsBox(val v: Int = 1, val at: Long, val by: String, val sources: List<SyncedAddon>, val fresh: Boolean = false, val over: String? = null)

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

    /** How many of the listener's own add-ons [list] has. */
    fun ownCount(list: List<SyncedAddon>): Int = list.count { it.url != null }

    /** The group's list with this device's add-ons it lacks after it, in this device's order. */
    fun merged(group: List<SyncedAddon>, mine: List<SyncedAddon>): List<SyncedAddon> {
        val refs = group.mapTo(HashSet()) { it.ref }
        return group + mine.filter { it.ref !in refs }
    }

    /**
     * [mine] with what [theirs] changed in [base] since: the add-ons it dropped gone, the ones it added
     * after, the ones it switched switched (where this side hasn't switched them itself). What this side
     * changed since [base] stays, so neither side's changes are lost.
     */
    fun rebased(mine: List<SyncedAddon>, base: List<SyncedAddon>, theirs: List<SyncedAddon>): List<SyncedAddon> {
        val was = base.associateBy { it.ref }
        val now = theirs.associateBy { it.ref }
        val kept = mine.filter { it.ref !in was || it.ref in now }.map { m ->
            val b = was[m.ref]
            val t = now[m.ref]
            if (b != null && t != null && t.on != b.on && m.on == b.on) m.copy(on = t.on) else m
        }
        val refs = kept.mapTo(HashSet()) { it.ref }
        return kept + theirs.filter { it.ref !in refs && it.ref !in was }
    }

    /** Whether "both together" fits: no more than [MAX_OWN] of the listener's own add-ons. */
    fun canCombine(group: List<SyncedAddon>, mine: List<SyncedAddon>): Boolean = ownCount(merged(group, mine)) <= MAX_OWN

    /**
     * Whether an add-on at [url] may go to the person's other devices: only one out on the
     * internet, over HTTPS. One on this device or on the person's own network (a private or
     * loopback address of any scheme, `.local`, a name without a dot) is somewhere else on
     * another device, so it stays where it was added. The same test as the web player's
     * `publicHttps`, with the usual home-network names besides.
     */
    fun shareable(url: String): Boolean {
        val u = runCatching { java.net.URI(url) }.getOrNull() ?: return false
        if (!u.scheme.equals("https", ignoreCase = true) || u.rawUserInfo != null) return false
        // One trailing dot (a fully qualified name, "nas.local.") names the same host: taken off first.
        val host = u.host?.lowercase()?.removeSurrounding("[", "]")?.removeSuffix(".") ?: return false
        if (!host.contains('.') || host.contains(':') || PRIVATE_NAME.containsMatchIn(host)) return false
        val ip = IPV4.matchEntire(host)?.groupValues?.drop(1)?.map { it.toInt() } ?: return true
        val (a, b) = ip
        return !(a == 0 || a == 10 || a == 127 || a >= 224 || (a == 169 && b == 254) || (a == 172 && b in 16..31) || (a == 192 && b == 168) || (a == 100 && b in 64..127))
    }

    /** [box]'s add-ons as a device takes them: sound entries only, each once, at most [MAX_OWN] of its own. */
    fun clean(box: List<SyncedAddon>): List<SyncedAddon> {
        val seen = HashSet<String>()
        var own = 0
        return box.filter { s ->
            val sound = when {
                s.admin != null -> s.url == null && ADMIN_ID.matches(s.admin)
                s.url != null -> s.url.length <= 2000 && shareable(s.url)
                else -> false
            }
            sound && seen.add(s.ref) && (s.admin != null || own++ < MAX_OWN)
        }.map { if (it.from != null && it.from.length > 60) it.copy(from = it.from.take(60)) else it }
    }

    /** The entries of [incoming] that [here] (what a device made of it) lacks, each with the one before it. */
    fun keptOf(incoming: List<SyncedAddon>, here: List<SyncedAddon>): List<KeptAddon> {
        val refs = here.mapTo(HashSet()) { it.ref }
        return incoming.mapIndexedNotNull { i, s -> if (s.ref in refs) null else KeptAddon(incoming.getOrNull(i - 1)?.ref, s) }
    }

    /** [here], a device's list, with what it [kept] aside back in place: the list it says. */
    fun withKept(here: List<SyncedAddon>, kept: List<KeptAddon>): List<SyncedAddon> {
        val out = here.toMutableList()
        for (k in kept) {
            if (out.any { it.ref == k.addon.ref }) continue
            val at = if (k.after == null) 0 else out.indexOfFirst { it.ref == k.after }.let { if (it < 0) out.size else it + 1 }
            out.add(at, k.addon)
        }
        return out
    }

    /**
     * [local], a device's list, made what [incoming] says: the add-ons in its order and switched
     * as it says; one of the person's own it doesn't name is removed, one it names and [local]
     * lacks is made by [make] (null: left out here). A published add-on keeps to the catalog:
     * one [incoming] names and this device doesn't know yet is left out, one it doesn't name
     * stays. What [refOf] gives null for (an add-on on this device or its network) is never
     * shared. Both stay where they were: after the add-on they followed here.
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
        // The ones staying go back after the add-on they followed here (first, if none did).
        var at = -1
        for (item in local) {
            val ref = refOf(item)
            if (ref != null && ref in named) {
                val i = out.indexOfFirst { refOf(it) == ref }
                if (i >= 0) at = i
            } else if (ref == null || isAdmin(item)) {
                out.add(at + 1, item)
                at++
            }
        }
        return out
    }

    private val ADMIN_ID = Regex("[A-Za-z0-9_-]{1,64}")
    private val IPV4 = Regex("""(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})""")
    private val PRIVATE_NAME = Regex("""(?:^|\.)(localhost|local|internal|test|invalid|lan|home\.arpa)$""")
}
