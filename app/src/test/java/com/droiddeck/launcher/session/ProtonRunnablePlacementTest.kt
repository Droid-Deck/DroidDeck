package com.droiddeck.launcher.session

import java.nio.file.Files
import org.junit.Assert.assertTrue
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

    @Test fun executableLinksMustResolveToRegularExecutableFilesInsideTheTool() {
        val tools = temporary.newFolder("tools")
        val toolDir = placement(tools, "GE-Proton11-1")
        val entry = toolDir.resolve("bin/my proton")
        val target = toolDir.resolve("bin/real-proton")
        assertTrue(entry.renameTo(target))
        Files.createSymbolicLink(entry.toPath(), target.toPath().fileName)
        assertEquals(listOf(toolDir.name), ProtonExtras.installedIn(tools, tool))

        assertTrue(target.setExecutable(false, false))
        assertEquals(emptyList<String>(), ProtonExtras.installedIn(tools, tool))
        assertTrue(target.setExecutable(true))
        val outside = temporary.newFile("outside").apply { setExecutable(true) }
        Files.delete(entry.toPath())
        Files.createSymbolicLink(entry.toPath(), outside.toPath())
        assertEquals(emptyList<String>(), ProtonExtras.installedIn(tools, tool))

        Files.delete(entry.toPath())
        Files.createSymbolicLink(entry.toPath(), target.toPath().fileName)
        val config = toolDir.resolve("compatibilitytool.vdf")
        val movedConfig = toolDir.resolve("original.vdf")
        assertTrue(config.renameTo(movedConfig))
        Files.createSymbolicLink(config.toPath(), movedConfig.toPath().fileName)
        assertEquals(emptyList<String>(), ProtonExtras.installedIn(tools, tool))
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
