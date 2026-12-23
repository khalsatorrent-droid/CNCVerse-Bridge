package com.cncverse.stremiobridge.server

/**
 * Whether two names can be the same film or series, word by word - next to [TitleMatch.score], which says how alike they look.
 * "Kill Bill Volume 2" looks almost exactly like "Kill Bill: Vol. 1", and "The Lord of the Rings: The Two Towers" more like "...: The
 * Fellowship of the Ring" than not; both were opened, and played, when a site did not have the right one. And the other way round:
 * "KGF 2" is "K.G.F: Chapter 2", "The Godfather 2" is "The Godfather Part II", and those were not found.
 */
object TitleCompare {
    private val SPLIT = Regex("[^\\p{L}\\p{N}]+")
    private val APOSTROPHE = Regex("['’`]")
    private val OWN = Regex("(\\p{L}+)['’`]s\\b", RegexOption.IGNORE_CASE)
    private val SMALL = setOf("the", "a", "an", "of", "and", "in", "on", "at", "to", "for", "with", "s")
    private val PART_WORDS = setOf("part", "chapter", "vol", "volume", "ch", "pt", "cour", "episode")
    private val NUMBER_WORDS = mapOf("one" to 1, "two" to 2, "three" to 3, "four" to 4, "five" to 5, "six" to 6, "seven" to 7, "eight" to 8, "nine" to 9, "ten" to 10,
        "eleven" to 11, "twelve" to 12, "thirteen" to 13)
    private val ROMAN = mapOf("i" to 1, "ii" to 2, "iii" to 3, "iv" to 4, "v" to 5, "vi" to 6, "vii" to 7, "viii" to 8, "ix" to 9, "x" to 10)
    /** Roman numbers that are not a word or a letter by themselves. */
    private val CLEAR_ROMAN = setOf("ii", "iii", "iv", "vi", "vii", "viii", "ix")
    private val BRANDS = Regex("^(marvel|dc|disney|netflix|tom clancy|stephen king|zack snyder|tyler perry|guillermo del toro|lee cronin|roald dahl|agatha christie)(['’`]?s)?\\s+(?=\\S)", RegexOption.IGNORE_CASE)

    /** What sites write into a name that is not a word of it, next to the languages and qualities [TitleMatch.baseName] takes out. */
    private val NOISE = setOf(
        "all", "season", "seasons", "episode", "tv", "show", "series", "movie", "film", "full", "official", "online", "free", "watch", "download",
        "netflix", "amazon", "prime", "video", "hbo", "hotstar", "zee5", "sonyliv", "jiocinema", "hulu", "original", "originals", "ott", "rip", "print", "hq", "clean", "version",
    )
    private fun isYear(w: String) = w.length == 4 && (w.startsWith("19") || w.startsWith("20")) && w.all { it.isDigit() }

    /** The words and the sequel numbers of a name ("Dune: Part Two" -> [dune] + {2}). */
    class Form(val words: List<String>, val numbers: Set<Int>)

    private fun rawTokens(s: String): List<String> {
        val t = SPLIT.split(TitleMatch.fold(s).replace(APOSTROPHE, "").replace("&", " and ")).filter { it.isNotEmpty() }
        // "k g f" (K.G.F) -> "kgf"
        val out = ArrayList<String>()
        var i = 0
        while (i < t.size) {
            var j = i
            // and "9 1 1" (9-1-1) -> "911"
            while (j < t.size && t[j].length == 1 && t[j][0].isLetter() == t[i][0].isLetter()) j++
            if (j - i >= 2) { out += t.subList(i, j).joinToString(""); i = j } else { out += t[i]; i++ }
        }
        return out
    }

    fun form(name: String): Form = forms.of(name) { formNow(it) }
    private val forms = Remembered<Form>()

    private fun formNow(name: String): Form {
        val t = rawTokens(name)
        val words = ArrayList<String>()
        val numbers = LinkedHashSet<Int>()
        for ((i, w) in t.withIndex()) {
            val afterPart = i > 0 && t[i - 1] in PART_WORDS
            val n = when {
                w.all { it.isDigit() } -> w.toIntOrNull()?.takeIf { it in 1..30 && i > 0 }
                afterPart -> NUMBER_WORDS[w] ?: ROMAN[w]
                i > 0 && w in CLEAR_ROMAN -> ROMAN[w]
                else -> null
            }
            when {
                n != null -> numbers += n
                w in PART_WORDS && i + 1 < t.size && t[i + 1].let { x -> x.toIntOrNull() != null || x in NUMBER_WORDS || x in ROMAN } -> {}
                w !in SMALL -> words += w
            }
        }
        // a name made of small words only ("It", "Us", "The A") keeps them
        return Form(words.ifEmpty { t.filter { it.toIntOrNull() == null } }.ifEmpty { t }, numbers)
    }

    private fun squeeze(w: String): String = buildString { for (c in w) if (isEmpty() || last() != c) append(c) }

    private fun near(a: String, b: String): Boolean {
        if (a == b) return true
        if (a.length <= 2 && NUMBER_WORDS[b]?.toString() == a || b.length <= 2 && NUMBER_WORDS[a]?.toString() == b) return true // 3 / Three
        if (a.any { it.isDigit() } || b.any { it.isDigit() }) return false
        if (squeeze(a) == squeeze(b)) return true // Baahubali / Bahubali
        if (minOf(a.length, b.length) < 5 || kotlin.math.abs(a.length - b.length) > 1) return false
        // one letter more, less or different
        var i = 0; var j = 0; var diff = 0
        while (i < a.length && j < b.length) {
            if (a[i] == b[j]) { i++; j++; continue }
            if (++diff > 1) return false
            if (a.length > b.length) i++ else if (b.length > a.length) j++ else { i++; j++ }
        }
        return diff + (a.length - i) + (b.length - j) <= 1
    }

    /** What [name] lacks of [title]'s words and what it has more, after spellings, joined words and initials are matched up. */
    class Diff(val missing: List<String>, val extra: List<String>)

    private fun diff(title: List<String>, name: List<String>): Diff {
        val missing = title.toMutableList()
        val extra = name.toMutableList()
        fun drop(list: MutableList<String>, part: List<String>) = part.forEach { list.remove(it) }
        for (w in title.toList()) { val hit = extra.firstOrNull { near(it, w) }; if (hit != null) { extra.remove(hit); missing.remove(w) } }
        // written together or apart: "Spiderman" / "Spider Man", "WallE" / "Wall E"
        fun joined(long: MutableList<String>, whole: List<String>, short: MutableList<String>) {
            for (w in short.toList()) for (len in 2..3) {
                val at = (0..whole.size - len).firstOrNull { i -> near(whole.subList(i, i + len).joinToString(""), w) } ?: continue
                short.remove(w); drop(long, whole.subList(at, at + len)); break
            }
        }
        joined(missing, title, extra)
        joined(extra, name, missing)
        return Diff(missing, extra)
    }

    /** "LOTR The Two Towers": initials of the title's first words count as those words. */
    private fun spellOut(title: String, name: List<String>, words: List<String>): List<String> {
        val all = rawTokens(title)
        return name.flatMap { w ->
            if (w.length !in 3..6 || w in words) return@flatMap listOf(w)
            val at = (0..all.size - w.length).firstOrNull { i -> all.subList(i, i + w.length).joinToString("") { it.take(1) } == w }
            if (at == null) listOf(w) else all.subList(at, at + w.length).filter { it !in SMALL }
        }
    }

    enum class Fit { SAME, LONGER, SHORTER, NUMBERED, OTHER }

    /**
     * How [name] (a site's entry, already without year, quality and season words) relates to [title]:
     * SAME; LONGER = all of the title and more ("The Boys Presents Diabolical"); SHORTER = only a part of it ("No Way Home");
     * NUMBERED = the title has no number and the name adds one ("Venom 3" for "Venom: The Last Dance", but also "Drishyam 2" for
     * "Drishyam"): only the year can tell; OTHER = another film: other words in place of the title's, or another sequel number.
     */
    fun fit(title: String, name: String): Fit {
        val plain = fitOf(title, name)
        if (plain == Fit.SAME) return plain
        // "Marvel's Daredevil" is "Daredevil" on most sites, and "Marvel's Avengers Endgame" is "Avengers: Endgame"
        val t = withoutBrand(title); val n = withoutBrand(name)
        if (t == null && n == null) return plain
        return minOf(plain, fitOf(t ?: title, n ?: name))
    }

    private fun fitOf(title: String, name: String): Fit {
        var t = form(title)
        var n0 = form(name)
        // "Ocean's Eleven" / "Ocean's 11"
        t.words.firstOrNull { NUMBER_WORDS[it] in n0.numbers && t.numbers.isEmpty() }?.let { w -> t = Form(t.words - w, setOf(NUMBER_WORDS[w]!!)) }
        n0.words.firstOrNull { NUMBER_WORDS[it] in t.numbers && n0.numbers.isEmpty() }?.let { w -> n0 = Form(n0.words - w, setOf(NUMBER_WORDS[w]!!)) }
        val n = Form(spellOut(title, n0.words, t.words), n0.numbers)
        val d = diff(t.words, n.words).let { d ->
            // a year in the title ("Wonder Woman 1984") is taken out of the names it is compared with
            Diff(if (t.words.size > 1) d.missing.filterNot { isYear(it) } else d.missing, d.extra.filterNot { it in NOISE || (isYear(it) && n0.words.size > 1) })
        }
        if (d.missing.isNotEmpty() && d.extra.isNotEmpty()) return Fit.OTHER
        // the words after ":" or " - ": they name the film also without its number ("Baahubali The Conclusion")
        val sub = lastPart(title)?.let { form(it).words }.orEmpty().filter { it in t.words.drop(1) }
        val subMatched = sub.isNotEmpty() && sub.none { it in d.missing }
        val a = t.numbers; val b = n.numbers
        when {
            a.isNotEmpty() && b.isNotEmpty() && a.none { it in b } -> if (!(a.max() == 1 && subMatched)) return Fit.OTHER
            // the second film asked for, a name without number: the first one - unless its subtitle is there
            a.isNotEmpty() && b.isEmpty() && a.max() >= 2 && !subMatched -> return Fit.OTHER
            // a number the title does not have: "Drishyam 2" is not "Drishyam", but "Avengers 4 Endgame" is "Avengers: Endgame"
            a.isEmpty() && b.isNotEmpty() && b.max() >= 2 && !subMatched && (d.missing.isNotEmpty() || t.words.size < 4) -> {
                val headThere = form(title.split(SEPARATOR).first()).words.none { it in d.missing }
                return if (d.extra.isEmpty() && headThere) Fit.NUMBERED else Fit.OTHER
            }
        }
        return when { d.missing.isNotEmpty() -> Fit.SHORTER; d.extra.isNotEmpty() -> Fit.LONGER; else -> Fit.SAME }
    }

    private val INNER_SIGN = Regex("[\\p{L}\\p{N}][-·.][\\p{L}\\p{N}]")
    private val SEPARATOR = Regex(":\\s*|\\s[-–—]\\s+")

    /**
     * Fewer words of a name without a subtitle, for a site that found nothing for the whole of it: the last two of a longer one
     * ("Detective Pikachu"), else the longest ("Singham" for "Singham Again").
     */
    fun fewerWords(title: String): String? {
        if (lastPart(title) != null) return null
        val w = form(title).words
        if (w.size >= 3) w.takeLast(2).takeIf { l -> l.any { it.length >= 5 } }?.let { return it.joinToString(" ") }
        return if (w.size >= 2) w.maxBy { it.length }.takeIf { it.length >= 5 } else null
    }

    /** What stands after the ":" or " - " and names the film: "The Empire Strikes Back", not "Part One". */
    private fun head(title: String) = title.split(SEPARATOR).first()

    fun lastPart(title: String): String? =
        title.split(SEPARATOR).drop(1).map { it.trim() }.lastOrNull { p -> form(p).words.any { it !in PART_WORDS && it.toIntOrNull() == null && it.length >= 2 } }

    /** "Marvel's Daredevil" -> "Daredevil"; null when there is no such name in front. */
    fun withoutBrand(title: String): String? = BRANDS.replace(title.trim(), "").takeIf { it != title.trim() && it.length >= 4 }

    /**
     * What to type into a site's search box when [title] itself found nothing, the most useful first. A site's search mostly wants
     * every typed word in the name, so fewer words find more: the subtitle alone ("No Way Home": found as "Spiderman ..." and
     * "Spider-Man ..."), or the name without its number ("Godfather": found as "Part 2", "II" and "2").
     */
    fun queries(title: String): List<String> {
        val out = LinkedHashSet<String>()
        val t = form(title)
        val spoken = rawTokens(title)
        val sub = lastPart(title)?.let { s -> rawTokens(s).dropWhile { it == "the" || it == "a" } }.orEmpty()
        val subWords = lastPart(title)?.let { form(it).words }.orEmpty()
        // a sign between two letters ("WALL·E"): sites write a hyphen or nothing there
        out += spoken.joinToString(" ")
        if ('.' in head(title)) out += TitleMatch.cleanQuery(title) // "K.G.F Chapter 2"
        if (INNER_SIGN.containsMatchIn(title) && title.none { it.isWhitespace() }) {
            if ('·' in title) out += title.replace('·', '-').lowercase()
            out += spoken.joinToString("")
        }
        if (subWords.size >= 2 || subWords.any { it.length >= 7 }) {
            // without its own "part one"
            val cut = sub.indexOfFirst { it in PART_WORDS }.let { if (it > 0) sub.take(it) else sub }
            out += cut.joinToString(" ")
        }
        val head = title.split(SEPARATOR).first().let { withoutBrand(it) ?: it }
        val headWords = rawTokens(head).dropWhile { it == "the" || it == "a" }.let { l ->
            val i = l.indexOfFirst { x -> x in PART_WORDS || x in CLEAR_ROMAN || (x.toIntOrNull() ?: 99) in 1..30 }
            if (i > 0) l.take(i) else l
        }
        if (headWords.isNotEmpty()) out += shortest(head, headWords)
        if (t.numbers.isNotEmpty() && headWords.isNotEmpty())
            out += (if (headWords.size >= 3) headWords.first { it !in SMALL || headWords.all { x -> x in SMALL } } else headWords.joinToString(" ")) + " " + t.numbers.max()
        // Indian names: "Pathaan" is "Pathan" and "Bhulaiyaa" is "Bhulaiya" on many sites
        if (spoken.any { "aa" in it }) out += (headWords.ifEmpty { spoken }).joinToString(" ").replace("aa", "a")
        return out.filter { it.length >= 2 }
    }

    /** The words of [name] every spelling of it has next to each other: not across an "&" / "and", nor an apostrophe. */
    private fun shortest(name: String, words: List<String>): String {
        val own = OWN.find(TitleMatch.fold(name))?.groupValues?.get(1)
        if (own != null && "and" !in words) {
            if (own.length >= 5) return own
            words.drop(words.indexOf(own + "s") + 1).takeIf { r -> r.any { it.length >= 5 } }?.let { return it.joinToString(" ") }
        }
        val parts = ArrayList<List<String>>()
        var from = 0
        for (i in 0..words.size) if (i == words.size || words[i] == "and") { if (i > from) parts += words.subList(from, i); from = i + 1 }
        val best = if (parts.size <= 1) words else parts[0].takeIf { p -> p.count { it !in SMALL } >= 2 } ?: parts.maxBy { p -> p.sumOf { it.length } }
        if (best.size < 4) return best.joinToString(" ")
        // up to the second word that says something: "guardians of the galaxy", "how to train"
        var seen = 0
        return best.takeWhile { w -> seen < 2 && true.also { if (w !in SMALL) seen++ } }.joinToString(" ")
    }

    /** One of TMDB's other titles for a search box. */
    fun queryOf(other: String): String = rawTokens(other).let { if ("and" in it) shortest(other, it) else TitleMatch.cleanQuery(other) }
}
