package com.galiais.agent

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import com.galiais.agent.ui.clampImagePanOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageImageGalleryMathTest {
    private val portraitContainer = IntSize(300, 600)

    @Test fun scaleAtOrBelowOneAlwaysCentersTheImage() {
        for (scale in listOf(-5f, 0f, 0.5f, 0.999f, 1f)) {
            assertEquals(Offset.Zero, clampImagePanOffset(Offset(100_000f, -100_000f), portraitContainer, 1200, 800, scale))
        }
    }

    @Test fun nonPositiveContainerDimensionsReturnZero() {
        for (container in listOf(IntSize.Zero, IntSize(0, 600), IntSize(-1, 600), IntSize(300, 0), IntSize(300, -1))) {
            assertEquals(Offset.Zero, clampImagePanOffset(Offset(50f, -50f), container, 1200, 800, 2f))
        }
    }

    @Test fun nonPositiveBitmapDimensionsReturnZero() {
        for ((width, height) in listOf(0 to 0, 0 to 800, -1 to 800, 1200 to 0, 1200 to -1)) {
            assertEquals(Offset.Zero, clampImagePanOffset(Offset(50f, -50f), portraitContainer, width, height, 2f))
        }
    }

    @Test fun landscapeAtTwoTimesZoomClampsHorizontalEdgesAndCentersVertically() {
        // Fit is 300 x 200; at 2x the image is 600 x 400 inside a 300 x 600 viewport.
        assertOffset(150f, 0f, clampImagePanOffset(Offset(1000f, 1000f), portraitContainer, 1200, 800, 2f))
        assertOffset(-150f, 0f, clampImagePanOffset(Offset(-1000f, -1000f), portraitContainer, 1200, 800, 2f))
    }

    @Test fun landscapeAtExactContainerHeightStillCannotPanVertically() {
        assertOffset(300f, 0f, clampImagePanOffset(Offset(1000f, 1000f), portraitContainer, 1200, 800, 3f))
        assertOffset(-300f, 0f, clampImagePanOffset(Offset(-1000f, -1000f), portraitContainer, 1200, 800, 3f))
    }

    @Test fun landscapeAtFourTimesZoomCanReachBothHorizontalAndVerticalEdges() {
        // At 4x the fitted image is 1200 x 800, so pan is bounded by +/-450 and +/-100.
        assertOffset(450f, 100f, clampImagePanOffset(Offset(1000f, 1000f), portraitContainer, 1200, 800, 4f))
        assertOffset(-450f, -100f, clampImagePanOffset(Offset(-1000f, -1000f), portraitContainer, 1200, 800, 4f))
    }

    @Test fun portraitAtTwoTimesZoomClampsBothAxesSymmetrically() {
        // Height limits Fit to 200 x 600; at 2x the image is 400 x 1200.
        assertOffset(50f, 300f, clampImagePanOffset(Offset(1000f, 1000f), portraitContainer, 200, 600, 2f))
        assertOffset(-50f, -300f, clampImagePanOffset(Offset(-1000f, -1000f), portraitContainer, 200, 600, 2f))
        assertOffset(50f, -300f, clampImagePanOffset(Offset(1000f, -1000f), portraitContainer, 200, 600, 2f))
        assertOffset(-50f, 300f, clampImagePanOffset(Offset(-1000f, 1000f), portraitContainer, 200, 600, 2f))
    }

    @Test fun tallImagePanClampsToViewportWithGalleryBarsExcluded() {
        // A 1080 x 2400 screen leaves a 1080 x 2000 viewport after the bars.
        val viewport = IntSize(1080, 2000)
        // The tall image fits to 900 x 2000; at 2x it is 1800 x 4000.
        assertOffset(360f, 1000f, clampImagePanOffset(Offset(10_000f, 10_000f), viewport, 1080, 2400, 2f))
        assertOffset(-360f, -1000f, clampImagePanOffset(Offset(-10_000f, -10_000f), viewport, 1080, 2400, 2f))
        assertOffset(360f, -1000f, clampImagePanOffset(Offset(10_000f, -10_000f), viewport, 1080, 2400, 2f))
        assertOffset(-360f, 1000f, clampImagePanOffset(Offset(-10_000f, 10_000f), viewport, 1080, 2400, 2f))
        assertEquals(Offset.Zero, clampImagePanOffset(Offset(10_000f, -10_000f), viewport, 1080, 2400, 1f))
    }

    @Test fun aspectMatchedImagePanClampsToViewportWithGalleryBarsExcluded() {
        // The image matches the unobstructed viewport, excluding 400 px of bars.
        val viewport = IntSize(1080, 2000)
        // At 2x it is 2160 x 4000, allowing +/-540 horizontally and +/-1000 vertically.
        assertOffset(540f, 1000f, clampImagePanOffset(Offset(10_000f, 10_000f), viewport, 1080, 2000, 2f))
        assertOffset(-540f, -1000f, clampImagePanOffset(Offset(-10_000f, -10_000f), viewport, 1080, 2000, 2f))
        assertOffset(540f, -1000f, clampImagePanOffset(Offset(10_000f, -10_000f), viewport, 1080, 2000, 2f))
        assertOffset(-540f, 1000f, clampImagePanOffset(Offset(-10_000f, 10_000f), viewport, 1080, 2000, 2f))
        assertEquals(Offset.Zero, clampImagePanOffset(Offset(10_000f, -10_000f), viewport, 1080, 2000, 1f))
    }

    @Test fun offsetsWithinTheZoomedBoundsRemainUnchanged() {
        val offset = Offset(123.5f, -45.25f)
        assertEquals(offset, clampImagePanOffset(offset, portraitContainer, 1200, 800, 4f))
        assertEquals(Offset.Zero, clampImagePanOffset(Offset.Zero, portraitContainer, 1200, 800, 4f))
    }

    @Test fun fractionalZoomKeepsFractionalPanBounds() {
        assertOffset(187.5f, 0f, clampImagePanOffset(Offset(1000f, -1000f), portraitContainer, 1200, 800, 2.25f))
    }

    @Test fun zoomingOutReclampsAnExistingOffsetAndCentersAtOne() {
        val zoomed = clampImagePanOffset(Offset(1000f, -1000f), portraitContainer, 1200, 800, 4f)
        val reduced = clampImagePanOffset(zoomed, portraitContainer, 1200, 800, 2f)
        assertOffset(150f, 0f, reduced)
        assertEquals(Offset.Zero, clampImagePanOffset(reduced, portraitContainer, 1200, 800, 1f))
    }

    @Test fun extremeOffsetsClampToFiniteEdges() {
        val result = clampImagePanOffset(Offset(100_000f, -100_000f), portraitContainer, 1200, 800, 4f)
        assertOffset(450f, -100f, result)
        assertTrue(result.x.isFinite())
        assertTrue(result.y.isFinite())
    }

    private fun assertOffset(expectedX: Float, expectedY: Float, actual: Offset) {
        assertEquals("horizontal pan", expectedX, actual.x, 0.0001f)
        assertEquals("vertical pan", expectedY, actual.y, 0.0001f)
    }
}
