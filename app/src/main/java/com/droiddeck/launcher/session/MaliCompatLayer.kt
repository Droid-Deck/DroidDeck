package com.droiddeck.launcher.session

/**
 * The Mali compat Vulkan layer (VK_LAYER_DROIDDECK_mali_compat, tools/venus/layer) is staged as an implicit layer on every
 * non-Adreno device and turns itself on in every Wine process. It is made for the Venus route. In a bridge session it would sit
 * between every game and the bridge's own ICD, so a bridge session keeps it out: DROIDDECK_MALI_COMPAT_DISABLE=1 is the
 * manifest's disable_environment (the Vulkan loader does not load the layer at all), and DROIDDECK_MALI_COMPAT=0 also keeps it
 * idle should an older manifest without that key be on disk.
 */
object MaliCompatLayer {
    val BRIDGE_ENV: List<String> = listOf("DROIDDECK_MALI_COMPAT_DISABLE=1", "DROIDDECK_MALI_COMPAT=0")
    const val BRIDGE_LINE = "vkbridge: Mali compat layer off (VK_LAYER_DROIDDECK_mali_compat is for the Venus route; the bridge's own ICD serves games)"

    /** The env a session adds for the layer: the bridge env on a bridge session, nothing otherwise. */
    fun env(bridge: Boolean): List<String> = if (bridge) BRIDGE_ENV else emptyList()
}
