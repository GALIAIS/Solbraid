package com.galiais.agent

import com.galiais.agent.engine.fs.FileNode
import com.galiais.agent.engine.fs.FileScope
import com.galiais.agent.ui.fileRevealListIndex
import com.galiais.agent.ui.parseFileLinkTarget
import com.galiais.agent.ui.resolveChatFileLink
import org.junit.Assert.*
import org.junit.Test

class ChatFileLinksTest {
    @Test
    fun linksFromAllAgentsResolveToTheirDirectoryAndOptionalLine() {
        val cases = listOf(
            "/home/agent/project/src/main.kt:12" to "/home/agent/project/src/main.kt",
            "src/main.kt#L12-L24" to "/home/agent/project/src/main.kt",
            "./src/../src/main.kt:12:3" to "/home/agent/project/src/main.kt",
            "file://localhost/home/agent/project/src/main.kt#L12" to "/home/agent/project/src/main.kt",
            "file:///home/agent/project/%E6%96%87%E6%A1%A3%20a+b.md#L12" to "/home/agent/project/文档 a+b.md",
        )
        for ((url, expected) in cases) {
            val parsed = requireNotNull(parseFileLinkTarget(url))
            val target = resolveChatFileLink(parsed.first, parsed.second, "/home/agent/project")
            assertEquals(expected, target.ref.path)
            assertEquals(expected.substringBeforeLast('/'), target.ref.parentPath)
            assertEquals(12, target.line)
            assertEquals(FileScope.LINUX_WORKSPACE, target.ref.scope)
        }
    }

    @Test
    fun encodedFilenameCharactersAreNotMistakenForLineOrQuerySyntax() {
        assertEquals("a+b.md" to null, parseFileLinkTarget("a+b.md"))
        assertEquals("a#b:12.md" to null, parseFileLinkTarget("a%23b%3A12.md"))
        assertEquals("a:12" to null, parseFileLinkTarget("a%3A12"))
        assertEquals("README.md" to null, parseFileLinkTarget("README.md"))
        assertEquals(FileScope.ANDROID_STORAGE, resolveChatFileLink("/sdcard/Download/test.pdf", null, "/home/agent").ref.scope)
    }

    @Test
    fun webAnchorsRemoteAuthoritiesAndMalformedDestinationsAreNotLocalFiles() {
        for (url in listOf("https://example.com/file.kt:12", "mailto:me@example.com", "javascript:alert(1)",
            "file://other-host/etc/passwd", "//example.com/path", "#L12", "", "/tmp/%00bad", "/tmp/bad%", "?query")) {
            assertNull(url, parseFileLinkTarget(url))
        }
    }

    @Test
    fun fileListScrollAccountsForBothSectionHeaders() {
        fun node(name: String, directory: Boolean) = FileNode(FileScope.LINUX_WORKSPACE, "/project/$name", name, directory)
        val dirs = listOf(node("src", true), node("tests", true))
        val files = listOf(node("a.md", false), node("b.md", false))
        assertEquals(1, fileRevealListIndex(dirs, files, "/project/src"))
        assertEquals(5, fileRevealListIndex(dirs, files, "/project/b.md"))
        assertEquals(1, fileRevealListIndex(emptyList(), files, "/project/b.md"))
        assertEquals(0, fileRevealListIndex(dirs, emptyList(), "/project/src"))
        assertEquals(-1, fileRevealListIndex(dirs, files, "/project/missing"))
    }
}
