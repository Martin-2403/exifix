package com.example.exifix.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class UndoLogTest {
    @get:Rule val tmp = TemporaryFolder()

    private val image = UndoEntry(
        uri = "content://x/1",
        name = "IMG_20230415_183245.jpg",
        kind = MediaKind.IMAGE,
        writtenValue = "2023:04:15 18:32:45",
        previousTags = mapOf("DateTimeOriginal" to null, "DateTime" to "2020:01:01 00:00:00"),
    )
    private val video = UndoEntry(
        uri = "content://x/2",
        name = "VID_20230415_183245.mp4",
        kind = MediaKind.VIDEO,
        writtenValue = "3764248365",
        previousFields = listOf(Mp4Metadata.TimeField("mvhd", 40, 4, 3660000000), Mp4Metadata.TimeField("mvhd", 44, 8, 0)),
    )

    @Test fun roundTripKeepsAbsentTagsAndRawFields() {
        val log = UndoLog(tmp.newFolder("undo"))
        val batch = log.startBatch(1000)
        batch.append(image)
        batch.append(video)
        batch.finish()

        val read = log.read(log.latest()!!)
        assertEquals(listOf(image, video), read)
        assertTrue(read[0].previousTags.containsKey("DateTimeOriginal"))
        assertNull(read[0].previousTags["DateTimeOriginal"])
    }

    @Test fun emptyBatchesAreRemoved() {
        val log = UndoLog(tmp.newFolder("undo"))
        log.startBatch(1000).finish()
        assertNull(log.latest())
    }

    @Test fun keepsOnlyTheLastBatchesAndLatestIsNewest() {
        val log = UndoLog(tmp.newFolder("undo"), keep = 5)
        for (t in 1L..7L) log.startBatch(t * 1000).apply { append(image.copy(name = "f$t")) }.finish()
        assertEquals(5, log.batches().size)
        assertEquals("f7", log.read(log.latest()!!).single().name)
        log.discard(log.latest()!!)
        assertEquals("f6", log.read(log.latest()!!).single().name)
    }

    @Test fun refusesRestoreWhenFileChangedSince() {
        assertTrue(UndoLog.canRestore("2023:04:15 18:32:45", image))
        assertFalse(UndoLog.canRestore("2024:01:01 00:00:00", image))
        assertFalse(UndoLog.canRestore(null, image))
    }

    @Test fun skipsALineCutOffByACrash() {
        val log = UndoLog(tmp.newFolder("undo"))
        val batch = log.startBatch(1000)
        batch.append(image)
        batch.file.appendText(video.toJson().toString().take(30)) // crash while appending
        assertEquals(listOf(image), log.read(batch.file))
    }

    @Test fun videoRestoreAcceptsAHalfWrittenPatch() {
        val written = video.writtenValue.toLong()
        val prev = video.previousFields
        assertTrue(UndoLog.canRestoreVideo(prev.map { it.copy(value = written) }, video))
        assertTrue(UndoLog.canRestoreVideo(listOf(prev[0].copy(value = written), prev[1]), video)) // interrupted
        assertFalse(UndoLog.canRestoreVideo(listOf(prev[0].copy(value = 123), prev[1]), video)) // changed by something else
        assertFalse(UndoLog.canRestoreVideo(prev.take(1), video)) // different structure
    }
}
