// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/patch/src/test/kotlin/app/gameport/core/patch/XrLayerManifestTest.kt
package com.droiddeck.launcher.gameport.patch

import com.droiddeck.launcher.gameport.patch.patches.SteamFrameExtensionsPatch
import com.droiddeck.launcher.gameport.patch.patches.XrLayerPatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class XrLayerManifestTest {
    @Test
    fun `the manifest is the same as before wherever the extensions are not offered`() {
        val plain = XrLayerPatch.manifest(offersMetaControllers = false)
        assertFalse(plain.contains("instance_extensions"))
        assertTrue(plain.contains("XR_APILAYER_GAMEPORT_compat"))
    }

    @Test
    fun `a Pico game with Meta's plugin is offered the three extensions of Meta's controllers`() {
        val offered = XrLayerPatch.manifest(offersMetaControllers = true)
        XrLayerPatch.META_CONTROLLER_EXTENSIONS.forEach { assertTrue(offered.contains(it)) }
        assertEquals(1, Regex("instance_extensions").findAll(offered).count())
        // Still one JSON object the loader can read: braces and brackets are balanced.
        assertEquals(offered.count { it == '{' }, offered.count { it == '}' })
        assertEquals(offered.count { it == '[' }, offered.count { it == ']' })
    }

    @Test
    fun `a game with Valve's Unreal plugin is offered the extensions of the Steam Frame`() {
        val offered = XrLayerPatch.manifest(offersMetaControllers = false, offersSteamFrame = true)
        XrLayerPatch.STEAM_FRAME_EXTENSIONS.forEach { assertTrue(offered.contains(it)) }
        assertFalse(offered.contains("XR_FB_touch_controller_pro"))
        assertEquals(offered.count { it == '{' }, offered.count { it == '}' })
        val both = XrLayerPatch.manifest(offersMetaControllers = true, offersSteamFrame = true)
        assertEquals(1, Regex("instance_extensions").findAll(both).count())
        XrLayerPatch.META_CONTROLLER_EXTENSIONS.plus(XrLayerPatch.STEAM_FRAME_EXTENSIONS).forEach { assertTrue(both.contains(it)) }
    }

    @Test
    fun `a library is searched for the plugin's name in blocks, whatever the place of the name`() {
        val mark = SteamFrameExtensionsPatch.STEAM_FRAME_PLUGIN_MARK
        fun found(data: ByteArray) = SteamFrameExtensionsPatch.streamContains(java.io.ByteArrayInputStream(data), mark)
        assertTrue(found(mark))
        assertTrue(found(ByteArray(5_000_000) + mark + ByteArray(10)))
        // The name cut in two by the end of a block of 1 MiB.
        val cut = ByteArray((1 shl 20) - 7) + mark
        assertTrue(found(cut))
        assertFalse(found(ByteArray(3_000_000)))
        assertFalse(found(mark.copyOf(mark.size - 1)))
    }
}
