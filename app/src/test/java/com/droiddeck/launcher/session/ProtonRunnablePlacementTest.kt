package com.droiddeck.launcher.session

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.rules.TemporaryFolder
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ProtonRunnablePlacementTest {
    @get:Rule val temporary = TemporaryFolder()

    private val tool = ProtonExtras.tools.first { it.id == "ge" }

    private fun placement(parent: java.io.File, name: String, executable: Boolean = true) = parent.resolve(name).apply {
        mkdirs()
        resolve("toolmanifest.vdf").writeText(
            "\"manifest\" { \"nested\" { \"commandline\" \"/wrong\" } " +
                "\"commandline\" \"\\\"/bin/my proton\\\" %verb%\" }\n",
        )
        resolve("compatibilitytool.vdf").writeText("\"from_oslist\" \"windows\"\n")
        resolve("bin").mkdir()
        resolve("bin/my proton").apply {
            writeText("#!/bin/sh\nexit 0\n")
            setExecutable(executable)
        }
    }

    @Test fun onlyRunnableAndFullyRegisteredPlacementsAreInstalled() {
        val tools = temporary.newFolder("tools")
        val good = placement(tools, "GE-Proton11-1")
        val nonExecutable = placement(tools, "GE-Proton11-2", executable = false)
        val pending = placement(tools, "GE-Proton11-3").also {
            it.resolve(".droiddeck-registration-pending").writeText("")
        }

        assertEquals(listOf(good.name), ProtonExtras.installedIn(tools, tool))
        assertEquals("GE-Proton11-2", nonExecutable.name)
        assertEquals("GE-Proton11-3", pending.name)
    }
}
