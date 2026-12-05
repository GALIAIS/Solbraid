package com.galiais.agent.ui

import com.galiais.agent.engine.fs.FileNode
import com.galiais.agent.engine.fs.FileRef
import com.galiais.agent.engine.fs.FileScope
import com.galiais.agent.engine.fs.normalizeVfsPath
import java.net.URLDecoder

private val FILE_LINK_LINE_SUFFIX_RE = Regex(":([1-9][0-9]*)(?::[1-9][0-9]*)?(?:-[1-9][0-9]*(?::[1-9][0-9]*)?)?$")
private val FILE_LINK_SCHEME_RE = Regex("^[A-Za-z][A-Za-z0-9+.-]*:")
private val FILE_LINK_LINE_NUM_RE = Regex("^(?:L)?([1-9][0-9]*)(?:$|[-:,])", RegexOption.IGNORE_CASE)

@androidx.compose.runtime.Immutable
data class FileRevealRequest(val ref: FileRef, val line: Int? = null)

/** Markdown destinations can be local URIs, absolute paths or project-relative paths. */
internal fun parseFileLinkTarget(url: String): Pair<String, String?>? {
    val trimmed = url.trim().removeSurrounding("<", ">")
    val destination = when {
        trimmed.startsWith("file://localhost/", ignoreCase = true) -> trimmed.substring("file://localhost".length)
        trimmed.startsWith("file:///", ignoreCase = true) -> trimmed.substring("file://".length)
        trimmed.startsWith("file:/", ignoreCase = true) && !trimmed.startsWith("file://", ignoreCase = true) -> trimmed.substring(5)
        trimmed.startsWith("file:", ignoreCase = true) || trimmed.startsWith("//") -> return null
        else -> trimmed
    }
    val hash = destination.indexOf('#')
    val rawPath = if (hash >= 0) destination.substring(0, hash) else destination
    val fragment = if (hash >= 0) destination.substring(hash + 1).takeIf { it.isNotBlank() } else null
    val lineSuffix = FILE_LINK_LINE_SUFFIX_RE.find(rawPath)
    val pathPart = if (lineSuffix != null) rawPath.substring(0, lineSuffix.range.first) else rawPath
    if (pathPart.isBlank() || pathPart.startsWith('?') || FILE_LINK_SCHEME_RE.containsMatchIn(pathPart)) return null
    // URLDecoder implements form encoding; '+' in a file name is a literal plus.
    val decoded = runCatching { URLDecoder.decode(pathPart.replace("+", "%2B"), "UTF-8") }.getOrNull() ?: return null
    if (decoded.any { it == '\u0000' || it == '\n' || it == '\r' } || decoded.startsWith("//")) return null
    return decoded to (fragment ?: lineSuffix?.groupValues?.get(1)?.let { "L$it" })
}

internal fun resolveChatFileLink(path: String, lineSpec: String?, cwd: String): FileRevealRequest {
    val absolute = normalizeVfsPath(when {
        path == "~" -> "/home/agent"
        path.startsWith("~/") -> "/home/agent/" + path.removePrefix("~/")
        path.startsWith('/') -> path
        else -> cwd.trimEnd('/') + "/" + path
    })
    val scope = if (absolute == "/sdcard" || absolute.startsWith("/sdcard/") || absolute == "/storage" || absolute.startsWith("/storage/")) {
        FileScope.ANDROID_STORAGE
    } else FileScope.LINUX_WORKSPACE
    val line = FILE_LINK_LINE_NUM_RE
        .find(lineSpec.orEmpty())?.groupValues?.get(1)?.toIntOrNull()
    return FileRevealRequest(FileRef(scope, absolute), line)
}

/** List mode inserts section headers when both directories and files are present. */
internal fun fileRevealListIndex(directories: List<FileNode>, files: List<FileNode>, path: String): Int {
    val headers = if (directories.isNotEmpty() && files.isNotEmpty()) 1 else 0
    val directoryIndex = directories.indexOfFirst { it.path == path }
    if (directoryIndex >= 0) return directoryIndex + headers
    val fileIndex = files.indexOfFirst { it.path == path }
    return if (fileIndex < 0) -1 else directories.size + fileIndex + headers * 2
}
