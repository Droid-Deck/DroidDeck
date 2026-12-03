package com.droiddeck.launcher.runtime

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameAcquireWorkerProbeTest {
    @Test fun requiresExactSteamScriptInTheAppIssuedGuestRoot() {
        val dir = Files.createTempDirectory("worker-probe-script").toFile().canonicalFile
        try {
            val root = File(dir, "root").apply { mkdir() }
            val configured = File(dir, "configured")
            Files.createSymbolicLink(configured.toPath(), root.toPath())
            val untrustedAlias = File(dir, "other-alias")
            Files.createSymbolicLink(untrustedAlias.toPath(), root.toPath())
            val script = "/usr/local/bin/droiddeck-session"
            val expected = File(root.path + script).apply { parentFile!!.mkdirs(); writeText("#!/bin/bash\n") }
            val otherRoot = File(dir, "sibling")
            File(otherRoot.path + script).apply { parentFile!!.mkdirs(); writeText("#!/bin/bash\n") }
            val otherScript = File(expected.parentFile, "other-script").apply { writeText("#!/bin/bash\n") }

            val args = listOf("gamescope", "--backend", "wayland", "--expose-wayland", "-f",
                "-W", "1280", "-H", "720", "-w", "1280", "-h", "720", "-r", "60",
                "-e", "--xwayland-count", "2", "--default-touch-mode", "4", "--hdr-enabled",
                "--", script, "steam")
            fun valid(argv: List<String>) = FrameAcquireWorkerProbe.exactGamescopeArgs(argv) {
                FrameAcquireWorkerProbe.exactSteamScript(it, root, configured)
            }
            fun child(path: String) = args.dropLast(2) + listOf(path, "steam")

            assertTrue(valid(args))
            assertTrue(valid(child(root.path + script)))
            assertTrue(valid(child(configured.path + script)))
            for (path in listOf(otherRoot.path + script, untrustedAlias.path + script,
                root.path + "/usr/local/bin/./droiddeck-session", root.path + "/../sibling" + script,
                otherScript.path, "droiddeck-session")) {
                assertFalse(valid(child(path)))
            }
            for (bad in listOf(listOf("gamescope", "--version"), args + "",
                args + "steam://open/library", args.dropLast(1) + "desktop",
                args.take(5) + "--unknown-flag" + args.drop(5),
                args.take(5) + listOf("-W", "64") + args.drop(5))) {
                assertFalse(valid(bad))
            }

            assertTrue(expected.delete())
            Files.createSymbolicLink(expected.toPath(), otherScript.toPath())
            assertFalse(valid(args))
            assertFalse(valid(child(configured.path + script)))
        } finally {
            // Don't follow the intentionally broken/foreign symlinks in this fixture.
            Files.walk(dir.toPath()).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
            }
        }
    }
}
