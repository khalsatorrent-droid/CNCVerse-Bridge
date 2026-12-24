package com.cncverse.stremiobridge.server

/**
 * What a media file's own header tells: its running time and, for sound files, how the sound is stored. Only the first few KB
 * are needed (and, when an MP4 keeps its header at the end, one more small piece from there).
 */
internal object FileFacts {
    /** [kbps] only where the file itself says or implies it (sound files); [lossless] / [hiRes] for FLAC, ALAC, WAV. */
    class Facts(val seconds: Double? = null, val kbps: Int? = null, val lossless: Boolean = false, val hiRes: Boolean = false)

    /** Bytes read at first: enough for the header of nearly every file. */
    const val HEAD = 16 * 1024

    /** Reads [head] (the file's first bytes) of a file of [total] bytes; [more] fetches another piece (offset, length) or gives null. */
    fun read(head: ByteArray, total: Long?, more: (Long, Int) -> ByteArray? = { _, _ -> null }): Facts? = runCatching {
        when {
            head.size < 16 -> null
            u32(head, 0) == 0x1A45DFA3L -> MkvProbe.secondsOf(head, more)?.let { Facts(it) }
            ascii(head, 4, "ftyp") || ascii(head, 4, "moov") || ascii(head, 4, "free") || ascii(head, 4, "wide") || ascii(head, 4, "mdat") -> mp4(head, total, more)
            ascii(head, 0, "RIFF") && ascii(head, 8, "AVI ") -> avi(head)
            ascii(head, 0, "RIFF") && ascii(head, 8, "WAVE") -> wav(head, total)
            ascii(head, 0, "OggS") -> ogg(head)
            head[0] == TS && head.size > 376 && head[188] == TS && head[376] == TS -> ts(head, total, more)
            else -> sound(head, total, more)
        }
    }.getOrNull()?.takeIf { it.seconds == null || it.seconds.isFinite() && it.seconds > 0 }

    /** Where the index of a film is that players look at before they begin (MKV: the Cues, MP4: a header behind the video), or null. */
    fun indexAt(b: ByteArray, total: Long): Long? = runCatching {
        if (u32(b, 0) == 0x1A45DFA3L) MkvProbe.cuesAt(b)
        else if (ascii(b, 4, "ftyp")) {
            var at = 0L
            while (at + 16 <= b.size) {
                val short = u32(b, at.toInt())
                val size = if (short == 1L) u64(b, at.toInt() + 8) else short
                if (size < 8 || ascii(b, at.toInt() + 4, "moov")) return@runCatching null
                at += size
            }
            at
        } else null
    }.getOrNull()?.takeIf { it in 1 until total }

    private const val TS: Byte = 0x47

    private fun u8(b: ByteArray, i: Int) = b[i].toInt() and 0xFF
    private fun u16(b: ByteArray, i: Int) = (u8(b, i) shl 8) or u8(b, i + 1)
    private fun u32(b: ByteArray, i: Int) = (u16(b, i).toLong() shl 16) or u16(b, i + 2).toLong()
    private fun u64(b: ByteArray, i: Int) = (u32(b, i) shl 32) or u32(b, i + 4)
    private fun le32(b: ByteArray, i: Int) = u8(b, i).toLong() or (u8(b, i + 1).toLong() shl 8) or (u8(b, i + 2).toLong() shl 16) or (u8(b, i + 3).toLong() shl 24)
    private fun ascii(b: ByteArray, at: Int, s: String) = at + s.length <= b.size && s.indices.all { b[at + it].toInt() == s[it].code }
    private fun find(b: ByteArray, s: String, from: Int = 0): Int { for (i in from..b.size - s.length) if (ascii(b, i, s)) return i; return -1 }

    // ── MP4 / MOV / M4A ──

    private fun mp4(head: ByteArray, total: Long?, more: (Long, Int) -> ByteArray?): Facts? {
        var bytes = head
        var base = 0L // where [bytes] starts in the file
        var at = 0L
        var reads = 0
        repeat(12) {
            var p = (at - base).toInt()
            if (at < base || at - base + 16 > bytes.size) {
                if (reads++ >= 2 || total != null && at + 16 > total) return null
                bytes = more(at, 4096)?.takeIf { it.size >= 16 } ?: return null
                base = at; p = 0
            }
            val short = u32(bytes, p)
            val size = when (short) { 1L -> u64(bytes, p + 8); 0L -> return null; else -> short }
            if (ascii(bytes, p + 4, "moov")) {
                var here = bytes.copyOfRange(p, minOf(bytes.size.toLong(), p + size).toInt())
                // (cut off right behind its start: read again as one piece)
                if (find(here, "mvhd") < 0 && reads < 2) here = more(at, 4096) ?: here
                return moov(here)
            }
            if (size < 8) return null
            at += size
        }
        return null
    }

    private fun moov(b: ByteArray): Facts? {
        fun time(i: Int): Double? { // i = the first byte after "mvhd" / "mdhd"
            val (scale, units) = if (b[i].toInt() == 1) u32(b, i + 20) to u64(b, i + 24) else u32(b, i + 12) to u32(b, i + 16)
            return if (scale > 0 && units > 0 && units != 0xFFFFFFFFL) units.toDouble() / scale else null
        }
        val m = find(b, "mvhd").takeIf { it > 0 } ?: return null
        val scale = if (b[m + 4].toInt() == 1) u32(b, m + 24) else u32(b, m + 16)
        // a file made of fragments has its length somewhere else in the header, or nowhere
        val sec = time(m + 4) ?: find(b, "mehd").takeIf { it > 0 && scale > 0 }?.let { i -> (if (b[i + 4].toInt() == 1) u64(b, i + 8) else u32(b, i + 8)).toDouble() / scale }
        val alac = find(b, "alac").takeIf { it > 0 }
        val rate = alac?.takeIf { it + 32 <= b.size }?.let { u16(b, it + 28) } ?: 0 // AudioSampleEntry: 16.16 sample rate
        val bits = alac?.takeIf { it + 22 <= b.size }?.let { u16(b, it + 22) } ?: 0
        return Facts(sec, lossless = alac != null, hiRes = alac != null && (rate > 48_000 || bits > 16))
    }

    // ── AVI, WAV, OGG ──

    private fun avi(b: ByteArray): Facts? {
        val h = find(b, "avih").takeIf { it > 0 } ?: return null
        val usPerFrame = le32(b, h + 8)
        // (above 1 GB the main header counts the first part only: "dmlh" has all frames)
        val frames = find(b, "dmlh").takeIf { it > 0 }?.let { le32(b, it + 8) }?.takeIf { it > 0 } ?: le32(b, h + 24)
        return Facts(usPerFrame * frames / 1e6)
    }

    private fun wav(b: ByteArray, total: Long?): Facts? {
        val f = find(b, "fmt ").takeIf { it > 0 } ?: return null
        val rate = le32(b, f + 12); val perSec = le32(b, f + 16); val bits = u8(b, f + 22)
        if (perSec <= 0) return null
        return Facts(total?.let { it.toDouble() / perSec }, (perSec * 8 / 1000).toInt(), lossless = true, hiRes = rate > 48_000 || bits > 16)
    }

    private fun ogg(b: ByteArray): Facts? {
        val v = b.indices.firstOrNull { it + 30 < b.size && b[it].toInt() == 1 && ascii(b, it + 1, "vorbis") }
        if (v != null) return le32(b, v + 20).takeIf { it in 16_000..999_000 }?.let { Facts(kbps = (it / 1000).toInt()) }
        val f = find(b, "fLaC")
        return if (f in 0..200) flac(b, f) else null
    }

    // ── MPEG transport stream: the clock at the start and at the end ──

    private fun ts(head: ByteArray, total: Long?, more: (Long, Int) -> ByteArray?): Facts? {
        if (total == null || total < 1_000_000) return null
        fun clocks(b: ByteArray, from: Int): Sequence<Pair<Int, Double>> = sequence {
            var p = from
            while (p + 188 <= b.size) {
                if (b[p] == TS && u8(b, p + 3) and 0x20 != 0 && u8(b, p + 4) >= 7 && u8(b, p + 5) and 0x10 != 0)
                    yield(((u8(b, p + 1) and 0x1F shl 8) or u8(b, p + 2)) to (((u32(b, p + 6) shl 1) or (u8(b, p + 10) shr 7).toLong()) / 90_000.0))
                p += 188
            }
        }
        val first = clocks(head, 0).firstOrNull() ?: return null
        val at = (total - 188L * 700).coerceAtLeast(0) / 188 * 188
        val tail = more(at, 188 * 700) ?: return null
        val last = clocks(tail, 0).lastOrNull { it.first == first.first } ?: return null
        val d = last.second - first.second
        return if (d > 1) Facts(d) else null
    }

    // ── FLAC, MP3 ──

    private fun flac(b: ByteArray, at: Int): Facts? {
        val i = at + 8 + 10
        if (i + 8 > b.size) return Facts(lossless = true)
        val v = u64(b, i)
        val rate = (v ushr 44).toInt(); val bits = ((v ushr 36) and 31).toInt() + 1; val samples = v and 0xFFFFFFFFFL
        return Facts(if (rate > 0 && samples > 0) samples.toDouble() / rate else null, lossless = true, hiRes = rate > 48_000 || bits > 16)
    }

    private val MP3_V1 = intArrayOf(0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320)
    private val MP3_V2 = intArrayOf(0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160)

    private fun sound(head: ByteArray, total: Long?, more: (Long, Int) -> ByteArray?): Facts? {
        if (ascii(head, 0, "fLaC")) return flac(head, 0)
        // the tag in front (with the cover picture in it) can be longer than what was read
        val tag = if (ascii(head, 0, "ID3")) 10L + ((u8(head, 6) shl 21) or (u8(head, 7) shl 14) or (u8(head, 8) shl 7) or u8(head, 9)) else 0L
        val b = if (tag + 2048 <= head.size) head.copyOfRange(tag.toInt(), head.size) else more(tag, 4096) ?: return null
        if (ascii(b, 0, "fLaC")) return flac(b, 0)
        for (i in 0 until minOf(b.size - 200, 2048)) {
            if (u8(b, i) != 0xFF || u8(b, i + 1) and 0xE0 != 0xE0) continue
            val version = u8(b, i + 1) shr 3 and 3; val layer = u8(b, i + 1) shr 1 and 3
            val rateIndex = u8(b, i + 2) shr 2 and 3; val bitIndex = u8(b, i + 2) shr 4
            if (version == 1 || layer != 1 || rateIndex == 3 || bitIndex == 0 || bitIndex == 15) continue // layer III only
            val v1 = version == 3
            val rate = intArrayOf(44_100, 48_000, 32_000)[rateIndex] shr (if (v1) 0 else if (version == 2) 1 else 2)
            val perFrame = if (v1) 1152 else 576
            val kbps = (if (v1) MP3_V1 else MP3_V2)[bitIndex]
            val length = perFrame / 8 * kbps * 1000 / rate + (u8(b, i + 2) shr 1 and 1)
            // a real frame is followed by another one
            if (i + length + 1 < b.size && (u8(b, i + length) != 0xFF || u8(b, i + length + 1) and 0xE0 != 0xE0)) continue
            val sound = total?.let { it - tag - i }
            val x = (i until minOf(i + 200, b.size - 12)).firstOrNull { ascii(b, it, "Xing") || ascii(b, it, "Info") }
            val frames = if (x != null && u32(b, x + 4) and 1L != 0L) u32(b, x + 8) else null
            if (frames != null && frames > 0) {
                val sec = frames.toDouble() * perFrame / rate
                return Facts(sec, if (ascii(b, x!!, "Xing") && sound != null) (sound * 8 / sec / 1000).toInt() else kbps)
            }
            return Facts(sound?.let { it * 8.0 / (kbps * 1000) }, kbps)
        }
        return null
    }
}
