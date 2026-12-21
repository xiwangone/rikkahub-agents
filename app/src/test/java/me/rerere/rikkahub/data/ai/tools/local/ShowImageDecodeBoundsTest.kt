package me.rerere.rikkahub.data.ai.tools.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShowImageDecodeBoundsTest {

    private fun decodedDimension(source: Int, sampleSize: Int): Long =
        (source.toLong() + sampleSize - 1) / sampleSize

    @Test
    fun `huge synthetic source is sampled within the pixel cap`() {
        val width = 100_000
        val height = 50_000
        val sampleSize = requireNotNull(showImageDecodeSampleSize(width, height))
        val decodedPixels = decodedDimension(width, sampleSize) * decodedDimension(height, sampleSize)

        assertTrue("large images must be downsampled", sampleSize > 1)
        assertTrue(
            "sampled decode must stay under the configured pixel cap",
            decodedPixels <= MAX_SHOW_IMAGE_DECODE_PIXELS,
        )
        assertEquals(0, sampleSize and (sampleSize - 1))
        if (sampleSize > 1) {
            val previousSample = sampleSize / 2
            val previousPixels = decodedDimension(width, previousSample) * decodedDimension(height, previousSample)
            assertTrue("the next smaller sample would exceed the cap", previousPixels > MAX_SHOW_IMAGE_DECODE_PIXELS)
        }
    }

    @Test
    fun `maximum integer dimensions do not overflow the pixel calculation`() {
        val sampleSize = requireNotNull(showImageDecodeSampleSize(Int.MAX_VALUE, Int.MAX_VALUE))
        val decodedPixels = decodedDimension(Int.MAX_VALUE, sampleSize) * decodedDimension(Int.MAX_VALUE, sampleSize)

        assertTrue(decodedPixels <= MAX_SHOW_IMAGE_DECODE_PIXELS)
    }

    @Test
    fun `invalid dimensions and pixel limits are rejected`() {
        assertNull(showImageDecodeSampleSize(0, 100))
        assertNull(showImageDecodeSampleSize(100, -1))
        assertNull(showImageDecodeSampleSize(100, 100, maxPixels = 0))
    }

    @Test
    fun `crop bounds map conservatively into sampled bitmap coordinates`() {
        val transform = ShowImageTransform(x = 17, y = 9, w = 19, h = 11, scale = 1)
        val bounds = showImageDecodeCrop(transform, sampleSize = 8, decodedWidth = 100, decodedHeight = 100)

        assertEquals(ShowImageDecodeCrop(left = 2, top = 1, right = 5, bottom = 3), bounds)
    }

    @Test
    fun `crop mapping rejects invalid sampled bitmap dimensions`() {
        val transform = ShowImageTransform(x = 0, y = 0, w = 10, h = 10, scale = 1)
        assertNull(showImageDecodeCrop(transform, sampleSize = 0, decodedWidth = 10, decodedHeight = 10))
        assertNull(showImageDecodeCrop(transform, sampleSize = 1, decodedWidth = 0, decodedHeight = 10))
    }
}
