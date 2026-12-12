package com.droiddeck.launcher.session

import android.content.Context
import android.content.SharedPreferences
import com.droiddeck.launcher.runtime.LinuxRuntime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class XboxBackCompatProtonTest {
    private lateinit var context: Context
    private lateinit var marks: SharedPreferences
    private lateinit var tools: File

    @Before fun setUp() {
        context = RuntimeEnvironment.getApplication()
        marks = context.getSharedPreferences("xbox-backcompat-proton-test", Context.MODE_PRIVATE)
        marks.edit().clear().commit()
        File(LinuxRuntime.rootDir(context), "root/.local/share/droiddeck-compat").deleteRecursively()
        tools = File(context.cacheDir, "compatibilitytools.d").apply { deleteRecursively(); mkdirs() }
    }

    @Test fun theNewestBionicBuildThatPassesTheEmulatorSwitchesIsChosen() {
        val older = bionic("DroidDeck-Bionic-14.1-r89", switches = false)
        val fixed = bionic("DroidDeck-Bionic-14.1-r104", switches = true)
        val newer = bionic("DroidDeck-Bionic-14.1-r110", switches = true)
        val glibc = proton("DroidDeck-Proton-11-14.5", launch = "WINE_SPECIAL_APC_INTERRUPT")
        assertEquals(newer, XboxBackCompatComponents.emulatorProton(listOf(older, newer, fixed, glibc)))
        assertEquals(fixed, XboxBackCompatComponents.emulatorProton(listOf(older, fixed, glibc)))
    }

    @Test fun noBionicBuildWithoutTheSwitchesOrOtherProtonsIsChosen() {
        val older = bionic("DroidDeck-Bionic-14.1-r89", switches = false)
        val glibc = proton("DroidDeck-Proton-11-14.5", launch = "WINE_SPECIAL_APC_INTERRUPT")
        val valve = proton("DroidDeck-Bionic-valve", launch = "WINE_SPECIAL_APC_INTERRUPT", valve = true)
        assertNull(XboxBackCompatComponents.emulatorProton(listOf(older, glibc, valve)))
        assertNull(XboxBackCompatComponents.emulatorProton(emptyList()))
    }

    @Test fun aGameWithoutAPickGetsTheBionicBuildOnce() {
        val fixed = bionic("DroidDeck-Bionic-14.1-r104", switches = true)
        assertTrue(XboxBackCompatComponents.pickProton(context, "10", fixed, marks))
        assertEquals(ProtonDefault.GameChoice(false, "DroidDeck-Bionic-14.1-r104"), ProtonDefault.gameChoice(context, "10"))
        assertFalse(XboxBackCompatComponents.pickProton(context, "10", fixed, marks))
    }

    @Test fun aPlayersPickAndOtherGamesAreLeftAlone() {
        val fixed = bionic("DroidDeck-Bionic-14.1-r104", switches = true)
        val chosen = proton("DroidDeck-Proton-11-14.5")
        ProtonDefault.requestGame(context, "10", chosen)
        ProtonDefault.requestGame(context, "11", chosen)
        assertFalse(XboxBackCompatComponents.pickProton(context, "10", fixed, marks))
        assertEquals(ProtonDefault.GameChoice(false, "DroidDeck-Proton-11-14.5"), ProtonDefault.gameChoice(context, "10"))
        assertTrue(XboxBackCompatComponents.pickProton(context, "12", fixed, marks))
        assertEquals(ProtonDefault.GameChoice(false, "DroidDeck-Proton-11-14.5"), ProtonDefault.gameChoice(context, "11"))
    }

    @Test fun aPickThePlayerClearedStaysCleared() {
        val fixed = bionic("DroidDeck-Bionic-14.1-r104", switches = true)
        assertTrue(XboxBackCompatComponents.pickProton(context, "10", fixed, marks))
        ProtonDefault.requestGame(context, "10", null)
        assertFalse(XboxBackCompatComponents.pickProton(context, "10", fixed, marks))
        assertNull(ProtonDefault.gameChoice(context, "10"))
    }

    @Test fun aClearBeforeTheFirstPickStaysCleared() {
        val fixed = bionic("DroidDeck-Bionic-14.1-r104", switches = true)
        ProtonDefault.requestGame(context, "10", proton("DroidDeck-Proton-11-14.5"))
        assertFalse(XboxBackCompatComponents.pickProton(context, "10", fixed, marks))
        ProtonDefault.requestGame(context, "10", null)
        assertFalse(XboxBackCompatComponents.pickProton(context, "10", fixed, marks))
        assertNull(ProtonDefault.gameChoice(context, "10"))
        assertTrue(XboxBackCompatComponents.pickProton(context, "11", fixed, marks))
        assertEquals(ProtonDefault.GameChoice(false, "DroidDeck-Bionic-14.1-r104"), ProtonDefault.gameChoice(context, "11"))
    }

    @Test fun aClearTheGuestSettledBeforeTheFirstPickStaysCleared() {
        val fixed = bionic("DroidDeck-Bionic-14.1-r104", switches = true)
        ProtonDefault.requestGame(context, "10", null)
        guestRequests("{}")
        assertFalse(ProtonDefault.hasGameRequest(context, "10"))
        assertFalse(XboxBackCompatComponents.pickProton(context, "10", fixed, marks))
        assertNull(ProtonDefault.gameChoice(context, "10"))
        assertTrue(XboxBackCompatComponents.pickProton(context, "11", fixed, marks))
    }

    @Test fun aRequestFoundBeforeTheFirstPickStaysAfterTheGuestSettlesIt() {
        val fixed = bionic("DroidDeck-Bionic-14.1-r104", switches = true)
        guestRequests("""{"10": null, "11": {"valve": false, "dir": "DroidDeck-Proton-11-14.5"}}""")
        assertFalse(XboxBackCompatComponents.pickProton(context, "10", fixed, marks))
        assertFalse(XboxBackCompatComponents.pickProton(context, "11", fixed, marks))
        assertEquals(ProtonDefault.GameChoice(false, "DroidDeck-Proton-11-14.5"), ProtonDefault.gameChoice(context, "11"))
        guestRequests("{}")
        assertFalse(XboxBackCompatComponents.pickProton(context, "10", fixed, marks))
        assertFalse(XboxBackCompatComponents.pickProton(context, "11", fixed, marks))
        assertFalse(ProtonDefault.hasGameRequest(context, "10"))
        assertFalse(ProtonDefault.hasGameRequest(context, "11"))
        assertTrue(XboxBackCompatComponents.pickProton(context, "12", fixed, marks))
    }

    private fun guestRequests(games: String) {
        File(LinuxRuntime.rootDir(context), "root/.local/share/droiddeck-compat/games.json")
            .apply { parentFile?.mkdirs() }.writeText("""{"version": 1, "games": $games}""")
    }

    private fun bionic(name: String, switches: Boolean) =
        proton(name, launch = if (switches) "WINE_SPECIAL_APC_INTERRUPT|WINE_MF_DISPLAY_APERTURE|WINE_PRECISE_SLEEP) ;;" else "VKD3D_FEATURE_LEVEL) ;;")

    private fun proton(name: String, launch: String? = null, valve: Boolean = false): ComponentsManager.Proton {
        val dir = File(tools, name).apply { mkdirs() }
        if (launch != null) File(dir, "bionic").apply { mkdirs() }.resolve("launch.sh").writeText(launch)
        return ComponentsManager.Proton(id = name, name = name, dir = dir, guestPath = "/$name", version = "1", valve = valve)
    }
}
