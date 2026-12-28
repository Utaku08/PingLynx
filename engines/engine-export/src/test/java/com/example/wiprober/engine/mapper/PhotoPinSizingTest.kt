package com.example.wiprober.engine.mapper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure-JVM sizing & budget tests for [PhotoPinManager] WebP compression constants and [PhotoScaleMath]. */
class PhotoPinSizingTest {

    @Test
    fun photoPinManager_enforcesWebpDimensionAndByteCaps() {
        assertEquals(1280, PhotoPinManager.MAX_DIMENSION_PX)
        assertEquals(150_000, PhotoPinManager.MAX_PHOTO_BYTES)
        assertEquals(78, PhotoPinManager.DEFAULT_WEBP_QUALITY)
        assertTrue(PhotoPinManager.MAX_SOURCE_BYTES >= PhotoPinManager.MAX_PHOTO_BYTES)
    }

    @Test
    fun computeTargetSize_scalesLandscapeAndPortraitWithin1280PreservingAspect() {
        assertEquals(1280 to 960, PhotoScaleMath.computeTargetSize(4000, 3000))
        assertEquals(720 to 1280, PhotoScaleMath.computeTargetSize(1080, 1920))
        assertEquals(800 to 600, PhotoScaleMath.computeTargetSize(800, 600))
        assertEquals(1 to 1, PhotoScaleMath.computeTargetSize(0, -10))
    }

    @Test
    fun computeSampleSize_usesPowersOfTwoForLargePhotos() {
        assertEquals(1, PhotoScaleMath.computeSampleSize(1280, 960))
        assertEquals(2, PhotoScaleMath.computeSampleSize(4000, 3000))
        assertEquals(4, PhotoScaleMath.computeSampleSize(8000, 6000))
        assertEquals(1, PhotoScaleMath.computeSampleSize(0, 0))
    }

    @Test
    fun sanitizeSegment_stripsTraversalAndUnsafeCharacters() {
        assertEquals("floor_1.png", PhotoScaleMath.sanitizeSegment("floor 1.png"))
        assertEquals(".._.._etc", PhotoScaleMath.sanitizeSegment("../../etc"))
        assertEquals("default", PhotoScaleMath.sanitizeSegment("   "))
        assertEquals(64, PhotoScaleMath.sanitizeSegment("a".repeat(120)).length)
    }
}
