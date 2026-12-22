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
    fun aHandoffGetsThePhoneFoldersBackOnlyWithTheirMounts() {
        val root = root()
        val bridge = "sock|/data/x/phonefolders|/storage/emulated/0/Documents=k"
        NativeGuest.phoneBridge = bridge
        try {
            val env = linkedMapOf("DDNATV_BINDS" to "/a:/b|/data/x/phonefolders/k:/storage/emulated/0/Documents")
            GuestWorkers.prepareHandoffEnvironment(env, root, "/usr/bin/bash", listOf("bash"))
            assertEquals(bridge, env["DDNATV_PHONE_BRIDGE"])
            val without = linkedMapOf("DDNATV_BINDS" to "/a:/b")
            GuestWorkers.prepareHandoffEnvironment(without, root, "/usr/bin/bash", listOf("bash"))
            assertEquals(null, without["DDNATV_PHONE_BRIDGE"])
        } finally {
            NativeGuest.phoneBridge = null
        }
    }

    @Test
    fun aProgramsOwnPreloadStaysAfterTheChain() {
        val root = root()
        val env = linkedMapOf("LD_PRELOAD" to "/opt/own.so")
        GuestWorkers.prepareHandoffEnvironment(env, root, "/usr/bin/bash", listOf("bash"))
        assertEquals("${File(root, "usr/lib/libpre.so").path}:${File(root, NativeGuest.HOOK).path}:/opt/own.so", env["LD_PRELOAD"])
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
