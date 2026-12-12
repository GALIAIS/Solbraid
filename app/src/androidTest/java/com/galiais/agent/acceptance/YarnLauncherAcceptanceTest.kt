package com.galiais.agent.acceptance

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.AdaptiveIconDrawable
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.galiais.agent.R
import com.galiais.agent.engine.AppSettings
import com.galiais.agent.engine.ThemeConfig
import com.galiais.agent.engine.ThemePresetCatalog
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class YarnLauncherAcceptanceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun firstRunUpgradeAndResetUseIsolatedPreferences() {
        val file = "yarn-test-" + System.nanoTime()
        val isolated = object : ContextWrapper(context) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                baseContext.getSharedPreferences(file, Context.MODE_PRIVATE)
        }
        try {
            val fresh = AppSettings(isolated)
            assertEquals(ThemeConfig.DEFAULT, fresh.state.value.theme)
            val saved = ThemePresetCatalog.PRESETS.first { it.id == "amethyst_dark" }.config.copy(
                mode = "dark", backdropArt = ThemeConfig.BACKDROP_CUSTOM, customBackdropPath = "custom_456.jpg",
            )
            fresh.updateTheme { saved }
            val slot = fresh.saveCustomTheme("测试外观", saved)
            val upgrade = AppSettings(isolated)
            assertEquals(saved, upgrade.state.value.theme)
            upgrade.resetTheme()
            val reset = AppSettings(isolated).state.value
            assertEquals(ThemeConfig.DEFAULT.copy(customBackdropPath = saved.customBackdropPath), reset.theme)
            assertEquals(ThemeConfig.YARN_CAT, ThemePresetCatalog.matchPreset(reset.theme)?.id)
            assertEquals(listOf(slot), reset.customThemes)
        } finally {
            context.deleteSharedPreferences(file)
        }
    }

    @Test fun androidLoadsAndDrawsBothLauncherShapes() {
        for (resource in listOf(R.mipmap.ic_launcher, R.mipmap.ic_launcher_round)) {
            val icon = context.getDrawable(resource) as AdaptiveIconDrawable
            val image = Bitmap.createBitmap(192, 192, Bitmap.Config.ARGB_8888)
            try {
                icon.setBounds(0, 0, 192, 192)
                icon.draw(Canvas(image))
                val pixels = IntArray(192 * 192)
                image.getPixels(pixels, 0, 192, 0, 0, 192, 192)
                assertTrue(pixels.any { it == 0xFF362D2A.toInt() })
                assertTrue(pixels.any { it == 0xFFFFBD55.toInt() })
                assertTrue(pixels.any { it == 0xFFFFFAF1.toInt() })
                if (Build.VERSION.SDK_INT >= 33) assertNotNull(icon.monochrome)
            } finally {
                image.recycle()
            }
        }
    }
}
