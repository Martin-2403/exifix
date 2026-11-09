package com.example.exifix.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WriteJournalTest {
    @get:Rule val tmp = TemporaryFolder()

    private val rec = JournalRecord("content://x/1", "IMG_1.jpg", 100, "aa", 120, "bb", 42)

    @Test fun recordSurvivesUntilCleared() {
        val j = WriteJournal(tmp.newFolder("inflight"))
        j.reset()
        j.backup.writeBytes(ByteArray(100))
        j.edited.writeBytes(ByteArray(120))
        j.begin(rec)
        assertEquals(rec, WriteJournal(j.dir).current()) // a fresh instance (= next app start) sees it
        try {
            j.reset()
            fail("reset must refuse while a write is pending")
        } catch (_: IllegalStateException) {
        }
        assertTrue(j.backup.exists())
        j.clear()
        assertNull(j.current())
        assertFalse(j.backup.exists() || j.edited.exists())
    }

    @Test fun decidesWhatToDoAfterACrash() {
        assertEquals(WriteJournal.Action.COMPLETED, WriteJournal.decide(rec, "bb", interrupted = false))
        assertEquals(WriteJournal.Action.UNTOUCHED, WriteJournal.decide(rec, "aa", interrupted = false))
        assertEquals(WriteJournal.Action.RESTORE, WriteJournal.decide(rec, "cc", interrupted = true))
        assertEquals(WriteJournal.Action.ASK_USER, WriteJournal.decide(rec, "cc", interrupted = false)) // changed by someone else
        assertEquals(WriteJournal.Action.ASK_USER, WriteJournal.decide(rec, null, interrupted = false)) // can't open
    }
}
