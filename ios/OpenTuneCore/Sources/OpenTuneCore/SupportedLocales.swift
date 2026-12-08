import Foundation

/// The countries (gl) and languages (hl) YouTube Music accepts.
///
/// Anything else is answered with 400 "Request contains an invalid argument" on every request,
/// so a phone set to Cuba, Andorra, Angola or Asturian could load nothing. Both lists are what
/// music.youtube.com answered in December 2026 when asked with every ISO 3166 country and every
/// language code. A code that isn't listed is swapped for one that is: a territory for its parent
/// country, other countries for the US, other languages for English. Kept the same as the
/// Android app's SupportedLocales.kt.
public enum SupportedLocales {
    public static let regions: Set<String> = Set("""
        AE AM AR AT AU AZ BA BD BE BG BH BO BR BY CA CH CL CO CR CY CZ DE DK DO DZ EC EE EG ES FI
        FR GB GE GH GR GT HK HN HR HU ID IE IL IN IQ IS IT JM JO JP KE KH KR KW KZ LA LB LI LK LT
        LU LV LY MA MD ME MK MT MX MY NG NI NL NO NP NZ OM PA PE PG PH PK PL PR PT PY QA RO RS RU
        SA SE SG SI SK SN SV TH TN TR TW TZ UA UG US UY VE VN YE ZA ZW
        """.split(whereSeparator: \.isWhitespace).map(String.init))

    public static let languages: Set<String> = Set("""
        af am ar as az be bg bn bs ca cs da de el en es et eu fa fi fil fr gl gsw gu he hi hr hu hy
        id in is it iw ja ka kk km kn ko ksh ky lo lt lv mk ml mn mo mr ms my nb ne nl no or pa pl
        pt ro ru si sk sl sq sr sv sw ta te th tl tr uk ur uz vi zh zu
        """.split(whereSeparator: \.isWhitespace).map(String.init))

    /// Territories YouTube doesn't list on their own, and the country whose music they get.
    static let parent: [String: String] = {
        var map: [String: String] = [:]
        for code in ["RE", "GP", "MQ", "GF", "YT", "PF", "NC", "PM", "BL", "MF", "WF", "TF", "MC"] { map[code] = "FR" }
        for code in ["GU", "AS", "MP", "VI", "UM"] { map[code] = "US" }
        for code in ["GG", "JE", "IM", "GI", "IO", "FK", "SH", "GS", "AI", "BM", "KY", "MS", "TC", "VG"] { map[code] = "GB" }
        for code in ["AW", "CW", "SX", "BQ"] { map[code] = "NL" }
        for code in ["FO", "GL"] { map[code] = "DK" }
        for code in ["SJ", "BV"] { map[code] = "NO" }
        for code in ["CX", "CC", "NF", "HM"] { map[code] = "AU" }
        for code in ["CK", "NU", "TK"] { map[code] = "NZ" }
        map["AX"] = "FI"; map["AD"] = "ES"; map["SM"] = "IT"; map["VA"] = "IT"
        map["CN"] = "HK"; map["MO"] = "HK"
        return map
    }()

    /// The country if YouTube Music takes it, else the nearest one it does.
    public static func region(_ code: String) -> String {
        let upper = code.uppercased()
        if regions.contains(upper) { return upper }
        return parent[upper] ?? "US"
    }

    /// The language if YouTube Music takes it, else English.
    public static func language(_ code: String) -> String {
        let lower = code.lowercased()
        return languages.contains(lower) ? lower : "en"
    }
}
