package com.example.exifix.core

import java.io.IOException

/** Minimal JPEG segment walker. */
object JpegSegments {
    /**
     * Offset of the start-of-scan (SOS) marker, i.e. where the compressed image data begins.
     * An EXIF rewrite only changes segments before this point; everything from here to the end
     * of the file (image data plus any appended Motion Photo video) must stay byte-identical.
     */
    fun scanDataOffset(io: RandomAccessIO): Long {
        val b = ByteArray(4)
        if (io.size < 4) throw IOException("file too small")
        io.readFully(0, b, 2)
        if (b[0] != 0xFF.toByte() || b[1] != 0xD8.toByte()) throw IOException("not a JPEG")
        var pos = 2L
        while (pos + 2 <= io.size) {
            io.readFully(pos, b, 2)
            if (b[0] != 0xFF.toByte()) throw IOException("invalid JPEG marker at $pos")
            val marker = b[1].toInt() and 0xFF
            when {
                marker == 0xFF -> pos++ // fill byte
                marker == 0xDA || marker == 0xD9 -> return pos // SOS (or EOI before any scan)
                marker in 0xD0..0xD7 || marker == 0x01 -> pos += 2 // markers without length
                else -> {
                    if (pos + 4 > io.size) throw IOException("truncated JPEG segment at $pos")
                    io.readFully(pos, b, 4)
                    val len = ((b[2].toInt() and 0xFF) shl 8) or (b[3].toInt() and 0xFF)
                    if (len < 2) throw IOException("invalid segment length at $pos")
                    pos += 2 + len
                }
            }
        }
        throw IOException("no image data (SOS) found")
    }
}
