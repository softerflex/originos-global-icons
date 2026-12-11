package io.github.originos.globalicons

import io.github.originos.globalicons.render.MonochromeMath
import io.github.originos.globalicons.render.ScLayerRole
import io.github.originos.globalicons.render.SimpleLayerClassifier
import org.junit.Assert.assertEquals
import org.junit.Test

class SimpleLayerClassifierTest {

    private fun grid(size: Int = 64, predicate: (x: Int, y: Int) -> Boolean): ByteArray {
        return ByteArray(size * size) { idx ->
            val x = idx % size
            val y = idx / size
            if (predicate(x, y)) 255.toByte() else 0.toByte()
        }
    }

    @Test
    fun strictlyEnclosedSecondaryLayerIsClassifiedAsCutout() {
        // Simulates Calculator '=' sitting strictly inside a solid bottom-right circle,
        // or Settings center ring sitting strictly inside solid gear core.
        val mc = grid { x, y ->
            val dx = x - 32
            val dy = y - 32
            dx * dx + dy * dy <= 20 * 20
        }
        val sc = grid { x, y ->
            x in 25..39 && (y in 27..30 || y in 34..37)
        }
        assertEquals(ScLayerRole.CUTOUT, SimpleLayerClassifier.classifyScLayer(mc, sc, 64, 64))
    }

    @Test
    fun overlappingFoldThatBordersBackgroundIsTonalNotCutout() {
        // Simulates Notes diagonal ribbon: overlaps mc completely inside the N,
        // but its top-right / bottom-left diagonal edges border empty background (not enclosed).
        val mc = grid { x, y ->
            val inLeftStem = x in 14..24 && y in 14..50
            val inRightStem = x in 40..50 && y in 14..50
            val diagCenter = 19.0 + (y - 14) * (26.0 / 36.0)
            val inDiag = y in 14..50 && kotlin.math.abs(x - diagCenter) <= 5.5
            inLeftStem || inRightStem || inDiag
        }
        val sc = grid { x, y ->
            val diagCenter = 19.0 + (y - 14) * (26.0 / 36.0)
            y in 14..50 && kotlin.math.abs(x - diagCenter) <= 5.0
        }
        assertEquals(ScLayerRole.TONAL_INSET, SimpleLayerClassifier.classifyScLayer(mc, sc, 64, 64))
    }

    @Test
    fun adjacentTouchingSecondaryLayerIsClassifiedAsTonal() {
        // Simulates Themes paintbrush (bristles y=12..29 touching handle y=30..52)
        // or Gallery/Messages touching shapes.
        val mc = grid { x, y -> x in 20..44 && y in 30..52 }
        val sc = grid { x, y -> x in 20..44 && y in 12..29 }
        assertEquals(ScLayerRole.TONAL, SimpleLayerClassifier.classifyScLayer(mc, sc, 64, 64))
    }

    @Test
    fun spatiallySeparatedSecondaryLayerIsClassifiedAsSolid() {
        // Simulates Contacts head (y=12..26) & shoulders (y=34..48) separated by a clean gap,
        // or Camera outer ring & inner lens ring, or Recorder waveform & left dot.
        val mc = grid { x, y ->
            val dx = x - 32
            val dy = y - 20
            dx * dx + dy * dy <= 8 * 8
        }
        val sc = grid { x, y -> x in 18..46 && y in 36..48 }
        assertEquals(ScLayerRole.SOLID, SimpleLayerClassifier.classifyScLayer(mc, sc, 64, 64))
    }

    @Test
    fun resolveSecondaryColorProducesExactMonochromeColorsForLightAndDarkPalettes() {
        val lightBack = 0xFFEEF5FF.toInt()
        val lightFore = 0xFF435FA3.toInt()

        assertEquals(
            lightBack,
            SimpleLayerClassifier.resolveSecondaryColor(ScLayerRole.CUTOUT, lightBack, lightFore)
        )
        assertEquals(
            lightFore,
            SimpleLayerClassifier.resolveSecondaryColor(ScLayerRole.SOLID, lightBack, lightFore)
        )
        assertEquals(
            MonochromeMath.blendOverOpaque(lightBack, lightFore, SimpleLayerClassifier.TONAL_BLEND_FRACTION),
            SimpleLayerClassifier.resolveSecondaryColor(ScLayerRole.TONAL, lightBack, lightFore)
        )
        assertEquals(
            SimpleLayerClassifier.resolveSecondaryColor(ScLayerRole.TONAL, lightBack, lightFore),
            SimpleLayerClassifier.resolveSecondaryColor(ScLayerRole.TONAL_INSET, lightBack, lightFore)
        )

        val darkBack = 0xFF1E2530.toInt()
        val darkFore = 0xFFDCE6F5.toInt()
        assertEquals(
            darkBack,
            SimpleLayerClassifier.resolveSecondaryColor(ScLayerRole.CUTOUT, darkBack, darkFore)
        )
        assertEquals(
            darkFore,
            SimpleLayerClassifier.resolveSecondaryColor(ScLayerRole.SOLID, darkBack, darkFore)
        )
        assertEquals(
            MonochromeMath.blendOverOpaque(darkBack, darkFore, SimpleLayerClassifier.TONAL_BLEND_FRACTION),
            SimpleLayerClassifier.resolveSecondaryColor(ScLayerRole.TONAL, darkBack, darkFore)
        )
        assertEquals(
            SimpleLayerClassifier.resolveSecondaryColor(ScLayerRole.TONAL, darkBack, darkFore),
            SimpleLayerClassifier.resolveSecondaryColor(ScLayerRole.TONAL_INSET, darkBack, darkFore)
        )
    }

    @Test
    fun invalidOrEmptyInputsSafelyDefaultToSolid() {
        val empty = ByteArray(64 * 64)
        val nonEmpty = grid { x, y -> x in 20..40 && y in 20..40 }
        assertEquals(ScLayerRole.SOLID, SimpleLayerClassifier.classifyScLayer(empty, nonEmpty, 64, 64))
        assertEquals(ScLayerRole.SOLID, SimpleLayerClassifier.classifyScLayer(nonEmpty, empty, 64, 64))
        assertEquals(ScLayerRole.SOLID, SimpleLayerClassifier.classifyScLayer(ByteArray(0), ByteArray(0), 0, 0))
    }
}
