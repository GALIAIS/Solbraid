package com.galiais.agent

import com.galiais.agent.engine.ProviderProtocol
import com.galiais.agent.engine.validateProviderBaseUrl
import com.galiais.agent.ui.ProviderFormValidation
import com.galiais.agent.ui.addUniqueModelId
import com.galiais.agent.ui.searchSettingsDestinations
import com.galiais.agent.ui.validateProviderForm
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsAndProviderUiTest {
    @Test fun settingsSearchFindsChineseAndEnglishDestinations() {
        val expected = mapOf(
            "MCP" to "settings/extensions",
            "深色" to "settings/theme",
            "用户消息样式" to "settings/theme",
            "柔和底栏" to "settings/theme",
            "shizuku" to "settings/mobileuse",
            "apk" to "settings/selfbuild",
            "ssh" to "tab/ssh",
            "openai" to "settings/providers",
            "工具链" to "settings/toolchains",
        )
        expected.forEach { (query, route) ->
            assertEquals(query, route, searchSettingsDestinations(query).firstOrNull()?.route)
        }
    }

    @Test fun settingsSearchTrimsQueriesAndIgnoresEnglishCase() {
        assertEquals(searchSettingsDestinations("shizuku"), searchSettingsDestinations("  sHiZuKu\t"))
        assertEquals(searchSettingsDestinations("MCP"), searchSettingsDestinations("mcp"))
    }

    @Test fun blankAndUnmatchedSearchesHaveNoResults() {
        listOf("", " \t\n ", "没有这个设置 xyz-no-match").forEach {
            assertTrue(it, searchSettingsDestinations(it).isEmpty())
        }
    }

    @Test fun titleMatchesRankAheadOfEarlierKeywordMatches() {
        // 环境中心 appears before 工具链中心 in the catalog, but only its keywords match.
        val toolchainRoutes = searchSettingsDestinations("工具链").map { it.route }
        assertEquals("settings/toolchains", toolchainRoutes.first())
        assertTrue(toolchainRoutes.indexOf("settings/env") > 0)
        assertTrue(toolchainRoutes.indexOf("settings/selfbuild") > 0)

        val agentRoutes = searchSettingsDestinations("agent").map { it.route }
        assertEquals(listOf("settings/agents", "settings/superagent"), agentRoutes.take(2))
        assertTrue(agentRoutes.indexOf("settings/runtime") > agentRoutes.indexOf("settings/superagent"))
    }

    @Test fun productSearchFindsTheRebrandedAboutPage() {
        assertEquals("PurrCat", BuildConfig.APP_NAME)
        for (query in listOf("PurrCat", "purrcat", "PURRCAT")) {
            val entry = searchSettingsDestinations(query).first()
            assertEquals("settings/about", entry.route)
            assertEquals("关于 PurrCat", entry.title)
        }
    }

    @Test fun catalogIncludesEveryNavigableDestinationExactlyOnce() {
        val expected = mapOf(
            "本地运行环境" to "settings/runtime",
            "常规" to "settings/general",
            "主题与外观" to "settings/theme",
            "Agent 管理" to "settings/agents",
            "服务商" to "settings/providers",
            "用量中心" to "settings/usage",
            "资源库" to "settings/extensions",
            "Super-Agent 编排" to "settings/superagent",
            "环境中心" to "settings/env",
            "工具链中心" to "settings/toolchains",
            "SSH 工作台" to "tab/ssh",
            "工作区与会话" to "settings/workspace",
            "手机操控" to "settings/mobileuse",
            "电脑操控" to "settings/computeruse",
            "本机构建 APK" to "settings/selfbuild",
            "关于 PurrCat" to "settings/about",
        )
        val entries = expected.map { (title, route) ->
            val matches = searchSettingsDestinations(title)
            assertEquals(title, route, matches.firstOrNull()?.route)
            matches.first()
        }
        assertEquals(16, entries.size)
        assertEquals(expected.values.toSet(), entries.map { it.route }.toSet())
        assertTrue(entries.all { it.section.isNotBlank() && it.keywords.isNotEmpty() })
        (expected.keys + listOf("Agent", "环境", "API", "工具", "Key", "a")).forEach { query ->
            val routes = searchSettingsDestinations(query).map { it.route }
            assertEquals(query, routes.size, routes.distinct().size)
        }
    }

    @Test fun validStandardProviderHasNoErrors() {
        val result = validate()
        assertEquals(ProviderFormValidation(), result)
        assertTrue(result.isValid)
    }

    @Test fun blankNamesAreRejected() {
        listOf("", " \t\n ").forEach { name ->
            val result = validate(name = name)
            assertEquals("请输入服务商名称", result.nameError)
            assertFalse(result.isValid)
        }
        assertTrue(validate(name = "  My provider  ").isValid)
    }

    @Test fun invalidUrlsSurfaceExistingValidatorErrors() {
        listOf("", "https://", "http://relay.example/v1", "https://relay.example/v1?key=secret").forEach { url ->
            val expectedError = runCatching { validateProviderBaseUrl(url) }.exceptionOrNull()
            assertNotNull(url, expectedError)
            val result = validate(baseUrl = url)
            assertEquals(url, expectedError?.message, result.baseUrlError)
            assertFalse(url, result.isValid)
        }
    }

    @Test fun bareHostsLocalUrlsAndLegacyEndpointsRemainValid() {
        listOf("api.anthropic.com", "api.openai.com", "localhost:11434", "http://192.168.1.8:1234/v1",
            "https://relay.example", "https://api.openai.com/v1/chat/completions").forEach { url ->
            assertTrue(url, validate(baseUrl = url).isValid)
        }
    }

    @Test fun customProtocolRequiresATranslatorId() {
        // Custom protocols use plugin:<id> alongside a built-in wire protocol in this engine.
        listOf("plugin:", " plugin:  ", " \t ").forEach { id ->
            val result = validate(customProtocolId = id)
            assertEquals("请选择自定义协议转换器", result.customProtocolError)
            assertFalse(result.isValid)
        }
        assertTrue(validate(customProtocolId = "plugin:my-translator").isValid)
        ProviderProtocol.entries.forEach { protocol ->
            assertNull(validate(protocol = protocol, customProtocolId = "").customProtocolError)
        }
    }

    @Test fun negativeNonNumericAndNonFiniteRatesAreRejected() {
        listOf("-0.01", "NaN", "Infinity", "-Infinity", "1e309", "", " ", "invalid").forEach { rate ->
            val result = validate(priceRateText = rate)
            assertEquals(rate, "倍率须为大于等于 0 的数字", result.priceRateError)
            assertFalse(rate, result.isValid)
        }
    }

    @Test fun zeroAndFinitePositiveRatesAreAcceptedForAutomaticAndPayAsYouGoBilling() {
        listOf("", "payg").forEach { kind ->
            listOf("0", "-0.0", " 0.5 ", "1.0", "1e3").forEach { rate ->
                assertTrue("$kind / $rate", validate(billingKind = kind, priceRateText = rate).isValid)
            }
        }
    }

    @Test fun freeAndPlanBillingBypassRateValidation() {
        listOf("free", "plan").forEach { kind ->
            listOf("", "-1", "NaN", "Infinity", "invalid").forEach { rate ->
                val result = validate(billingKind = kind, priceRateText = rate)
                assertNull(result.priceRateError)
                assertTrue("$kind / $rate", result.isValid)
            }
        }
    }

    @Test fun emptyOrObjectRequestBodiesAreAccepted() {
        listOf("", " \n ", "{}", " {\"temperature\": 0.7, \"nested\": {\"stop\": [\"END\"]}} ").forEach { body ->
            assertTrue(body, validate(extraBodyJson = body).isValid)
        }
    }

    @Test fun arraysInvalidJsonAndTrailingDataAreRejected() {
        listOf("[]", "[{\"temperature\": 0.7}]", "not JSON", "{\"temperature\":", "null", "42", "\"text\"",
            "{} trailing", "{} {}").forEach { body ->
            val result = validate(extraBodyJson = body)
            assertEquals(body, "扩展请求体必须是有效的 JSON 对象", result.extraBodyJsonError)
            assertFalse(body, result.isValid)
        }
    }

    @Test fun validationReportsAllInvalidFieldsTogether() {
        val result = validate(name = " ", baseUrl = "", customProtocolId = "plugin:", priceRateText = "-1", extraBodyJson = "[]")
        assertNotNull(result.nameError)
        assertNotNull(result.baseUrlError)
        assertNotNull(result.customProtocolError)
        assertNotNull(result.priceRateError)
        assertNotNull(result.extraBodyJsonError)
        assertFalse(result.isValid)
    }

    @Test fun addingModelTrimsInputAndPreservesOrderWithoutMutatingExistingList() {
        val existing = listOf("gpt-4.1", "claude-sonnet")
        val (updated, added) = addUniqueModelId(existing, " \tgemini-pro\n")
        assertTrue(added)
        assertEquals(listOf("gpt-4.1", "claude-sonnet", "gemini-pro"), updated)
        assertEquals(listOf("gpt-4.1", "claude-sonnet"), existing)
    }

    @Test fun blankAndDuplicateModelIdsAreRejected() {
        val existing = listOf("gpt-4.1", "claude-sonnet")
        listOf("", " \n\t ", "gpt-4.1", "  claude-sonnet  ").forEach { raw ->
            val (updated, added) = addUniqueModelId(existing, raw)
            assertFalse(raw, added)
            assertEquals(existing, updated)
        }
        assertFalse(addUniqueModelId(listOf(" model "), "model").second)
    }

    @Test fun modelIdsRetainTheirCaseAndCanStartAnEmptyList() {
        assertEquals(listOf("Model-A") to true, addUniqueModelId(emptyList(), " Model-A "))
        assertEquals(listOf("Model-A", "model-a") to true, addUniqueModelId(listOf("Model-A"), "model-a"))
    }

    private fun validate(
        name: String = "My provider",
        baseUrl: String = "https://api.openai.com/v1",
        protocol: ProviderProtocol = ProviderProtocol.OPENAI_CHAT,
        customProtocolId: String = "",
        billingKind: String = "payg",
        priceRateText: String = "1.0",
        extraBodyJson: String = "",
    ): ProviderFormValidation = validateProviderForm(
        name, baseUrl, protocol, customProtocolId, billingKind, priceRateText, extraBodyJson,
    )
}
