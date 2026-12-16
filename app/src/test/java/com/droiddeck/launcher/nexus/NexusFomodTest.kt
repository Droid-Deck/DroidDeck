package com.droiddeck.launcher.nexus

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class NexusFomodTest {
    @get:Rule val tmp = TemporaryFolder()
    private val context: Context = ApplicationProvider.getApplicationContext()

    private val config = """<?xml version="1.0" encoding="UTF-16"?>
        <config xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance">
          <moduleName>Sky Mod</moduleName>
          <requiredInstallFiles>
            <folder source="core" destination="" />
          </requiredInstallFiles>
          <installSteps order="Explicit">
            <installStep name="Textures">
              <optionalFileGroups order="Explicit">
                <group name="Resolution" type="SelectExactlyOne">
                  <plugins order="Explicit">
                    <plugin name="1K">
                      <description>Small textures.</description>
                      <files><folder source="tex\1k" destination="textures" /></files>
                      <typeDescriptor><type name="Optional"/></typeDescriptor>
                    </plugin>
                    <plugin name="2K">
                      <description><![CDATA[Sharp textures & more.]]></description>
                      <image path="fomod\images\2k.png" />
                      <files><folder source="tex\2k" destination="textures" priority="1" /></files>
                      <conditionFlags><flag name="res">2k</flag></conditionFlags>
                      <typeDescriptor><type name="Recommended"/></typeDescriptor>
                    </plugin>
                  </plugins>
                </group>
              </optionalFileGroups>
            </installStep>
            <installStep name="Extras">
              <visible><dependencies operator="And"><flagDependency flag="res" value="2k"/></dependencies></visible>
              <optionalFileGroups>
                <group name="Patches" type="SelectAny">
                  <plugins>
                    <plugin name="Base patch">
                      <description>For Base.</description>
                      <files><file source="patches\Patch.esp" destination="Patch.esp" /></files>
                      <typeDescriptor>
                        <dependencyType>
                          <defaultType name="NotUsable"/>
                          <patterns><pattern>
                            <dependencies operator="Or"><fileDependency file="Base.esm" state="Active"/></dependencies>
                            <type name="Recommended"/>
                          </pattern></patterns>
                        </dependencyType>
                      </typeDescriptor>
                    </plugin>
                    <plugin name="Always there">
                      <description>Required.</description>
                      <files><file source="extra.txt" destination="extra.txt" /></files>
                      <typeDescriptor><type name="Required"/></typeDescriptor>
                    </plugin>
                  </plugins>
                </group>
              </optionalFileGroups>
            </installStep>
          </installSteps>
          <conditionalFileInstalls><patterns>
            <pattern>
              <dependencies><flagDependency flag="res" value="2k"/></dependencies>
              <files><file source="readme2k.txt" destination="docs\readme.txt" /></files>
            </pattern>
          </patterns></conditionalFileInstalls>
        </config>""".trimIndent()

    private val archive = mapOf(
        "Sky Mod/fomod/ModuleConfig.xml" to config.toByteArray(Charsets.UTF_16),
        "Sky Mod/fomod/images/2k.png" to "png".toByteArray(),
        "Sky Mod/core/SkyMod.esp" to "plugin".toByteArray(),
        "Sky Mod/core/scripts/a.pex" to "script".toByteArray(),
        "Sky Mod/tex/1k/sky.dds" to "1k".toByteArray(),
        "Sky Mod/tex/2k/sky.dds" to "2k".toByteArray(),
        "Sky Mod/patches/Patch.esp" to "patch".toByteArray(),
        "Sky Mod/extra.txt" to "extra".toByteArray(),
        "Sky Mod/readme2k.txt" to "readme".toByteArray(),
    )

    private fun parse(): NexusFomod {
        val file = tmp.newFile("ModuleConfig.xml")
        file.writeBytes(config.toByteArray(Charsets.UTF_16))
        return NexusFomod.parse(file)
    }

    private fun states(vararg active: String): (String) -> NexusFomod.FileState =
        { p -> if (active.any { it.equals(p, true) }) NexusFomod.FileState.ACTIVE else NexusFomod.FileState.MISSING }

    @Before
    fun setUp() {
        File(context.filesDir, "nexus").deleteRecursively()
    }

    @Test
    fun theRootIsTheFolderHoldingFomod() {
        assertEquals("Sky Mod/", NexusFomod.root(archive.keys.toList()))
        assertEquals("", NexusFomod.root(listOf("fomod/ModuleConfig.xml", "a.esp")))
        assertNull(NexusFomod.root(listOf("a.esp")))
    }

    @Test
    fun recommendedOptionsArePickedAndTheirFlagsOpenLaterSteps() {
        val fomod = parse()
        assertEquals("Sky Mod", fomod.name)
        val session = NexusFomod.Session(fomod, states("Base.esm"))
        assertEquals(0, session.first())
        assertTrue(session.isPicked(0, 0, 1))
        assertFalse(session.isPicked(0, 0, 0))
        assertEquals(1, session.next(0))
        // The patch's own condition finds Base.esm active, so it is recommended and picked; the required option is fixed.
        // Without an order attribute options sort by name: "Always there" comes before "Base patch".
        assertEquals("Always there", fomod.steps[1].groups[0].options[0].name)
        assertEquals(NexusFomod.Kind.RECOMMENDED, session.kind(1, 0, 1))
        assertTrue(session.isPicked(1, 0, 1))
        assertTrue(session.isPicked(1, 0, 0))
        assertFalse(session.canChange(1, 0, 0))

        val placed = NexusFomod.place(session.entries(), archive.keys.map { it.removePrefix("Sky Mod/") }, "Data/").toMap()
        assertEquals("Data/SkyMod.esp", placed["core/SkyMod.esp"])
        assertEquals("Data/scripts/a.pex", placed["core/scripts/a.pex"])
        assertEquals("Data/textures/sky.dds", placed["tex/2k/sky.dds"])
        assertNull(placed["tex/1k/sky.dds"])
        assertEquals("Data/Patch.esp", placed["patches/Patch.esp"])
        assertEquals("Data/docs/readme.txt", placed["readme2k.txt"])
        assertEquals(listOf("SkyMod.esp", "Patch.esp"), NexusFomod.plugins(placed.toList(), "Data/"))
    }

    @Test
    fun aPickThatClearsAFlagHidesItsStepAndItsFiles() {
        val session = NexusFomod.Session(parse(), states())
        session.first()
        session.set(0, 0, 0, true)
        assertTrue(session.isPicked(0, 0, 0))
        assertFalse(session.isPicked(0, 0, 1))
        // Exactly one: the picked option can't be turned off, only replaced.
        session.set(0, 0, 0, false)
        assertTrue(session.isPicked(0, 0, 0))
        assertNull(session.next(0))

        val placed = NexusFomod.place(session.entries(), archive.keys.map { it.removePrefix("Sky Mod/") }, "Data/").toMap()
        assertEquals("Data/textures/sky.dds", placed["tex/1k/sky.dds"])
        assertNull(placed["patches/Patch.esp"])
        assertNull(placed["extra.txt"])
        assertNull(placed["readme2k.txt"])
    }

    @Test
    fun anOptionWhoseConditionFailsCannotBeTurnedOn() {
        val session = NexusFomod.Session(parse(), states())
        session.first()
        session.next(0)
        assertEquals(NexusFomod.Kind.NOT_USABLE, session.kind(1, 0, 1))
        assertFalse(session.isPicked(1, 0, 1))
        session.set(1, 0, 1, true)
        assertFalse(session.isPicked(1, 0, 1))
    }

    @Test
    fun optionsFollowPicksOnTheirOwnStep() {
        val file = tmp.newFile("same-step.xml")
        file.writeText("""<config><moduleName>M</moduleName><installSteps order="Explicit"><installStep name="S">
            <optionalFileGroups order="Explicit">
              <group name="Body" type="SelectExactlyOne"><plugins order="Explicit">
                <plugin name="A"><description/><conditionFlags><flag name="body">a</flag></conditionFlags><typeDescriptor><type name="Optional"/></typeDescriptor></plugin>
                <plugin name="B"><description/><conditionFlags><flag name="body">b</flag></conditionFlags><typeDescriptor><type name="Optional"/></typeDescriptor></plugin>
              </plugins></group>
              <group name="Patch" type="SelectAny"><plugins order="Explicit">
                <plugin name="For A"><description/><files><file source="a.esp"/></files><typeDescriptor><dependencyType><defaultType name="NotUsable"/>
                  <patterns><pattern><dependencies><flagDependency flag="body" value="a"/></dependencies><type name="Required"/></pattern></patterns>
                </dependencyType></typeDescriptor></plugin>
              </plugins></group>
            </optionalFileGroups></installStep></installSteps></config>""")
        val session = NexusFomod.Session(NexusFomod.parse(file), states())
        session.first()
        // A is the first usable pick, which makes its patch required at once.
        assertTrue(session.isPicked(0, 0, 0))
        assertEquals(NexusFomod.Kind.REQUIRED, session.kind(0, 1, 0))
        assertTrue(session.isPicked(0, 1, 0))
        session.set(0, 0, 1, true)
        assertEquals(NexusFomod.Kind.NOT_USABLE, session.kind(0, 1, 0))
        assertFalse(session.isPicked(0, 1, 0))
        assertTrue(session.entries().isEmpty())
        session.set(0, 0, 0, true)
        assertEquals(listOf("a.esp"), session.entries().map { it.source })
    }

    @Test
    fun aRevisitedStepFollowsPicksChangedBeforeIt() {
        val file = tmp.newFile("revisit.xml")
        file.writeText("""<config><moduleName>M</moduleName><installSteps order="Explicit">
            <installStep name="Body"><optionalFileGroups><group name="Body" type="SelectExactlyOne"><plugins order="Explicit">
              <plugin name="A"><description/><conditionFlags><flag name="body">a</flag></conditionFlags><typeDescriptor><type name="Optional"/></typeDescriptor></plugin>
              <plugin name="B"><description/><conditionFlags><flag name="body">b</flag></conditionFlags><typeDescriptor><type name="Optional"/></typeDescriptor></plugin>
            </plugins></group></optionalFileGroups></installStep>
            <installStep name="Patches"><optionalFileGroups order="Explicit">
              <group name="For A" type="SelectAny"><plugins><plugin name="A patch"><description/><files><file source="a.esp"/></files>
                <typeDescriptor><dependencyType><defaultType name="NotUsable"/><patterns><pattern><dependencies><flagDependency flag="body" value="a"/></dependencies>
                <type name="Required"/></pattern></patterns></dependencyType></typeDescriptor></plugin></plugins></group>
              <group name="For B" type="SelectAll"><plugins><plugin name="B patch"><description/><files><file source="b.esp"/></files>
                <typeDescriptor><dependencyType><defaultType name="NotUsable"/><patterns><pattern><dependencies><flagDependency flag="body" value="b"/></dependencies>
                <type name="Optional"/></pattern></patterns></dependencyType></typeDescriptor></plugin></plugins></group>
            </optionalFileGroups></installStep></installSteps></config>""")
        val session = NexusFomod.Session(NexusFomod.parse(file), states())
        session.first()
        assertEquals(1, session.next(0))
        assertTrue(session.isPicked(1, 0, 0))
        assertFalse(session.isPicked(1, 1, 0))
        assertEquals(listOf("a.esp"), session.entries().map { it.source })

        // Back on the first step, B makes the A patch unusable and the B patch, in a take-all group, picked.
        session.set(0, 0, 1, true)
        assertEquals(1, session.next(0))
        assertFalse(session.isPicked(1, 0, 0))
        assertTrue(session.isPicked(1, 1, 0))
        assertEquals(listOf("b.esp"), session.entries().map { it.source })
    }

    @Test
    fun anEmptyFileDestinationIsTheModFolder() {
        val entry = NexusFomod.Entry("alternatives/a.esp", "", folder = false, priority = 0, always = false, ifUsable = false)
        assertEquals(listOf("alternatives/a.esp" to "Data/a.esp"), NexusFomod.place(listOf(entry), listOf("alternatives/a.esp"), "Data/"))
    }

    @Test
    fun theGameLoadsItsOwnMastersAndCreationClubWithoutAList() {
        val game = tmp.newFolder("Skyrim Special Edition")
        File(game, "Skyrim.ccc").writeText("ccBGSSSE001-Fish.esm\r\n\r\nccQDRSSE001-SurvivalMode.esl\r\n")
        val implicit = NexusLayout.implicitPlugins(game, NexusLayout.bethesda("skyrimspecialedition")!!)
        assertTrue("Dragonborn.esm" in implicit)
        assertTrue("ccQDRSSE001-SurvivalMode.esl" in implicit)
        assertEquals(7, implicit.size)
    }

    @Test
    fun anInstallerArchiveWaitsForPicksAndInstallsThem() {
        val game = tmp.newFolder("Skyrim Special Edition")
        File(game, "Data").mkdirs()
        val prefix = tmp.newFolder("pfx")
        val target = NexusInstaller.Target(489830, "Skyrim Special Edition", game, prefix)
        val mod = NexusInstaller.Installed(489830, "skyrimspecialedition", 1704, 77, 78, "Sky Mod", "Main", "1", emptyList(), 0, 0)
        val zip = File(tmp.newFolder(), "sky.zip")
        ZipOutputStream(zip.outputStream()).use { z ->
            for ((path, body) in archive) {
                z.putNextEntry(ZipEntry(path))
                z.write(body)
                z.closeEntry()
            }
        }
        runCatching { NexusInstaller.installArchive(context, target, mod, zip, tmp.newFolder("staged")) }
        val choice = NexusInstaller.choosing
        assertNotNull(choice)
        assertNotNull(choice!!.image("fomod/images/2k.png"))
        tmp.newFile("outside.png")
        assertNull(choice.image("../../outside.png"))
        assertTrue(NexusInstaller.installed(context).isEmpty())

        NexusInstaller.placeChoice(context, choice)
        assertEquals("2k", File(game, "Data/textures/sky.dds").readText())
        assertEquals("plugin", File(game, "Data/SkyMod.esp").readText())
        assertEquals("extra", File(game, "Data/extra.txt").readText())
        assertFalse(File(game, "Data/fomod").exists())
        val installed = NexusInstaller.installed(context).single()
        assertEquals(listOf("SkyMod.esp"), installed.plugins)
        NexusInstaller.dismissChoice()

        NexusInstaller.uninstall(context, installed)
        assertEquals(emptyList<String>(), File(game, "Data").list()!!.toList())
    }

    @Test
    fun aPickedFileFinishedAfterItsChoicesAnswersTheSiteRequest() {
        val game = tmp.newFolder("Skyrim Special Edition")
        File(game, "Data").mkdirs()
        val target = NexusInstaller.Target(489830, "Skyrim Special Edition", game, tmp.newFolder("pfx"))
        val link = NexusInstaller.Link("skyrimspecialedition", 77, 78, "k", System.currentTimeMillis() + 60_000)
        val pending = File(context.filesDir, "nexus/pending.json")
        pending.parentFile!!.mkdirs()
        pending.writeText(org.json.JSONObject().put("skyrimspecialedition/77/78", org.json.JSONObject()
            .put("key", target.key).put("name", target.name).put("dir", game.path).put("at", System.currentTimeMillis())).toString())
        val zip = File(tmp.newFolder(), "sky.zip")
        ZipOutputStream(zip.outputStream()).use { z ->
            for ((path, body) in archive) {
                z.putNextEntry(ZipEntry(path))
                z.write(body)
                z.closeEntry()
            }
        }
        // A file the user picked has no Nexus file id.
        val mod = NexusInstaller.Installed(489830, "skyrimspecialedition", 1704, 77, 0, "Sky Mod", "sky.zip", "", emptyList(), 0, 0)
        runCatching { NexusInstaller.installArchive(context, target, mod, zip, tmp.newFolder("staged")) }
        val choice = NexusInstaller.choosing!!
        assertNotNull(NexusInstaller.waitingFor(context, link))

        NexusInstaller.placeChoice(context, choice)
        NexusInstaller.dismissChoice()

        assertNull(NexusInstaller.waitingFor(context, link))
        assertTrue(NexusInstaller.takeSuperseded(context, link))
    }
}
