package com.cncverse.stremiobridge.server

/**
 * TV channel names of different sources, told to be the same channel or not: "Star Plus HD", "IN| STAR PLUS ᶠᴴᴰ",
 * "StarPlus (1080p) [Not 24/7]" and "🇮🇳 Star-Plus Backup" are one; "Star Sports 1 (Tamil)" and "Star Sports 1 (Telugu)",
 * "Disney Channel (France)" and "Disney Channel (Poland)", "ITV +1" and "ITV 1" are not.
 */
internal object TvNames {
    /** What a name says. [key]: the same for every spelling of one channel. [shown]: the name without tags and quality words. */
    class Parsed(val key: String, val shown: String)

    private val memo = java.util.concurrent.ConcurrentHashMap<String, Parsed>()

    fun parse(name: String): Parsed {
        memo[name]?.let { return it }
        if (memo.size > 20_000) memo.clear()
        return parseNow(name).also { memo[name] = it }
    }

    /** Countries whose feed of a channel is in another language: their channel is another one. Everything else (UK, US, India, UAE...) is the same channel. */
    private val FOREIGN: Map<String, String> = buildMap {
        fun c(name: String, vararg codes: String) { put(name.lowercase(), name); codes.forEach { put(it, name) } }
        c("France", "fr", "fra"); c("Germany", "de", "ger", "deutschland"); c("Spain", "es", "esp", "españa"); c("Italy", "it", "ita", "italia"); c("Portugal", "pt", "por")
        c("Netherlands", "nl", "ned", "holland"); c("Belgium", "be"); c("Poland", "pl", "pol", "polska"); c("Romania", "ro", "rou"); c("Hungary", "hu", "hun"); c("Czech Republic", "cz", "cze", "czechia")
        c("Slovakia", "sk", "svk"); c("Bulgaria", "bg", "bul"); c("Greece", "gr", "gre"); c("Turkey", "tr", "tur", "turkiye", "türkiye"); c("Russia", "ru", "rus"); c("Ukraine", "ua", "ukr")
        c("Sweden", "se", "swe"); c("Norway", "no", "nor"); c("Denmark", "dk", "den"); c("Finland", "fi", "fin"); c("Albania", "al", "alb"); c("Croatia", "hr", "cro"); c("Serbia", "rs", "srb")
        c("Slovenia", "si", "svn"); c("Bosnia", "ba"); c("North Macedonia", "mk"); c("Brazil", "br", "bra", "brasil"); c("Mexico", "mx", "mex", "méxico"); c("Argentina", "ar", "arg"); c("Chile", "cl")
        c("Colombia", "co", "col"); c("Peru", "pe"); c("Bolivia", "bo"); c("Honduras", "hn"); c("Dominican Republic", "do"); c("Latin America", "latam", "latino", "latin"); c("Japan", "jp", "jpn"); c("Korea", "kr", "kor", "south korea")
        c("China", "cn", "chn"); c("Taiwan", "tw"); c("Vietnam", "vn", "vie"); c("Thailand", "th", "tha"); c("Indonesia", "id", "indo"); c("Malaysia", "my", "mys"); c("Mongolia", "mn"); c("Israel", "il", "isr")
        c("Iran", "ir", "persian"); c("Syria", "sy"); c("Bangladesh", "bd", "ban"); c("Nepal", "np", "nep"); c("Sri Lanka", "lk"); c("Nigeria", "ng"); c("Cameroon", "cm"); c("Luxembourg", "lu")
    }
    private val HOME = setOf("in", "ind", "india", "uk", "gb", "united kingdom", "us", "usa", "united states", "ca", "can", "canada", "au", "aus", "australia", "nz", "new zealand", "ie", "ireland", "ae", "uae", "me", "mena",
        "middle east", "africa", "za", "south africa", "sg", "singapore", "asia", "eu", "europe", "int", "intl", "international", "world", "pk", "pak", "pakistan", "en", "eng")
    private val LANGUAGES = setOf("hindi", "english", "tamil", "telugu", "kannada", "malayalam", "bengali", "bangla", "marathi", "gujarati", "punjabi", "odia", "oriya", "bhojpuri", "assamese", "urdu", "nepali", "sinhala",
        "arabic", "french", "german", "spanish", "italian", "portuguese", "turkish", "russian")
    /** Groups some playlists put in front of a name. */
    private val GROUPS = setOf("sports", "sport", "movies", "movie", "news", "music", "kids", "entertainment", "documentary", "religious", "devotional", "regional", "infotainment", "vip", "live", "tv", "ppv")

    private val BRACKETS = Regex("[\\[(\\{]([^\\])}]*)[\\])}]")
    private val BAR_PREFIX = Regex("^[^\\p{L}\\p{N}&]*([\\p{L}]{2,4}|[\\p{L} ]{5,20}?)\\s*[|│┃▎¦❘❙∣ǀ]+\\s*")
    /** ":" and the like also stand inside names, so what is before them has to be a country, a language or a group. */
    private val OTHER_PREFIX = Regex("^[^\\p{L}\\p{N}&]*([\\p{L} ]{2,20}?)\\s*(?::|»|➾|➤|►|▶|★|✪|◉|•|·|\\s-\\s)\\s*(?=\\S)")
    private val QUALITY = Regex("(?<![\\p{L}\\p{N}])(?:[ufqx]*hd\\+?(?=\\d|(?![\\p{L}\\p{N}]))|(?:sd|hq|4k|8k|uhd4k|hevc|hdr(?:10)?\\+?|dolby|h\\.?26[45]|x26[45]|[1-9]\\d{2,3}[pi]|\\d{2}\\s?fps|epg|stb|full\\s?hd|ultra\\s?hd|multi\\s?audio)(?![\\p{L}\\p{N}]))", RegexOption.IGNORE_CASE)
    /** Another copy of the same channel. */
    private val COPY = Regex("\\s*[-–:]?\\s+(?:(?:back\\s?up|bkp|alt|alternate|alternative|mirror)\\s*\\d*|(?:opt|option|server|link|feed|src|source|v)\\s*\\.?\\d+)\\s*$", RegexOption.IGNORE_CASE)
    private val FLAG = Regex("[\\x{1F1E6}-\\x{1F1FF}]{2}")
    private val MARKS = Regex("\\p{M}+")
    private val PLUS_NUMBER = Regex("\\+\\s*(?=\\d)")
    private val NON_ALNUM = Regex("[^\\p{L}\\p{N}]+")
    private val SPACES = Regex("\\s+")
    private val GLUED_HD = Regex("(?<=\\p{L}{5})[uf]?hd$")
    private val DIGITS_APART = Regex("(?<=\\d) (?=\\d)")

    /** Names one channel goes by. */
    private val SAME = mapOf("sony" to "sonytv", "sonyentertainment" to "sonytv", "sonyentertainmenttelevision" to "sonytv", "sonysetindia" to "sonytv", "setindia" to "sonytv", "sab" to "sonysab", "sabtv" to "sonysab",
        "natgeo" to "nationalgeographic", "natgeowild" to "nationalgeographicwild", "disneychannel" to "disneychannel")
    private val SONY_TEN = Regex("^sonyten(?=\\d)")

    private fun parseNow(name: String): Parsed {
        var country: String? = null
        fun place(word: String) { if (country == null) FOREIGN[word]?.let { country = it } }
        var s = name
        FLAG.find(s)?.let { f -> place(f.value.codePoints().toArray().joinToString("") { ('a' + (it - 0x1F1E6)).toString() }) }
        s = java.text.Normalizer.normalize(s.replace(FLAG, " "), java.text.Normalizer.Form.NFKC).trim()
        // "IN| ", "UK: ", "HINDI | " in front (two of them at most: "IN | HINDI | ")
        for (i in 0..1) {
            val bar = BAR_PREFIX.find(s)
            val m = bar ?: OTHER_PREFIX.find(s) ?: break
            val w = m.groupValues[1].trim().lowercase()
            val known = w in FOREIGN || w in HOME || w in LANGUAGES || w in GROUPS
            if (!known && (bar == null || w.length > 4)) break
            if (m.range.last + 1 >= s.length) break
            place(w)
            s = s.substring(m.range.last + 1)
        }
        // brackets: a language belongs to the name, a country may, the rest (quality, "Geo-blocked", the old name) does not
        var language = ""
        for (b in BRACKETS.findAll(s)) {
            val w = b.groupValues[1].trim().lowercase()
            if (w in LANGUAGES) language = w else place(w)
        }
        s = s.replace(BRACKETS, " ").replace(QUALITY, " ")
        for (i in 0..1) { val t = s.trimEnd().replace(COPY, "").replace(QUALITY, " "); if (t.isBlank()) break; s = t }
        var shown = s.replace(SPACES, " ").trim().trim('-', '|', ':', '•', '·', ' ', '_', ',').ifEmpty { name.replace(SPACES, " ").trim() }
        var low = java.text.Normalizer.normalize(shown, java.text.Normalizer.Form.NFD).replace(MARKS, "").lowercase()
        low = low.replace("&", " and ").replace(PLUS_NUMBER, " plus ").replace("+", " plus ").replace(NON_ALNUM, " ").trim()
        val words = low.split(' ').filter { it.isNotEmpty() }.filterIndexed { i, w -> w != "and" || i == 0 }.toMutableList()
        if (language.isNotEmpty()) {
            if (language !in words) { words += language; shown += " " + language.replaceFirstChar { it.uppercase() } }
        } else if (words.size > 1) {
            // "Colors" and "Colors TV", "Discovery" and "Discovery Channel"; not "Star" and "Star TV", "Golf" and "Golf Channel"
            val rest = words.dropLast(1).sumOf { it.length }
            if (words.last() == "tv" && rest >= 6 || words.last() == "channel" && rest >= 9) words.removeAt(words.size - 1)
        }
        // spaces say nothing ("StarPlus"), except between two numbers
        var key = words.joinToString(" ").replace(DIGITS_APART, "_").replace(" ", "").replace(GLUED_HD, "")
        key = SAME[key] ?: key.replace(SONY_TEN, "sonysportsten")
        if (key.isEmpty()) return Parsed(name.lowercase().replace(NON_ALNUM, " ").trim(), shown)
        val c = country ?: return Parsed(key, shown)
        return Parsed("$key ${c.lowercase()}", if (shown.contains(c, true)) shown else "$shown ($c)")
    }

    /** The name a merged channel is shown under: the most common spelling, not in capitals when there is a choice. */
    fun shown(names: List<String>): String {
        val cleaned = names.map { parse(it).shown }.filter { it.isNotEmpty() }
        if (cleaned.isEmpty()) return names.firstOrNull().orEmpty()
        val best = cleaned.groupBy { it.lowercase() }.values.maxByOrNull { it.size }!!
        return best.firstOrNull { c -> c.any { it.isLowerCase() } } ?: best.first()
    }

    /** How sharp the picture is according to the name, for the order of a merged channel's sources: 0 = not said. */
    fun sharpness(name: String): Int {
        val n = java.text.Normalizer.normalize(name, java.text.Normalizer.Form.NFKC).lowercase()
        return when {
            Regex("\\b(4k|uhd|2160p)").containsMatchIn(n) -> 2160
            Regex("\\b(fhd|full\\s?hd|1080[pi])").containsMatchIn(n) -> 1080
            Regex("\\b(hd|720p)").containsMatchIn(n) -> 720
            Regex("\\b(sd|\\d{3}[pi])").containsMatchIn(n) -> 480
            else -> 0
        }
    }

    /** Whether the search [query] is for the channel [name]: every word of it, or the same letters written together. */
    fun found(query: String, name: String): Boolean {
        val q = fold(query); val n = fold(name)
        if (q.isEmpty()) return false
        return q.split(' ').all { n.contains(it) } || n.replace(" ", "").contains(q.replace(" ", ""))
    }
    private fun fold(s: String) = java.text.Normalizer.normalize(java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFKC), java.text.Normalizer.Form.NFD).replace(MARKS, "").lowercase()
        .replace("&", " and ").replace("+", " plus ").replace(NON_ALNUM, " ").trim()
}
