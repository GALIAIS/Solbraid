package com.galiais.agent

import com.galiais.agent.engine.ThemeConfig
import com.galiais.agent.ui.BackdropFiles
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors

class BackdropFilesTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun targetSizeNeverUpscalesOrRoundsToZero() {
        assertEquals(640 to 480, BackdropFiles.targetSize(640, 480))
        assertEquals(1 to 1, BackdropFiles.targetSize(1, 1))
        assertEquals(1440 to 1080, BackdropFiles.targetSize(8192, 6144))
        assertEquals(1080 to 1440, BackdropFiles.targetSize(6144, 8192))
        assertEquals(1440 to 1, BackdropFiles.targetSize(Int.MAX_VALUE, 1))
        assertEquals(1 to 1440, BackdropFiles.targetSize(1, Int.MAX_VALUE))
        assertThrows(IllegalArgumentException::class.java) { BackdropFiles.targetSize(0, 42) }
        assertThrows(IllegalArgumentException::class.java) { BackdropFiles.targetSize(25, -1) }
    }

    @Test fun writesAreAtomicUniqueAndRoundTripThroughThemeSettings() {
        val dir = File(temp.root, "theme_backdrops")
        for (alpha in listOf(false, true)) {
            val bytes = byteArrayOf(10, 20, 30)
            val name = BackdropFiles.save(dir, alpha) { out ->
                out.write(bytes)
                assertEquals(1, dir.listFiles()!!.count { it.name.endsWith(".tmp") })
                assertEquals(if (alpha) 1 else 0, dir.listFiles()!!.count { !it.name.endsWith(".tmp") })
                true
            }
            assertTrue(name.endsWith(if (alpha) ".png" else ".jpg"))
            val config = ThemeConfig(backdropArt = ThemeConfig.BACKDROP_CUSTOM, customBackdropPath = name)
            val restored = ThemeConfig.fromJson(config.toJson().toString())
            assertEquals(name, restored.customBackdropPath)
            assertArrayEquals(bytes, BackdropFiles.resolve(dir, restored.customBackdropPath)!!.readBytes())
        }
        assertEquals(2, dir.listFiles()!!.size)
    }

    @Test fun savedJpegAndPngCanBeDecodedAfterClosingTheWriter() {
        for (alpha in listOf(false, true)) {
            val image = BufferedImage(240, 120, if (alpha) BufferedImage.TYPE_INT_ARGB else BufferedImage.TYPE_INT_RGB)
            val color = if (alpha) 0x40a06020 else 0xffa06020.toInt()
            for (y in 0 until image.height) for (x in 0 until image.width) image.setRGB(x, y, color)
            val name = BackdropFiles.save(temp.root, alpha) { out ->
                ImageIO.write(image, if (alpha) "png" else "jpeg", out)
            }
            val restored = ImageIO.read(File(temp.root, name))
            assertEquals(240, restored.width)
            assertEquals(120, restored.height)
            assertEquals(alpha, restored.colorModel.hasAlpha())
            if (alpha) assertEquals(color, restored.getRGB(10, 10))
        }
    }

    @Test fun failedEmptyOrCancelledEncodingLeavesThePreviousFileAlone() {
        val prior = temp.newFile("custom_123.jpg").apply { writeText("previous") }
        assertThrows(IOException::class.java) { BackdropFiles.save(temp.root, true) { it.write(1); false } }
        assertThrows(IOException::class.java) { BackdropFiles.save(temp.root, false) { true } }
        assertThrows(IOException::class.java) { BackdropFiles.save(temp.root, false) { throw IOException("no space") } }
        assertThrows(CancellationException::class.java) {
            BackdropFiles.save(temp.root, true) { it.write(42); throw CancellationException() }
        }
        assertThrows(IOException::class.java) { BackdropFiles.save(prior, true) { it.write(88); true } }
        assertEquals(listOf(prior), temp.root.listFiles()!!.toList())
        assertEquals("previous", prior.readText())
    }

    @Test fun concurrentWritesDoNotShareAStagingFileOrOverwriteEachOther() {
        val pool = Executors.newFixedThreadPool(4)
        try {
            val tasks = (0 until 16).map { index ->
                pool.submit<String> { BackdropFiles.save(temp.root, index % 2 == 0) { it.write(index); true } }
            }
            val names = tasks.map { it.get() }
            assertEquals(16, names.distinct().size)
            names.forEachIndexed { index, name ->
                assertArrayEquals(byteArrayOf(index.toByte()), File(temp.root, name).readBytes())
            }
            assertEquals(16, temp.root.listFiles()!!.size)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun cleanupKeepsCurrentFavoritesAndEightMostRecentOrphansOfEitherFormat() {
        val names = (0..12).map { index ->
            val name = if (index % 2 == 0) "custom_$index.jpg"
                else BackdropFiles.save(temp.root, true) { it.write(42); true }
            File(temp.root, name).apply {
                writeText("image")
                assertTrue(setLastModified(10_000L * (index + 1)))
            }
            name
        }
        val others = listOf("my.jpg", "custom_other.png", "custom_49.jpg.tmp", "custom_1.gif")
        others.forEach { temp.newFile(it) }
        val removed = mutableSetOf<String>()
        BackdropFiles.prune(temp.root, names.take(2).toSet()) { removed += it }
        assertEquals(names.subList(2, 5).toSet(), removed)
        assertEquals((names.take(2) + names.takeLast(8) + others).toSet(), temp.root.list()!!.toSet())
    }

    @Test fun resolutionRejectsTraversalAndSymlinkEscapes() {
        val dir = temp.newFolder("images")
        val outside = temp.newFile("other.jpg")
        Files.createSymbolicLink(File(dir, "custom_123.jpg").toPath(), outside.toPath())
        for (name in listOf("../other.jpg", "a/b.jpg", "..", "", outside.absolutePath, "custom_123.jpg")) {
            assertNull(BackdropFiles.resolve(dir, name))
        }
        assertEquals(File(dir, "custom_456.jpg"), BackdropFiles.resolve(dir, "custom_456.jpg"))
    }
}
