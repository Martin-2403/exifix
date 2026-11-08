package com.example.exifix.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MotionPhotoDetectorTest {
    private fun b(s: String) = s.toByteArray(Charsets.ISO_8859_1)
    private val jpegStart = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE1.toByte())

    @Test fun googleMotionPhotoAttribute() {
        val xmp = b("""<rdf:Description GCamera:MotionPhoto="1" GCamera:MotionPhotoVersion="1"/>""")
        assertTrue(MotionPhotoDetector.isMotionPhoto(jpegStart + xmp, ByteArray(0)))
    }

    @Test fun legacyMicroVideo() {
        val xmp = b("""<rdf:Description GCamera:MicroVideo="1" GCamera:MicroVideoOffset="123456"/>""")
        assertTrue(MotionPhotoDetector.isMotionPhoto(jpegStart + xmp, ByteArray(0)))
    }

    @Test fun containerDirectoryWithVideoItem() {
        val xmp = b(
            """<Container:Directory><rdf:Seq><rdf:li><Container:Item Item:Mime="image/jpeg" Item:Semantic="Primary"/>""" +
                """</rdf:li><rdf:li><Container:Item Item:Mime="video/mp4" Item:Semantic="MotionPhoto" Item:Length="1000"/>""",
        )
        assertTrue(MotionPhotoDetector.isMotionPhoto(jpegStart + xmp, ByteArray(0)))
    }

    @Test fun samsungTrailer() {
        assertTrue(MotionPhotoDetector.isMotionPhoto(jpegStart, b("....MotionPhoto_Data....")))
    }

    @Test fun plainJpegsAndOtherContainers() {
        assertFalse(MotionPhotoDetector.isMotionPhoto(jpegStart + ByteArray(1000), ByteArray(100)))
        assertFalse(MotionPhotoDetector.isMotionPhoto(jpegStart + b("""GCamera:MotionPhoto="0""""), ByteArray(0)))
        // container with only a gain map / depth image is not a motion photo
        val gainMap = b("""<Container:Directory><Container:Item Item:Mime="image/jpeg" Item:Semantic="GainMap"/>""")
        assertFalse(MotionPhotoDetector.isMotionPhoto(jpegStart + gainMap, ByteArray(0)))
    }
}
