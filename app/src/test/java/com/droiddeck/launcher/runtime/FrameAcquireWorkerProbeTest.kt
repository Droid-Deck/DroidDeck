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
                FrameAcquireWorkerProbe.exactSessionScript(it, root, configured)
            }
            fun child(path: String) = args.dropLast(2) + listOf(path, "steam")

            assertTrue(valid(args))
            assertTrue(valid(args.toMutableList().also { it[0] = "/usr/local/bin/gamescope" }))
            assertFalse(valid(args.toMutableList().also { it[0] = "/opt/droiddeck-agent/bin/gamescope" }))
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
    @Test fun warmSteamAndExactlyExpectedFirstPartyColdLaunchOnly() {
        val probe = FrameAcquireWorkerProbe
        val script = "/usr/local/bin/droiddeck-session"
        val args = listOf("gamescope", "--backend", "wayland", "--expose-wayland", "-f",
            "-W", "1280", "-H", "720", "-w", "1280", "-h", "720", "--", script, "steam")
        val url = com.droiddeck.launcher.frontend.GameLaunchLink.steamUrl("3902570")
        fun valid(actual: List<String>, expected: String?) = probe.permittedLaunch(expected, expected != null) &&
            probe.exactGamescopeArgs(actual, listOf("steam") + listOfNotNull(expected)) { it == script }

        assertTrue(probe.permittedLaunch(null, false))
        assertFalse(probe.permittedLaunch(null, true))
        assertTrue(probe.permittedLaunch(url, true))
        assertFalse(probe.permittedLaunch(url, false))
        assertTrue(valid(args, null))
        assertTrue(valid(args + url, url))
        assertFalse(valid(args + url, null))
        assertFalse(valid(args, url))
        assertFalse(valid(args + "steam://rungameid/3902571", url))
        assertFalse(valid(args + listOf(url, ""), url))
        assertFalse(valid(args + listOf(url, "--version"), url))
        assertFalse(valid(args + listOf(url, url), url))
        assertFalse(valid(args.dropLast(2) + listOf("/tmp/droiddeck-session", "steam", url), url))
        for (bad in listOf("steam://open/library", "steam://run/3902570", "Steam://rungameid/3902570",
            "steam://rungameid/03902570", "$url/", "$url?x=1", "$url#x", "$url%20",
            "$url --version", "steam://rungameid/18446744073709551616", "https://example.test/")) {
            assertFalse(probe.permittedLaunch(bad, true))
            assertFalse(valid(args + bad, bad))
        }
    }

    @Test fun directProtonRequiresTheFrontendGameIdAndExactCommand() {
        val probe = FrameAcquireWorkerProbe
        val launcher = com.droiddeck.launcher.session.NoSteamLaunch.PROTON_RUN
        val game = "/root/Games/Example Game"
        val appId = "3367158699"
        val args = listOf("--app", appId, "--dir", game, "--options", "PROTON_DXVK_D3D8=1 %command%", "--", "$game/launcher.exe")
        val command = requireNotNull(probe.directProtonCommand(appId, launcher, args))
        val script = "/usr/local/bin/droiddeck-session"
        val gamescope = listOf("gamescope", "--backend", "wayland", "--expose-wayland", "-f",
            "-W", "1280", "-H", "720", "-w", "1280", "-h", "720", "--", script)
        assertTrue(probe.exactGamescopeArgs(gamescope + command, command) { it == script })
        assertFalse(probe.exactGamescopeArgs(gamescope + command) { it == script })
        assertFalse(probe.exactGamescopeArgs(gamescope + command.dropLast(1) + "$game/other.exe", command) { it == script })
        assertFalse(probe.exactGamescopeArgs(gamescope + command, command) { false })
        assertTrue(probe.directProtonCommand(appId, launcher, args.take(2)) != null)
        assertTrue(probe.directProtonCommand(appId, launcher, args.take(4) + args.takeLast(2)) != null)
        assertTrue(probe.directProtonCommand(null, launcher, args) == null)
        assertTrue(probe.directProtonCommand("1", launcher, args) == null)
        assertTrue(probe.directProtonCommand(appId, "/tmp/launcher", args) == null)
        assertTrue(probe.directProtonCommand(appId, launcher, args + "extra") == null)
    }

    @Test fun selfStatAndFixedBinderReceiptRejectWrongWorkerAndExtraBytes() {
        val probe = FrameAcquireWorkerProbe
        val fields = (1..18).joinToString(" ")
        fun stat(pid: Int, ticks: String) = "$pid (guest )worker) S $fields $ticks 123\n"
        assertTrue(probe.parseSelfStat(stat(400, "125"), 400) == 125L)
        for (bad in listOf(stat(401, "125"), stat(400, "0"), stat(400, "-1"),
            stat(400, "1x"), stat(400, "9223372036854775808"), "400 (guest)")) {
            assertTrue(probe.parseSelfStat(bad, 400) == 0L)
        }
        val size = probe.RECEIPT_BYTES
        assertTrue(probe.validReceipt(400, 400, 125L, size) == 125L)
        assertTrue(probe.validReceipt(400, 401, 125L, size) == 0L)
        assertTrue(probe.validReceipt(1, 1, 125L, size) == 0L)
        assertTrue(probe.validReceipt(400, 400, 0L, size) == 0L)
        assertTrue(probe.validReceipt(400, 400, -1L, size) == 0L)
        assertTrue(probe.validReceipt(400, 400, 125L, size - 4) == 0L)
        assertTrue(probe.validReceipt(400, 400, 125L, size + 4) == 0L)
    }

    @Test fun anyCustomOrAgentEnvironmentDisablesTheProductionTicket() {
        val probe = FrameAcquireWorkerProbe
        assertTrue(probe.validEnvironment(emptyList(), emptyList()))
        assertFalse(probe.validEnvironment(listOf("PATH=/opt/droiddeck-agent/bin"), emptyList()))
        assertFalse(probe.validEnvironment(emptyList(), listOf("LD_PRELOAD=/tmp/custom.so")))
        assertFalse(probe.validEnvironment(listOf("DD_THOR_WORKER_ACQUIRE_TEST=1"), emptyList()))
    }

}
