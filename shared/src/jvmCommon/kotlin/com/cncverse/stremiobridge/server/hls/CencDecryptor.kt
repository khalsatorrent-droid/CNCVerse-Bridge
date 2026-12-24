package com.cncverse.stremiobridge.server.hls

import com.cncverse.stremiobridge.state.ServerState
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Arrays

/**
 * Decrypts CENC encrypted MP4 segments.
 * Port of EasyProxy utils/drm_decrypter.py
 */
object CencDecryptor {

    private const val TAG = "CencDecryptor"

    /**
     * Decrypts a combined (init + media) MP4 segment.
     *
     * @param initSegment Init segment (ftyp + moov) - needed for decryption context
     * @param mediaSegment Media segment (styp + sidx + moof + mdat)
     * @param keyIdHex Key ID in hex format
     * @param keyHex Decryption key in hex format
     * @param excludeInit If true, excludes ftyp/moov from output (for HLS fMP4 with EXT-X-MAP)
     *                    EasyProxy behavior: FALSE - include init in every segment
     */
    fun decryptSegment(
        initSegment: ByteArray?,
        mediaSegment: ByteArray,
        keyIdHex: String,
        keyHex: String,
        excludeInit: Boolean = false  // EasyProxy: include init in every segment
    ): ByteArray {
        // several keys: "id1,id2" and "key1,key2", in the same order
        val values = keyHex.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        val keys = keyIdHex.split(',').map { it.trim().replace("-", "").lowercase() }.zip(values).associate { (id, k) -> id to hexStringToByteArray(k) }

        val combinedData = if (initSegment != null) {
            val combined = ByteArray(initSegment.size + mediaSegment.size)
            System.arraycopy(initSegment, 0, combined, 0, initSegment.size)
            System.arraycopy(mediaSegment, 0, combined, initSegment.size, mediaSegment.size)
            combined
        } else {
            mediaSegment.copyOf()
        }

        // the samples first, where they are; then the boxes that say "encrypted" are taken out
        SampleCipher(keys).run(combinedData)
        return MP4Decrypter(excludeInit).decryptSegment(combinedData)
    }

    private fun hexStringToByteArray(s: String): ByteArray {
        val len = s.length
        require(len % 2 == 0 && s.all { Character.digit(it, 16) >= 0 }) { "key is not hex" }
        val data = ByteArray(len / 2)
        var i = 0
        while (i < len) {
            data[i / 2] = ((Character.digit(s[i], 16) shl 4) + Character.digit(s[i + 1], 16)).toByte()
            i += 2
        }
        return data
    }
}

/** Takes the encryption boxes out of a segment (its samples are clear already). */
private class MP4Decrypter(
    private val excludeInit: Boolean = true
) {
    private var encryptionOverhead = 0

    // Atoms that are part of init segment (excluded when excludeInit=true)
    private val initAtoms = setOf("ftyp", "moov", "free", "skip")

    fun decryptSegment(data: ByteArray): ByteArray {
        val parser = MP4Parser(data)
        val atoms = parser.listAtoms()

        val result = ByteBuffer.allocate(data.size)
        var i = 0
        var started = false
        while (i < atoms.size) {
            val atom = atoms[i]

            // (filler between a fragment's header and its data has to stay: the header says how far away the data is)
            if (excludeInit && initAtoms.contains(atom.typeString) && !(started && (atom.typeString == "free" || atom.typeString == "skip"))) {
                i++
                continue
            }

            if (atom.typeString == "moof") started = true
            when (atom.typeString) {
                "moov" -> {
                    result.put(processMoov(atom).pack())
                    i++
                }
                "sidx" -> {
                    result.put(processSidx(atom).pack())
                    i++
                }
                "moof" -> {
                    val processedMoof = processMoof(atom)
                    result.put(processedMoof.pack())
                    i++
                }
                "mdat" -> {
                    result.put(atom.pack())
                    i++
                }
                "pssh" -> {
                    i++ // Drop top-level pssh
                }
                else -> {
                    result.put(atom.pack())
                    i++
                }
            }
        }
        return Arrays.copyOf(result.array(), result.position())
    }

    private fun processMoov(moov: MP4Atom): MP4Atom {
        val parser = MP4Parser(moov.data)
        val newMoovData = ByteBuffer.allocate(moov.data.size)
        
        while (true) {
            val atom = parser.readAtom() ?: break
            if (atom.typeString == "trak") {
                newMoovData.put(processTrak(atom).pack())
            } else if (atom.typeString != "pssh") {
                 // Skip PSSH
                newMoovData.put(atom.pack())
            }
        }
        return MP4Atom("moov", Arrays.copyOf(newMoovData.array(), newMoovData.position()))
    }

    private fun processMoof(moof: MP4Atom): MP4Atom {
        val parser = MP4Parser(moof.data)
        val atoms = parser.listAtoms()
        val newMoofData = ByteBuffer.allocate(moof.data.size)

        // First pass: calculate total encryption overhead from all trafs
        // This is needed because all trun data_offsets are relative to the start of the moof box,
        // so if we remove boxes from any traf (or moof), ALL data_offsets must be reduced by the total bytes removed.
        encryptionOverhead = 0
        for (atom in atoms) {
            if (atom.typeString == "pssh") {
                encryptionOverhead += atom.size
            } else if (atom.typeString == "traf") {
                val trafParser = MP4Parser(atom.data)
                for (trafAtom in trafParser.listAtoms()) {
                    if (trafAtom.typeString == "senc" || trafAtom.typeString == "saiz" || trafAtom.typeString == "saio"
                        || trafAtom.typeString == "sbgp" || trafAtom.typeString == "sgpd") {
                        encryptionOverhead += trafAtom.size
                    }
                }
            }
        }

        // Second pass: process atoms
        for (atom in atoms) {
            if (atom.typeString == "traf") {
                newMoofData.put(processTraf(atom).pack())
            } else if (atom.typeString != "pssh") {
                newMoofData.put(atom.pack())
            }
        }
        return MP4Atom("moof", Arrays.copyOf(newMoofData.array(), newMoofData.position()))
    }

    private fun processTraf(traf: MP4Atom): MP4Atom {
        val newTrafData = ByteBuffer.allocate(traf.data.size)
        // (the overhead is worked out in processMoof for the whole box)
        for (atom in MP4Parser(traf.data).listAtoms()) when (atom.typeString) {
            "trun" -> newTrafData.put(modifyTrun(atom).pack())
            // all encryption boxes are left out, so that a player does not look for keys
            "senc", "saiz", "saio", "sbgp", "sgpd" -> {}
            else -> newTrafData.put(atom.pack())
        }
        return MP4Atom("traf", Arrays.copyOf(newTrafData.array(), newTrafData.position()))
    }

    private fun modifyTrun(trun: MP4Atom): MP4Atom {
        val data = ByteBuffer.wrap(trun.data.clone()) // clone to modify
        val flags = data.getInt(0)
        val trunFlags = flags and 0xFFFFFF
        
        if ((trunFlags and 0x000001) != 0) {
             val currentOffset = data.getInt(8)
             data.putInt(8, currentOffset - encryptionOverhead)
        }
        return MP4Atom("trun", data.array())
    }
    
    private fun processSidx(sidx: MP4Atom): MP4Atom {
         val data = ByteBuffer.wrap(sidx.data.clone())
         // referenced_size is at offset 32 (version 0? Python code assumes offset 32)
         // Python code: unpacking >I at 32. 
         // Assuming this matches Python logic logic exactly without deep format validation
         // First reference sits after a 24-byte (version 0) or 32-byte (version 1) header.
         val version = if (sidx.data.isNotEmpty()) sidx.data[0].toInt() and 0xFF else 0
         val refAt = if (version == 0) 24 else 32
         if (sidx.data.size < refAt + 4) return sidx
         val currentSize = data.getInt(refAt)
         val referenceType = currentSize ushr 31
         val referencedSize = currentSize and 0x7FFFFFFF
         
         val newReferencedSize = referencedSize - encryptionOverhead
         val newSize = (referenceType shl 31) or (newReferencedSize and 0x7FFFFFFF)
         data.putInt(refAt, newSize)
         
         return MP4Atom("sidx", data.array())
    }

    private fun processTrak(trak: MP4Atom): MP4Atom {
        val parser = MP4Parser(trak.data)
        val newData = ByteBuffer.allocate(trak.data.size)
        
        while (true) {
            val atom = parser.readAtom() ?: break
            if (atom.typeString == "mdia") {
                newData.put(processMdia(atom).pack())
            } else {
                newData.put(atom.pack())
            }
        }
        return MP4Atom("trak", Arrays.copyOf(newData.array(), newData.position()))
    }
    
    private fun processMdia(mdia: MP4Atom): MP4Atom {
        val parser = MP4Parser(mdia.data)
        val newData = ByteBuffer.allocate(mdia.data.size)
        while(true){
             val atom = parser.readAtom() ?: break
             if (atom.typeString == "minf") {
                 newData.put(processMinf(atom).pack())
             } else {
                 newData.put(atom.pack())
             }
        }
        return MP4Atom("mdia", Arrays.copyOf(newData.array(), newData.position()))
    }
    
    private fun processMinf(minf: MP4Atom): MP4Atom {
        val parser = MP4Parser(minf.data)
        val newData = ByteBuffer.allocate(minf.data.size)
        while(true){
             val atom = parser.readAtom() ?: break
             if (atom.typeString == "stbl") {
                 newData.put(processStbl(atom).pack())
             } else {
                 newData.put(atom.pack())
             }
        }
        return MP4Atom("minf", Arrays.copyOf(newData.array(), newData.position()))
    }
    
    private fun processStbl(stbl: MP4Atom): MP4Atom {
        val parser = MP4Parser(stbl.data)
        val newData = ByteBuffer.allocate(stbl.data.size)
        while(true){
             val atom = parser.readAtom() ?: break
             if (atom.typeString == "stsd") {
                 newData.put(processStsd(atom).pack())
             } else {
                 newData.put(atom.pack())
             }
        }
        return MP4Atom("stbl", Arrays.copyOf(newData.array(), newData.position()))
    }
    
    private fun processStsd(stsd: MP4Atom): MP4Atom {
         val data = ByteBuffer.wrap(stsd.data)
         // version(1) + flags(3) + count(4)
         val entryCount = data.getInt(4)
         
         val newData = ByteBuffer.allocate(stsd.data.size)
         newData.put(stsd.data, 0, 8)
         
         val parser = MP4Parser(stsd.data)
         parser.skip(8)
         
         for (i in 0 until entryCount) {
             val entry = parser.readAtom() ?: break
             newData.put(processSampleEntry(entry).pack())
         }
         return MP4Atom("stsd", Arrays.copyOf(newData.array(), newData.position()))
    }
    
    private fun processSampleEntry(entry: MP4Atom): MP4Atom {
        val type = entry.typeString
        val fixedSize = when (type) {
            "mp4a", "enca", "ac-3", "ec-3", "Opus", "fLaC" -> {
                // AudioSampleEntry version 1 (QuickTime style) carries 16 more bytes.
                val v = if (entry.data.size >= 10) ((entry.data[8].toInt() and 0xFF) shl 8) or (entry.data[9].toInt() and 0xFF) else 0
                if (v == 1) 44 else 28
            }
            "mp4v", "encv", "avc1", "avc3", "hev1", "hvc1", "vp08", "vp09", "av01", "dvhe", "dvh1" -> 78
            // Unknown layout: guessing the header size threw away the codec boxes.
            else -> return entry
        }
        
        val newData = ByteBuffer.allocate(entry.data.size)
        if (entry.data.size < fixedSize) {
            return entry // Too short?
        }
        newData.put(entry.data, 0, fixedSize)
        
        val parser = MP4Parser(Arrays.copyOfRange(entry.data, fixedSize, entry.data.size))
        var codecFormat: String? = null
        
        while (true) {
            val atom = parser.readAtom() ?: break
            if (atom.typeString == "sinf" || atom.typeString == "schi" || atom.typeString == "tenc" || atom.typeString == "schm") {
                if (atom.typeString == "sinf") {
                    codecFormat = extractCodecFormat(atom)
                }
                // Skip
            } else {
                newData.put(atom.pack())
            }
        }
        
        val newType = codecFormat ?: type
        return MP4Atom(newType, Arrays.copyOf(newData.array(), newData.position()))
    }
    
    private fun extractCodecFormat(sinf: MP4Atom): String? =
        MP4Parser(sinf.data).listAtoms().firstOrNull { it.typeString == "frma" }?.let { String(it.data, Charsets.UTF_8).trim() } // 4 letters
}

private class MP4Parser(private val data: ByteArray) {
    var position = 0

    fun readAtom(): MP4Atom? {
        if (position + 8 > data.size) return null

        val buffer = ByteBuffer.wrap(data, position, 8)
        var size = buffer.int.toLong() and 0xFFFFFFFFL
        val typeBytes = ByteArray(4)
        buffer.get(typeBytes)
        val type = String(typeBytes, Charsets.ISO_8859_1)

        var headerSize = 8
        if (size == 1L) {
             if (position + 16 > data.size) return null
             size = ByteBuffer.wrap(data, position + 8, 8).long
             headerSize = 16
        }

        // Size 0 means "to the end of the file" (a trailing mdat is often written that way).
        if (size == 0L) size = (data.size - position).toLong()
        if (size < headerSize || position + size > data.size) return null

        val atomData = Arrays.copyOfRange(data, position + headerSize, (position + size).toInt())
        position += size.toInt()
        
        return MP4Atom(type, atomData)
    }

    fun listAtoms(): List<MP4Atom> {
        val originalPos = position
        position = 0
        val list = mutableListOf<MP4Atom>()
        while (true) {
            val atom = readAtom() ?: break
            list.add(atom)
        }
        position = originalPos
        return list
    }
    
    fun skip(bytes: Int) {
        position += bytes
    }
}

private class MP4Atom(val typeString: String, val data: ByteArray) {
    val size: Int get() = data.size + 8

    fun pack(): ByteArray {
        val buffer = ByteBuffer.allocate(size)
        buffer.putInt(size)
        buffer.put(typeString.toByteArray(Charsets.ISO_8859_1))
        buffer.put(data)
        return buffer.array()
    }
}
