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
        GuestWorkers.withHook(env, root)
        assertEquals("${File(root, "usr/lib/libpre.so").path}:${File(root, NativeGuest.HOOK).path}", env["LD_PRELOAD"])
        assertEquals("/usr/lib/libpre.so", env["DDNATV_PRELOAD"])
    }

    @Test
    fun aProgramsOwnPreloadStaysAfterTheChain() {
        val root = root()
        val env = linkedMapOf("LD_PRELOAD" to "/opt/own.so")
        GuestWorkers.withHook(env, root)
        assertEquals("${File(root, "usr/lib/libpre.so").path}:${File(root, NativeGuest.HOOK).path}:/opt/own.so", env["LD_PRELOAD"])
    }

    @Test
    fun aPreloadThatHasTheHookIsLeftAlone() {
        val root = root()
        val env = linkedMapOf("LD_PRELOAD" to "/data/data/x/files/linuxfs/usr/lib/libddnatv-hook.so")
        GuestWorkers.withHook(env, root)
        assertEquals("/data/data/x/files/linuxfs/usr/lib/libddnatv-hook.so", env["LD_PRELOAD"])
    }

    @Test
    fun aSpaceSeparatedPreloadWithTheHookIsLeftAlone() {
        val root = root()
        val preload = "/opt/first.so /data/data/x/files/linuxfs/usr/lib/libddnatv-hook.so /opt/last.so"
        val env = linkedMapOf("LD_PRELOAD" to preload)
        GuestWorkers.withHook(env, root)
        assertEquals(preload, env["LD_PRELOAD"])
    }

    @Test
    fun aBareHookNameIsLeftAlone() {
        val root = root()
        val env = linkedMapOf("LD_PRELOAD" to "/opt/own.so:libddnatv-hook.so")
        GuestWorkers.withHook(env, root)
        assertEquals("/opt/own.so:libddnatv-hook.so", env["LD_PRELOAD"])
    }
}
