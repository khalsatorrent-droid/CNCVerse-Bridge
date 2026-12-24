package com.cncverse.stremiobridge.server

import com.cncverse.stremiobridge.format.SubtitleLangs
import com.cncverse.stremiobridge.model.StremioSubtitle
import com.cncverse.stremiobridge.state.writeTextAtomic
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Subtitle tracks of a list: language names turned into codes, copies of the same file removed, the
 * user's languages first (or only), and an optional timing offset applied by serving the file through the bridge.
 */
object SubtitleTools {
    private val client by lazy {
        okhttp3.OkHttpClient.Builder().dns(com.cncverse.stremiobridge.network.AppDns)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .addInterceptor(com.cncverse.stremiobridge.network.CfCookieInterceptor)
            .build()
    }

    private val TIME = Regex("(?:(\\d{1,3}):)?(\\d{1,2}):(\\d{2})[.,](\\d{1,3})")
    private const val MAX_BYTES = 6L * 1024 * 1024

    /** Codes the user asked for, in order ("English, Hindi" / "eng,hin" -> [eng, hin]). */
    fun wanted(raw: String): List<String> =
        raw.split(',', ';', '\n').map { it.trim() }.filter { it.isNotEmpty() }.map { SubtitleLangs.normalize(it).lowercase() }.distinct()

    private val CC_WORDS = Regex("(?<![a-z0-9])(cc|sdh|hi|hearing[ _.-]?impaired|closed[ _.-]?captions?)(?![a-z0-9])", RegexOption.IGNORE_CASE)
    private const val STYLED_MAX = 10

    private fun rawName(s: StremioSubtitle): String {
        val u = s.url.substringBefore('#')
        val inner = Regex("[?&]url=([^&]+)").find(u)?.groupValues?.get(1)?.let { runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrNull() } ?: u
        val name = inner.substringBefore('?').substringAfterLast('/')
        // a name like "100%.srt" is not valid percent-encoding: that threw and took the whole stream list with it
        return runCatching { java.net.URLDecoder.decode(name, "UTF-8") }.getOrDefault(name)
    }

    private fun isCc(orig: String, s: StremioSubtitle): Boolean = CC_WORDS.containsMatchIn(orig + " " + s.id + " " + rawName(s))

    /** A readable label: "#2 English · CC · SRT · Show.S01E01.1080p.BluRay" so the tracks of one language can be told apart. */
    private fun label(n: Int, s: StremioSubtitle, cc: Boolean, styled: Boolean): String {
        val file = rawName(s)
        val ext = file.substringAfterLast('.', "").lowercase().takeIf { it in setOf("srt", "vtt", "ass", "ssa", "sub", "ttml") }
        val rel = file.substringBeforeLast('.').replace('_', ' ').trim().take(48)
        val lang = com.cncverse.stremiobridge.format.SubtitleLangs.display(s.lang)
        return buildString {
            append('#').append(n).append(' ').append(lang)
            if (cc) append(" · CC")
            if (styled) append(" · SSA styled") else ext?.let { append(" · ").append(it.uppercase()) }
            if (rel.isNotEmpty() && !rel.all { it.isDigit() } && rel.length > 3) append(" · ").append(rel)
        }
    }

    fun process(subs: List<StremioSubtitle>, p: StremioServer.StreamPrefs, base: String, anime: Boolean = false): List<StremioSubtitle> {
        val want = wanted(p.subtitleLangs)
        val seen = HashSet<String>()
        val origLang = HashMap<String, String>()
        var out = subs.map { origLang[it.id + it.url] = it.lang; it.copy(lang = SubtitleLangs.normalize(it.lang)) }
            .filter { it.url.isNotBlank() && seen.add(it.url.substringBefore('#')) }
        val cc = HashSet<String>()
        out.forEach { if (isCc(origLang[it.id + it.url].orEmpty(), it)) cc.add(it.url) }
        if (want.isNotEmpty()) {
            val rank = { s: StremioSubtitle -> want.indexOf(s.lang.lowercase()).let { if (it < 0) Int.MAX_VALUE else it } }
            if (p.subtitleOnlyPreferred) {
                val kept = out.filter { rank(it) != Int.MAX_VALUE }
                // never leave the player with no track at all just because none matched
                if (kept.isNotEmpty()) out = kept
            }
            out = out.sortedBy(rank) // stable: the original order stays inside a language
        }
        // Anime: closed-caption (CC / SDH) tracks on top
        if (anime) out = out.sortedBy { if (it.url in cc) 0 else 1 }
        val ms = p.subtitleOffsetMs
        val styled = p.styledSubtitles && base.isNotBlank()
        var english = 0
        val result = ArrayList<StremioSubtitle>()
        for (s in out) {
            var cur = s
            var isStyled = false
            if (styled && s.lang.equals("eng", true)) {
                if (english >= STYLED_MAX) continue // only the first 10 English tracks are handed out
                english++
                if (s.url.startsWith("http", true)) {
                    val q = "?ms=$ms&u=" + URLEncoder.encode(s.url, "UTF-8")
                    val root = base.trimEnd('/') + "/subssa/sub$english"
                    prefetch(s.url, ms)
                    val links = p.styledSubtitleLinks
                    // ".ssa" link: Stremio, TV players (libass / mpv draw the full style)
                    if (links != "plain") result.add(s.copy(url = "$root.ssa$q", id = label(result.size + 1, s, s.url in cc, true)))
                    // Nuvio mobile does not show ASS from add-ons: a bold SRT copy, drawn with the app's own subtitle style
                    if (links != "ass") result.add(s.copy(url = base.trimEnd('/') + "/subsrt/sub$english.srt$q", id = label(result.size + 1, s, s.url in cc, true) + " · Nuvio mobile"))
                    continue
                }
            } else if (ms != 0) {
                cur = shiftedUrl(s.url, ms, base)?.let { s.copy(url = it) } ?: s
            }
            result.add(cur.copy(id = label(result.size + 1, s, s.url in cc, isStyled)))
        }
        return result
    }

    // ── Styled SSA ──────────────────────────────────────────────────────────────
    private class Cue(val start: Long, val end: Long, val text: String)

    private val styledCache = object : LinkedHashMap<String, String>(64, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, String>) = size > 150
    }
    private val warm by lazy { java.util.concurrent.Executors.newFixedThreadPool(3) { r -> Thread(r, "subtitle-warm").apply { isDaemon = true } } }
    private val failed = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val warming = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** Downloads and converts in the background so the player's request is answered from the cache. */
    private fun prefetch(url: String, ms: Int) {
        // the same key fetchStyled stores under ("ssa|…"): without the prefix this check never matched, so every track of every
        // list was queued again on each reload
        val key = "ssa|$ms|$url"
        // a list has hundreds of links with up to 10 English tracks each: only the first ones are fetched ahead, the rest are
        // converted when a player asks (thousands of downloads per search is a lot to ask of the subtitle sites)
        if (warming.size >= 60) return
        // one that could not be read is not asked for again by every reload of the list (a player that asks for it still gets a new try)
        val now = System.currentTimeMillis()
        if (failed[key]?.let { now - it < 10 * 60_000L } == true) return
        if (synchronized(styledCache) { styledCache.containsKey(key) } || !warming.add(key)) return
        runCatching {
            warm.execute {
                try {
                    if (fetchStyled(url, ms) == null) { if (failed.size > 2_000) failed.clear(); failed[key] = System.currentTimeMillis() } else failed.remove(key)
                } finally { warming.remove(key) }
            }
        }.onFailure { warming.remove(key) }
    }

    /** The file at [url] as an SSA (v4.00) file in the house look, every cue moved by [ms]; null when it cannot be read or has no cues. */
    fun fetchStyled(url: String, ms: Int, srt: Boolean = false): String? {
        val key = (if (srt) "srt|" else "ssa|") + "$ms|$url"
        synchronized(styledCache) { styledCache[key] }?.let { return it }
        // Kept on disk too: after the app was stopped while paused, or once the extension's link expired, the
        // converted file is still there when the player asks again
        val file = diskFile(key)
        file?.takeIf { it.isFile }?.let { f ->
            runCatching { f.readText() }.getOrNull()?.takeIf { it.isNotBlank() }?.let { body ->
                runCatching { f.setLastModified(System.currentTimeMillis()) }
                synchronized(styledCache) { styledCache[key] = body }
                return body
            }
        }
        // one retry: a slow or briefly failing subtitle site is common
        val bytes = download(url) ?: run { Thread.sleep(800); download(url) } ?: return null
        val text = textOf(bytes)
        val out = (if (srt) toBoldSrt(text, ms) else toStyledSsa(text, ms)) ?: return null
        synchronized(styledCache) { styledCache[key] = out }
        if (file != null) runCatching { file.parentFile?.mkdirs(); file.writeTextAtomic(out); trimDisk() }
        return out
    }

    /**
     * The same cues as SRT with every line in bold: for players that cannot load ASS from an add-on
     * (Nuvio mobile). The player's own subtitle style (white text, black outline) draws the rest.
     */
    internal fun toBoldSrt(text: String, ms: Int): String? {
        // (cues that a negative offset moves to before the start are gone, not all shown together at 0:00)
        val cues = parseCues(text.replace("\r\n", "\n").replace('\r', '\n')).filter { it.end + ms > 0 }
        if (cues.isEmpty()) return null
        val sb = StringBuilder()
        cues.forEachIndexed { i, c ->
            val body = c.text.replace("{\\i1}", "<i>").replace("{\\i0}", "</i>")
                .replace(Regex("\\{[^}]*\\}"), "").replace("\\N", "\n").trim()
            if (body.isEmpty()) return@forEachIndexed
            sb.append(i + 1).append('\n')
                .append(fmt(c.start + ms).replace('.', ',')).append(" --> ").append(fmt(c.end + ms).replace('.', ',')).append('\n')
                .append("<b>").append(body).append("</b>\n\n")
        }
        return sb.toString()
    }

    @Volatile private var diskDir: java.io.File? = null

    /** Where converted subtitles are kept (called at server start with the app's cache folder). */
    fun init(cacheDir: String) {
        diskDir = java.io.File(cacheDir, "subtitle_cache").also { it.mkdirs() }
        runCatching { trimDisk() }
    }

    private fun diskFile(key: String): java.io.File? {
        val dir = diskDir ?: return null
        val h = java.security.MessageDigest.getInstance("SHA-1").digest(key.toByteArray()).joinToString("") { "%02x".format(it) }
        return java.io.File(dir, "$h.ass")
    }

    /** At most 400 files, none older than 14 days (a few MB in all). */
    private fun trimDisk() {
        val files = diskDir?.listFiles()?.filter { it.isFile } ?: return
        val old = System.currentTimeMillis() - 14L * 24 * 3600_000
        files.filter { it.lastModified() < old }.forEach { it.delete() }
        files.filter { it.exists() }.sortedByDescending { it.lastModified() }.drop(400).forEach { it.delete() }
    }

    /**
     * SSA (SubStation Alpha v4.00) in the house look: white bold text, black outline, bottom centre. In SSA the outline
     * colour is TertiaryColour, the shadow BackColour, and Alignment 2 is bottom centre (legacy numbering).
     */
    internal fun toStyledSsa(text: String, ms: Int): String? {
        // (cues that a negative offset moves to before the start are gone, not all shown together at 0:00)
        val cues = parseCues(text.replace("\r\n", "\n").replace('\r', '\n')).filter { it.end + ms > 0 }
        if (cues.isEmpty()) return null
        val sb = StringBuilder()
        sb.append("[Script Info]\nTitle: CNCVerse Bridge\nScriptType: v4.00\nPlayResX: 1920\nPlayResY: 1080\nWrapStyle: 0\n\n")
        sb.append("[V4 Styles]\nFormat: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, TertiaryColour, BackColour, Bold, Italic, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, AlphaLevel, Encoding\n")
        sb.append("Style: Default,Arial,64,16777215,255,0,0,-1,0,1,3,1,2,80,80,55,0,1\n\n")
        sb.append("[Events]\nFormat: Marked, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n")
        for (c in cues) sb.append("Dialogue: Marked=0,").append(assStamp(c.start + ms)).append(',').append(assStamp(c.end + ms)).append(",Default,,0,0,0,,").append(c.text).append('\n')
        return sb.toString()
    }

    private fun assStamp(total: Long): String {
        val t = maxOf(0L, total) / 10
        return "%d:%02d:%02d.%02d".format(java.util.Locale.ROOT, t / 360_000, t / 6000 % 60, t / 100 % 60, t % 100)
    }

    private val VTT_BLOCK = Regex("^(NOTE|STYLE|REGION)\\b")
    private val HTML_TAG = Regex("<[^>]+>")

    private fun cleanCueText(raw: String): String {
        var s = raw.replace("<i>", "{\\i1}", true).replace("</i>", "{\\i0}", true)
            .replace("<b>", "{\\b1}", true).replace("</b>", "{\\b0}", true)
            .replace("<u>", "{\\u1}", true).replace("</u>", "{\\u0}", true)
        s = HTML_TAG.replace(s, "")
        s = s.replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&nbsp;", " ").replace("&quot;", "\"")
        return s.trim().replace("\n", "\\N")
    }

    private fun parseCues(body: String): List<Cue> {
        if (body.contains("[Script Info]", true) || (body.contains("[Events]", true) && body.contains("Dialogue:"))) return parseAss(body)
        // From one time line to the next (not from blank line to blank line: a cue with an empty line inside lost the rest of its
        // text, and files without blank lines between the cues came out as one single cue)
        val out = ArrayList<Cue>()
        val lines = body.split('\n')
        val vtt = body.trimStart().startsWith("WEBVTT")
        val starts = lines.indices.filter { "-->" in lines[it] && TIME.findAll(lines[it]).count() >= 2 }
        for ((k, i) in starts.withIndex()) {
            val end = starts.getOrElse(k + 1) { lines.size }
            var own = lines.subList(i + 1, end)
            // the number (or WebVTT name) in front of the next cue
            if (k + 1 < starts.size && own.isNotEmpty() && own.last().isNotBlank() &&
                (own.last().trim().all { it.isDigit() } || (vtt && own.size > 1 && own[own.size - 2].isBlank()))) own = own.dropLast(1)
            // a WebVTT comment or style block after the cue
            if (vtt) (1 until own.size).firstOrNull { j -> own[j - 1].isBlank() && VTT_BLOCK.containsMatchIn(own[j]) }?.let { own = own.subList(0, it) }
            val times = TIME.findAll(lines[i]).toList()
            val txt = cleanCueText(own.joinToString("\n").replace(Regex("\\{[^}]*\\}"), "").replace(Regex("\n\\s*\n+"), "\n"))
            if (txt.isEmpty()) continue
            out.add(Cue(toMs(times[0]), toMs(times[1]), txt))
        }
        return out
    }

    private fun parseAss(text: String): List<Cue> {
        val out = ArrayList<Cue>()
        var start = 1; var end = 2; var txt = 9; var fields = 10
        var inEvents = false
        for (raw in text.split('\n')) {
            val line = raw.trim()
            if (line.startsWith("[")) { inEvents = line.equals("[Events]", true); continue }
            if (!inEvents) continue
            if (line.startsWith("Format:", true)) {
                val cols = line.substringAfter(':').split(',').map { it.trim().lowercase() }
                fields = cols.size
                cols.indexOf("start").takeIf { it >= 0 }?.let { start = it }
                cols.indexOf("end").takeIf { it >= 0 }?.let { end = it }
                cols.indexOf("text").takeIf { it >= 0 }?.let { txt = it }
            } else if (line.startsWith("Dialogue:", true)) {
                val parts = line.substringAfter(':').trim().split(',', limit = fields)
                if (parts.size <= maxOf(start, end, txt)) continue
                val t0 = assTime(parts[start]) ?: continue
                val t1 = assTime(parts[end]) ?: continue
                val rawText = parts[txt]
                if (Regex("\\\\p[1-9]").containsMatchIn(rawText)) continue // drawings (signs, shapes)
                val ital = rawText.contains("\\i1")
                val cue = rawText.replace(ASS_TAG, "").replace("\\N", "\\N").replace("\\n", "\\N").replace("\\h", " ").trim()
                if (cue.isEmpty()) continue
                out.add(Cue(t0, t1, if (ital) "{\\i1}$cue" else cue))
            }
        }
        return out.sortedBy { it.start }
    }

    private fun download(url: String): ByteArray? = runCatching {
        client.newCall(okhttp3.Request.Builder().url(url).header("User-Agent", "Mozilla/5.0").build()).execute().use { r ->
            if (!r.isSuccessful) return null
            val src = r.body?.source() ?: return null
            src.request(MAX_BYTES + 1)
            if (src.buffer.size > MAX_BYTES) return null
            src.readByteArray()
        }
    }.getOrNull()

    private fun shiftedUrl(url: String, ms: Int, base: String): String? {
        if (!url.startsWith("http", true)) return null
        val ext = url.substringBefore('?').substringBefore('#').substringAfterLast('.', "").lowercase()
        if (ext in setOf("ass", "ssa", "sub", "idx", "ttml", "dfxp")) return null // formats whose times are not shifted here
        return base.trimEnd('/') + "/subshift?ms=$ms&u=" + URLEncoder.encode(url, "UTF-8")
    }

    /** The file at [url] as WebVTT with every cue moved by [ms] (SRT is converted); null when it cannot be read. */
    fun fetchShifted(url: String, ms: Int): String? {
        val bytes = runCatching {
            client.newCall(okhttp3.Request.Builder().url(url).header("User-Agent", "Mozilla/5.0").build()).execute().use { r ->
                if (!r.isSuccessful) return null
                val src = r.body?.source() ?: return null
                src.request(MAX_BYTES + 1)
                if (src.buffer.size > MAX_BYTES) return null
                src.readByteArray()
            }
        }.getOrNull() ?: return null
        val text = textOf(bytes)
        return shiftText(text, ms)
    }

    /** A downloaded subtitle file as text: unpacked, in whatever encoding it is. */
    fun textOf(bytes: ByteArray): String = decode(unpacked(bytes)).removePrefix("\uFEFF")

    /** The subtitle inside a .gz or .zip file (some sites only hand those out), any other file as it is. */
    internal fun unpacked(b: ByteArray): ByteArray = runCatching {
        fun java.io.InputStream.capped(): ByteArray {
            val out = java.io.ByteArrayOutputStream(); val buf = ByteArray(32 * 1024)
            while (out.size() <= MAX_BYTES) { val n = read(buf); if (n < 0) break; out.write(buf, 0, n) }
            return out.toByteArray()
        }
        when {
            b.size > 2 && b[0] == 0x1F.toByte() && b[1] == 0x8B.toByte() -> java.util.zip.GZIPInputStream(b.inputStream()).use { it.capped() }
            b.size > 4 && b[0] == 'P'.code.toByte() && b[1] == 'K'.code.toByte() -> java.util.zip.ZipInputStream(b.inputStream()).use { z ->
                generateSequence { z.nextEntry }.firstOrNull { e -> !e.isDirectory && e.name.substringAfterLast('.').lowercase() in setOf("srt", "vtt", "ass", "ssa") }
                    ?.let { z.capped() } ?: b
            }
            else -> b
        }
    }.getOrDefault(b)

    internal fun decode(b: ByteArray): String {
        // UTF-16 files (common from Windows tools) start with a byte-order mark; read as Latin they came out as gibberish
        if (b.size >= 2) {
            val b0 = b[0].toInt() and 0xFF; val b1 = b[1].toInt() and 0xFF
            if (b0 == 0xFF && b1 == 0xFE) return String(b, 2, b.size - 2, Charsets.UTF_16LE)
            if (b0 == 0xFE && b1 == 0xFF) return String(b, 2, b.size - 2, Charsets.UTF_16BE)
        }
        val dec = Charsets.UTF_8.newDecoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
        return runCatching { dec.decode(java.nio.ByteBuffer.wrap(b)).toString() }
            .getOrElse {
                // One damaged character in a UTF-8 file (a Hindi subtitle cut by a site) turned the whole file into gibberish: the
                // file is still read as UTF-8 when nearly all of its non-English characters are fine
                val loose = String(b, Charsets.UTF_8)
                val broken = loose.count { it == '\uFFFD' }
                val fine = loose.count { it.code > 0x7F && it != '\uFFFD' }
                if (fine > broken * 4) loose else String(b, charset("windows-1252"))
            }
    }

    private val ARROW = Regex("\\s*-->\\s*")
    private val ASS_TAG = Regex("\\{[^}]*\\}")

    /** ASS / SSA (what many anime releases use) as plain WebVTT: the timings and the text, without the styling. */
    internal fun assToVtt(text: String, ms: Int): String {
        val sb = StringBuilder("WEBVTT\n\n")
        var start = 1; var end = 2; var txt = 9; var fields = 10
        var inEvents = false
        for (raw in text.replace("\r\n", "\n").replace('\r', '\n').split('\n')) {
            val line = raw.trim()
            if (line.startsWith("[")) { inEvents = line.equals("[Events]", true); continue }
            if (!inEvents) continue
            if (line.startsWith("Format:", true)) {
                val cols = line.substringAfter(':').split(',').map { it.trim().lowercase() }
                fields = cols.size
                cols.indexOf("start").takeIf { it >= 0 }?.let { start = it }
                cols.indexOf("end").takeIf { it >= 0 }?.let { end = it }
                cols.indexOf("text").takeIf { it >= 0 }?.let { txt = it }
            } else if (line.startsWith("Dialogue:", true)) {
                val parts = line.substringAfter(':').trim().split(',', limit = fields)
                if (parts.size <= maxOf(start, end, txt)) continue
                val t0 = assTime(parts[start]) ?: continue
                val t1 = assTime(parts[end]) ?: continue
                val cue = parts[txt].replace(ASS_TAG, "").replace("\\N", "\n").replace("\\n", "\n").replace("\\h", " ").trim()
                if (cue.isEmpty()) continue
                sb.append(fmt(t0 + ms)).append(" --> ").append(fmt(t1 + ms)).append('\n').append(cue).append("\n\n")
            }
        }
        return sb.toString()
    }

    /** "0:01:02.34" (h:mm:ss.cc) in milliseconds. */
    private fun assTime(t: String): Long? {
        val m = Regex("(\\d+):(\\d{1,2}):(\\d{1,2})[.,](\\d{1,3})").find(t.trim()) ?: return null
        val frac = m.groupValues[4].padEnd(3, '0').take(3).toLong()
        return ((m.groupValues[1].toLong() * 60 + m.groupValues[2].toLong()) * 60 + m.groupValues[3].toLong()) * 1000 + frac
    }

    internal fun shiftText(text: String, ms: Int): String {
        val body = text.replace("\r\n", "\n").replace('\r', '\n')
        if (body.contains("[Script Info]", true) || (body.contains("[Events]", true) && body.contains("Dialogue:"))) return assToVtt(body, ms)
        val shifted = body.split('\n').joinToString("\n") { line ->
            if ("-->" in line) TIME.replace(line.trim().replace(ARROW, " --> ")) { m -> fmt(toMs(m) + ms) } else line
        }
        return if (shifted.trimStart().startsWith("WEBVTT")) shifted else "WEBVTT\n\n$shifted"
    }

    private fun toMs(m: MatchResult): Long {
        val h = m.groupValues[1].toLongOrNull() ?: 0L
        return ((h * 60 + m.groupValues[2].toLong()) * 60 + m.groupValues[3].toLong()) * 1000 + m.groupValues[4].padEnd(3, '0').toLong()
    }

    private fun fmt(total: Long): String {
        val t = maxOf(0L, total)
        // (without a locale the digits come out in the phone's own script - Bengali, Marathi, Arabic - and no player reads those)
        return "%02d:%02d:%02d.%03d".format(java.util.Locale.ROOT, t / 3_600_000, t / 60_000 % 60, t / 1000 % 60, t % 1000)
    }
}
