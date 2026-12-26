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
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class ComponentsRepublishTest {
    private val fex = "FEXCore-2610-d2rfix28-linux.wcp"
    private val scope = "2596113170"
    private val dll = "files/lib/wine/aarch64-windows/libwow64fex.dll"
    private val so = "files/lib/wine/aarch64-unix/libwow64fex.so"
    private lateinit var context: Context

    @Before fun setUp() {
        context = RuntimeEnvironment.getApplication()
        File(context.filesDir, "components").deleteRecursively()
        LinuxRuntime.rootDir(context).deleteRecursively()
    }

    @Test fun aGameFexChoiceReachesAProtonInstalledAfterIt() {
        proton("DroidDeck-Proton 11-11.7", "DroidDeck-Proton-11-11.7")
        packageFile()
        ComponentsManager.setGameComponent(context, scope, "fex", fex)
        assertEquals(setOf("DroidDeck-Proton 11-11.7"), scopedTools())

        proton("DroidDeck-Proton 11-11.8", "DroidDeck-Proton-11-11.8")
        assertEquals(setOf("DroidDeck-Proton 11-11.7"), scopedTools())

        assertTrue(ComponentsManager.republish(context))
        assertEquals(setOf("DroidDeck-Proton 11-11.7", "DroidDeck-Proton 11-11.8"), scopedTools())
        val row = rows().single { it[0] == scope && it[1] == "DroidDeck-Proton 11-11.8" && it[4] == dll }
        assertEquals("DroidDeck-Proton-11-11.8", row[2])
        assertEquals("d2rfix28 wow64", File(LinuxRuntime.rootDir(context), row[6].removePrefix("/")).readText())
        assertEquals(fex, ComponentsManager.gameComponents(context, scope)["fex"])
    }

    @Test fun aGlibcGameFexChoiceWithoutItsTwinLeavesDroidDeckBionicOnItsOwnFex() {
        proton("DroidDeck-Proton 11-12.8", "DroidDeck-Proton-11-12.8")
        proton("DroidDeck-Bionic-12.8-r6", "DroidDeck-Bionic-12.8-r6")
        packageFile()
        ComponentsManager.setGameComponent(context, scope, "fex", fex) { false }
        assertEquals(setOf("DroidDeck-Proton 11-12.8"), scopedTools())
        val bionic = rows().filter { it[1] == "DroidDeck-Bionic-12.8-r6" && it[3] == "fex" }
        assertTrue(bionic.isNotEmpty())
        assertTrue(bionic.all { it[0] == "*" && "/store/original-DroidDeck-Bionic-12.8-r6-" in it[6] })
    }

    @Test fun aGameFexChoiceReachesEachProtonAsTheBuildOfItsFlavor() {
        proton("DroidDeck-Proton-11-12.8", "DroidDeck-Proton-11-12.8")
        proton("DroidDeck-Bionic-12.8-r24", "DroidDeck-Bionic-12.8-r24")
        val linux = "FEXCore-2611.1-linux.wcp"
        val bionic = "FEXCore-2611.1-bionic.wcp"
        packageFile(linux, "FEXCore-Linux", "glibc wow64")
        packageFile(bionic, "FEXCore-Bionic", "android wow64")

        for (choice in listOf(linux, bionic)) {
            ComponentsManager.setGameComponent(context, scope, "fex", choice) { false }
            val scoped = rows().filter { it[0] == scope && it[3] == "fex" }
            val own = scoped.single { it[1] == "DroidDeck-Proton-11-12.8" && it[4] == dll }
            val android = scoped.single { it[1] == "DroidDeck-Bionic-12.8-r24" && it[4] == dll }
            assertEquals("glibc wow64", File(LinuxRuntime.rootDir(context), own[6].removePrefix("/")).readText())
            assertEquals("android wow64", File(LinuxRuntime.rootDir(context), android[6].removePrefix("/")).readText())
            assertTrue(scoped.any { it[1] == "DroidDeck-Proton-11-12.8" && it[6] == "-" })
            assertTrue(scoped.none { it[1] == "DroidDeck-Bionic-12.8-r24" && it[6] == "-" })
            assertEquals(choice, ComponentsManager.gameComponents(context, scope)["fex"])
        }
    }

    @Test fun aLateImplicitFexTwinRecoversWithoutLosingTheGameChoice() {
      proton("DroidDeck-Bionic-12.8-r24", "build")
      packageFile()
      ComponentsManager.setGameComponent(context, scope, "fex", fex) { false }
      val twin = requireNotNull(ComponentsManager.fexTwin(fex))
      packageFile(twin, "FEXCore-Bionic", "android wow64")
      assertTrue(ComponentsManager.republish(context))
      val archive = File(context.filesDir, "components/packages/$twin")
      val good = archive.copyTo(File(context.cacheDir, "twin.part"), overwrite = true)
      val item = fexDownload(good).copy(file = twin)
      archive.writeBytes(ByteArray(10))
      assertTrue(cachedDll(scope).delete())
      assertTrue(ComponentsManager.republish(context))
      assertEquals("bundled FEX build", cachedDll("*").readText())
      packageFile("different.wcp", "FEXCore-Bionic", "another build")
      val other = File(archive.parentFile, "different.wcp")
      assertThrows(IllegalStateException::class.java) {
        ComponentsManager.finishDownload(context, fexDownload(other).copy(file = twin), other)
      }
      ComponentsManager.finishDownload(context, item, good)
      assertEquals("android wow64", cachedDll(scope).readText())
      assertEquals(fex, ComponentsManager.gameComponents(context, scope)["fex"])
    }

    @Test fun aProtonsFexIsOnlyEverSwappedToABuildOfItsFlavor() {
        proton("DroidDeck-Proton-11-12.8", "DroidDeck-Proton-11-12.8")
        proton("DroidDeck-Bionic-12.8-r24", "DroidDeck-Bionic-12.8-r24")
        val linux = "FEXCore-2611.1-linux.wcp"
        val bionic = "FEXCore-2611.1-bionic.wcp"
        packageFile(linux, "FEXCore-Linux", "glibc wow64")
        packageFile(bionic, "FEXCore-Bionic", "android wow64")
        val bionicDll = File(protonDir("DroidDeck-Bionic-12.8-r24"), dll)
        val ownDll = File(protonDir("DroidDeck-Proton-11-12.8"), dll)

        assertThrows(IllegalStateException::class.java) { ComponentsManager.swap(context, "DroidDeck-Bionic-12.8-r24", linux) }
        assertThrows(IllegalStateException::class.java) { ComponentsManager.swap(context, "DroidDeck-Proton-11-12.8", bionic) }
        assertEquals("bundled FEX DroidDeck-Bionic-12.8-r24", bionicDll.readText())
        assertEquals("bundled FEX DroidDeck-Proton-11-12.8", ownDll.readText())

        ComponentsManager.swap(context, "DroidDeck-Bionic-12.8-r24", bionic)
        ComponentsManager.swap(context, "DroidDeck-Proton-11-12.8", linux)
        assertEquals("android wow64", bionicDll.readText())
        assertEquals("glibc wow64", ownDll.readText())
        assertTrue(File(protonDir("DroidDeck-Bionic-12.8-r24"), so).isFile)
        assertTrue(rows().none { it[1] == "DroidDeck-Bionic-12.8-r24" && it[3] == "fex" && it[6] == "-" })
    }

    @Test fun aSwappedWindowsDllStaysReadOnlyInDroidDeckBionicOnly() {
        val dxvk = "files/lib/wine/dxvk/aarch64-windows/d3d11.dll"
        val tools = listOf("DroidDeck-Bionic-12.8-r24", "DroidDeck-Proton-11-12.8")
        for (tool in tools) {
            proton(tool, tool)
            File(protonDir(tool), dxvk).apply { parentFile!!.mkdirs(); writeText("bundled DXVK"); setWritable(false, false) }
        }
        packageFile("dxvk-1.wcp", "DXVK-Linux", "first", path = dxvk)
        packageFile("dxvk-2.wcp", "DXVK-Linux", "second", path = dxvk)
        packageFile("FEXCore-2611.1-bionic.wcp", "FEXCore-Bionic", "android wow64")

        for (tool in tools) {
            val target = File(protonDir(tool), dxvk)
            val writable = !ComponentsManager.bionicTool(tool)
            for ((file, text) in listOf("dxvk-1.wcp" to "first", "dxvk-2.wcp" to "second", "dxvk-1.wcp" to "first")) {
                ComponentsManager.swap(context, tool, file)
                assertEquals(text, target.readText())
                assertEquals(writable, ownerCanWrite(target))
            }
            ComponentsManager.restore(context, tool, "dxvk", tool)
            assertEquals("bundled DXVK", target.readText())
            assertEquals(writable, ownerCanWrite(target))
        }
        ComponentsManager.swap(context, tools[0], "FEXCore-2611.1-bionic.wcp")
        assertTrue(ownerCanWrite(File(protonDir(tools[0]), dll)))
    }

    private fun ownerCanWrite(file: File) = PosixFilePermission.OWNER_WRITE in Files.getPosixFilePermissions(file.toPath())

    @Test fun nothingIsRewrittenWhileTheToolsAreUnchanged() {
        proton("DroidDeck-Proton 11-11.8", "DroidDeck-Proton-11-11.8")
        packageFile()
        ComponentsManager.setGameComponent(context, scope, "fex", fex)
        val published = launchState().readText()
        val modified = launchState().lastModified()

        assertFalse(ComponentsManager.republish(context))
        assertEquals(published, launchState().readText())
        assertEquals(modified, launchState().lastModified())
    }

    @Test fun aMissingPublishedDllIsRebuiltInsteadOfRemovingItFromProton() {
      proton("DroidDeck-Proton-11-14", "build")
      packageFile()
      ComponentsManager.setGameComponent(context, scope, "fex", fex)
      val published = launchState().readText()
      val cached = cachedDll(scope)
      assertTrue(cached.delete())

      assertFalse(ComponentsManager.republish(context))
      assertEquals(published, launchState().readText())
      assertEquals("d2rfix28 wow64", cached.readText())
    }

    @Test fun aLostArchiveToleratesOptionalDllsAndEmptyMetadataButNotALostLibrary() {
      proton("DroidDeck-Proton-11-14", "build")
      packageFile(emptyFiles = listOf("files/metadata"))
      ComponentsManager.setGameComponent(context, scope, "fex", fex)
      val cached = cachedDll(scope)
      val archive = File(context.filesDir, "components/packages/$fex")
      archive.writeBytes(ByteArray(archive.length().toInt()))

      assertFalse(ComponentsManager.republish(context))
      assertEquals("d2rfix28 wow64", cached.readText())
      assertTrue(cached.delete())
      assertTrue(ComponentsManager.republish(context))
      assertTrue(scopedTools().isEmpty())
      assertEquals("bundled FEX build", cachedDll("*").readText())
      assertEquals(fex, ComponentsManager.gameComponents(context, scope)["fex"])
    }

    @Test fun aZeroedCompletionMarkerRebuildsTheCacheFromTheStoredPackage() {
      proton("DroidDeck-Proton-11-14", "build")
      packageFile()
      ComponentsManager.setGameComponent(context, scope, "fex", fex)
      val published = launchState().readText()
      val cached = cachedDll(scope)
      cached.writeBytes(ByteArray(cached.length().toInt()))
      File(launchState().parentFile, "store/${fex.removeSuffix(".wcp")}/.complete").writeBytes(ByteArray(2))

      ComponentsManager.republish(context)

      assertEquals("d2rfix28 wow64", cached.readText())
      assertEquals(published, launchState().readText())
    }

    @Test fun aZeroedPackageFallsBackToThisBuildsOriginalUntilTheSameDownloadReturns() {
      val tool = "DroidDeck-Proton-11-14"
      proton(tool, "build")
      packageFile()
      ComponentsManager.swap(context, tool, fex)
      val stored = File(context.filesDir, "components/packages/$fex")
      val good = stored.copyTo(File(context.cacheDir, fex), overwrite = true)
      val download = fexDownload(good)
      val cached = cachedDll("*")
      stored.writeBytes(ByteArray(stored.length().toInt()))

      assertFalse(ComponentsManager.isStored(context, fex))
      assertFalse(ComponentsManager.republish(context))
      assertEquals("d2rfix28 wow64", cached.readText())
      cached.writeBytes(ByteArray(cached.length().toInt()))
      assertTrue(ComponentsManager.republish(context))
      assertEquals("bundled FEX build", cachedDll("*").readText())
      assertEquals(fex, ComponentsManager.activeChoices(context).getValue(tool).getValue("fex").file)

      assertThrows(IllegalStateException::class.java) { ComponentsManager.importPackage(context, good, fex) }
      val bad = stored.copyTo(File(context.cacheDir, "bad.wcp"), overwrite = true)
      assertThrows(IllegalStateException::class.java) { ComponentsManager.finishDownload(context, download, bad) }
      assertFalse(ComponentsManager.isStored(context, fex))
      ComponentsManager.finishDownload(context, download, good)
      assertEquals("d2rfix28 wow64", cachedDll("*").readText())
    }

    @Test fun aCatalogNameCannotReplaceAnImportedSelectionWithDifferentContent() {
      proton("DroidDeck-Proton-11-14", "build")
      val packages = File(context.filesDir, "components/packages")
      packageFile("custom.wcp", text = "imported")
      ComponentsManager.importPackage(context, File(packages, "custom.wcp"), fex)
      ComponentsManager.setGameComponent(context, scope, "fex", fex)
      val stored = File(packages, fex)
      val exact = stored.copyTo(File(context.cacheDir, "exact.part"), overwrite = true)
      stored.writeBytes(ByteArray(10))
      cachedDll(scope).writeBytes(ByteArray(10))
      ComponentsManager.republish(context)
      packageFile("catalog.wcp")
      val other = File(packages, "catalog.wcp")

      assertThrows(IllegalStateException::class.java) { ComponentsManager.finishDownload(context, fexDownload(other), other) }
      assertFalse(ComponentsManager.isStored(context, fex))
      assertEquals(fex, ComponentsManager.gameComponents(context, scope)["fex"])
      assertTrue(scopedTools().isEmpty())
      ComponentsManager.finishDownload(context, fexDownload(exact), exact)
      assertEquals("imported", cachedDll(scope).readText())
    }

    @Test fun aLegacySelectionRequiresMatchingPayloadHashesRatherThanJustTheFilename() {
      val tool = "DroidDeck-Proton-11-14"
      proton(tool, "build")
      packageFile()
      ComponentsManager.swap(context, tool, fex)
      forgetArchiveChecksums()
      val stored = File(context.filesDir, "components/packages/$fex")
      val exact = stored.copyTo(File(context.cacheDir, "original.part"), overwrite = true)
      stored.writeBytes(ByteArray(10))
      packageFile("different.wcp", text = "different")
      val other = File(stored.parentFile, "different.wcp")
      assertThrows(IllegalStateException::class.java) { ComponentsManager.finishDownload(context, fexDownload(other), other) }
      assertFalse(ComponentsManager.isStored(context, fex))
      ComponentsManager.finishDownload(context, fexDownload(exact), exact)
      assertTrue(ComponentsManager.isStored(context, fex))
    }

    @Test fun aLegacyGameOverrideWithoutAnyDigestNeedsAnExplicitChoice() {
      proton("DroidDeck-Proton-11-14", "build")
      packageFile()
      ComponentsManager.setGameComponent(context, scope, "fex", fex)
      forgetArchiveChecksums()
      val stored = File(context.filesDir, "components/packages/$fex")
      val incoming = stored.copyTo(File(context.cacheDir, "unknown.part"), overwrite = true)
      stored.writeBytes(ByteArray(10))
      cachedDll(scope).writeBytes(ByteArray(10))
      ComponentsManager.republish(context)
      assertThrows(IllegalStateException::class.java) { ComponentsManager.finishDownload(context, fexDownload(incoming), incoming) }
      assertFalse(ComponentsManager.isStored(context, fex))
      assertEquals(fex, ComponentsManager.gameComponents(context, scope)["fex"])
    }

    private fun forgetArchiveChecksums() {
      val file = File(context.filesDir, "components/state.json")
      file.writeText(JSONObject(file.readText()).apply { remove("selectedSha256") }.toString())
    }

    @Test fun aChangedAssignmentCannotPublishAnotherGamesDamagedSelection() {
      proton("DroidDeck-Proton-11-14", "build")
      packageFile()
      ComponentsManager.setGameComponent(context, scope, "fex", fex)
      val archive = File(context.filesDir, "components/packages/$fex")
      val good = archive.copyTo(File(context.cacheDir, "assignment.wcp"), overwrite = true)
      archive.writeBytes(ByteArray(10))
      assertTrue(cachedDll(scope).delete())
      ComponentsManager.republish(context)
      packageFile("manual.wcp", text = "chosen by player")
      val item = fexDownload(good)
      val listed = JSONObject().put("file", fex).put("release", item.release).put("comp", item.comp)
        .put("digest", item.digest).put("url", "https://github.com/${ComponentsManager.DD_COMPONENTS}/releases/download/test/$fex")
      File(context.filesDir, "components/catalog.json").writeText(JSONObject().append("items", listed).toString())

      val result = ComponentsManager.assignGameComponent(context, "42", "fex", fex, item.release, null, fetch = { _, part ->
        good.copyTo(part)
        ComponentsManager.setGameComponent(context, "42", "fex", "manual.wcp") { false }
        true
      })

      assertEquals(ComponentsManager.Assigned.CHANGED, result)
      assertTrue(scopedTools().isEmpty())
      assertFalse(ComponentsManager.isStored(context, fex))
      assertEquals("manual.wcp", ComponentsManager.gameComponents(context, "42")["fex"])
    }

    @Test fun twoDownloadsOfTheSamePackageCannotWriteThePartialFileAtTheSameTime() {
      packageFile()
      val stored = File(context.filesDir, "components/packages/$fex")
      val source = stored.copyTo(File(context.cacheDir, fex), overwrite = true)
      val item = fexDownload(source).copy(url = "https://github.com/${ComponentsManager.DD_COMPONENTS}/releases/download/test/$fex")
      assertTrue(stored.delete())
      val workers = Executors.newFixedThreadPool(2)
      val written = CountDownLatch(1)
      val attempted = CountDownLatch(1)
      val resume = CountDownLatch(1)
      val competing = CountDownLatch(1)
      try {
        val first = workers.submit<ComponentsManager.Package> {
          ComponentsManager.downloadPackage(context, item) { part ->
            source.copyTo(part)
            written.countDown()
            resume.await(10, TimeUnit.SECONDS)
          }
        }
        assertTrue(written.await(10, TimeUnit.SECONDS))
        val second = workers.submit<ComponentsManager.Package> {
          attempted.countDown()
          ComponentsManager.downloadPackage(context, item) { part ->
            competing.countDown()
            assertEquals(Hashes.sha256(source), Hashes.sha256(stored))
            source.copyTo(part)
            true
          }
        }
        assertTrue(attempted.await(10, TimeUnit.SECONDS))
        assertFalse(competing.await(200, TimeUnit.MILLISECONDS))
        resume.countDown()
        assertEquals(fex, first.get(10, TimeUnit.SECONDS).file)
        assertEquals(fex, second.get(10, TimeUnit.SECONDS).file)
        assertEquals(Hashes.sha256(source), Hashes.sha256(stored))
      } finally {
        resume.countDown()
        workers.shutdownNow()
        assertTrue(workers.awaitTermination(10, TimeUnit.SECONDS))
      }
    }

    @Test fun failedPublicationLeavesTheArchiveAvailableForAutomaticAndManualRetry() {
      proton("DroidDeck-Proton-11-14", "build")
      packageFile()
      ComponentsManager.setGameComponent(context, scope, "fex", fex)
      val stored = File(context.filesDir, "components/packages/$fex")
      val part = stored.copyTo(File(context.cacheDir, fex), overwrite = true)
      val download = fexDownload(part)
      val retry = part.copyTo(File(context.cacheDir, "retry.wcp"), overwrite = true)
      val selected = launchState().readText()
      stored.writeBytes(ByteArray(stored.length().toInt()))
      val cached = cachedDll(scope)
      cached.writeBytes(ByteArray(cached.length().toInt()))
      assertTrue(ComponentsManager.republish(context))
      val blocked = File(launchState().parentFile, "desired.tsv.tmp")
      assertTrue(blocked.mkdir())
      assertTrue(File(blocked, "busy").createNewFile())

      assertThrows(IOException::class.java) { ComponentsManager.finishDownload(context, download, part) }
      assertFalse(ComponentsManager.isStored(context, fex))
      assertTrue(ComponentsManager.packages(context).none { it.file == fex })
      assertTrue(scopedTools().isEmpty())
      assertTrue(blocked.deleteRecursively())

      ComponentsManager.finishDownload(context, download, retry)
      assertTrue(ComponentsManager.isStored(context, fex))
      assertEquals(selected, launchState().readText())
      assertEquals("d2rfix28 wow64", cachedDll(scope).readText())
    }

    @Test fun identicalImportsAndUnselectedDownloadsLeaveOtherSelectionsAlone() {
      proton("DroidDeck-Proton-11-14", "build")
      packageFile()
      ComponentsManager.setGameComponent(context, scope, "fex", fex)
      val published = launchState().readText()
      proton("DroidDeck-Proton-11-15", "next-build")
      val stored = File(context.filesDir, "components/packages/$fex")
      ComponentsManager.importPackage(context, stored, fex)
      val other = stored.copyTo(File(stored.parentFile, "other.wcp"))
      val part = other.copyTo(File(context.cacheDir, "other.part"), overwrite = true)
      ComponentsManager.finishDownload(context, fexDownload(part).copy(file = other.name), part)

      assertEquals(published, launchState().readText())
      assertFalse(part.exists())
    }

    @Test fun restoringTheArchiveKeepsAPublishedGameCacheAvailableInTheRunningSession() {
      proton("DroidDeck-Proton-11-14", "build")
      packageFile()
      ComponentsManager.setGameComponent(context, scope, "fex", fex)
      val stored = File(context.filesDir, "components/packages/$fex")
      val good = stored.copyTo(File(context.cacheDir, fex), overwrite = true)
      val download = fexDownload(good)
      val cached = cachedDll(scope)
      val published = launchState().readText()
      stored.writeBytes(ByteArray(stored.length().toInt()))

      whileRunning { ComponentsManager.finishDownload(context, download, good) }

      assertEquals(published, launchState().readText())
      assertEquals("d2rfix28 wow64", cached.readText())
    }

    @Test fun recoveryWaitsForTheGuestReadingTheOriginalFallback() {
      val tool = "DroidDeck-Proton-11-14"
      proton(tool, "build")
      packageFile()
      ComponentsManager.swap(context, tool, fex)
      val stored = File(context.filesDir, "components/packages/$fex")
      val good = stored.copyTo(File(context.cacheDir, fex), overwrite = true)
      val download = fexDownload(good)
      stored.writeBytes(ByteArray(stored.length().toInt()))
      cachedDll("*").writeBytes(ByteArray(10))
      assertTrue(ComponentsManager.republish(context))
      val fallback = cachedDll("*")
      val published = launchState().readText()
      val historyKey = "$tool/fex"
      assertTrue(ComponentsManager.trialFallbacks(context)?.has(historyKey) == true)

      whileRunning {
        val part = good.copyTo(File(context.cacheDir, "running.part"), overwrite = true)
        assertThrows(IllegalStateException::class.java) { ComponentsManager.finishDownload(context, download, part) }
        assertFalse(ComponentsManager.isStored(context, fex))
        assertEquals(published, launchState().readText())
        assertEquals("bundled FEX build", fallback.readText())
      }
      ComponentsManager.finishDownload(context, download, good)
      assertEquals("d2rfix28 wow64", cachedDll("*").readText())
      assertFalse(fallback.exists())
      assertTrue(ComponentsManager.trialFallbacks(context)?.getJSONArray(historyKey)?.getJSONObject(0)?.has("through") == true)
    }

    @Test fun aLiveFallbackReadAfterSteamLoggedTheStartDoesNotCountAsATrial() = fallbackBoundary(true)

    @Test fun aLaterLaunchCannotClaimAnEarlierTrialAtTheLiveFallbackBoundary() = fallbackBoundary(false)

    private fun fallbackBoundary(readFallback: Boolean) {
      org.junit.Assume.assumeFalse(System.getProperty("os.name").orEmpty().startsWith("Windows"))
      val name = "DroidDeck-Proton-11-14"
      proton(name, "build")
      val steam = protonDir(name).parentFile!!.parentFile!!.parentFile!!
      val tool = File(steam, "compatibilitytools.d/$name")
      tool.parentFile!!.mkdirs()
      assertTrue(protonDir(name).renameTo(tool))
      File(tool, "toolmanifest.vdf").writeText(""""manifest" { "commandline" "/proton %verb%" }""")
      packageFile()
      ComponentsManager.swap(context, name, fex)
      val home = steam.parentFile!!.parentFile!!.parentFile!!
      val generator = generateSequence(File("").absoluteFile) { it.parentFile }
        .map { File(it, "tools/linuxfs/overlay/usr/local/bin/steam-compatibility") }.first { it.isFile }
      fun run(vararg command: String) {
        val log = File(home, "wrapper.log")
        val process = ProcessBuilder(*command).redirectErrorStream(true).redirectOutput(log).apply {
          environment().keys.retainAll(setOf("PATH", "LANG"))
          environment()["HOME"] = home.absolutePath
          environment()["STEAM_COMPAT_DATA_PATH"] = "/compatdata/100"
        }.start()
        try {
          assertTrue("wrapper timeout", process.waitFor(30, TimeUnit.SECONDS))
          assertEquals(log.readText(), 0, process.exitValue())
        } finally { if (process.isAlive) process.destroyForcibly() }
      }
      run("python3", generator.path, steam.path)
      val wrapper = File(tool, "droiddeck-proton-wrap")
      wrapper.writeText(wrapper.readText().replace("/usr/local/bin/droiddeck-game-env", "/bin/true"))
      val console = File(ComponentsManager.steamLogs(context), "console_log.txt")
      console.parentFile!!.mkdirs()
      val added = "[2026-11-05 13:00:00] Game process added : AppID 100 \"/compatibilitytools.d/$name/proton\", ProcID 10276, IP 0.0.0.0:0\r\n"
      console.writeText(added + "[2026-11-05 13:00:01] unrelated message\n")
      val installed = File(tool, dll)
      val cache = cachedDll("*")
      fun handoff(expected: String) {
        launchState().writeText(launchState().readText().replace("\t/root/", "\t${home.absolutePath}/"))
        installed.writeText("outdated")
        run("bash", wrapper.path, "waitforexitandrun", "game.exe")
        assertEquals(expected, installed.readText())
      }
      whileRunning {
        if (!readFallback) handoff("d2rfix28 wow64")
        cache.writeBytes(ByteArray(11))
        assertTrue(ComponentsManager.republish(context))
        assertFalse(ComponentsManager.republish(context))
        if (readFallback) handoff("bundled FEX build")
        console.appendText("[2026-11-05 13:01:02] Game process removed: AppID 100 \"x\", ProcID 20174\r\n")
        console.appendText(added.replace("10276", "20175"))
        handoff("bundled FEX build")
      }
      assertTrue(ComponentsManager.republish(context))
      val run = ComponentUpdates.launches(console.readLines().asSequence(), "").single()
      val history = ComponentsManager.trialFallbacks(context)
      assertEquals(readFallback, ComponentUpdater.usedFallback(context, history, "fex", run))
      assertFalse(ComponentUpdater.usedFallback(context, history, "dxvk", run))
      val receipts = { launchState().parentFile!!.listFiles().orEmpty().count { it.name.startsWith(".trial-") } }
      assertEquals(if (readFallback) 1 else 0, receipts())
      File(context.filesDir, "components/updates.json").writeText("""{"logMark":"2026-11-05 13:02:00"}""")
      ComponentsManager.republish(context)
      assertEquals(0, receipts())
    }

    @Test fun aLiveRefreshDoesNotRebuildOrPruneFilesAlreadyHandedToTheGuest() {
      proton("DroidDeck-Proton-11-14", "build")
      packageFile()
      ComponentsManager.setGameComponent(context, scope, "fex", fex)
      val cached = cachedDll(scope)
      cached.writeBytes(ByteArray(10))
      whileRunning {
        assertTrue(ComponentsManager.republish(context))
        assertTrue(scopedTools().isEmpty())
        assertTrue(cached.readBytes().contentEquals(ByteArray(10)))
        assertTrue(ComponentsManager.republish(context, beforeGuest = true))
        assertEquals("d2rfix28 wow64", cachedDll(scope).readText())
      }
    }

    @Test fun aSavedSlotBlocksRepairEvenWithNoRunningGuestAndExplainsHowToKeepProgress() {
      proton("DroidDeck-Proton-11-14", "build")
      packageFile()
      ComponentsManager.setGameComponent(context, scope, "fex", fex)
      val stored = File(context.filesDir, "components/packages/$fex")
      val part = stored.copyTo(File(context.cacheDir, "saved.part"), overwrite = true)
      stored.writeBytes(ByteArray(10))
      cachedDll(scope).writeBytes(ByteArray(10))
      val slot = File(SessionSnapshots.hostDir(context), "fA").apply { mkdirs() }
      File(slot, "set").writeText("progress")
      File(slot, "meta.json").writeText(JSONObject().put("build", com.droiddeck.launcher.BuildConfig.SOURCE_COMMIT)
        .put("savedAt", 1L).put("gameId", "123").toString())

      val error = assertThrows(IllegalStateException::class.java) {
        ComponentsManager.finishDownload(context, fexDownload(part), part)
      }
      assertEquals(context.getString(com.droiddeck.launcher.R.string.cmgr_saved_session), error.message)
      assertEquals("progress", File(slot, "set").readText())
      assertFalse(ComponentsManager.isStored(context, fex))
    }

    private fun whileRunning(action: () -> Unit) {
      val previous = SessionState.running
      try {
        SessionState.running = true
        action()
      } finally {
        SessionState.running = previous
      }
    }

    @Test fun aZeroedGameOverrideInheritsTheDefaultWithoutClearingTheProfile() {
      val tool = "DroidDeck-Proton-11-14"
      val custom = "custom.wcp"
      proton(tool, "build")
      packageFile()
      packageFile(custom, text = "custom")
      ComponentsManager.swap(context, tool, fex)
      ComponentsManager.setGameComponent(context, scope, "fex", custom)
      cachedDll(scope).writeBytes(ByteArray(6))
      File(context.filesDir, "components/packages/$custom").writeBytes(ByteArray(100))

      assertTrue(ComponentsManager.republish(context))
      assertTrue(scopedTools().isEmpty())
      assertEquals("d2rfix28 wow64", cachedDll("*").readText())
      assertEquals(custom, ComponentsManager.gameComponents(context, scope)["fex"])
    }

    private fun fexDownload(file: File) =
      ComponentsManager.CatalogItem(fex, "fex", "FexCore-Linux", "", file.length(), "sha256:" + Hashes.sha256(file))

    private fun cachedDll(game: String): File {
      val row = rows().single { it[0] == game && it[4] == dll }
      return File(LinuxRuntime.rootDir(context), row[6].removePrefix("/"))
    }

    @Test fun anUnreadableStateLeavesThePublishedSelectionsAlone() {
        proton("DroidDeck-Proton 11-11.7", "DroidDeck-Proton-11-11.7")
        packageFile()
        ComponentsManager.setGameComponent(context, scope, "fex", fex)
        val published = launchState().readText()
        val state = File(context.filesDir, "components/state.json").apply { writeText("{\"active\": ") }
        proton("DroidDeck-Proton 11-11.8", "DroidDeck-Proton-11-11.8")

        assertFalse(ComponentsManager.republish(context))
        assertEquals(published, launchState().readText())
        assertEquals("{\"active\": ", state.readText())
    }

    @Test fun withNoSelectionsNothingIsPublished() {
        proton("DroidDeck-Proton 11-11.8", "DroidDeck-Proton-11-11.8")

        assertFalse(ComponentsManager.republish(context))
        assertFalse(launchState().exists())
    }

    @Test fun aDxvkWithoutD3d8LeavesProtonItsOwnAndBringsBackADeletedOne() {
        val tool = "Proton Experimental (ARM64)"
        val d3d8 = "files/lib/wine/dxvk/aarch64-windows/d3d8.dll"
        val d3d9 = "files/lib/wine/dxvk/aarch64-windows/d3d9.dll"
        proton(tool, "experimental-11.0")
        for (path in listOf(d3d8, d3d9)) File(protonDir(tool), path).apply { parentFile!!.mkdirs(); writeText("Proton's own") }
        packageFile("dxvk-1.10.3.wcp", "DXVK-Linux", "old", path = d3d9)
        val id = ComponentsManager.protons(context).single().id

        ComponentsManager.swap(context, id, "dxvk-1.10.3.wcp")

        assertEquals("Proton's own", File(protonDir(tool), d3d8).readText())
        assertEquals("old", File(protonDir(tool), d3d9).readText())
        File(protonDir(tool), d3d8).delete()
        ComponentsManager.republish(context)
        val row = rows().single { it[0] == "*" && it[4] == d3d8 }
        assertEquals("Proton's own", File(LinuxRuntime.rootDir(context), row[6].removePrefix("/")).readText())
    }

    private fun scopedTools() = rows().filter { it[0] == scope }.map { it[1] }.toSet()

    @Test fun battleNetDropsAnOldPinnedFexOnceAndKeepsAnyOtherChoice() {
        proton("DroidDeck-Proton 11-11.8", "DroidDeck-Proton-11-11.8")
        packageFile()
        ComponentsManager.setGameComponent(context, scope, "fex", fex)
        ComponentsManager.setGameComponent(context, "123", "fex", fex)
        assertTrue(rows().any { it[0] == scope })

        ComponentsManager.migrateBattleNetFex(context)

        assertEquals(emptyMap<String, String>(), ComponentsManager.gameComponents(context, scope))
        assertEquals(fex, ComponentsManager.gameComponents(context, "123")["fex"])
        assertTrue(rows().none { it[0] == scope })
        assertTrue(rows().any { it[0] == "123" })

        ComponentsManager.setGameComponent(context, scope, "fex", fex)
        ComponentsManager.migrateBattleNetFex(context)
        assertEquals(fex, ComponentsManager.gameComponents(context, scope)["fex"])
    }

    @Test fun battleNetKeepsAFexTheUserChoseThemselves() {
        proton("DroidDeck-Proton 11-11.8", "DroidDeck-Proton-11-11.8")
        val own = "FEXCore-2612-linux.wcp"
        packageFile()
        File(context.filesDir, "components/packages/$fex").copyTo(File(context.filesDir, "components/packages/$own"))
        ComponentsManager.setGameComponent(context, scope, "fex", own)

        ComponentsManager.migrateBattleNetFex(context)

        assertEquals(own, ComponentsManager.gameComponents(context, scope)["fex"])
    }

    private fun rows() = launchState().readLines().filter { it.isNotEmpty() }.map { it.split('\t') }

    private fun launchState() = File(LinuxRuntime.rootDir(context), "root/.local/share/droiddeck-components/desired.tsv")

    private fun protonDir(name: String) = File(LinuxRuntime.rootDir(context), "root/.local/share/Steam/steamapps/common/$name")

    private fun proton(name: String, version: String) {
        val dir = protonDir(name)
        File(dir, "files/lib/wine").mkdirs()
        File(dir, "proton").writeText("#!/bin/sh\n")
        File(dir, "version").writeText("1 $version\n")
        File(dir, dll).apply { parentFile!!.mkdirs(); writeText("bundled FEX $version") }
        File(dir, so).apply { parentFile!!.mkdirs(); writeText("bundled unix FEX $version") }
    }

    private fun packageFile(
      name: String = fex, type: String = "FEXCore-Linux", text: String = "d2rfix28 wow64",
      emptyFiles: List<String> = emptyList(), path: String = dll,
    ) {
        val out = File(context.filesDir, "components/packages/$name").apply { parentFile!!.mkdirs() }
        val profile = JSONObject().put("type", type).put("versionName", name.removeSuffix(".wcp")).toString().toByteArray()
        val body = text.toByteArray()
        TarArchiveOutputStream(ZstdOutputStream(out.outputStream())).use { tar ->
            tar.putArchiveEntry(TarArchiveEntry("profile.json").apply { size = profile.size.toLong() })
            tar.write(profile)
            tar.closeArchiveEntry()
            tar.putArchiveEntry(TarArchiveEntry(path).apply { size = body.size.toLong() })
            tar.write(body)
            tar.closeArchiveEntry()
            for (file in emptyFiles) {
              tar.putArchiveEntry(TarArchiveEntry(file))
              tar.closeArchiveEntry()
            }
        }
    }
}
