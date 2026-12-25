package com.droiddeck.launcher.runtime

import android.util.Base64
import org.robolectric.RuntimeEnvironment
import com.droiddeck.launcher.runtime.BwrapSpawner.Bind
import java.io.File
import java.nio.file.Files
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class BwrapSpawnerTest {
    private val session = listOf(
        Bind("/dev", "/dev"),
        Bind("/cache/shm", "/dev/shm"),
        Bind("/proc", "/proc"),
        Bind("/rootfs/etc/droiddeck/proc/stat", "/proc/stat"),
        Bind("/data/files", "/data/files"),
    )

    @Test fun underRespectsPathBoundaries() {
        assertTrue(BwrapSpawner.under("/usr/lib", "/usr"))
        assertTrue(BwrapSpawner.under("/usr", "/usr"))
        assertFalse(BwrapSpawner.under("/usrlocal", "/usr"))
        assertTrue(BwrapSpawner.under("/anything", "/"))
    }

    @Test fun hostPathGoesThroughTheMostSpecificSessionBind() {
        assertEquals("/cache/shm/x", BwrapSpawner.hostPath(session, "/rootfs", "/dev/shm/x"))
        assertEquals("/dev/null", BwrapSpawner.hostPath(session, "/rootfs", "/dev/null"))
        assertEquals("/data/files/.wayland-rt/wayland-1", BwrapSpawner.hostPath(session, "/rootfs", "/data/files/.wayland-rt/wayland-1"))
    }

    @Test fun hostPathFallsBackToTheRootfs() {
        assertEquals("/rootfs/root/.local/share/flatpak", BwrapSpawner.hostPath(session, "/rootfs/", "/root/.local/share/flatpak"))
    }

    @Test fun bindingDevBringsTheSessionsStandInsAlong() {
        val binds = BwrapSpawner.bindsFor(session, "/rootfs", "/dev", "/dev")
        assertEquals(Bind("/dev", "/dev"), binds.first())
        assertTrue(Bind("/cache/shm", "/dev/shm") in binds)
        assertFalse(binds.any { it.guest.startsWith("/proc") })
    }

    @Test fun nestedBindsFollowARenamedDestination() {
        val binds = BwrapSpawner.bindsFor(session, "/rootfs", "/proc", "/newproc")
        assertTrue(Bind("/rootfs/etc/droiddeck/proc/stat", "/newproc/stat") in binds)
    }

    @Test fun theSessionsRootfsSettingsStayOutOfTheSandbox() {
        val rootfs = "/data/app/linuxfs"
        val env = mutableMapOf(
            "DDNATV_ROOT" to rootfs, "DDNATV_BINDS" to "/dev:/dev", "HOME" to "/root",
            "SPA_PLUGIN_DIR" to "/usr/local/lib/droiddeck-pipewire/lib/spa-0.2",
            "LD_PRELOAD" to "/run/droiddeck-preload/libddsession.so:$rootfs/usr/local/lib/libddsession.so:$rootfs/usr/lib/libddnatv-hook.so",
            "DROIDDECK_FDS" to "droiddeck-fds-1",
        )
        BwrapSpawner.withoutRootfsSettings(env, rootfs)
        assertEquals(mapOf("HOME" to "/root", "LD_PRELOAD" to "/run/droiddeck-preload/libddsession.so",
            "DROIDDECK_FDS" to "droiddeck-fds-1"), env)
        val asUser = mutableMapOf("DDNATV_USER" to "app", "DDNATV_ROOT" to rootfs, "DDNATV_BINDS" to "/a:/b")
        BwrapSpawner.withoutRootfsSettings(asUser, rootfs)
        assertEquals(mapOf("DDNATV_USER" to "app"), asUser)
        val onlySession = mutableMapOf("LD_PRELOAD" to "$rootfs/usr/lib/libddnatv-hook.so")
        BwrapSpawner.withoutRootfsSettings(onlySession, rootfs)
        assertTrue(onlySession.isEmpty())
        val wayland = mutableMapOf("SDL_VIDEODRIVER" to "x11", "WAYLAND_DISPLAY" to "wayland-0")
        BwrapSpawner.withoutRootfsSettings(wayland, rootfs)
        assertEquals(mapOf("WAYLAND_DISPLAY" to "wayland-0"), wayland)
        val x11 = mutableMapOf("SDL_VIDEODRIVER" to "x11", "WAYLAND_DISPLAY" to "wayland-0", "DISPLAY" to ":99")
        BwrapSpawner.withoutRootfsSettings(x11, rootfs)
        assertEquals("x11", x11["SDL_VIDEODRIVER"])
    }

    @Test fun sdlPinnedToPipewireUsesTheSessionsPulseServer() {
        val pulse = "unix:/run/flatpak/pulse/native"
        val pinned = mutableMapOf("SDL_AUDIODRIVER" to "pipewire", "PULSE_SERVER" to pulse)
        BwrapSpawner.sdlAudioOnPulse(pinned)
        assertEquals("pulseaudio", pinned["SDL_AUDIODRIVER"])
        val sdl3 = mutableMapOf("SDL_AUDIO_DRIVER" to "PipeWire, alsa", "PULSE_SERVER" to pulse)
        BwrapSpawner.sdlAudioOnPulse(sdl3)
        assertEquals("pulseaudio,alsa", sdl3["SDL_AUDIO_DRIVER"])
    }

    @Test fun otherSdlAudioChoicesAreKept() {
        val noPulse = mutableMapOf("SDL_AUDIODRIVER" to "pipewire")
        BwrapSpawner.sdlAudioOnPulse(noPulse)
        assertEquals(mapOf("SDL_AUDIODRIVER" to "pipewire"), noPulse)
        val pulse = "unix:/run/flatpak/pulse/native"
        for (choice in listOf("pipewire,pulseaudio", "alsa", "dummy")) {
            val env = mutableMapOf("SDL_AUDIODRIVER" to choice, "PULSE_SERVER" to pulse)
            BwrapSpawner.sdlAudioOnPulse(env)
            assertEquals(choice, env["SDL_AUDIODRIVER"])
        }
        val unset = mutableMapOf("PULSE_SERVER" to pulse)
        BwrapSpawner.sdlAudioOnPulse(unset)
        assertEquals(mapOf("PULSE_SERVER" to pulse), unset)
    }

    @Test fun sourcesNamedByTheirKernelPathReachTheSessionsMounts() {
        val files = "/data/user/0/com.droiddeck.launcher/files"
        val kernel = "/data/data/com.droiddeck.launcher/files"
        val binds = session + Bind(files, files)
        val aliased = BwrapSpawner.withKernelPaths(binds) { it.replace("/data/user/0/", "/data/data/") }
        val runtime = "/linuxfs/root/.local/share/flatpak/runtime/org.example.Platform/aarch64/1/abc/files"
        assertEquals("$files$runtime", BwrapSpawner.hostPath(aliased, "$files/linuxfs", "$kernel$runtime"))
        assertEquals("$files$runtime", BwrapSpawner.hostPath(aliased, "$files/linuxfs", "$files$runtime"))
        assertEquals("$files/linuxfs/usr/bin/env", BwrapSpawner.hostPath(aliased, "$files/linuxfs", "/usr/bin/env"))
    }

    @Test fun kernelPathsLeaveOtherMountsAlone() {
        assertEquals(session, BwrapSpawner.withKernelPaths(session) { it })
        val renamed = listOf(Bind("/data/user/0/x", "/mnt/x"), Bind("/data/user/0/y", "/data/user/0/y"), Bind("/elsewhere", "/data/data/y"))
        assertEquals(renamed, BwrapSpawner.withKernelPaths(renamed) { it.replace("/data/user/0/", "/data/data/") })
        assertEquals(session, BwrapSpawner.withKernelPaths(session) { throw java.io.IOException(it) })
    }

    @Test fun prootGetsNoGuestPreloadOfItsOwn() {
        val plan = BwrapSpawner.Plan(File("/sandbox"), emptyList(), "/", listOf("/app/bin/apply_extra"),
            mapOf("LD_PRELOAD" to "/run/droiddeck-preload/libddsession.so", "FLATPAK_ID" to "org.example.Ext"))
        assertEquals(mapOf("FLATPAK_ID" to "org.example.Ext"), BwrapSpawner.prootEnvironment(plan, false))
        assertTrue(BwrapSpawner.prootEnvironment(plan, true).isEmpty())
        assertEquals("/run/droiddeck-preload/libddsession.so", plan.env["LD_PRELOAD"])
    }

    @Test fun normalizeResolvesDotsLexically() {
        assertEquals("/usr/lib/x", BwrapSpawner.normalize("/usr/lib/GL/../x"))
        assertEquals("/", BwrapSpawner.normalize("/../.."))
    }

    @Test fun bindSpecsRoundTrip() {
        assertEquals(Bind("/a", "/b"), Bind.parse("/a:/b"))
        assertEquals(Bind("/a", "/a"), Bind.parse("/a"))
        assertEquals("/a", Bind("/a", "/a").spec)
        assertEquals("/a:/b", Bind("/a", "/b").spec)
    }
}

@RunWith(RobolectricTestRunner::class)
class BwrapSpawnerPlanTest {
    private lateinit var dir: File
    private lateinit var runtime: File

    @Before fun setUp() {
        dir = Files.createTempDirectory("bwrap-plan").toFile()
        runtime = File(LinuxRuntime.rootDir(RuntimeEnvironment.getApplication()), "runtime-files")
        File(runtime, "lib").mkdirs()
    }

    @After fun tearDown() {
        dir.deleteRecursively()
        runtime.deleteRecursively()
    }

    @Test fun anEnvToolStoredAsALinkStandInKeepsItsOwnName() {
        val bin = File(dir, "usr/bin").apply { mkdirs() }
        val coreutils = File(bin, "coreutils").apply { writeText("multicall") }
        val env = File(bin, "env")
        assertTrue(LinuxRuntimeInstaller.l2sLink(coreutils, env))
        val program = env.canonicalFile
        assertTrue(program.name.startsWith(".l2s.coreutils"))
        val plan = BwrapSpawner.Plan(dir, listOf(Bind(env.path, "/run/droiddeck-fex/bin/env")), "/",
            listOf("/run/droiddeck-fex/bin/FEX", "/usr/bin/ldconfig"), mapOf("A" to "1"), "/run/droiddeck-fex/bin/env")
        val loader = File(dir, "usr/lib/ld-linux-aarch64.so.1")
        assertEquals(listOf(loader.path, "--argv0", "env", program.path, "-i", "A=1", "/run/droiddeck-fex/bin/FEX", "/usr/bin/ldconfig"),
            BwrapSpawner.envToolLaunch(loader, program, plan))
    }

    @Test fun anEnvToolStoredAsAPlainFileStartsAsBefore() {
        val program = File(dir, "usr/bin/env").apply { parentFile?.mkdirs(); writeText("env") }
        val plan = BwrapSpawner.Plan(dir, emptyList(), "/", listOf("/app/bin/game"), emptyMap())
        val loader = File(dir, "usr/lib/ld-linux-aarch64.so.1")
        assertEquals(listOf(loader.path, "--argv0", "env", program.canonicalPath, "-i", "/app/bin/game"),
            BwrapSpawner.envToolLaunch(loader, program.canonicalFile, plan))
    }

    private fun op(vararg pairs: Pair<String, Any>) = JSONObject().apply { pairs.forEach { (k, v) -> put(k, v) } }

    private fun request(vararg ops: JSONObject) = JSONObject()
        .put("argv", JSONArray().put("/app/bin/game"))
        .put("env", JSONObject().put("FLATPAK_ID", "org.example.Game"))
        .put("cwd", "/app")
        .put("ops", JSONArray().apply { ops.forEach { put(it) } })

    @Test fun desktopSandboxesGetTheRuntimeGpuWithoutReplacingExplicitChoices() {
        val lib = File(runtime, "usr/lib/aarch64-linux-gnu/libvulkan_freedreno.so")
        lib.parentFile!!.mkdirs()
        lib.writeText("")
        val root = File(dir, "root").apply { mkdirs() }
        for (session in listOf(emptyMap(), mapOf("DD_DESKTOP" to "1"),
            mapOf("DD_DESKTOP" to "1", "GALLIUM_DRIVER" to "zink", "MESA_LOADER_DRIVER_OVERRIDE" to "zink"))) {
            val env = session.toMutableMap()
            val binds = BwrapSpawner.gpu(runtime.path, root, env, true)!!
            assertTrue(binds.any { it.host == lib.canonicalPath && it.guest == "/run/droiddeck-gpu/libvulkan_freedreno.so" })
            assertEquals("/run/droiddeck-gpu/freedreno_icd.json", env["VK_DRIVER_FILES"])
            assertEquals("zink", env["GALLIUM_DRIVER"])
            assertEquals(session["DD_DESKTOP"], env["DD_DESKTOP"])
        }
        for (choice in listOf(mapOf("VK_DRIVER_FILES" to "/custom/icd.json"),
            mapOf("VK_ICD_FILENAMES" to ""), mapOf("LIBGL_ALWAYS_SOFTWARE" to "1"))) {
            val env = (choice + ("DD_DESKTOP" to "1")).toMutableMap()
            val original = env.toMap()
            assertEquals(null, BwrapSpawner.gpu(runtime.path, root, env, true))
            assertEquals(original, env)
        }
        val env = mutableMapOf("DD_DESKTOP" to "1", "GALLIUM_DRIVER" to "llvmpipe")
        assertTrue(BwrapSpawner.gpu(runtime.path, root, env, true)!!.isNotEmpty())
        assertEquals("llvmpipe", env["GALLIUM_DRIVER"])
        val gamescope = mutableMapOf("DD_DESKTOP" to "1", "LIBGL_ALWAYS_SOFTWARE" to "1", "GAMESCOPE_WAYLAND_DISPLAY" to "gamescope-0")
        assertTrue(BwrapSpawner.gpu(runtime.path, root, gamescope, true)!!.isNotEmpty())
        val unavailable = mutableMapOf("DD_DESKTOP" to "1")
        assertEquals(null, BwrapSpawner.gpu(runtime.path, root, unavailable, false))
        assertEquals(mapOf("DD_DESKTOP" to "1", "LIBGL_ALWAYS_SOFTWARE" to "1"), unavailable)
        assertTrue(lib.delete())
        val missingDriver = mutableMapOf("DD_DESKTOP" to "1")
        assertEquals(null, BwrapSpawner.gpu(runtime.path, root, missingDriver, true))
        assertEquals(mapOf("DD_DESKTOP" to "1"), missingDriver)
    }

    @Test fun noKgslSandboxFallsBackToSoftwareGlUnlessTheSessionChoseARenderer() {
        val root = File(dir, "root").apply { mkdirs() }
        val env = mutableMapOf("DD_DESKTOP" to "1")
        assertEquals(null, BwrapSpawner.gpu(runtime.path, root, env, false))
        assertEquals("1", env["LIBGL_ALWAYS_SOFTWARE"])

        for (choice in listOf(
            mapOf("VK_DRIVER_FILES" to "/custom/icd.json"),
            mapOf("VK_ICD_FILENAMES" to "/custom/icd.json"),
            mapOf("MESA_LOADER_DRIVER_OVERRIDE" to "radeonsi"),
            mapOf("GALLIUM_DRIVER" to "radeonsi"),
            mapOf("LIBGL_ALWAYS_SOFTWARE" to "0"),
        )) {
            val chosen = (choice + ("DD_DESKTOP" to "1")).toMutableMap()
            val original = chosen.toMap()
            assertEquals(null, BwrapSpawner.gpu(runtime.path, root, chosen, false))
            assertEquals(original, chosen)
        }

        val bridged = mutableMapOf("DD_DESKTOP" to "1", "VKBRIDGE_SOCKET" to "/no/such/socket")
        assertEquals(null, BwrapSpawner.gpu(runtime.path, root, bridged, false))
        assertEquals(mapOf("DD_DESKTOP" to "1", "VKBRIDGE_SOCKET" to "/no/such/socket"), bridged)
    }

    @Test fun theRuntimeGlExtensionVulkanDirectoryListsOnlyTheSessionDriver() {
        val lib = File(runtime, "usr/lib/aarch64-linux-gnu/libvulkan_freedreno.so")
        lib.parentFile!!.mkdirs()
        lib.writeText("")
        val root = File(dir, "root").apply { mkdirs() }
        val glIcd = "/usr/lib/aarch64-linux-gnu/GL/vulkan/icd.d"
        val binds = BwrapSpawner.gpu(runtime.path, root, mutableMapOf("DD_DESKTOP" to "1"), true, glIcd = true)!!
        val listed = File(binds.single { it.guest == glIcd }.host).listFiles()!!.map { it.name }
        assertEquals(listOf("freedreno_icd.json"), listed)
        assertTrue(File(binds.single { it.guest == glIcd }.host, "freedreno_icd.json").readText().contains("/run/droiddeck-gpu/libvulkan_freedreno.so"))
        assertTrue(BwrapSpawner.gpu(runtime.path, root, mutableMapOf("DD_DESKTOP" to "1"), true)!!.none { it.guest == glIcd })
        assertEquals(null, BwrapSpawner.gpu(runtime.path, root, mutableMapOf("VK_DRIVER_FILES" to "/custom/icd.json"), true, glIcd = true))
    }

    @Test fun buildsTheTreeFlatpakAsksFor() {
        val context = RuntimeEnvironment.getApplication()
        val info = Base64.encodeToString("[Application]\nname=org.example.Game\n".toByteArray(), Base64.NO_WRAP)
        val plan = BwrapSpawner.plan(context, request(
            op("t" to "bind", "src" to "/runtime-files", "dest" to "/usr", "ro" to true),
            op("t" to "symlink", "target" to "usr/lib", "dest" to "/lib"),
            op("t" to "dir", "dest" to "/usr/lib/GL", "empty" to true),
            op("t" to "symlink", "target" to "default/lib/libEGL.so", "dest" to "/usr/lib/GL/libEGL.so"),
            op("t" to "dir", "dest" to "/tmp"),
            op("t" to "file", "dest" to "/.flatpak-info", "data" to info, "perms" to 0x180),
            op("t" to "bind", "src" to "/nonexistent-${System.nanoTime()}", "dest" to "/run/x", "try" to true),
        ), dir)

        assertTrue(plan.binds.any { it.guest == "/usr" && File(it.host).canonicalPath == runtime.canonicalPath })
        assertFalse(File(runtime, "lib/GL").exists())
        val gl = plan.binds.single { it.guest == "/usr/lib/GL" }
        assertTrue(gl.host.startsWith(dir.path))
        assertEquals("default/lib/libEGL.so", Files.readSymbolicLink(File(gl.host, "libEGL.so").toPath()).toString())
        assertEquals("usr/lib", Files.readSymbolicLink(File(plan.root, "lib").toPath()).toString())
        assertTrue(File(plan.root, "tmp").isDirectory)
        assertEquals("[Application]\nname=org.example.Game\n", File(plan.root, ".flatpak-info").readText())
        assertFalse(plan.binds.any { it.guest == "/run/x" })
        assertEquals(listOf("/app/bin/game"), plan.argv)
        assertEquals("/app", plan.cwd)
        assertEquals("org.example.Game", plan.env["FLATPAK_ID"])
    }

    @Test fun sandboxesStartThroughTheirOwnEnvByDefault() {
        val plan = BwrapSpawner.plan(RuntimeEnvironment.getApplication(), request(op("t" to "dir", "dest" to "/tmp")), dir)
        assertEquals("/usr/bin/env", plan.envTool)
    }

    @Test fun fexSandboxesStartThroughTheEnvTheyBringAndSkipArmPreloads() {
        val context = RuntimeEnvironment.getApplication()
        val rootfs = LinuxRuntime.rootDir(context)
        val lib = File(rootfs, "usr/local/lib/libddsession.so").apply { parentFile?.mkdirs(); writeText("") }
        val preload = File(rootfs, "etc/ld.so.preload").apply { parentFile?.mkdirs(); writeText("/usr/local/lib/libddsession.so\n") }
        try {
            val plan = BwrapSpawner.plan(context, request(op("t" to "dir", "dest" to "/tmp"))
                .put("envTool", "/run/droiddeck-fex/bin/env"), dir)
            assertEquals("/run/droiddeck-fex/bin/env", plan.envTool)
            assertFalse(plan.env.containsKey("LD_PRELOAD"))
            assertFalse(plan.binds.any { it.guest.startsWith("/run/droiddeck-preload") })
        } finally {
            listOf(lib, preload).forEach { it.delete() }
        }
    }

    @Test fun onlyTheSessionsLibrariesStayAheadOfTheHookInASandbox() {
        val context = RuntimeEnvironment.getApplication()
        val rootfs = LinuxRuntime.rootDir(context)
        val libs = listOf("libddsession.so", "libfakeinput.so").map { File(rootfs, "usr/local/lib/$it").apply { parentFile?.mkdirs(); writeText("") } }
        val preload = File(rootfs, "etc/ld.so.preload").apply { parentFile?.mkdirs(); writeText(libs.joinToString("\n") { "/usr/local/lib/${it.name}" } + "\n") }
        val own = "/run/droiddeck-preload/libown.so:/app/lib/libown.so"
        fun plan(dir: File) = BwrapSpawner.plan(context, request(op("t" to "dir", "dest" to "/tmp"))
            .apply { getJSONObject("env").put("LD_PRELOAD", own) }, dir)
        try {
            val with = plan(File(dir, "a"))
            val session = libs.map { "/run/droiddeck-preload/${it.name}" }
            assertEquals(session, with.sessionPreloads)
            assertEquals(session.joinToString(":") + ":$own", with.env["LD_PRELOAD"])
            preload.delete()
            assertEquals(emptyList<String>(), plan(File(dir, "b")).sessionPreloads)
        } finally {
            (libs + preload).forEach { it.delete() }
        }
    }

    @Test fun sandboxedAppsSeeTheSessionsNetworkLink() {
        val context = RuntimeEnvironment.getApplication()
        val rootfs = LinuxRuntime.rootDir(context)
        val lib = File(rootfs, "usr/local/lib/libddsession.so").apply { parentFile?.mkdirs(); writeText("") }
        val preload = File(rootfs, "etc/ld.so.preload").apply { parentFile?.mkdirs(); writeText("/usr/local/lib/libddsession.so\n") }
        val link = File(rootfs, "etc/droiddeck-net").apply { writeText("if wlan0 2 1500\n") }
        try {
            val plan = BwrapSpawner.plan(context, request(op("t" to "dir", "dest" to "/tmp")), dir)
            assertEquals("/run/droiddeck-preload/libddsession.so", plan.env["LD_PRELOAD"])
            assertEquals(link.path, plan.binds.single { it.guest == "/etc/droiddeck-net" }.host)
        } finally {
            listOf(lib, preload, link).forEach { it.delete() }
        }
    }

    @Test fun sandboxedAppsReachTheGuestNameService() {
        val context = RuntimeEnvironment.getApplication()
        val service = File(LinuxRuntime.rootDir(context), GuestNameService.DIR)
        try {
            val without = BwrapSpawner.plan(context, request(op("t" to "dir", "dest" to "/tmp")), File(dir, "a"))
            assertFalse(without.binds.any { it.guest == "/${GuestNameService.DIR}" })
            service.mkdirs()
            val plan = BwrapSpawner.plan(context, request(op("t" to "dir", "dest" to "/run")), File(dir, "b"))
            assertEquals(service.path, plan.binds.single { it.guest == "/${GuestNameService.DIR}" }.host)
            val fex = BwrapSpawner.plan(context, request(op("t" to "dir", "dest" to "/tmp"))
                .put("envTool", "/run/droiddeck-fex/bin/env"), File(dir, "c"))
            assertEquals(service.path, fex.binds.single { it.guest == "/${GuestNameService.DIR}" }.host)
            assertTrue(fex.binds.none { it.guest.startsWith("/run/droiddeck-preload") })
        } finally {
            service.deleteRecursively()
        }
    }

    @Test fun sandboxesSwitchOnTheLseEmulatorWhenItIsPreloaded() {
        val context = RuntimeEnvironment.getApplication()
        val rootfs = LinuxRuntime.rootDir(context)
        val emu = File(rootfs, "usr/local/lib/droiddeck-lse/liblse_emu.so").apply { parentFile?.mkdirs(); writeText("") }
        val preload = File(rootfs, "etc/ld.so.preload").apply { parentFile?.mkdirs(); writeText("/usr/local/lib/droiddeck-lse/liblse_emu.so\n") }
        try {
            val plan = BwrapSpawner.plan(context, request(op("t" to "dir", "dest" to "/tmp")), dir)
            assertEquals("/run/droiddeck-preload/liblse_emu.so", plan.env["LD_PRELOAD"])
            assertEquals("1", plan.env["LSE_EMU"])
            assertFalse(plan.env.containsKey("LSE_EMU_PATCH"))
            val chosen = BwrapSpawner.plan(context, request(op("t" to "dir", "dest" to "/tmp"))
                .apply { getJSONObject("env").put("LSE_EMU_PATCH", "0") }, dir)
            assertEquals("0", chosen.env["LSE_EMU_PATCH"])
            assertEquals("1", chosen.env["LSE_EMU"])
            for (inherited in listOf(
                "/run/droiddeck-preload/liblse_emu.so /custom.so",
                "/custom.so:/run/droiddeck-preload/liblse_emu.so",
            )) {
                val disabled = BwrapSpawner.plan(context, request(op("t" to "dir", "dest" to "/tmp"))
                    .apply {
                        getJSONObject("env").put("LSE_EMU", "0")
                        getJSONObject("env").put("LD_PRELOAD", inherited)
                    }, dir)
                assertEquals("0", disabled.env["LSE_EMU"])
                assertEquals("/custom.so", disabled.env["LD_PRELOAD"])
                assertFalse(disabled.binds.any { it.guest == "/run/droiddeck-preload/liblse_emu.so" })
            }
        } finally {
            listOf(emu, preload).forEach { it.delete() }
        }
    }

    @Test fun sandboxesLeaveTheLseSwitchesAloneWithoutTheEmulator() {
        val context = RuntimeEnvironment.getApplication()
        val rootfs = LinuxRuntime.rootDir(context)
        val lib = File(rootfs, "usr/local/lib/libddsession.so").apply { parentFile?.mkdirs(); writeText("") }
        val preload = File(rootfs, "etc/ld.so.preload").apply { parentFile?.mkdirs(); writeText("/usr/local/lib/libddsession.so\n") }
        try {
            val plan = BwrapSpawner.plan(context, request(op("t" to "dir", "dest" to "/tmp")), dir)
            assertFalse(plan.env.containsKey("LSE_EMU"))
            assertFalse(plan.env.containsKey("LSE_EMU_PATCH"))
        } finally {
            listOf(lib, preload).forEach { it.delete() }
        }
    }

    @Test fun zypakLaunchesTheBrowserWithoutItsSandbox() {
        val context = RuntimeEnvironment.getApplication()
        val app = File(runtime, "app").apply { File(this, "bin").mkdirs() }
        File(app, "bin/zypak-wrapper.sh").writeText("#!/usr/bin/bash\nexec zypak-helper host - \"\$@\"\n")
        Files.createSymbolicLink(File(app, "bin/zypak-wrapper").toPath(), java.nio.file.Paths.get("/app/bin/zypak-wrapper.sh"))
        val plan = BwrapSpawner.plan(context, request(
            op("t" to "bind", "src" to "/runtime-files/app", "dest" to "/app", "ro" to true),
        ), dir)

        val shim = plan.binds.single { it.guest == "/app/bin/zypak-wrapper.sh" }
        assertTrue(shim.host.startsWith(dir.path))
        assertTrue(File(shim.host).readText().contains("exec \"\$program\" --no-sandbox \"\$@\""))
        fun runShim(mode: String?, program: String): List<String> {
            val executable = File(dir, program).apply { writeText("#!/bin/sh\nprintf '%s\\n' \"\$@\"\n"); setExecutable(true) }
            val process = ProcessBuilder("/bin/sh", shim.host, executable.path, "argument with spaces", "--user-flag")
            if (mode == null) process.environment().remove("ELECTRON_RUN_AS_NODE")
            else process.environment()["ELECTRON_RUN_AS_NODE"] = mode
            val child = process.start()
            val output = child.inputStream.bufferedReader().readLines()
            assertEquals(0, child.waitFor())
            return output
        }
        val args = listOf("argument with spaces", "--user-flag")
        assertEquals(args, runShim("1", "code"))
        assertEquals(args, runShim("0", "another-electron-app"))
        assertEquals(listOf("--no-sandbox") + args, runShim(null, "code"))
        assertEquals(listOf("--no-sandbox") + args, runShim("", "another-electron-app"))
        assertEquals(shim.host, plan.binds.single { it.guest == "/app/bin/zypak-wrapper" }.host)
        assertTrue(File(app, "bin/zypak-wrapper.sh").readText().contains("zypak-helper"))
        assertEquals("/app/bin/zypak-wrapper.sh", Files.readSymbolicLink(File(app, "bin/zypak-wrapper").toPath()).toString())
    }

    @Test fun zypakWrapperLinkThatDoesNotResolveOnTheHostGetsTheShim() {
        val context = RuntimeEnvironment.getApplication()
        val app = File(runtime, "app").apply { File(this, "bin").mkdirs() }
        File(app, "bin/zypak-wrapper.sh").writeText("#!/usr/bin/bash\nexec zypak-helper host - \"\$@\"\n")
        val dangling = java.nio.file.Paths.get(LinuxRuntime.rootDir(context).path, "app/bin/zypak-wrapper.sh")
        Files.createSymbolicLink(File(app, "bin/zypak-wrapper").toPath(), dangling)
        val plan = BwrapSpawner.plan(context, request(
            op("t" to "bind", "src" to "/runtime-files/app", "dest" to "/app", "ro" to true),
        ), dir)

        assertFalse(Files.exists(dangling))
        val shim = plan.binds.single { it.guest == "/app/bin/zypak-wrapper" }
        assertTrue(shim.host.startsWith(dir.path))
        assertTrue(File(shim.host).readText().contains("exec \"\$program\" --no-sandbox \"\$@\""))
        assertEquals(shim.host, plan.binds.single { it.guest == "/app/bin/zypak-wrapper.sh" }.host)
    }

    @Test fun appsWithoutZypakKeepTheirFiles() {
        val context = RuntimeEnvironment.getApplication()
        File(runtime, "app/bin").mkdirs()
        val plan = BwrapSpawner.plan(context, request(
            op("t" to "bind", "src" to "/runtime-files/app", "dest" to "/app", "ro" to true),
        ), dir)

        assertFalse(plan.binds.any { it.guest.startsWith("/app/bin/") })
        assertFalse(File(dir, "zypak-wrapper").exists())
    }

    @Test fun preloadsStayOutOfSandboxesWithAnOlderGlibc() {
        val base = Files.createTempDirectory("glibc").toFile()
        try {
            val rootfs = File(base, "rootfs")
            File(rootfs, "usr/local/lib").mkdirs()
            File(rootfs, "etc").mkdirs()
            File(rootfs, "etc/ld.so.preload").writeText("/usr/local/lib/libone.so\n/usr/local/lib/libtwo.so\n")
            File(rootfs, "usr/local/lib/libone.so").writeText("x GLIBC_2.17 y GLIBC_2.34 z")
            File(rootfs, "usr/local/lib/libtwo.so").writeText("GLIBC_2.38 GLIBC_2.25")
            val old = File(base, "old-libc").apply { writeText("GNU C Library (Ubuntu GLIBC 2.23-0ubuntu11) stable release version 2.23, by Roland") }
            val new = File(base, "new-libc").apply { writeText("GNU C Library (Ubuntu GLIBC 2.43-0ubuntu1) stable release version 2.43.") }
            val same = File(base, "same-libc").apply { writeText("stable release version 2.38.") }
            assertFalse(BwrapSpawner.preloadFits(rootfs.path, old.path))
            assertTrue(BwrapSpawner.preloadFits(rootfs.path, new.path))
            assertTrue(BwrapSpawner.preloadFits(rootfs.path, same.path))
            assertTrue(BwrapSpawner.preloadFits(rootfs.path, File(base, "missing").path))
        } finally {
            base.deleteRecursively()
        }
    }
}
