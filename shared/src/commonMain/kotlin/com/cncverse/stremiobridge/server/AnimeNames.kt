package com.cncverse.stremiobridge.server

/**
 * One anime entry's name taken apart: the show, the season and the part of it. Kitsu writes "Attack on Titan Season 2", sites write
 * "Attack on Titan S2", "Shingeki no Kyojin 2nd Season", "Attack on Titan II" or "Attack on Titan (Season 2) Hindi Dubbed [1080p]" -
 * the same entry. Used only where an extension has no entry written exactly like Kitsu's names: the show has to be the same letter
 * for letter (spaces, signs and doubled letters aside) and the season and part the same number, so nothing similar slips in.
 */
object AnimeNames {
    /** [show] = the letters of the name without season, part and tags; [seasons] = more than one when the page holds a range. */
    data class Key(val show: String, val season: Int, val part: Int, val seasons: IntRange?)

    private val ORDINALS = mapOf("first" to 1, "second" to 2, "third" to 3, "fourth" to 4, "fifth" to 5, "sixth" to 6, "seventh" to 7)
    private val ROMAN = mapOf("ii" to 2, "iii" to 3, "iv" to 4, "v" to 5, "vi" to 6, "vii" to 7, "viii" to 8)
    private val ORDINAL_SEASON = Regex("\\b(first|second|third|fourth|fifth|sixth|seventh)\\s+season\\b")
    private val SEASON = listOf(
        Regex("\\bseason\\s*0*([0-9]{1,2})\\b"), Regex("\\b([0-9]{1,2})(?:st|nd|rd|th)\\s+season\\b"), Regex("\\bstaffel\\s*0*([0-9]{1,2})\\b"),
        Regex("\\bs0*([0-9]{1,2})\\b"),
    )
    private val SEASON_ROMAN = Regex("\\bseason\\s+(ii|iii|iv|v|vi|vii|viii)\\b")
    private val PART = Regex("\\b(?:part|cour)\\s*(?:0*([0-9]{1,2})|(ii|iii|iv))\\b")
    private val YEAR_IN_BRACKETS = Regex("[(\\[]\\s*(?:19|20)[0-9]{2}\\s*[)\\]]")
    private val SPLIT = Regex("[^\\p{L}\\p{N}]+")
    private val TAGS = Regex(
        "\\b(hindi|english|tamil|telugu|malayalam|kannada|bengali|urdu|japanese|dual audio|multi audio|dual|multi|audio|dubbed|dub|subbed|sub|eng|jap|jpn|esubs?|msubs?|org|official|" +
            "hevc|x264|x265|h264|h265|10bit|hdr|web dl|webdl|web rip|webrip|hdrip|blu ray|bluray|bdrip|dvdrip|" +
            "2160p|1440p|1080p|720p|480p|4k|uhd|fhd|hd|uncensored|uncut|raw|complete|all episodes|episodes|batch|download|watch online|tv)\\b"
    )
    /** Not an episode list of the show: such a word has to be in Kitsu's own name too. */
    private val OTHER_KIND = setOf("movie", "movies", "film", "ova", "oav", "oad", "special", "specials", "recap", "gekijouban", "junior", "chibi", "mini", "picture", "live")

    private fun squeeze(s: String) = buildString { for (c in s) if (isEmpty() || last() != c || c.isDigit()) append(c) }

    fun key(name: String): Key? = keys.of(name) { Found(keyNow(it)) }.key
    private class Found(val key: Key?)
    private val keys = Remembered<Found>()

    private fun keyNow(name: String): Key? {
        var t = TitleMatch.fold(name).replace('×', 'x').replace("&", " and ")
        t = YEAR_IN_BRACKETS.replace(t, " ")
        val range = TitleMatch.seasonRange(t)
        t = SPLIT.replace(t, " ").trim()
        if (range != null) t = t.replace(Regex("\\bseasons?\\s*0*${range.first}\\s*(?:to|and)?\\s*(?:season\\s*)?0*${range.last}\\b|\\bs0*${range.first}\\s*(?:to)?\\s*s?0*${range.last}\\b"), " ")
        t = TAGS.replace(t, " ")
        var season: Int? = null
        ORDINAL_SEASON.find(t)?.let { season = ORDINALS[it.groupValues[1]]; t = t.replace(it.value, " ") }
        if (season == null) for (rx in SEASON) { val m = rx.find(t) ?: continue; season = m.groupValues[1].toIntOrNull(); t = t.replaceRange(m.range, " "); break }
        if (season == null) SEASON_ROMAN.find(t)?.let { season = ROMAN[it.groupValues[1]]; t = t.replaceRange(it.range, " ") }
        var part = 1
        PART.find(t)?.let { m -> part = m.groupValues[1].toIntOrNull() ?: ROMAN[m.groupValues[2]] ?: 1; t = t.replaceRange(m.range, " ") }
        val words = SPLIT.split(t).filter { it.isNotEmpty() }.toMutableList()
        // the number at the end ("Overlord IV", "KonoSuba 2") is the season when none is written out
        if (season == null && range == null && words.size > 1 && words[words.size - 2] != "no") { // ("Kaiju No. 8" is a name)
            val n = ROMAN[words.last()] ?: words.last().takeIf { it.length == 1 }?.toIntOrNull()?.takeIf { it >= 2 }
            if (n != null) { season = n; words.removeAt(words.size - 1) }
        }
        if (words.firstOrNull() == "the" && words.size > 1) words.removeAt(0)
        val show = squeeze(words.joinToString(""))
        return if (show.length < 2) null else Key(show, season ?: 1, part, range)
    }

    /** What the names of one Kitsu entry say it is. */
    class Wanted(names: List<String>, showNames: List<String>, private val year: Int? = null, private val laterSeason: Boolean = false) {
        private val all = names.mapNotNull { key(it) }
        val season: Int = all.maxOfOrNull { it.season } ?: 1
        val part: Int = all.filter { it.season == season }.maxOfOrNull { it.part } ?: 1
        /** A later season: a name without its number ("AoT") would also be the first season's. */
        private val own = all.filter { it.season == season && it.part == part }.map { it.show }.toSet()
        /** The show itself, whatever the season. */
        private val shows = own + showNames.mapNotNull { key(it)?.takeIf { k -> k.season == 1 || k.season == season }?.show }
        private val kinds = names.flatMap { SPLIT.split(TitleMatch.fold(it)) }.filter { it in OTHER_KIND }.toSet()

        /** Kitsu tells two shows apart by the year ("Hunter x Hunter (2011)"): a name without one could be either. */
        private val needsYear = names.any { YEAR_IN_BRACKETS.containsMatchIn(it) }

        private fun yearFits(name: String, listed: Int?): Boolean {
            val y = YEAR_IN_BRACKETS.find(name)?.value?.filter { it.isDigit() }?.toIntOrNull() ?: listed
            if (y == null || year == null) return !needsYear
            // a later season's page can carry the year the show began, the first season's cannot be from another year (a remake)
            return y <= year + 1 && (season > 1 || part > 1 || laterSeason || y >= year - 1)
        }

        private fun kindFits(name: String) = SPLIT.split(TitleMatch.fold(name)).all { it !in OTHER_KIND || it in kinds }
        fun isEntry(name: String, listed: Int? = null): Boolean =
            key(name)?.let { it.seasons == null && it.show in own && it.season == season && it.part == part } == true && kindFits(name) && yearFits(name, listed)
        /** The whole show on one page ("Attack on Titan", "Attack on Titan (Season 1-4)"), or this season with all its parts. */
        fun isShow(name: String, listed: Int? = null): Boolean =
            key(name)?.let { k -> k.show in shows && (k.seasons != null || k.season == 1 || k.season == season) && k.part == 1 } == true && kindFits(name) && yearFits(name, listed)
    }

    private val SIGNS = Regex("[?!'’`°♪☆★√∞+²³]+")
    /** Letters and the signs after them, for seasons that differ in nothing else ("K-ON!" / "K-ON!!", "... Love Is War" / "... Love Is War?"). */
    fun signed(name: String): String = TAGS.replace(TitleMatch.fold(name).replace(BRACKETS, " "), " ").filter { it.isLetterOrDigit() || SIGNS.matches(it.toString()) }
    private val BRACKETS = Regex("[(\\[][^)\\]]*[)\\]]")
    fun hasSigns(name: String) = SIGNS.containsMatchIn(name)

    /**
     * What to type when the full names found nothing: the show without season and part, then only what stands before the ":" - fewer
     * words, so everything the longer ones would find comes too.
     */
    fun queries(names: List<String>, asked: List<String> = emptyList()): List<String> {
        fun latin(s: String) = s.count { it.code < 0x250 } * 10 >= s.length * 8
        val out = LinkedHashSet<String>()
        val plain = names.filter { latin(it) && it.length > 4 }.distinctBy { key(it)?.show }.take(4).map { n ->
            var t = n
            for (rx in listOf(ORDINAL_SEASON) + SEASON + SEASON_ROMAN + PART) t = Regex(rx.pattern, RegexOption.IGNORE_CASE).replace(t, " ")
            t.replace(Regex("(?<!\\bno)(?<!\\bno\\.)\\s+(II|III|IV|V|VI|VII|VIII|[2-9])\\s*$", RegexOption.IGNORE_CASE), "").replace(Regex("\\s+"), " ").trim().trimEnd(':', '-', '!', '.', ',', ' ')
        }.filter { it.length >= 3 }
        out += plain
        for (p in plain) {
            val head = TitleMatch.cleanQuery(p.split(Regex(":|\\s[-–—]\\s")).first())
            if (head.length >= 4 && !head.equals(p, true)) out += head
        }
        return out.distinctBy { it.lowercase() }.filter { q -> asked.none { it.equals(q, true) } }.take(4)
    }
}
