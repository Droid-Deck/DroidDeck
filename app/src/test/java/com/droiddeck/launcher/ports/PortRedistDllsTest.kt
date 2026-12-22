package com.droiddeck.launcher.ports

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PortRedistDllsTest {
    @get:Rule val temp = TemporaryFolder()

    private fun fakePe(machine: Int, wineMarker: String? = null): ByteArray {
        val peOffset = 0x80
        val out = ByteArray(peOffset + 16)
        out[0] = 'M'.code.toByte()
        out[1] = 'Z'.code.toByte()
        out[0x3c] = peOffset.toByte()
        if (wineMarker != null) {
            val bytes = wineMarker.toByteArray(Charsets.US_ASCII)
            System.arraycopy(bytes, 0, out, 0x40, bytes.size)
        }
        out[peOffset] = 'P'.code.toByte()
        out[peOffset + 1] = 'E'.code.toByte()
        out[peOffset + 4] = (machine and 0xff).toByte()
        out[peOffset + 5] = ((machine ushr 8) and 0xff).toByte()
        return out
    }

    private fun skyrimNeed(): PortCatalog.DataNeed {
        val instructions = """
            Everything comes from your PC Skyrim (2011, not the Special Edition). Copy to a folder outside `Android/data`, for example `Skyrim/`:
            - `TESV.exe` (the latest Steam patch, 1.9.32.0.8) and `binkw32.dll`, from the game folder.
            - 32-bit `d3dx9_42.dll` and `X3DAudio1_7.dll`, from the June 2010 DirectX (Steam's `_CommonRedist\DirectX` folder).
            - The `Data` folder, next to the exe.
        """.trimIndent()
        return PortCatalog.DataNeed(
            id = "game",
            label = "PC Skyrim (2011): TESV.exe 1.9.32.0.8, the Data folder and three DLLs",
            instructions = instructions,
            delivery = PortCatalog.Delivery.IN_APP_PICKER,
            path = null,
            fileName = null,
            zipOk = false,
            names = PortCatalog.namesIn(instructions),
        )
    }

    @Test fun suppliesMissingNativeDllsFromWinComponentsAndLeavesExistingGameDllsAlone() {
        val source = temp.newFolder("skyrim-src")
        val target = temp.newFolder("skyrim-dst")
        val binkBytes = fakePe(0x014c) + byteArrayOf(1, 2, 3)
        File(target, "binkw32.dll").writeBytes(binkBytes)
        File(target, "TESV.exe").writeBytes(fakePe(0x014c))

        val winComp = temp.newFolder("wincomponents")
        val d3dxBytes = fakePe(0x014c) + byteArrayOf(4, 5, 6)
        val x3dBytes = fakePe(0x014c) + byteArrayOf(7, 8, 9)
        File(winComp, "d3dx9/syswow64").apply { mkdirs(); File(this, "d3dx9_42.dll").writeBytes(d3dxBytes) }
        File(winComp, "xact/syswow64").apply { mkdirs(); File(this, "x3daudio1_7.dll").writeBytes(x3dBytes) }

        val supplied = PortRedistDlls.supplyMissing(
            need = skyrimNeed(),
            source = source,
            target = target,
            winComponentsRoot = winComp,
            prefixDirs = emptyList(),
            redistDirs = emptyList(),
            extractFromCab = { _, _, _ -> null },
        )

        assertEquals(listOf("d3dx9_42.dll", "X3DAudio1_7.dll"), supplied)
        assertArrayEquals(binkBytes, File(target, "binkw32.dll").readBytes())
        assertArrayEquals(d3dxBytes, File(target, "d3dx9_42.dll").readBytes())
        assertArrayEquals(x3dBytes, File(target, "X3DAudio1_7.dll").readBytes())
    }

    @Test fun rejectsWineBuiltinAndWrongArchInPrefixAndFallsBackToDirectXCab() {
        val source = temp.newFolder("skyrim-src-2")
        val target = temp.newFolder("skyrim-dst-2")
        File(target, "binkw32.dll").writeBytes(fakePe(0x014c))

        val prefix = temp.newFolder("prefix")
        val syswow64 = File(prefix, "drive_c/windows/syswow64").apply { mkdirs() }
        // Wine builtin stub must be ignored so native recomp doesn't receive a Wine DLL.
        File(syswow64, "d3dx9_42.dll").writeBytes(fakePe(0x014c, "Wine builtin DLL"))
        // Wrong architecture (64-bit) must also be ignored.
        File(syswow64, "X3DAudio1_7.dll").writeBytes(fakePe(0x8664))

        val redist = temp.newFolder("DirectX10")
        File(redist, "Aug2009_d3dx9_42_x64.cab").writeText("wrong arch")
        File(redist, "Aug2009_d3dx9_42_x86.cab").writeText("right d3dx9")
        File(redist, "Apr2010_XAudio_x64.cab").writeText("wrong arch")
        File(redist, "Apr2010_XAudio_x86.cab").writeText("right xaudio")

        val nativeD3dx = fakePe(0x014c) + byteArrayOf(11, 22)
        val nativeX3d = fakePe(0x014c) + byteArrayOf(33, 44)
        val inspectedCabs = mutableListOf<String>()

        val supplied = PortRedistDlls.supplyMissing(
            need = skyrimNeed(),
            source = source,
            target = target,
            winComponentsRoot = null,
            prefixDirs = listOf(prefix),
            redistDirs = listOf(redist),
            extractFromCab = { cab, dllName, outDir ->
                inspectedCabs += cab.name
                when {
                    cab.name == "Aug2009_d3dx9_42_x86.cab" && dllName.equals("d3dx9_42.dll", true) ->
                        File(outDir, "d3dx9_42.dll").apply { writeBytes(nativeD3dx) }
                    cab.name == "Apr2010_XAudio_x86.cab" && dllName.equals("X3DAudio1_7.dll", true) ->
                        File(outDir, "x3daudio1_7.dll").apply { writeBytes(nativeX3d) }
                    else -> null
                }
            },
        )

        assertEquals(listOf("d3dx9_42.dll", "X3DAudio1_7.dll"), supplied)
        assertEquals(listOf("Aug2009_d3dx9_42_x86.cab", "Apr2010_XAudio_x86.cab"), inspectedCabs)
        assertArrayEquals(nativeD3dx, File(target, "d3dx9_42.dll").readBytes())
        assertArrayEquals(nativeX3d, File(target, "X3DAudio1_7.dll").readBytes())
    }

    @Test fun recognisesGameFoldersByTheSameNamesWhileSeeingEveryCodeSpan() {
        fun check(instructions: String, recognised: List<String>, hidden: List<String>) {
            assertEquals(recognised, PortCatalog.namesIn(instructions))
            assertTrue(PortCatalog.spanNamesIn(instructions).containsAll(recognised + hidden))
            val dir = temp.newFolder()
            recognised.forEach { File(dir, it).writeText("x") }
            val need = PortCatalog.DataNeed(
                "game", "Game files", instructions, PortCatalog.Delivery.SHARED_FOLDER, null, null, true,
                names = PortCatalog.namesIn(instructions),
            )
            assertTrue(PortMatch.holdsGame(dir, need) { false })
        }
        // As in sonic-rsdkv4, ygo-fm-recomp and bo1-ascension-arm64: a path in a code span hides the spans after it.
        check("Copy `Data.rsdk` to `RSDKv4/sonic1`, or to `sonic2`, with `SGame.bin`.", listOf("Data.rsdk"), listOf("sonic2", "SGame.bin"))
        check("Copy `SLUS_014.11`. Cards go to `memcards/`, not `saves`.", listOf("SLUS_014.11"), listOf("saves"))
        check("Copy `zone` to `/sdcard/BO1`; there is no need to `adb push`.", listOf("zone"), listOf("adb push"))
    }

    @Test fun suppliesTheGameFoldersOwnDllBeforeAnyOther() {
        val source = temp.newFolder("skyrim-src-own")
        val target = temp.newFolder("skyrim-dst-own")
        File(target, "TESV.exe").writeBytes(fakePe(0x014c))
        File(target, "binkw32.dll").writeBytes(fakePe(0x014c))
        val own = fakePe(0x014c) + byteArrayOf(1)
        File(source, "d3dx9_42.dll").writeBytes(own)
        val winComp = temp.newFolder("wincomponents-own")
        File(winComp, "d3dx9/syswow64").apply { mkdirs(); File(this, "d3dx9_42.dll").writeBytes(fakePe(0x014c) + byteArrayOf(2)) }

        val supplied = PortRedistDlls.supplyMissing(skyrimNeed(), source, target, winComp, emptyList(), emptyList(), { _, _, _ -> null })

        assertEquals(listOf("d3dx9_42.dll"), supplied)
        assertArrayEquals(own, File(target, "d3dx9_42.dll").readBytes())
    }

    @Test fun usesNativePrefixDllWhenValid() {
        val source = temp.newFolder("skyrim-src-3")
        val target = temp.newFolder("skyrim-dst-3")
        File(target, "binkw32.dll").writeBytes(fakePe(0x014c))

        val prefix = temp.newFolder("prefix-native")
        val syswow64 = File(prefix, "drive_c/windows/syswow64").apply { mkdirs() }
        val nativeD3dx = fakePe(0x014c) + byteArrayOf(99)
        File(syswow64, "d3dx9_42.dll").writeBytes(nativeD3dx)

        val supplied = PortRedistDlls.supplyMissing(
            need = skyrimNeed(),
            source = source,
            target = target,
            winComponentsRoot = null,
            prefixDirs = listOf(prefix),
            redistDirs = emptyList(),
            extractFromCab = { _, _, _ -> null },
        )

        assertEquals(listOf("d3dx9_42.dll"), supplied)
        assertArrayEquals(nativeD3dx, File(target, "d3dx9_42.dll").readBytes())
        assertFalse(File(target, "X3DAudio1_7.dll").exists())
    }

    @Test fun infersBitnessFromExecutableWhenInstructionsDoNotSpecify() {
        val source = temp.newFolder("x64-src")
        val target = temp.newFolder("x64-dst")
        File(target, "Game64.exe").writeBytes(fakePe(0x8664))
        val need = PortCatalog.DataNeed(
            id = "game",
            label = "Game",
            instructions = "Copy `Game64.exe` and `d3dx9_43.dll` (note: older 32-bit redist notes may appear).",
            delivery = PortCatalog.Delivery.IN_APP_PICKER,
            path = null,
            fileName = null,
            zipOk = false,
            names = listOf("Game64.exe", "d3dx9_43.dll"),
        )
        assertEquals(false, PortRedistDlls.want32Bit(need, source, target))
        assertEquals(true, PortRedistDlls.want32Bit(skyrimNeed(), source, target))

        // Conflicting named executables (e.g. 32-bit launcher + 64-bit game) skip recovery.
        val mixedDst = temp.newFolder("mixed-dst").apply {
            File(this, "Launcher.exe").writeBytes(fakePe(0x014c))
            File(this, "Game64.exe").writeBytes(fakePe(0x8664))
        }
        val mixedNeed = PortCatalog.DataNeed(
            id = "mixed",
            label = "64-bit game",
            instructions = "Copy `Launcher.exe`, `Game64.exe`, and `d3dx9_43.dll`.",
            delivery = PortCatalog.Delivery.IN_APP_PICKER,
            path = null,
            fileName = null,
            zipOk = false,
            names = listOf("Launcher.exe", "Game64.exe", "d3dx9_43.dll"),
        )
        assertEquals(null, PortRedistDlls.want32Bit(mixedNeed, source, mixedDst))

        // Instructions naming only a DLL still detect an unambiguous copied executable, and skip when unknown.
        val dllOnlyNeed = PortCatalog.DataNeed(
            id = "game",
            label = "Game",
            instructions = "Copy `d3dx9_43.dll`.",
            delivery = PortCatalog.Delivery.IN_APP_PICKER,
            path = null,
            fileName = null,
            zipOk = false,
            names = listOf("d3dx9_43.dll"),
        )
        assertEquals(false, PortRedistDlls.want32Bit(dllOnlyNeed, source, target))
        val emptySrc = temp.newFolder("unknown-src")
        val emptyDst = temp.newFolder("unknown-dst")
        assertEquals(null, PortRedistDlls.want32Bit(dllOnlyNeed, emptySrc, emptyDst))
        val winComp = temp.newFolder("wincomp-unknown")
        File(winComp, "d3dx9/syswow64").apply { mkdirs(); File(this, "d3dx9_43.dll").writeBytes(fakePe(0x014c)) }
        assertEquals(
            emptyList<String>(),
            PortRedistDlls.supplyMissing(dllOnlyNeed, emptySrc, emptyDst, winComp, emptyList(), emptyList(), { _, _, _ -> null }),
        )
        assertFalse(File(emptyDst, "d3dx9_43.dll").exists())
    }

    @Test fun ranksXAudioAndXactFamilyCabsForVersionedDlls() {
        val dir = temp.newFolder("cabs")
        val x3dCab = File(dir, "Feb2010_x3daudio_x86.cab").apply { writeText("0") }
        val xaudioCab = File(dir, "Jun2010_XAudio_x86.cab").apply { writeText("a") }
        val xactCab = File(dir, "Jun2010_XACT_x86.cab").apply { writeText("b") }
        val xaudio64 = File(dir, "Jun2010_XAudio_x64.cab").apply { writeText("c") }
        val cabs = listOf(x3dCab, xaudioCab, xactCab, xaudio64)

        assertEquals(listOf(x3dCab, xaudioCab), PortRedistDlls.rankCabs(cabs, "X3DAudio1_7.dll", want32Bit = true))
        assertEquals(listOf(xaudioCab), PortRedistDlls.rankCabs(cabs, "XAudio2_7.dll", want32Bit = true))
        assertEquals(listOf(xaudio64), PortRedistDlls.rankCabs(cabs, "XAudio2_7.dll", want32Bit = false))
        assertEquals(listOf(xactCab), PortRedistDlls.rankCabs(cabs, "xactengine3_7.dll", want32Bit = true))
    }
}
