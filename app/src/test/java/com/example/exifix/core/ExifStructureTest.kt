package com.example.exifix.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class ExifStructureTest {
    /** Minimal TIFF writer: IFD0 (+ Exif IFD pointer), Exif IFD, optional IFD1 with a JPEG thumbnail. */
    private class Tiff(val little: Boolean) {
        class E(val tag: Int, val type: Int, val count: Int, val data: ByteArray)

        val order: ByteOrder = if (little) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN
        fun ascii(tag: Int, s: String) = E(tag, 2, s.length + 1, s.toByteArray() + 0)
        fun short(tag: Int, v: Int) = E(tag, 3, 1, ByteBuffer.allocate(2).order(order).putShort(v.toShort()).array())
        fun long(tag: Int, v: Long) = E(tag, 4, 1, ByteBuffer.allocate(4).order(order).putInt(v.toInt()).array())
        fun rational(tag: Int, n: Int, d: Int) = E(tag, 5, 1, ByteBuffer.allocate(8).order(order).putInt(n).putInt(d).array())
        fun undefined(tag: Int, b: ByteArray) = E(tag, 7, b.size, b)

        fun build(ifd0: List<E>, exif: List<E>, ifd1: List<E>? = null, thumb: ByteArray? = null): ByteArray {
            fun size(n: Int) = 2 + 12 * n + 4
            val ifd0All = ifd0 + if (exif.isNotEmpty()) listOf(long(0x8769, 0)) else emptyList()
            val ifd1All = ifd1?.let { it + if (thumb != null) listOf(long(0x0201, 0), long(0x0202, thumb.size.toLong())) else emptyList() }
            val ifd0Off = 8
            val exifOff = ifd0Off + size(ifd0All.size)
            val ifd1Off = exifOff + if (exif.isNotEmpty()) size(exif.size) else 0
            var dataOff = ifd1Off + (ifd1All?.let { size(it.size) } ?: 0)
            val buf = ByteBuffer.allocate(4096).order(order)
            buf.put(if (little) "II".toByteArray() else "MM".toByteArray()).putShort(42).putInt(ifd0Off)
            val data = ByteBuffer.allocate(2048).order(order)
            val thumbOff = dataOff + (ifd0All + exif + ifd1All.orEmpty()).filter { it.data.size > 4 }.sumOf { it.data.size }

            fun writeIfd(at: Int, entries: List<E>, next: Int) {
                buf.position(at)
                buf.putShort(entries.size.toShort())
                for (e in entries) {
                    buf.putShort(e.tag.toShort()).putShort(e.type.toShort()).putInt(e.count)
                    when {
                        e.tag == 0x8769 && entries === ifd0All -> buf.putInt(exifOff)
                        e.tag == 0x0201 -> buf.putInt(thumbOff)
                        e.data.size <= 4 -> buf.put(e.data.copyOf(4))
                        else -> {
                            buf.putInt(dataOff + data.position())
                            data.put(e.data)
                        }
                    }
                }
                buf.putInt(next)
            }
            val base = dataOff
            writeIfd(ifd0Off, ifd0All, if (ifd1All != null) ifd1Off else 0)
            if (exif.isNotEmpty()) writeIfd(exifOff, exif, 0)
            ifd1All?.let { writeIfd(ifd1Off, it, 0) }
            dataOff = base
            buf.position(dataOff)
            buf.put(data.array(), 0, data.position())
            thumb?.let { buf.position(thumbOff); buf.put(it) }
            return buf.array().copyOf(maxOf(buf.position(), thumbOff + (thumb?.size ?: 0)))
        }
    }

    private val thumb = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 3, 4, 0xFF.toByte(), 0xD9.toByte())

    private fun sample(t: Tiff, dto: String = "2020:01:01 10:00:00", make: String = "Pixel", extraExif: List<Tiff.E> = emptyList()) = t.build(
        ifd0 = listOf(t.ascii(0x010F, make), t.short(0x0112, 1), t.ascii(0x0132, dto), t.rational(0x011A, 72, 1)),
        exif = listOf(t.ascii(0x9003, dto), t.ascii(0x9004, dto), t.undefined(0x927C, ByteArray(20) { it.toByte() })) + extraExif,
        ifd1 = listOf(t.short(0x0103, 6)),
        thumb = thumb,
    )

    private val newDate = "2023:04:15 18:32:45"
    private val dates = mapOf(0x0132 to newDate, 0x9003 to newDate, 0x9004 to newDate)

    @Test fun parsesBothByteOrdersToTheSameTags() {
        val le = ExifStructure.parse(sample(Tiff(true)))
        val be = ExifStructure.parse(sample(Tiff(false)))
        assertEquals(le.tags, be.tags)
        assertEquals("Pixel", le.tags[TagKey(Ifd.IFD0, 0x010F)]!!.ascii)
        assertEquals(1L, le.tags[TagKey(Ifd.IFD0, 0x0112)]!!.intValue())
        assertTrue(thumb.contentEquals(le.thumbnail))
        // pointers are not compared
        assertTrue(TagKey(Ifd.IFD0, 0x8769) !in le.tags && TagKey(Ifd.IFD1, 0x0201) !in le.tags)
    }

    @Test fun onlyDatesChangedIsAccepted() {
        val before = ExifStructure.parse(sample(Tiff(true)))
        // rewritten in the other byte order: values are compared, not bytes
        val after = ExifStructure.parse(sample(Tiff(false), dto = newDate))
        assertEquals(emptyList<String>(), ExifDiff.problems(before, after, dates, 640 to 480))
    }

    @Test fun reportsLostChangedAndAddedTags() {
        val t = Tiff(true)
        val before = ExifStructure.parse(sample(t, extraExif = listOf(t.undefined(0xEA1C, ByteArray(8)))))
        val after = ExifStructure.parse(sample(t, dto = newDate, make = "Pixe1", extraExif = listOf(t.short(0x9208, 4))))
        val p = ExifDiff.problems(before, after, dates, null)
        assertEquals(3, p.size)
        assertTrue(p.any { "0xEA1C" in it && "removed" in it })
        assertTrue(p.any { "Make" in it && "change" in it })
        assertTrue(p.any { "LightSource" in it && "added" in it })
    }

    @Test fun onlyAStalePixelSizeMayBeCorrected() {
        val t = Tiff(true)
        val stale = listOf(t.ascii(0x010F, "Pixel"), t.long(0x0100, 123), t.long(0x0101, 45))
        val before = ExifStructure.parse(t.build(stale + t.ascii(0x0132, "2020:01:01 10:00:00"), emptyList()))
        val corrected = listOf(t.ascii(0x010F, "Pixel"), t.short(0x0100, 640), t.short(0x0101, 480), t.ascii(0x0132, newDate))
        val after = ExifStructure.parse(t.build(corrected, listOf(t.ascii(0x9003, newDate), t.ascii(0x9004, newDate))))
        assertEquals(emptyList<String>(), ExifDiff.problems(before, after, dates, 640 to 480))
        assertEquals(2, ExifDiff.problems(before, after, dates, 800 to 600).size)
    }

    @Test fun refusesTagsExifInterfaceInvents() {
        val t = Tiff(false)
        val after = ExifStructure.parse(
            t.build(
                ifd0 = listOf(t.ascii(0x0132, newDate), t.short(0x0112, 0), t.long(0x0100, 640), t.long(0x0101, 480)),
                exif = listOf(t.ascii(0x9003, newDate), t.ascii(0x9004, newDate), t.long(0x9208, 0), t.ascii(0x9286, "comment")),
            ),
        )
        val p = ExifDiff.problems(null, after, dates, 640 to 480)
        assertEquals(5, p.size)
        assertTrue(p.all { "added" in it })
        val datesOnly = ExifStructure.parse(t.build(listOf(t.ascii(0x0132, newDate)), listOf(t.ascii(0x9003, newDate), t.ascii(0x9004, newDate))))
        assertEquals(emptyList<String>(), ExifDiff.problems(null, datesOnly, dates, 640 to 480))
    }

    @Test fun repairRestoresTypeCodesAndEntryOrder() {
        val t = Tiff(true)
        val version = "0232".toByteArray()
        val before = ExifStructure.parse(t.build(listOf(t.ascii(0x010F, "Pixel")), listOf(t.undefined(0x9000, version), t.ascii(0x9003, newDate))))
        // what ExifInterface writes: entries out of order, ExifVersion re-labelled as ASCII
        val written = t.build(
            listOf(t.ascii(0x0132, newDate), t.ascii(0x010F, "Pixel")),
            listOf(t.ascii(0x9003, newDate), Tiff.E(0x9000, 2, 4, version)),
        )
        val repaired = ExifDiff.repair(written, before)
        assertEquals(written.size, repaired.size)
        val r = ExifStructure.parse(repaired)
        assertEquals(7, r.tags[TagKey(Ifd.EXIF, 0x9000)]!!.type)
        for (ifd in listOf(Ifd.IFD0, Ifd.EXIF)) {
            val order = r.tags.filterKeys { it.ifd == ifd }.entries.sortedBy { it.value.entryPos }.map { it.key.tag }
            assertEquals(order.sorted(), order)
        }
        // values are untouched
        val w = ExifStructure.parse(written)
        for ((k, v) in w.tags) assertTrue(v.data.contentEquals(r.tags[k]!!.data))
        assertEquals(emptyList<String>(), ExifDiff.problems(before, r, mapOf(0x0132 to newDate, 0x9003 to newDate), null))
    }

    @Test fun checksTheWrittenValuesThemselves() {
        val before = ExifStructure.parse(sample(Tiff(true)))
        val unchanged = ExifStructure.parse(sample(Tiff(true)))
        val p = ExifDiff.problems(before, unchanged, dates, null)
        assertEquals(3, p.size) // three date tags still hold the old value
        // removing a tag (undo of a tag that was absent): must be gone
        val p2 = ExifDiff.problems(before, unchanged, mapOf(0x9004 to null), null)
        assertTrue(p2.single().contains("still present"))
    }

    @Test fun thumbnailMustStayIdentical() {
        val t = Tiff(true)
        val before = ExifStructure.parse(sample(t))
        val changedThumb = t.build(
            ifd0 = listOf(t.ascii(0x010F, "Pixel"), t.short(0x0112, 1), t.ascii(0x0132, newDate), t.rational(0x011A, 72, 1)),
            exif = listOf(t.ascii(0x9003, newDate), t.ascii(0x9004, newDate), t.undefined(0x927C, ByteArray(20) { it.toByte() })),
            ifd1 = listOf(t.short(0x0103, 6)),
            thumb = thumb.copyOf().also { it[3] = 9 },
        )
        assertTrue(ExifDiff.problems(before, ExifStructure.parse(changedThumb), dates, null).single().contains("thumbnail"))
    }

    @Test fun refusesStructuresItCannotAccountFor() {
        val t = Tiff(true)
        val good = sample(t)
        val cases = listOf(
            "bad header" to byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8),
            "IFD0 offset out of range" to good.copyOf().also { it[6] = 0x7F },
            "truncated" to good.copyOf(40),
            "unknown type" to t.build(listOf(Tiff.E(0x010F, 99, 1, ByteArray(4))), emptyList()),
            "duplicate tag" to t.build(listOf(t.short(0x0112, 1), t.short(0x0112, 1)), emptyList()),
            "strip thumbnail" to t.build(listOf(t.short(0x0112, 1)), emptyList(), ifd1 = listOf(t.long(0x0111, 100))),
        )
        for ((name, bytes) in cases) {
            try {
                ExifStructure.parse(bytes)
                fail("expected refusal: $name")
            } catch (_: UnsafeEditException) {
            }
        }
        assertNotNull(ExifStructure.parse(good))
    }
}

class UndefinedTypeFixTest {
    @Test fun findsRetypedUndefinedValues() {
        val ver = "0232".toByteArray()
        val before = ExifStructure(mapOf(TagKey(Ifd.EXIF, 0x9000) to TagValue(7, 4, ver, 100)), null)
        val after = ExifStructure(
            mapOf(
                TagKey(Ifd.EXIF, 0x9000) to TagValue(2, 4, ver, 40),
                TagKey(Ifd.EXIF, 0x9003) to TagValue(2, 20, ByteArray(20), 52),
            ),
            null,
        )
        assertEquals(listOf(42L), ExifDiff.undefinedTypeFixes(before, after))
        // different bytes: not a pure re-label, left for problems() to report
        val changed = ExifStructure(mapOf(TagKey(Ifd.EXIF, 0x9000) to TagValue(2, 4, "0230".toByteArray(), 40)), null)
        assertEquals(emptyList<Long>(), ExifDiff.undefinedTypeFixes(before, changed))
        assertEquals(emptyList<Long>(), ExifDiff.undefinedTypeFixes(null, after))
    }
}
