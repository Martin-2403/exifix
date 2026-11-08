package com.example.exifix.core

/**
 * Detects JPEGs with an embedded/appended video (Google Motion Photos / Micro Videos,
 * Samsung Motion Photos). Rewriting such a JPEG risks breaking the video, so they are
 * skipped by default.
 */
object MotionPhotoDetector {
    const val HEAD_BYTES = 128 * 1024
    const val TAIL_BYTES = 64 * 1024

    private val headMarkers = listOf(
        "GCamera:MotionPhoto=\"1\"",
        "GCamera:MicroVideo=\"1\"",
        "<GCamera:MotionPhoto>1<",
        "<GCamera:MicroVideo>1<",
        "Camera:MotionPhoto=\"1\"",
    )
    private val samsungTailMarker = "MotionPhoto_Data"

    /** @param head the first [HEAD_BYTES] of the file, @param tail the last [TAIL_BYTES]. */
    fun isMotionPhoto(head: ByteArray, tail: ByteArray): Boolean {
        val h = String(head, Charsets.ISO_8859_1)
        if (headMarkers.any { h.contains(it) }) return true
        if (h.contains("Container:Directory") && Regex("""Item:Mime="video/""").containsMatchIn(h)) return true
        val t = String(tail, Charsets.ISO_8859_1)
        return t.contains(samsungTailMarker)
    }
}
