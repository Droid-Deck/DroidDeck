package com.droiddeck.launcher.frontend

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SteamAppInfoTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun file() = File(tmp.newFolder(), "appinfo.vdf")

    private fun le(size: Int) = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)

    private fun writeV28(
        file: File, appId: Int, name: String, controller: String? = null, embedded: Int? = null,
        duplicate: Pair<String, Int>? = null,
    ) {
        val kv = ByteArrayOutputStream().apply {
            fun cstring(s: String) { write(s.toByteArray()); write(0) }
            write(0x00); cstring("appinfo")
            if (embedded != null) {
                write(0x02); cstring("AppID"); write(le(4).putInt(embedded).array())
            }
            if (duplicate != null) {
                write(0x01); cstring(duplicate.first); cstring(duplicate.second.toString())
            }
            write(0x00); cstring("common")
            write(0x01); cstring("name"); cstring(name)
            if (controller != null) {
                write(0x01); cstring("controller_support"); cstring(controller)
            }
            write(0x08); write(0x08); write(0x08)
        }.toByteArray()
        val body = ByteArray(60) + kv
        val out = le(8 + 8 + body.size + 4).putInt(0x07564428).putInt(1).putInt(appId).putInt(body.size).put(body).putInt(0)
        file.writeBytes(out.array())
    }

    @Test fun controllerSupportComesOnlyFromAnExplicitLocalValueForThisApp() {
        val file = file()
        assertNull(SteamAppInfo.controllerSupport(file, 42))
        for (support in SteamAppInfo.ControllerSupport.entries) {
            writeV28(file, 42, "Game", support.name.lowercase())
            assertEquals(support, SteamAppInfo.controllerSupport(file, 42))
            assertNull(SteamAppInfo.controllerSupport(file, 43))
        }
        writeV28(file, 42, "Game", "unknown")
        assertNull(SteamAppInfo.controllerSupport(file, 42))
        writeV28(file, 42, "Game")
        assertNull(SteamAppInfo.controllerSupport(file, 42))
        writeV28(file, 42, "Game", "none")
        val corrupt = file.readBytes()
        corrupt[corrupt.lastIndex - 4] = 17
        file.writeBytes(corrupt)
        assertNull(SteamAppInfo.controllerSupport(file, 42))
        file.writeBytes(corrupt.copyOf(25))
        assertNull(SteamAppInfo.controllerSupport(file, 42))
    }

    @Test fun binaryRecordMustAgreeWithItsEmbeddedAppId() {
        val file = file()
        writeV28(file, 42, "Other", "full", embedded = 43)
        assertNull(SteamAppInfo.controllerSupport(file, 42))
        assertNull(SteamAppInfo.controllerSupport(file, 43))
        assertNull(SteamAppInfo.read(file, 42))
        writeV28(file, 42, "Matching", "full", embedded = 42)
        assertEquals(SteamAppInfo.ControllerSupport.FULL, SteamAppInfo.controllerSupport(file, 42))
    }

    @Test fun duplicateBinaryAppIdsCannotHideAConflictInEitherOrder() {
        for (key in listOf("AppID", "appid", "APPID")) {
            for ((first, second) in listOf(43 to 42, 42 to 43, 42 to 42)) {
                val file = file()
                writeV28(file, 42, "Game", "full", embedded = first, duplicate = key to second)
                assertNull(SteamAppInfo.controllerSupport(file, 42))
                assertNull(SteamAppInfo.read(file, 42))
            }
        }
    }

    @Test fun mixedCaseBinaryKeysAreRecognised() {
        val file = file()
        writeV28(file, 42, "Game", "PaRtIaL")
        file.writeBytes(file.readBytes().toString(Charsets.ISO_8859_1)
            .replace("appinfo", "AppInfo").replace("common", "Common")
            .replace("controller_support", "CONTROLLER_Support").toByteArray(Charsets.ISO_8859_1))
        assertEquals(SteamAppInfo.ControllerSupport.PARTIAL, SteamAppInfo.controllerSupport(file, 42))
    }

    @Test fun textKeyValuesRequireMatchingAppIdAndWellFormedBoundedInput() {
        val file = file()
        val common = """"Common" { "Controller_Support" "FuLL" }"""
        for (text in listOf(""" "AppInfo" { "AppID" "42" $common } """, "42 { $common }", "appinfo { 42 { $common } }")) {
            file.writeText(text)
            assertEquals(SteamAppInfo.ControllerSupport.FULL, SteamAppInfo.controllerSupport(file, 42))
            assertNull(SteamAppInfo.controllerSupport(file, 41))
        }
        for (text in listOf(
            "AppInfo { $common }", "42 { appid 43 $common }", "AppInfo { appid 43 $common }",
            "42 { $common", "42 { $common } }", "42 { $common } trailing \"",
            "42 { $common }" + " ".repeat(2 * 1024 * 1024), "a { ".repeat(100) + "}".repeat(100),
        )) {
            file.writeText(text)
            assertNull(SteamAppInfo.controllerSupport(file, 42))
        }
    }

    @Test fun anAppInTheClientsCacheIsToldApartFromOneMissingFromIt() {
        val file = file()
        WinCompSourcesTest.writeAppinfo(file, 17470)
        assertEquals(true, SteamAppInfo.cached(file, 17470))
        assertEquals(false, SteamAppInfo.cached(file, 1145360))
    }

    @Test fun theOlderFormatWithoutAStringTableIsReadToo() {
        val file = file()
        writeV28(file, 17470, "Some Game")
        assertTrue(SteamAppInfo.cached(file, 17470)!!)
        assertFalse(SteamAppInfo.cached(file, 22330)!!)
        assertEquals("Some Game", SteamAppInfo.read(file, 17470)!!.name)
        assertNull(SteamAppInfo.read(file, 22330))
    }

    @Test fun aMissingOrUnknownCacheIsNotTakenAsMissingTheApp() {
        val missing = file()
        assertNull(SteamAppInfo.cached(missing, 17470))
        val newer = file().apply { writeBytes(le(16).putInt(0x0756442A).putInt(1).array()) }
        assertNull(SteamAppInfo.cached(newer, 17470))
        val garbage = file().apply { writeBytes(byteArrayOf(1, 2, 3)) }
        assertNull(SteamAppInfo.cached(garbage, 17470))
    }

    @Test fun aCacheCutShortBeforeTheAppIsNotTakenAsMissingIt() {
        val truncated = file().apply { writeBytes(le(24).putInt(0x07564428).putInt(1).putInt(220).putInt(1000).putLong(0).array()) }
        assertNull(SteamAppInfo.cached(truncated, 17470))
    }
}
