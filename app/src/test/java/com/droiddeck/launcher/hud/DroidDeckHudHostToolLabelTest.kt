package com.droiddeck.launcher.hud

import com.droiddeck.launcher.session.MacGames
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DroidDeckHudHostToolLabelTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun machlatorReadsWithItsStagedVersion() {
        val root = tmp.root
        assertEquals("Machlator", DroidDeckHudHost.toolLabel(".machlator", root))
        File(root, MacGames.DIR).mkdirs()
        File(root, "${MacGames.DIR}/version").writeText("0.4.58-1 4f0c2a")
        assertEquals("Machlator 0.4.58-1", DroidDeckHudHost.toolLabel(".machlator", root))
    }

    @Test
    fun otherToolsKeepTheirFolderName() {
        assertEquals("DroidDeck-Proton-11-14.8", DroidDeckHudHost.toolLabel("DroidDeck-Proton-11-14.8", tmp.root))
    }
}
