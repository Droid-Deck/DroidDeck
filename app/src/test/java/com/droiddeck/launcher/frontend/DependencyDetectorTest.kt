package com.droiddeck.launcher.frontend

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DependencyDetectorTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun foldersAboveTheGameDoNotChangeWhatIsFound() {
        val folder = File(tmp.newFolder("Games 2005", "agility"), "Game")
        File(folder, "_CommonRedist/vcredist/2013").mkdirs()
        File(folder, "_CommonRedist/vcredist/2013/vcredist_x64.exe").writeText("x")
        assertEquals(listOf("vcredist2013"), DependencyDetector.detect(folder).map { it.componentName })
    }

    @Test fun dotNetRuntimeInstallersMapToTheirOwnRuntime() {
        assertEquals(listOf("dotnetcoredesktop3"), DependencyDetector.componentsFor("%INSTALLDIR%\\DotNetCore\\windowsdesktop-runtime-3.1.8-win-x64.exe"))
        assertEquals(listOf("dotnetcoredesktop3"), DependencyDetector.componentsFor("_CommonRedist/DotNet/dotnet-runtime-3.1.32-win-x64.exe"))
        assertEquals(listOf("dotnet50"), DependencyDetector.componentsFor("_CommonRedist/windowsdesktop-runtime-5.0.17-win-x64.exe"))
        assertEquals(listOf("dotnetcoredesktop6"), DependencyDetector.componentsFor("_CommonRedist/windowsdesktop-runtime-6.0.16-win-x64.exe"))
        assertEquals(listOf("dotnetcoredesktop8"), DependencyDetector.componentsFor("_CommonRedist/windowsdesktop-runtime-8.0.4-win-x64.exe"))
        assertEquals(emptyList<String>(), DependencyDetector.componentsFor("_CommonRedist/windowsdesktop-runtime-9.0.0-win-x64.exe"))
    }

    @Test fun dotNetFrameworkInstallersKeepTheirMapping() {
        assertEquals(listOf("dotnet48"), DependencyDetector.componentsFor("_CommonRedist/DotNet/4.8/ndp48-x86-x64-allos-enu.exe"))
        assertEquals(listOf("dotnet472"), DependencyDetector.componentsFor("_CommonRedist/DotNet/4.7.2/NDP472-KB4054530-x86-x64-AllOS-ENU.exe"))
        assertEquals(listOf("dotnet46"), DependencyDetector.componentsFor("_CommonRedist/DotNet/4.6.2/NDP462-KB3151800-x86-x64-AllOS-ENU.exe"))
        assertEquals(listOf("dotnet452"), DependencyDetector.componentsFor("_CommonRedist/DotNet/4.5.2/NDP452-KB2901907-x86-x64-AllOS-ENU.exe"))
        assertEquals(listOf("dotnet452"), DependencyDetector.componentsFor("_CommonRedist/DotNet/4.5.1/NDP451-KB2858728-x86-x64-AllOS-ENU.exe"))
        assertEquals(listOf("dotnet452"), DependencyDetector.componentsFor("_CommonRedist/DotNet/4.8/NDP451-x86-x64.exe"))
        assertEquals(listOf("dotnet452"), DependencyDetector.componentsFor("_CommonRedist/DotNet/4.5.2/dotnetfx452_full_x86_x64.exe"))
        assertEquals(listOf("dotnet452"), DependencyDetector.componentsFor("_CommonRedist/DotNet/dotnetfx451_full_x86_x64.exe"))
        assertEquals(listOf("dotnet45"), DependencyDetector.componentsFor("_CommonRedist/DotNet/4.5/dotnetfx45_full_x86_x64.exe"))
        assertEquals(listOf("dotnet40"), DependencyDetector.componentsFor("_CommonRedist/DotNet/dotNetFx40_Full_x86_x64.exe"))
        assertEquals(listOf("dotnetcoredesktop6"), DependencyDetector.componentsFor("_CommonRedist/DotNet/6.0/setup_dotnet.exe"))
        assertEquals(listOf("dotnet48"), DependencyDetector.componentsFor("_CommonRedist/DotNet/setup_dotnet.exe"))
    }

    @Test fun otherFilesFollowTheVersionInTheirFolder() {
        assertEquals(listOf("dotnet48"), DependencyDetector.componentsFor("_CommonRedist/DotNet/4.8/readme-4.0.txt"))
        assertEquals(listOf("dotnet45"), DependencyDetector.componentsFor("_CommonRedist/DotNet/4.5/readme-4.5.1.txt"))
        assertEquals(listOf("dotnet45"), DependencyDetector.componentsFor("_CommonRedist/DotNet/4.5/readme-4.8.txt"))
        assertEquals(listOf("dotnet40"), DependencyDetector.componentsFor("_CommonRedist/DotNet/readme-4.0.txt"))
        assertEquals(listOf("dotnet40"), DependencyDetector.componentsFor("_CommonRedist/DotNet/4.8/readme-4.0.msi"))
    }

    @Test fun anInstallerNameBeatsTheVersionInItsFolder() {
        assertEquals(listOf("dotnet48"), DependencyDetector.componentsFor("_CommonRedist/DotNet/6.0/ndp48-x86-x64-allos-enu.exe"))
        assertEquals(listOf("dotnetcoredesktop6"), DependencyDetector.componentsFor("redist/dotnet/4.8/windowsdesktop-runtime-6.0.36-win-x64.exe"))
        assertEquals(listOf("dotnet40"), DependencyDetector.componentsFor("_CommonRedist/DotNet/4.0/install.exe"))
        assertEquals(listOf("dotnet48"), DependencyDetector.componentsFor("DotNetFX/dotnetfx3_x64.exe"))
    }

    @Test fun aFolderVersionIsNotSuggestedNextToAnInstallerForAnotherVersion() {
        val versions = tmp.newFolder("Game", "_CommonRedist", "DotNet", "4.0")
        File(versions, "dotnetfx35setup.exe").writeText("x")
        val game = File(tmp.root, "Game")
        assertEquals(listOf("dotnet35"), DependencyDetector.detect(game).map { it.componentName })
        File(versions, "dotnetfx35setup.exe").renameTo(File(versions, "install.exe"))
        assertEquals(listOf("dotnet40"), DependencyDetector.detect(game).map { it.componentName })
    }

    @Test fun aFolderVersionStaysWithoutAnotherDotNetInstallerInReach() {
        fun found(folder: String, file: String): Set<String> {
            val game = tmp.newFolder()
            File(game, folder).apply { mkdirs() }.resolve(file).writeText("x")
            return DependencyDetector.detect(game).map { it.componentName }.toSet()
        }
        assertEquals(setOf("dotnet40", "d3dx9"), found("DotNet/4.0", "dxsetup-4.8.exe"))
        assertEquals(setOf("dotnet40"), found("Engine/Extras/Redist/en-us/DotNet/4.0", "dotnetfx35setup.exe"))
    }

    private fun frameworksIn(vararg files: String): Set<String> {
        val game = tmp.newFolder()
        for (file in files) File(game, file).apply { parentFile!!.mkdirs() }.writeText("x")
        return DependencyDetector.detect(game).map { it.componentName }.toSet()
    }

    @Test fun aFileThatOnlyRepeatsItsFolderDoesNotKeepTheFolderVersion() {
        assertEquals(setOf("dotnet35"), frameworksIn("DotNet/4.0/dotnetfx35setup.exe", "DotNet/4.0/readme.txt"))
        assertEquals(setOf("dotnet35"), frameworksIn("DotNet/4.0/dotnetfx35setup.exe", "DotNet/4.0/x86/netfx.cab"))
        assertEquals(setOf("dotnet35"), frameworksIn("Extras.net/4.0/dotnetfx35setup.exe", "Extras.net/4.0/netfx.dll"))
    }

    @Test fun anInstallerBelowAVersionFolderAlsoReplacesItsVersion() {
        assertEquals(setOf("dotnet35"), frameworksIn("DotNet/4.0/x86/dotnetfx35setup.exe"))
        assertEquals(setOf("dotnet35"), frameworksIn("DotNet/4.0/x86/dotnetfx35setup.exe", "DotNet/4.0/readme.txt"))
        assertEquals(setOf("dotnet35"), frameworksIn("DotNet/4.0/x86/dotnetfx35setup.exe", "DotNet/4.0/docs/readme.txt"))
    }

    @Test fun aVersionNamedByItsOwnFileOrAnotherFolderStays() {
        val both = setOf("dotnet35", "dotnet40")
        assertEquals(both, frameworksIn("DotNet/4.0/x86/dotnetfx35setup.exe", "DotNet/4.0/x64/install.exe"))
        assertEquals(both, frameworksIn("DotNet/4.0/dotnetfx35setup.exe", "DotNet/4.0/dotNetFx40_Full_x86_x64.exe"))
        assertEquals(both, frameworksIn("DotNet/4.0/dotnetfx35setup.exe", "Redist/DotNet/4.0/readme.txt"))
        assertEquals(both, frameworksIn("DotNet/4.0/dotnetfx35setup.exe", "DotNet/readme-4.0.txt"))
        assertEquals(both, frameworksIn("DotNet/4.0/dotnetfx35setup.exe", "DotNet/4.0/dotnetfx40.cab"))
        assertEquals(both, frameworksIn("DotNet/4.0/dotnetfx35setup.exe", "DotNet/4.0/x86/ndp40-kb.cab"))
    }

    @Test fun aBundledDesktopRuntimeFolderIsNotTakenForTheFramework() {
        val folder = tmp.newFolder("Game")
        File(folder, "DotNetCore").mkdirs()
        File(folder, "DotNetCore/windowsdesktop-runtime-3.1.8-win-x64.exe").writeText("x")
        assertEquals(listOf("dotnetcoredesktop3"), DependencyDetector.detect(folder).map { it.componentName })
    }

    @Test fun directXFileNamesWinOverTheFolderTheyShipIn() {
        assertEquals(listOf("d3dx9"), DependencyDetector.componentsFor("vcredist/DXSETUP.exe"))
        assertEquals(listOf("d3dx9"), DependencyDetector.componentsFor("_CommonRedist/DotNet/d3dx9_43.dll"))
        assertEquals(listOf("d3dx11"), DependencyDetector.componentsFor("_CommonRedist/vcredist/d3dx11_43.dll"))
        assertEquals(listOf("vcredist2010"), DependencyDetector.componentsFor("vcredist/2010/vcredist_x86.exe"))
        assertEquals(listOf("vcredist2022"), DependencyDetector.componentsFor("vcredist/setup_vc.exe"))
        assertEquals(listOf("d3dx9"), DependencyDetector.componentsFor("_CommonRedist/DirectX/Jun2010/install.exe"))
        assertEquals(emptyList<String>(), DependencyDetector.componentsFor("Agility/DXSETUP.exe"))
    }

    @Test fun aDirectXFolderInsideAVcredistFolderWins() {
        assertEquals(listOf("d3dx9"), DependencyDetector.componentsFor("vcredist/DirectX/install.exe"))
        assertEquals(listOf("d3dx9"), DependencyDetector.componentsFor("_CommonRedist/vcredist/2010/DirectX/install.exe"))
        assertEquals(listOf("vcredist2010"), DependencyDetector.componentsFor("vcredist/DirectX/vcredist_2010_x86.exe"))
        assertEquals(listOf("vcredist2022"), DependencyDetector.componentsFor("DirectX/vcredist/install.exe"))
        assertEquals(listOf("vcredist2022"), DependencyDetector.componentsFor("vcredist/DirectX/msvcp140.dll"))
    }

    @Test fun vcInstallerNamesInsideADirectXFolderKeepTheirVcYear() {
        assertEquals(listOf("vcredist2010"), DependencyDetector.componentsFor("vcredist/2010/DirectX/vc2010.exe"))
        assertEquals(listOf("vcredist2013"), DependencyDetector.componentsFor("vcredist/DirectX/msvc2013_x64.exe"))
        assertEquals(listOf("d3dx9"), DependencyDetector.componentsFor("vcredist/2010/DirectX/install.exe"))
    }

    @Test fun vcInstallerNamesWithAYearOutsideAVcredistFolderKeepTheirVcYear() {
        assertEquals(listOf("vcredist2010"), DependencyDetector.componentsFor("DirectX/vc2010.exe"))
        assertEquals(listOf("vcredist2013"), DependencyDetector.componentsFor("DirectX/msvc2013_x64.exe"))
        assertEquals(listOf("vcredist2013"), DependencyDetector.componentsFor("Redist/setup_vc2013.exe"))
        assertEquals(listOf("d3dx9"), DependencyDetector.componentsFor("DirectX/vc_x64.exe"))
        assertEquals(emptyList<String>(), DependencyDetector.componentsFor("Redist/vc2010_config.ini"))
    }

    @Test fun vcInstallerNamesNotStartingWithVcInsideADirectXFolderKeepTheirVcYear() {
        assertEquals(listOf("vcredist2010"), DependencyDetector.componentsFor("vcredist/2010/DirectX/setup_vc.exe"))
        assertEquals(listOf("vcredist2022"), DependencyDetector.componentsFor("vcredist/DirectX/setup_vc.exe"))
        assertEquals(listOf("d3dx9"), DependencyDetector.componentsFor("vcredist/2010/DirectX/setup.dx.exe"))
    }

    @Test fun onlyVcTokensMarkAVcInstallerName() {
        assertEquals(listOf("d3dx9"), DependencyDetector.componentsFor("vcredist/2010/DirectX/DX9Install_svc.exe"))
        assertEquals(listOf("vcredist2010"), DependencyDetector.componentsFor("vcredist/2010/DirectX/vcrun2010.exe"))
        assertEquals(listOf("vcredist2013"), DependencyDetector.componentsFor("vcredist/DirectX/setup_vc2013.exe"))
    }

    @Test fun theInstallerNamesYearWinsOverItsFolders() {
        assertEquals(listOf("vcredist2013"), DependencyDetector.componentsFor("vcredist/DirectX/Jun2010/setup_vc2013.exe"))
        assertEquals(listOf("vcredist2013"), DependencyDetector.componentsFor("vcredist/2010/vcredist_2013_x64.exe"))
        assertEquals(listOf("vcredist2010"), DependencyDetector.componentsFor("_CommonRedist/vcredist/2010/vcredist_x86.exe"))
    }
}
