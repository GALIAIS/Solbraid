package com.galiais.agent.engine.fs

import java.io.File
import java.io.IOException
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

data class ZipVerifyResult(val ok: Boolean, val entriesChecked: Int, val failedEntries: List<String>, val elapsedMs: Long)

object ArchiveExtras {
    fun verifyZipIntegrity(zipFile: File): ZipVerifyResult {
        val start = System.nanoTime()
        var checked = 0
        val failed = mutableListOf<String>()
        val buffer = ByteArray(65536)
        try {
            ZipFile(zipFile).use { zip ->
                for (entry in zip.entries()) {
                    checked++
                    try {
                        val crc = CRC32()
                        var size = 0L
                        zip.getInputStream(entry).use { input ->
                            while (true) {
                                val n = input.read(buffer)
                                if (n < 0) break
                                crc.update(buffer, 0, n)
                                size += n
                            }
                        }
                        if (size != entry.size || crc.value != entry.crc) failed += entry.name
                    } catch (_: IOException) {
                        failed += entry.name
                    }
                }
            }
        } catch (_: IOException) {
            failed += zipFile.name
        }
        return ZipVerifyResult(failed.isEmpty(), checked, failed, (System.nanoTime() - start) / 1_000_000)
    }

    @Synchronized
    fun updateZipEntry(zipFile: File, entryPath: String, newBytes: ByteArray): Boolean {
        require(ArchiveEngine.normalizeEntryPath(entryPath) == entryPath)
        writeFsAtomically(zipFile) { stage ->
            ZipFile(zipFile).use { zip ->
                ZipOutputStream(stage.outputStream().buffered()).use { out ->
                    zip.comment?.let(out::setComment)
                    var replaced = false
                    for (entry in zip.entries()) {
                        val replace = entry.name == entryPath
                        val copy = ZipEntry(entry.name).apply {
                            method = entry.method
                            time = entry.time
                            comment = entry.comment
                            if (method == ZipEntry.STORED) {
                                size = if (replace) newBytes.size.toLong() else entry.size
                                crc = if (replace) CRC32().apply { update(newBytes) }.value else entry.crc
                            }
                        }
                        out.putNextEntry(copy)
                        if (replace) out.write(newBytes) else zip.getInputStream(entry).use { it.copyTo(out) }
                        out.closeEntry()
                        replaced = replaced || replace
                    }
                    if (!replaced) {
                        out.putNextEntry(ZipEntry(entryPath))
                        out.write(newBytes)
                        out.closeEntry()
                    }
                }
            }
        }
        return true
    }

    private val formats = mapOf("tar.gz" to "tar.gz", "tgz" to "tar.gz", "tar.bz2" to "tar.bz2",
        "tbz2" to "tar.bz2", "tar.xz" to "tar.xz", "txz" to "tar.xz", "tar.zst" to "tar.zst",
        "tzst" to "tar.zst", "zst" to "zst", "tar" to "tar", "7z" to "7z", "rar" to "rar",
        "zip" to "zip", "apk" to "zip", "jar" to "zip")

    fun detectArchiveFormat(fileName: String): String? =
        formats.entries.firstOrNull { fileName.endsWith("." + it.key, ignoreCase = true) }?.value

    fun extractMultiFormatWithCommand(archiveFile: File, destDir: File, password: String? = null,
                                      shellRunner: (List<String>) -> Pair<Int, String>): Pair<Int, String> {
        require(archiveFile.isFile)
        val format = requireNotNull(detectArchiveFormat(archiveFile.name)) { "Unknown archive format" }
        check(destDir.isDirectory || destDir.mkdirs())
        val source = archiveFile.absolutePath
        val dest = destDir.absolutePath
        val args = when (format) {
            "tar", "tar.gz", "tar.bz2", "tar.xz", "tar.zst" -> listOf("tar", "-xf", source, "-C", dest)
            "zst" -> listOf("zstd", "-d", "-o", File(dest, archiveFile.name.dropLast(4)).absolutePath, "--", source)
            else -> listOf("7z", "x", "-y", "-o$dest", "-p${password.orEmpty()}", "--", source)
        }
        return shellRunner(args)
    }

    fun tryExtractWithVault(archiveFile: File, destDir: File, vault: PasswordVault,
                            shellRunner: (List<String>) -> Pair<Int, String>): Pair<Int, String> {
        val passwords = if (detectArchiveFormat(archiveFile.name) in setOf("zip", "7z", "rar"))
            vault.passwords.value else emptyList()
        var result = 1 to "Extraction failed"
        for (pw in passwords + listOf(null)) {
            result = extractMultiFormatWithCommand(archiveFile, destDir, pw, shellRunner)
            if (result.first == 0) {
                if (pw != null) vault.recordMatch(pw)
                return result
            }
        }
        return result
    }
}
