package com.cncverse.stremiobridge.server

import com.cncverse.stremiobridge.state.writeTextAtomic
import kotlinx.serialization.encodeToString
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** Answers for the last names asked: one search compares the same title with hundreds of results, and a TV stick is slow at that. */
internal class Remembered<V : Any>(private val max: Int = 3_000) {
    private val map = ConcurrentHashMap<String, V>()
    fun of(name: String, make: (String) -> V): V = map[name] ?: make(name).also { if (map.size >= max) map.clear(); map[name] = it }
}

/**
 * Matching a movie / series against an extension's own search results (sites that do not use TMDB catalogs):
 * a score for every result instead of the first one that looks right, the search words typed the way those sites
 * need them, the season read from an entry's title, and episode numbers read from episode names.
 */
object TitleMatch {
    private val NON_ALNUM = Regex("[^\\p{L}\\p{N}]+")
    private val BRACKETS = Regex("[\\(\\[\\{][^\\)\\]\\}]*[\\)\\]\\}]")
    private val YEAR = Regex("(?<![0-9])(19[0-9]{2}|20[0-9]{2})(?![0-9])")
    /** Words sites add to a post title that are not part of the name (language, quality, encodes, "full movie"...). */
    private val TAG_WORDS = Regex(
        "\\b(hindi|english|tamil|telugu|malayalam|kannada|bengali|marathi|punjabi|urdu|korean|japanese|chinese|" +
            "dual audio|multi audio|dual|multi|dubbed|dub|subbed|org|esubs?|msubs?|hevc|x264|x265|h264|h265|10bit|8bit|hdr10|hdr|dv|" +
            "web dl|webdl|web rip|webrip|web|hd rip|hdrip|blu ray|bluray|brrip|bdrip|dvdrip|dvd|hdtc|hdts|hdcam|camrip|cam|pre dvd|predvd|" +
            "2160p|1440p|1080p|720p|576p|480p|360p|240p|4k|uhd|fhd|hd|sd|full movie|movie|film|full series|web series|series|" +
            "complete|all episodes|episodes|ddp?5 1|dd5 1|ddp?2 0|aac|atmos|uncut|extended|remastered|unrated|imax|proper|repack|" +
            "download|watch online)\\b"
    )
    private val SEASON_RX = listOf(
        Regex("\\bseason\\s*0*([0-9]{1,2})\\b", RegexOption.IGNORE_CASE),
        // German sites: "Staffel 3" (upstream)
        Regex("\\bstaffel\\s*0*([0-9]{1,2})\\b", RegexOption.IGNORE_CASE),
        Regex("\\b([0-9]{1,2})(?:st|nd|rd|th)\\s+season\\b", RegexOption.IGNORE_CASE),
        Regex("\\bs0*([0-9]{1,2})(?:\\s*e[0-9]{1,4})?\\b", RegexOption.IGNORE_CASE),
        Regex("\\bseries\\s*0*([0-9]{1,2})\\b", RegexOption.IGNORE_CASE),
    )
    private val PART_RX = Regex("\\b(?:part|cour|vol(?:ume)?)\\.?\\s*0*([0-9]{1,2})\\b", RegexOption.IGNORE_CASE)
    private val SEASON_WORDS_RX = Regex(
        "\\bseason\\s*[0-9]{1,2}\\b|\\bstaffel\\s*[0-9]{1,2}\\b|\\b[0-9]{1,2}(?:st|nd|rd|th)\\s+season\\b|\\bs[0-9]{1,2}(?:\\s*e[0-9]{1,4})?\\b|\\bseries\\s*[0-9]{1,2}\\b",
        RegexOption.IGNORE_CASE,
    )
    private val EPISODE_RX = Regex("(?:\\bs[0-9]{1,2}\\s*e|\\b[0-9]{1,2}x(?=[0-9]{2,3}\\b)|\\bepisode|\\bfolge|\\bepi|\\bep|\\be|#)\\s*\\.?\\s*0*([0-9]{1,4})(?![0-9])", RegexOption.IGNORE_CASE)
    /** Characters that break a site's search when the extension pastes the words straight into its address. */
    private val QUERY_BREAKERS = Regex("[&#?%:'\"’`!]")

    private val COMBINING_MARKS = Regex("\\p{Mn}+")

    // ── Seasons and episodes in other languages ──
    // Many of the extensions are for sites in other languages: "Temporada 3", "3. Sezon 4. Bölüm", "2 сезон 4 серия", "Odc. 12",
    // "Capítulo 5", "Épisode 7", "الحلقة 4", "12화". Only looked at when the usual words are not there.
    private const val SEASON_ELSEWHERE = "temporadas?|saison|stagione|sezon[aiu]?|сезон[аы]?|seizoen|sasong|saesong|saeson|sesong|kausi|evad|phan|الموسم|موسم|시즌|季"
    private const val EPISODE_ELSEWHERE = "episode|ep|episodio|episodi|episodul|epizod[aey]?|epizode|odcinek|odcinki|odc|capitulos?|cap|bolum|boeluem|серия|серии|сері[яї]|сер|эпизод|епизод|епізод|tap|avsnitt|aflevering|jakso|resz|επεισοδιο|επ|الحلقة|حلقة|ตอนที่|ตอน|화|회|話|话|集|回"
    private val ELSEWHERE = Regex("(?<!\\p{L})(?:($SEASON_ELSEWHERE)|($EPISODE_ELSEWHERE))(?!\\p{L})|(?<![\\p{L}0-9])([0-9]{1,4})(?![0-9])")
    private val LETTER_NUMBER = Regex("(?<=\\p{L})(?=[0-9])|(?<=[0-9])(?=\\p{L})")
    private val ORDINAL = Regex("[第제](?=\\s*[0-9])")
    private val BETWEEN = Regex("[\\s.:#№-]*(?:ª|º|n°|й|я)?[\\s.:#№-]*")

    /** (season, episode) as such a name gives them. The number stands before the word in some languages and after it in others. */
    internal fun numbersElsewhere(name: String): Pair<Int?, Int?> {
        if (name.length > 300 || name.none { it.isDigit() }) return null to null
        val t = java.text.Normalizer.normalize(
            java.text.Normalizer.normalize(name.lowercase(), java.text.Normalizer.Form.NFD).replace(COMBINING_MARKS, ""), java.text.Normalizer.Form.NFC,
        ).let { LETTER_NUMBER.replace(ORDINAL.replace(it, " "), " ") }
        val parts = ELSEWHERE.findAll(t).toList()
        val words = parts.indices.filter { parts[it].groupValues[3].isEmpty() }
        if (words.isEmpty()) return null to null
        fun number(i: Int, beside: Int): Int? {
            val m = parts.getOrNull(i)?.takeIf { it.groupValues[3].isNotEmpty() } ?: return null
            val w = parts[beside]
            val gap = if (i < beside) t.substring(m.range.last + 1, w.range.first) else t.substring(w.range.last + 1, m.range.first)
            val n = m.groupValues[3].toInt()
            return n.takeIf { BETWEEN.matches(gap) && (parts[beside].groupValues[1].isEmpty() || n <= 60) }
        }
        val sides = words.associateWith { number(it - 1, it) to number(it + 1, it) }
        // "2 сезон 4 серия" / "Сезон 2 Серия 4": the word with a number on one side only shows which way round this one is
        val before = sides.values.firstOrNull { (a, b) -> (a == null) != (b == null) }?.let { it.first != null } ?: true
        fun of(group: Int) = words.firstOrNull { parts[it].groupValues[group].isNotEmpty() }?.let { w ->
            val (a, b) = sides.getValue(w)
            if (before) a ?: b else b ?: a
        }
        return of(1) to of(2)
    }
    private val SEASON_WORDS_ELSEWHERE = Regex(
        "(?<![\\p{L}0-9])[0-9]{1,2}\\s*[.-]?\\s*(?:ª|º|й)?\\s*(?:$SEASON_ELSEWHERE)(?!\\p{L})(?!\\s*[0-9]{1,2}(?![0-9]))|(?<!\\p{L})(?:$SEASON_ELSEWHERE)\\s*[.:#№]?\\s*[0-9]{1,2}(?![0-9])",
    )

    /**
     * Lower case with German umlauts spelled out (ä -> ae, ß -> ss) and other accents dropped, so TMDB's "Mädchen für
     * alles" is a site's "Maedchen fuer alles" and "Pokémon" is "Pokemon" (upstream).
     */
    fun fold(s: String): String =
        java.text.Normalizer.normalize(
            java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFC).lowercase()
                .replace("ä", "ae").replace("ö", "oe").replace("ü", "ue").replace("ß", "ss"),
            java.text.Normalizer.Form.NFD,
        ).replace(COMBINING_MARKS, "")

    /** The name without year, brackets, season words, language / quality tags and punctuation: "The Boys (2019) Season 4 Hindi 1080p" -> "the boys". */
    fun baseName(name: String): String = baseNames.of(name) { baseNameNow(it) }
    private val baseNames = Remembered<String>()

    private fun baseNameNow(name: String): String {
        val plain = baseNameOf(name, dropYear = true)
        // A title that IS a year ("1917", "2012", "1899"): with the year taken out nothing was left, an empty name scores 0,
        // and such a film or series could never be matched on any site. The number stays when it is all there is.
        return plain.ifEmpty { baseNameOf(name, dropYear = false) }
    }

    private fun baseNameOf(name: String, dropYear: Boolean): String {
        var t = fold(name).replace("&", " and ")
        t = BRACKETS.replace(t, " ")
        if (dropYear) t = YEAR.replace(t, " ")
        for (rx in SEASON_RANGE_RX) t = rx.replace(t, " ") // "Season 1-3": taken out whole, or the 3 stays as a sequel's number
        t = SEASON_WORDS_RX.replace(t, " ")
        t = SEASON_WORDS_ELSEWHERE.replace(t, " ")
        t = NON_ALNUM.replace(t, " ")
        t = TAG_WORDS.replace(" $t ", " ")
        return NON_ALNUM.replace(t, " ").trim()
    }

    /** Several seasons in one post, the way CineStream reads them: "S01-S03", "S1-3", "Season 1-4", "Seasons 1 to 3", "Season 1 & 2". */
    private val SEASON_RANGE_RX = listOf(
        Regex("\\bs0*([0-9]{1,2})\\s*(?:-|–|~|to)\\s*s?0*([0-9]{1,2})\\b", RegexOption.IGNORE_CASE),
        Regex("\\bseasons?\\s*0*([0-9]{1,2})\\s*(?:-|–|~|to|&|and)\\s*(?:season\\s*)?0*([0-9]{1,2})\\b", RegexOption.IGNORE_CASE),
    )
    fun seasonRange(name: String?): IntRange? {
        val n = name ?: return null
        for (rx in SEASON_RANGE_RX) rx.find(n)?.let { m ->
            val a = m.groupValues[1].toIntOrNull() ?: return@let
            val b = m.groupValues[2].toIntOrNull() ?: return@let
            if (a in 0..60 && b in a + 1..60) return a..b
        }
        return null
    }

    /** "S02E05" in an episode's name -> 2 (sites that leave the episode's season empty but write it in the name). */
    private val EP_SEASON_RX = Regex("\\bs0*([0-9]{1,2})\\s*e\\s*0*[0-9]{1,4}\\b", RegexOption.IGNORE_CASE)
    /** "2x03" (not "1920x1080") */
    private val EP_SEASON_X_RX = Regex("(?<![0-9a-z])0*([0-9]{1,2})x[0-9]{2,3}(?![0-9])", RegexOption.IGNORE_CASE)
    /** "Season 5 Episode 2", "Season 5 - Ep 2" */
    private val EP_SEASON_WORDS_RX = Regex("\\bseason\\s*0*([0-9]{1,2})\\b[^0-9]{0,6}\\bep", RegexOption.IGNORE_CASE)
    fun seasonOfEpisodeName(name: String?): Int? = name?.let {
        EP_SEASON_WORDS_RX.find(it)?.groupValues?.get(1)?.toIntOrNull() ?: EP_SEASON_RX.find(it)?.groupValues?.get(1)?.toIntOrNull() ?: EP_SEASON_X_RX.find(it)?.groupValues?.get(1)?.toIntOrNull()
            ?: numbersElsewhere(it).let { (s, e) -> s.takeIf { e != null } }
    }

    /**
     * A year written in the name ("Movie (2019)"), when the site gave none: the one in brackets, else the last. A year that belongs to
     * the title itself ("1917", "Wonder Woman 1984", "Blade Runner 2049") is not the film's.
     */
    fun yearOf(name: String, title: String = ""): Int? {
        IN_BRACKETS_YEAR.find(name)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
        val own = YEAR.findAll(title).map { it.groupValues[1] }.toMutableList()
        return YEAR.findAll(name).map { it.groupValues[1] }.filterNot { own.remove(it) }.lastOrNull()?.toIntOrNull()
    }
    private val IN_BRACKETS_YEAR = Regex("[\\(\\[]\\s*(19[0-9]{2}|20[0-9]{2})\\s*[\\)\\]]")

    /** The season an entry's title names: "Season 2", "2nd Season", "S02", "Series 2"; "Part 2" only when [allowPart]. */
    fun seasonFromTitle(name: String?, allowPart: Boolean = false): Int? {
        val n = name ?: return null
        for (rx in SEASON_RX) rx.find(n)?.let { m -> m.groupValues[1].toIntOrNull()?.takeIf { it in 1..60 }?.let { return it } }
        numbersElsewhere(n).first?.takeIf { it in 1..60 }?.let { return it }
        if (allowPart) PART_RX.find(n)?.let { m -> return m.groupValues[1].toIntOrNull() }
        return null
    }

    /** "Episode 12", "Ep. 12", "E12", "#12", "S01E12" -> 12; null when the name carries no number. */
    fun episodeNumberFromName(name: String?): Int? {
        val n = name ?: return null
        return EPISODE_RX.find(n)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 0..5000 }
            ?: numbersElsewhere(n).second
            // a site that calls its episodes just "1", "2", "3" or "4. The name"
            ?: BARE_NUMBER_RX.find(n)?.groupValues?.get(1)?.toIntOrNull()
    }
    private val BARE_NUMBER_RX = Regex("^\\s*0*([0-9]{1,4})\\s*(?:$|[.:)]\\s*\\p{L}|\\s[-–]\\s*\\p{L})")

    /** A download of many episodes at once, not an episode. */
    private val PACK_RX = Regex("\\b(?:zip|pack|batch|complete|season|full|all|episodes)\\b", RegexOption.IGNORE_CASE)
    fun isPack(name: String?): Boolean = name != null && PACK_RX.containsMatchIn(name)

    /** The search words without the characters that break URL-pasting sites. */
    fun cleanQuery(q: String): String {
        var t = q.replace("&", " and ")
        t = POSSESSIVE.replace(t, "")
        t = APOSTROPHES.replace(t, "")
        return NON_ALNUM_SPACES.replace(QUERY_BREAKERS.replace(t, " "), " ").trim()
    }
    private val POSSESSIVE = Regex("['’`]s\\b")
    private val APOSTROPHES = Regex("['’`]")
    private val NON_ALNUM_SPACES = Regex("\\s+")

    /**
     * [loose]: CineStream's extra rules (same letters without spaces, the title inside a longer post name, a shorter name
     * with the same year, season packs "S01-S04") - only for the fallback pass, after the strict TMDB-title pass found nothing.
     *
     * 0..1 how well a search result fits [title] / [year] / [season]. The base names are compared; leftover words in the
     * result ("The Boys Presents ...") cost a little each, another season or a far-off year costs a lot.
     */
    fun score(resultName: String, resultYear: Int?, title: String, year: Int?, season: Int?, loose: Boolean = false): Double {
        val br = baseName(resultName)
        val bt = baseName(title)
        if (br.isEmpty() || bt.isEmpty()) return 0.0
        val ry = resultYear ?: yearOf(resultName, title)
        val sameYear = year != null && ry != null && kotlin.math.abs(ry - year) <= 1
        var s = when {
            br == bt -> 1.0
            // the same letters and digits, spaces aside ("Spider-Man" / "Spiderman", "WALL·E" / "Wall E") - CineStream's slug match
            loose && br.replace(" ", "") == bt.replace(" ", "") -> 0.97
            " $br ".startsWith(" $bt ") || " $br ".endsWith(" $bt ") -> {
                val extra = br.split(' ').size - bt.split(' ').size
                (0.88 - 0.06 * (extra - 1).coerceAtLeast(0)).coerceAtLeast(0.55)
            }
            // the whole title inside the post's name ("Watch The Boys Online Free") - CineStream accepts a name that contains the title
            loose && " $br ".contains(" $bt ") -> {
                val extra = br.split(' ').size - bt.split(' ').size
                (0.82 - 0.06 * (extra - 1).coerceAtLeast(0)).coerceAtLeast(0.5)
            }
            // the post's name inside the title ("No Way Home" for "Spider-Man: No Way Home"): fine when the year agrees too
            " $bt ".contains(" $br ") && br.length >= 4 ->
                if (loose && sameYear && br.length >= 6) maxOf(0.7, 0.7 * br.length / bt.length + 0.15) else 0.7 * br.length / bt.length + 0.15
            else -> AnimeMatcher.dice(br, bt) * 0.95
        }
        // word by word: the other film of a series is not this one however alike the names are, and the same words written
        // another way ("KGF 2" / "K.G.F: Chapter 2") are the same name
        when (TitleCompare.fit(title, br)) {
            TitleCompare.Fit.OTHER -> return minOf(s, 0.3)
            // "Venom 3 (2024)" for "Venom: The Last Dance" of 2024
            TitleCompare.Fit.NUMBERED -> return if (year != null && ry == year && (rsOf(resultName) ?: season) == season) 0.7 else minOf(s, 0.3)
            TitleCompare.Fit.SAME -> s = maxOf(s, 0.97)
            // a part of the name that has its number ("Stree 2" for "Stree 2: Sarkate Ka Aatank"), or its year
            TitleCompare.Fit.SHORTER -> if (TitleCompare.form(title).numbers.any { it >= 2 && it in TitleCompare.form(br).numbers }) s = maxOf(s, 0.85)
                else if (year != null && ry == year && br.length >= 5) s = maxOf(s, 0.72)
            // more than a very short name says little ("Pitch Up" for "Up")
            TitleCompare.Fit.LONGER -> if (bt.length < 5 && !bt.contains(' ')) s = minOf(s, 0.5)
        }
        if (year != null && ry != null) {
            val d = ry - year
            when {
                d == 0 -> s += 0.05
                kotlin.math.abs(d) <= 1 -> {}
                // a later season's post carries that season's year
                season != null && d > 0 -> {}
                // a movie of another year is another film (remake); a series page may carry an earlier year
                season == null -> s -= 0.45
                else -> s -= 0.3
            }
        }
        // a post with several seasons ("S01-S03") holds every season of its range
        val range = seasonRange(resultName)
        if (range != null) {
            if (season != null) { if (season in range) s += 0.03 else s -= 0.5 }
            return s.coerceIn(0.0, 1.0)
        }
        val rs = seasonFromTitle(resultName)
        if (season != null && rs != null && rs != season) s -= 0.5
        if (season == null && rs != null && rs > 1) s -= 0.3
        if (season != null && rs != null && rs == season) s += 0.03
        return s.coerceIn(0.0, 1.0)
    }

    /** Words a site puts around a title that say nothing about which title it is. */
    private val SAID_AROUND = setOf("marvel", "marvels", "studios", "dc", "netflix", "amazon", "prime", "disney", "hbo", "max", "hulu", "apple", "tv", "the", "a", "an",
        "show", "series", "serie", "web", "movie", "film", "drama", "full", "watch", "online", "free", "hd", "download", "us", "uk", "s")

    /** [title] is one word of up to four letters, and [name] (a base name) has other words around it that make it another title. */
    fun saysLittle(title: String, name: String): Boolean {
        val t = baseName(title)
        return t.length < 5 && ' ' !in t && name.split(' ').any { it != t && it.isNotEmpty() && it !in SAID_AROUND }
    }

    private fun rsOf(name: String): Int? = seasonFromTitle(name)

    /** Results that fit, best first ([minScore] and above), at most [limit]. */
    fun rank(results: List<SearchResult>, title: String, year: Int?, season: Int?, minScore: Double = 0.6, limit: Int = 6, loose: Boolean = false): List<SearchResult> =
        results.distinctBy { it.url }
            .map { it to score(it.name, it.year, title, year, season, loose) }
            .filter { it.second >= minScore }
            .sortedByDescending { it.second }
            .take(limit)
            .map { it.first }

    /** How a page numbers its episodes, compared with TMDB's season sizes. */
    enum class Numbering { TMDB, ABSOLUTE, ENTRY, UNKNOWN }

    fun numberOf(ep: MediaInfoEpisode): Int? = ep.episode ?: episodeNumberFromName(ep.name)

    /**
     * TMDB: several seasons whose sizes match TMDB's (2 or more within 1). ABSOLUTE: one list longer than TMDB's first season
     * (One Piece 1..1100). ENTRY: one season entry numbered from 1. UNKNOWN without TMDB sizes or episodes.
     */
    fun numbering(episodes: List<MediaInfoEpisode>?, tmdbCounts: Map<Int, Int>?): Numbering {
        val list = episodes.orEmpty()
        if (list.isEmpty() || tmdbCounts.isNullOrEmpty()) return Numbering.UNKNOWN
        val seasons = list.groupBy { it.season ?: 1 }
        if (seasons.size >= 2) {
            val equal = seasons.count { (s, eps) -> tmdbCounts[s]?.let { kotlin.math.abs(it - eps.size) <= 1 } == true }
            return if (equal >= 2) Numbering.TMDB else Numbering.ENTRY
        }
        val maxNo = list.mapNotNull { numberOf(it) }.maxOrNull() ?: list.size
        val first = tmdbCounts[1] ?: return Numbering.UNKNOWN
        return if (maxNo > first + maxOf(2, first / 10)) Numbering.ABSOLUTE else Numbering.ENTRY
    }

    /** The list in viewing order: by air date when every episode has one, reversed when the numbers count down. */
    fun ordered(episodes: List<MediaInfoEpisode>): List<MediaInfoEpisode> {
        if (episodes.size < 2) return episodes
        // No numbers but dates: the site's own order is the viewing order (a date can be when the site uploaded the
        // episode, not when it aired - AnimePahe), only a list that runs newest first is turned around
        if (episodes.all { numberOf(it) == null } && episodes.all { it.releasedMs != null })
            return if (episodes.first().releasedMs!! > episodes.last().releasedMs!!) episodes.reversed() else episodes
        val nums = episodes.mapNotNull { numberOf(it) }
        if (nums.size >= 2 && nums.first() > nums.last()) return episodes.reversed()
        return episodes
    }

    /**
     * The episode [season]x[episode] of a series page. [entrySeason] is the season the entry's title names (sites that list
     * each season on its own and leave the episodes' season empty); [absolute] is the running number (all earlier seasons +
     * this one) for pages that number the whole show in one list.
     */
    fun findSeriesEpisode(episodes: List<MediaInfoEpisode>?, season: Int, episode: Int, entrySeason: Int?, absolute: Int?, tmdbCounts: Map<Int, Int>? = null): MediaInfoEpisode? {
        val list = episodes.orEmpty()
        if (list.isEmpty()) return null
        val noSeasons = list.all { it.season == null }
        fun number(e: MediaInfoEpisode) = numberOf(e) ?: inLink(e.dataUrl)?.second
        fun effSeason(e: MediaInfoEpisode) = e.season ?: seasonOfEpisodeName(e.name) ?: inLink(e.dataUrl)?.first ?: (if (noSeasons) entrySeason else null) ?: 1
        // One number several times: the extension put all seasons in one list and left out which is which (or called them all
        // "season 1"). The first "episode 4" of such a list was taken for season 1 - on a page that starts with the newest season
        // it is the newest season's.
        if (repeats(list)) {
            val linked = list.map { inLink(it.dataUrl)?.first }
            if (linked.all { it != null } && linked.distinct().size > 1)
                return list.indices.firstOrNull { linked[it] == season && number(list[it]) == episode }?.let { list[it] }
            val parts = parts(list)
            bySeasonSize(parts, tmdbCounts)?.let { bySeason -> return bySeason[season]?.firstOrNull { number(it) == episode } }
            if (season == 1 && parts.size > 1 && countsDown(list)) return parts.last().firstOrNull { effSeason(it) == 1 && number(it) == episode }
        }
        list.firstOrNull { effSeason(it) == season && number(it) == episode }?.let { return it }
        // a season's own entry ("The Boys Season 4") whose episodes the extension labels "season 1", because it is the only one there
        if (entrySeason == season && season > 1 && list.all { effSeason(it) == 1 }) list.firstOrNull { number(it) == episode }?.let { return it }
        // a one-list page of the whole show
        if (absolute != null && season > 1) list.firstOrNull { effSeason(it) == 1 && number(it) == absolute }?.let { return it }
        // no numbers at all: the position, on a page that is this season (or the only season)
        if (list.all { number(it) == null } && (entrySeason == season || (season == 1 && entrySeason == null))) {
            return ordered(list).getOrNull(episode - 1)
        }
        return null
    }

    private val LINK_SXE = listOf(
        Regex("(?<![a-z0-9])s(?:eason)?[ _.=/-]*0*([0-9]{1,2})[ _./-]*e(?:p(?:isode)?)?[ _.=/-]*0*([0-9]{1,4})(?![0-9])"),
        Regex("(?<![a-z0-9])(?<![0-9]\\.)0*([1-9][0-9]?)x0*(?!26[45])([0-9]{1,3})(?![0-9a-z])"), // (not "5.1x264")
    )
    private val LINK_SEASON = Regex("(?<![a-z0-9])(?:season|saison|temporada|staffel|sezon)(?:_?number)?[\"' ]*[:=/_-]+[\"' ]*0*([0-9]{1,2})(?![0-9])")
    private val inLinks = Remembered<Pair<Int?, Int?>>(4_000)

    /** Season and episode as the episode's own link writes them (".../the-boys-3x4/", "...S03E04...", "season-3/episode-4"); null when it does not, or names several. */
    internal fun inLink(dataUrl: String): Pair<Int?, Int?>? {
        if (dataUrl.length > 4_000) return null
        return inLinks.of(dataUrl) {
            val t = it.lowercase()
            val both = LINK_SXE.flatMap { rx -> rx.findAll(t).map { m -> m.groupValues[1].toInt() to m.groupValues[2].toInt() } }.distinct()
            if (both.size == 1) both[0].first to both[0].second
            else if (both.isNotEmpty()) null to null
            else LINK_SEASON.findAll(t).map { m -> m.groupValues[1].toInt() }.distinct().toList().singleOrNull() to null
        }.takeIf { it.first != null || it.second != null }
    }

    /** True when a season of [list] has the same episode number twice (subbed and dubbed lists apart). */
    fun repeats(list: List<MediaInfoEpisode>): Boolean {
        val seen = HashSet<Triple<Int, Int, String?>>()
        return list.any { e -> numberOf(e)?.let { n -> !seen.add(Triple(e.season ?: seasonOfEpisodeName(e.name) ?: 1, n, e.variant)) } == true }
    }

    private val KIND_RX = Regex("(?<![0-9])(?:360|480|540|720|1080|2160)p?(?![0-9])|4k|(?<![a-z])(?:dub|sub|hindi|english|tamil|telugu|japanese|korean)(?:bed|s)?(?![a-z])")

    private fun countsDown(list: List<MediaInfoEpisode>): Boolean {
        val n = list.mapNotNull { numberOf(it) }
        return n.zipWithNext().count { (a, b) -> b == a - 1 } > n.zipWithNext().count { (a, b) -> b == a + 1 }
    }

    /** The list cut where its numbers start again. */
    private fun parts(list: List<MediaInfoEpisode>): List<List<MediaInfoEpisode>> {
        val down = countsDown(list)
        val out = ArrayList<MutableList<MediaInfoEpisode>>()
        var last: Int? = null
        for (e in list) {
            val n = numberOf(e)
            val again = n != null && last != null && (if (down) n >= last else n <= last)
            if (out.isEmpty() || again) out += ArrayList<MediaInfoEpisode>()
            out.last() += e
            if (n != null) last = n
        }
        return out
    }

    /**
     * Which season each part is, when the parts are as long as TMDB's seasons (the last one may still be running). Read forwards or
     * backwards; where both fit, a list that counts down starts with the newest season. Null when they do not fit: nothing is guessed.
     */
    private fun bySeasonSize(parts: List<List<MediaInfoEpisode>>, tmdbCounts: Map<Int, Int>?): Map<Int, List<MediaInfoEpisode>>? {
        val counts = tmdbCounts?.filterKeys { it > 0 } ?: return null
        if (parts.size < 2 || parts.size > counts.size || parts.flatten().any { it.variant != null && it.variant != parts[0][0].variant }) return null
        // the same episodes once per quality or language are not seasons
        fun kind(e: MediaInfoEpisode) = KIND_RX.findAll((e.name.orEmpty() + " " + e.dataUrl.take(1_500)).lowercase()).map { it.value }.toSet()
        if (parts.map { kind(it[0]) }.distinct().size > 1) return null
        fun fits(p: List<List<MediaInfoEpisode>>) = p.withIndex().all { (i, eps) ->
            val want = counts[i + 1] ?: return@all false
            val have = eps.mapNotNull { numberOf(it) }.maxOrNull() ?: return@all false
            if (i == p.size - 1) have <= want + 1 else kotlin.math.abs(have - want) <= 1
        }
        val back = parts.reversed()
        val pick = when (fits(parts) to fits(back)) {
            true to true -> if (countsDown(parts.flatten())) back else parts
            true to false -> parts
            false to true -> back
            else -> return null
        }
        return pick.withIndex().associate { (i, eps) -> i + 1 to eps }
    }
}

/**
 * A match an extension confirmed (the episode was found on that page): next time the same title / season is asked of that
 * extension, its page is tried first and the search is skipped when it still has the episode. Kept on the device for 5 days.
 */
object MatchMemory {
    private const val TTL_MS = 5L * 24 * 3600_000
    private val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
    @kotlinx.serialization.Serializable
    private data class Hit(val url: String, val name: String, val at: Long)
    private val map = ConcurrentHashMap<String, Hit>()
    @Volatile private var file: File? = null
    private val lock = Any()

    fun init(cacheDir: String) {
        val f = File(cacheDir, "match_memory.json")
        file = f
        runCatching { if (f.exists()) map.putAll(json.decodeFromString<Map<String, Hit>>(f.readText())) }
        val now = System.currentTimeMillis()
        map.entries.removeIf { now - it.value.at > TTL_MS }
    }

    /** "extension|scheme:key|season" (season 0 for movies). */
    fun key(api: String, id: String, season: Int?): String? {
        val ext = ExternalIds.parse(id) ?: return null
        return "$api|${ext.scheme}:${ext.key}|${season ?: 0}"
    }

    fun get(key: String?): Pair<String, String>? {
        val h = map[key ?: return null] ?: return null
        if (System.currentTimeMillis() - h.at > TTL_MS) { map.remove(key); return null }
        return h.url to h.name
    }

    fun put(key: String?, url: String, name: String) {
        val k = key ?: return
        val old = map[k]
        if (old != null && old.url == url && System.currentTimeMillis() - old.at < 12 * 3600_000L) return
        if (map.size > 5_000) map.entries.sortedBy { it.value.at }.take(1_500).forEach { map.remove(it.key) }
        map[k] = Hit(url, name, System.currentTimeMillis())
        save()
    }

    fun forget(key: String?) { if (key != null && map.remove(key) != null) save() }

    private val savePlanned = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Written a few seconds later, once, for everything that changed meanwhile. Every confirmed match used to rewrite the whole
     * file (up to 5,000 entries) right there on the search's own thread - with thirty extensions answering, thirty times a search.
     */
    private fun save() {
        if (file == null || !savePlanned.compareAndSet(false, true)) return
        Thread({
            runCatching { Thread.sleep(5_000) }
            savePlanned.set(false)
            val f = file ?: return@Thread
            runCatching { synchronized(lock) { f.writeTextAtomic(json.encodeToString(map.toMap())) } }
        }, "match-memory-save").apply { isDaemon = true; start() }
    }
}


/**
 * Movies and series: links by which an extension built on TMDB (StreamPlay, Eclipsia, ...) opens a title, the same for every
 * title but its id - learned from matches whose page confirmed the id ("https://x/movie/{tmdb}", "{\"id\":{tmdb},...}").
 * A link that also carries the title's name, year or poster is never learned (it would bring the old title along).
 * Kept per extension and kind (movie / series), at most 3 each, on disk.
 */
object IdLinks {
    private const val TTL_MS = 30L * 24 * 3600_000
    private val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
    @kotlinx.serialization.Serializable
    private data class Tpl(val tpl: String, val hits: Int, val at: Long)
    private val map = ConcurrentHashMap<String, List<Tpl>>()
    @Volatile private var file: File? = null
    private val lock = Any()

    fun init(cacheDir: String) {
        val f = File(cacheDir, "id_links.json")
        file = f
        runCatching { if (f.exists()) map.putAll(json.decodeFromString<Map<String, List<Tpl>>>(f.readText())) }
        val now = System.currentTimeMillis()
        map.replaceAll { _, l -> l.filter { now - it.at < TTL_MS } }
        map.entries.removeIf { it.value.isEmpty() }
    }

    private fun kind(type: String) = if (type == "movie") "movie" else "series"

    private fun decoded(u: String) = runCatching { java.net.URLDecoder.decode(u, "UTF-8") }.getOrDefault(u)

    private fun tmdbRx(tmdb: String, type: String): Regex {
        val path = if (type == "movie") "movie" else "tv"
        return Regex("(?:tmdb[a-z_]*|(?<![a-z])id|/$path)[\"'\\s:=/_-]{1,4}" + Regex.escape(tmdb) + "(?![0-9])", RegexOption.IGNORE_CASE)
    }
    private fun imdbRx(imdb: String) = Regex("(?<![0-9a-z])" + Regex.escape(imdb) + "(?![0-9])", RegexOption.IGNORE_CASE)

    /** Whether [url] carries the IMDb id, or the TMDB id where it is named as one (not a bare number elsewhere). */
    fun carriesId(url: String, imdb: String?, tmdb: String?, type: String): Boolean {
        val u = decoded(url)
        return (imdb != null && imdbRx(imdb).containsMatchIn(u)) || (tmdb != null && tmdbRx(tmdb, type).containsMatchIn(u))
    }

    fun learn(api: String, type: String, url: String, imdb: String?, tmdb: String?, title: String, year: Int?) {
        val tpl = when {
            imdb != null && imdbRx(imdb).findAll(url).count() == 1 -> url.replace(imdbRx(imdb), "{imdb}")
            tmdb != null && tmdbRx(tmdb, type).findAll(url).count() == 1 -> {
                val m = tmdbRx(tmdb, type).find(url)!!
                url.substring(0, m.range.last + 1 - tmdb.length) + "{tmdb}" + url.substring(m.range.last + 1)
            }
            else -> return
        }
        val rest = decoded(tpl).lowercase()
        // the title's own name, year or poster in the link: not a link for every title
        val words = title.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length >= 4 }
        if (words.any { rest.contains(it) }) return
        if (year != null && rest.contains(year.toString())) return
        if (rest.contains("image.tmdb") || rest.contains("poster") || rest.contains(".jpg") || rest.contains(".png")) return
        if (rest.length > 600) return
        val key = "$api|${kind(type)}"
        val now = System.currentTimeMillis()
        val old = map[key].orEmpty()
        val same = old.find { it.tpl == tpl }
        val next = (listOf(Tpl(tpl, (same?.hits ?: 0) + 1, now)) + old.filter { it.tpl != tpl })
            .sortedByDescending { it.hits }.take(3)
        if (same != null && now - same.at < 12 * 3600_000L) { map[key] = next; return }
        if (map.size > 2_000) map.clear()
        map[key] = next
        save()
    }

    /** The learned links of [api] filled with this title's ids (most used first). */
    fun linksFor(api: String, type: String, imdb: String?, tmdb: String?): List<String> =
        map["$api|${kind(type)}"].orEmpty().mapNotNull { t ->
            when {
                t.tpl.contains("{imdb}") && imdb != null -> t.tpl.replace("{imdb}", imdb)
                t.tpl.contains("{tmdb}") && tmdb != null -> t.tpl.replace("{tmdb}", tmdb)
                else -> null
            }
        }.distinct()

    private val savePlanned = java.util.concurrent.atomic.AtomicBoolean(false)
    private fun save() {
        if (file == null || !savePlanned.compareAndSet(false, true)) return
        Thread({
            runCatching { Thread.sleep(5_000) }
            savePlanned.set(false)
            val f = file ?: return@Thread
            runCatching { synchronized(lock) { f.writeTextAtomic(json.encodeToString(map.toMap())) } }
        }, "id-links-save").apply { isDaemon = true; start() }
    }
}
