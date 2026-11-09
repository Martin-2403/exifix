package com.example.exifix.core

import java.io.IOException

/** Minimal JPEG segment walker. */
object JpegSegments {
    /** One marker segment before the image data; [length] includes the two marker bytes. */
    data class Segment(val marker: Int, val offset: Long, val length: Long)

    /** Segments up to the start of scan, and the offset of the SOS marker. */
    class Layout(val segments: List<Segment>, val scanOffset: Long)

    private val EXIF_ID = byteArrayOf(0x45, 0x78, 0x69, 0x66, 0, 0) // "Exif\0\0"

    /**
     * Offset of the start-of-scan (SOS) marker, i.e. where the compressed image data begins.
     * An EXIF rewrite only changes segments before this point; everything from here to the end
     * of the file (image data plus any appended Motion Photo video) must stay byte-identical.
     */
    fun scanDataOffset(io: RandomAccessIO): Long = layout(io).scanOffset

    fun layout(io: RandomAccessIO): Layout {
        val b = ByteArray(4)
        if (io.size < 4) throw IOException("file too small")
        io.readFully(0, b, 2)
        if (b[0] != 0xFF.toByte() || b[1] != 0xD8.toByte()) throw IOException("not a JPEG")
        val segments = mutableListOf<Segment>()
        var pos = 2L
        while (pos + 2 <= io.size) {
            io.readFully(pos, b, 2)
            if (b[0] != 0xFF.toByte()) throw IOException("invalid JPEG marker at $pos")
            val marker = b[1].toInt() and 0xFF
            when {
                marker == 0xFF -> pos++ // fill byte
                marker == 0xDA || marker == 0xD9 -> return Layout(segments, pos) // SOS (or EOI before any scan)
                marker in 0xD0..0xD7 || marker == 0x01 -> {
                    segments += Segment(marker, pos, 2) // markers without length
                    pos += 2
                }
                else -> {
                    if (pos + 4 > io.size) throw IOException("truncated JPEG segment at $pos")
                    io.readFully(pos, b, 4)
                    val len = ((b[2].toInt() and 0xFF) shl 8) or (b[3].toInt() and 0xFF)
                    if (len < 2) throw IOException("invalid segment length at $pos")
                    if (pos + 2 + len > io.size) throw IOException("truncated JPEG segment at $pos")
                    segments += Segment(marker, pos, 2L + len)
                    pos += 2 + len
                }
            }
        }
        throw IOException("no image data (SOS) found")
    }

    /** True for an APP1 segment holding EXIF data. */
    fun isExif(io: RandomAccessIO, s: Segment): Boolean {
        if (s.marker != 0xE1 || s.length < 4 + EXIF_ID.size) return false
        val id = ByteArray(EXIF_ID.size)
        io.readFully(s.offset + 4, id)
        return id.contentEquals(EXIF_ID)
    }

    /** The TIFF structure inside an EXIF APP1 segment (after "Exif\0\0"). */
    fun exifPayload(io: RandomAccessIO, s: Segment): ByteArray {
        val start = s.offset + 4 + EXIF_ID.size
        val out = ByteArray((s.offset + s.length - start).toInt())
        io.readFully(start, out)
        return out
    }

    /** Width and height from the frame header (SOFn), or null if there is none. */
    fun frameSize(io: RandomAccessIO, layout: Layout): Pair<Int, Int>? {
        val sof = layout.segments.firstOrNull {
            it.marker in 0xC0..0xCF && it.marker != 0xC4 && it.marker != 0xC8 && it.marker != 0xCC && it.length >= 9
        } ?: return null
        val b = ByteArray(5)
        io.readFully(sof.offset + 4, b)
        val height = ((b[1].toInt() and 0xFF) shl 8) or (b[2].toInt() and 0xFF)
        val width = ((b[3].toInt() and 0xFF) shl 8) or (b[4].toInt() and 0xFF)
        return width to height
    }
}

/** Byte comparisons and hashing on [RandomAccessIO]. */
object IoCompare {
    private const val CHUNK = 64 * 1024

    /** True if [length] bytes at [posA] in [a] equal those at [posB] in [b]. */
    fun rangesEqual(a: RandomAccessIO, posA: Long, b: RandomAccessIO, posB: Long, length: Long): Boolean {
        if (length < 0 || posA < 0 || posB < 0 || posA + length > a.size || posB + length > b.size) return false
        val bufA = ByteArray(CHUNK)
        val bufB = ByteArray(CHUNK)
        var done = 0L
        while (done < length) {
            val n = minOf(CHUNK.toLong(), length - done).toInt()
            a.readFully(posA + done, bufA, n)
            b.readFully(posB + done, bufB, n)
            if (n == CHUNK) {
                if (!bufA.contentEquals(bufB)) return false // platform-optimized
            } else {
                for (i in 0 until n) if (bufA[i] != bufB[i]) return false
            }
            done += n
        }
        return true
    }

    fun sha256(io: RandomAccessIO): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(CHUNK)
        var pos = 0L
        while (pos < io.size) {
            val n = minOf(CHUNK.toLong(), io.size - pos).toInt()
            io.readFully(pos, buf, n)
            md.update(buf, 0, n)
            pos += n
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * True if [current] could be the result of an interrupted in-place overwrite of [original]
     * with [edited]: every byte equals the byte at the same position in one of the two (or is
     * zero in a region that was being extended), and the length lies between the two lengths.
     * A file that was changed by something else afterwards does not pass.
     */
    fun looksLikeInterruptedOverwrite(current: RandomAccessIO, original: RandomAccessIO, edited: RandomAccessIO): Boolean {
        val minLen = minOf(original.size, edited.size)
        val maxLen = maxOf(original.size, edited.size)
        if (current.size < minLen || current.size > maxLen) return false
        val c = ByteArray(CHUNK)
        val o = ByteArray(CHUNK)
        val e = ByteArray(CHUNK)
        var pos = 0L
        while (pos < current.size) {
            val n = minOf(CHUNK.toLong(), current.size - pos).toInt()
            current.readFully(pos, c, n)
            val nO = (original.size - pos).coerceIn(0, n.toLong()).toInt()
            val nE = (edited.size - pos).coerceIn(0, n.toLong()).toInt()
            if (nO > 0) original.readFully(pos, o, nO)
            if (nE > 0) edited.readFully(pos, e, nE)
            // fast path: a whole chunk that is entirely old or entirely new
            if (n == CHUNK && ((nO == n && c.contentEquals(o)) || (nE == n && c.contentEquals(e)))) {
                pos += n
                continue
            }
            for (i in 0 until n) {
                val fromOriginal = i < nO && c[i] == o[i]
                val fromEdited = i < nE && c[i] == e[i]
                val extension = pos + i >= minLen && c[i] == 0.toByte()
                if (!fromOriginal && !fromEdited && !extension) return false
            }
            pos += n
        }
        return true
    }
}
