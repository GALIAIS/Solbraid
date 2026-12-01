package com.galiais.agent

import com.galiais.agent.engine.SshHostConfig
import com.galiais.agent.engine.terminal.TerminalThemes
import com.galiais.agent.ui.ColorEngine
import com.galiais.agent.ui.filterSshHosts
import com.galiais.agent.ui.reconcileHostGroupFilter
import com.galiais.agent.ui.resolveTerminalSearchPalette
import com.galiais.agent.ui.validateTerminalSearchRegex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SshAndTerminalUiLogicTest {
    private val production = SshHostConfig(
        id = "production",
        name = "Production Gateway",
        alias = "edge-a",
        host = "gateway.example.com",
        user = "Deployer",
        group = "Operations",
        proxyJump = "jump-user@Bastion.internal:2222",
    )
    private val staging = SshHostConfig(
        id = "staging",
        name = "Staging Server",
        alias = "stage-b",
        host = "192.0.2.20",
        user = "tester",
        group = "Development",
        proxyJump = "",
    )
    private val hosts = listOf(production, staging)

    @Test
    fun hostSearchMatchesNameIgnoringCase() {
        assertEquals(listOf(production), filterSshHosts(hosts, "", "pRoDuCtIoN"))
    }

    @Test
    fun hostSearchMatchesAliasIgnoringCase() {
        assertEquals(listOf(production), filterSshHosts(hosts, "", "EDGE-A"))
    }

    @Test
    fun hostSearchMatchesHostnameIgnoringCaseAndIpSubstring() {
        assertEquals(listOf(production), filterSshHosts(hosts, "", "GATEWAY.EXAMPLE"))
        assertEquals(listOf(staging), filterSshHosts(hosts, "", "192.0.2"))
    }

    @Test
    fun hostSearchMatchesUserIgnoringCase() {
        assertEquals(listOf(production), filterSshHosts(hosts, "", "dEPLOYER"))
    }

    @Test
    fun hostSearchMatchesGroupIgnoringCase() {
        assertEquals(listOf(production), filterSshHosts(hosts, "", "oPERATIONS"))
    }

    @Test
    fun hostSearchMatchesProxyJumpIgnoringCase() {
        assertEquals(listOf(production), filterSshHosts(hosts, "", "bASTION.INTERNAL"))
        assertEquals(listOf(production), filterSshHosts(hosts, "", "JUMP-USER@"))
    }

    @Test
    fun hostSearchTrimsSurroundingWhitespace() {
        assertEquals(listOf(production), filterSshHosts(hosts, "", " \t EDGE-A \n"))
    }

    @Test
    fun hostSearchTreatsQueryAsLiteralText() {
        val bracketed = production.copy(name = "Gateway [west]")
        assertEquals(listOf(bracketed), filterSshHosts(listOf(bracketed, staging), "", "[WEST]"))
        assertTrue(filterSshHosts(hosts, "", ".*").isEmpty())
    }

    @Test
    fun hostSearchBlankQueryReturnsAllHostsInOrder() {
        for (query in listOf("", " ", "\t\n")) {
            assertEquals(hosts, filterSshHosts(hosts, "", query))
        }
    }

    @Test
    fun hostSearchBlankQueryStillHonorsGroupFilter() {
        assertEquals(listOf(production), filterSshHosts(hosts, "Operations", " \t"))
        assertEquals(listOf(staging), filterSshHosts(hosts, "Development", ""))
    }

    @Test
    fun hostGroupFilterMatchesExactGroup() {
        assertTrue(filterSshHosts(hosts, "Operation", "").isEmpty())
        assertTrue(filterSshHosts(hosts, "operations", "").isEmpty())
        assertTrue(filterSshHosts(hosts, "Unknown", "").isEmpty())
    }

    @Test
    fun hostGroupReconciliationRetainsAvailableGroup() {
        assertEquals("Operations", reconcileHostGroupFilter("Operations", listOf("Operations", "Development")))
    }

    @Test
    fun hostGroupReconciliationClearsRemovedGroup() {
        assertEquals("", reconcileHostGroupFilter("Operations", listOf("Development")))
        assertEquals("", reconcileHostGroupFilter("Operations", emptyList()))
    }

    @Test
    fun hostGroupReconciliationKeepsAllGroupsSelected() {
        assertEquals("", reconcileHostGroupFilter("", listOf("Operations", "Development")))
        assertEquals("", reconcileHostGroupFilter("", emptyList()))
    }

    @Test
    fun reconciledGroupShowsUngroupedHostsImmediatelyAfterLastGroupDisappears() {
        val ungroupedHosts = hosts.map { it.copy(group = "") }
        val reconciled = reconcileHostGroupFilter("Operations", emptyList())
        assertEquals(ungroupedHosts, filterSshHosts(ungroupedHosts, reconciled, ""))
        assertEquals(listOf(ungroupedHosts.first()), filterSshHosts(ungroupedHosts, reconciled, "EDGE-A"))
    }

    @Test
    fun hostSearchCombinesGroupAndQuery() {
        val developmentGateway = production.copy(id = "development-gateway", group = "Development")
        val candidates = hosts + developmentGateway
        assertEquals(listOf(production), filterSshHosts(candidates, "Operations", "GATEWAY"))
        assertEquals(listOf(developmentGateway), filterSshHosts(candidates, "Development", "GATEWAY"))
        assertTrue(filterSshHosts(candidates, "Operations", "STAGING").isEmpty())
    }

    @Test
    fun hostSearchDeduplicatesByIdKeepingFirstEntryAndOrder() {
        val duplicate = production.copy(name = "Replaced name", host = "other.example.com")
        val candidates = listOf(staging, production, duplicate, staging)
        assertEquals(listOf(staging, production), filterSshHosts(candidates, "", ""))
        assertEquals(listOf(production), filterSshHosts(candidates, "", "GATEWAY"))
    }

    @Test
    fun hostSearchDeduplicatesBeforeApplyingQueryOrGroup() {
        val duplicate = production.copy(name = "Only duplicate matches", group = "Development")
        val candidates = listOf(production, duplicate)
        assertTrue(filterSshHosts(candidates, "", "Only duplicate").isEmpty())
        assertTrue(filterSshHosts(candidates, "Development", "").isEmpty())
    }

    @Test
    fun hostSearchRetainsDifferentIdsWithIdenticalDetails() {
        val separateHost = production.copy(id = "another-production")
        assertEquals(listOf(production, separateHost), filterSshHosts(listOf(production, separateHost), "", "GATEWAY"))
    }

    @Test
    fun hostSearchReturnsEmptyForNoMatchesOrNoHosts() {
        assertTrue(filterSshHosts(hosts, "", "missing-host").isEmpty())
        assertTrue(filterSshHosts(emptyList(), "", "").isEmpty())
        assertTrue(filterSshHosts(emptyList(), "Operations", "Gateway").isEmpty())
    }

    @Test
    fun terminalSearchPaletteMeetsTextContrastInEveryTheme() {
        assertTrue(TerminalThemes.SOLARIZED_LIGHT in TerminalThemes.ALL)
        for (scheme in TerminalThemes.ALL) {
            val palette = resolveTerminalSearchPalette(scheme)
            assertEquals("${scheme.label} active chip background must be opaque", 1f, palette.chipActiveBg.alpha, 0f)
            val pairs = listOf(
                Triple("placeholder", palette.placeholderFg, scheme.bgColor),
                Triple("inactive chip", palette.chipInactiveFg, scheme.keyColor),
                Triple("active chip", palette.chipActiveFg, palette.chipActiveBg),
                Triple("counter", palette.counterFg, scheme.barColor),
                Triple("enabled navigation", palette.navEnabledFg, scheme.keyColor),
                Triple("error", palette.errorFg, scheme.barColor),
            )
            for ((role, foreground, background) in pairs) {
                assertEquals("${scheme.label} $role must be opaque", 1f, foreground.alpha, 0f)
                val ratio = ColorEngine.contrastRatio(foreground, background)
                assertTrue("${scheme.label} $role contrast is $ratio:1; expected at least 4.5:1", ratio >= 4.5)
            }
        }
    }

    @Test
    fun regexValidationIgnoresInvalidSyntaxInLiteralMode() {
        assertNull(validateTerminalSearchRegex("[invalid", useRegex = false))
    }

    @Test
    fun regexValidationAcceptsBlankQueriesInBothModes() {
        for (useRegex in listOf(false, true)) {
            for (query in listOf("", " ", "\t\n")) {
                assertNull(validateTerminalSearchRegex(query, useRegex))
            }
        }
    }

    @Test
    fun regexValidationAcceptsGroupsWhitespaceAndDigitClasses() {
        assertNull(validateTerminalSearchRegex("""err(or)?\s+\d+""", useRegex = true))
    }

    @Test
    fun regexValidationReportsUnclosedCharacterClass() {
        val error = validateTerminalSearchRegex("[unclosed", useRegex = true)
        assertFalse(error.isNullOrBlank())
        assertTrue(error.orEmpty().startsWith("正则表达式语法有误："))
        assertFalse(error.orEmpty().contains('\n'))
    }

    @Test
    fun regexValidationReportsUnsupportedGroupSyntax() {
        val error = validateTerminalSearchRegex("(?P<bad)", useRegex = true)
        assertFalse(error.isNullOrBlank())
        assertTrue(error.orEmpty().startsWith("正则表达式语法有误："))
    }
}
