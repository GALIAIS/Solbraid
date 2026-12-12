package com.galiais.agent

import com.galiais.agent.engine.mobile.ApkInstallCheckStatus
import com.galiais.agent.engine.mobile.ApkPackageManager
import com.galiais.agent.engine.mobile.DevFloatingToolsController
import com.galiais.agent.ui.CustomSyntaxLoader
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ApkAndSyntaxProTest {
    @get:Rule val temp = TemporaryFolder()

    private fun archive(name: String, vararg entries: Pair<String, String>): File =
        File(temp.root, name).apply {
            ZipOutputStream(outputStream()).use { zip ->
                for ((path, value) in entries) {
                    zip.putNextEntry(ZipEntry(path))
                    zip.write(value.toByteArray())
                    zip.closeEntry()
                }
            }
        }

    @Test fun inspectApksAndApkmWithNestedEntries() {
        for (extension in listOf("apks", "apkm")) {
            val file = archive("split.$extension", "splits/base.apk" to "base", "splits/config.en.apk" to "split",
                "Android/obb/dev.sample/main.1.dev.sample.obb" to "data")
            val bytes = file.readBytes()
            val result = ApkPackageManager.inspectBundleArchive(file)
            assertEquals(extension, result.format)
            assertEquals(listOf("splits/base.apk", "splits/config.en.apk"), result.apkEntryNames)
            assertEquals("Android/obb/dev.sample/main.1.dev.sample.obb", result.obbEntries.single().second)
            assertNull(result.packageName)
            assertArrayEquals(bytes, file.readBytes())
        }
    }

    @Test fun inspectXapkManifestAndExpansionMapping() {
        val target = "Android/obb/com.example/main.12.com.example.obb"
        val metadata = """{"package_name":"com.example","version_name":"1.2","version_code":"4294967312","name":"Example",
            "expansions":[{"file":"expansion/main.obb","install_location":"EXTERNAL_STORAGE","install_path":"$target"}]}"""
        val result = ApkPackageManager.inspectBundleArchive(archive("app.xapk", "manifest.json" to metadata,
            "com.example.apk" to "app", "config.en.apk" to "en", "expansion/main.obb" to "obb"))
        assertEquals("com.example", result.packageName)
        assertEquals("Example", result.label)
        assertEquals(4294967312L, result.versionCode)
        assertEquals("1.2", result.versionName)
        assertEquals(listOf("expansion/main.obb" to target), result.obbEntries)
    }

    @Test fun rejectsZipSlipEvenInIgnoredArchiveEntries() {
        for (bad in listOf("../evil", "a/../evil", "/outside", "a\\..\\evil", "C:/evil", "../")) {
            val file = archive("bad.apks", "base.apk" to "x", bad to "")
            assertThrows(IllegalArgumentException::class.java) { ApkPackageManager.inspectBundleArchive(file) }
        }
    }

    @Test fun rejectsManifestTraversalAndMissingApks() {
        val meta = """{"expansions":[{"file":"data.obb","install_path":"Android/obb/dev.sample/../evil.obb"}]}"""
        val bad = archive("bad.xapk", "base.apk" to "x", "manifest.json" to meta, "data.obb" to "data")
        assertThrows(IllegalArgumentException::class.java) { ApkPackageManager.inspectBundleArchive(bad) }
        assertThrows(IllegalArgumentException::class.java) { ApkPackageManager.inspectBundleArchive(archive("empty.apks")) }
    }

    @Test fun evaluatesInstallConflictsAndPreservesMetadata() {
        fun check(version: Long = 5, signer: String? = "AB", sdk: Int = 28) = ApkPackageManager.evaluatePrecheck(
            "dev.sample", version, signer, sdk, 35, 5, "ab", "Sample", "1.5", "1.4", 3, 1)
        val ok = check()
        assertEquals(ApkInstallCheckStatus.OK, ok.status)
        assertEquals(3, ok.splitCount)
        assertEquals(1, ok.obbCount)
        assertEquals("1.5", ok.candidateVersionName)
        assertEquals("1.4", ok.installedVersionName)
        assertEquals(ApkInstallCheckStatus.SIGNATURE_MISMATCH, check(signer = "FF").status)
        assertEquals(ApkInstallCheckStatus.DOWNGRADE, check(4).status)
        assertEquals(ApkInstallCheckStatus.UNSIGNED, check(signer = null).status)
        assertEquals(ApkInstallCheckStatus.SDK_INCOMPATIBLE, check(sdk = 36).status)
        assertEquals(ApkInstallCheckStatus.PARSE_ERROR, ApkPackageManager.evaluatePrecheck(null, null, null, 0, 35).status)
        assertEquals(ApkInstallCheckStatus.OK, ApkPackageManager.evaluatePrecheck("dev.sample", 7, "FF", 35, 35).status)
    }

    @Test fun parsesResumedActivitiesAcrossAndroidVersions() {
        val record = "ActivityRecord{81ac u10 com.example/.HomeActivity t37}"
        for (line in listOf("mResumedActivity: $record", "mResumedActivity=$record", "topResumedActivity=$record",
            "ResumedActivity: $record", "mTopResumedActivity: $record", "Resumed: $record")) {
            val result = requireNotNull(DevFloatingToolsController.parseResumedActivityOutput(line))
            assertEquals("com.example", result.packageName)
            assertEquals("com.example.HomeActivity", result.activityName)
            assertTrue(result.timestampMs > 0)
        }
        val focused = DevFloatingToolsController.parseResumedActivityOutput(
            "mResumedActivity=$record\ntopResumedActivity=ActivityRecord{a9 u0 other.app/dev.ui.Home t23}")
        assertEquals("dev.ui.Home", focused?.activityName)
        assertNull(DevFloatingToolsController.parseResumedActivityOutput("mLastPausedActivity=$record\ntopResumedActivity=null"))
    }

    @Test fun selectsDeepestEnclosingXmlNodeIncludingEqualBounds() {
        val xml = """<hierarchy><node class="Parent" bounds="[0,0][80,80]"><node class="Panel" bounds="[-5,0][80,80]">
            <node class="Button" resource-id="id/go" text="A &amp; B" content-desc="Go" package="dev.sample"
                clickable="true" bounds="[10,10][60,50]"/></node><node class="Sibling" bounds="[10,10][60,50]"/>
            <node class="Invalid" bounds="[3,3][3,3]"/></node></hierarchy>"""
        val boxes = DevFloatingToolsController.parseUiHierarchyNodes(xml)
        assertEquals(4, boxes.size)
        val selected = requireNotNull(DevFloatingToolsController.deepestWidgetAt(boxes, 10, 10)).info
        assertEquals("Button", selected.className)
        assertEquals("A & B", selected.text)
        assertEquals("id/go", selected.resourceId)
        assertTrue(selected.clickable)
        assertEquals("Go", selected.contentDesc)
        assertEquals("dev.sample", selected.packageName)
        assertEquals("Panel", DevFloatingToolsController.deepestWidgetAt(boxes, 60, 50)?.info?.className)
        assertNull(DevFloatingToolsController.deepestWidgetAt(boxes, 80, 81))
    }

    @Test fun rejectsXmlDoctype() {
        assertThrows(IllegalArgumentException::class.java) {
            DevFloatingToolsController.parseUiHierarchyNodes("""<!DOCTYPE hierarchy SYSTEM "file:///missing"><hierarchy/>""")
        }
    }

    private fun grammar() = JSONObject().put("id", "studio").put("name", "Studio")
        .put("extensions", JSONArray(listOf(".ZIG"))).put("fileNames", JSONArray(listOf("Studiofile")))
        .put("lineComment", "//").put("blockCommentStart", "/*").put("blockCommentEnd", "*/")
        .put("keywords", JSONArray(listOf("let"))).put("types", JSONArray(listOf("int")))
        .put("builtins", JSONArray(listOf("print"))).put("numberRegex", """\b\d+(?:\.\d+)?\b""")
        .put("customRegexPatterns", JSONArray().put(JSONObject().put("tokenKind", "builtin").put("regex", """@[a-z]+""")))

    @Test fun savesLoadsAndResolvesUserOverride() {
        val dir = temp.newFolder("syntaxes")
        val raw = grammar().toString()
        val saved = CustomSyntaxLoader.saveUserGrammar(dir, raw)
        assertEquals(setOf("zig"), saved.extensions)
        assertEquals("/*", saved.blockCommentStart)
        assertEquals(setOf("print"), saved.builtins)
        assertEquals(listOf("builtin" to "@[a-z]+"), saved.customRegexPatterns)
        File(dir, "bad.json").writeText("{")
        val loaded = CustomSyntaxLoader.loadUserGrammars(listOf(dir, File(dir, "missing")))
        assertEquals(listOf(saved), loaded)
        assertEquals(saved, CustomSyntaxLoader.resolveGrammarForPath("src/EXAMPLE.ZIG", loaded))
        assertEquals(saved, CustomSyntaxLoader.resolveGrammarForPath("""work\Studiofile""", loaded))
        assertThrows(IllegalArgumentException::class.java) {
            CustomSyntaxLoader.saveUserGrammar(dir, grammar().put("id", "../escape").toString())
        }
        assertThrows(IllegalArgumentException::class.java) {
            CustomSyntaxLoader.saveUserGrammar(dir, grammar().put("numberRegex", "(a+)+").toString())
        }
        assertEquals(raw, File(dir, "studio.json").readText())
    }

    @Test fun rejectsEmptyInvalidAndExcessiveRegexes() {
        for (bad in listOf("", "[abc", "a*", "(a+)+", "(a|aa)*z", """\b""", "(?=abc)", """(a)\1""",
            "a+a+b", "a{99999}", "a".repeat(257))) {
            assertThrows("accepted unsafe regex $bad", RuntimeException::class.java) {
                CustomSyntaxLoader.parseGrammarJson(grammar().put("numberRegex", bad).toString())
            }
        }
        val rules = JSONArray().put(JSONObject().put("tokenKind", "type").put("regex", "(a?)*"))
        assertThrows(RuntimeException::class.java) {
            CustomSyntaxLoader.parseGrammarJson(grammar().put("customRegexPatterns", rules).toString())
        }
    }

    @Test fun resolvesAllTenBuiltInGrammars() {
        val mappings = mapOf("smali" to "smali", "zig" to "zig", "nix" to "nix", "glsl" to "glsl", "hlsl" to "hlsl",
            "dts" to "dts", "tsv" to "csv", "lrc" to "lyrics", "tex" to "latex", "patch" to "diff")
        for ((ext, id) in mappings) {
            val found = requireNotNull(CustomSyntaxLoader.resolveGrammarForPath("dir.with.dots/Main." + ext.uppercase()))
            assertEquals(id, found.id)
            found.customRegexPatterns.forEach { Regex(it.second) }
        }
        assertNull(CustomSyntaxLoader.resolveGrammarForPath("dir.zig/README"))
    }

    @Test fun syntaxHighlightAndTextCodecIntegrateProFormats() {
        assertEquals("zig", com.galiais.agent.ui.SyntaxHighlight.languageFromPath("/tmp/main.zig"))
        assertEquals("smali", com.galiais.agent.ui.SyntaxHighlight.languageFromPath("/tmp/Foo.smali"))
        val styled = com.galiais.agent.ui.SyntaxHighlight.highlight("pub fn main() void {\n // hi\n const x: u32 = 42;\n}", "zig")
        assertTrue(styled.spanStyles.size >= 4)
        assertEquals(com.galiais.agent.engine.fs.ViewerCategory.APK, com.galiais.agent.engine.fs.TextCodec.classifyFile("bundle.apks", ByteArray(0)))
        assertEquals(com.galiais.agent.engine.fs.ViewerCategory.APK, com.galiais.agent.engine.fs.TextCodec.classifyFile("game.xapk", ByteArray(0)))
        assertEquals(com.galiais.agent.engine.fs.ViewerCategory.APK, com.galiais.agent.engine.fs.TextCodec.classifyFile("split.apkm", ByteArray(0)))
        assertEquals(com.galiais.agent.engine.fs.ViewerCategory.ARCHIVE, com.galiais.agent.engine.fs.TextCodec.classifyFile("data.tar.zst", ByteArray(0)))
    }
}
