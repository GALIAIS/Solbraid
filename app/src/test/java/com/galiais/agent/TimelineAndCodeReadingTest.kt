package com.galiais.agent

import com.galiais.agent.ui.buildTruncationNotice
import com.galiais.agent.ui.compactApprovalPath
import com.galiais.agent.ui.shouldAutoFollowTail
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TimelineAndCodeReadingTest {
    @Test fun shortApprovalPathsKeepTheirContext() {
        assertEquals("Solbraid", compactApprovalPath("Solbraid"))
        assertEquals("/tmp", compactApprovalPath("/tmp"))
        assertEquals("/workspace/Solbraid", compactApprovalPath("/workspace/Solbraid"))
        assertEquals("workspace/Solbraid", compactApprovalPath("workspace/Solbraid/"))
    }

    @Test fun approvalPathsTrimWhitespaceAndRepeatedTrailingSlashes() {
        assertEquals("Solbraid", compactApprovalPath("  Solbraid///  "))
        assertEquals("/tmp", compactApprovalPath("\t/tmp///\n"))
        assertEquals("/workspace/Solbraid", compactApprovalPath(" /workspace/Solbraid/// "))
        assertEquals("…/workspace/Solbraid", compactApprovalPath(" /home/agent/workspace/Solbraid/// "))
        assertEquals("/", compactApprovalPath(" /// "))
    }

    @Test fun deepApprovalPathsShowTheLastTwoSegments() {
        assertEquals("…/workspace/Solbraid", compactApprovalPath("/home/agent/workspace/Solbraid"))
        assertEquals("…/workspace/Solbraid", compactApprovalPath("home/agent/workspace/Solbraid/"))
        assertEquals("…/My Workspace/Solbraid", compactApprovalPath("/home/agent/My Workspace/Solbraid"))
    }

    @Test fun rootApprovalPathsRemainRecognizable() {
        assertEquals("/", compactApprovalPath("/"))
        assertEquals("/", compactApprovalPath("///"))
    }

    @Test fun blankApprovalPathsStayEmpty() {
        assertEquals("", compactApprovalPath(""))
        assertEquals("", compactApprovalPath(" \t\n "))
    }

    @Test fun tailFollowingIncludesTheBottomAndThresholdBoundary() {
        assertTrue(shouldAutoFollowTail(maxScroll = 1_000, currentScroll = 1_000))
        assertTrue(shouldAutoFollowTail(maxScroll = 1_000, currentScroll = 980))
        assertTrue(shouldAutoFollowTail(maxScroll = 1_000, currentScroll = 952))
        assertFalse(shouldAutoFollowTail(maxScroll = 1_000, currentScroll = 951))
        assertFalse(shouldAutoFollowTail(maxScroll = 1_000, currentScroll = 0))
    }

    @Test fun tailFollowingHandlesZeroScrollRangeAndCustomThresholds() {
        assertTrue(shouldAutoFollowTail(maxScroll = 0, currentScroll = 0))
        assertTrue(shouldAutoFollowTail(maxScroll = 100, currentScroll = 100, thresholdPx = 0))
        assertFalse(shouldAutoFollowTail(maxScroll = 100, currentScroll = 99, thresholdPx = 0))
        assertTrue(shouldAutoFollowTail(maxScroll = 100, currentScroll = 90, thresholdPx = 10))
        assertFalse(shouldAutoFollowTail(maxScroll = 100, currentScroll = 89, thresholdPx = 10))
    }

    @Test fun previewsAtOrBelowTheirLimitNeedNoNotice() {
        assertNull(buildTruncationNotice("", 0))
        assertNull(buildTruncationNotice("short\ntext", 12_000))
        assertNull(buildTruncationNotice("x".repeat(12_000), 12_000))
        assertNull(buildTruncationNotice("x".repeat(23_999), 24_000))
        assertNull(buildTruncationNotice("x".repeat(24_000), 24_000))
    }

    @Test fun truncatedPreviewsReportFullCharacterAndLineCounts() {
        assertEquals("已截断 · 仅预览前 5 / 11 字符（共 3 行）", buildTruncationNotice("alpha\nbeta\n", 5))
        assertEquals("已截断 · 仅预览前 3 / 4 字符（共 1 行）", buildTruncationNotice("abcd", 3))
        assertEquals("已截断 · 仅预览前 0 / 1 字符（共 2 行）", buildTruncationNotice("\n", 0))
    }

    @Test fun toolOutputNoticeCountsLinesBeyondTheInlinePreview() {
        val fullText = "x".repeat(24_000) + "\nerror\n"
        assertEquals("已截断 · 仅预览前 24000 / 24007 字符（共 3 行）", buildTruncationNotice(fullText, 24_000))
    }
}
