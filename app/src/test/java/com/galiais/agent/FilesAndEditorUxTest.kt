package com.galiais.agent

import com.galiais.agent.ui.files.EditorSearchResult
import com.galiais.agent.ui.files.findEditorMatches
import com.galiais.agent.ui.files.replaceEditorMatches
import com.galiais.agent.ui.files.visibleMatchRanges
import com.galiais.agent.ui.validateFileSearchRegex
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class FilesAndEditorUxTest {
    @Test fun blankFileQueriesDoNotProduceRegexErrors() {
        for (query in listOf("", " \t\n")) {
            assertNull(validateFileSearchRegex(query, useRegex = true))
            assertNull(validateFileSearchRegex(query, useRegex = false))
        }
    }

    @Test fun fileNameSearchTreatsRegexSyntaxLiterallyWhenDisabled() {
        assertNull(validateFileSearchRegex("[bad", useRegex = false))
    }

    @Test fun validFileSearchRegexPassesValidation() {
        assertNull(validateFileSearchRegex("^src/.*\\.kt$", useRegex = true))
    }

    @Test fun invalidFileSearchRegexHasAnActionableError() {
        val error = validateFileSearchRegex("[bad", useRegex = true)
        assertNotNull(error)
        assertTrue(error!!.startsWith("正则表达式无效："))
        assertTrue(error.removePrefix("正则表达式无效：").isNotBlank())
    }

    @Test fun emptyEditorQueriesHaveNoMatchesInEitherMode() {
        for (regex in listOf(false, true)) {
            assertEquals(EditorSearchResult(emptyList()), findEditorMatches("a b\nc", "", true, regex))
        }
    }

    @Test fun editorSearchFindsLiteralSpacesAndIndentation() {
        for (regex in listOf(false, true)) {
            val space = findEditorMatches("a b", " ", true, regex)
            assertEquals(listOf(1..1), space.matches)
            assertNull(space.regexError)
            val indent = findEditorMatches("  first\n    second", "  ", true, regex)
            assertEquals(listOf(0..1, 8..9, 10..11), indent.matches)
            assertNull(indent.regexError)
        }
    }

    @Test fun plainSearchHonorsCaseSensitivity() {
        val text = "Cat cat CAT cat"
        assertEquals(listOf(4..6, 12..14), findEditorMatches(text, "cat", caseSensitive = true, useRegex = false).matches)
        assertEquals(listOf(0..2, 4..6, 8..10, 12..14), findEditorMatches(text, "cat", caseSensitive = false, useRegex = false).matches)
    }

    @Test fun plainSearchKeepsRegexCharactersLiteral() {
        val result = findEditorMatches("[bad [bad", "[bad", caseSensitive = true, useRegex = false)
        assertEquals(listOf(0..3, 5..8), result.matches)
        assertNull(result.regexError)
    }

    @Test fun adjacentMatchesAreAllReturned() {
        val result = findEditorMatches("aaaa", "aa", caseSensitive = true, useRegex = false)
        assertEquals(listOf(0..1, 2..3), result.matches)
        assertFalse(result.truncated)
    }

    @Test fun overlappingCandidatesProduceDisjointReplacementRanges() {
        assertEquals(listOf(1..3), findEditorMatches("banana", "ana", caseSensitive = true, useRegex = false).matches)
        assertEquals(listOf(0..1, 2..3), findEditorMatches("aaaaa", "aa", caseSensitive = true, useRegex = false).matches)
    }

    @Test fun regexSearchReturnsRangesAndHonorsCaseSensitivity() {
        val text = "a1 B22 a333"
        val sensitive = findEditorMatches(text, "[a-z]\\d+", caseSensitive = true, useRegex = true)
        assertEquals(listOf(0..1, 7..10), sensitive.matches)
        assertNull(sensitive.regexError)
        assertFalse(sensitive.truncated)
        assertEquals(listOf(0..1, 3..5, 7..10), findEditorMatches(text, "[a-z]\\d+", caseSensitive = false, useRegex = true).matches)
    }

    @Test fun invalidEditorRegexReportsAnErrorWithoutMatches() {
        val result = findEditorMatches("abc", "[bad", caseSensitive = false, useRegex = true)
        assertTrue(result.matches.isEmpty())
        assertFalse(result.truncated)
        assertNotNull(result.regexError)
        assertTrue(result.regexError!!.startsWith("正则表达式无效："))
    }

    @Test(timeout = 2_000) fun zeroWidthRegexesTerminateOnLargeDocuments() {
        val text = "b".repeat(300_000)
        for (query in listOf("", "^", "$", "a*", "(?=a)")) {
            val result = findEditorMatches(text, query, caseSensitive = true, useRegex = true)
            assertNull("Zero-width search must succeed for $query", result.regexError)
            assertTrue("Unexpected editable match for $query", result.matches.isEmpty())
            assertFalse("Empty matches must not count towards the cap for $query", result.truncated)
        }
    }

    @Test(timeout = 2_000) fun lookaheadAtEveryCharacterNeverProducesEditableMatches() {
        val result = findEditorMatches("a".repeat(300_000), "(?=a)", caseSensitive = true, useRegex = true)
        assertNull(result.regexError)
        assertTrue(result.matches.isEmpty())
        assertFalse(result.truncated)
    }

    @Test fun zeroWidthMatchesAreSkippedWithoutLosingLaterNonemptyMatches() {
        val result = findEditorMatches("baaacaa", "a*", caseSensitive = true, useRegex = true)
        assertEquals(listOf(1..3, 5..6), result.matches)
        assertFalse(result.truncated)
        assertNull(result.regexError)
    }

    @Test(timeout = 2_000) fun longEmptyPrefixPreservesTheFirstEditableHitAndCap() {
        val text = "b".repeat(300_000) + "aaaba"
        val result = findEditorMatches(text, "a*", caseSensitive = true, useRegex = true, maxMatches = 1)
        assertNull(result.regexError)
        assertEquals(listOf(300_000..300_002), result.matches)
        assertTrue(result.truncated)
    }

    @Test fun findAndReplaceAllAgreeOnNonemptyRegexMatches() {
        val text = "baaacaa"
        val result = findEditorMatches(text, "a*", caseSensitive = true, useRegex = true)
        assertNull(result.regexError)
        assertEquals(listOf(1..3, 5..6), result.matches)
        assertEquals(2, result.matches.size)
        val replaced = replaceEditorMatches(text, "a*", "X", useRegex = true, caseSensitive = true)
        assertEquals("bXcX", replaced)
        assertEquals(2, replaced.count { it == 'X' })
    }

    @Test fun replaceAllSkipsZeroWidthMatchesWhileExpandingCaptureGroups() {
        assertEquals("b<aaa>c<aa>", replaceEditorMatches("baaacaa", "(a*)", "<\$1>", true, true))
        assertEquals("b<aaa>c<aa>", replaceEditorMatches("baaacaa", "(?<run>a*)", "<\${run}>", true, true))
        assertEquals("two:one", replaceEditorMatches("one:two", "(.*):(.*)", "\$2:\$1", true, true))
    }

    @Test fun replaceAllWithOnlyZeroWidthMatchesLeavesTextUnchanged() {
        for (query in listOf("^", "$", "(?=a)", "b*")) {
            assertEquals("aaa", replaceEditorMatches("aaa", query, "X", true, true))
        }
    }

    @Test fun visibleWindowSelectsOnlyIntersectingMatchesFromFiveThousandHits() {
        val matches = List(5_000) { index -> (index * 10)..(index * 10 + 4) }
        val visible = visibleMatchRanges(matches, visibleStart = 12_342, visibleEnd = 12_360)
        assertEquals(listOf(12_340..12_344, 12_350..12_354, 12_360..12_364), visible)
        // The full list and original match identity still serve counts and active-match navigation.
        assertEquals(5_000, matches.size)
        assertEquals(matches[1_235], visible[1])
        assertEquals(listOf(49_990..49_994), visibleMatchRanges(matches, 49_994, 50_000))
    }

    @Test fun visibleWindowHandlesEmptyWindowsGapsAndDocumentEdges() {
        val matches = listOf(0..4, 10..14, 20..24)
        assertEquals(emptyList<IntRange>(), visibleMatchRanges(emptyList(), 0, 20))
        assertEquals(emptyList<IntRange>(), visibleMatchRanges(matches, 10, 9))
        assertEquals(emptyList<IntRange>(), visibleMatchRanges(matches, -10, -1))
        assertEquals(emptyList<IntRange>(), visibleMatchRanges(matches, 5, 9))
        assertEquals(emptyList<IntRange>(), visibleMatchRanges(matches, 25, 50))
        assertEquals(listOf(0..4), visibleMatchRanges(matches, 0, 0))
        assertEquals(listOf(10..14), visibleMatchRanges(matches, 12, 12))
        assertEquals(matches, visibleMatchRanges(matches, -10, 50))
    }

    @Test(timeout = 2_000) fun broadRegexIsCappedOnA300KbDocument() {
        val result = findEditorMatches("a".repeat(300_000), ".", caseSensitive = true, useRegex = true)
        assertEquals(5_000, result.matches.size)
        assertEquals(0..0, result.matches.first())
        assertEquals(4_999..4_999, result.matches.last())
        assertTrue(result.truncated)
        assertNull(result.regexError)
    }

    @Test(timeout = 2_000) fun greedyRegexSkipsItsTrailingEmptyMatch() {
        val result = findEditorMatches("a".repeat(300_000), "a*", caseSensitive = true, useRegex = true, maxMatches = 1)
        assertEquals(listOf(0..299_999), result.matches)
        assertFalse(result.truncated)
        assertNull(result.regexError)
    }

    @Test fun bothModesReportTruncationOnlyWhenAnotherMatchExists() {
        for (regex in listOf(false, true)) {
            val capped = findEditorMatches("a".repeat(20), "a", true, regex, maxMatches = 5)
            assertEquals((0 until 5).map { it..it }, capped.matches)
            assertTrue(capped.truncated)
            assertNull(capped.regexError)

            val exact = findEditorMatches("aaaaa", "a", true, regex, maxMatches = 5)
            assertNull(exact.regexError)
            assertEquals(5, exact.matches.size)
            assertFalse(exact.truncated)
        }
    }

    @Test fun trailingZeroWidthMatchesDoNotSignalTruncation() {
        val result = findEditorMatches("aaaaa", "a|$", true, true, maxMatches = 5)
        assertNull(result.regexError)
        assertEquals(5, result.matches.size)
        assertFalse(result.truncated)
    }

    @Test fun emptyAndMissingMatchesAreNotTruncated() {
        for (regex in listOf(false, true)) {
            assertEquals(EditorSearchResult(emptyList()), findEditorMatches("", "a", true, regex))
            assertEquals(EditorSearchResult(emptyList()), findEditorMatches("abc", "z", true, regex))
        }
    }

    @Test fun zeroCapacityStillReportsWhetherMatchesExist() {
        for (regex in listOf(false, true)) {
            assertEquals(EditorSearchResult(emptyList(), truncated = true), findEditorMatches("a", "a", true, regex, maxMatches = 0))
            assertEquals(EditorSearchResult(emptyList()), findEditorMatches("b", "a", true, regex, maxMatches = 0))
        }
    }

    @Test(timeout = 2_000) fun catastrophicRegexBacktrackingRemainsBounded() {
        val result = findEditorMatches("a".repeat(30_000), "(a+)+b", caseSensitive = true, useRegex = true)
        assertTrue(result.matches.isEmpty())
        assertNotNull(result.regexError)
    }

    @Test fun interruptedSearchPropagatesCancellationInBothModes() {
        for (regex in listOf(false, true)) {
            try {
                Thread.currentThread().interrupt()
                findEditorMatches("abc", "a", caseSensitive = true, useRegex = regex)
                fail("Cancellation must propagate")
            } catch (_: CancellationException) {
                // Cancellation must not become an empty result or a syntax error.
            } finally {
                Thread.interrupted()
            }
        }
    }
}
