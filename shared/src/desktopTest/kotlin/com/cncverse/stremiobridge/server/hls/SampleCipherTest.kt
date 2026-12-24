package com.cncverse.stremiobridge.server.hls

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertContentEquals

/** A small film made here (one track, three samples) and encrypted with a key of its own, in each of the four ways the standard knows. */
class SampleCipherTest {
    private val kid = ByteArray(16) { (it + 1).toByte() }
    private val key = ByteArray(16) { (it * 7 + 3).toByte() }
    private val samples = listOf(1000, 333, 4096).mapIndexed { n, size -> ByteArray(size) { ((it * 31 + n * 7) and 255).toByte() } }

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    private fun i32(v: Int): ByteArray = ByteBuffer.allocate(4).putInt(v).array()
    private fun i16(v: Int): ByteArray = ByteBuffer.allocate(2).putShort(v.toShort()).array()
    private fun join(vararg p: ByteArray) = ByteArrayOutputStream().also { o -> p.forEach { o.write(it) } }.toByteArray()
    private fun box(type: String, vararg p: ByteArray): ByteArray { val b = join(*p); return join(i32(b.size + 8), type.toByteArray(), b) }

    /** clear bytes at the start of every sample, as real films have them (the picture's own header) */
    private val clear = 37

    private fun encrypt(scheme: String, s: ByteArray, iv: ByteArray, crypt: Int, skip: Int): ByteArray {
        val out = s.copyOf()
        val c = Cipher.getInstance(if (scheme.startsWith("cen")) "AES/CTR/NoPadding" else "AES/CBC/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv.copyOf(16)))
        var p = clear
        if (crypt == 0) {
            val n = if (scheme == "cenc") s.size - p else (s.size - p) / 16 * 16
            if (n > 0) c.update(s, p, n, out, p)
            return out
        }
        while (p < s.size) { val n = minOf(crypt * 16, (s.size - p) / 16 * 16); if (n <= 0) break; c.update(s, p, n, out, p); p += n + skip * 16 }
        return out
    }

    private fun film(scheme: String): Pair<ByteArray, Int> {
        val pattern = scheme == "cens" || scheme == "cbcs"
        val constant = scheme == "cbcs"
        val constIv = ByteArray(16) { (200 - it).toByte() }
        val tenc = box("tenc", byteArrayOf(if (pattern) 1 else 0, 0, 0, 0, 0, if (pattern) 0x19 else 0, 1, if (constant) 0 else if (scheme == "cbc1") 16 else 8), kid, if (constant) join(byteArrayOf(16), constIv) else ByteArray(0))
        val sinf = box("sinf", box("frma", "avc1".toByteArray()), box("schm", i32(0), scheme.toByteArray(), i32(0x10000)), box("schi", tenc))
        val stsd = box("stsd", i32(0), i32(1), box("encv", ByteArray(78), sinf))
        val moov = box("moov", box("trak", box("tkhd", i32(0), ByteArray(8), i32(1), ByteArray(68)), box("mdia", box("minf", box("stbl", stsd)))), box("mvex", box("trex", i32(0), i32(1), i32(1), i32(0), i32(0), i32(0))))
        val ivSize = if (constant) 0 else if (scheme == "cbc1") 16 else 8
        val ivs = samples.indices.map { n -> if (constant) constIv else ByteArray(ivSize) { (it * 5 + n * 11 + 1).toByte() } }
        val data = join(*samples.mapIndexed { n, s -> encrypt(scheme, s, ivs[n], if (pattern) 1 else 0, if (pattern) 9 else 0) }.toTypedArray())
        val senc = box("senc", i32(2), i32(samples.size), *samples.mapIndexed { n, s -> join(if (constant) ByteArray(0) else ivs[n], i16(1), i16(clear), i32(s.size - clear)) }.toTypedArray())
        fun moof(offset: Int) = box("moof", box("mfhd", i32(0), i32(1)), box("traf", box("tfhd", i32(0x020000), i32(1)), box("trun", i32(0x000201), i32(samples.size), i32(offset), *samples.map { i32(it.size) }.toTypedArray()), senc))
        val m = moof(0).size + 8
        return join(moov, moof(m), box("mdat", data)) to data.size
    }

    @Test
    fun `each way of encrypting is undone`() {
        val plain = join(*samples.toTypedArray())
        for (scheme in listOf("cenc", "cens", "cbc1", "cbcs")) {
            val (d, n) = film(scheme)
            SampleCipher(mapOf(hex(kid) to key)).run(d)
            val got = d.copyOfRange(d.size - n, d.size)
            // what the scheme leaves open (less than a block at the end) is the same in both
            assertContentEquals(plain, got, scheme)
        }
    }
}
