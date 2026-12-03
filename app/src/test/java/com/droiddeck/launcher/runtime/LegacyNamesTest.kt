package com.droiddeck.launcher.runtime

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class LegacyNamesTest {
    private lateinit var root: File

    @Before fun setUp() { root = Files.createTempDirectory("rootfs").toFile() }
    @After fun tearDown() { root.deleteRecursively() }

    private fun write(path: String, text: String) = File(root, path).apply { parentFile?.mkdirs(); writeText(text) }
    private fun link(path: String) = Files.readSymbolicLink(File(root, path).toPath()).toString()
    private fun isLink(path: String) = Files.isSymbolicLink(File(root, path).toPath())

    @Test fun theImageEtcMovesAndTheOldPathStillReads() {
        write("etc/bannerlator/proc/stat", "cpu 1")
        write("etc/bannerlator/proc/pci_devices", "image")
        File(root, "etc/bannerlator/empty").mkdirs()
        write("etc/droiddeck/proc/pci_devices", "app")
        LegacyNames.migrateEtc(root)
        assertEquals("cpu 1", File(root, "etc/droiddeck/proc/stat").readText())
        assertEquals("app", File(root, "etc/droiddeck/proc/pci_devices").readText())
        assertTrue(File(root, "etc/droiddeck/empty").isDirectory)
        assertEquals("droiddeck", link("etc/bannerlator"))
        assertEquals("cpu 1", File(root, "etc/bannerlator/proc/stat").readText())
        LegacyNames.migrateEtc(root)
        assertEquals("cpu 1", File(root, "etc/droiddeck/proc/stat").readText())
        assertEquals("droiddeck", link("etc/bannerlator"))
    }

    @Test fun theEmptyStandInIsEmptiedAndThermalZonesGetTheirOwn() {
        write("etc/droiddeck/empty/thermal_zone26/temp", "")
        LegacyNames.migrateEtc(root)
        assertEquals(emptyList<String>(), File(root, "etc/droiddeck/empty").list()!!.toList())
        assertTrue(File(root, LegacyNames.NO_THERMAL).isDirectory)
    }

    @Test fun clearingTheEmptyStandInRemovesLinksWithoutTouchingWhatTheyPointAt() {
        write("home/keep/file", "kept")
        val links = File(root, "etc/droiddeck/empty").apply { mkdirs() }
        val made = runCatching {
            Files.createSymbolicLink(File(links, "dir").toPath(), File(root, "home/keep").toPath())
            Files.createSymbolicLink(File(links, "dangling").toPath(), File(root, "missing").toPath())
        }.isSuccess
        org.junit.Assume.assumeTrue("this file system cannot make symbolic links", made)
        LegacyNames.migrateEtc(root)
        assertEquals(emptyList<String>(), links.list()!!.toList())
        assertEquals("kept", File(root, "home/keep/file").readText())
    }

    @Test fun aLinkInPlaceOfTheEmptyStandInIsReplacedWithoutTouchingItsTarget() {
        write("home/keep/file", "kept")
        val empty = File(root, "etc/droiddeck/empty").also { it.parentFile!!.mkdirs() }
        val made = runCatching { Files.createSymbolicLink(empty.toPath(), File(root, "home/keep").toPath()) }.isSuccess
        org.junit.Assume.assumeTrue("this file system cannot make symbolic links", made)
        LegacyNames.migrateEtc(root)
        assertFalse(Files.isSymbolicLink(empty.toPath()))
        assertEquals(emptyList<String>(), empty.list()!!.toList())
        assertEquals("kept", File(root, "home/keep/file").readText())
    }

    @Test fun aFreshRuntimeGetsNoOldNames() {
        write("usr/local/bin/droiddeck-session", "new")
        LegacyNames.migrateRootfs(root)
        assertTrue(File(root, "etc/droiddeck/empty").isDirectory)
        assertFalse(File(root, "etc/bannerlator").exists() || isLink("etc/bannerlator"))
        assertFalse(File(root, "usr/local/bin/bannerlator-session").exists() || isLink("usr/local/bin/bannerlator-session"))
    }

    @Test fun oldScriptsBecomeLinksToTheNewOnes() {
        write("usr/local/bin/bannerlator-session", "old")
        write("usr/local/bin/droiddeck-session", "new")
        write("usr/local/bin/bannerlator-appimage-run", "old")
        write("usr/local/bin/droiddeck-appimage-run", "new")
        write("usr/local/bin/droiddeck-bwrap", "new")
        LegacyNames.migrateRootfs(root)
        assertEquals("droiddeck-session", link("usr/local/bin/bannerlator-session"))
        assertEquals("new", File(root, "usr/local/bin/bannerlator-session").readText())
        assertEquals("droiddeck-appimage-run", link("usr/local/bin/bannerlator-appimage-run"))
        assertFalse(isLink("usr/local/bin/bannerlator-bwrap"))
        LegacyNames.migrateRootfs(root)
        assertEquals("new", File(root, "usr/local/bin/bannerlator-session").readText())
        assertFalse(File(root, "usr/local/bin/bannerlator-session.link").exists())
    }

    @Test fun generatedFilesMoveOnceAndMenuEntriesPointAtTheNewScripts() {
        write("etc/bannerlator-net", "wlan0")
        write("etc/bannerlator-network.json", "{}")
        write("etc/droiddeck-network.json", "{\"new\":1}")
        write("usr/local/share/bannerlator/system-bus.conf", "<busconfig/>")
        write("usr/local/share/applications/droiddeck-appimage-emulator.desktop",
            "[Desktop Entry]\nExec=/usr/local/bin/bannerlator-appimage-run /opt/appimages/user/emulator %U\n")
        write("usr/local/share/applications/firefox.desktop", "Exec=/usr/local/bin/bannerlator-steam-launch\n")
        LegacyNames.migrateRootfs(root)
        assertEquals("wlan0", File(root, "etc/droiddeck-net").readText())
        assertFalse(File(root, "etc/bannerlator-net").exists())
        assertEquals("{\"new\":1}", File(root, "etc/droiddeck-network.json").readText())
        assertFalse(File(root, "etc/bannerlator-network.json").exists())
        assertEquals("<busconfig/>", File(root, "usr/local/share/droiddeck/system-bus.conf").readText())
        assertEquals("droiddeck", link("usr/local/share/bannerlator"))
        assertEquals("[Desktop Entry]\nExec=/usr/local/bin/droiddeck-appimage-run /opt/appimages/user/emulator %U\n",
            File(root, "usr/local/share/applications/droiddeck-appimage-emulator.desktop").readText())
        assertEquals("Exec=/usr/local/bin/bannerlator-steam-launch\n",
            File(root, "usr/local/share/applications/firefox.desktop").readText())
    }

    @Test fun catalogAppImageMenusStartThroughTheSharedLauncher() {
        write("usr/share/applications/droiddeck-rpcs3.desktop",
            "[Desktop Entry]\nName=RPCS3\nExec=env APPIMAGE_EXTRACT_AND_RUN=1 /opt/appimages/rpcs3.AppImage\nCategories=Emulator;\n")
        write("usr/share/applications/droiddeck-steam-x64.desktop", "[Desktop Entry]\nExec=droiddeck-steam-x64\n")
        write("usr/share/applications/other.desktop", "Exec=env APPIMAGE_EXTRACT_AND_RUN=1 /opt/appimages/other.AppImage\n")
        LegacyNames.migrateRootfs(root)
        LegacyNames.migrateRootfs(root)
        assertEquals("[Desktop Entry]\nName=RPCS3\nExec=/usr/local/bin/droiddeck-appimage-exec /opt/appimages/rpcs3.AppImage\nCategories=Emulator;\n",
            File(root, "usr/share/applications/droiddeck-rpcs3.desktop").readText())
        assertEquals("[Desktop Entry]\nExec=droiddeck-steam-x64\n", File(root, "usr/share/applications/droiddeck-steam-x64.desktop").readText())
        assertEquals("Exec=env APPIMAGE_EXTRACT_AND_RUN=1 /opt/appimages/other.AppImage\n",
            File(root, "usr/share/applications/other.desktop").readText())
    }

    @Test fun homeMarkersKeepTheirStateAndRetiredLibrariesGo() {
        write("root/.bl-lossless-asked", "1")
        write("root/.bl-compat-pending", "550\n")
        write("root/.dd-seed-beat", "new")
        write("root/.bl-seed-beat", "old")
        write("usr/local/lib/libblsession.so", "old")
        write("usr/local/lib/droiddeck-fex/x86_64/libblsession.so", "old")
        write("usr/local/lib/libddsession.so", "new")
        LegacyNames.migrateRootfs(root)
        assertEquals("1", File(root, "root/.dd-lossless-asked").readText())
        assertEquals("550\n", File(root, "root/.dd-compat-pending").readText())
        assertEquals("new", File(root, "root/.dd-seed-beat").readText())
        assertFalse(File(root, "root/.bl-lossless-asked").exists())
        assertFalse(File(root, "root/.bl-seed-beat").exists())
        assertFalse(File(root, "usr/local/lib/libblsession.so").exists())
        assertFalse(File(root, "usr/local/lib/droiddeck-fex/x86_64/libblsession.so").exists())
        assertEquals("new", File(root, "usr/local/lib/libddsession.so").readText())
    }

    @Test fun queuedRequestsUnderBothNamesAreAllKept() {
        write("root/.bl-proton-extra", "ge")
        write("root/.dd-proton-extra", "em\n")
        LegacyNames.migrateRootfs(root)
        assertEquals("em\nge\n", File(root, "root/.dd-proton-extra").readText())
        assertFalse(File(root, "root/.bl-proton-extra").exists())
    }

    @Test fun queuedRequestsStaySeparateWhenTheNewQueueIsUnterminated() {
        write("root/.bl-proton-extra", "ge\n")
        write("root/.dd-proton-extra", "cachyos")
        write("root/.bl-steam-urls", "steam://run/440")
        write("root/.dd-steam-urls", "steam://run/570")
        LegacyNames.migrateRootfs(root)
        assertEquals("cachyos\nge\n", File(root, "root/.dd-proton-extra").readText())
        assertEquals("steam://run/570\nsteam://run/440\n", File(root, "root/.dd-steam-urls").readText())
    }
}
