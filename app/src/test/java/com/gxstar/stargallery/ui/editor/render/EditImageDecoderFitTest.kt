package com.gxstar.stargallery.ui.editor.render

import org.junit.Assert.assertEquals
import org.junit.Test

class EditImageDecoderFitTest {

    @Test
    fun fitSize_limitsLongSideToMaxDim() {
        assertEquals(2048 to 1536, EditImageDecoder.fitSize(4000, 3000, 2048, Long.MAX_VALUE))
        assertEquals(1536 to 2048, EditImageDecoder.fitSize(3000, 4000, 2048, Long.MAX_VALUE))
    }

    @Test
    fun fitSize_keepsSmallImagesUntouched() {
        assertEquals(1000 to 500, EditImageDecoder.fitSize(1000, 500, 4096, Long.MAX_VALUE))
        assertEquals(640 to 480, EditImageDecoder.fitSize(640, 480, 640, Long.MAX_VALUE))
    }

    @Test
    fun fitSize_respectsPixelLimit() {
        // 10000×10000 = 100MP，限制 25MP → 边长缩至一半
        assertEquals(5000 to 5000, EditImageDecoder.fitSize(10000, 10000, 100_000, 25_000_000L))
    }

    @Test
    fun fitSize_neverReturnsZero() {
        assertEquals(1 to 1, EditImageDecoder.fitSize(0, 100, 2048, Long.MAX_VALUE))
        assertEquals(1 to 1, EditImageDecoder.fitSize(-5, -5, 2048, Long.MAX_VALUE))
        val (w, h) = EditImageDecoder.fitSize(10000, 1, 100, Long.MAX_VALUE)
        assertEquals(100, w)
        assertEquals(1, h)
    }
}
