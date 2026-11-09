package com.example.exifix.core

import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

class JpegSegmentsTest {
    private fun ff(vararg b: Int) = ByteArray(b.size) { b[it].toByte() }
    private fun segment(marker: Int, payload: Int) = ff(0xFF, marker, (payload + 2) shr 8, (payload + 2) and 0xFF) + ByteArray(payload)

    @Test fun findsSosAfterAppSegments() {
        val head = ff(0xFF, 0xD8) + segment(0xE0, 14) + segment(0xE1, 300) + segment(0xDB, 65)
        val jpeg = head + ff(0xFF, 0xDA, 0x00, 0x08) + ByteArray(100) + ff(0xFF, 0xD9) + ByteArray(500) // + trailer
        assertEquals(head.size.toLong(), JpegSegments.scanDataOffset(ByteArrayIO(jpeg)))
    }

    @Test fun skipsFillBytes() {
        val head = ff(0xFF, 0xD8) + segment(0xE1, 10) + ff(0xFF)
        val jpeg = head + ff(0xFF, 0xDA) + ByteArray(10)
        assertEquals(head.size.toLong(), JpegSegments.scanDataOffset(ByteArrayIO(jpeg)))
    }

    @Test fun rejectsBrokenFiles() {
        for (bad in listOf(ByteArray(0), ff(0x89, 0x50, 0x4E, 0x47), ff(0xFF, 0xD8) + segment(0xE1, 10), ff(0xFF, 0xD8, 0x00, 0x00))) {
            try {
                JpegSegments.scanDataOffset(ByteArrayIO(bad))
                fail("expected failure")
            } catch (_: IOException) {
            }
        }
    }

    @Test fun listsSegmentsFindsExifAndFrameSize() {
        val exif = ff(0xFF, 0xE1, 0x00, 0x10) + "Exif".toByteArray() + ff(0, 0) + "MM\u0000*".toByteArray() + ff(0, 0, 0, 8)
        val sof = ff(0xFF, 0xC0, 0x00, 0x11, 0x08, 0x01, 0xE0, 0x02, 0x80) + ByteArray(10) // 640 x 480
        val head = ff(0xFF, 0xD8) + segment(0xE0, 14) + exif + segment(0xE1, 30) + sof
        val jpeg = head + ff(0xFF, 0xDA, 0x00, 0x08) + ByteArray(20)
        val io = ByteArrayIO(jpeg)
        val layout = JpegSegments.layout(io)
        assertEquals(head.size.toLong(), layout.scanOffset)
        assertEquals(listOf(0xE0, 0xE1, 0xE1, 0xC0), layout.segments.map { it.marker })
        assertEquals(listOf(false, true, false, false), layout.segments.map { JpegSegments.isExif(io, it) })
        assertEquals("MM", String(JpegSegments.exifPayload(io, layout.segments[1]).copyOf(2)))
        assertEquals(640 to 480, JpegSegments.frameSize(io, layout))
    }

    @Test fun rejectsSegmentRunningPastTheEnd() {
        val jpeg = ff(0xFF, 0xD8) + ff(0xFF, 0xE1, 0x10, 0x00) + ByteArray(10)
        try {
            JpegSegments.layout(ByteArrayIO(jpeg))
            fail("expected failure")
        } catch (_: IOException) {
        }
    }
}
