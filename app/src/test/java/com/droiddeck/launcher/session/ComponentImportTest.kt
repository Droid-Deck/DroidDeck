package com.droiddeck.launcher.session

import android.content.Context
import com.droiddeck.launcher.core.Hashes
import com.droiddeck.launcher.runtime.LinuxRuntime
import com.github.luben.zstd.ZstdOutputStream
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class ComponentImportTest {
    private lateinit var context: Context

    @Before fun setUp() {
        context = RuntimeEnvironment.getApplication()
        File(context.filesDir, "components").deleteRecursively()
        LinuxRuntime.rootDir(context).deleteRecursively()
    }

    @Test fun refusesOverwritingReferencedPackageWithDifferentContent() {
        val wcpA = createWcp("src-a.wcp", "A")
        val wcpB = createWcp("src-b.wcp", "B")
        val shaA = Hashes.sha256(wcpA)

        ComponentsManager.importPackage(context, wcpA, "dxvk.wcp")
        ComponentsManager.setGameComponent(context, "10", "dxvk", "dxvk.wcp")

        assertThrows(IllegalStateException::class.java) {
            ComponentsManager.importPackage(context, wcpB, "dxvk.wcp")
        }

        val stored = File(context.filesDir, "components/packages/dxvk.wcp")
        assertEquals(shaA, Hashes.sha256(stored))
        assertFalse(File(context.filesDir, "components/packages/dxvk.wcp.part").exists())
    }

    @Test fun allowsReimportingIdenticalPackageWhileReferenced() {
        val wcpA = createWcp("src-a.wcp", "A")
        val shaA = Hashes.sha256(wcpA)

        ComponentsManager.importPackage(context, wcpA, "dxvk.wcp")
        ComponentsManager.setGameComponent(context, "10", "dxvk", "dxvk.wcp")

        val reimported = ComponentsManager.importPackage(context, wcpA, "dxvk.wcp")
        assertEquals("A", reimported.version)
        assertEquals("dxvk.wcp", reimported.file)

        val stored = File(context.filesDir, "components/packages/dxvk.wcp")
        assertEquals(shaA, Hashes.sha256(stored))
        assertFalse(File(context.filesDir, "components/packages/dxvk.wcp.part").exists())
    }

    private val linux = "FEXCore-2611.1-linux.wcp"
    private val bionic = "FEXCore-2611.1-bionic.wcp"
    private val fexDll = "files/lib/wine/aarch64-windows/libwow64fex.dll"

    private fun selectCompanion(): File {
      val tool = File(LinuxRuntime.rootDir(context), "root/.local/share/Steam/steamapps/common/DroidDeck-Bionic-11")
      File(tool, fexDll).apply { parentFile!!.mkdirs(); writeText("original") }
      File(tool, "proton").writeText("")
      File(tool, "version").writeText("1 build\n")
      ComponentsManager.importPackage(context, createWcp(linux, "Linux", "FEXCore-Linux"), linux)
      val twin = createWcp(bionic, "Bionic", "FEXCore-Bionic")
      ComponentsManager.importPackage(context, twin, bionic)
      ComponentsManager.setGameComponent(context, "10", "fex", linux) { false }
      return twin
    }

    @Test fun replacingAnImplicitFexCompanionRequiresClearingTheGameChoice() {
      val twin = selectCompanion()
      val stored = File(context.filesDir, "components/packages/$bionic")
      val replacement = createWcp("other.wcp", "Other", "FEXCore-Bionic")
      ComponentsManager.importPackage(context, twin, bionic)
      assertThrows(IllegalStateException::class.java) { ComponentsManager.importPackage(context, replacement, bionic) }
      assertEquals(Hashes.sha256(twin), Hashes.sha256(stored))
      ComponentsManager.setGameComponent(context, "10", "fex", null) { false }
      ComponentsManager.importPackage(context, replacement, bionic)
      assertEquals(Hashes.sha256(replacement), Hashes.sha256(stored))
      ComponentsManager.setGameComponent(context, "10", "fex", linux) { false }
      val state = JSONObject(File(context.filesDir, "components/state.json").readText())
      assertEquals(Hashes.sha256(replacement), state.getJSONObject("selectedSha256").getString(bionic))
    }

    private fun companionDownload(file: File) =
      ComponentsManager.CatalogItem(bionic, "fex", "FEXCore-Bionic", "", file.length(), "sha256:" + Hashes.sha256(file))

    @Test fun aLegacyCompanionCanRecoverFromItsLastPublishedHashes() {
      val twin = selectCompanion()
      val state = File(context.filesDir, "components/state.json")
      state.writeText(JSONObject(state.readText()).apply { remove("selectedSha256") }.toString())
      val stored = File(context.filesDir, "components/packages/$bionic")
      val store = File(LinuxRuntime.rootDir(context), "root/.local/share/droiddeck-components/store")
      val cached = File(store, "${bionic.removeSuffix(".wcp")}/$fexDll")
      stored.writeBytes(ByteArray(10))
      cached.writeBytes(ByteArray(10))
      ComponentsManager.republish(context)
      val different = createWcp("different.wcp", "Other", "FEXCore-Bionic")
      assertThrows(IllegalStateException::class.java) {
        ComponentsManager.finishDownload(context, companionDownload(different), different)
      }
      assertFalse(ComponentsManager.isStored(context, bionic))
      val expected = Hashes.sha256(twin)
      ComponentsManager.finishDownload(context, companionDownload(twin), twin)
      assertEquals(expected, Hashes.sha256(stored))
      assertEquals("dxvk-dll-Bionic", cached.readText())
      assertEquals(linux, ComponentsManager.gameComponents(context, "10")["fex"])
    }

    @Test fun onlyTheSelectedArchiveCanReplaceAMalformedStoredPackage() {
      val original = createWcp("source.wcp", "A")
      ComponentsManager.importPackage(context, original, "dxvk.wcp")
      ComponentsManager.setGameComponent(context, "10", "dxvk", "dxvk.wcp") { false }
      val stored = File(context.filesDir, "components/packages/dxvk.wcp")
      stored.writeText("damaged")
      fun download(file: File) = ComponentsManager.CatalogItem("dxvk.wcp", "dxvk", "DXVK-Linux", "", file.length(),
        "sha256:" + Hashes.sha256(file))
      val replacement = createWcp("other.wcp", "B")
      assertThrows(IllegalStateException::class.java) {
        ComponentsManager.finishDownload(context, download(replacement), replacement)
      }
      assertEquals("damaged", stored.readText())
      val expected = Hashes.sha256(original)
      ComponentsManager.finishDownload(context, download(original), original)
      assertEquals(expected, Hashes.sha256(stored))
    }

    @Test fun invalidatesUnpackedStoreWhenReplacingUnreferencedPackage() {
        val wcpA = createWcp("src-a.wcp", "A")
        val wcpB = createWcp("src-b.wcp", "B")
        val shaB = Hashes.sha256(wcpB)

        ComponentsManager.importPackage(context, wcpA, "dxvk.wcp")
        val unpacked = File(LinuxRuntime.rootDir(context), "root/.local/share/droiddeck-components/store/dxvk")
        unpacked.mkdirs()
        File(unpacked, ".complete").writeText("ok")
        assertTrue(File(unpacked, ".complete").isFile)

        val replaced = ComponentsManager.importPackage(context, wcpB, "dxvk.wcp")
        assertEquals("B", replaced.version)

        val stored = File(context.filesDir, "components/packages/dxvk.wcp")
        assertEquals(shaB, Hashes.sha256(stored))
        assertFalse(unpacked.exists())
    }

    @Test fun reimportCannotInvalidateRetiredSourcesUntilTheLastGuestExits() {
      val share = File(LinuxRuntime.rootDir(context), "root/.local/share")
      val tool = File(share, "Steam/compatibilitytools.d/Proton")
      File(tool, "files/lib/wine").mkdirs()
      File(tool, "proton").writeText("")
      File(tool, "version").writeText("1 build\n")
      val first = createWcp("src-a.wcp", "A")
      val next = createWcp("src-b.wcp", "B")
      val name = "dxvk.wcp"
      ComponentsManager.importPackage(context, first, name)
      ComponentsManager.setGameComponent(context, "10", "dxvk", name) { false }
      val stored = File(context.filesDir, "components/packages/$name")
      val bundle = File(share, "droiddeck-components/store/dxvk")
      val source = File(bundle, "files/lib/wine/dxvk/aarch64-windows/d3d11.dll")
      ComponentsManager.reserveGuestTools().use {
        ComponentsManager.setGameComponent(context, "10", "dxvk", null) { false }
        assertEquals("A", ComponentsManager.importPackage(context, first, name).version)
        assertEquals("B", ComponentsManager.importPackage(context, next, "other.wcp").version)
        assertThrows(IllegalStateException::class.java) { ComponentsManager.importPackage(context, next, name) }
        assertEquals(Hashes.sha256(first), Hashes.sha256(stored))
        assertFalse(File(stored.parentFile, "$name.part").exists())
        assertTrue(File(bundle, ".complete").isFile)
        assertEquals("dxvk-dll-A", source.readText())
      }
      assertEquals("B", ComponentsManager.importPackage(context, next, name).version)
      assertFalse(bundle.exists())
    }

    @Test fun autoRejectsAnIncompatibleCandidateBeforePublishingARepair() {
      val tool = File(LinuxRuntime.rootDir(context), "root/.local/share/Steam/steamapps/common/DroidDeck-Proton-11")
      val relative = "files/lib/wine/dxvk/aarch64-windows/d3d11.dll"
      File(tool, relative).apply { parentFile!!.mkdirs(); writeText("original") }
      File(tool, "proton").writeText("")
      File(tool, "version").writeText("1 build\n")
      val source = createWcp("manual.wcp", "manual")
      val name = "dxvk.wcp"
      ComponentsManager.importPackage(context, source, name)
      ComponentsManager.setGameComponent(context, "10", "dxvk", name) { false }
      val launch = File(LinuxRuntime.rootDir(context), "root/.local/share/droiddeck-components")
      val stored = File(context.filesDir, "components/packages/$name")
      stored.writeBytes(ByteArray(10))
      File(launch, "store/dxvk/$relative").writeBytes(ByteArray(10))
      ComponentsManager.republish(context)
      val table = File(launch, "desired.tsv")
      val fallback = table.readText()
      val url = "https://github.com/${ComponentsManager.DD_COMPONENTS}/releases/download/test/$name"
      val item = ComponentsManager.CatalogItem(name, "dxvk", "Dxvk-arm64ec-Linux", url, source.length(), "sha256:" + Hashes.sha256(source))
      fun transfer(part: File): Boolean {
        source.copyTo(part, overwrite = true)
        return true
      }
      val admitted = ComponentsManager.downloadCandidate(context, item, true, ::transfer)
      assertEquals(fallback, table.readText())
      assertFalse(admitted)
      assertFalse(ComponentsManager.isStored(context, name))
      assertEquals(name, ComponentsManager.gameComponents(context, "10")["dxvk"])
      assertTrue(ComponentsManager.downloadCandidate(context, item, false, ::transfer))
      assertTrue(table.readText().contains("/store/dxvk/$relative"))
    }

    @Test fun deletingAPackageAGameProfileUsesClearsThatProfileEntry() {
        val wcpA = createWcp("src-a.wcp", "A")
        ComponentsManager.importPackage(context, wcpA, "dxvk.wcp")
        writeGameProfile("10", "dxvk", "dxvk.wcp")

        ComponentsManager.deletePackage(context, "dxvk.wcp")

        assertFalse(File(context.filesDir, "components/packages/dxvk.wcp").exists())
        val state = JSONObject(File(context.filesDir, "components/state.json").readText())
        assertFalse(state.optJSONObject("profiles")?.optJSONObject("10")?.has("dxvk") == true)
    }

    private fun writeGameProfile(scope: String, comp: String, file: String) {
        val state = File(context.filesDir, "components/state.json")
        state.parentFile!!.mkdirs()
        state.writeText(
            JSONObject()
                .put("active", JSONObject())
                .put("queued", JSONObject())
                .put("profiles", JSONObject().put(scope, JSONObject().put(comp, file)))
                .toString(),
        )
    }

    private fun createWcp(fileName: String, version: String, type: String = "DXVK-Linux"): File {
        val out = File(context.cacheDir, fileName)
        val profile = JSONObject()
            .put("type", type)
            .put("versionName", version)
            .put("description", "DXVK $version")
            .toString()
            .toByteArray(Charsets.UTF_8)
        val dll = "dxvk-dll-$version".toByteArray(Charsets.UTF_8)

        TarArchiveOutputStream(ZstdOutputStream(BufferedOutputStream(FileOutputStream(out)))).use { tar ->
            tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
            val profEntry = TarArchiveEntry("profile.json").apply { size = profile.size.toLong() }
            tar.putArchiveEntry(profEntry)
            tar.write(profile)
            tar.closeArchiveEntry()

            val path = if (type.startsWith("FEXCore-")) fexDll else "files/lib/wine/dxvk/aarch64-windows/d3d11.dll"
            val dllEntry = TarArchiveEntry(path).apply { size = dll.size.toLong() }
            tar.putArchiveEntry(dllEntry)
            tar.write(dll)
            tar.closeArchiveEntry()
        }
        return out
    }
}
