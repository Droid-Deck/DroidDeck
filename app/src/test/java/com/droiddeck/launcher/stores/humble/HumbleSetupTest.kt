package com.droiddeck.launcher.stores.humble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class HumbleSetupTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun zip(vararg entries: Pair<String, String>): ByteArray = ByteArrayOutputStream().also { bytes ->
        ZipOutputStream(bytes).use { z -> for ((name, text) in entries) { z.putNextEntry(ZipEntry(name)); z.write(text.toByteArray()); z.closeEntry() } }
    }.toByteArray()

    @Test fun aMojoSetupBundleUnpacksItsDataFolder() {
        val stub = "#!/bin/sh\necho installer\nexit 0\n".toByteArray() + ByteArray(4000) { 7 }
        val bundle = tmp.newFile("game.sh").apply {
            writeBytes(stub + zip("scripts/mojosetup_mainline.lua" to "--", "data/game.x86_64" to "elf", "data/lib/a.so" to "so", "guis/x" to "gui"))
        }
        assertEquals(stub.size.toLong(), HumbleSetup.embeddedZipOffset(bundle))
        val out = tmp.newFolder("out")
        assertTrue(HumbleSetup.mojo(bundle, out, AtomicBoolean(false)) { _, _ -> })
        assertEquals("elf", File(out, "game.x86_64").readText())
        assertEquals("so", File(out, "lib/a.so").readText())
        assertFalse(File(out, "guis").exists())
        assertEquals("script", HumbleSetup.kind(bundle))
    }

    @Test fun aPlainScriptIsNotABundle() {
        val script = tmp.newFile("run.sh").apply { writeText("#!/bin/sh\necho hi\n") }
        assertNull(HumbleSetup.embeddedZipOffset(script))
        assertFalse(HumbleSetup.mojo(script, tmp.newFolder("o"), AtomicBoolean(false)) { _, _ -> })
    }

    @Test fun aZipWithoutTheMojoScriptIsNotABundle() {
        val other = tmp.newFile("x.bin").apply { writeBytes("#!/bin/sh\n".toByteArray() + zip("data/a" to "a")) }
        assertFalse(HumbleSetup.mojo(other, tmp.newFolder("o2"), AtomicBoolean(false)) { _, _ -> })
    }

    @Test fun setupProgramsAreToldApart() {
        val inno = tmp.newFile("setup.exe").apply { writeBytes("MZ".toByteArray() + ByteArray(70000) + "Inno Setup Setup Data (6.2.0)".toByteArray()) }
        val nsis = tmp.newFile("nsis.exe").apply { writeBytes("MZ".toByteArray() + ByteArray(2 * 1024 * 1024 - 3) + byteArrayOf(0xEF.toByte(), 0xBE.toByte(), 0xAD.toByte(), 0xDE.toByte()) + "NullsoftInst".toByteArray()) }
        val plain = tmp.newFile("game.exe").apply { writeBytes("MZ".toByteArray() + ByteArray(100)) }
        assertEquals("inno", HumbleSetup.kind(inno))
        assertEquals("nsis", HumbleSetup.kind(nsis))
        assertEquals("pe", HumbleSetup.kind(plain))
    }
}
