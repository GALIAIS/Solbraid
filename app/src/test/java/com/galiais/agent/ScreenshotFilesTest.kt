package com.galiais.agent

import com.galiais.agent.engine.mobile.withPrivateScreenshotFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission

class ScreenshotFilesTest {
    @Test fun producerReceivesAnExistingPrivateFileAndBinaryBytesRemainIntact() = runBlocking {
        val cache = Files.createTempDirectory("screenshot-test-").toFile()
        val bytes = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 13, 10, 0x1a, 10, 0, 0xff.toByte())
        var captured: File? = null
        try {
            val result = withPrivateScreenshotFile(cache) { file ->
                captured = file
                assertTrue("The app must create the file before privileged capture", file.isFile)
                assertEquals(setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE), Files.getPosixFilePermissions(file.toPath()))
                val owner = Files.getOwner(file.toPath())
                file.outputStream().use { it.write(bytes) }
                assertEquals(owner, Files.getOwner(file.toPath()))
                file.readBytes()
            }
            assertArrayEquals(bytes, result)
            assertFalse(captured!!.exists())
        } finally { cache.deleteRecursively() }
    }

    @Test fun overlappingCapturesUseSeparateFilesAndAlwaysRemoveSensitiveOutput() = runBlocking {
        val cache = Files.createTempDirectory("screenshot-test-").toFile()
        val files = mutableListOf<File>()
        try {
            for (failure in listOf(IllegalStateException("capture failed"), CancellationException("cancelled"))) {
                try {
                    withPrivateScreenshotFile(cache) { first ->
                        files += first
                        withPrivateScreenshotFile(cache) { second ->
                            files += second
                            assertNotEquals(first, second)
                            first.writeText("first")
                            second.writeText("second")
                            assertEquals("first", first.readText())
                            throw failure
                        }
                    }
                    fail("Capture failure must propagate")
                } catch (actual: Exception) { assertSame(failure, actual) }
                assertTrue(files.none { it.exists() })
            }
        } finally { cache.deleteRecursively() }
    }
}
