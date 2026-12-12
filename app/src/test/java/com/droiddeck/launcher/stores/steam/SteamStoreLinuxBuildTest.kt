package com.droiddeck.launcher.stores.steam

import com.droiddeck.launcher.runtime.LinuxRuntime
import com.droiddeck.launcher.session.ComponentsManager
import com.droiddeck.launcher.session.ProtonDefault
import com.droiddeck.launcher.stores.steam.SteamStore.LinuxBuildRoute
import com.droiddeck.launcher.stores.steam.SteamStore.PendingPick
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

    private fun route(mapping: String?, pick: PendingPick = PendingPick.NONE, arm64Client: Boolean = true, arm64Build: Boolean = false) =
        SteamStore.linuxBuildRoute(mapping, pick, arm64Client, arm64Build)

    @Test
    fun anUnmappedGameOnTheArm64ClientGoesOnTheDefaultProton() {
        assertEquals(LinuxBuildRoute.DEFAULT_PROTON, route(null))
        assertEquals(LinuxBuildRoute.DEFAULT_PROTON, route(""))
    }

    @Test
    fun anyProtonMappingOrRequestKeepsTheWindowsBuild() {
        assertEquals(LinuxBuildRoute.PROTON, route("DroidDeck-Proton-11-14.5"))
        assertEquals(LinuxBuildRoute.PROTON, route("DroidDeck-Bionic-14.1-r223-Proton"))
        assertEquals(LinuxBuildRoute.PROTON, route("proton_experimental", arm64Client = false))
        assertEquals(LinuxBuildRoute.PROTON, route("droiddeck-fex", PendingPick.LISTED))
        assertEquals(LinuxBuildRoute.PROTON, route(null, PendingPick.DEFAULT))
        assertEquals(LinuxBuildRoute.PROTON, route("GE-Proton11-7", PendingPick.UNLISTED))
        assertEquals(LinuxBuildRoute.PROTON, route("proton_experimental", arm64Build = true))
    }

    @Test
    fun aLinuxToolOrTheX8664ClientStillRefuses() {
        assertEquals(LinuxBuildRoute.REFUSE, route("droiddeck-fex"))
        assertEquals(LinuxBuildRoute.REFUSE, route(null, arm64Client = false))
        assertEquals(LinuxBuildRoute.REFUSE, route(null, PendingPick.DEFAULT, arm64Client = false))
    }

    @Test
    fun anUnlistedPickOrANativeArm64LinuxBuildIsRefused() {
        assertEquals(LinuxBuildRoute.REFUSE, route(null, PendingPick.UNLISTED))
        assertEquals(LinuxBuildRoute.REFUSE, route(null, arm64Build = true))
        assertEquals(LinuxBuildRoute.REFUSE, route(null, PendingPick.DEFAULT, arm64Build = true))
        assertEquals(LinuxBuildRoute.PROTON, route(null, PendingPick.LISTED, arm64Build = true))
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
        SteamStore.keepWindowsBuild(context, 1280930, SteamStore.Plan("Native", 1L, 1L, "1", linuxBuild = true, linuxArm64 = true), library)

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
