package io.github.originos.globalicons.config

data class PaletteColors(
    val backColor: Int,
    val foreColor: Int,
    val mainColor: Int = foreColor
) {
    fun withOpaqueAlpha(): PaletteColors = copy(
        backColor = backColor or OPAQUE_ALPHA_MASK,
        foreColor = foreColor or OPAQUE_ALPHA_MASK,
        mainColor = mainColor or OPAQUE_ALPHA_MASK
    )

    companion object {
        private const val OPAQUE_ALPHA_MASK = 0xFF000000.toInt()
    }
}
