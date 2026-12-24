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
     *
     * The group it first followed others out of ([origin]) stays among them when it was among the [heeded] ones: the
     * device still came from it, and dropping it would let a later join treat the device as coming from no left group,
     * and tell the groups it was moved through the new secret.
     */
    fun onJoin(known: Collection<String>, trusted: Collection<String>, joined: String, origin: String? = null, heeded: Collection<String> = emptyList()): List<String> =
        heard(emptyList(), known + listOfNotNull(origin?.takeIf { it in heeded }), trusted).filter { it != joined }

    /**
     * The former groups a device keeps listening to on joining another: not one named as left, by what it heard before
     * (which is dropped on a join, see [onJoin]), by the account, or by the device letting it in ([heeded]). Dropping
     * the heard tags alone would let a former group those said was left learn the new secret: one the session tells
     * nothing as long as it is named. [tagOf] is a group's tag from its secret (null for one that can't be read: kept).
     */
    fun formerKept(former: List<String>, heeded: Collection<String>, tagOf: (String) -> String?): List<String> =
        former.filter { f -> tagOf(f)?.let { it !in heeded } ?: true }

    /** Every group to heed, and to say: the heard ones first, the trusted ones last (a presence says the newest). */
    fun heed(heard: List<String>, trusted: List<String>): List<String> = heard.filter { it !in trusted } + trusted
}
