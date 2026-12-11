package io.github.originos.globalicons

import io.github.originos.globalicons.render.RenderDecision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class DarkModeFlagsTest {

    @Test
    fun featureConstantsMatchOriginOsFrameworkBitmask() {
        assertEquals(0x1, RenderDecision.FEATURE_CUT_RADIUS)
        assertEquals(0x2, RenderDecision.FEATURE_CUT_MARGINS)
        assertEquals(0x4, RenderDecision.FEATURE_DIM_ICON)
        assertEquals(0x10, RenderDecision.FEATURE_SKIP_DARK_PREPROCESS)
    }

    @Test
    fun sanitizeDarkFeaturesClearsDimIconAndSetsSkipDarkPreprocess() {
        val rawWithDim = RenderDecision.FEATURE_CUT_RADIUS or
            RenderDecision.FEATURE_CUT_MARGINS or
            RenderDecision.FEATURE_DIM_ICON

        val sanitized = RenderDecision.sanitizeDarkFeatures(rawWithDim)

        assertEquals(0, sanitized and RenderDecision.FEATURE_DIM_ICON)
        assertNotEquals(0, sanitized and RenderDecision.FEATURE_SKIP_DARK_PREPROCESS)
        assertNotEquals(0, sanitized and RenderDecision.FEATURE_CUT_RADIUS)
        assertNotEquals(0, sanitized and RenderDecision.FEATURE_CUT_MARGINS)
        assertEquals(0x13, sanitized)
    }

    @Test
    fun sanitizeDarkFeaturesPreservesUnrelatedBitsWhenDimAbsent() {
        val raw = RenderDecision.FEATURE_CUT_RADIUS or 0x8 or 0x20
        val sanitized = RenderDecision.sanitizeDarkFeatures(raw)

        assertEquals(0x10 or 0x1 or 0x8 or 0x20, sanitized)
        assertEquals(0, sanitized and RenderDecision.FEATURE_DIM_ICON)
    }

    @Test
    fun sanitizeDarkFeaturesOnZeroSetsOnlySkipDarkPreprocess() {
        assertEquals(
            RenderDecision.FEATURE_SKIP_DARK_PREPROCESS,
            RenderDecision.sanitizeDarkFeatures(0)
        )
    }

    @Test
    fun sanitizeDarkFeaturesIsIdempotent() {
        val inputs = listOf(0, 0x1, 0x3, 0x4, 0x7, 0x14, 0x1F, -1)
        for (input in inputs) {
            val once = RenderDecision.sanitizeDarkFeatures(input)
            val twice = RenderDecision.sanitizeDarkFeatures(once)
            assertEquals("Expected idempotent sanitization for $input", once, twice)
        }
    }
}
