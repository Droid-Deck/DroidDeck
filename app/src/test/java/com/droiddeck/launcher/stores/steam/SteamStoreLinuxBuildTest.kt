package com.droiddeck.launcher.stores.steam

import com.droiddeck.launcher.runtime.LinuxRuntime
import com.droiddeck.launcher.session.ComponentsManager
import com.droiddeck.launcher.session.ProtonDefault
import com.droiddeck.launcher.stores.steam.SteamStore.LinuxBuildRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File

@RunWith(RobolectricTestRunner::class)
class SteamStoreLinuxBuildTest {
    private val context = RuntimeEnvironment.getApplication()
    private val root get() = LinuxRuntime.rootDir(context)
    private val config get() = File(root, "root/.local/share/Steam/config/config.vdf")
    private val games get() = File(root, "root/.local/share/droiddeck-compat/games.json")
    private val library get() = File(root, "root/.local/share/Steam")
    private val linuxBuild = SteamStore.Plan("Blasphemous", 1L, 1L, "1", linuxBuild = true)

    @Before
    fun clean() {
        File(root, "root/.local/share").deleteRecursively()
    }

    private fun mapped(vararg entries: Pair<String, String>) {
        config.parentFile?.mkdirs()
        config.writeText(
            "\"InstallConfigStore\"\n{\n\t\"Software\" { \"Valve\" { \"Steam\" {\n\t\"CompatToolMapping\"\n\t{\n" +
                entries.joinToString("") { (app, tool) -> "\t\t\"$app\"\n\t\t{\n\t\t\t\"name\"\t\t\"$tool\"\n\t\t\t\"priority\"\t\t\"250\"\n\t\t}\n" } +
                "\t}\n\t} } }\n}\n",
        )
    }

    @Test
    fun anUnmappedGameOnTheArm64ClientGoesOnTheDefaultProton() {
        assertEquals(LinuxBuildRoute.DEFAULT_PROTON, SteamStore.linuxBuildRoute(null, requested = false, arm64 = true))
        assertEquals(LinuxBuildRoute.DEFAULT_PROTON, SteamStore.linuxBuildRoute("", requested = false, arm64 = true))
    }

    @Test
    fun anyProtonMappingOrRequestKeepsTheWindowsBuild() {
        assertEquals(LinuxBuildRoute.PROTON, SteamStore.linuxBuildRoute("DroidDeck-Proton-11-14.5", requested = false, arm64 = true))
        assertEquals(LinuxBuildRoute.PROTON, SteamStore.linuxBuildRoute("DroidDeck-Bionic-14.1-r223-Proton", requested = false, arm64 = true))
        assertEquals(LinuxBuildRoute.PROTON, SteamStore.linuxBuildRoute("proton_experimental", requested = false, arm64 = false))
        assertEquals(LinuxBuildRoute.PROTON, SteamStore.linuxBuildRoute("droiddeck-fex", requested = true, arm64 = true))
    }

    @Test
    fun aLinuxToolOrTheX8664ClientStillRefuses() {
        assertEquals(LinuxBuildRoute.REFUSE, SteamStore.linuxBuildRoute("droiddeck-fex", requested = false, arm64 = true))
        assertEquals(LinuxBuildRoute.REFUSE, SteamStore.linuxBuildRoute(null, requested = false, arm64 = false))
        assertEquals(LinuxBuildRoute.REFUSE, SteamStore.linuxBuildRoute(null, requested = true, arm64 = false))
    }

    @Test
    fun installingAnUnmappedGameRequestsTheDefaultProtonOnce() {
        mapped("0" to "DroidDeck-Proton-11-14.5")

        SteamStore.keepWindowsBuild(context, 774361, linuxBuild, library)

        assertTrue(ProtonDefault.hasGameRequest(context, "774361"))
        assertNull(ProtonDefault.gameChoice(context, "774361"))
        val written = games.readText()
        SteamStore.keepWindowsBuild(context, 774361, linuxBuild, library)
        assertEquals(written, games.readText())
    }

    @Test
    fun aChosenProtonIsKeptAndNotReplacedByTheDefault() {
        mapped("0" to "DroidDeck-Proton-11-14.5")
        ProtonDefault.requestGame(context, "774361", ComponentsManager.Proton(
            "GE-Proton11-7", "GE-Proton11-7", File("/x/GE-Proton11-7"), "/x/GE-Proton11-7", "1", false,
        ))

        SteamStore.keepWindowsBuild(context, 774361, linuxBuild, library)

        assertEquals(ProtonDefault.GameChoice(false, "GE-Proton11-7"), ProtonDefault.gameChoice(context, "774361"))
    }

    @Test
    fun aMappedOrWindowsOnlyGameWritesNoRequest() {
        mapped("0" to "DroidDeck-Proton-11-14.5", "774361" to "DroidDeck-Bionic-14.1-r223-Proton", "606150" to "droiddeck-fex")

        SteamStore.keepWindowsBuild(context, 774361, linuxBuild, library)
        SteamStore.keepWindowsBuild(context, 606150, linuxBuild, library)
        SteamStore.keepWindowsBuild(context, 1790600, SteamStore.Plan("SparkingZERO", 1L, 1L, "1", linuxBuild = false), library)

        assertFalse(games.exists())
    }

    @Test
    fun anInstalledBuildGetsNoRequestButAStartedDownloadDoes() {
        mapped("0" to "DroidDeck-Proton-11-14.5")
        val apps = File(library, "steamapps").apply { mkdirs() }
        File(apps, "appmanifest_774361.acf").writeText("\"AppState\"\n{\n\t\"appid\"\t\t\"774361\"\n\t\"StateFlags\"\t\t\"6\"\n}\n")
        File(apps, "appmanifest_1280930.acf").writeText("\"AppState\"\n{\n\t\"appid\"\t\t\"1280930\"\n\t\"StateFlags\"\t\t\"1026\"\n}\n")

        SteamStore.keepWindowsBuild(context, 774361, linuxBuild, library)
        SteamStore.keepWindowsBuild(context, 1280930, linuxBuild, library)

        assertFalse(ProtonDefault.hasGameRequest(context, "774361"))
        assertTrue(ProtonDefault.hasGameRequest(context, "1280930"))
    }
}
