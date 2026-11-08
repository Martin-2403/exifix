package com.example.exifix.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.time.Instant

class Mp4MetadataTest {
    private val original = Instant.parse("2020-01-02T03:04:05Z")
    private val target = Instant.parse("2023-04-15T16:32:45Z")

    // --- tiny MP4 builder ---

    private fun u32(v: Long) = Mp4Metadata.encode(v, 4)
    private fun u64(v: Long) = Mp4Metadata.encode(v, 8)

    private fun box(type: String, vararg payload: ByteArray, largeSize: Boolean = false): ByteArray {
        val body = ByteArrayOutputStream().apply { payload.forEach { write(it) } }.toByteArray()
        val out = ByteArrayOutputStream()
        if (largeSize) {
            out.write(u32(1))
            out.write(type.toByteArray(Charsets.ISO_8859_1))
            out.write(u64(16L + body.size))
        } else {
            out.write(u32(8L + body.size))
            out.write(type.toByteArray(Charsets.ISO_8859_1))
        }
        out.write(body)
        return out.toByteArray()
    }

    /** Full box with version, flags, creation, modification and some trailing bytes. */
    private fun timeBox(type: String, version: Int, time: Instant?): ByteArray {
        val secs = time?.let(Mp4Metadata::toMp4Seconds) ?: 0L
        val width = if (version == 1) 8 else 4
        return box(
            type,
            byteArrayOf(version.toByte(), 0, 0, 0),
            Mp4Metadata.encode(secs, width),
            Mp4Metadata.encode(secs, width),
            ByteArray(20) { 0x55 }, // timescale, duration, … (not interpreted)
        )
    }

    private fun movie(version: Int = 0, moovFirst: Boolean = true, largeMdat: Boolean = false, time: Instant? = original): ByteArray {
        val ftyp = box("ftyp", "isom".toByteArray(), u32(0x200), "isomiso2mp41".toByteArray())
        val moov = box(
            "moov",
            timeBox("mvhd", version, time),
            box("trak", timeBox("tkhd", version, time), box("mdia", timeBox("mdhd", version, time), box("hdlr", ByteArray(24)))),
            box("udta", ByteArray(12) { 0x11 }),
        )
        val mdat = box("mdat", ByteArray(64) { it.toByte() }, largeSize = largeMdat)
        return if (moovFirst) ftyp + moov + mdat else ftyp + mdat + moov
    }

    // --- tests ---

    @Test fun readsVersion0AndVersion1() {
        assertEquals(original, Mp4Metadata.readCreationTime(ByteArrayIO(movie(version = 0))))
        assertEquals(original, Mp4Metadata.readCreationTime(ByteArrayIO(movie(version = 1))))
    }

    @Test fun findsAllSixFields() {
        val fields = Mp4Metadata.findTimeFields(ByteArrayIO(movie()))
        assertEquals(listOf("mvhd", "mvhd", "tkhd", "tkhd", "mdhd", "mdhd"), fields.map { it.box })
    }

    @Test fun moovAfterMdatAndLargeSizeBoxes() {
        assertEquals(original, Mp4Metadata.readCreationTime(ByteArrayIO(movie(moovFirst = false))))
        assertEquals(original, Mp4Metadata.readCreationTime(ByteArrayIO(movie(moovFirst = false, largeMdat = true))))
    }

    @Test fun unsetCreationTimeIsNull() {
        assertNull(Mp4Metadata.readCreationTime(ByteArrayIO(movie(time = null))))
    }

    @Test fun patchChangesOnlyTimestampBytes() {
        for (version in listOf(0, 1)) {
            val before = movie(version = version, moovFirst = false)
            val io = ByteArrayIO(before.copyOf())
            val previous = Mp4Metadata.writeTime(io, target)
            val after = io.bytes

            assertEquals(before.size, after.size)
            assertEquals(target, Mp4Metadata.readCreationTime(io))
            val changed = before.indices.filter { before[it] != after[it] }.toSet()
            val allowed = previous.flatMap { f -> (f.offset until f.offset + f.width).map { it.toInt() } }.toSet()
            assertTrue("only timestamp bytes may change (v$version)", allowed.containsAll(changed))
            assertTrue(changed.isNotEmpty())

            // undo restores the file byte for byte
            Mp4Metadata.restore(io, previous)
            assertArrayEquals(before, io.bytes)
        }
    }

    @Test fun rejectsNonMp4AndBrokenFiles() {
        val mkv = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()) + ByteArray(60)
        expectUnsupported(mkv)
        expectUnsupported(ByteArray(0))
        expectUnsupported(ByteArray(100) { 0x41 }) // garbage

        val good = movie()
        expectUnsupported(good.copyOf(good.size - 40)) // truncated inside mdat
        expectUnsupported(box("ftyp", ByteArray(8)) + box("mdat", ByteArray(8))) // no moov
    }

    private fun expectUnsupported(bytes: ByteArray) {
        try {
            Mp4Metadata.findTimeFields(ByteArrayIO(bytes))
            fail("expected failure for ${bytes.size} bytes")
        } catch (_: IOException) {
            // expected (UnsupportedContainerException or read error)
        }
    }
}
