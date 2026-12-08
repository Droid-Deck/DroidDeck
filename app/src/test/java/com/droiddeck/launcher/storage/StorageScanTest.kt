package com.droiddeck.launcher.storage

import com.droiddeck.launcher.session.SessionPrefs
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class StorageScanTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @Test fun eachClientsLeftoversAreCheckedAgainstItsOwnGames() {
        SessionPrefs.setGameStorage(app, SessionPrefs.GAME_STORAGE_OFF, "")
        val arm = SessionPrefs.steamRoot(app, "arm64")
        val x64 = SessionPrefs.steamRoot(app, "x86_64")
        File(arm, "steamapps/compatdata/10").mkdirs()
        File(arm, "steamapps/appmanifest_10.acf").writeText("\"appid\" \"10\"\n\"StateFlags\" \"4\"\n\"installdir\" \"Example\"\n")
        val removed = File(x64, "steamapps/compatdata/10").apply { mkdirs() }
        File(removed, "user.reg").writeText("x")

        val report = StorageScan.scan(app)
        assertTrue(report.leftoversChecked)
        assertEquals(listOf(removed.path), report.leftovers.map { it.prefix?.path })
    }

    @Test fun leftoverNonStubPrefixesResolveNamesInBatchFromAppinfo() {
        SessionPrefs.setGameStorage(app, SessionPrefs.GAME_STORAGE_OFF, "")
        val arm = SessionPrefs.steamRoot(app, "arm64")
        val p1 = File(arm, "steamapps/compatdata/1145360").apply { mkdirs() }
        File(p1, "user.reg").writeText("x")
        val p2 = File(arm, "steamapps/compatdata/2054970").apply { mkdirs() }
        File(p2, "user.reg").writeText("x")
        File(arm, "steamapps/compatdata/99999").mkdirs()

        val strings = listOf("appinfo", "common", "name")
        fun key(s: String) = java.nio.ByteBuffer.allocate(4).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(strings.indexOf(s)).array()
        val recs = java.io.ByteArrayOutputStream()
        for ((id, title) in listOf(1145360 to "Hades", 2054970 to "Dragon's Dogma 2")) {
            val kv = java.io.ByteArrayOutputStream().apply {
                write(0x00); write(key("appinfo"))
                write(0x00); write(key("common"))
                write(0x01); write(key("name")); write(title.toByteArray()); write(0)
                write(0x08); write(0x08); write(0x08)
            }.toByteArray()
            val body = ByteArray(60) + kv
            recs.write(java.nio.ByteBuffer.allocate(8).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(id).putInt(body.size).array())
            recs.write(body)
        }
        recs.write(ByteArray(4))
        val recBytes = recs.toByteArray()
        val table = java.io.ByteArrayOutputStream().apply {
            write(java.nio.ByteBuffer.allocate(4).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(strings.size).array())
            strings.forEach { write(it.toByteArray()); write(0) }
        }.toByteArray()
        val head = java.nio.ByteBuffer.allocate(16).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            .putInt(0x07564429).putInt(1).putLong(16L + recBytes.size).array()
        File(arm, "appcache/appinfo.vdf").apply {
            parentFile!!.mkdirs()
            writeBytes(head + recBytes + table)
        }

        val report = StorageScan.scan(app)
        val byId = report.leftovers.associateBy { it.appId }
        assertEquals("Hades", byId.getValue(1145360L).name)
        assertEquals("Dragon's Dogma 2", byId.getValue(2054970L).name)
        assertEquals(null, byId.getValue(99999L).name)
    }
}
