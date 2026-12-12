package com.galiais.agent.acceptance

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.ExifInterface
import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.galiais.agent.ui.ThemeBackdropStore
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class BackdropImportAcceptanceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val directory = File(context.cacheDir, "exports/backdrop-test-" + System.nanoTime()).apply { mkdirs() }
    private val imported = mutableListOf<String>()

    @After fun clean() {
        runBlocking { imported.forEach { ThemeBackdropStore.deleteCustom(context, it) } }
        directory.deleteRecursively()
    }

    private suspend fun load(file: File): File {
        val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
        val saved = ThemeBackdropStore.importFromUri(context, uri)
        imported += saved
        return requireNotNull(ThemeBackdropStore.resolveCustomFile(context, saved)).also { assertTrue(it.isFile) }
    }

    @Test fun contentUriAppliesJpegOrientationBeforeScaling() = runBlocking {
        val file = File(directory, "rotated.jpg")
        val source = Bitmap.createBitmap(1920, 960, Bitmap.Config.ARGB_8888)
        source.eraseColor(Color.BLUE)
        file.outputStream().use { assertTrue(source.compress(Bitmap.CompressFormat.JPEG, 95, it)) }
        source.recycle()
        ExifInterface(file.path).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
            saveAttributes()
        }
        val saved = load(file)
        assertEquals("jpg", saved.extension)
        val decoded = requireNotNull(BitmapFactory.decodeFile(saved.path))
        try {
            assertEquals(720, decoded.width)
            assertEquals(1440, decoded.height)
            assertTrue(Color.blue(decoded.getPixel(12, 12)) > 235)
        } finally {
            decoded.recycle()
        }
    }

    @Test fun transparentPngAndFailedReplacement() = runBlocking {
        val file = File(directory, "transparent.png")
        val source = Bitmap.createBitmap(64, 32, Bitmap.Config.ARGB_8888)
        source.eraseColor(0x4000ff00)
        file.outputStream().use { assertTrue(source.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        source.recycle()
        val saved = load(file)
        assertEquals("png", saved.extension)
        val decoded = requireNotNull(BitmapFactory.decodeFile(saved.path))
        try {
            assertEquals(64, decoded.width)
            assertEquals(32, decoded.height)
            assertEquals(64, Color.alpha(decoded.getPixel(0, 0)))
        } finally {
            decoded.recycle()
        }
        val previous = saved.readBytes()
        val invalid = File(directory, "invalid.jpg").apply { writeText("damaged image") }
        assertTrue(runCatching { load(invalid) }.isFailure)
        assertArrayEquals(previous, saved.readBytes())
        assertEquals(1, imported.size)
    }
}
