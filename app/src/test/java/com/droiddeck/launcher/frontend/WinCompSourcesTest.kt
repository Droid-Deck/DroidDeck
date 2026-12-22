package com.droiddeck.launcher.frontend

import com.droiddeck.launcher.runtime.LinuxRuntime
import com.droiddeck.launcher.session.WinComponents
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreGameSidecar
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class WinCompSourcesTest {
    private val app get() = RuntimeEnvironment.getApplication()
    @get:Rule val tmp = TemporaryFolder()

    private fun game(folder: File?, source: String, appId: Int = 0x8123_4567.toInt(), library: String = Library.ADDED, name: String = "Game") =
        Library.SteamGame(appId, name, null, library, gameFiles = folder, source = source)

    private fun sidecar(folder: File, store: Store, extra: Map<String, String>) =
        StoreGameSidecar(store, "1", "Game", exe = "Game.exe", extra = extra).write(folder)

    private fun auto(findings: List<WinCompSources.Finding>) = findings.filter { it.auto }.map { it.component to it.origin }

    @Test fun battleNetRepairKeysMatchRuntimeProfileKeys() {
        val battlenet = game(null, Store.BATTLENET.id, 4242, library = "battlenet")
        val steam = game(null, Library.SOURCE_STEAM, 4242, library = "steam")

        assertEquals(battlenet.profileKey, AutoComponents.appKey(battlenet))
        assertEquals("4242", AutoComponents.appKey(steam))
    }


    @Test fun gogDependencyIdsMapToComponents() {
        assertEquals(listOf("vcredist2015"), WinCompSources.gog("MSVC2017_x64"))
        assertEquals(listOf("vcredist2022"), WinCompSources.gog("MSVC2022"))
        assertEquals(listOf("vcredist2013"), WinCompSources.gog("msvc2013"))
        assertEquals(listOf("d3dx9"), WinCompSources.gog("DirectX"))
        assertEquals(listOf("dotnet48"), WinCompSources.gog("DOTNET48"))
        assertEquals(listOf("dotnet472"), WinCompSources.gog("DotNet471"))
        assertEquals(listOf("physx"), WinCompSources.gog("PhysX"))
        assertEquals(listOf("oalinst"), WinCompSources.gog("OpenAL"))
        assertEquals(listOf("xna40"), WinCompSources.gog("XNA4"))
        assertEquals(emptyList<String>(), WinCompSources.gog("ISI"))
    }

    @Test fun epicPrerequisitesMapToComponents() {
        assertEquals(listOf("vcredist2022", "d3dx9"), WinCompSources.epic("Engine/Extras/Redist/en-us/UEPrereqSetup_x64.exe", ""))
        assertEquals(listOf("vcredist2022", "d3dx9"), WinCompSources.epic("Engine/Extras/Redist/en-us/UE4PrereqSetup_x64.exe", "UE4 Prerequisites (x64)"))
        assertEquals(listOf("vcredist2022", "d3dx9"), WinCompSources.epic("", "UE4 Prerequisites (x64)"))
        assertEquals(listOf("vcredist2013"), WinCompSources.epic("Redist/vcredist/2013/vcredist_x64.exe", "Visual C++"))
        assertEquals(emptyList<String>(), WinCompSources.epic("Installers/LauncherHelper.exe", "Launcher Helper"))
    }

    @Test fun xboxGamesAlwaysGetVisualCppAndTheirDeclaredRuntimes() {
        val folder = tmp.newFolder("xbox")
        val vc = listOf("vcredist2022" to "VC14", "vcredist2022_arm64" to "VC14")
        assertEquals(vc, WinCompSources.xbox(folder))
        File(folder, "MicrosoftGame.Config").writeText("""<Game><DesktopRegistration><DependencyList><KnownDependency Name="VC14"/></DependencyList></DesktopRegistration></Game>""")
        assertEquals(vc, WinCompSources.xbox(folder))
        sidecar(folder, Store.XBOX, emptyMap())
        assertEquals(listOf("vcredist2022" to WinCompSources.Origin.XBOX, "vcredist2022_arm64" to WinCompSources.Origin.XBOX),
            auto(WinCompSources.forGame(app, game(folder, Store.XBOX.id))).distinct())
    }

    @Test fun xboxInstallActionsTurnOnTheRuntimesTheyInstall() {
        val folder = tmp.newFolder("xbox-actions")
        val vc = listOf("vcredist2022" to "VC14", "vcredist2022_arm64" to "VC14")
        File(folder, "MicrosoftGame.config").writeText(
            """<Game><DesktopRegistration><CustomInstallActions>
              |<Folder>Installers</Folder>
              |<InstallActionList>
              |<InstallAction File="DirectX\DXSETUP.exe" Name="DX9Install" Arguments="/silent"/>
              |<InstallAction Arguments="/quiet" File="GameInputRedist.msi" Name="InstallGameInput"/>
              |<InstallAction File="vcredist_2010_x86.exe" Name="VC2010"/>
              |</InstallActionList>
              |<RepairActionList><RepairAction File="oalinst.exe" Name="OpenAL"/></RepairActionList>
              |</CustomInstallActions></DesktopRegistration></Game>""".trimMargin())
        assertEquals(vc + listOf("d3dx9" to "DX9Install", "vcredist2010" to "VC2010"), WinCompSources.xbox(folder))
        sidecar(folder, Store.XBOX, emptyMap())
        assertEquals(listOf("vcredist2022", "vcredist2022_arm64", "d3dx9", "vcredist2010").map { it to WinCompSources.Origin.XBOX },
            auto(WinCompSources.forGame(app, game(folder, Store.XBOX.id))).distinct())
    }

    @Test fun xboxInstallActionsFallBackToTheActionNameAndIgnoreUnknownInstallers() {
        assertEquals(listOf("DX9Install" to "Redist/setup.exe", "Setup" to "GameInputRedist.msi"),
            WinCompSources.xboxInstallActions("""<CustomInstallActions><Folder>Redist</Folder><InstallActionList>
              |<InstallAction File="setup.exe" Name="DX9Install"/><InstallAction Name="NoFile"/>
              |</InstallActionList></CustomInstallActions>
              |<CustomInstallActions><InstallActionList><InstallAction File="GameInputRedist.msi" Name="Setup"/>
              |</InstallActionList></CustomInstallActions>""".trimMargin()))
        val folder = tmp.newFolder("xbox-unknown")
        File(folder, "MicrosoftGame.config").writeText(
            """<Game><CustomInstallActions><Folder>Installers</Folder><InstallActionList>
              |<InstallAction File="GameInputRedist.msi" Name="InstallGameInput"/>
              |<InstallAction File="setup.exe" Name="DX9Install"/>
              |<InstallAction File="AntiCheat\Setup_AntiCheat.exe" Name="AC_1"/>
              |</InstallActionList></CustomInstallActions></Game>""".trimMargin())
        assertEquals(listOf("vcredist2022" to "VC14", "vcredist2022_arm64" to "VC14", "d3dx9" to "DX9Install"), WinCompSources.xbox(folder))
    }

    @Test fun xboxInstallActionsAcceptSingleQuotesAndSkipCommentedOutDeclarations() {
        assertEquals(listOf("DX9Install" to "Installers/DirectX\\DXSETUP.exe", "VC2010" to "Installers/vcredist_2010_x86.exe"),
            WinCompSources.xboxInstallActions("""<CustomInstallActions><Folder>Installers</Folder><InstallActionList>
              |<InstallAction File='DirectX\DXSETUP.exe' Name='DX9Install'/>
              |<!-- <InstallAction File="oalinst.exe" Name="OpenAL"/> -->
              |<!--
              |<InstallAction File="PhysX.msi" Name="PhysX"/>
              |-->
              |<InstallAction Name="VC2010" File="vcredist_2010_x86.exe"/>
              |</InstallActionList></CustomInstallActions>""".trimMargin()))
        val folder = tmp.newFolder("xbox-comments")
        File(folder, "MicrosoftGame.config").writeText(
            """<Game><DesktopRegistration>
              |<!-- <CustomInstallActions><InstallActionList><InstallAction File="oalinst.exe" Name="OpenAL"/></InstallActionList></CustomInstallActions> -->
              |<CustomInstallActions><InstallActionList>
              |<!-- <InstallAction File="xnafx40_redist.msi" Name="XNA"/> -->
              |<InstallAction File='DXSETUP.exe' Name='DX9Install'/>
              |</InstallActionList></CustomInstallActions></DesktopRegistration></Game>""".trimMargin())
        assertEquals(listOf("vcredist2022" to "VC14", "vcredist2022_arm64" to "VC14", "d3dx9" to "DX9Install"), WinCompSources.xbox(folder))
    }

    @Test fun xboxActionNamesDoNotTurnOnRuntimesForSkippedInstallers() {
        val folder = tmp.newFolder("xbox-skipped")
        File(folder, "MicrosoftGame.config").writeText(
            """<Game><CustomInstallActions><Folder>Installers</Folder><InstallActionList>
              |<InstallAction File="Agility\D3D12Redist.exe" Name="DirectX12"/>
              |<InstallAction File="EasyAntiCheat\EasyAntiCheat_Setup.exe" Name="DX9Install"/>
              |</InstallActionList></CustomInstallActions></Game>""".trimMargin())
        assertEquals(listOf("vcredist2022" to "VC14", "vcredist2022_arm64" to "VC14"), WinCompSources.xbox(folder))
        File(folder, "MicrosoftGame.config").writeText(
            """<Game><CustomInstallActions><Folder>Installers</Folder><InstallActionList>
              |<InstallAction File="Redist\setup.exe" Name="DirectX9"/>
              |</InstallActionList></CustomInstallActions></Game>""".trimMargin())
        assertEquals(listOf("vcredist2022" to "VC14", "vcredist2022_arm64" to "VC14", "d3dx9" to "DirectX9"), WinCompSources.xbox(folder))
    }

    @Test fun xboxInstallActionsReadAttributesAfterAQuotedGreaterThan() {
        assertEquals(listOf("DX9Install" to "Installers/DXSETUP.exe", "VC2010" to "Installers/vcredist_2010_x86.exe"),
            WinCompSources.xboxInstallActions("""<CustomInstallActions><Folder>Installers</Folder><InstallActionList>
              |<InstallAction Arguments="/quiet > install.log" File="DXSETUP.exe" Name="DX9Install"/>
              |<InstallAction Arguments='/q >> vc.log' Name="VC2010" File="vcredist_2010_x86.exe"/>
              |</InstallActionList></CustomInstallActions>""".trimMargin()))
    }

    @Test fun xboxInstallActionsIgnoreAttributeNamesInsideOtherValues() {
        assertEquals(listOf("InstallGameInput" to "GameInputRedist.msi", "VC2010" to "vcredist_2010_x86.exe"),
            WinCompSources.xboxInstallActions("""<CustomInstallActions><InstallActionList>
              |<InstallAction Arguments="/quiet File='DXSETUP.exe'" File="GameInputRedist.msi" Name="InstallGameInput"/>
              |<InstallAction Arguments='/q Name="DX9Install"' File="vcredist_2010_x86.exe" Name="VC2010"/>
              |<InstallAction Arguments="/q File='DXSETUP.exe'" Name="NoFile"/>
              |</InstallActionList></CustomInstallActions>""".trimMargin()))
        val folder = tmp.newFolder("xbox-nested")
        File(folder, "MicrosoftGame.config").writeText(
            """<Game><CustomInstallActions><InstallActionList>
              |<InstallAction Arguments="/quiet File='DXSETUP.exe'" File="GameInputRedist.msi" Name="InstallGameInput"/>
              |</InstallActionList></CustomInstallActions></Game>""".trimMargin())
        assertEquals(listOf("vcredist2022" to "VC14", "vcredist2022_arm64" to "VC14"), WinCompSources.xbox(folder))
    }

    @Test fun xboxDirectXActionInAVcredistFolderStillTurnsOnD3dx9() {
        val folder = tmp.newFolder("xbox-vcredist-folder")
        File(folder, "MicrosoftGame.config").writeText(
            """<Game><CustomInstallActions><Folder>vcredist</Folder><InstallActionList>
              |<InstallAction File="DXSETUP.exe" Name="DX9Install"/>
              |<InstallAction File="vcredist_2010_x86.exe" Name="VC2010"/>
              |</InstallActionList></CustomInstallActions></Game>""".trimMargin())
        assertEquals(listOf("vcredist2022" to "VC14", "vcredist2022_arm64" to "VC14", "d3dx9" to "DX9Install", "vcredist2010" to "VC2010"),
            WinCompSources.xbox(folder))
    }

    @Test fun xboxDirectXActionNestedInAVcredistFolderTurnsOnD3dx9() {
        val folder = tmp.newFolder("xbox-nested-directx")
        File(folder, "MicrosoftGame.config").writeText(
            """<Game><CustomInstallActions><Folder>vcredist</Folder><InstallActionList>
              |<InstallAction File="DirectX\install.exe" Name="DX9Install"/>
              |</InstallActionList></CustomInstallActions></Game>""".trimMargin())
        assertEquals(listOf("vcredist2022" to "VC14", "vcredist2022_arm64" to "VC14", "d3dx9" to "DX9Install"),
            WinCompSources.xbox(folder))
    }

    @Test fun xboxVcActionInsideADirectXFolderTurnsOnItsVcYear() {
        val folder = tmp.newFolder("xbox-vc-in-directx")
        File(folder, "MicrosoftGame.config").writeText(
            """<Game><CustomInstallActions><Folder>vcredist</Folder><InstallActionList>
              |<InstallAction File="2010\DirectX\vc2010.exe" Name="VC2010"/>
              |<InstallAction File="2010\DirectX\install.exe" Name="DX9Install"/>
              |</InstallActionList></CustomInstallActions></Game>""".trimMargin())
        assertEquals(listOf("vcredist2022" to "VC14", "vcredist2022_arm64" to "VC14", "vcredist2010" to "VC2010", "d3dx9" to "DX9Install"),
            WinCompSources.xbox(folder))
    }

    @Test fun xboxVcActionNotNamedVcFirstInsideADirectXFolderTurnsOnItsVcYear() {
        val folder = tmp.newFolder("xbox-setup-vc")
        File(folder, "MicrosoftGame.config").writeText(
            """<Game><CustomInstallActions><Folder>vcredist</Folder><InstallActionList>
              |<InstallAction File="2010\DirectX\setup_vc.exe" Name="VC2010"/>
              |<InstallAction File="2010\DirectX\install.exe" Name="DX9Install"/>
              |</InstallActionList></CustomInstallActions></Game>""".trimMargin())
        assertEquals(listOf("vcredist2022" to "VC14", "vcredist2022_arm64" to "VC14", "vcredist2010" to "VC2010", "d3dx9" to "DX9Install"),
            WinCompSources.xbox(folder))
    }

    @Test fun xboxDirectXActionWhoseNameEndsInSvcTurnsOnD3dx9() {
        val folder = tmp.newFolder("xbox-svc")
        File(folder, "MicrosoftGame.config").writeText(
            """<Game><CustomInstallActions><Folder>vcredist</Folder><InstallActionList>
              |<InstallAction File="2010\DirectX\DX9Install_svc.exe" Name="DX9Install"/>
              |</InstallActionList></CustomInstallActions></Game>""".trimMargin())
        assertEquals(listOf("vcredist2022" to "VC14", "vcredist2022_arm64" to "VC14", "d3dx9" to "DX9Install"),
            WinCompSources.xbox(folder))
    }

    @Test fun xboxVcActionKeepsItsOwnYearUnderAFolderOfAnotherYear() {
        val folder = tmp.newFolder("xbox-vc-year")
        File(folder, "MicrosoftGame.config").writeText(
            """<Game><CustomInstallActions><Folder>vcredist</Folder><InstallActionList>
              |<InstallAction File="DirectX\Jun2010\setup_vc2013.exe" Name="VC2013"/>
              |</InstallActionList></CustomInstallActions></Game>""".trimMargin())
        assertEquals(listOf("vcredist2022" to "VC14", "vcredist2022_arm64" to "VC14", "vcredist2013" to "VC2013"),
            WinCompSources.xbox(folder))
    }

    @Test fun xboxInstallActionsDecodeCharacterReferences() {
        assertEquals(listOf("InstallDX" to "Redist/DXSETUP.exe", "VC&2010" to "Redist/vcredist_2010_x86.exe", "\"Bad'" to "Redist/&#0;<x>.exe"),
            WinCompSources.xboxInstallActions("""<CustomInstallActions><Folder>Re&#x64;ist</Folder><InstallActionList>
              |<InstallAction File="&#68;XSETUP.exe" Name="InstallDX"/>
              |<InstallAction File='vcredist_2010_x86&#46;exe' Name="VC&amp;2010"/>
              |<InstallAction File="&#0;&lt;x&gt;.exe" Name="&quot;Bad&apos;"/>
              |</InstallActionList></CustomInstallActions>""".trimMargin()))
        val encoded = tmp.newFolder("xbox-encoded")
        File(encoded, "MicrosoftGame.config").writeText(
            """<Game><CustomInstallActions><InstallActionList>
              |<InstallAction File="&#68;XSETUP.exe" Name="InstallDX"/>
              |</InstallActionList></CustomInstallActions></Game>""".trimMargin())
        val literal = tmp.newFolder("xbox-literal")
        File(literal, "MicrosoftGame.config").writeText(
            """<Game><CustomInstallActions><InstallActionList>
              |<InstallAction File="DXSETUP.exe" Name="InstallDX"/>
              |</InstallActionList></CustomInstallActions></Game>""".trimMargin())
        assertEquals(listOf("vcredist2022" to "VC14", "vcredist2022_arm64" to "VC14", "d3dx9" to "InstallDX"), WinCompSources.xbox(encoded))
        assertEquals(WinCompSources.xbox(literal), WinCompSources.xbox(encoded))
    }

    @Test fun xboxPrerequisiteActionsInExcludedFoldersTurnOnNothing() {
        val folder = tmp.newFolder("xbox-excluded-prereq")
        File(folder, "MicrosoftGame.config").writeText(
            """<Game><CustomInstallActions><Folder>Agility</Folder><InstallActionList>
              |<InstallAction File="UE4PrereqSetup_x64.exe" Name="UE4Prereq"/>
              |</InstallActionList></CustomInstallActions></Game>""".trimMargin())
        assertEquals(listOf("vcredist2022" to "VC14", "vcredist2022_arm64" to "VC14"), WinCompSources.xbox(folder))
        File(folder, "MicrosoftGame.config").writeText(
            """<Game><CustomInstallActions><Folder>Installers</Folder><InstallActionList>
              |<InstallAction File="UE4PrereqSetup_x64.exe" Name="UE4Prereq"/>
              |</InstallActionList></CustomInstallActions></Game>""".trimMargin())
        assertEquals(listOf("vcredist2022" to "VC14", "vcredist2022_arm64" to "VC14", "d3dx9" to "UE4Prereq"), WinCompSources.xbox(folder))
    }

    @Test fun xboxInstallActionsReadACdataFolder() {
        assertEquals(listOf("UE4Prereq" to "Agility/UE4PrereqSetup_x64.exe"),
            WinCompSources.xboxInstallActions("""<CustomInstallActions><Folder><![CDATA[Agility]]></Folder><InstallActionList>
              |<InstallAction File="UE4PrereqSetup_x64.exe" Name="UE4Prereq"/>
              |</InstallActionList></CustomInstallActions>""".trimMargin()))
        val folder = tmp.newFolder("xbox-cdata-folder")
        File(folder, "MicrosoftGame.config").writeText(
            """<Game><CustomInstallActions><Folder> <![CDATA[Agility]]> </Folder><InstallActionList>
              |<InstallAction File="UE4PrereqSetup_x64.exe" Name="UE4Prereq"/>
              |</InstallActionList></CustomInstallActions></Game>""".trimMargin())
        assertEquals(listOf("vcredist2022" to "VC14", "vcredist2022_arm64" to "VC14"), WinCompSources.xbox(folder))
    }

    @Test fun unterminatedXboxConfigMarkupIsReadInOnePass() {
        val valid = """<CustomInstallActions><InstallActionList><InstallAction File="DXSETUP.exe" Name="DX9Install"/></InstallActionList></CustomInstallActions>"""
        val configs = listOf(
            "<CustomInstallActions><InstallActionList>" + "<InstallAction ".repeat(60_000) + "\"" +
                """<InstallAction File="DXSETUP.exe" Name="DX9Install"/></InstallActionList></CustomInstallActions>""",
            valid + "<CustomInstallActions>".repeat(60_000),
            valid + "<!--".repeat(60_000),
            "<CustomInstallActions><InstallActionList><InstallAction " + "a".repeat(60_000) + "/>" +
                """<InstallAction File="DXSETUP.exe" Name="DX9Install"/></InstallActionList></CustomInstallActions>""",
        )
        for (config in configs) {
            val start = System.nanoTime()
            assertEquals(listOf("DX9Install" to "DXSETUP.exe"), WinCompSources.xboxInstallActions(config))
            assertTrue((System.nanoTime() - start) / 1_000_000 < 5_000)
        }
    }

    @Test fun xboxVcActionInADirectXFolderTurnsOnItsVcYearNotD3dx9() {
        val folder = tmp.newFolder("xbox-vc-directx-folder")
        File(folder, "MicrosoftGame.config").writeText(
            """<Game><CustomInstallActions><Folder>DirectX</Folder><InstallActionList>
              |<InstallAction File="vc2010.exe" Name="VC2010"/>
              |</InstallActionList></CustomInstallActions></Game>""".trimMargin())
        assertEquals(listOf("vcredist2022" to "VC14", "vcredist2022_arm64" to "VC14", "vcredist2010" to "VC2010"), WinCompSources.xbox(folder))
    }

    @Test fun xboxInstallActionsAcceptWhitespaceInTheirTags() {
        assertEquals(listOf("DX9Install" to "Installers/DXSETUP.exe"),
            WinCompSources.xboxInstallActions("""<CustomInstallActions><Folder >Installers</Folder ><InstallActionList>
              |<InstallAction File="DXSETUP.exe" Name="DX9Install"/>
              |</InstallActionList></CustomInstallActions >""".trimMargin()))
        val folder = tmp.newFolder("xbox-folder-spacing")
        File(folder, "MicrosoftGame.config").writeText(
            """<Game><CustomInstallActions><Folder >Agility</Folder><InstallActionList>
              |<InstallAction File="UE4PrereqSetup_x64.exe" Name="UE4Prereq"/>
              |</InstallActionList></CustomInstallActions></Game>""".trimMargin())
        assertEquals(listOf("vcredist2022" to "VC14", "vcredist2022_arm64" to "VC14"), WinCompSources.xbox(folder))
    }

    @Test fun xboxFolderWhitespaceIsReadInOnePass() {
        val config = "<CustomInstallActions><Folder>" + " ".repeat(60_000) +
            """<InstallActionList><InstallAction File="DXSETUP.exe" Name="DX9Install"/></InstallActionList></CustomInstallActions>"""
        val start = System.nanoTime()
        assertEquals(listOf("DX9Install" to "DXSETUP.exe"), WinCompSources.xboxInstallActions(config))
        assertTrue((System.nanoTime() - start) / 1_000_000 < 5_000)
    }

    @Test fun anXboxConfigRewrittenInPlaceIsReadAgain() {
        val folder = tmp.newFolder("xbox-rewritten")
        val config = File(folder, "MicrosoftGame.config")
        config.writeText(
            """<Game><CustomInstallActions><InstallActionList>
              |<InstallAction File="Unknown.exe" Name="Unknown"/>
              |</InstallActionList></CustomInstallActions></Game>""".trimMargin())
        sidecar(folder, Store.XBOX, emptyMap())
        val game = game(folder, Store.XBOX.id)
        assertFalse(auto(AutoComponents.findings(app, game)).contains("d3dx9" to WinCompSources.Origin.XBOX))
        val folderTime = folder.lastModified()
        val configTime = config.lastModified()
        config.writeText(
            """<Game><CustomInstallActions><InstallActionList>
              |<InstallAction File="DXSETUP.exe" Name="DX9Install"/>
              |</InstallActionList></CustomInstallActions></Game>""".trimMargin())
        config.setLastModified(configTime + 2_000)
        folder.setLastModified(folderTime)
        assertTrue(auto(AutoComponents.findings(app, game)).contains("d3dx9" to WinCompSources.Origin.XBOX))
    }

    @Test fun otherStoresIgnoreAMicrosoftGameConfigInTheirFindingsSignature() {
        val folder = tmp.newFolder("gog-with-config")
        sidecar(folder, Store.GOG, emptyMap())
        val config = File(folder, "MicrosoftGame.config")
        config.writeText("<Game/>")
        val folderTime = folder.lastModified()
        val game = game(folder, Store.GOG.id)
        val before = AutoComponents.signature(app, game)
        config.writeText("<Game><CustomInstallActions/></Game>")
        config.setLastModified(config.lastModified() + 2_000)
        folder.setLastModified(folderTime)
        assertEquals(before, AutoComponents.signature(app, game))
    }

    @Test fun findingsCachedByTheEarlierDetectorsAreRecomputed() {
        val folder = tmp.newFolder("xbox-cached")
        File(folder, "MicrosoftGame.config").writeText(
            """<Game><CustomInstallActions><InstallActionList>
              |<InstallAction File="DXSETUP.exe" Name="DX9Install"/>
              |</InstallActionList></CustomInstallActions></Game>""".trimMargin())
        sidecar(folder, Store.XBOX, emptyMap())
        val game = game(folder, Store.XBOX.id)
        val stale = AutoComponents.signature(app, game).replaceFirst(Regex("^[^|]*"), "d4")
        File(app.filesDir, "wincomp-findings.json").writeText(
            JSONObject().put(AutoComponents.appKey(game)!!, JSONObject().put("sig", stale).put("findings", JSONArray())).toString())
        assertTrue(auto(AutoComponents.findings(app, game)).contains("d3dx9" to WinCompSources.Origin.XBOX))
        assertEquals(AutoComponents.findings(app, game), AutoComponents.cachedFindings(app, AutoComponents.appKey(game)!!))
    }

    @Test fun steamworksSharedDepotsMapToComponents() {
        assertEquals(listOf("vcredist2015_dll" to "VC++ 2015", "d3dx9" to "DirectX (June 2010)"), WinCompSources.steamDepots(listOf("228986", "228990", "999")))
        // Hotline Miami's OpenAL depot: the DLL-copy entry, which installs without running anything.
        assertEquals(listOf("oalinst_dll" to "OpenAL"), WinCompSources.steamDepots(listOf("229020")))
    }


    @Test fun steamTakesItsSharedDepotsAndTurnsThemOn() {
        val steamapps = tmp.newFolder("steamapps")
        val folder = File(steamapps, "common/Game").apply { mkdirs() }
        File(steamapps, "appmanifest_570.acf").writeText(
            "\"AppState\"\n{\n\t\"appid\"\t\t\"570\"\n\t\"SharedDepots\"\n\t{\n\t\t\"228986\"\t\t\"228980\"\n\t\t\"228990\"\t\t\"228980\"\n\t}\n}\n",
        )
        val findings = WinCompSources.forGame(app, game(folder, Library.SOURCE_STEAM, 570, library = "steam", name = "Dota"))
        assertEquals(listOf("vcredist2015_dll" to WinCompSources.Origin.STEAM, "d3dx9" to WinCompSources.Origin.STEAM), auto(findings))
        assertEquals(listOf("VC++ 2015", "Dota", "570"), findings.first().args)
    }

    @Test fun gogTakesTheBuildsDependencies() {
        val folder = tmp.newFolder("GogGame")
        sidecar(folder, Store.GOG, mapOf(WinCompSources.GOG_DEPENDENCIES to "MSVC2017_x64,DirectX,ISI"))
        val findings = WinCompSources.forGame(app, game(folder, "gog"))
        assertEquals(listOf("vcredist2015" to WinCompSources.Origin.GOG, "d3dx9" to WinCompSources.Origin.GOG), auto(findings))
        assertEquals(listOf("ISI"), findings.filter { it.component == null }.map { it.original })
    }

    @Test fun epicTakesTheManifestsPrerequisite() {
        val folder = tmp.newFolder("EpicGame")
        sidecar(folder, Store.EPIC, mapOf(WinCompSources.EPIC_PREREQ_PATH to "Engine/Extras/Redist/en-us/UEPrereqSetup_x64.exe", WinCompSources.EPIC_PREREQ_NAME to "UE Prerequisites"))
        assertEquals(listOf("vcredist2022" to WinCompSources.Origin.EPIC, "d3dx9" to WinCompSources.Origin.EPIC), auto(WinCompSources.forGame(app, game(folder, "epic"))))
    }

    @Test fun amazonTakesFuelJsonsPostInstall() {
        val folder = tmp.newFolder("AmazonGame")
        sidecar(folder, Store.AMAZON, emptyMap())
        File(folder, "fuel.json").writeText(JSONObject()
            .put("Main", JSONObject().put("Command", "Game.exe"))
            .put("PostInstall", org.json.JSONArray()
                .put(JSONObject().put("Command", "_CommonRedist\\vcredist\\2015\\vc_redist.x64.exe").put("Args", org.json.JSONArray().put("/q")))
                .put(JSONObject().put("Command", "_CommonRedist\\DirectX\\Jun2010\\DXSETUP.exe"))
                .put(JSONObject().put("Command", "Tools\\Activate.exe")))
            .toString())
        val findings = WinCompSources.forGame(app, game(folder, "amazon"))
        assertEquals(listOf("vcredist2015" to WinCompSources.Origin.AMAZON, "d3dx9" to WinCompSources.Origin.AMAZON), auto(findings))
        assertEquals(listOf("Activate.exe"), findings.filter { it.component == null }.map { it.original })
    }


    private fun appinfo(file: File, appId: Int) = writeAppinfo(file, appId)

    companion object {
    fun writeAppinfo(file: File, appId: Int) {
        val strings = listOf("appinfo", "common", "name", "depots", "228986", "depotfromapp", "228990", "1001", "maxsize")
        fun key(s: String) = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(strings.indexOf(s)).array()
        val kv = ByteArrayOutputStream().apply {
            fun map(k: String) { write(0x00); write(key(k)) }
            fun str(k: String, v: String) { write(0x01); write(key(k)); write(v.toByteArray()); write(0) }
            fun end() = write(0x08)
            map("appinfo"); map("common"); str("name", "Some Game"); end()
            map("depots"); map("228986"); str("depotfromapp", "228980"); end(); map("228990"); str("depotfromapp", "228980"); end()
            map("1001"); str("maxsize", "1"); end(); end(); end(); end()
        }.toByteArray()
        val body = ByteArray(60) + kv
        val table = ByteArrayOutputStream().apply {
            write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(strings.size).array())
            strings.forEach { write(it.toByteArray()); write(0) }
        }.toByteArray()
        val head = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).putInt(0x07564429).putInt(1)
        val entries = ByteBuffer.allocate(8 + body.size + 4).order(ByteOrder.LITTLE_ENDIAN).putInt(appId).putInt(body.size).put(body).putInt(0).array()
        head.putLong(16L + entries.size)
        file.parentFile!!.mkdirs()
        file.writeBytes(head.array() + entries + table)
    }
    }

    @Test fun steamsAppInfoIsReadForAnAppWithoutAManifest() {
        val file = File(tmp.newFolder(), "appinfo.vdf")
        appinfo(file, 1145360)
        val info = SteamAppInfo.read(file, 1145360)!!
        assertEquals("Some Game", info.name)
        assertEquals(listOf("228986", "228990"), info.sharedDepots)
        assertEquals(null, SteamAppInfo.read(file, 1))
    }

    @Test fun customWithAnAppidInItsFilesIsCertainAndOnByItself() {
        appinfo(SteamAppInfo.appinfoFile(app), 1145360)
        val folder = tmp.newFolder("Hades")
        File(folder, "steam_appid.txt").writeText("1145360")
        val exe = File(folder, "Hades.exe").apply { writeText("x") }
        assertEquals(SteamMatch.Certainty.FILES, SteamMatch.resolve(app, folder.path, exe, "Hades").certainty)
        val findings = WinCompSources.forGame(app, game(folder, Library.ADDED, name = "Hades"))
        assertEquals(listOf("vcredist2015_dll" to WinCompSources.Origin.STEAM, "d3dx9" to WinCompSources.Origin.STEAM), auto(findings))
    }

    @Test fun customMatchedByNameIsOnlyRecommended() {
        appinfo(SteamAppInfo.appinfoFile(app), 1145360)
        val folder = tmp.newFolder("Hades Named")
        val exe = File(folder, "Hades.exe").apply { writeText("x") }
        assertEquals(SteamMatch.Certainty.NAME, SteamMatch.resolve(app, folder.path, exe, "Hades") { 1145360 }.certainty)
        val findings = WinCompSources.forGame(app, game(folder, Library.ADDED, name = "Hades"))
        assertTrue(auto(findings).isEmpty())
        assertEquals(listOf("vcredist2015_dll", "d3dx9"), findings.filter { it.origin == WinCompSources.Origin.STEAM_NAME }.map { it.component })
    }

    @Test fun customWithNoMatchHasTheFolderScanOnly() {
        val folder = tmp.newFolder("Unknown")
        File(folder, "_CommonRedist/vcredist/2013").mkdirs()
        File(folder, "_CommonRedist/vcredist/2013/vcredist_x64.exe").writeText("x")
        val findings = WinCompSources.forGame(app, game(folder, Library.ADDED))
        assertTrue(auto(findings).isEmpty())
        assertEquals(listOf("vcredist2013" to WinCompSources.Origin.FOLDER), findings.map { it.component to it.origin })
    }


    private fun ready(name: String) = WinComponents.Component(name, "", "", "ready", emptyList(),
        listOf(WinComponents.Step("override_dll", JSONObject().put("dll", "x").put("type", "native"))))

    @Test fun onlyAutoFindingsThatInstallHereTurnOn() {
        val catalog = listOf(ready("vcredist2015_dll"), ready("vcredist2015"), ready("d3dx9"),
            WinComponents.Component("physx", "", "", "broken", emptyList(), emptyList())).associateBy { it.name }
        val findings = listOf(
            WinCompSources.Finding("vcredist2015", "MSVC2017", WinCompSources.Origin.GOG, true),
            WinCompSources.Finding("physx", "PhysX", WinCompSources.Origin.GOG, true),
            WinCompSources.Finding("d3dx9", "d3dx9_43.dll", WinCompSources.Origin.FOLDER, false),
        )
        val picks = AutoComponents.autoPicks(findings, catalog)
        assertEquals(listOf("vcredist2015_dll"), picks.keys.toList())
        assertEquals("GOG", picks.getValue("vcredist2015_dll").kind)
    }

    @Test fun nativeD3dxSelectsItsEffectCompilersForEveryAutomaticSource() {
        val catalog = listOf(ready("d3dx9"), ready("d3dcompiler_42"), ready("d3dcompiler_43")).associateBy { it.name }
        for (origin in WinCompSources.Origin.values()) {
            val finding = WinCompSources.Finding("d3dx9", "DirectX", origin, true)
            val picks = AutoComponents.autoPicks(listOf(finding), catalog)
            assertEquals(setOf("d3dx9", "d3dcompiler_42", "d3dcompiler_43"), picks.keys)
            assertEquals(origin.name, picks.getValue("d3dcompiler_43").kind)
            assertEquals(picks.getValue("d3dx9").args, picks.getValue("d3dcompiler_43").args)
            assertEquals(setOf("d3dx9"), AutoComponents.autoPicks(listOf(finding), catalog, mapOf("d3dx9" to false)).keys)
            assertTrue(AutoComponents.autoPicks(listOf(finding.copy(auto = false)), catalog).isEmpty())
        }
        assertEquals(setOf("d3dcompiler_42", "d3dcompiler_43"),
            AutoComponents.autoPicks(emptyList(), catalog, mapOf("d3dx9" to true)).keys)
        assertTrue(AutoComponents.autoPicks(emptyList(), catalog, mapOf("xact" to true)).isEmpty())
    }

    @Test fun effectCompilerSelectionKeepsIndependentFindingsAndSkipsUnavailableComponents() {
        val catalog = listOf(ready("d3dx9"), ready("d3dcompiler_43"),
            WinComponents.Component("d3dcompiler_42", "", "", "broken", emptyList(), emptyList())).associateBy { it.name }
        val findings = listOf(
            WinCompSources.Finding("d3dx9", "DirectX", WinCompSources.Origin.GOG, true),
            WinCompSources.Finding("d3dcompiler_43", "Compiler", WinCompSources.Origin.STEAM, true),
        )
        val picks = AutoComponents.autoPicks(findings, catalog)
        assertEquals(setOf("d3dx9", "d3dcompiler_43"), picks.keys)
        assertEquals("STEAM", picks.getValue("d3dcompiler_43").kind)
        assertEquals(picks.keys, AutoComponents.autoPicks(findings, catalog, mapOf("d3dx9" to false)).keys)
        assertEquals(setOf("d3dx9"), AutoComponents.autoPicks(findings.take(1), catalog - "d3dcompiler_43").keys)
    }

    @Test fun theUsersSwitchWinsOverAnAutoPickEitherWay() {
        val key = "12345"
        WinComponents.setAuto(app, key, mapOf("d3dx9" to WinComponents.AutoReason("GOG", listOf("DirectX")), "xact" to WinComponents.AutoReason("GOG", listOf("XACT"))))
        assertEquals(listOf("d3dx9", "xact"), WinComponents.picks(app, key))
        WinComponents.setUser(app, key, "d3dx9", false)
        WinComponents.setUser(app, key, "oalinst_dll", true)
        assertEquals(listOf("xact", "oalinst_dll"), WinComponents.picks(app, key))
        WinComponents.setAuto(app, key, mapOf("d3dx9" to WinComponents.AutoReason("GOG", listOf("DirectX"))))
        assertEquals(listOf("oalinst_dll"), WinComponents.picks(app, key))
        assertEquals(mapOf("d3dx9" to false, "oalinst_dll" to true), WinComponents.selection(app, key).user)
        val text = File(app.filesDir, "wincomponents.json").readText()
        assertEquals(1, JSONObject(text).getInt("version"))
        assertEquals("oalinst_dll", JSONObject(text).getJSONObject("games").getJSONArray(key).getString(0))
    }

    @Test fun picksFromBeforeOverridesAreTheUsersOwn() {
        File(app.filesDir, "wincomponents.json").writeText("""{"version":1,"games":{"777":["d3dx9","xact"]}}""")
        assertEquals(mapOf("d3dx9" to true, "xact" to true), WinComponents.selection(app, "777").user)
        assertEquals(listOf("d3dx9", "xact"), WinComponents.picks(app, "777"))
    }

    @Test fun artAndComponentsShareOneSteamMatch() {
        val folder = tmp.newFolder("Shared")
        val exe = File(folder, "Shared.exe").apply { writeText("x") }
        val art = AddedGames.Game(folder, "Shared", exe, "/g/Shared.exe", "/g", 0x81234567L, 0L, emptyList())
        val match = AddedGameArt.steamMatch(app, art) { 4242 }
        assertEquals(4242, match.appId)
        assertEquals(4242, SteamMatch.get(app, folder.path)!!.appId)
        assertEquals(SteamMatch.Certainty.NAME, SteamMatch.get(app, folder.path)!!.certainty)
        assertFalse(WinCompSources.forGame(app, game(folder, Library.ADDED)).any { it.auto })
    }

    private val catalog3 = listOf(ready("d3dx9"), ready("vcredist2013_dll"), ready("vcredist2019_dll"))
    private val installedNow = mutableSetOf<String>()
    private val downloaded = ArrayList<String>()
    private var session = false
    private var gameUp = false

    private fun payback(appId: Int = 1262580): Library.SteamGame {
        val steamapps = tmp.newFolder("steamapps")
        val folder = File(steamapps, "common/Payback").apply { mkdirs() }
        File(steamapps, "appmanifest_$appId.acf").writeText(
            "\"AppState\"\n{\n\t\"SharedDepots\"\n\t{\n\t\t\"228985\"\t\t\"228980\"\n\t\t\"228988\"\t\t\"228980\"\n\t\t\"228990\"\t\t\"228980\"\n\t}\n}\n",
        )
        return game(folder, Library.SOURCE_STEAM, appId, library = "steam", name = "Need for Speed Payback")
    }

    private fun <T> withFakeWorker(block: () -> T): T {
        val steamPics = SteamAppInfo.pics
        SteamAppInfo.pics = { null }
        AutoComponents.repairFailures.value = emptyMap()
        AutoComponents.catalogOf = { _, _ -> catalog3 }
        AutoComponents.installedOf = { installedNow.toSet() }
        AutoComponents.installer = { _, c, _, _ -> downloaded.add(c.name); installedNow.add(c.name); null }
        AutoComponents.sessionRunning = { session }
        AutoComponents.unfavourable = { false }
        AutoComponents.online = { true }
        AutoComponents.gameRunning = { gameUp }
        AutoComponents.runNow = true
        try {
            return block()
        } finally {
            AutoComponents.runNow = false
            SteamAppInfo.pics = steamPics
            AutoComponents.repairFailures.value = emptyMap()
            AutoComponents.catalogOf = { c, network -> if (network) WinComponents.fetch(c) else WinComponents.cached(c) }
            AutoComponents.installedOf = { WinComponents.installedIds(it).toSet() }
            AutoComponents.installer = { c, comp, all, progress -> WinComponents.install(c, comp, all, progress) }
            AutoComponents.sessionRunning = { com.droiddeck.launcher.session.SessionState.running }
            AutoComponents.online = { c -> AutoComponents.isOnline(c) }
            AutoComponents.gameRunning = { false }
        }
    }

    @Test fun installedD3dxGainsCompilersWithoutReplacingUserChoices() = withFakeWorker {
        AutoComponents.catalogOf = { _, _ -> catalog3 + ready("d3dcompiler_42") + ready("d3dcompiler_43") }
        installedNow.addAll(catalog3.map { it.name })
        val game = payback()
        WinComponents.setUser(app, "1262580", "d3dcompiler_42", false)
        AutoComponents.queueGame(app, game, asked = true)
        assertEquals(listOf("d3dcompiler_43"), downloaded)
        assertEquals(setOf("d3dx9", "vcredist2013_dll", "vcredist2019_dll", "d3dcompiler_43"), WinComponents.picks(app, "1262580").toSet())
        assertEquals(mapOf("d3dcompiler_42" to false), WinComponents.selection(app, "1262580").user)
        assertTrue(AutoComponents.Pending.ids(app, "1262580").isEmpty())
        AutoComponents.queueGame(app, game, asked = true)
        assertEquals(listOf("d3dcompiler_43"), downloaded)
        WinComponents.setUser(app, "1262580", "d3dx9", false)
        AutoComponents.queueGame(app, game, asked = true)
        assertEquals(setOf("vcredist2013_dll", "vcredist2019_dll"), WinComponents.picks(app, "1262580").toSet())
    }

    @Test fun manuallySelectedD3dxQueuesCompilersBeforeLaunch() = withFakeWorker {
        AutoComponents.catalogOf = { _, _ -> catalog3 + ready("d3dcompiler_42") + ready("d3dcompiler_43") }
        installedNow.add("d3dx9")
        val game = game(tmp.newFolder("ManualEffects"), Library.ADDED)
        val key = AutoComponents.appKey(game)!!
        WinComponents.setUser(app, key, "d3dx9", true)
        WinComponents.setUser(app, key, "d3dcompiler_42", false)
        session = true
        gameUp = true
        assertTrue(AutoComponents.prepareLaunch(app, game))
        assertEquals(listOf("d3dcompiler_43"), AutoComponents.Pending.ids(app, key))
        assertTrue(downloaded.isEmpty())
        gameUp = false
        AutoComponents.drain(app)
        assertEquals(listOf("d3dcompiler_43"), downloaded)
        assertEquals(setOf("d3dx9", "d3dcompiler_43"), WinComponents.picks(app, key).toSet())
        assertTrue(AutoComponents.Pending.ids(app, key).isEmpty())
    }

    @Test fun anExplicitCheckRefreshesTheCatalogAndAnOfflineCheckUsesTheCache() = withFakeWorker {
        installedNow.addAll(catalog3.map { it.name })
        val requests = ArrayList<Boolean>()
        AutoComponents.catalogOf = { _, network -> requests.add(network); catalog3 }
        val game = payback()
        AutoComponents.queueGame(app, game, asked = true)
        assertTrue(requests.first())
        requests.clear()
        AutoComponents.online = { false }
        AutoComponents.queueGame(app, game, asked = true)
        assertFalse(requests.first())
    }

    @Test fun aSweepRefreshesTheCatalogOnlyOnAFavourableConnection() = withFakeWorker {
        installedNow.addAll(catalog3.map { it.name })
        val requests = ArrayList<Boolean>()
        AutoComponents.catalogOf = { _, network -> requests.add(network); catalog3 }
        val games = listOf(payback())
        AutoComponents.sweep(app, games)
        assertTrue(requests.first())
        requests.clear()
        AutoComponents.unfavourable = { true }
        AutoComponents.sweep(app, games)
        assertFalse(requests.contains(true))
        requests.clear()
        AutoComponents.unfavourable = { false }
        AutoComponents.online = { false }
        AutoComponents.sweep(app, games)
        assertFalse(requests.contains(true))
    }

    @Test fun aSteamListedComponentNotYetDownloadedTurnsOnWhenItLands() = withFakeWorker {
        installedNow.add("d3dx9")
        val game = payback()
        WinComponents.setUser(app, "1262580", "vcredist2019_dll", false)
        AutoComponents.queueGame(app, game, asked = true)
        assertEquals(listOf("vcredist2013_dll"), downloaded)
        val sel = WinComponents.selection(app, "1262580")
        assertEquals(setOf("d3dx9", "vcredist2013_dll", "vcredist2019_dll"), sel.auto.keys)
        assertEquals(setOf("d3dx9", "vcredist2013_dll"), WinComponents.picks(app, "1262580").toSet())
        assertEquals("STEAM", sel.auto.getValue("vcredist2013_dll").kind)
        assertEquals(3, AutoComponents.cachedFindings(app, "1262580")!!.count { it.auto })
    }

    @Test fun downloadCallbacksReuseTheCatalogInsteadOfRefreshingAgain() = withFakeWorker {
        val requests = ArrayList<Boolean>()
        AutoComponents.catalogOf = { _, network -> requests.add(network); catalog3 }
        AutoComponents.queueGame(app, payback(), asked = true)
        assertEquals(3, downloaded.size)
        assertEquals(1 + downloaded.size, requests.count { it })
    }

    @Test fun normalLaunchRecordsPendingComponentsBeforeQueueingTheirRepairs() = withFakeWorker {
        AutoComponents.installer = { _, c, _, _ ->
            assertTrue(c.name in AutoComponents.Pending.ids(app, "1262580"))
            assertEquals(c.revision, AutoComponents.Pending.revision(app, c.name))
            downloaded.add(c.name)
            installedNow.add(c.name)
            null
        }

        AutoComponents.queueGame(app, payback(), asked = true)

        assertTrue(AutoComponents.Pending.ids(app, "1262580").isEmpty())
    }

    @Test fun launchDropsAStaleAutomaticPickAndKeepsTheUsersOwn() = withFakeWorker {
        AutoComponents.catalogOf = { _, _ -> catalog3 + ready("dotnet48") + ready("dotnet40") }
        installedNow.addAll(catalog3.map { it.name } + "dotnet48" + "dotnet40")
        val game = payback()
        val reason = WinComponents.AutoReason("STEAM", listOf("old"))
        WinComponents.setAuto(app, "1262580", mapOf("d3dx9" to reason, "dotnet48" to reason))
        WinComponents.setUser(app, "1262580", "dotnet40", true)
        session = true
        gameUp = true

        assertTrue(AutoComponents.prepareLaunch(app, game))

        assertEquals(setOf("d3dx9", "vcredist2013_dll", "vcredist2019_dll", "dotnet40"), WinComponents.picks(app, "1262580").toSet())
        assertTrue(downloaded.isEmpty())
    }

    private fun net3Game(name: String, vararg installers: String = arrayOf("DotNet/4.0/dotnetfx35setup.exe")): Library.SteamGame {
        val folder = File(tmp.newFolder(name), "Net3").apply { mkdirs() }
        sidecar(folder, Store.AMAZON, emptyMap())
        File(folder, "fuel.json").writeText("""{"PostInstall":[${installers.joinToString(",") { """{"Command":"$it"}""" }}]}""")
        return game(folder, Store.AMAZON.id)
    }

    private fun scannedBefore(key: String, vararg picks: Pair<String, String>) = File(app.filesDir, "wincomp-findings.json").writeText(
        """{"$key":{"sig":"d4|1","findings":[${picks.joinToString(",") { (component, original) ->
            """{"component":"$component","original":"$original","origin":"AMAZON","auto":true,"args":[]}"""
        }}]}}""",
    )

    @Test fun aFrameworkSwitchedOffStaysOffWhenTheSameInstallerIsReadAsAnotherVersion() = withFakeWorker {
        AutoComponents.catalogOf = { _, _ -> catalog3 + ready("dotnet40") + ready("dotnet35") }
        val game = net3Game("off")
        val key = AutoComponents.appKey(game)!!
        scannedBefore(key, "dotnet40" to "dotnetfx35setup.exe")
        WinComponents.setUser(app, key, "dotnet40", false)
        WinComponents.setUser(app, key, "d3dx9", true)

        assertTrue(AutoComponents.prepareLaunch(app, game))
        assertEquals(mapOf("dotnet40" to false, "d3dx9" to true, "dotnet35" to false), WinComponents.selection(app, key).user)
        assertFalse("dotnet35" in downloaded)

        WinComponents.setUser(app, key, "dotnet35", true)
        assertTrue(AutoComponents.prepareLaunch(app, game))
        assertTrue("dotnet35" in WinComponents.picks(app, key))
    }

    @Test fun aSwitchedOffFrameworkIsNotCarriedToADifferentInstaller() = withFakeWorker {
        AutoComponents.catalogOf = { _, _ -> catalog3 + ready("dotnet48") + ready("dotnet35") }
        val game = net3Game("other")
        val key = AutoComponents.appKey(game)!!
        scannedBefore(key, "dotnet48" to "ndp48.exe")
        WinComponents.setUser(app, key, "dotnet48", false)

        assertTrue(AutoComponents.prepareLaunch(app, game))
        assertEquals(mapOf("dotnet48" to false), WinComponents.selection(app, key).user)
        assertTrue("dotnet35" in WinComponents.picks(app, key))
    }

    @Test fun aFrameworkLeftOnIsReplacedByTheOneTheInstallerNames() = withFakeWorker {
        AutoComponents.catalogOf = { _, _ -> catalog3 + ready("dotnet40") + ready("dotnet35") }
        installedNow.addAll(listOf("dotnet40", "dotnet35"))
        val game = net3Game("on")
        val key = AutoComponents.appKey(game)!!
        scannedBefore(key, "dotnet40" to "dotnetfx35setup.exe")
        WinComponents.setAuto(app, key, mapOf("dotnet40" to WinComponents.AutoReason("AMAZON", listOf("old"))))

        assertTrue(AutoComponents.prepareLaunch(app, game))
        assertEquals(emptyMap<String, Boolean>(), WinComponents.selection(app, key).user)
        assertEquals(listOf("dotnet35"), WinComponents.picks(app, key))
    }

    @Test fun aFrameworkLeftOnForAnotherInstallerIsNotSwitchedOff() = withFakeWorker {
        AutoComponents.catalogOf = { _, _ -> catalog3 + ready("dotnet45") + ready("dotnet452") }
        val game = net3Game("kept", "DotNet/ndp451.exe", "DotNet/ndp452.exe")
        val key = AutoComponents.appKey(game)!!
        scannedBefore(key, "dotnet45" to "ndp451.exe", "dotnet452" to "ndp452.exe")
        WinComponents.setUser(app, key, "dotnet45", false)

        assertTrue(AutoComponents.prepareLaunch(app, game))
        assertEquals(mapOf("dotnet45" to false), WinComponents.selection(app, key).user)
        assertTrue("dotnet452" in WinComponents.picks(app, key))
    }

    @Test fun installersSharingAFileNameMustAllHaveBeenSwitchedOff() = withFakeWorker {
        AutoComponents.catalogOf = { _, _ -> catalog3 + ready("dotnet40") + ready("dotnet35") }
        val installers = arrayOf("DotNet/3.5/dotnetfx35setup.exe", "DotNet/4.0/dotnetfx35setup.exe")
        val game = net3Game("twins", *installers)
        val key = AutoComponents.appKey(game)!!
        scannedBefore(key, "dotnet35" to "dotnetfx35setup.exe", "dotnet40" to "dotnetfx35setup.exe")
        WinComponents.setUser(app, key, "dotnet40", false)

        assertTrue(AutoComponents.prepareLaunch(app, game))
        assertEquals(mapOf("dotnet40" to false), WinComponents.selection(app, key).user)
        assertTrue("dotnet35" in WinComponents.picks(app, key))
    }

    @Test fun aLaunchWithUnchangedPicksRepairsAStaleGuestCopy() = withFakeWorker {
        AutoComponents.catalogOf = { _, _ -> catalog3 }
        installedNow.addAll(catalog3.map { it.name })
        val game = payback()
        val guest = File(com.droiddeck.launcher.runtime.LinuxRuntime.rootDir(app).apply { mkdirs() }, "root/.config/droiddeck/wincomponents.json")
        assertTrue(AutoComponents.prepareLaunch(app, game))
        val published = guest.readText()
        guest.writeText("{}")

        assertTrue(AutoComponents.prepareLaunch(app, game))

        assertEquals(published, guest.readText())
    }

    @Test fun launchDiscoveryPersistsMissingComponentsWhileAWorkerWaitsForTheSession() = withFakeWorker {
        session = true
        gameUp = true
        val appId = 9876543

        assertTrue(AutoComponents.prepareLaunch(app, payback(appId)))

        assertEquals(setOf("d3dx9", "vcredist2013_dll", "vcredist2019_dll"), AutoComponents.Pending.ids(app, appId.toString()).toSet())
        session = false
        gameUp = false
        AutoComponents.drain(app)
    }

    @Test fun launchDiscoveryUsesFreshCatalogAndIncludesManualDependencies() = withFakeWorker {
        session = true
        gameUp = true
        val appId = 9876544
        val manual = WinComponents.Component("manual_component", "", "", "ready", listOf("d3dx9"), emptyList(), revision = 3)
        val catalog = catalog3 + manual
        val requests = ArrayList<Boolean>()
        AutoComponents.catalogOf = { _, network -> requests.add(network); catalog }
        WinComponents.setUser(app, appId.toString(), manual.name, true)

        assertTrue(AutoComponents.prepareLaunch(app, game(null, Library.SOURCE_STEAM, appId, library = "steam")))

        assertTrue(requests.contains(true))
        assertEquals(setOf("manual_component", "d3dx9"), AutoComponents.Pending.ids(app, appId.toString()).toSet())
        session = false
        gameUp = false
        AutoComponents.drain(app)
    }

    @Test fun pendingRepairsSurviveTemporaryCatalogFetchFailure() = withFakeWorker {
        val id = "vcredist2010_dll"
        AutoComponents.catalogOf = { _, _ -> null }

        AutoComponents.queueRepair(app, id, "4242", revision = 2)

        assertEquals(listOf(id), AutoComponents.Pending.ids(app, "4242"))
        assertEquals(2, AutoComponents.Pending.revision(app, id))
    }

    @Test fun launchCanProceedWithoutCatalogOnlyWhenNoRepairIsPending() = withFakeWorker {
        AutoComponents.catalogOf = { _, _ -> null }
        val noPending = game(null, Library.SOURCE_STEAM, 9876545, library = "steam")
        assertTrue(AutoComponents.prepareLaunch(app, noPending))

        AutoComponents.Pending.add(app, "9876546", listOf("vcredist2010_dll"), mapOf("vcredist2010_dll" to 2))
        val pending = game(null, Library.SOURCE_STEAM, 9876546, library = "steam")
        assertFalse(AutoComponents.prepareLaunch(app, pending))
        assertEquals(listOf("vcredist2010_dll"), AutoComponents.Pending.ids(app, "9876546"))
    }

    @Test fun offlineLaunchPersistsMissingSelectedComponentsWithoutACatalog() = withFakeWorker {
        AutoComponents.catalogOf = { _, _ -> null }
        AutoComponents.online = { false }
        val appId = 9876547
        val id = "vcredist2010_dll"
        WinComponents.setUser(app, appId.toString(), id, true)

        assertFalse(AutoComponents.prepareLaunch(app, game(null, Library.SOURCE_STEAM, appId, library = "steam")))
        assertEquals(listOf(id), AutoComponents.Pending.ids(app, appId.toString()))
        AutoComponents.catalogOf = { _, _ -> catalog3 + ready(id) }
        AutoComponents.online = { true }
        AutoComponents.drain(app)
    }

    @Test fun pendingRepairsKeepTheirRequiredRevisionUntilTheyFinish() = withFakeWorker {
        val repair = WinComponents.Component("vcredist2010_dll", "", "", "ready", emptyList(), emptyList(), revision = 2)
        AutoComponents.catalogOf = { _, _ -> catalog3 + repair }
        WinComponents.setUser(app, "4242", repair.name, true)
        session = true
        gameUp = true
        AutoComponents.restoreMissing(app)
        val pending = File(com.droiddeck.launcher.runtime.LinuxRuntime.rootDir(app), "root/.config/droiddeck/wincomponents-pending.json")
        fun revision() = JSONObject(pending.readText()).getJSONObject("revisions").getInt(repair.name)
        assertEquals(2, revision())
        AutoComponents.Pending.add(app, "other", listOf(repair.name), mapOf(repair.name to 1))
        AutoComponents.Pending.set(app, "4242", listOf(repair.name))
        assertEquals(2, revision())
        gameUp = false
        AutoComponents.drain(app)
        assertFalse(JSONObject(pending.readText()).getJSONObject("revisions").has(repair.name))
    }

    @Test fun manualRepairKeepsPendingWhenCatalogIsOlderThanRequestedRevision() = withFakeWorker {
        val repair = WinComponents.Component("vcredist2010_dll", "", "", "ready", emptyList(), emptyList(), revision = 1)
        AutoComponents.catalogOf = { _, _ -> catalog3 + repair }
        installedNow.add(repair.name)
        AutoComponents.Pending.add(app, "4242", listOf(repair.name), mapOf(repair.name to 2))
        AutoComponents.queueRepair(app, repair.name, "4242", revision = 1)
        AutoComponents.drain(app)
        assertEquals("The component catalog is older than the requested revision", AutoComponents.repairFailures.value[repair.name])
        assertEquals(listOf(repair.name), AutoComponents.Pending.ids(app, "4242"))
        val pendingFile = File(com.droiddeck.launcher.runtime.LinuxRuntime.rootDir(app), "root/.config/droiddeck/wincomponents-pending.json")
        assertEquals(2, JSONObject(pendingFile.readText()).getJSONObject("revisions").getInt(repair.name))
    }

    @Test fun restoreRequeuesPersistedRevisionEvenWhenOlderComponentIsInstalled() = withFakeWorker {
        val repair = WinComponents.Component("vcredist2010_dll", "", "", "ready", emptyList(), emptyList(), revision = 1)
        AutoComponents.catalogOf = { _, _ -> catalog3 + repair }
        installedNow.add(repair.name)
        AutoComponents.Pending.add(app, "4242", listOf(repair.name), mapOf(repair.name to 2))
        assertTrue(WinComponents.selections(app).isEmpty())
        assertTrue(AutoComponents.restoreMissing(app).isEmpty())
        assertEquals("The component catalog is older than the requested revision", AutoComponents.repairFailures.value[repair.name])
        assertEquals(listOf(repair.name), AutoComponents.Pending.ids(app, "4242"))
        assertEquals(2, AutoComponents.Pending.revision(app, repair.name))
        WinComponents.setUser(app, "4242", repair.name, false)
        AutoComponents.queueInSession(app, game(null, Library.SOURCE_STEAM, 4242, library = "steam"))
        assertTrue(AutoComponents.Pending.ids(app, "4242").isEmpty())
    }

    @Test fun missingCatalogComponentCannotDropANewerPendingRepair() = withFakeWorker {
        val id = "vcredist2010_dll"
        AutoComponents.catalogOf = { _, _ -> catalog3 }
        session = true
        gameUp = true
        AutoComponents.queueRepair(app, id, "4242", revision = 1)
        AutoComponents.Pending.add(app, "other", listOf(id), mapOf(id to 2))
        gameUp = false
        AutoComponents.drain(app)
        assertEquals(listOf(id), AutoComponents.Pending.ids(app, "4242"))
        assertEquals(listOf(id), AutoComponents.Pending.ids(app, "other"))
        assertEquals(2, AutoComponents.Pending.revision(app, id))
    }

    @Test fun restoredLegacyPendingRepairUsesThePersistedRevision() = withFakeWorker {
        val id = "vcredist2010_dll"
        val repair = WinComponents.Component(id, "", "", "ready", emptyList(), emptyList(), revision = 1)
        AutoComponents.catalogOf = { _, _ -> catalog3 + repair }
        var attempts = 0
        AutoComponents.installer = { _, _, _, _ -> attempts++; null }
        val pendingFile = File(com.droiddeck.launcher.runtime.LinuxRuntime.rootDir(app), "root/.config/droiddeck/wincomponents-pending.json")
        pendingFile.parentFile?.mkdirs()
        pendingFile.writeText(JSONObject().put("games", JSONObject().put("4242", org.json.JSONArray(listOf(id)))).toString())
        session = true
        gameUp = true
        AutoComponents.queueInSession(app, game(null, Library.SOURCE_STEAM, 4242, library = "steam"))
        AutoComponents.Pending.add(app, "other", listOf(id), mapOf(id to 2))
        gameUp = false
        AutoComponents.drain(app)
        assertEquals("The component catalog is older than the requested revision", AutoComponents.repairFailures.value[id])
        assertEquals(0, attempts)
        assertEquals(2, AutoComponents.Pending.revision(app, id))
    }

    @Test fun catalogLoadFailureCannotDropANewerPendingRepair() = withFakeWorker {
        val id = "vcredist2010_dll"
        AutoComponents.catalogOf = { _, _ -> null }
        session = true
        gameUp = true
        AutoComponents.queueRepair(app, id, "4242", revision = 1)
        AutoComponents.Pending.add(app, "other", listOf(id), mapOf(id to 2))
        gameUp = false
        AutoComponents.drain(app)
        assertEquals("Could not load the component catalog", AutoComponents.repairFailures.value[id])
        assertEquals(listOf(id), AutoComponents.Pending.ids(app, "4242"))
        assertEquals(listOf(id), AutoComponents.Pending.ids(app, "other"))
        assertEquals(2, AutoComponents.Pending.revision(app, id))
    }

    @Test fun manualRepairsRecordTheirRevisionAndExposeFailuresForRetry() = withFakeWorker {
        val repair = WinComponents.Component("vcredist2010_dll", "", "", "ready", emptyList(), emptyList(), revision = 2)
        AutoComponents.catalogOf = { _, _ -> catalog3 + repair }
        var attempts = 0
        AutoComponents.installer = { _, c, _, _ ->
            attempts++
            if (attempts == 1) throw IllegalStateException("network unavailable") else { installedNow.add(c.name); null }
        }
        session = true
        gameUp = true
        AutoComponents.queueRepair(app, repair.name, "4242", repair.revision)
        val pending = File(com.droiddeck.launcher.runtime.LinuxRuntime.rootDir(app), "root/.config/droiddeck/wincomponents-pending.json")
        assertEquals(2, JSONObject(pending.readText()).getJSONObject("revisions").getInt(repair.name))
        gameUp = false
        AutoComponents.drain(app)
        assertEquals("network unavailable", AutoComponents.repairFailures.value[repair.name])
        assertEquals(1, attempts)
        assertFalse(JSONObject(pending.readText()).getJSONObject("games").has("4242"))
        session = false
        AutoComponents.queueRepair(app, repair.name, "4242", repair.revision)
        assertEquals(2, attempts)
        assertEquals(null, AutoComponents.repairFailures.value[repair.name])
        assertTrue(repair.name in installedNow)
        assertFalse(JSONObject(pending.readText()).getJSONObject("revisions").has(repair.name))
    }

    @Test fun anEarlierRepairCannotDropANewerGamesPendingRevision() = withFakeWorker {
        session = false
        gameUp = false
        val first = WinComponents.Component("vcredist2010_dll", "", "", "ready", emptyList(), emptyList(), revision = 2)
        val newer = WinComponents.Component("vcredist2010_dll", "", "", "ready", emptyList(), emptyList(), revision = 3)
        AutoComponents.catalogOf = { _, _ -> catalog3 + first }
        var attempts = 0
        AutoComponents.installer = { _, c, _, _ ->
            attempts++
            if (attempts == 1) {
                AutoComponents.catalogOf = { _, _ -> catalog3 + newer }
                session = true
                gameUp = true
                AutoComponents.queueRepair(app, c.name, "other", newer.revision)
            } else installedNow.add(c.name)
            null
        }
        AutoComponents.queueRepair(app, first.name, "first", first.revision)
        val pending = File(com.droiddeck.launcher.runtime.LinuxRuntime.rootDir(app), "root/.config/droiddeck/wincomponents-pending.json")
        assertEquals(3, JSONObject(pending.readText()).getJSONObject("revisions").getInt(first.name))
        assertEquals(listOf(first.name), AutoComponents.Pending.ids(app, "other"))
        gameUp = false
        session = false
        AutoComponents.drain(app)
        assertEquals(2, attempts)
        assertFalse(JSONObject(pending.readText()).getJSONObject("revisions").has(first.name))
    }

    @Test fun theQueueWaitsWhileASessionRunsAndResumesAfter() = withFakeWorker {
        val game = payback()
        session = true
        AutoComponents.queueGame(app, game, asked = true)
        assertTrue(downloaded.isEmpty())
        assertEquals(listOf("g:1262580"), AutoComponents.queued())
        session = false
        AutoComponents.drain(app)
        assertEquals(listOf("vcredist2013_dll", "vcredist2019_dll", "d3dx9"), downloaded)
        assertTrue(AutoComponents.queued().isEmpty())
    }

    @Test fun aJobNobodyAskedForWaitsOnAnUnfavourableDevice() = withFakeWorker {
        val game = payback()
        AutoComponents.unfavourable = { true }
        AutoComponents.queueGame(app, game, asked = false)
        assertTrue(downloaded.isEmpty())
        AutoComponents.queueGame(app, game, asked = true)
        assertEquals(3, downloaded.size)
    }

    @Test fun aGameAndAComponentAreQueuedOnceEach() = withFakeWorker {
        val first = payback()
        val other = game(first.gameFiles, Library.SOURCE_STEAM, 1262580, library = "steam", name = "Same app again")
        session = true
        AutoComponents.queueGame(app, first, asked = false)
        AutoComponents.queueGame(app, other, asked = false)
        assertEquals(listOf("g:1262580"), AutoComponents.queued())
        session = false
        AutoComponents.drain(app)
        assertEquals(downloaded.distinct(), downloaded)
    }

    @Test fun queuedPicsLookupsMergeAppIdsFromLaterSweeps() = withFakeWorker {
        val lookedUp = ArrayList<List<Int>>()
        SteamAppInfo.pics = { ids -> lookedUp.add(ids); ids.associateWith { null } }
        session = true
        val first = game(null, Library.SOURCE_STEAM, 810001, library = "steam")
        val second = game(null, Library.SOURCE_STEAM, 810002, library = "steam")

        AutoComponents.sweep(app, listOf(first))
        AutoComponents.sweep(app, listOf(second))
        session = false
        AutoComponents.drain(app)

        assertEquals(listOf(listOf(810001, 810002)), lookedUp)
    }

    @Test fun aDownloadWaitsForANetwork() = withFakeWorker {
        val game = payback()
        AutoComponents.online = { false }
        AutoComponents.queueGame(app, game, asked = true)
        assertTrue(downloaded.isEmpty())
        assertTrue(AutoComponents.queued().all { it.startsWith("c:") })
        AutoComponents.online = { true }
        AutoComponents.drain(app)
        assertEquals(3, downloaded.size)
    }


    @Test fun anOlderGogInstallGetsItsListFromTheStoreOnce() {
        val folder = tmp.newFolder("DOOM I Enhanced")
        StoreGameSidecar(Store.GOG, "2015545325", "DOOM", exe = "DOOM.exe", installVersion = "123").write(folder)
        var fetches = 0
        StoreListBackfill.fetcher = StoreListBackfill.Fetcher { _, sc -> fetches++; assertEquals("123", sc.installVersion); mapOf(WinCompSources.GOG_DEPENDENCIES to "MSVC2019_x64,DirectX") }
        AutoComponents.online = { true }
        try {
            assertTrue(StoreListBackfill.fill(app, folder))
            assertEquals("MSVC2019_x64,DirectX", StoreGameSidecar.read(folder)!!.extra[WinCompSources.GOG_DEPENDENCIES])
            assertFalse(StoreListBackfill.fill(app, folder))
            assertEquals(1, fetches)
            assertEquals(listOf("vcredist2019" to WinCompSources.Origin.GOG, "d3dx9" to WinCompSources.Origin.GOG), auto(WinCompSources.forGame(app, game(folder, "gog"))))
        } finally {
            StoreListBackfill.fetcher = StoreListBackfill.storeFetcher
            AutoComponents.online = { c -> AutoComponents.isOnline(c) }
        }
    }

    @Test fun anOlderEpicInstallGetsItsPrerequisite() {
        val folder = tmp.newFolder("DOOMBLADE")
        StoreGameSidecar(Store.EPIC, "abc", "DOOMBLADE", exe = "DOOMBLADE.exe", extra = mapOf("namespace" to "ns", "catalogItemId" to "cat")).write(folder)
        StoreListBackfill.fetcher = StoreListBackfill.Fetcher { _, _ ->
            mapOf(WinCompSources.EPIC_PREREQ_NAME to "UE4 Prerequisites (x64)", WinCompSources.EPIC_PREREQ_PATH to "Engine/Extras/Redist/en-us/UE4PrereqSetup_x64.exe")
        }
        AutoComponents.online = { true }
        try {
            assertTrue(StoreListBackfill.fill(app, folder))
            assertEquals("ns", StoreGameSidecar.read(folder)!!.extra["namespace"])
            assertEquals(listOf("vcredist2022" to WinCompSources.Origin.EPIC, "d3dx9" to WinCompSources.Origin.EPIC), auto(WinCompSources.forGame(app, game(folder, "epic"))))
        } finally {
            StoreListBackfill.fetcher = StoreListBackfill.storeFetcher
            AutoComponents.online = { c -> AutoComponents.isOnline(c) }
        }
    }

    @Test fun aFailedFetchWaitsAWeekAndOfflineIsNoTry() {
        val folder = tmp.newFolder("Metalstorm")
        StoreGameSidecar(Store.EPIC, "m", "Metalstorm", exe = "M.exe").write(folder)
        var fetches = 0
        StoreListBackfill.fetcher = StoreListBackfill.Fetcher { _, _ -> fetches++; null }
        try {
            AutoComponents.online = { false }
            assertFalse(StoreListBackfill.fill(app, folder))
            assertEquals(0, fetches)
            AutoComponents.online = { true }
            assertFalse(StoreListBackfill.fill(app, folder))
            assertFalse(StoreListBackfill.fill(app, folder))
            assertEquals(1, fetches)
            assertTrue(StoreListBackfill.needs(StoreGameSidecar.read(folder)!!))
        } finally {
            StoreListBackfill.fetcher = StoreListBackfill.storeFetcher
            AutoComponents.online = { c -> AutoComponents.isOnline(c) }
        }
    }


    @Test fun anAppTheClientLearnsLaterIsReadOnceItsCacheIsWritten() {
        val file = SteamAppInfo.appinfoFile(app)
        appinfo(file, 1)
        file.setLastModified(1_000_000_000_000L)
        assertEquals(null, SteamAppInfo.info(app, 1145360))
        assertEquals(null, SteamAppInfo.info(app, 1145360))
        appinfo(file, 1145360)
        file.setLastModified(1_000_000_100_000L)
        assertEquals(listOf("228986", "228990"), SteamAppInfo.info(app, 1145360)!!.sharedDepots)
    }

    @Test fun unitysManagedFolderIsNotADotNetRequirement() {
        val folder = tmp.newFolder("DOOMBLADE")
        File(folder, "DOOMBLADE_Data/Managed").mkdirs()
        File(folder, "DOOMBLADE_Data/Managed/com.rlabrecque.steamworks.net.dll").writeText("x")
        File(folder, "DOOMBLADE_Data/Managed/System.Net.Http.dll").writeText("x")
        assertTrue(DependencyDetector.detect(folder).isEmpty())
    }

    @Test fun aListReadWholeIsNotFetchedAgainButAnUnmarkedEmptyOneIs() {
        val read = tmp.newFolder("Read")
        StoreGameSidecar(Store.EPIC, "a", "A", exe = "A.exe", extra = mapOf(WinCompSources.EPIC_PREREQ_NAME to "", WinCompSources.EPIC_PREREQ_PATH to "", WinCompSources.LIST_READ to "1")).write(read)
        val older = tmp.newFolder("Older")
        StoreGameSidecar(Store.EPIC, "b", "B", exe = "B.exe", extra = mapOf(WinCompSources.EPIC_PREREQ_NAME to "", WinCompSources.EPIC_PREREQ_PATH to "")).write(older)
        assertFalse(StoreListBackfill.needs(StoreGameSidecar.read(read)!!))
        assertTrue(StoreListBackfill.needs(StoreGameSidecar.read(older)!!))
    }


    private fun manifest(dir: File, appId: Int, state: Int, time: Long, build: String? = null) =
        File(dir, "appmanifest_$appId.acf").apply {
            val buildLine = build?.let { "\t\"buildid\"\t\t\"$it\"\n" }.orEmpty()
            writeText("\"AppState\"\n{\n\t\"appid\"\t\t\"$appId\"\n\t\"name\"\t\t\"Audiosurf\"\n\t\"installdir\"\t\t\"Audiosurf\"\n\t\"StateFlags\"\t\t\"$state\"\n$buildLine}\n")
            setLastModified(time)
        }

    @Test fun aManifestTurningInstalledIsNoticedOnce() {
        val steamapps = tmp.newFolder("steamapps")
        manifest(steamapps, 12900, 1026, 1_000_000L)
        manifest(steamapps, 570, 4, 1_000_000L)
        val watch = SessionInstalls.Watch { listOf(steamapps) }
        assertTrue(watch.poll().installed.isEmpty())
        assertTrue(watch.poll().installed.isEmpty())
        manifest(steamapps, 12900, 4, 2_000_000L)
        manifest(steamapps, 440, 4, 2_000_000L)
        val done = watch.poll().installed
        assertEquals(setOf(12900, 440), done.map { it.appId }.toSet())
        assertEquals(File(steamapps, "common/Audiosurf"), SessionInstalls.gameOf(done.first { it.appId == 12900 }).gameFiles)
        assertTrue(watch.poll().installed.isEmpty())
    }

    @Test fun aNewBuildFinishedBetweenPollsIsAnUpdateAndARewriteIsNothing() {
        val steamapps = tmp.newFolder("steamapps")
        manifest(steamapps, 4427310, 4, 1_000_000L, build = "100")
        manifest(steamapps, 570, 4, 1_000_000L)
        val watch = SessionInstalls.Watch { listOf(steamapps) }
        watch.poll()
        manifest(steamapps, 4427310, 4, 2_000_000L, build = "100")
        manifest(steamapps, 570, 4, 2_000_000L)
        watch.poll().let { assertTrue(it.installed.isEmpty()); assertTrue(it.updated.isEmpty()) }
        manifest(steamapps, 4427310, 4, 3_000_000L, build = "200")
        manifest(steamapps, 570, 4, 3_000_000L, build = "7")
        watch.poll().let {
            assertTrue(it.installed.isEmpty())
            assertEquals(listOf(4427310), it.updated.map { m -> m.appId })
            assertEquals("200", it.updated.single().buildId)
        }
        manifest(steamapps, 4427310, 6, 4_000_000L, build = "300")
        watch.poll().let { assertTrue(it.installed.isEmpty()); assertTrue(it.updated.isEmpty()) }
        manifest(steamapps, 4427310, 4, 5_000_000L, build = "300")
        watch.poll().let { assertEquals(listOf(4427310), it.installed.map { m -> m.appId }); assertTrue(it.updated.isEmpty()) }
    }

    @Test fun aProtonFinishingInTheSessionIsToldApartFromAGame() {
        val steamapps = tmp.newFolder("steamapps")
        File(steamapps, "common/Proton Experimental (ARM64)/files/lib/wine").mkdirs()
        File(steamapps, "common/Proton Experimental (ARM64)/proton").writeText("#!/bin/sh\n")
        File(steamapps, "common/Audiosurf").mkdirs()
        val proton = SessionInstalls.Manifest(4427310, "Proton Experimental (ARM64)", "Proton Experimental (ARM64)", true, steamapps)
        assertTrue(SessionInstalls.isProton(proton))
        assertFalse(SessionInstalls.isProton(SessionInstalls.Manifest(12900, "Audiosurf", "Audiosurf", true, steamapps)))
        assertFalse(SessionInstalls.isProton(SessionInstalls.Manifest(1, "Gone", "Gone", true, steamapps)))
    }

    @Test fun anInSessionJobWaitsWhileAGameRunsThenReadiesItsComponents() = withFakeWorker {
        val installed = payback()
        session = true
        gameUp = true
        AutoComponents.queueInSession(app, installed)
        assertTrue(downloaded.isEmpty())
        val other = game(tmp.newFolder("Other"), Library.ADDED)
        AutoComponents.queueGame(app, other, asked = false)
        gameUp = false
        AutoComponents.drain(app)
        assertEquals(3, downloaded.size)
        assertEquals(setOf("d3dx9", "vcredist2013_dll", "vcredist2019_dll"), WinComponents.picks(app, "1262580").toSet())
        assertEquals(0, AutoComponents.Pending.read(app).length())
        assertEquals(listOf("g:${AutoComponents.appKey(other)}"), AutoComponents.queued())
        session = false
        AutoComponents.drain(app)
        assertTrue(AutoComponents.queued().isEmpty())
    }

    @Test fun aLostPartOfAnInstalledBundleIsReinstalledAndTheGameWaitsForIt() = withFakeWorker {
        val bundle = WinComponents.Component("directmusic", "", "", "ready", listOf("dmband"), emptyList())
        AutoComponents.catalogOf = { _, _ -> catalog3 + ready("dmband") + bundle }
        installedNow.addAll(listOf("directmusic", "d3dx9"))
        WinComponents.setUser(app, "4242", "directmusic", true)
        WinComponents.setUser(app, "4242", "d3dx9", true)
        session = true
        gameUp = true
        assertEquals(listOf("dmband"), AutoComponents.restoreMissing(app))
        assertTrue(downloaded.isEmpty())
        assertEquals("[\"dmband\"]", AutoComponents.Pending.read(app).optJSONArray("4242").toString())
        gameUp = false
        AutoComponents.drain(app)
        assertEquals(listOf("dmband"), downloaded)
        assertEquals(0, AutoComponents.Pending.read(app).length())
        assertTrue(AutoComponents.restoreMissing(app).isEmpty())
    }

    @Test fun aRestoreRunsADownloadQueuedBeforeTheSessionWithoutWaitingForItToEnd() = withFakeWorker {
        WinComponents.setUser(app, "4243", "vcredist2019_dll", true)
        session = true
        AutoComponents.queueGame(app, game(tmp.newFolder("Wait"), Library.ADDED), asked = true)
        AutoComponents.restoreMissing(app)
        AutoComponents.restoreMissing(app)
        assertEquals(listOf("vcredist2019_dll"), downloaded)
        session = false
        AutoComponents.drain(app)
    }

    @Test fun aGameJobThatRunsFirstKeepsARestoredComponentPending() = withFakeWorker {
        AutoComponents.catalogOf = { _, _ -> catalog3 + ready("dmband") }
        val seen = ArrayList<List<String>>()
        AutoComponents.installer = { _, c, _, _ ->
            if (c.name == "dmband") seen.add(AutoComponents.Pending.ids(app, "1262580"))
            downloaded.add(c.name); installedNow.add(c.name); null
        }
        val game = payback()
        WinComponents.setUser(app, "1262580", "dmband", true)
        session = true
        gameUp = true
        AutoComponents.queueInSession(app, game)
        AutoComponents.restoreMissing(app)
        gameUp = false
        AutoComponents.drain(app)
        assertEquals(1, seen.size)
        assertTrue("dmband" in seen.single())
        assertEquals(0, AutoComponents.Pending.read(app).length())
        session = false
        AutoComponents.drain(app)
    }
}
