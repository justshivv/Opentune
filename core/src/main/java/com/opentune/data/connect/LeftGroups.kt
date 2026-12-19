package com.opentune.data.connect

/**
 * The groups a device knows were left because their secret got out, from two kinds of source.
 *
 * Trusted: what the account names, and this device's own change of secret. Only these stop the device
 * joining or knocking at a group.
 *
 * Heard: what other devices said (a presence's `left`, or the answer letting this device in). Anyone
 * holding a leaked secret can say anything there, so these only stop the device telling those groups
 * anything (bringing them along, or telling a device heard there where the others went). They're kept
 * apart and capped on their own, so a flood of them never pushes out a trusted one.
 */
object LeftGroups {
    /** How many heard tags are kept (the newest). */
    const val MAX_HEARD = ConnectSession.MAX_LEFT

    /** [heard] with [tags] said again or anew, at the newest end; none that are [trusted] already. */
    fun heard(heard: List<String>, tags: Collection<String>, trusted: Collection<String>): List<String> =
        (heard.filter { it !in tags } + tags).distinct().filter { it !in trusted }.takeLast(MAX_HEARD)

    /**
     * The heard tags a device keeps on joining the group [joined]: only what the device letting it in named
     * ([known]). Tags heard in the group it comes from may be anyone's (a holder of that secret can name any
     * tag), and would be said again in the new one, where they'd stop its devices telling a group where the
     * others went. The group joined isn't one it was told was left.
     */
    fun onJoin(known: Collection<String>, trusted: Collection<String>, joined: String): List<String> =
        heard(emptyList(), known, trusted).filter { it != joined }

    /** Every group to heed, and to say: the heard ones first, the trusted ones last (a presence says the newest). */
    fun heed(heard: List<String>, trusted: List<String>): List<String> = heard.filter { it !in trusted } + trusted
}
