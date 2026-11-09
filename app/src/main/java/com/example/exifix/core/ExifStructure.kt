package com.example.exifix.core

import java.io.IOException

/** Thrown when Exifix refuses to write a file because the result would not be exactly as intended. */
class UnsafeEditException(message: String) : IOException(message)

enum class Ifd { IFD0, EXIF, GPS, INTEROP, IFD1 }

data class TagKey(val ifd: Ifd, val tag: Int) {
    override fun toString(): String = "%s 0x%04X".format(ifd.name, tag) + (TAG_NAMES[tag]?.let { " $it" } ?: "")

    companion object {
        /** Names for messages only. */
        val TAG_NAMES = mapOf(
            0x0100 to "ImageWidth", 0x0101 to "ImageLength", 0x010E to "ImageDescription", 0x010F to "Make",
            0x0110 to "Model", 0x0112 to "Orientation", 0x0131 to "Software", 0x0132 to "DateTime",
            0x013B to "Artist", 0x0202 to "ThumbnailLength", 0x0213 to "YCbCrPositioning", 0x02BC to "XMP",
            0x4746 to "Rating", 0x4749 to "RatingPercent", 0x8298 to "Copyright", 0x9003 to "DateTimeOriginal",
            0x9004 to "DateTimeDigitized", 0x9010 to "OffsetTime", 0x9011 to "OffsetTimeOriginal",
            0x9012 to "OffsetTimeDigitized", 0x9208 to "LightSource", 0x927C to "MakerNote", 0x9286 to "UserComment",
            0x9C9B to "XPTitle", 0x9C9C to "XPComment", 0x9C9D to "XPAuthor", 0x9C9E to "XPKeywords",
            0x9C9F to "XPSubject", 0xA005 to "InteropIFD", 0xC4A5 to "PrintIM", 0xEA1C to "Padding",
        )
    }
}

/**
 * One TIFF entry. [data] holds the value bytes in big-endian order, so the file's byte order
 * doesn't matter. [entryPos] is where the 12-byte entry starts in the TIFF block (not compared).
 */
class TagValue(val type: Int, val count: Long, val data: ByteArray, val entryPos: Long = -1) {
    override fun equals(other: Any?) =
        other is TagValue && type == other.type && count == other.count && data.contentEquals(other.data)

    override fun hashCode() = (31 * type + count.hashCode()) * 31 + data.contentHashCode()

    val isAscii get() = type == ExifStructure.ASCII
    val ascii: String get() = String(data, Charsets.ISO_8859_1).trimEnd('\u0000')

    /** First value of an integer type, or null for other types. */
    fun intValue(): Long? {
        fun u(n: Int): Long? = if (data.size < n) null else (0 until n).fold(0L) { acc, i -> (acc shl 8) or (data[i].toLong() and 0xFF) }
        return when (type) {
            1 -> u(1) // BYTE
            3 -> u(2) // SHORT
            4, 13 -> u(4) // LONG, IFD
            6 -> u(1)?.toByte()?.toLong()
            8 -> u(2)?.toShort()?.toLong()
            9 -> u(4)?.toInt()?.toLong()
            else -> null
        }
    }
}

/**
 * The tags of an EXIF block (IFD0, Exif, GPS, Interoperability and thumbnail IFDs) and the
 * thumbnail bytes, parsed independently of Android's ExifInterface. Used to prove that a
 * rewrite changed nothing but the date tags.
 *
 * Offset fields (sub-IFD pointers, thumbnail offset) are not part of [tags]: they change
 * whenever the block is laid out again. Anything Exifix can't account for exactly makes
 * [parse] throw [UnsafeEditException], so such files are never written.
 */
class ExifStructure(
    val tags: Map<TagKey, TagValue>,
    val thumbnail: ByteArray?,
    val littleEndian: Boolean = false,
    /** Position and entry count of every directory in the TIFF block. */
    val directories: List<Pair<Long, Int>> = emptyList(),
) {
    /** True if [tag] is present in any directory. */
    fun has(tag: Int) = tags.keys.any { it.tag == tag }

    companion object {
        const val ASCII = 2
        const val UNDEFINED = 7
        private val TYPE_SIZES = mapOf(1 to 1, 2 to 1, 3 to 2, 4 to 4, 5 to 8, 6 to 1, 7 to 1, 8 to 2, 9 to 4, 10 to 8, 11 to 4, 12 to 8, 13 to 4)
        private const val EXIF_POINTER = 0x8769
        private const val GPS_POINTER = 0x8825
        private const val INTEROP_POINTER = 0xA005
        private const val THUMB_OFFSET = 0x0201
        private const val THUMB_LENGTH = 0x0202
        private const val STRIP_OFFSETS = 0x0111
        private const val SUB_IFDS = 0x014A

        fun parse(tiff: ByteArray): ExifStructure = Parser(tiff).run()
    }

    private class Parser(val b: ByteArray) {
        val little: Boolean = when {
            b.size >= 8 && b[0] == 0x49.toByte() && b[1] == 0x49.toByte() -> true
            b.size >= 8 && b[0] == 0x4D.toByte() && b[1] == 0x4D.toByte() -> false
            else -> throw UnsafeEditException("EXIF block has no valid TIFF header")
        }
        val tags = LinkedHashMap<TagKey, TagValue>()
        val visited = mutableSetOf<Long>()
        val directories = mutableListOf<Pair<Long, Int>>()
        var thumbOffset: Long? = null

        fun check(pos: Long, n: Long) {
            if (pos < 0 || n < 0 || pos + n > b.size) throw UnsafeEditException("EXIF offset out of range")
        }

        fun u16(pos: Long): Int {
            check(pos, 2)
            val x = b[pos.toInt()].toInt() and 0xFF
            val y = b[pos.toInt() + 1].toInt() and 0xFF
            return if (little) x or (y shl 8) else (x shl 8) or y
        }

        fun u32(pos: Long): Long {
            check(pos, 4)
            val p = pos.toInt()
            val v = (0 until 4).map { b[p + it].toLong() and 0xFF }
            return if (little) v[0] or (v[1] shl 8) or (v[2] shl 16) or (v[3] shl 24) else (v[0] shl 24) or (v[1] shl 16) or (v[2] shl 8) or v[3]
        }

        fun run(): ExifStructure {
            if (u16(2) != 42) throw UnsafeEditException("EXIF block has no valid TIFF header")
            val sub = mutableMapOf<Ifd, Long>()
            val next = readIfd(u32(4), Ifd.IFD0, sub)
            sub[Ifd.EXIF]?.let { readIfd(it, Ifd.EXIF, sub) }
            sub[Ifd.GPS]?.let { readIfd(it, Ifd.GPS, sub) }
            sub[Ifd.INTEROP]?.let { readIfd(it, Ifd.INTEROP, sub) }
            var thumbnail: ByteArray? = null
            if (next != 0L) {
                val after = readIfd(next, Ifd.IFD1, sub)
                if (after != 0L) throw UnsafeEditException("EXIF block has more than two image directories")
                val offset = thumbOffset
                val length = tags[TagKey(Ifd.IFD1, THUMB_LENGTH)]?.intValue()
                if (offset != null || length != null) {
                    if (offset == null || length == null) throw UnsafeEditException("incomplete EXIF thumbnail")
                    check(offset, length)
                    thumbnail = b.copyOfRange(offset.toInt(), (offset + length).toInt())
                }
            }
            return ExifStructure(tags, thumbnail, little, directories)
        }

        /** Reads one IFD into [tags]; returns the offset of the next IFD (0 = none). */
        fun readIfd(offset: Long, ifd: Ifd, sub: MutableMap<Ifd, Long>): Long {
            if (offset < 8 || !visited.add(offset)) throw UnsafeEditException("invalid EXIF directory offset")
            val n = u16(offset)
            check(offset + 2, n * 12L + 4)
            directories += offset to n
            for (i in 0 until n) {
                val e = offset + 2 + i * 12L
                val tag = u16(e)
                val type = u16(e + 2)
                val count = u32(e + 4)
                val key = TagKey(ifd, tag)
                val size = TYPE_SIZES[type] ?: throw UnsafeEditException("unknown value type $type in $key")
                val byteCount = count * size
                if (byteCount > b.size) throw UnsafeEditException("EXIF value too large in $key")
                val dataPos = if (byteCount <= 4) e + 8 else u32(e + 8)
                check(dataPos, byteCount)

                val pointerTarget = when {
                    ifd == Ifd.IFD0 && tag == EXIF_POINTER -> Ifd.EXIF
                    ifd == Ifd.IFD0 && tag == GPS_POINTER -> Ifd.GPS
                    ifd == Ifd.EXIF && tag == INTEROP_POINTER -> Ifd.INTEROP
                    else -> null
                }
                if (pointerTarget != null || (ifd == Ifd.IFD1 && tag == THUMB_OFFSET)) {
                    if (count != 1L || (type != 4 && type != 13)) throw UnsafeEditException("invalid pointer $key")
                    if (pointerTarget != null) sub[pointerTarget] = u32(e + 8) else thumbOffset = u32(e + 8)
                    continue
                }
                if (tag == SUB_IFDS || (ifd == Ifd.IFD1 && tag == STRIP_OFFSETS)) {
                    throw UnsafeEditException("unusual EXIF layout ($key)")
                }
                if (key in tags) throw UnsafeEditException("duplicate EXIF tag $key")
                tags[key] = TagValue(type, count, normalize(b.copyOfRange(dataPos.toInt(), (dataPos + byteCount).toInt()), type), e)
            }
            return u32(offset + 2 + n * 12L)
        }

        /** Converts multi-byte values to big-endian. */
        fun normalize(raw: ByteArray, type: Int): ByteArray {
            val unit = when (type) {
                3, 8 -> 2
                4, 5, 9, 10, 11, 13 -> 4 // rationals are two 4-byte integers
                12 -> 8
                else -> 1
            }
            if (!little || unit == 1) return raw
            val out = raw.copyOf()
            var i = 0
            while (i + unit <= out.size) {
                for (k in 0 until unit / 2) {
                    val t = out[i + k]
                    out[i + k] = out[i + unit - 1 - k]
                    out[i + unit - 1 - k] = t
                }
                i += unit
            }
            return out
        }
    }
}

/** Compares an EXIF block before and after a rewrite. */
object ExifDiff {
    /** Tags Exifix writes, and the directory each one belongs in. */
    val WRITTEN_TAG_IFD = mapOf(
        0x0132 to Ifd.IFD0, // DateTime
        0x9003 to Ifd.EXIF, // DateTimeOriginal
        0x9004 to Ifd.EXIF, // DateTimeDigitized
        0x9010 to Ifd.EXIF, // OffsetTime
        0x9011 to Ifd.EXIF, // OffsetTimeOriginal
        0x9012 to Ifd.EXIF, // OffsetTimeDigitized
    )

    private val IMAGE_WIDTH = TagKey(Ifd.IFD0, 0x0100)
    private val IMAGE_LENGTH = TagKey(Ifd.IFD0, 0x0101)

    /**
     * Everything that differs from the intended edit. [before] is the original block (null if
     * the file had none), [expected] maps tag id to the ASCII value Exifix meant to set (null =
     * remove), [frame] is (width, height) from the JPEG frame header. An empty list means only
     * the intended tags changed. The one tolerated side effect: ExifInterface replaces an
     * existing ImageWidth / ImageLength in IFD0 with the real pixel size from the frame header.
     */
    /**
     * ExifInterface re-labels UNDEFINED values (e.g. ExifVersion "0232") as the type in its own
     * tag table (ASCII) when it rewrites a file: same bytes, wrong type code. Returns the TIFF
     * positions of the 2-byte type fields in [after] that must be set back to UNDEFINED.
     */
    fun undefinedTypeFixes(before: ExifStructure?, after: ExifStructure): List<Long> {
        val old = before?.tags ?: return emptyList()
        return after.tags.mapNotNull { (key, b) ->
            val a = old[key] ?: return@mapNotNull null
            if (a.type == ExifStructure.UNDEFINED && b.type != ExifStructure.UNDEFINED && b.count == a.count &&
                b.data.contentEquals(a.data) && b.entryPos >= 0
            ) {
                b.entryPos + 2
            } else {
                null
            }
        }
    }

    /**
     * Undoes two layout quirks of ExifInterface in a rewritten TIFF block (same length, values
     * untouched): UNDEFINED type codes it re-labelled (see [undefinedTypeFixes]), and directory
     * entries it wrote out of order (TIFF requires ascending tag numbers; value offsets are
     * absolute, so entries can be reordered freely).
     */
    fun repair(afterTiff: ByteArray, before: ExifStructure?): ByteArray {
        val out = afterTiff.copyOf()
        val after = ExifStructure.parse(out)
        val code = if (after.littleEndian) byteArrayOf(ExifStructure.UNDEFINED.toByte(), 0) else byteArrayOf(0, ExifStructure.UNDEFINED.toByte())
        for (pos in undefinedTypeFixes(before, after)) {
            out[pos.toInt()] = code[0]
            out[pos.toInt() + 1] = code[1]
        }
        for ((offset, n) in after.directories) {
            val start = (offset + 2).toInt()
            val entries = (0 until n).map { out.copyOfRange(start + it * 12, start + it * 12 + 12) }
            fun tagOf(e: ByteArray): Int {
                val x = e[0].toInt() and 0xFF
                val y = e[1].toInt() and 0xFF
                return if (after.littleEndian) x or (y shl 8) else (x shl 8) or y
            }
            entries.sortedBy(::tagOf).forEachIndexed { i, e -> e.copyInto(out, start + i * 12) }
        }
        return out
    }

    fun problems(before: ExifStructure?, after: ExifStructure, expected: Map<Int, String?>, frame: Pair<Int, Int>?): List<String> {
        val problems = mutableListOf<String>()
        val old = before?.tags.orEmpty()
        val new = after.tags

        for ((tag, value) in expected) {
            val home = WRITTEN_TAG_IFD[tag] ?: throw IllegalArgumentException("tag 0x%04X is not a date tag".format(tag))
            for (ifd in Ifd.entries) {
                val v = new[TagKey(ifd, tag)] ?: continue
                if (value == null) {
                    problems += "${TagKey(ifd, tag)} still present"
                } else if (!v.isAscii || v.ascii != value) {
                    problems += "${TagKey(ifd, tag)} is '${if (v.isAscii) v.ascii else "?"}', expected '$value'"
                }
            }
            if (value != null && TagKey(home, tag) !in new) problems += "${TagKey(home, tag)} not written"
        }

        for (key in old.keys + new.keys) {
            if (key.tag in expected) continue
            val a = old[key]
            val b = new[key]
            when {
                a == b -> Unit
                b == null -> problems += "$key would be removed"
                a == null -> problems += "$key would be added"
                (key == IMAGE_WIDTH || key == IMAGE_LENGTH) && frame != null &&
                    b.intValue() == (if (key == IMAGE_WIDTH) frame.first else frame.second).toLong() -> Unit
                else -> problems += "$key would change"
            }
        }

        val oldThumb = before?.thumbnail
        when {
            oldThumb == null && after.thumbnail != null -> problems += "a thumbnail would be added"
            oldThumb != null && after.thumbnail == null -> problems += "the thumbnail would be removed"
            oldThumb != null && !oldThumb.contentEquals(after.thumbnail) -> problems += "the thumbnail would change"
        }
        return problems
    }
}
