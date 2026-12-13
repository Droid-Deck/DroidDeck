// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/patch/src/test/kotlin/app/gameport/core/patch/SteamFrameExtensionsPatchTest.kt
package com.droiddeck.launcher.gameport.patch

import com.droiddeck.launcher.gameport.patch.json.element
import com.droiddeck.launcher.gameport.patch.patches.SteamFrameExtensionsPatch
import com.reandroid.json.JSONArray
import com.reandroid.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SteamFrameExtensionsPatchTest {
    @Test
    fun `a game without the plugin is left alone`() {
        val d = SteamFrameExtensionsPatch.decide(carriesPlugin = false)
        assertFalse(d.detected)
        assertFalse(d.offered)
    }

    @Test
    fun `a game with the plugin is offered the extensions on any headset, whatever the player's choice, which the layer reads at every start`() {
        val d = SteamFrameExtensionsPatch.decide(carriesPlugin = true)
        assertTrue(d.detected)
        assertTrue(d.offered)
    }

    @Test
    fun `the two marks have different names so that one can be told without the other`() {
        assertEquals(false, SteamFrameExtensionsPatch.META_PLUGIN == SteamFrameExtensionsPatch.META_OFFERED)
    }

    private fun manifest() = JSONObject().put("nodes", JSONArray().put(
        JSONObject().put("node_type", "element").put("name", "manifest").put("nodes", JSONArray().put(element("application", children = emptyList()))),
    ))

    private fun marks(root: JSONObject, key: String) = Regex(Regex.escape(key)).findAll(root.toString()).count()

    @Test
    fun `a mark is written once whatever the number of passes, and taken away`() {
        val root = manifest()
        repeat(3) { SteamFrameExtensionsPatch.mark(root, SteamFrameExtensionsPatch.META_PLUGIN, present = true) }
        assertEquals(1, marks(root, SteamFrameExtensionsPatch.META_PLUGIN))
        SteamFrameExtensionsPatch.mark(root, SteamFrameExtensionsPatch.META_PLUGIN, present = false)
        assertEquals(0, marks(root, SteamFrameExtensionsPatch.META_PLUGIN))
    }

    @Test
    fun `the two marks are written and taken away apart`() {
        val root = manifest()
        SteamFrameExtensionsPatch.mark(root, SteamFrameExtensionsPatch.META_PLUGIN, present = true)
        SteamFrameExtensionsPatch.mark(root, SteamFrameExtensionsPatch.META_OFFERED, present = true)
        SteamFrameExtensionsPatch.mark(root, SteamFrameExtensionsPatch.META_OFFERED, present = false)
        assertEquals(1, marks(root, SteamFrameExtensionsPatch.META_PLUGIN))
        assertEquals(0, marks(root, SteamFrameExtensionsPatch.META_OFFERED))
    }

    @Test
    fun `the library is searched in blocks, whatever the place of the name or the way the stream gives its bytes`() {
        val mark = SteamFrameExtensionsPatch.STEAM_FRAME_PLUGIN_MARK
        // A stream that gives a few bytes at a time.
        val slow = object : java.io.InputStream() {
            private val data = ByteArray(2_500_000) + mark
            private var at = 0
            override fun read() = if (at < data.size) data[at++].toInt() and 0xff else -1
            override fun read(b: ByteArray, off: Int, len: Int): Int = if (at >= data.size) -1 else minOf(len, 7, data.size - at).also { System.arraycopy(data, at, b, off, it); at += it }
        }
        assertTrue(SteamFrameExtensionsPatch.streamContains(slow, mark))
        assertFalse(SteamFrameExtensionsPatch.streamContains(java.io.ByteArrayInputStream(ByteArray(0)), mark))
        assertTrue(SteamFrameExtensionsPatch.streamContains(java.io.ByteArrayInputStream(mark), mark))
        assertTrue(SteamFrameExtensionsPatch.streamContains(java.io.ByteArrayInputStream(ByteArray(10) + mark), mark))
    }
}
