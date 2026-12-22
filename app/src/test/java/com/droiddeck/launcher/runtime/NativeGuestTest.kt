package com.droiddeck.launcher.runtime

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeGuestTest {
    private fun rootWithLoader(): File = Files.createTempDirectory("native-root").toFile().also {
        File(it, "usr/lib").mkdirs()
        File(it, "usr/lib/ld-linux-aarch64.so.1").writeText("")
    }

    @Test
    fun aRuntimeStillToBeInstalledRunsTheNextSessionNatively() {
        val empty = Files.createTempDirectory("native-root").toFile()
        assertTrue(NativeGuest.willRun(empty, installed = false))
        assertEquals(false, NativeGuest.willRun(empty, installed = true))
        assertTrue(NativeGuest.willRun(rootWithLoader(), installed = true))
    }

    @Test
    fun theSeccompSwitchNamesAHelperAndItsArgumentsInTheRootfs() {
        val root = Files.createTempDirectory("rootfs").toFile()
        assertEquals(null, NativeGuest.simulator(root))
        File(root, "usr/local/bin").mkdirs()
        File(root, "usr/local/bin/seccomp-sim").writeText("")
        File(root, "etc/droiddeck").mkdirs()
        File(root, "etc/droiddeck/seccomp-sim").writeText("/usr/local/bin/seccomp-sim -f /etc/droiddeck/app.bpf\n")
        assertEquals(listOf(File(root, "usr/local/bin/seccomp-sim").path, "-f", File(root, "etc/droiddeck/app.bpf").path),
            NativeGuest.simulator(root))
        File(root, "etc/droiddeck/seccomp-sim").writeText("/usr/local/bin/missing")
        assertEquals(null, NativeGuest.simulator(root))
    }

    @Test
    fun aWorkingDirectoryInAMountIsItsSource() {
        val root = Files.createTempDirectory("rootfs").toFile()
        val storage = Files.createTempDirectory("storage").toFile()
        File(root, "root").mkdirs()
        // a mount spec is "src:dst"; Windows' drive letters cannot be written in one
        org.junit.Assume.assumeFalse(storage.path.contains(':'))
        val binds = listOf("${storage.path}:/root/Storage", "/proc")
        assertEquals(storage, NativeGuest.workingDirectory(root, binds, "/root/Storage"))
        assertEquals(File(root, "root"), NativeGuest.workingDirectory(root, binds, "/root"))
        assertEquals(root, NativeGuest.workingDirectory(root, binds, "/nowhere"))
    }

    @Test
    fun aWorkerShellKeepsTheHookWhateverPreloadTheCallerSet() {
        val root = rootWithLoader()
        val hook = NativeGuest.hook(root).path
        assertEquals(hook, NativeGuest.preloadWithHook(root, null))
        assertEquals(hook, NativeGuest.preloadWithHook(root, " "))
        assertEquals("/r/session.so:/r/user.so:$hook", NativeGuest.preloadWithHook(root, "/r/session.so /r/user.so"))
        assertEquals("$hook.extra:$hook", NativeGuest.preloadWithHook(root, "$hook.extra"))
        assertEquals("/r/session.so:$hook /r/user.so", NativeGuest.preloadWithHook(root, "/r/session.so:$hook /r/user.so"))
    }

    @Test
    fun commandRunsTheProgramThroughTheRootfsLoader() {
        val root = rootWithLoader()
        val command = NativeGuest.command(root, "/usr/bin/env", listOf("-i", "A=1"))
        assertEquals(File(root, "usr/lib/ld-linux-aarch64.so.1").path, command[0])
        assertEquals(listOf("--library-path", NativeGuest.libraryPath(root), "--argv0", "env", File(root, "usr/bin/env").path, "-i", "A=1"), command.drop(1))
        assertTrue("LD_LIBRARY_PATH" !in NativeGuest.environment(root, "/usr/bin/env"))
    }

    @Test
    fun builderKeepsCallerLibraryPathAheadOfRootfsDirectories() {
        val root = rootWithLoader()
        val rootDirs = NativeGuest.libraryPath(root).split(':')
        val callerPath = "/custom/lib:${rootDirs[1]}:/other/lib"
        val builder = NativeGuest.builder(root, "/", listOf("/usr/bin/env"), mapOf("LD_LIBRARY_PATH" to callerPath))
        val command = builder.command()
        assertEquals(listOf("/custom/lib", rootDirs[1], "/other/lib") + rootDirs.filterNot { it == rootDirs[1] },
            command[command.indexOf("--library-path") + 1].split(':'))
        assertEquals(callerPath, builder.environment()["LD_LIBRARY_PATH"])
    }

    @Test
    fun builderPreservesEmptyCallerLibraryPathComponents() {
        val root = rootWithLoader()
        val rootPath = NativeGuest.libraryPath(root)
        for (callerPath in listOf(":/custom/lib", "/custom/lib:", ":/custom/lib::")) {
            val builder = NativeGuest.builder(root, "/", listOf("/usr/bin/env"), mapOf("LD_LIBRARY_PATH" to callerPath))
            val command = builder.command()
            assertEquals("$callerPath:$rootPath", command[command.indexOf("--library-path") + 1])
            assertEquals(callerPath, builder.environment()["LD_LIBRARY_PATH"])
        }
        for (env in listOf(emptyMap(), mapOf("LD_LIBRARY_PATH" to ""))) {
            val command = NativeGuest.builder(root, "/", listOf("/usr/bin/env"), env).command()
            assertEquals(rootPath, command[command.indexOf("--library-path") + 1])
        }
    }

    @Test
    fun mountsWithoutADestinationMapToThemselves() {
        val root = rootWithLoader()
        val env = NativeGuest.sessionEnvironment(root, listOf("/dev", "/a:/b"), "/usr/bin/env")
        assertEquals("/dev:/dev|/a:/b", env["DDNATV_BINDS"])
        assertEquals(root.path, env["DDNATV_ROOT"])
        assertTrue("LD_LIBRARY_PATH" !in env)
        assertTrue(env.getValue("LD_PRELOAD").replace(File.separatorChar, '/').endsWith("usr/lib/libddnatv-hook.so"))
    }

    @Test
    fun disablingLseKeepsItOutOfTheLoaderAndItsDescendants() {
        val root = rootWithLoader()
        val emulator = "/usr/lib/liblse_emu.so"
        val session = "/usr/lib/libddsession.so"
        listOf(emulator, session).forEach { File(root, it.removePrefix("/")).writeText("") }
        File(root, "etc/droiddeck").mkdirs()
        File(root, "etc/droiddeck/native-preload").writeText("$emulator\n$session\n")

        val enabled = NativeGuest.sessionEnvironment(root, emptyList(), "/usr/bin/env")
        assertEquals("1", enabled["LSE_EMU"])
        assertEquals("$emulator:$session", enabled["DDNATV_PRELOAD"])
        assertTrue(enabled.getValue("LD_PRELOAD").startsWith(File(root, emulator.removePrefix("/")).path + ":"))

        val disabled = NativeGuest.sessionEnvironment(root, emptyList(), "/usr/bin/env", lseEmu = "0")
        assertEquals("0", disabled["LSE_EMU"])
        assertEquals(session, disabled["DDNATV_PRELOAD"])
        assertEquals(listOf(File(root, session.removePrefix("/")).path, NativeGuest.hook(root).path),
            disabled.getValue("LD_PRELOAD").split(':'))
    }

    @Test
    fun theProgramTheLoaderRunsIsNamedInItsEnvironment() {
        val root = rootWithLoader()
        val program = NativeGuest.command(root, "/usr/bin/env", listOf("-i"))[5]
        assertEquals(program, NativeGuest.sessionEnvironment(root, listOf("/dev"), "/usr/bin/env")["DDNATV_REAL_EXE"])
        assertEquals(program, NativeGuest.environment(root, "/usr/bin/env")["DDNATV_REAL_EXE"])
        assertEquals(program, NativeGuest.builder(root, "/", listOf("/usr/bin/env", "-i"), emptyMap()).environment()["DDNATV_REAL_EXE"])
    }

    private val linkRoot = "/data/user/0/app/files/linuxfs"
    private val sdBinds = listOf(
        "/mnt/media_rw/CARD/files/steam:/mnt/droiddeck-sd",
        "/data/user/0/app/files/steam-libraries/x/steamapps/compatdata:/mnt/droiddeck-sd/steamapps/compatdata",
        "/storage/emulated/0",
    )

    @Test
    fun aDriveLinkToTheCardGetsItsGuestPathBack() {
        assertEquals("/mnt/droiddeck-sd", NativeGuest.guestLinkTarget("/mnt/media_rw/CARD/files/steam", linkRoot, sdBinds))
        assertEquals("/mnt/droiddeck-sd/steamapps/compatdata/1",
            NativeGuest.guestLinkTarget("/data/user/0/app/files/steam-libraries/x/steamapps/compatdata/1", linkRoot, sdBinds))
    }

    @Test
    fun aDriveLinkIntoTheRootfsGetsItsGuestPathBack() {
        assertEquals("/", NativeGuest.guestLinkTarget(linkRoot, linkRoot, sdBinds))
        assertEquals("/root/Games", NativeGuest.guestLinkTarget("$linkRoot/root/Games", linkRoot, sdBinds))
    }

    @Test
    fun guestPathsStayAsTheyAre() {
        assertEquals(null, NativeGuest.guestLinkTarget("/mnt/droiddeck-sd", linkRoot, sdBinds))
        assertEquals(null, NativeGuest.guestLinkTarget("/", linkRoot, sdBinds))
        assertEquals(null, NativeGuest.guestLinkTarget("../drive_c", linkRoot, sdBinds))
        assertEquals(null, NativeGuest.guestLinkTarget("/storage/emulated/0/Games", linkRoot, sdBinds))
    }

    @Test
    fun aSiblingOfAMountSourceIsNotPartOfIt() {
        assertEquals(null, NativeGuest.guestLinkTarget("/mnt/media_rw/CARD/files/steamx", linkRoot, sdBinds))
        assertEquals(null, NativeGuest.guestLinkTarget("${linkRoot}x/root", linkRoot, sdBinds))
    }

    @Test
    fun theFirstOfMountsSharingASourceIsTheGuestPath() {
        val binds = sdBinds + "/data/user/0/app/files/steam-libraries/x/steamapps/compatdata:/mnt/bannerlator-sd/steamapps/compatdata"
        assertEquals("/mnt/droiddeck-sd/steamapps/compatdata/2",
            NativeGuest.guestLinkTarget("/data/user/0/app/files/steam-libraries/x/steamapps/compatdata/2", linkRoot, binds))
    }

    @Test
    fun aRuntimeWhoseLdSoConfListsOnlyItsDirectoriesIncludesTheRunpathDirectories() {
        val root = rootWithLoader()
        File(root, "etc").mkdirs()
        File(root, "etc/ld.so.conf").writeText("/usr/local/lib\n/usr/lib\n/usr/lib32")
        NativeGuest.syncLibraryDirs(root)
        assertEquals("/usr/local/lib\n/usr/lib\n/usr/lib32\ninclude /etc/ld.so.conf.d/zz-droiddeck-native.conf\n",
            File(root, "etc/ld.so.conf").readText())
        NativeGuest.syncLibraryDirs(root)
        assertEquals(1, File(root, "etc/ld.so.conf").readLines().count { it.startsWith("include") })
    }

    @Test
    fun aRuntimeThatAlreadyIncludesLdSoConfDKeepsItsLdSoConf() {
        val root = rootWithLoader()
        File(root, "etc").mkdirs()
        val ubuntu = "include /etc/ld.so.conf.d/*.conf\n\n"
        File(root, "etc/ld.so.conf").writeText(ubuntu)
        NativeGuest.syncLibraryDirs(root)
        assertEquals(ubuntu, File(root, "etc/ld.so.conf").readText())
    }

    @Test
    fun anIncludeReachesTheRunpathConfThroughAbsoluteAndRelativePatterns() {
        val conf = "/etc/ld.so.conf.d/zz-droiddeck-native.conf"
        assertTrue(NativeGuest.ldConfIncludes("include /etc/ld.so.conf.d/*.conf", conf))
        assertTrue(NativeGuest.ldConfIncludes("include ld.so.conf.d/*.conf", conf))
        assertTrue(NativeGuest.ldConfIncludes("/usr/lib\ninclude\t/etc/other.conf  /etc/ld.so.conf.d/zz-*.conf", conf))
        assertFalse(NativeGuest.ldConfIncludes("/usr/local/lib\n/usr/lib\n", conf))
        assertFalse(NativeGuest.ldConfIncludes("# include /etc/ld.so.conf.d/*.conf", conf))
        assertFalse(NativeGuest.ldConfIncludes("include /etc/ld.so.conf.d/*.cfg", conf))
        assertFalse(NativeGuest.ldConfIncludes("include /usr/lib/ld.so.conf.d/*.conf", conf))
    }

    @Test
    fun anIncludeTheHookCannotExpandDoesNotCountAsReachingTheRunpathConf() {
        val conf = "/etc/ld.so.conf.d/zz-droiddeck-native.conf"
        assertFalse(NativeGuest.ldConfIncludes("include /etc/ld.so.conf*/*.conf", conf))
        assertFalse(NativeGuest.ldConfIncludes("include /etc/*/zz-droiddeck-native.conf", conf))
        assertFalse(NativeGuest.ldConfIncludes("include /etc/ld.so.conf.d/{zz-droiddeck-native,other}.conf", conf))
        assertFalse(NativeGuest.ldConfIncludes("include /etc/ld.so.conf.d/", conf))
        assertTrue(NativeGuest.ldConfIncludes("include /etc/ld.so.conf.d/zz-droiddeck-native.conf", conf))
        assertTrue(NativeGuest.ldConfIncludes("include /etc//ld.so.conf.d/z[a-z]-*.conf", conf))
    }
}
