package com.opentune.data.innertube

/**
 * The countries (gl) and languages (hl) YouTube Music accepts.
 *
 * Anything else is answered with 400 "Request contains an invalid argument" on
 * every request, so a phone set to Cuba, Andorra, Angola or Asturian saw
 * "YouTube Music answered with an error (400)" on Home, Search and the rest.
 * YouTube Music isn't offered in those countries, and a VPN doesn't help,
 * because the country sent is the phone's, not the connection's.
 *
 * Both lists are what music.youtube.com answered in December 2026 when asked
 * with every ISO 3166 country and every language Java knows. A code that isn't
 * listed is swapped for one that is: a territory for its parent country, other
 * countries for the US, other languages for English.
 */
object SupportedLocales {
    val regions: Set<String> = """
        AE AM AR AT AU AZ BA BD BE BG BH BO BR BY CA CH CL CO CR CY CZ DE DK DO DZ EC EE EG ES FI
        FR GB GE GH GR GT HK HN HR HU ID IE IL IN IQ IS IT JM JO JP KE KH KR KW KZ LA LB LI LK LT
        LU LV LY MA MD ME MK MT MX MY NG NI NL NO NP NZ OM PA PE PG PH PK PL PR PT PY QA RO RS RU
        SA SE SG SI SK SN SV TH TN TR TW TZ UA UG US UY VE VN YE ZA ZW
    """.trim().split(Regex("\\s+")).toSet()

    val languages: Set<String> = """
        af am ar as az be bg bn bs ca cs da de el en es et eu fa fi fil fr gl gsw gu he hi hr hu hy
        id in is it iw ja ka kk km kn ko ksh ky lo lt lv mk ml mn mo mr ms my nb ne nl no or pa pl
        pt ro ru si sk sl sq sr sv sw ta te th tl tr uk ur uz vi zh zu
    """.trim().split(Regex("\\s+")).toSet()

    /** Territories YouTube doesn't list on their own, and the country whose music they get. */
    private val parent: Map<String, String> = buildMap {
        listOf("RE", "GP", "MQ", "GF", "YT", "PF", "NC", "PM", "BL", "MF", "WF", "TF", "MC").forEach { put(it, "FR") }
        listOf("GU", "AS", "MP", "VI", "UM").forEach { put(it, "US") }
        listOf("GG", "JE", "IM", "GI", "IO", "FK", "SH", "GS", "AI", "BM", "KY", "MS", "TC", "VG").forEach { put(it, "GB") }
        listOf("AW", "CW", "SX", "BQ").forEach { put(it, "NL") }
        listOf("FO", "GL").forEach { put(it, "DK") }
        listOf("SJ", "BV").forEach { put(it, "NO") }
        listOf("CX", "CC", "NF", "HM").forEach { put(it, "AU") }
        listOf("CK", "NU", "TK").forEach { put(it, "NZ") }
        put("AX", "FI"); put("AD", "ES"); put("SM", "IT"); put("VA", "IT")
        put("CN", "HK"); put("MO", "HK")
    }

    /** [code] (an upper-case ISO country) if YouTube Music takes it, else the nearest one it does. */
    fun region(code: String): String = when {
        code in regions -> code
        else -> parent[code] ?: "US"
    }

    /** [code] (a lower-case language) if YouTube Music takes it, else English. */
    fun language(code: String): String = if (code in languages) code else "en"
}
