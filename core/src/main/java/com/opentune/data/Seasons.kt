package com.opentune.data

/** The season outside, as the opening and the snow in the app show it. */
enum class Season { WINTER, SPRING, SUMMER, RAINY, AUTUMN }

/**
 * Which season it is, from the month and the country alone: no location, no weather service,
 * nothing sent anywhere. Countries with a monsoon get a rainy season in its months; near the
 * equator the year is wet or dry; south of it the seasons are six months round.
 */
object Seasons {
    /** Winter, spring, summer, the monsoon, then autumn. */
    private val MONSOON = setOf("IN", "PK", "BD", "NP", "BT")

    /** Warm all year, with the rain in the northern summer. */
    private val WET_MID_YEAR = setOf(
        "TH", "LA", "KH", "VN", "PH", "MM", "LK", "MV", "GT", "HN", "SV", "NI", "CR", "PA", "CU", "DO", "HT", "JM", "PR",
        "VE", "SN", "GM", "GN", "SL", "LR", "ML", "BF", "NE", "NG", "GH", "TG", "BJ", "CI", "TD", "SD",
    )

    /** Warm all year, with the rain round the new year. */
    private val WET_NEW_YEAR = setOf("ID", "MY", "SG", "BN", "TL", "PG", "FJ", "MU", "MG", "MZ", "ZM", "MW", "TZ", "AO")

    private val SOUTHERN = setOf("AU", "NZ", "ZA", "NA", "BW", "LS", "SZ", "ZW", "AR", "CL", "UY", "PY", "BR", "BO", "PE")

    /** The season in [country] (a two-letter code, or null when unknown) in [month], 1 to 12. */
    fun at(month: Int, country: String?): Season = when (country?.uppercase(java.util.Locale.ROOT)) {
        in MONSOON -> when (month) {
            12, 1 -> Season.WINTER
            2, 3 -> Season.SPRING
            4, 5 -> Season.SUMMER
            in 6..9 -> Season.RAINY
            else -> Season.AUTUMN
        }
        in WET_MID_YEAR -> if (month in 5..10) Season.RAINY else Season.SUMMER
        in WET_NEW_YEAR -> if (month >= 11 || month <= 3) Season.RAINY else Season.SUMMER
        in SOUTHERN -> temperate((month + 5) % 12 + 1)
        else -> temperate(month)
    }

    private fun temperate(month: Int): Season = when (month) {
        12, 1, 2 -> Season.WINTER
        in 3..5 -> Season.SPRING
        in 6..8 -> Season.SUMMER
        else -> Season.AUTUMN
    }

    /** The days Santa sits on the account button: December, and the first week of January. */
    fun christmas(month: Int, day: Int): Boolean = month == 12 || (month == 1 && day <= 6)
}
