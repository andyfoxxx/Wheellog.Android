package com.wheellog.range

/**
 * Spec-verified battery pack presets.
 *
 * Capacity from the level display of a wheel is unreliable (the display is
 * strongly non-linear), so the pack's rated energy is the anchor whenever the
 * wheel is known.
 */
data class PackSpec(
    /** Model name as known to the community/specs. */
    val name: String,
    val cells: Int,
    val capacityWh: Double,
    /** Cell chemistry hint for the OCV curve. */
    val lfp: Boolean = false,
) {
    val ocvCurve: OcvCurve get() = if (lfp) OcvCurve.LFP else OcvCurve.NMC
}

object PackPresets {
    val V14_ADVENTURE = PackSpec(
        name = "InMotion V14 Adventure (32s4p Samsung 50S)",
        cells = 32,
        capacityWh = 2400.0,
    )

    val V8S = PackSpec(
        name = "InMotion V8S (20s2p LG)",
        cells = 20,
        capacityWh = 728.0,
    )

    private val byCells = listOf(V14_ADVENTURE, V8S).associateBy { it.cells }

    /** Preset for the given battery cell count, or null when unknown. */
    fun byCellCount(cells: Int): PackSpec? = byCells[cells]
}
