package com.opentune.data.addons

/**
 * A community registry: one JSON document listing add-ons anyone may
 * publish, the way Mornye's extension store works, except an entry here
 * is only an address. Nothing runs on the phone: installing fetches the
 * add-on's own manifest and the existing protocol judges it, so a
 * registry can list a source but can never smuggle code or settings in.
 */
object AddonRegistry {

    data class Entry(
        val id: String,
        val name: String,
        val description: String,
        val url: String,
        val iconUrl: String?,
    )

    private const val MAX_ENTRIES = 100
    private val ID = Regex("[A-Za-z0-9_-]{1,64}")
    private val OBJECT = Regex("""\{[^{}]*\}""")

    /**
     * Parses a registry document; malformed entries are skipped, never
     * fatal. Read with plain text tools, not org.json, so the same code
     * is unit-testable off-device and a hostile document can only ever
     * yield bounded strings.
     */
    fun parse(text: String): List<Entry> {
        val seen = mutableSetOf<String>()
        return OBJECT.findAll(text).take(MAX_ENTRIES).mapNotNull { match ->
            val body = match.value
            fun field(key: String): String =
                Regex(""""$key"\s*:\s*"((?:[^"\\]|\\.)*)"""").find(body)
                    ?.groupValues?.get(1)?.replace("\\/", "/")?.replace("\\\"", "\"").orEmpty()
            val id = field("id").trim()
            val name = field("name").trim().take(80)
            val url = runCatching { AddonProtocol.normalize(field("url")) }.getOrNull()
            if (!ID.matches(id) || name.isEmpty() || url == null || !seen.add(id)) return@mapNotNull null
            Entry(
                id = id,
                name = name,
                description = field("description").trim().take(240),
                url = url,
                iconUrl = field("icon_url").trim().takeIf { it.startsWith("https://") },
            )
        }.toList()
    }
}
