// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/patch/src/test/kotlin/app/gameport/core/patch/UnityVertexInputDynamicStatePatchTest.kt
package com.droiddeck.launcher.gameport.patch

import com.droiddeck.launcher.gameport.patch.patches.UnityVertexInputDynamicStatePatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UnityVertexInputDynamicStatePatchTest {
    private fun context(isVr: Boolean?, family: String?) = PatchContext(steamAppId = 1, steamId = 2, personaName = "test", isVr = isVr, deviceFamily = family, owner = "com.droiddeck.launcher")

    @Test
    fun `a file without the line gets it, off`() {
        assertEquals("a=1\nb=2\nvulkan-vertex-input-dynamic-state=0\n", UnityVertexInputDynamicStatePatch.rewrite("a=1\nb=2\n"))
        assertEquals("a=1\nvulkan-vertex-input-dynamic-state=0\n", UnityVertexInputDynamicStatePatch.rewrite("a=1"))
        assertEquals("a=1\r\nvulkan-vertex-input-dynamic-state=0\r\n", UnityVertexInputDynamicStatePatch.rewrite("a=1\r\n"))
    }

    @Test
    fun `a line that is on is turned off and the rest is kept`() {
        assertEquals("a=1\nvulkan-vertex-input-dynamic-state=0\nb=2\n", UnityVertexInputDynamicStatePatch.rewrite("a=1\nvulkan-vertex-input-dynamic-state=1\nb=2\n"))
        assertEquals("a=1\r\nvulkan-vertex-input-dynamic-state=0\r\n", UnityVertexInputDynamicStatePatch.rewrite("a=1\r\nvulkan-vertex-input-dynamic-state=1\r\n"))
    }

    @Test
    fun `patching twice gives the same file`() {
        val once = UnityVertexInputDynamicStatePatch.rewrite("a=1\n")!!
        assertNull(UnityVertexInputDynamicStatePatch.rewrite(once))
    }

    @Test
    fun `it is wanted only on a Pico, for a game that is not flat`() {
        assertTrue(UnityVertexInputDynamicStatePatch.wanted(context(isVr = true, family = "pico")))
        assertTrue(UnityVertexInputDynamicStatePatch.wanted(context(isVr = null, family = "pico")))
        assertFalse(UnityVertexInputDynamicStatePatch.wanted(context(isVr = true, family = "meta")))
        assertFalse(UnityVertexInputDynamicStatePatch.wanted(context(isVr = false, family = "pico")))
    }
}
