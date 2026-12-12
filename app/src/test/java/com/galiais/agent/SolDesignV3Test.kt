package com.galiais.agent

import androidx.compose.ui.unit.dp
import com.galiais.agent.ui.ds.*
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class SolDesignV3Test {
    private val ui = File("src/main/java/com/galiais/agent/ui").let {
        if (it.isDirectory) it else File("app", it.path)
    }

    @Test fun typographyFollowsThemeRolesWithoutOverridingUserZoom() {
        val fixed = Regex("""\bfontSize\s*=\s*\d+(?:\.\d+)?\.sp\b""")
        val files = ui.walkTopDown().filter { it.extension == "kt" && it != ui.resolve("Theme.kt") }.toList()
        assertTrue(files.any { it.name == "ChatScreen.kt" })
        for (file in files) assertFalse(file.name, fixed.containsMatchIn(file.readText()))
        assertEquals(SolTextRole.entries.map { it.name }, SolComponentRegistry.find("sol-text")!!.variants)
    }

    @Test fun adaptiveColumnsAccountForTextScaleAndWindowSize() {
        for ((dp, expected) in listOf(280 to 1, 320 to 1, 599 to 1, 600 to 2, 839 to 2, 840 to 3)) {
            assertEquals(expected, SolLayoutSpec.catalogColumns(dp.dp, 1f))
            assertEquals(expected, SolLayoutSpec.catalogColumns(dp.dp, 0.85f))
        }
        assertEquals(1, SolLayoutSpec.catalogColumns(600.dp, 1.3f))
        assertEquals(2, SolLayoutSpec.catalogColumns(840.dp, 1.3f))
        assertEquals(1, SolLayoutSpec.catalogColumns(840.dp, 2f))
        assertTrue(SolLayoutSpec.DetailMaxWidth in SolLayoutSpec.WideBreakpoint..SolLayoutSpec.ExpandedBreakpoint)
    }

    @Test fun standaloneTouchAreasKeepCompactVisuals() {
        // 1. Strictly monotonic 4-tier button scale and 4-tier icon button scale (no blanket 48dp bloat)
        val buttonHeights = listOf(SolSize.Xs.minHeight, SolSize.Sm.minHeight, SolSize.Md.minHeight, SolSize.Lg.minHeight)
        assertEquals(listOf(26.dp, 30.dp, 36.dp, 42.dp), buttonHeights)
        val iconSizes = listOf(
            SolTouchTargets.MicroIconButtonSize,
            SolTouchTargets.SmallIconButtonSize,
            SolTouchTargets.IconButtonSize,
            SolSize.Lg.minHeight,
        )
        assertEquals(listOf(28.dp, 32.dp, 36.dp, 42.dp), iconSizes)
        assertTrue(SolTouchTargets.MicroHeight < SolTouchTargets.CompactMinHeight)
        assertTrue(SolTouchTargets.CompactMinHeight < SolTouchTargets.StandardMinHeight)
        assertTrue(SolTouchTargets.StandardMinHeight < SolTouchTargets.PrimaryMinHeight)
        assertTrue(SolTouchTargets.PrimaryMinHeight < SolTouchTargets.Accessible)

        // 2. Proportionate mobile workspace control metrics (visual geometry vs comfortable touch halo)
        assertTrue(SolControlSpec.ChoiceVisualSize < SolControlSpec.ChoiceTouchSize)
        assertTrue(SolControlSpec.ChoiceTouchSize in 34.dp..38.dp)
        assertTrue(SolControlSpec.SwitchHeight < SolControlSpec.SwitchTouchHeight)
        assertTrue(SolControlSpec.SwitchTouchHeight in 34.dp..38.dp)
        assertTrue(SolControlSpec.SliderMinHeight in 30.dp..36.dp)
        assertTrue(SolControlSpec.MenuRowMinHeight in 36.dp..40.dp)
        assertTrue(SolControlSpec.SearchMinHeight in 34.dp..38.dp)
        assertTrue(SolControlSpec.InputMinHeight in 36.dp..40.dp)
        assertTrue(SolControlSpec.TabMinHeight in 36.dp..40.dp)
        assertTrue(SolControlSpec.DisclosureMinHeight in 36.dp..40.dp)
        assertTrue(SolControlSpec.ChoiceGridCompactHeight in 28.dp..32.dp)
        assertTrue(SolControlSpec.ChoiceGridItemHeight in 32.dp..36.dp)
        assertTrue(SolControlSpec.SettingsToggleMinHeight in 40.dp..44.dp)
        assertEquals(SolTouchTargets.Accessible, SolControlSpec.SettingsLinkMinHeight)
        assertTrue(SolTouchTargets.MicroIconButtonSize <= SolControlSpec.SearchMinHeight)

        // 3. Guard against blanket 48dp layout inflation in SolActionSurface, SolChoiceGrid & FilesBrowserItems
        val actionsSrc = ui.resolve("ds/SolActions.kt").readText()
        assertFalse("SolActionSurface must not apply blanket minimumInteractiveComponentSize()", actionsSrc.contains("minimumInteractiveComponentSize"))
        val choiceGridSrc = ui.resolve("ds/SolChoiceGrid.kt").readText()
        assertFalse("SolChoiceGrid must use proportionate ChoiceGrid heights instead of SolTouchTargets.Accessible", choiceGridSrc.contains("SolTouchTargets.Accessible"))
        val fileTabsSrc = ui.resolve("files/FilesBrowserItems.kt").readText()
        assertFalse("File tab strip must stay compact instead of inflating to SolTouchTargets.Accessible", fileTabsSrc.contains("SolTouchTargets.Accessible"))
        val projectHeaderSrc = ui.resolve("ProjectSheets.kt").readText().substringAfter("fun ProjectGroupHeader(").substringBefore("fun AddProjectSheet(")
        assertTrue("ProjectGroupHeader must keep Tier-4 48dp minimum row height", projectHeaderSrc.contains("defaultMinSize(minHeight = SolTouchTargets.Accessible)"))
        val componentsSrc = ui.resolve("Components.kt").readText()
        assertFalse("GaliaisTextField must use compact atomic BasicTextField instead of legacy 56dp OutlinedTextField(", componentsSrc.contains("OutlinedTextField("))
        assertTrue("Markdown table filter must use compact SolSearchField", ui.resolve("Markdown.kt").readText().contains("SolSearchField("))
        assertTrue("SDUI table filter must use compact SolSearchField", ui.resolve("SduiExtendedNodes.kt").readText().contains("SolSearchField("))
    }

    @Test fun sharedCopyAndProgressActionsAreDiscoverable() {
        val copy = requireNotNull(SolComponentRegistry.find("sol-copy-action"))
        assertEquals(listOf("sol-button"), copy.dependencies)
        assertEquals(listOf("idle", "copying", "copied", "failed"), copy.variants)
        assertTrue(SolComponentRegistry.search("复制 重试").contains(copy))
        assertTrue(SolComponentRegistry.find("sol-meter")!!.dependencies.containsAll(listOf("sol-progress-arc", "sol-linear-progress")))
        for (file in listOf("TimelineItems.kt", "CodexTurnTimeline.kt")) {
            assertTrue(file, ui.resolve(file).readText().contains("CommandDetails(item,"))
        }
        val details = ui.resolve("CommandDetails.kt").readText()
        assertTrue(details.contains("LocalSolCodeActions provides true"))
        for (label in listOf("复制命令", "复制输出")) assertTrue(label, details.contains("SolCopyAction(\"$label\""))
    }
}
