package com.example.exifix.core

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.time.Instant

/** Minimal positional I/O so the MP4 logic can run on a file channel or an in-memory buffer. */
interface RandomAccessIO {
    val size: Long
    fun readFully(position: Long, buffer: ByteArray, length: Int = buffer.size)
    fun write(position: Long, data: ByteArray)
}

class ByteArrayIO(var bytes: ByteArray) : RandomAccessIO {
    override val size: Long get() = bytes.size.toLong()
    override fun readFully(position: Long, buffer: ByteArray, length: Int) {
        if (position < 0 || position + length > bytes.size) throw IOException("read past end")
        System.arraycopy(bytes, position.toInt(), buffer, 0, length)
    }
    override fun write(position: Long, data: ByteArray) {
        if (position < 0 || position + data.size > bytes.size) throw IOException("write past end")
        System.arraycopy(data, 0, bytes, position.toInt(), data.size)
    }
}

/** Positional reads/writes on a channel; [writeChannel] may be null for read-only use. */
class ChannelIO(private val readChannel: FileChannel, private val writeChannel: FileChannel? = null) : RandomAccessIO {
    override val size: Long get() = readChannel.size()
    override fun readFully(position: Long, buffer: ByteArray, length: Int) {
        val bb = ByteBuffer.wrap(buffer, 0, length)
        var pos = position
        while (bb.hasRemaining()) {
            val n = readChannel.read(bb, pos)
            if (n < 0) throw IOException("unexpected end of file")
            pos += n
        }
    }
    override fun write(position: Long, data: ByteArray) {
        val ch = writeChannel ?: throw IOException("opened read-only")
        val bb = ByteBuffer.wrap(data)
        var pos = position
        while (bb.hasRemaining()) pos += ch.write(bb, pos)
        ch.force(false)
    }
}

class UnsupportedContainerException(message: String) : IOException(message)

/**
 * Reads and patches the creation/modification timestamps of ISO-BMFF / QuickTime files
 * (MP4, MOV, 3GP, M4V) in place. Only header boxes are read; `mdat` is never touched and the
 * file size never changes.
 */
object Mp4Metadata {
    /** Seconds between 1904-01-01 (MP4 epoch) and 1970-01-01. */
    const val EPOCH_OFFSET = 2_082_844_800L

    /** One timestamp field inside a box. */
    data class TimeField(val box: String, val offset: Long, val width: Int, val value: Long)

    private val containers = setOf("moov", "trak", "mdia")
    private val timeBoxes = setOf("mvhd", "tkhd", "mdhd")
    private val topLevelStart = setOf("ftyp", "moov", "mdat", "free", "skip", "wide", "pnot", "uuid", "styp")

    fun toInstant(mp4Seconds: Long): Instant? =
        if (mp4Seconds <= 0) null else Instant.ofEpochSecond(mp4Seconds - EPOCH_OFFSET)

    fun toMp4Seconds(instant: Instant): Long = instant.epochSecond + EPOCH_OFFSET

    /** All creation + modification fields of mvhd, tkhd and mdhd boxes, in file order. */
    fun findTimeFields(io: RandomAccessIO): List<TimeField> {
        val fields = mutableListOf<TimeField>()
        var sawMoov = false
        var first = true
        walk(io, 0, io.size, depth = 0) { type, payloadStart, end ->
            if (first) {
                if (type !in topLevelStart) throw UnsupportedContainerException("not an MP4/MOV file (starts with '$type')")
                first = false
            }
            if (type == "moov") sawMoov = true
            if (type in timeBoxes) fields += readTimeFields(io, type, payloadStart, end)
        }
        if (!sawMoov) throw UnsupportedContainerException("no moov box")
        if (fields.none { it.box == "mvhd" }) throw UnsupportedContainerException("no mvhd box")
        return fields
    }

    /** The movie creation time (mvhd), or null when unset (0). */
    fun readCreationTime(io: RandomAccessIO): Instant? =
        findTimeFields(io).first { it.box == "mvhd" }.value.let(::toInstant)

    /**
     * Writes [instant] into every creation and modification field. Returns the fields with
     * their previous values (for undo).
     */
    fun writeTime(io: RandomAccessIO, instant: Instant): List<TimeField> {
        val fields = findTimeFields(io)
        val value = toMp4Seconds(instant)
        for (f in fields) {
            if (f.width == 4 && value > 0xFFFF_FFFFL) throw IOException("date does not fit a 32-bit MP4 field")
        }
        for (f in fields) io.write(f.offset, encode(value, f.width))
        return fields
    }

    /** Restores raw field values (undo). */
    fun restore(io: RandomAccessIO, fields: List<TimeField>) {
        for (f in fields) io.write(f.offset, encode(f.value, f.width))
    }

    private fun readTimeFields(io: RandomAccessIO, type: String, payloadStart: Long, end: Long): List<TimeField> {
        val header = ByteArray(4)
        io.readFully(payloadStart, header)
        val version = header[0].toInt() and 0xFF
        val width = when (version) {
            0 -> 4
            1 -> 8
            else -> throw UnsupportedContainerException("unknown $type version $version")
        }
        val creationOffset = payloadStart + 4
        val modificationOffset = creationOffset + width
        if (modificationOffset + width > end) throw UnsupportedContainerException("$type box too small")
        return listOf(
            TimeField(type, creationOffset, width, readUnsigned(io, creationOffset, width)),
            TimeField(type, modificationOffset, width, readUnsigned(io, modificationOffset, width)),
        )
    }

    private fun walk(
        io: RandomAccessIO,
        start: Long,
        end: Long,
        depth: Int,
        visit: (type: String, payloadStart: Long, end: Long) -> Unit,
    ) {
        if (depth > 8) throw UnsupportedContainerException("boxes nested too deeply")
        var pos = start
        val header = ByteArray(16)
        while (pos + 8 <= end) {
            io.readFully(pos, header, 8)
            var size = readUInt32(header, 0)
            val type = String(header, 4, 4, Charsets.ISO_8859_1)
            if (!type.all { it.code in 0x20..0x7E }) throw UnsupportedContainerException("invalid box type at $pos")
            var headerSize = 8L
            when (size) {
                1L -> {
                    if (pos + 16 > end) throw UnsupportedContainerException("truncated box header")
                    io.readFully(pos + 8, header, 8)
                    size = readUInt64(header, 0)
                    headerSize = 16
                }
                0L -> size = end - pos // box extends to the end of its parent / file
            }
            if (size < headerSize || pos + size > end) throw UnsupportedContainerException("invalid size for '$type' at $pos")
            val boxEnd = pos + size
            visit(type, pos + headerSize, boxEnd)
            if (type in containers) walk(io, pos + headerSize, boxEnd, depth + 1, visit)
            pos = boxEnd
        }
    }

    private fun readUnsigned(io: RandomAccessIO, offset: Long, width: Int): Long {
        val b = ByteArray(width)
        io.readFully(offset, b)
        return if (width == 4) readUInt32(b, 0) else readUInt64(b, 0)
    }

    private fun readUInt32(b: ByteArray, off: Int): Long =
        ((b[off].toLong() and 0xFF) shl 24) or ((b[off + 1].toLong() and 0xFF) shl 16) or
            ((b[off + 2].toLong() and 0xFF) shl 8) or (b[off + 3].toLong() and 0xFF)

    private fun readUInt64(b: ByteArray, off: Int): Long = (readUInt32(b, off) shl 32) or readUInt32(b, off + 4)

    fun encode(value: Long, width: Int): ByteArray = ByteArray(width) { i ->
        (value ushr (8 * (width - 1 - i))).toByte()
    }
}
