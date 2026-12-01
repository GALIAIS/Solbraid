package com.galiais.agent

import com.galiais.agent.ui.computeChatReadingHorizontalPaddingDp
import org.junit.Assert.assertEquals
import org.junit.Test

class ChatReadingLayoutTest {
    @Test
    fun phonesKeepExactlyFourteenDpOfHorizontalPadding() {
        for (width in listOf(320f, 360f, 412f, 600f, 808f)) {
            assertEquals("viewport=$width", 14f, computeChatReadingHorizontalPaddingDp(width), 0f)
        }
    }

    @Test
    fun paddingOnlyGrowsBeyondThePhoneBoundary() {
        assertEquals(14f, computeChatReadingHorizontalPaddingDp(807f), 0f)
        assertEquals(14f, computeChatReadingHorizontalPaddingDp(808f), 0f)
        assertEquals(14.5f, computeChatReadingHorizontalPaddingDp(809f), 0f)
    }

    @Test
    fun wideScreensCenterAnExactlySevenHundredEightyDpReadingColumn() {
        for ((width, expectedPadding) in listOf(900f to 60f, 960f to 90f, 1024f to 122f, 1280f to 250f)) {
            val padding = computeChatReadingHorizontalPaddingDp(width)
            assertEquals("viewport=$width", expectedPadding, padding, 0f)
            assertEquals("viewport=$width", 780f, width - 2f * padding, 0f)
        }
    }

    @Test
    fun customBasePaddingControlsTheMinimumAndCenteringBoundary() {
        for (width in listOf(320f, 808f, 828f)) {
            assertEquals(24f, computeChatReadingHorizontalPaddingDp(width, basePaddingDp = 24f), 0f)
        }
        val padding = computeChatReadingHorizontalPaddingDp(830f, basePaddingDp = 24f)
        assertEquals(25f, padding, 0f)
        assertEquals(780f, 830f - 2f * padding, 0f)
    }

    @Test
    fun customContentWidthControlsTheReadingColumn() {
        for (width in listOf(320f, 628f)) {
            assertEquals(14f, computeChatReadingHorizontalPaddingDp(width, maxContentWidthDp = 600f), 0f)
        }
        for ((width, expectedPadding) in listOf(640f to 20f, 960f to 180f)) {
            val padding = computeChatReadingHorizontalPaddingDp(width, maxContentWidthDp = 600f)
            assertEquals(expectedPadding, padding, 0f)
            assertEquals(600f, width - 2f * padding, 0f)
        }
    }

    @Test
    fun customBasePaddingAndContentWidthWorkTogether() {
        for (width in listOf(320f, 688f)) {
            assertEquals(24f, computeChatReadingHorizontalPaddingDp(width, basePaddingDp = 24f, maxContentWidthDp = 640f), 0f)
        }
        for ((width, expectedPadding) in listOf(720f to 40f, 1024f to 192f)) {
            val padding = computeChatReadingHorizontalPaddingDp(width, basePaddingDp = 24f, maxContentWidthDp = 640f)
            assertEquals(expectedPadding, padding, 0f)
            assertEquals(640f, width - 2f * padding, 0f)
        }
    }

    @Test
    fun invalidViewportsReturnTheBasePaddingExactly() {
        for (width in listOf(0f, -0f, -1f, -320f, Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)) {
            assertEquals("viewport=$width", 14f, computeChatReadingHorizontalPaddingDp(width), 0f)
            assertEquals("viewport=$width", 24f, computeChatReadingHorizontalPaddingDp(width, basePaddingDp = 24f, maxContentWidthDp = 640f), 0f)
        }
    }
}
