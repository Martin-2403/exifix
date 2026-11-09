package com.example.exifix.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IoCompareTest {
    private fun io(b: ByteArray) = ByteArrayIO(b)
    private val original = ByteArray(200_000) { 1 }
    private val edited = ByteArray(200_300) { 2 }

    @Test fun comparesRanges() {
        val a = ByteArray(150_000) { (it % 251).toByte() }
        val b = ByteArray(10) + a
        assertTrue(IoCompare.rangesEqual(io(a), 0, io(b), 10, a.size.toLong()))
        b[100_000] = 7
        assertFalse(IoCompare.rangesEqual(io(a), 0, io(b), 10, a.size.toLong()))
        assertFalse(IoCompare.rangesEqual(io(a), 0, io(b), 10, a.size + 1L)) // past the end
    }

    @Test fun sha256() {
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", IoCompare.sha256(io("abc".toByteArray())))
    }

    @Test fun recognisesAnInterruptedOverwrite() {
        val half = edited.copyOf(100_000) + original.copyOfRange(100_000, original.size)
        assertTrue(IoCompare.looksLikeInterruptedOverwrite(io(half), io(original), io(edited)))
        assertTrue(IoCompare.looksLikeInterruptedOverwrite(io(original), io(original), io(edited)))
        assertTrue(IoCompare.looksLikeInterruptedOverwrite(io(edited), io(original), io(edited)))
        // file was being extended: zeros after the old end
        val extending = edited.copyOf(200_000) + ByteArray(100)
        assertTrue(IoCompare.looksLikeInterruptedOverwrite(io(extending), io(original), io(edited)))
        // a mix of pages, not just a prefix (power loss with page cache)
        val pages = original.copyOf().also { for (i in 4096 until 8192) it[i] = 2 }
        assertTrue(IoCompare.looksLikeInterruptedOverwrite(io(pages), io(original), io(edited)))
    }

    @Test fun rejectsFilesChangedBySomethingElse() {
        val foreign = original.copyOf().also { it[150_000] = 3 }
        assertFalse(IoCompare.looksLikeInterruptedOverwrite(io(foreign), io(original), io(edited)))
        assertFalse(IoCompare.looksLikeInterruptedOverwrite(io(edited + byteArrayOf(2)), io(original), io(edited))) // too long
        assertFalse(IoCompare.looksLikeInterruptedOverwrite(io(original.copyOf(1000)), io(original), io(edited))) // too short
        assertFalse(IoCompare.looksLikeInterruptedOverwrite(io(ByteArray(200_000)), io(original), io(edited))) // zeros inside
    }
}
