package com.droiddeck.launcher.runtime

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Test

class GuestWorkersHookTest {
    private fun root(): File = Files.createTempDirectory("guest").toFile().apply {
        File(this, "usr/lib/libpre.so").apply { parentFile!!.mkdirs(); writeText("") }
        File(this, "etc/droiddeck").mkdirs()
        File(this, "etc/droiddeck/native-preload").writeText("/usr/lib/libpre.so\n")
    }

    @Test
    fun aHandoffWithoutLdPreloadGetsTheSessionChainBack() {
        val root = root()
        val env = linkedMapOf("DDNATV_ROOT" to root.path)
        GuestWorkers.prepareHandoffEnvironment(env, root, "/usr/bin/bash", listOf("bash"))
        assertEquals("${File(root, "usr/lib/libpre.so").path}:${File(root, NativeGuest.HOOK).path}", env["LD_PRELOAD"])
        assertEquals("/usr/lib/libpre.so", env["DDNATV_PRELOAD"])
    }

    @Test
    fun aProgramsOwnPreloadStaysAfterTheChain() {
        val root = root()
        val env = linkedMapOf("LD_PRELOAD" to "/opt/own.so")
        GuestWorkers.prepareHandoffEnvironment(env, root, "/usr/bin/bash", listOf("bash"))
        assertEquals("${File(root, "usr/lib/libpre.so").path}:${File(root, NativeGuest.HOOK).path}:/opt/own.so", env["LD_PRELOAD"])
    }

    @Test
    fun aLaunchOptionsOwnPreloadListKeepsTheHook() {
        val root = root()
        val chain = "${File(root, "usr/lib/libpre.so").path}:${File(root, NativeGuest.HOOK).path}"
        for ((preload, own) in listOf(" " to "", "/r/first.so /r/second.so" to ":/r/first.so:/r/second.so",
            "/r/libddnatv-hook.so.extra" to ":/r/libddnatv-hook.so.extra")) {
            val env = linkedMapOf("LD_PRELOAD" to preload)
            GuestWorkers.prepareHandoffEnvironment(env, root, "/usr/bin/bash", listOf("bash"))
            assertEquals(chain + own, env["LD_PRELOAD"])
        }
    }

    @Test
    fun aPreloadThatHasTheHookIsLeftAlone() {
        val root = root()
        val env = linkedMapOf("LD_PRELOAD" to "/data/data/x/files/linuxfs/usr/lib/libddnatv-hook.so")
        GuestWorkers.prepareHandoffEnvironment(env, root, "/usr/bin/bash", listOf("bash"))
        assertEquals("/data/data/x/files/linuxfs/usr/lib/libddnatv-hook.so", env["LD_PRELOAD"])
    }

    @Test
    fun aSpaceSeparatedPreloadWithTheHookIsLeftAlone() {
        val root = root()
        val preload = "/opt/first.so /data/data/x/files/linuxfs/usr/lib/libddnatv-hook.so /opt/last.so"
        val env = linkedMapOf("LD_PRELOAD" to preload)
        GuestWorkers.prepareHandoffEnvironment(env, root, "/usr/bin/bash", listOf("bash"))
        assertEquals(preload, env["LD_PRELOAD"])
    }

    @Test
    fun aBareHookNameIsLeftAlone() {
        val root = root()
        val env = linkedMapOf("LD_PRELOAD" to "/opt/own.so:libddnatv-hook.so")
        GuestWorkers.prepareHandoffEnvironment(env, root, "/usr/bin/bash", listOf("bash"))
        assertEquals("/opt/own.so:libddnatv-hook.so", env["LD_PRELOAD"])
    }

    @Test
    fun bionicWrappedHandoffKeepsTheLoaderVariablesInAndroidEnvArguments() {
        val root = root()
        val env = linkedMapOf("DDNATV_ROOT" to root.path, "PATH" to "/system/bin:/system/xbin")
        val argv = listOf("/system/bin/env", "LD_PRELOAD=/data/runtime/libexecshim.so",
            "LD_LIBRARY_PATH=/data/runtime/lib", "/system/bin/linker64", "/data/runtime/wineserver")
        val trimmed = env.toMap()
        GuestWorkers.prepareHandoffEnvironment(env, root, "/system/bin/env", argv)
        assertEquals(trimmed, env)
        assertEquals(listOf("/system/bin/env", "LD_PRELOAD=/data/runtime/libexecshim.so",
            "LD_LIBRARY_PATH=/data/runtime/lib", "/system/bin/linker64", "/data/runtime/wineserver"), argv)
    }

    @Test
    fun bionicWrappedHandoffMayCarryOnlyItsLibraryPath() {
        val root = root()
        val env = linkedMapOf("DDNATV_ROOT" to root.path)
        GuestWorkers.prepareHandoffEnvironment(env, root, "/system/bin/env",
            listOf("/system/bin/env", "LD_LIBRARY_PATH=/data/runtime/lib", "/system/bin/linker64", "/data/runtime/wineserver"))
        assertEquals(mapOf("DDNATV_ROOT" to root.path), env)
    }

    @Test
    fun aNativeGuestEnvHandoffStillGetsTheHook() {
        val root = root()
        val env = linkedMapOf("DDNATV_ROOT" to root.path)
        GuestWorkers.prepareHandoffEnvironment(env, root, "/usr/bin/env",
            listOf("/usr/bin/env", "LD_PRELOAD=/opt/native.so", "/usr/bin/gamescope"))
        assertEquals("${File(root, "usr/lib/libpre.so").path}:${File(root, NativeGuest.HOOK).path}", env["LD_PRELOAD"])
        assertEquals("/usr/lib/libpre.so", env["DDNATV_PRELOAD"])
    }

    @Test
    fun anAndroidEnvWithoutLoaderAssignmentsKeepsTheNativeWorkerHook() {
        val root = root()
        val env = linkedMapOf("DDNATV_ROOT" to root.path)
        GuestWorkers.prepareHandoffEnvironment(env, root, "/system/bin/env",
            listOf("/system/bin/env", "/system/bin/echo", "LD_PRELOAD=not-an-assignment"))
        assertEquals("${File(root, "usr/lib/libpre.so").path}:${File(root, NativeGuest.HOOK).path}", env["LD_PRELOAD"])
    }
}
