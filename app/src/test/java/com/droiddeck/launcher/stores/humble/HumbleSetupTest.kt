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

    @Test fun bundleLinksMayNotLeaveTheGameFolder() {
        val bytes = java.io.ByteArrayOutputStream()
        org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream(bytes).use { z ->
            fun file(name: String, text: String) { z.putArchiveEntry(org.apache.commons.compress.archivers.zip.ZipArchiveEntry(name)); z.write(text.toByteArray()); z.closeArchiveEntry() }
            fun link(name: String, to: String) {
                val e = org.apache.commons.compress.archivers.zip.ZipArchiveEntry(name).apply { unixMode = 0xA1FF }
                z.putArchiveEntry(e); z.write(to.toByteArray()); z.closeArchiveEntry()
            }
            file("scripts/mojosetup_mainline.lua", "--")
            file("data/lib64/libgame.so.1", "so")
            link("data/lib64/libgame.so", "libgame.so.1")
            link("data/escape", "../../../../etc/passwd")
            link("data/absolute", "/etc/passwd")
        }
        val bundle = tmp.newFile("links.sh").apply { writeBytes("#!/bin/sh\n".toByteArray() + bytes.toByteArray()) }
        val out = tmp.newFolder("links")
        assertTrue(HumbleSetup.mojo(bundle, out, AtomicBoolean(false)) { _, _ -> })
        assertTrue(java.nio.file.Files.isSymbolicLink(File(out, "lib64/libgame.so").toPath()))
        assertFalse(java.nio.file.Files.exists(File(out, "escape").toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assertFalse(java.nio.file.Files.exists(File(out, "absolute").toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
    }

    @Test fun aZip64BundleOpensAtItsRealStart() {
        val bytes = java.io.ByteArrayOutputStream()
        org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream(bytes).use { z ->
            z.setUseZip64(org.apache.commons.compress.archivers.zip.Zip64Mode.Always)
            for ((name, text) in listOf("scripts/mojosetup_mainline.lua" to "--", "data/game.x86_64" to "elf")) {
                z.putArchiveEntry(org.apache.commons.compress.archivers.zip.ZipArchiveEntry(name)); z.write(text.toByteArray()); z.closeArchiveEntry()
            }
        }
        val stub = "#!/bin/sh\nexit 0\n".toByteArray()
        val bundle = tmp.newFile("zip64.sh").apply { writeBytes(stub + bytes.toByteArray()) }
        assertEquals(stub.size.toLong(), HumbleSetup.embeddedZipOffset(bundle))
        val out = tmp.newFolder("zip64")
        assertTrue(HumbleSetup.mojo(bundle, out, AtomicBoolean(false)) { _, _ -> })
        assertEquals("elf", File(out, "game.x86_64").readText())
    }

    @Test fun aZipCommentHoldingAnEndSignatureIsNotTheEnd() {
        val bytes = java.io.ByteArrayOutputStream()
        ZipOutputStream(bytes, Charsets.ISO_8859_1).use { z ->
            z.setComment(String(byteArrayOf(0x50, 0x4B, 0x05, 0x06) + ByteArray(18), Charsets.ISO_8859_1))
            for ((name, text) in listOf("scripts/mojosetup_mainline.lua" to "--", "data/game.x86_64" to "elf")) { z.putNextEntry(ZipEntry(name)); z.write(text.toByteArray()); z.closeEntry() }
        }
        val stub = "#!/bin/sh\n".toByteArray()
        val bundle = tmp.newFile("comment.sh").apply { writeBytes(stub + bytes.toByteArray()) }
        assertEquals(stub.size.toLong(), HumbleSetup.embeddedZipOffset(bundle))
    }

    @Test fun aSaturatedFakeEndRecordInTheCommentIsSkipped() {
        val bytes = java.io.ByteArrayOutputStream()
        val fake = java.nio.ByteBuffer.allocate(22).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            .putInt(0x06054b50).putShort(0).putShort(0).putShort(1).putShort(1).putInt(-1).putInt(-1).putShort(0).array()
        ZipOutputStream(bytes, Charsets.ISO_8859_1).use { z ->
            z.setComment(String(fake, Charsets.ISO_8859_1))
            for ((name, text) in listOf("scripts/mojosetup_mainline.lua" to "--", "data/game.x86_64" to "elf")) { z.putNextEntry(ZipEntry(name)); z.write(text.toByteArray()); z.closeEntry() }
        }
        val stub = "#!/bin/sh\n".toByteArray()
        val zipped = bytes.toByteArray()
        val tail = java.nio.ByteBuffer.wrap(zipped, zipped.size - 22, 22).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        assertEquals(0x06054b50, tail.getInt(zipped.size - 22))
        assertEquals(-1, tail.getInt(zipped.size - 22 + 12))
        val bundle = tmp.newFile("saturated.sh").apply { writeBytes(stub + zipped) }
        assertEquals(stub.size.toLong(), HumbleSetup.embeddedZipOffset(bundle))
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
