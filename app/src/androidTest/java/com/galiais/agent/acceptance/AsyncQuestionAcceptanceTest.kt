package com.galiais.agent.acceptance

import android.graphics.Bitmap
import android.view.View
import android.view.autofill.AutofillManager
import android.view.inputmethod.InputMethodManager
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.compose.material3.SnackbarHostState
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.*
import com.galiais.agent.ui.ChatScreen
import com.galiais.agent.ui.GaliaisTheme
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream

/** Exercises native choice controls through the real adapter and outbound JSON-RPC. */
@RunWith(AndroidJUnit4::class)
class AsyncQuestionAcceptanceTest {
    @get:Rule(order = 0) val compose = createAndroidComposeRule<ChatAcceptanceActivity>()
    @get:Rule(order = 1) val evidence = object : TestWatcher() {
        override fun failed(error: Throwable, description: Description) {
            runCatching { screenshot("${description.methodName}-failure") }
            DeviceEvidence.write("${description.methodName}-failure.txt", error.stackTraceToString().toByteArray(), "text/plain")
        }
    }
    private lateinit var app: GaliaisApplication
    private lateinit var fixture: ProtocolFixture
    private lateinit var key: ConversationKey
    private val questionId = "async-choice"

    @After fun close() {
        compose.runOnUiThread { compose.activity.getSystemService(AutofillManager::class.java)?.cancel() }
        if (::fixture.isInitialized) fixture.close()
    }

    @Test fun runningQuestionIsInteractiveRetryableAndRestored() {
        show(running = true)
        question()
        compose.onNodeWithText("引导").assertIsDisplayed()
        compose.onNodeWithText("插话").assertDoesNotExist()
        compose.onNodeWithText("提交").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithText("Continue now").performScrollTo().performClick().assertIsSelected()
        assertTrue(app.conversations.requests.value.isEmpty())
        // A subsequent final answer must not hide the async card inside the trace.
        item(JSONObject().put("id", "later-final").put("type", "agentMessage").put("phase", "final_answer").put("text", "Other work completed."))
        compose.onNodeWithText("Continue now").performScrollTo().assertIsSelected()
        screenshot("async-question-selected")
        compose.onNodeWithText("提交").performScrollTo().performClick()
        val first = awaitRequest("turn/steer")
        assertEquals("device-turn", first.getJSONObject("params").getString("expectedTurnId"))
        assertInput(first, "Continue testing?\n回答：Continue now")
        assertNull(currentQuestion().questionAnswers)
        compose.onNodeWithText("正在提交…").performScrollTo().assertIsNotEnabled()
        fixture.complete(first, error = "Acceptance fixture: retry required")
        compose.waitUntil(5_000) { !currentQuestion().questionSubmitting }
        compose.onNodeWithText("Continue now").performScrollTo().assertIsSelected()
        compose.onNodeWithText("提交").performScrollTo().assertIsEnabled().performClick()
        fixture.complete(awaitRequest("turn/steer", 2))
        compose.waitUntil(5_000) { currentQuestion().questionAnswers != null }
        assertEquals(listOf("Continue now"), currentQuestion().questionAnswers?.get("q_0"))
        assertEquals("Draft retained", app.settings.conversationDraft(key.route))
        replayQuestion()
        compose.onNodeWithText("已提交回答").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("提交").assertDoesNotExist()
        assertEquals(listOf("Continue now"), currentQuestion().questionAnswers?.get("q_0"))
        screenshot("async-question-answered")
    }

    @Test fun idleMultipleQuestionsSendOneTurnWithCustomAnswer() {
        show(running = false)
        question(multiple = true)
        compose.onNodeWithText("下一题").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithText("Later").performScrollTo().performClick()
        compose.onNodeWithText("下一题").performScrollTo().performClick()
        compose.onNodeWithText("输入回答").performScrollTo().performTextInput("After the build completes")
        closeSoftKeyboard()
        compose.waitForIdle()
        compose.onNodeWithText("上一题").performScrollTo().performClick()
        compose.onNodeWithText("Later").performScrollTo().assertIsSelected()
        closeSoftKeyboard()
        compose.waitForIdle()
        val modelsBefore = fixture.sent("model/list").size
        compose.onNodeWithText("提交全部（2）").performScrollTo().performClick()
        fixture.complete(awaitRequest("model/list", modelsBefore + 1), modelList())
        val start = awaitRequest("turn/start")
        assertInput(start, "Continue testing?\n回答：Later\n\nWhen should testing continue?\n回答：After the build completes")
        assertTrue(fixture.sent("turn/steer").isEmpty())
        fixture.complete(start, JSONObject().put("turn", JSONObject().put("id", "new-turn")))
        compose.waitUntil(5_000) { currentQuestion().questionAnswers?.size == 2 }
        assertEquals("Draft retained", app.settings.conversationDraft(key.route))
        replayQuestion(multiple = true)
        assertEquals(listOf("After the build completes"), currentQuestion().questionAnswers?.get("q_1"))
        screenshot("async-question-multiple-answered")
    }

    @Test fun skippingAnAsyncQuestionDoesNotStopTheAgentOrSendAnAnswer() {
        show(running = true)
        question()
        compose.onNodeWithText("跳过").performScrollTo().performClick()
        compose.waitUntil(5_000) { currentQuestion().questionAnswers != null }
        assertTrue(currentQuestion().questionAnswers!!.isEmpty())
        assertTrue(app.conversations.state(key)!!.running)
        assertTrue(fixture.sent("turn/steer").isEmpty())
        assertTrue(fixture.sent("turn/start").isEmpty())
        replayQuestion()
        compose.onNodeWithText("已跳过提问").performScrollTo().assertIsDisplayed()
        assertTrue(currentQuestion().questionAnswers!!.isEmpty())
    }

    private fun show(running: Boolean) {
        app = compose.activity.application as GaliaisApplication
        key = ConversationKey(EngineKind.CODEX, "async-device-${System.nanoTime()}")
        compose.runOnUiThread {
            compose.activity.window.decorView.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            compose.activity.getSystemService(AutofillManager::class.java)?.cancel()
            app.conversations.conversations.value.keys.toList().forEach(app.conversations::remove)
            fixture = ProtocolFixture(app, ready = true)
            app.settings.trust(app.filesDir.path)
            app.settings.setConversationDraft(key.route, "Draft retained")
            @Suppress("UNCHECKED_CAST")
            (getField(app.conversations.codex, "attached") as MutableSet<String>).add(key.id)
            app.conversations.update(key) { it.copy(
                summary = it.summary.copy(title = "Async question acceptance", cwd = app.filesDir.path),
                loaded = true, running = running, activeTurnId = if (running) "device-turn" else null,
                model = "test-model", approvalPolicy = "never", approvalsReviewer = "user",
                items = listOf(TimelineItem.UserMessage("user", "Continue device testing.")),
            ) }
        }
        compose.setContent {
            GaliaisTheme(dark = false) { ChatScreen(app, key, SnackbarHostState(), onBack = {}, onOpenConversation = {}) }
        }
        fixture.complete(awaitRequest("model/list"), modelList())
    }

    private fun modelList() = JSONObject().put("data", JSONArray().put(JSONObject()
        .put("id", "test-model").put("model", "test-model").put("displayName", "Test")
        .put("supportedReasoningEfforts", JSONArray()))).put("nextCursor", JSONObject.NULL)

    private fun question(multiple: Boolean = false) {
        val questions = JSONArray().put(JSONObject().put("title", "Continue testing?")
            .put("options", JSONArray(listOf("Continue now", "Later"))))
        if (multiple) questions.put(JSONObject().put("title", "When should testing continue?"))
        item(JSONObject().put("id", questionId).put("type", "agentMessage").put("delivery", "async")
            .put("phase", "final_answer").put("text", "Continue testing?\n- Continue now\n- Later").put("questions", questions))
    }

    private fun replayQuestion(multiple: Boolean = false) {
        // Remove the in-memory card before replaying history to exercise persisted answer restoration.
        compose.runOnUiThread { app.conversations.update(key) { it.copy(items = it.items.filterNot { item -> item.id == questionId }) } }
        question(multiple)
    }

    private fun item(item: JSONObject) {
        compose.runOnUiThread { fixture.emit(EngineKind.CODEX, JSONObject().put("method", "item/completed")
            .put("params", JSONObject().put("threadId", key.id).put("turnId", "device-turn").put("item", item))) }
        compose.waitForIdle()
    }

    private fun currentQuestion() = app.conversations.state(key)!!.items.filterIsInstance<TimelineItem.AgentMessage>().single { it.id == questionId }

    private fun closeSoftKeyboard() {
        compose.runOnUiThread {
            compose.activity.getSystemService(InputMethodManager::class.java)
                .hideSoftInputFromWindow(compose.activity.window.decorView.windowToken, 0)
        }
        var hiddenSince = 0L
        compose.waitUntil(5_000) {
            var visible = false
            compose.runOnUiThread {
                visible = ViewCompat.getRootWindowInsets(compose.activity.window.decorView)?.isVisible(WindowInsetsCompat.Type.ime()) == true
            }
            val now = android.os.SystemClock.uptimeMillis()
            if (visible) hiddenSince = 0L else if (hiddenSince == 0L) hiddenSince = now
            hiddenSince != 0L && now - hiddenSince >= 350L
        }
    }

    private fun awaitRequest(method: String, count: Int = 1): JSONObject {
        compose.waitUntil(10_000) { fixture.sent(method).size >= count }
        return fixture.sent(method)[count - 1]
    }

    private fun assertInput(packet: JSONObject, expected: String) {
        val params = packet.getJSONObject("params")
        assertEquals(key.id, params.getString("threadId"))
        assertEquals(expected, params.getJSONArray("input").getJSONObject(0).getString("text"))
    }

    private fun screenshot(name: String) {
        val bitmap = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot() ?: error("Device screenshot unavailable")
        val bytes = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        DeviceEvidence.write("$name.png", bytes, "image/png")
    }
}
