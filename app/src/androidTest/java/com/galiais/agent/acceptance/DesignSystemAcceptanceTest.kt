package com.galiais.agent.acceptance

import android.graphics.Bitmap
import android.util.Base64
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.ThemeConfig
import com.galiais.agent.ui.*
import com.galiais.agent.ui.ds.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream

@RunWith(AndroidJUnit4::class)
class DesignSystemAcceptanceTest {
    @get:Rule val compose = createAndroidComposeRule<ChatAcceptanceActivity>()

    private fun screenshot(name: String) {
        val image = compose.onRoot().captureToImage().asAndroidBitmap()
        val bytes = ByteArrayOutputStream()
        assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, bytes))
        DeviceEvidence.write("$name.png", bytes.toByteArray(), "image/png")
    }

    private fun visibleSize(tag: String): String {
        val bounds = compose.onNodeWithTag(tag).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue("$tag $bounds", bounds.width > 0 && bounds.height > 0)
        return "${bounds.width.toInt()}x${bounds.height.toInt()}"
    }

    private fun show(content: @Composable () -> Unit) {
        compose.setContent {
            GaliaisTheme(dark = false, reducedMotion = true) {
                Column(Modifier.fillMaxSize().systemBarsPadding().padding(16.dp)) { content() }
            }
        }
    }

    @Test fun everyCatalogSampleRendersAtCompactWidthInLightAndLargeDarkModes() {
        val rows = StringBuilder("id\ttitle\tdark\tfontScale\treducedMotion\tvisiblePx\n")
        val all = SolComponentRegistry.all
        var id by mutableStateOf(all.first().id)
        var dark by mutableStateOf(false)
        compose.setContent {
            GaliaisTheme(dark = dark, reducedMotion = dark) {
                val density = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(density.density, if (dark) 1.3f else 1f)) {
                    Box(Modifier.fillMaxSize().systemBarsPadding()) {
                        Column(Modifier.width(320.dp).verticalScroll(rememberScrollState())) { SolComponentSample(id) }
                    }
                }
            }
        }
        for (night in listOf(false, true)) for (spec in all) {
            compose.runOnUiThread { dark = night; id = spec.id }
            val size = visibleSize("sample:${spec.id}")
            compose.onNodeWithText("暂无示例").assertDoesNotExist()
            rows.appendLine("${spec.id}\t${spec.title}\t$night\t${if (night) 1.3 else 1.0}\t$night\t$size")
        }
        DeviceEvidence.write("gallery-matrix.tsv", rows.toString().toByteArray(), "text/tab-separated-values")
    }

    private fun testImage(): String {
        val bytes = ByteArrayOutputStream()
        val image = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888)
        image.eraseColor(android.graphics.Color.BLUE)
        image.compress(Bitmap.CompressFormat.PNG, 100, bytes)
        image.recycle()
        return "data:image/png;base64," + Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP)
    }

    private fun fixture(type: String, image: String = ""): JSONObject {
        val child = JSONObject().put("type", "text").put("text", "子项")
        val item = JSONObject().put("label", "文档").put("id", "a").put("value", "a")
            .put("title", "文档").put("name", "文档").put("startMs", 10).put("durationMs", 80)
            .put("children", JSONArray().put(child))
        return JSONObject().put("type", type).put("key", type).put("label", "示例").put("text", "示例")
            .put("name", "文档").put("title", "项目").put("status", "running").put("value", 0.5)
            .put("action", JSONObject().put("type", "notify")).put("children", JSONArray().put(child))
            .put("options", JSONArray().put(item).put(JSONObject().put("label", "代码").put("value", "b")))
            .put("steps", JSONArray().put(item)).put("tabs", JSONArray().put(item)).put("activeIndex", 0)
            .put("items", JSONArray().put(item)).put("nodes", JSONArray().put(item)).put("spans", JSONArray().put(item))
            .put("segments", JSONArray().put("项目").put("文档")).put("before", image).put("after", image)
    }

    @Test fun eachRegisteredSduiNodeRendersRealContentAndUnknownTypesHaveFeedback() {
        val rows = StringBuilder("type\tid\tvisiblePx\n")
        val image = testImage()
        var node by mutableStateOf(fixture("badge"))
        show {
            Column(Modifier.width(320.dp).verticalScroll(rememberScrollState())) {
                key(node) {
                    Box(Modifier.testTag("node:" + node.getString("type"))) {
                        PluginSduiNode(node, remember { mutableStateMapOf() }, {})
                    }
                }
            }
        }
        for (spec in SolComponentRegistry.all) for (type in spec.sduiNodeTypes) {
            val next = fixture(type, image)
            compose.runOnUiThread { node = next }
            if (type == "compare" || type == "before_after") {
                compose.waitUntil(5_000) {
                    compose.onAllNodesWithContentDescription("修改前与修改后").fetchSemanticsNodes().isNotEmpty()
                }
            }
            val size = visibleSize("node:$type")
            compose.onNodeWithText("不支持的组件", substring = true).assertDoesNotExist()
            compose.onNodeWithText("无法加载图片").assertDoesNotExist()
            rows.appendLine("$type\t${spec.id}\t$size")
        }
        compose.runOnUiThread { node = fixture("unknown") }
        compose.onNodeWithText("不支持的组件 · unknown").assertIsDisplayed()
        var deep = fixture("text")
        repeat(25) { deep = JSONObject().put("type", "column").put("children", JSONArray().put(deep)) }
        compose.runOnUiThread { node = deep }
        compose.onNodeWithText("内容嵌套过深").assertIsDisplayed()
        DeviceEvidence.write("sdui-matrix.tsv", rows.toString().toByteArray(), "text/tab-separated-values")
    }

    @Test fun themePreviewIsOptInAndClosingItRestoresTheSelectedControls() {
        val app = compose.activity.application as GaliaisApplication
        val initial = app.settings.state.value.theme
        compose.setContent {
            GaliaisTheme(initial, dark = false, reducedMotion = true) {
                ThemeSettingsScreen(app, remember { SnackbarHostState() }, onBack = {})
            }
        }
        compose.onNodeWithText("主题预览").assertDoesNotExist()
        compose.onNodeWithText("审批示例").assertDoesNotExist()
        compose.onNodeWithText("外观").performClick().assertIsSelected()
        val illustration = compose.onNodeWithText("线团猫插画")
        illustration.performScrollTo().assertIsDisplayed()
        val before = illustration.fetchSemanticsNode().boundsInRoot
        compose.onNodeWithText("预览").assertIsDisplayed().performClick()
        compose.onNodeWithText("主题预览").assertIsDisplayed()
        compose.onNode(hasText("深色") and isSelectable()).performClick().assertIsSelected()
        compose.onNodeWithText("审批示例").performScrollTo().assertIsDisplayed()
        compose.onNodeWithContentDescription("关闭").performClick()
        compose.onNodeWithText("主题预览").assertDoesNotExist()
        compose.onNodeWithText("审批示例").assertDoesNotExist()
        compose.onNodeWithText("外观").assertIsSelected()
        assertEquals(before, illustration.assertIsDisplayed().fetchSemanticsNode().boundsInRoot)
        compose.runOnIdle { assertEquals(initial, app.settings.state.value.theme) }
    }

    @Test fun yarnGalleryStaysInsidePreviewAndRespectsDayAndNight() {
        val app = compose.activity.application as GaliaisApplication
        val previous = app.settings.state.value.theme
        val sample = previous.copy(illustrationStyle = ThemeConfig.YARN_CAT)
        compose.setContent {
            GaliaisTheme(sample, dark = false, reducedMotion = true) {
                ThemePreviewSheet(sample, activeTab = "style", onDismiss = {})
            }
        }
        compose.onNodeWithText("图标图鉴").performClick()
        compose.onNodeWithText("发送").performScrollTo().assertIsDisplayed()
        compose.onNode(hasText("深色") and isSelectable()).performClick().assertIsSelected()
        for ((tab, item) in listOf("文件" to "文件差异", "设备" to "上下分屏", "Agent" to "Codex")) {
            compose.onNode(hasText(tab) and isSelectable()).performScrollTo().performClick()
            compose.onNodeWithText(item).performScrollTo().assertIsDisplayed()
        }
        compose.onNodeWithText("添加线团猫桌面快捷方式").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("返回界面").performClick()
        compose.onNodeWithText("审批示例").performScrollTo().assertIsDisplayed()
        compose.runOnIdle { assertEquals(previous, app.settings.state.value.theme) }
    }

    @Test fun cachedIconsSwitchBothWaysIncludingRtlAndReducedMotion() {
        val cached = GaliaisIcons.ArrowBack
        var yarn by mutableStateOf(false)
        var drawn: androidx.compose.ui.graphics.vector.ImageVector? = null
        compose.setContent {
            val config = ThemeConfig(illustrationStyle = if (yarn) ThemeConfig.YARN_CAT else "standard")
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                GaliaisTheme(config, dark = true, reducedMotion = true) {
                    val resolved = themedVector(cached)
                    SideEffect { drawn = resolved }
                    SolIcon(cached, "返回上一页", Modifier.size(24.dp))
                }
            }
        }
        compose.runOnIdle { assertSame(cached, drawn); yarn = true }
        compose.onNodeWithContentDescription("返回上一页").assertIsDisplayed()
        compose.runOnIdle {
            assertNotSame(cached, drawn)
            assertTrue(requireNotNull(drawn).autoMirror)
            yarn = false
        }
        compose.runOnIdle { assertSame(cached, drawn) }
    }

    @Test fun themeEntrySearchFiltersResetAndBackKeepTheUsersTheme() {
        val app = compose.activity.application as GaliaisApplication
        val initial = app.settings.state.value.theme
        compose.setContent {
            GaliaisTheme(dark = false, reducedMotion = false) {
                ThemeSettingsScreen(app, remember { SnackbarHostState() }, onBack = {})
            }
        }
        compose.onNodeWithText("组件库").assertIsDisplayed().performClick()
        compose.onNodeWithTag("component-catalog").assertIsDisplayed()
        compose.onNodeWithText("${SolComponentRegistry.all.size} 项").assertIsDisplayed()
        screenshot("gallery")
        compose.onNode(hasSetTextAction()).performTextInput("没有这个组件")
        compose.onNodeWithText("清除筛选").performClick()
        compose.onNode(hasText("操作") and isSelectable()).performClick().assertIsSelected()
        compose.onNode(hasSetTextAction()).performTextReplacement("SolButton")
        compose.onNodeWithText("按钮").performClick()
        compose.onNodeWithText("深色").performClick().assertIsOn()
        compose.onNodeWithText("大字").performClick().assertIsOn()
        compose.onNode(hasText("减弱动效") and hasClickAction()).performClick().assertIsOn()
        compose.onNodeWithText("不可用").assertIsNotEnabled()
        compose.onNodeWithText("保存中").assertIsNotEnabled()
        compose.onNodeWithText("实心").performClick()
        compose.onNodeWithText("已选择实心").assertIsDisplayed()
        screenshot("gallery-detail")
        compose.onNodeWithText("重置预览").performClick()
        compose.onNodeWithText("大字").assertIsOff()
        compose.onNodeWithText("深色").assertIsOff()
        compose.onNodeWithText("已选择实心").assertDoesNotExist()
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithText("按钮").assertIsDisplayed()
        compose.onNode(hasSetTextAction()).assertTextContains("SolButton")
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithText("收藏方案").assertExists()
        compose.runOnIdle { assertEquals(initial, app.settings.state.value.theme) }
    }

    @Test fun formNodesDispatchOnceReflectSelectionsAndHonorDisabledState() {
        val form = mutableStateMapOf<String, Any>()
        var count = 0
        var node by mutableStateOf(fixture("checkbox"))
        show { key(node) { PluginSduiNode(node, form, { count++ }) } }
        compose.onNodeWithText("示例").assertIsOff().performClick().assertIsOn()
        compose.runOnIdle { assertEquals(true, form["checkbox"]); assertEquals(1, count) }
        compose.runOnUiThread { node = fixture("number").put("step", 0.25).put("max", 0.75) }
        compose.onNodeWithContentDescription("增加").performClick().assertIsNotEnabled()
        compose.runOnIdle { assertEquals(0.75, form["number"]); assertEquals(2, count) }
        compose.runOnUiThread { node = fixture("segmented").put("value", "a") }
        compose.onNodeWithText("代码").performClick().assertIsSelected()
        compose.runOnIdle { assertEquals("b", form["segmented"]); assertEquals(3, count) }
        compose.runOnUiThread { node = fixture("multi_select").put("value", "a") }
        compose.onNode(hasSetTextAction()).performTextInput("代码")
        compose.onNode(hasText("代码") and isToggleable()).assertIsOff().performClick()
        compose.runOnIdle { assertEquals(listOf("a", "b"), form["multi_select"]); assertEquals(4, count) }
        compose.onNode(hasText("代码") and isToggleable()).assertIsOn().performClick()
        compose.runOnIdle { assertEquals(listOf("a"), form["multi_select"]); assertEquals(5, count) }
        compose.runOnUiThread { node = fixture("button").put("disabled", true) }
        compose.onNodeWithText("示例").assertIsNotEnabled().performTouchInput { click() }
        compose.runOnIdle { assertEquals(5, count) }
    }

    @Test fun maskedEditorAcceptsMixedPasteAndExposesPasswordSemantics() {
        var value by mutableStateOf("")
        show { SolOtpField(value, { value = it }, masked = true) }
        compose.onNode(hasSetTextAction()).assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
            .performTextInput("1a2 34-5678")
        compose.runOnIdle { assertEquals("123456", value) }
        // InputText holds the editing buffer. EditableText is the transformed value read by accessibility.
        val editor = compose.onNode(hasSetTextAction()).fetchSemanticsNode()
        assertEquals("••••••", editor.config[SemanticsProperties.EditableText].text)
        compose.onNode(hasText("123456") and !hasSetTextAction()).assertDoesNotExist()
        compose.onNode(hasSetTextAction()).performTextClearance()
        compose.runOnIdle { assertEquals("", value) }
    }

    @Test fun sliderLetsVerticalScrollThroughAndHandlesTouchKeyboardRtlAndAccessibility() {
        var level by mutableFloatStateOf(0.5f)
        var finished = 0
        var rtl by mutableStateOf(false)
        var enabled by mutableStateOf(true)
        val scroll = androidx.compose.foundation.ScrollState(0)
        show {
            CompositionLocalProvider(LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr) {
                Column(Modifier.height(240.dp).verticalScroll(scroll)) {
                    Spacer(Modifier.height(100.dp))
                    SolSlider(level, { level = it }, Modifier.testTag("slider"), enabled = enabled,
                        steps = 3, onValueChangeFinished = { finished++ })
                    Spacer(Modifier.height(450.dp))
                }
            }
        }
        val slider = compose.onNodeWithTag("slider")
        slider.performTouchInput { swipe(center, center - Offset(0f, height * 2f), 350) }
        compose.runOnIdle { assertTrue(scroll.value > 0); assertEquals(0.5f, level); assertEquals(0, finished) }
        slider.performScrollTo().performTouchInput { click(Offset(width * 0.98f, centerY)) }
        compose.runOnIdle { assertEquals(1f, level); assertEquals(1, finished) }
        slider.performSemanticsAction(SemanticsActions.SetProgress) { assertTrue(it(0.26f)) }
        compose.runOnIdle { assertEquals(0.25f, level); assertEquals(2, finished) }
        compose.runOnUiThread { rtl = true }
        slider.performTouchInput { click(Offset(width * 0.02f, centerY)) }
        compose.runOnIdle { assertEquals(1f, level); assertEquals(3, finished) }
        slider.performSemanticsAction(SemanticsActions.RequestFocus)
        slider.performKeyInput { pressKey(Key.DirectionRight) }
        compose.runOnIdle { assertEquals(0.75f, level); assertEquals(4, finished) }
        compose.runOnUiThread { enabled = false }
        slider.assertIsNotEnabled().assert(SemanticsMatcher.keyNotDefined(SemanticsActions.SetProgress))
        slider.performTouchInput { click() }
        compose.runOnIdle { assertEquals(4, finished) }
    }

    @Test fun hiddenSwipeActionsDoNotReceiveTapsAndCompareSliderAdjusts() {
        var id by mutableStateOf("sol-swipe-reveal-row")
        show { SolComponentSample(id) }
        val row = compose.onNodeWithTag("sample:sol-swipe-reveal-row")
        compose.onNodeWithText("隐藏").assertDoesNotExist()
        row.performTouchInput { click(Offset(width * 0.90f, centerY)) }
        compose.onNodeWithText("已隐藏").assertDoesNotExist()
        row.performTouchInput { swipeLeft() }
        compose.onNodeWithText("隐藏").assertIsDisplayed().performClick()
        compose.onNodeWithText("已隐藏").assertIsDisplayed()
        compose.onNodeWithText("隐藏").assertDoesNotExist()
        compose.runOnUiThread { id = "sol-compare-slider" }
        val compare = compose.onNodeWithContentDescription("修改前与修改后")
        compare.performSemanticsAction(SemanticsActions.SetProgress) { assertTrue(it(0.7f)) }
        compare.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "左侧占比 70%"))
        compose.runOnUiThread { id = "sol-tool-chip" }
        compose.onNodeWithText("读取文件").performClick()
        compose.onNodeWithText("已读取 48 行").assertIsDisplayed()
    }

    @Test fun tapCancelledPressAndCompletedHoldCannotTriggerEachOther() {
        var taps = 0
        var holds = 0
        var progress = 0f
        show {
            SolHoldActionButton("确认", onHoldComplete = { holds++ }, onTap = { taps++ },
                onProgressChange = { progress = it }, spec = SolHoldSpec(holdDurationMs = 450),
                modifier = Modifier.testTag("hold"))
        }
        val button = compose.onNodeWithTag("hold")
        button.performTouchInput { click() }
        compose.runOnIdle { assertEquals(1, taps); assertEquals(0, holds) }
        button.performTouchInput { down(center); moveTo(Offset(-width.toFloat(), centerY)); up() }
        compose.runOnIdle { assertEquals(1, taps); assertEquals(0, holds); assertEquals(0f, progress) }
        button.performTouchInput { down(center) }
        compose.waitUntil(3_000) { holds == 1 }
        button.performTouchInput { up() }
        compose.runOnIdle { assertEquals(1, taps); assertEquals(1, holds); assertEquals(0f, progress) }
    }

    @Test fun galleryChoicesExposeOneStateAndSelectionFollowsTheVisibleTab() {
        var id by mutableStateOf("sol-switch")
        show { SolComponentSample(id) }
        compose.onNodeWithContentDescription("显示详情").assertIsOn().performClick().assertIsOff()
        compose.runOnUiThread { id = "sol-checkbox" }
        compose.onNodeWithText("包含子目录").assertIsOn().performClick().assertIsOff()
        for (sample in listOf("sol-radio", "sol-tabs", "sol-segmented-control")) {
            compose.runOnUiThread { id = sample }
            compose.onNodeWithText("计划").assertIsSelected()
            compose.onNodeWithText("验收").performClick().assertIsSelected()
            compose.onNodeWithText("计划").assertIsNotSelected()
        }
        compose.runOnUiThread { id = "sol-disclosure" }
        compose.onNodeWithText("已完成 8 项检查").assertDoesNotExist()
        compose.onNodeWithText("构建详情").performClick()
        compose.onNodeWithText("已完成 8 项检查").assertIsDisplayed()
        compose.onNodeWithText("构建详情").performClick()
        compose.onNodeWithText("已完成 8 项检查").assertDoesNotExist()
    }

    @Test fun validationClearReorderAndDismissUseLocalState() {
        var id by mutableStateOf("sol-field")
        show { SolComponentSample(id) }
        compose.onNode(hasSetTextAction()).performTextInput("1234567890123")
        compose.onNodeWithText("名称过长").assertIsDisplayed()
        compose.onNode(hasSetTextAction()).performTextReplacement("短名称")
        compose.onNodeWithText("名称过长").assertDoesNotExist()
        compose.runOnUiThread { id = "sol-text-input" }
        compose.onNode(hasSetTextAction()).performTextInput("示例文字")
        compose.onNodeWithContentDescription("清空输入").performClick()
        compose.onNode(hasSetTextAction()).assertTextEquals("")
        compose.runOnUiThread { id = "sol-sortable-list" }
        compose.onAllNodesWithContentDescription("上移一项").onFirst().assertIsNotEnabled()
        compose.onAllNodesWithContentDescription("下移一项").onFirst().performClick()
        val code = compose.onNodeWithText("代码").fetchSemanticsNode().boundsInRoot
        val doc = compose.onNodeWithText("文档").fetchSemanticsNode().boundsInRoot
        assertTrue(code.top < doc.top)
        compose.runOnUiThread { id = "sol-toast-stack" }
        compose.onNodeWithText("显示通知").performClick()
        compose.onNodeWithText("已保存").assertIsDisplayed()
        compose.onNodeWithContentDescription("关闭通知").performClick()
        compose.onNodeWithText("已保存").assertDoesNotExist()
    }

    @Test fun narrowSectionHeaderWrapsActionsBelowFullTitleInBothDirections() {
        val title = "配置当前工作区的远程连接与文件同步方式"
        var rtl by mutableStateOf(false)
        var clicked = 0
        show {
            CompositionLocalProvider(LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr) {
                Column(Modifier.width(192.dp)) {
                    SectionHeader(title) {
                        CompactActionButton("编辑", onClick = { clicked++ })
                    }
                    SectionHeader("更多选项") {
                        CompactActionButton("查看详情", onClick = {})
                        CompactActionButton("复制路径", onClick = {})
                        CompactActionButton("导出设置", onClick = {})
                    }
                }
            }
        }
        for (direction in listOf(false, true)) {
            compose.runOnUiThread { rtl = direction }
            val text = compose.onNodeWithText(title).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val button = compose.onNodeWithText("编辑").assertIsDisplayed()
            val bounds = button.fetchSemanticsNode().boundsInRoot
            assertTrue("rtl=$direction title=$text button=$bounds", bounds.top >= text.bottom)
            button.performClick()
            val first = compose.onNodeWithText("查看详情").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val last = compose.onNodeWithText("导出设置").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue("rtl=$direction first=$first last=$last", last.top >= first.bottom)
        }
        compose.runOnIdle { assertEquals(2, clicked) }
    }

    @Test fun sampleActionsShowOnlyTheirLocalResult() {
        var id by mutableStateOf("sol-icon-button")
        show { SolComponentSample(id) }
        compose.onNodeWithContentDescription("添加一项").performClick()
        compose.onNodeWithText("已添加一项").assertIsDisplayed()
        for ((sample, action, result) in listOf(
            Triple("sol-banner", "继续", "已继续"),
            Triple("sol-context-meter", "压缩上下文", "已选择压缩"),
            Triple("sol-agent-branch-graph", "回退", "已选择检查点"),
            Triple("sol-approval-frame", "允许", "已选择允许"),
            Triple("sol-approval-frame", "拒绝", "已选择拒绝"),
            Triple("sol-action-strip", "复制路径", "复制路径"),
            Triple("sol-adaptive-action-row", "查看详情", "查看详情"),
            Triple("sol-citation-strip", "设计规范", "设计规范"),
            Triple("sol-breadcrumb", "工作区", "工作区"),
        )) {
            compose.runOnUiThread { id = sample }
            compose.onNode(hasText(action) and hasClickAction()).performClick()
            compose.onNode(hasText(result) and !hasClickAction()).assertIsDisplayed()
        }
        compose.runOnUiThread { id = "sol-stepper" }
        compose.onNodeWithText("执行").performClick()
        compose.onNodeWithText("计划").assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "已完成"))
        compose.onNodeWithText("执行").assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "进行中"))
    }

    @Test fun diagramZoomAndPanAreAvailableAsAccessibilityActions() {
        show { SolComponentSample("sol-flowchart-canvas") }
        val canvas = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.CustomActions))
        fun invoke(label: String) {
            val actions = canvas.fetchSemanticsNode().config[SemanticsActions.CustomActions]
            compose.runOnUiThread { assertTrue(actions.single { it.label == label }.action()) }
        }
        invoke("放大")
        canvas.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "缩放 125%"))
        invoke("向右移动")
        invoke("重置视角")
        canvas.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "缩放 100%"))
        compose.onNode(hasText("输入") and hasClickAction()).performClick()
        compose.onNode(hasText("输入") and !hasClickAction()).assertIsDisplayed()
    }

    @Test fun menusDialogsAndSheetsOpenAndDismiss() {
        var id by mutableStateOf("sol-menu")
        show { SolComponentSample(id) }
        for ((sample, label) in listOf("sol-menu" to "计划", "sol-command-palette" to "执行",
                "sol-dialog-frame" to "示例对话框", "sol-sheet-frame" to "示例抽屉", "sol-popover" to "点击外部即可关闭")) {
            compose.runOnUiThread { id = sample }
            compose.onNodeWithText("打开示例").performClick()
            compose.onNodeWithText(label).assertIsDisplayed()
            when (sample) {
                "sol-popover" -> androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
                    .sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
                "sol-sheet-frame", "sol-dialog-frame" -> compose.onNodeWithText("完成").performClick()
                else -> compose.onNodeWithText(label).performClick()
            }
            compose.waitUntil(5_000) {
                compose.onAllNodes(hasText(label) and hasClickAction()).fetchSemanticsNodes().isEmpty() &&
                    (sample in listOf("sol-menu", "sol-command-palette") ||
                        compose.onAllNodesWithText(label).fetchSemanticsNodes().isEmpty())
            }
        }
    }
}
