package com.droiddeck.launcher.frontend

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
        assertEquals(listOf("dotnet40"), DependencyDetector.componentsFor("_CommonRedist/DotNet/dotNetFx40_Full_x86_x64.exe"))
        assertEquals(listOf("dotnetcoredesktop6"), DependencyDetector.componentsFor("_CommonRedist/DotNet/6.0/setup_dotnet.exe"))
        assertEquals(listOf("dotnet48"), DependencyDetector.componentsFor("_CommonRedist/DotNet/setup_dotnet.exe"))
    }

    @Test fun dotNetFramework3InstallerMapsToDotNet35() {
        assertEquals(listOf("dotnet35"), DependencyDetector.componentsFor("DotNetFX\\dotnetfx3_x64.exe"))
        assertEquals(listOf("dotnet35"), DependencyDetector.componentsFor("_CommonRedist/DotNet/3.0/dotnetfx30sp1setup.exe"))
        assertEquals(listOf("dotnet35"), DependencyDetector.componentsFor("_CommonRedist/DotNet/3.5/dotnetfx35setup.exe"))
        assertEquals(listOf("dotnet35"), DependencyDetector.componentsFor("%INSTALLDIR%\\redist\\netfx30.exe"))
        assertEquals(listOf("dotnet35"), DependencyDetector.componentsFor("%INSTALLDIR%\\redist\\4.0\\netfx30.exe"))
        assertEquals(listOf("dotnet35"), DependencyDetector.componentsFor("redist/4.0/dotnetfx3_x64.exe"))
        assertEquals(listOf("dotnet35"), DependencyDetector.componentsFor("redist/4.8/dotnetfx35setup.exe"))
        assertTrue(DependencyDetector.componentsFor("netfx30_mod.dll").isEmpty())
    }

    @Test fun aBundledDesktopRuntimeFolderIsNotTakenForTheFramework() {
        val folder = tmp.newFolder("Game")
        File(folder, "DotNetCore").mkdirs()
        File(folder, "DotNetCore/windowsdesktop-runtime-3.1.8-win-x64.exe").writeText("x")
        assertEquals(listOf("dotnetcoredesktop3"), DependencyDetector.detect(folder).map { it.componentName })
    }
}
