package com.galiais.agent

import com.galiais.agent.engine.RUNTIME_MODE_PROOT
import com.galiais.agent.engine.RUNTIME_MODE_ROOT
import com.galiais.agent.engine.RuntimeSnapshot
import com.galiais.agent.engine.mobile.parseShizukuSentinelExitCode
import com.galiais.agent.ui.searchSettingsDestinations
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RuntimeKeepAliveTest {

    @Test
    fun parseChrootKeepAliveStatusParsesChannelsAndFlags() {
        val raw = """
            [debug] probing cgroup
            {"systemHardeningEnabled":true,"appProcessHardened":true,"appPid":1288,"appOomScoreAdj":-700,"sysWhitelisted":true,"zeroBrickSafe":true,"bootCircuitTripped":false,"guardRunning":true,"guardPid":4321,"kernelWakelockHeld":false,"activeTurnChannels":"","kernelWakelockSupported":true,"dozeWhitelisted":true,"phantomKillerExempt":true,"bootDirAvailable":true,"bootScriptInstalled":false,"liveCount":2,"cgroupEscaped":true,"sampleCgroup":"0::/","oomProtected":true,"channels":[{"name":"codex","pid":1001,"oomScoreAdj":-500,"cgroup":"0::/","escaped":true,"rssKb":51200},{"name":"agent-hub","pid":1002,"oomScoreAdj":-500,"cgroup":"0::/","escaped":true,"rssKb":30720}]}
        """.trimIndent()
        val base = KeepAliveDiagnostics(
            mode = RUNTIME_MODE_ROOT,
            ignoringBatteryOptimizations = false,
            rootAvailable = true,
        )
        val parsed = parseChrootKeepAliveStatus(raw, base)
        assertNull(parsed.error)
        assertTrue(parsed.systemHardeningEnabled)
        assertTrue(parsed.appProcessHardened)
        assertEquals(1288, parsed.appPid)
        assertEquals(-700, parsed.appOomScoreAdj)
        assertTrue(parsed.sysWhitelisted)
        assertTrue(parsed.zeroBrickSafe)
        assertFalse(parsed.bootCircuitTripped)
        assertTrue(parsed.guardRunning)
        assertEquals(4321, parsed.guardPid)
        assertFalse(parsed.kernelWakelockHeld)
        assertTrue(parsed.kernelWakelockSupported)
        assertTrue(parsed.dozeWhitelisted)
        assertEquals(true, parsed.phantomKillerExempt)
        assertTrue(parsed.bootDirAvailable)
        assertFalse(parsed.bootScriptInstalled)
        assertEquals(2, parsed.liveCount)
        assertTrue(parsed.cgroupEscaped)
        assertTrue(parsed.oomProtected)
        assertEquals(2, parsed.channels.size)
        assertEquals("codex", parsed.channels[0].name)
        assertEquals(-500, parsed.channels[0].oomScoreAdj)
        assertEquals(80.0, parsed.totalRssMb, 0.01)
        assertTrue(parsed.chrootFullyHardened)
    }

    @Test
    fun parseChrootKeepAliveStatusHandlesNullPhantomAndMergesBatteryFlag() {
        val raw = """{"guardRunning":true,"guardPid":99,"kernelWakelockHeld":true,"activeTurnChannels":"claude","kernelWakelockSupported":true,"dozeWhitelisted":false,"phantomKillerExempt":null,"bootDirAvailable":false,"bootScriptInstalled":false,"liveCount":0,"cgroupEscaped":false,"sampleCgroup":"","oomProtected":false,"channels":[]}"""
        val base = KeepAliveDiagnostics(
            mode = RUNTIME_MODE_ROOT,
            ignoringBatteryOptimizations = true,
            rootAvailable = true,
        )
        val parsed = parseChrootKeepAliveStatus(raw, base)
        assertNull(parsed.error)
        assertNull(parsed.phantomKillerExempt)
        assertTrue(parsed.kernelWakelockHeld)
        assertEquals("claude", parsed.activeTurnChannels)
        // Base ignoringBatteryOptimizations = true merges into dozeWhitelisted
        assertTrue(parsed.dozeWhitelisted)
        // With liveCount == 0, guardRunning + dozeWhitelisted counts as fully hardened
        assertTrue(parsed.chrootFullyHardened)
    }

    @Test
    fun parseChrootKeepAliveStatusReportsInvalidOutputGracefully() {
        val base = KeepAliveDiagnostics(mode = RUNTIME_MODE_ROOT)
        val noJson = parseChrootKeepAliveStatus("su: permission denied", base)
        assertEquals("保活状态输出无效", noJson.error)
        assertFalse(noJson.chrootFullyHardened)

        val brokenJson = parseChrootKeepAliveStatus("{not valid json}", base)
        assertEquals("保活状态 JSON 解析失败", brokenJson.error)
    }

    @Test
    fun chrootAndProotHardenedFlagsReflectActualReadiness() {
        val unescapedChroot = KeepAliveDiagnostics(
            mode = RUNTIME_MODE_ROOT,
            guardRunning = true,
            dozeWhitelisted = true,
            liveCount = 1,
            cgroupEscaped = false,
            oomProtected = true,
        )
        assertFalse(unescapedChroot.chrootFullyHardened)

        val noGuardChroot = KeepAliveDiagnostics(
            mode = RUNTIME_MODE_ROOT,
            guardRunning = false,
            dozeWhitelisted = true,
            liveCount = 1,
            cgroupEscaped = true,
            oomProtected = true,
        )
        assertFalse(noGuardChroot.chrootFullyHardened)

        val prootReady = KeepAliveDiagnostics(
            mode = RUNTIME_MODE_PROOT,
            ignoringBatteryOptimizations = true,
            backgroundRestricted = false,
        )
        assertTrue(prootReady.prootHardened)

        val prootRestricted = prootReady.copy(backgroundRestricted = true)
        assertFalse(prootRestricted.prootHardened)
    }

    @Test
    fun adbShellBoostCommandContainsAppScopedDozeAndAppOpsWithoutGlobalDeviceConfig() {
        val cmd = RuntimeKeepAliveManager.adbShellBoostCommand("com.galiais.agent")
        assertTrue(cmd.contains("dumpsys deviceidle whitelist +com.galiais.agent"))
        assertTrue(cmd.contains("cmd appops set com.galiais.agent RUN_IN_BACKGROUND allow"))
        assertTrue(cmd.contains("cmd appops set com.galiais.agent RUN_ANY_IN_BACKGROUND allow"))
        assertTrue(cmd.contains("cmd appops set com.galiais.agent WAKE_LOCK allow"))
        assertFalse(cmd.contains("max_phantom_processes"))
        assertFalse(cmd.contains("settings_enable_monitor_phantom_procs"))
    }

    @Test
    fun settingsSearchFindsRuntimeKeepAliveKeywords() {
        for (keyword in listOf("保活", "低耗能", "熄屏", "幻影进程", "cgroup", "Doze")) {
            val hits = searchSettingsDestinations(keyword)
            assertTrue("Expected settings/runtime for keyword=$keyword", hits.any { it.route == "settings/runtime" })
        }
    }

    @Test
    fun parseShizukuSentinelExitCodeHandlesValidAndNoiseLines() {
        val marker = "__SOLBRAID_SHIZUKU_END_abc123__"
        assertEquals(0, parseShizukuSentinelExitCode("$marker:0", marker))
        assertEquals(127, parseShizukuSentinelExitCode("$marker:127  ", marker))
        assertEquals(1, parseShizukuSentinelExitCode("$marker:bad", marker))
        assertNull(parseShizukuSentinelExitCode("normal stdout line", marker))
        assertNull(parseShizukuSentinelExitCode("prefix $marker:0", marker))
    }

    @Test
    fun runtimeServiceStopIfRunningAndRpcTimeoutContractsAreSafe() {
        // When no VmRuntimeService instance is running, requestStopIfRunning must safely return false without crashing
        assertFalse(VmRuntimeService.requestStopIfRunning())
        assertFalse(VmRuntimeService.requestStartIfRunning())
        assertFalse(VmRuntimeService.requestExitStandbyIfRunning())
        // CliRpcConnection.NO_TIMEOUT_MS must be 0L so long-running toolchain installs never violate MAX_TIMEOUT_MS
        assertEquals(0L, CliRpcConnection.NO_TIMEOUT_MS)
    }

    @Test
    fun parseChrootKeepAliveStatusParsesSystemModuleTelemetryAndStandbySnapshot() {
        val raw = """{"guardRunning":false,"modulesDirAvailable":true,"systemModuleInstalled":true,"systemModulePendingRemove":false,"systemModuleMode":"privapp","systemWhitelistMounted":true,"liveCount":0,"channels":[]}"""
        val base = KeepAliveDiagnostics(
            mode = RUNTIME_MODE_ROOT,
            rootAvailable = true,
            isSystemApp = true,
            isPersistentApp = true,
        )
        val parsed = parseChrootKeepAliveStatus(raw, base)
        assertNull(parsed.error)
        assertTrue(parsed.modulesDirAvailable)
        assertTrue(parsed.systemModuleInstalled)
        assertFalse(parsed.systemModulePendingRemove)
        assertEquals("privapp", parsed.systemModuleMode)
        assertTrue(parsed.systemWhitelistMounted)
        assertTrue(parsed.isSystemApp)
        assertTrue(parsed.isPersistentApp)

        val standby = RuntimeSnapshot(state = "standby", message = "Agent 与耗电模块已停止，随时可启动", bound = true)
        assertTrue(standby.standby)
        assertTrue(standby.idle)
        assertFalse(standby.ready)
        assertFalse(standby.busy)
    }
}
