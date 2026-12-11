package io.github.originos.globalicons.render

import io.github.originos.globalicons.config.ModuleConfig
import kotlin.math.max
import kotlin.math.min

enum class ScLayerRole {
    /**
     * Secondary layer sits strictly enclosed inside opaque main-layer pixels
     * (e.g. Calculator '=' inside the solid circle button, Settings inner ring inside solid gear core).
     * Rendered in [backColor] to punch a crisp negative-space cutout.
     */
    CUTOUT,

    /**
     * Secondary layer overlaps >=85% inside the main layer but borders background edges
     * (e.g. Notes folded diagonal, Game Center crown facets, BlueLM Copilot inner petals, Console facets).
     * Renders in a tonal blend in monochrome mode and recesses glyph alpha in Liquid Glass mode.
     */
    TONAL_INSET,

    /**
     * Secondary layer overlaps non-enclosed regions or adjoins the main layer
     * (e.g. Gallery back mountain, Messages second bubble, Notes folded diagonal, Themes bristles).
     * Rendered in a pure single-hue tonal blend between [backColor] and [foreColor].
     */
    TONAL,

    /**
     * Secondary layer is spatially separated from the main layer by a clear background gap
     * (e.g. Camera inner lens ring, Contacts shoulders, Recorder dot, Calendar bar).
     * Rendered in solid [foreColor] for bold optical parity with 3rd-party monochrome icons.
     */
    SOLID
}

object SimpleLayerClassifier {
    const val ANALYSIS_GRID_SIZE: Int = 64
    const val ALPHA_ACTIVE_THRESHOLD: Int = 96
    const val DILATION_RADIUS: Int = 2
    const val TONAL_BLEND_FRACTION: Float = 0.52f

    private const val CUTOUT_MIN_OVERLAP: Float = 0.85f
    private const val CUTOUT_MIN_HALO_IN_MC: Float = 0.80f
    private const val TONAL_MIN_OVERLAP: Float = 0.25f
    private const val TONAL_MIN_TOUCH: Float = 0.02f

    @JvmStatic
    fun classifyScLayer(
        mcAlpha: ByteArray,
        scAlpha: ByteArray,
        width: Int,
        height: Int
    ): ScLayerRole {
        val total = width * height
        if (width <= 0 || height <= 0 || mcAlpha.size != total || scAlpha.size != total) {
            return ScLayerRole.SOLID
        }

        val mcActive = BooleanArray(total)
        val scActive = BooleanArray(total)
        var scCount = 0
        var mcCount = 0
        var overlapCount = 0

        for (i in 0 until total) {
            val m = (mcAlpha[i].toInt() and 0xFF) >= ALPHA_ACTIVE_THRESHOLD
            val s = (scAlpha[i].toInt() and 0xFF) >= ALPHA_ACTIVE_THRESHOLD
            mcActive[i] = m
            scActive[i] = s
            if (m) mcCount++
            if (s) {
                scCount++
                if (m) overlapCount++
            }
        }

        if (scCount == 0 || mcCount == 0) {
            return ScLayerRole.SOLID
        }

        val overlapRatio = overlapCount.toFloat() / scCount.toFloat()

        // Exterior halo around sc: pixels in dilate(sc, R) that are NOT in sc
        val scDilated = dilateMask(scActive, width, height, DILATION_RADIUS)
        var haloTotal = 0
        var haloInMc = 0
        for (i in 0 until total) {
            if (scDilated[i] && !scActive[i]) {
                haloTotal++
                if (mcActive[i]) {
                    haloInMc++
                }
            }
        }
        val haloInMcRatio = if (haloTotal > 0) haloInMc.toFloat() / haloTotal.toFloat() else 0f

        if (overlapRatio >= CUTOUT_MIN_OVERLAP) {
            return if (haloInMcRatio >= CUTOUT_MIN_HALO_IN_MC) {
                ScLayerRole.CUTOUT
            } else {
                ScLayerRole.TONAL_INSET
            }
        }

        if (overlapRatio >= TONAL_MIN_OVERLAP) {
            return ScLayerRole.TONAL
        }

        // Check if sc touches or immediately borders mc
        val mcDilated = dilateMask(mcActive, width, height, DILATION_RADIUS)
        var touchCount = 0
        for (i in 0 until total) {
            if (scActive[i] && mcDilated[i]) {
                touchCount++
            }
        }
        val touchRatio = touchCount.toFloat() / scCount.toFloat()

        return if (touchRatio >= TONAL_MIN_TOUCH) {
            ScLayerRole.TONAL
        } else {
            ScLayerRole.SOLID
        }
    }

    @JvmStatic
    fun resolveSecondaryColor(role: ScLayerRole, backColor: Int, foreColor: Int): Int {
        val opaqueBack = ModuleConfig.ensureOpaqueAlpha(backColor)
        val opaqueFore = ModuleConfig.ensureOpaqueAlpha(foreColor)
        return when (role) {
            ScLayerRole.CUTOUT -> opaqueBack
            ScLayerRole.TONAL, ScLayerRole.TONAL_INSET -> MonochromeMath.blendOverOpaque(
                opaqueBack,
                opaqueFore,
                TONAL_BLEND_FRACTION
            )
            ScLayerRole.SOLID -> opaqueFore
        }
    }

    /**
     * Separable 2-pass Chebyshev (square) dilation in O(width * height).
     */
    private fun dilateMask(
        src: BooleanArray,
        width: Int,
        height: Int,
        radius: Int
    ): BooleanArray {
        val total = width * height
        if (radius <= 0) return src.copyOf()

        val horiz = BooleanArray(total)
        for (y in 0 until height) {
            val row = y * width
            var activeInWindow = 0
            val initEnd = min(width - 1, radius)
            for (x in 0..initEnd) {
                if (src[row + x]) activeInWindow++
            }
            for (x in 0 until width) {
                horiz[row + x] = activeInWindow > 0
                val leaving = x - radius
                if (leaving >= 0 && src[row + leaving]) activeInWindow--
                val entering = x + radius + 1
                if (entering < width && src[row + entering]) activeInWindow++
            }
        }

        val out = BooleanArray(total)
        for (x in 0 until width) {
            var activeInWindow = 0
            val initEnd = min(height - 1, radius)
            for (y in 0..initEnd) {
                if (horiz[y * width + x]) activeInWindow++
            }
            for (y in 0 until height) {
                out[y * width + x] = activeInWindow > 0
                val leaving = y - radius
                if (leaving >= 0 && horiz[leaving * width + x]) activeInWindow--
                val entering = y + radius + 1
                if (entering < height && horiz[entering * width + x]) activeInWindow++
            }
        }
        return out
    }
}
