package com.cncverse.stremiobridge.server.hls

import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Decrypts the samples of a fragmented MP4 where they are, for all four kinds of ISO 23001-7: "cenc" (AES-CTR), "cens" (CTR with a
 * pattern), "cbc1" (AES-CBC) and "cbcs" (CBC with a pattern and one fixed start value - what Apple devices need, so many services use
 * it for everything). Only "cenc" was known here: the others were "decrypted" as if they were cenc, and the player got noise.
 *
 * Also read: several sample tables in one fragment, start values that differ per group of samples (key changes, clear parts), and
 * several keys (one per quality or for the sound), chosen by the id in the header.
 */
internal class SampleCipher(private val keys: Map<String, ByteArray>) {

    /** How the samples of one sample entry are encrypted. */
    private class Enc(val scheme: String, val ivSize: Int, val constIv: ByteArray?, val crypt: Int, val skip: Int, val kid: String)
    private class Box(val type: String, val start: Int, val body: Int, val end: Int)

    /** track id -> one entry per sample description (null: not encrypted) */
    private val tracks = HashMap<Int, List<Enc?>>()
    private val defaultEntry = HashMap<Int, Int>()
    private val trackGroups = HashMap<Int, List<Enc?>>()
    private val ciphers = HashMap<String, Cipher>()

    fun run(d: ByteArray) {
        val top = boxes(d, 0, d.size)
        top.firstOrNull { it.type == "moov" }?.let { readMoov(d, it) }
        val mdats = top.filter { it.type == "mdat" }
        for (m in top) if (m.type == "moof") for (t in boxes(d, m.body, m.end)) if (t.type == "traf") fragment(d, m, t, mdats)
    }

    private fun i32(d: ByteArray, p: Int) = ((d[p].toInt() and 255) shl 24) or ((d[p + 1].toInt() and 255) shl 16) or ((d[p + 2].toInt() and 255) shl 8) or (d[p + 3].toInt() and 255)
    private fun i16(d: ByteArray, p: Int) = ((d[p].toInt() and 255) shl 8) or (d[p + 1].toInt() and 255)
    private fun i64(d: ByteArray, p: Int) = (i32(d, p).toLong() shl 32) or (i32(d, p + 4).toLong() and 0xFFFFFFFFL)
    private fun text(d: ByteArray, p: Int) = String(d, p, 4, Charsets.ISO_8859_1)
    private fun hex(d: ByteArray, p: Int, n: Int) = buildString(n * 2) { for (i in p until p + n) append("%02x".format(d[i].toInt() and 255)) }

    private fun boxes(d: ByteArray, from: Int, to: Int): List<Box> {
        val out = ArrayList<Box>()
        var p = from
        while (p + 8 <= to) {
            var size = i32(d, p).toLong() and 0xFFFFFFFFL
            var head = 8
            if (size == 1L) { if (p + 16 > to) break; size = i64(d, p + 8); head = 16 }
            if (size == 0L) size = (to - p).toLong()
            if (size < head || p + size > to) break
            out += Box(text(d, p + 4), p, p + head, (p + size).toInt())
            p += size.toInt()
        }
        return out
    }
    private fun child(d: ByteArray, b: Box?, vararg path: String): Box? =
        path.fold(b) { at, name -> at?.let { boxes(d, it.body, it.end).firstOrNull { c -> c.type == name } } }

    private fun readMoov(d: ByteArray, moov: Box) {
        for (b in boxes(d, moov.body, moov.end)) when (b.type) {
            "mvex" -> for (x in boxes(d, b.body, b.end)) if (x.type == "trex" && x.end - x.body >= 12) defaultEntry[i32(d, x.body + 4)] = i32(d, x.body + 8)
            "trak" -> {
                val tkhd = child(d, b, "tkhd") ?: continue
                val id = i32(d, tkhd.body + if (d[tkhd.body].toInt() == 1) 20 else 12)
                val stbl = child(d, b, "mdia", "minf", "stbl") ?: continue
                val stsd = child(d, stbl, "stsd") ?: continue
                tracks[id] = boxes(d, stsd.body + 8, stsd.end).map { e -> entry(d, e) }
                groups(d, stbl, tracks[id]?.firstOrNull { it != null }?.scheme ?: "cenc")?.let { trackGroups[id] = it }
            }
        }
    }

    private fun entry(d: ByteArray, e: Box): Enc? {
        val skip = when (e.type) {
            "encv" -> 78
            "enca" -> when (if (e.end - e.body >= 10) i16(d, e.body + 8) else 0) { 1 -> 44; 2 -> 64; else -> 28 }
            else -> return null
        }
        if (e.body + skip > e.end) return null
        val sinf = boxes(d, e.body + skip, e.end).firstOrNull { it.type == "sinf" } ?: return null
        val scheme = child(d, sinf, "schm")?.takeIf { it.end - it.body >= 8 }?.let { text(d, it.body + 4) } ?: "cenc"
        val tenc = child(d, sinf, "schi", "tenc")?.takeIf { it.end - it.body >= 24 } ?: return Enc(scheme, 8, null, 0, 0, "")
        return protection(d, tenc.body + 4, tenc.end, scheme, pattern = d[tenc.body].toInt() > 0)
    }

    /** reserved, pattern, is-protected, start value size, key id and (size 0) the fixed start value: the same in "tenc" and in "seig" groups. */
    private fun protection(d: ByteArray, p: Int, end: Int, scheme: String, pattern: Boolean): Enc? {
        if (p + 20 > end || d[p + 2].toInt() == 0) return null
        val size = d[p + 3].toInt() and 255
        val fixed = if (size == 0 && p + 21 <= end) { val n = d[p + 20].toInt() and 255; if (p + 21 + n <= end) d.copyOfRange(p + 21, p + 21 + n) else null } else null
        val pat = if (pattern) d[p + 1].toInt() and 255 else 0
        return Enc(scheme, size, fixed, pat shr 4, pat and 15, hex(d, p + 4, 16))
    }

    /** The "seig" descriptions of a sample group box, in order (null: that group is not encrypted); null when there are none. */
    private fun groups(d: ByteArray, parent: Box, scheme: String): List<Enc?>? {
        val b = boxes(d, parent.body, parent.end).firstOrNull { it.type == "sgpd" && it.end - it.body >= 12 && text(d, it.body + 4) == "seig" } ?: return null
        val version = d[b.body].toInt()
        var p = b.body + 8
        var each = 0
        if (version == 1) { each = i32(d, p); p += 4 } else if (version >= 2) p += 4
        val n = i32(d, p); p += 4
        val out = ArrayList<Enc?>()
        for (k in 0 until n) {
            val len = if (version == 1 && each == 0) { if (p + 4 > b.end) break; i32(d, p).also { p += 4 } } else if (each > 0) each else if (p + 20 > b.end) break else if (d[p + 2].toInt() != 0 && d[p + 3].toInt() == 0 && p + 21 <= b.end) 21 + (d[p + 20].toInt() and 255) else 20
            if (len < 20 || p + len > b.end) break
            out += protection(d, p, p + len, scheme, pattern = true)
            p += len
        }
        return out
    }

    private fun fragment(d: ByteArray, moof: Box, traf: Box, mdats: List<Box>) {
        val inner = boxes(d, traf.body, traf.end)
        val tfhd = inner.firstOrNull { it.type == "tfhd" && it.end - it.body >= 8 } ?: return
        val flags = i32(d, tfhd.body) and 0xFFFFFF
        val track = i32(d, tfhd.body + 4)
        var p = tfhd.body + 8
        var base = moof.start.toLong()
        if (flags and 1 != 0) { base = i64(d, p); p += 8 }
        var index = defaultEntry[track] ?: 1
        if (flags and 2 != 0) { index = i32(d, p); p += 4 }
        if (flags and 8 != 0) p += 4
        val defaultSize = if (flags and 0x10 != 0 && p + 4 <= tfhd.end) i32(d, p) else 0
        val entries = tracks[track]
        // (no header given: the usual kind)
        val enc = if (entries == null) Enc("cenc", 8, null, 0, 0, "") else entries.getOrNull(index - 1)

        // which samples belong to a group with rules of its own
        val local = groups(d, traf, enc?.scheme ?: entries?.firstOrNull { it != null }?.scheme ?: "cenc")
        val shared = trackGroups[track]
        val runs = inner.firstOrNull { it.type == "sbgp" && it.end - it.body >= 12 && text(d, it.body + 4) == "seig" }?.let { b ->
            var q = b.body + if (d[b.body].toInt() == 1) 12 else 8
            val n = i32(d, q); q += 4
            (0 until n).mapNotNull { if (q + 8 > b.end) null else (i32(d, q) to i32(d, q + 4)).also { q += 8 } }
        }
        fun rules(sample: Int): Enc? {
            if (runs == null) return enc
            var left = sample
            for ((count, g) in runs) { if (left < count) return when { g == 0 -> enc; g > 0x10000 -> local?.getOrNull(g - 0x10001); else -> shared?.getOrNull(g - 1) ?: local?.getOrNull(g - 1) }; left -= count }
            return enc
        }

        val senc = inner.firstOrNull { it.type == "senc" && it.end - it.body >= 8 }
        val parts = senc != null && d[senc.body + 3].toInt() and 2 != 0
        var s = if (senc != null) senc.body + 8 else 0

        val mdat = mdats.firstOrNull { it.start >= moof.end } ?: return
        var at = -1L
        var number = 0
        for (t in inner) if (t.type == "trun") {
            val f = i32(d, t.body) and 0xFFFFFF
            val count = i32(d, t.body + 4)
            require(count in 0..(d.size)) { "bad sample count $count" }
            var q = t.body + 8
            if (f and 1 != 0) { at = base + i32(d, q); q += 4 }
            if (f and 4 != 0) q += 4
            // an address that leads outside the data (it counted from the start of the whole film): the samples follow each other
            if (at < 0 || mdats.none { at >= it.body && at <= it.end }) at = mdat.body.toLong()
            for (i in 0 until count) {
                if (f and 0x100 != 0) q += 4
                val size = if (f and 0x200 != 0) { if (q + 4 > t.end) return; i32(d, q).also { q += 4 } } else if (defaultSize > 0) defaultSize else (mdat.end - at).toInt()
                if (f and 0x400 != 0) q += 4
                if (f and 0x800 != 0) q += 4
                val e = rules(number++)
                if (size < 0 || at + size > d.size) return
                if (e != null) {
                    var iv = e.constIv
                    var pieces: IntArray? = null
                    if (senc != null) {
                        if (e.ivSize > 0) { if (s + e.ivSize > senc.end) return; iv = d.copyOfRange(s, s + e.ivSize); s += e.ivSize }
                        if (parts) {
                            if (s + 2 > senc.end) return
                            val n = i16(d, s); s += 2
                            if (s + n * 6 > senc.end) return
                            pieces = IntArray(n * 2) { k -> if (k % 2 == 0) i16(d, s + k / 2 * 6) else i32(d, s + k / 2 * 6 + 2) }
                            s += n * 6
                        }
                    }
                    if (iv != null && (senc != null || e.ivSize == 0)) sample(d, at.toInt(), size, iv, pieces, e)
                } else if (senc != null && parts && enc != null && s + 2 <= senc.end) s += 2 + i16(d, s) * 6 // (a clear sample's empty entry)
                at += size
            }
        }
    }

    private fun sample(d: ByteArray, start: Int, size: Int, iv0: ByteArray, pieces: IntArray?, e: Enc) {
        val key = (if (keys.size == 1) keys.values.first() else keys[e.kid]) ?: return
        val iv = iv0.copyOf(16)
        val ctr = e.scheme != "cbc1" && e.scheme != "cbcs"
        val whole = e.scheme != "cenc" // only whole blocks of 16 bytes are encrypted, what is left over stays as it is
        val patterned = (e.scheme == "cens" || e.scheme == "cbcs") && e.crypt > 0 && e.skip > 0
        val spans = ArrayList<Int>() // start, length, ...
        fun protect(from: Int, len: Int) {
            if (!patterned) { val n = if (whole) len - len % 16 else len; if (n > 0) { spans += from; spans += n }; return }
            var p = from; var left = len
            while (left >= 16) {
                val n = minOf(e.crypt * 16, left - left % 16)
                spans += p; spans += n
                val step = n + e.skip * 16
                p += step; left -= step
            }
        }
        fun apply() {
            if (spans.isEmpty()) return
            var n = 0
            for (i in spans.indices step 2) n += spans[i + 1]
            val buf = ByteArray(n)
            var o = 0
            for (i in spans.indices step 2) { System.arraycopy(d, spans[i], buf, o, spans[i + 1]); o += spans[i + 1] }
            // (one cipher object for all samples: making a new one for each is slow on a phone)
            val c = ciphers.getOrPut(if (ctr) "AES/CTR/NoPadding" else "AES/CBC/NoPadding") { Cipher.getInstance(if (ctr) "AES/CTR/NoPadding" else "AES/CBC/NoPadding") }
            c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            val clear = c.doFinal(buf)
            o = 0
            for (i in spans.indices step 2) { System.arraycopy(clear, o, d, spans[i], spans[i + 1]); o += spans[i + 1] }
            spans.clear()
        }
        val end = start + size
        if (pieces == null || pieces.isEmpty()) { protect(start, size); apply(); return }
        var p = start
        for (k in pieces.indices step 2) {
            p += pieces[k]
            val len = pieces[k + 1]
            if (len < 0 || p + len > end) return
            protect(p, len)
            if (e.scheme == "cbcs") apply() // the fixed start value is used anew for each part
            p += len
        }
        apply()
    }
}
