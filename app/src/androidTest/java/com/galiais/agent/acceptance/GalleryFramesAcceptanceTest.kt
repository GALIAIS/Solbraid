package com.galiais.agent.acceptance

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class GalleryFramesAcceptanceTest {
    @Test fun recordWindowFramesDuringRealCatalogScroll() {
        val reducedMotion = InstrumentationRegistry.getArguments().getString("reducedMotion") != "false"
        CatalogFrameProbe(InstrumentationRegistry.getInstrumentation()) { file, data ->
            DeviceEvidence.write(file, data, "text/tab-separated-values")
        }.run(reducedMotion)
    }
}
