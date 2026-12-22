package com.droiddeck.launcher.session

import com.droiddeck.launcher.runtime.LinuxRuntime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File

@RunWith(RobolectricTestRunner::class)
class ProtonDefaultTest {
    private val state = """
        {"default": "droiddeck-proton-11-arm64", "applied": 5, "live": true,
         "tools": [{"name": "droiddeck-proton-arm64", "display": "Proton Experimental ARM64", "dir": "Proton Experimental (ARM64)", "valve": true},
                   {"name": "droiddeck-proton-11-arm64", "display": "Proton 11.0 ARM64", "dir": "Proton 11.0 (ARM64)", "valve": true},
                   {"name": "GE-Proton11-7", "display": "GE-Proton11-7", "dir": "GE-Proton11-7", "valve": false}]}
    """.trimIndent()

    private fun proton(dir: String, valve: Boolean) =
        ComponentsManager.Proton(dir, dir, File("/x/$dir"), "/x/$dir", "1", valve)

    @Test
    fun defaultPickerOmitsPendingPlacementsEvenBeforeGuestCatalogExists() {
        val context = RuntimeEnvironment.getApplication()
        val root = LinuxRuntime.rootDir(context)
        val directory = File(root, "root/.local/share/Steam/compatibilitytools.d/Test-Proton")
        File(directory, "files/lib/wine").mkdirs()
        File(directory, "proton").writeText("#!/bin/sh\n")
        val proton = ComponentsManager.protons(context).single { it.dir == directory }
        val marker = File(directory, ".droiddeck-registration-pending").apply { createNewFile() }
        val request = File(root, "root/.local/share/droiddeck-compat/request.json")
        request.parentFile?.deleteRecursively()

        assertFalse(ComponentsManager.protons(context).contains(proton))
        assertEquals(ProtonDefault.Outcome.NOT_RUNNABLE, ProtonDefault.request(context, proton))
        assertFalse(request.exists())
        assertTrue(marker.delete())
        assertTrue(ComponentsManager.protons(context).contains(proton))
        assertEquals(ProtonDefault.Outcome.NEXT_START, ProtonDefault.request(context, proton))
        assertTrue(request.exists())
    }

    @Test
    fun theGuestAnswerNamesTheProtonGamesUse() {
        val parsed = ProtonDefault.parseState(state)
        assertEquals(true to "Proton 11.0 (ARM64)", ProtonDefault.chosen(parsed, null))
        assertTrue(parsed.live)
        assertEquals(3, parsed.tools.size)
    }

    @Test
    fun aRequestNotYetTakenWinsAndATakenOneDoesNot() {
        val parsed = ProtonDefault.parseState(state)
        val newer = ProtonDefault.parseRequest("""{"seq": 6, "valve": false, "dir": "GE-Proton11-7"}""")
        assertEquals(false to "GE-Proton11-7", ProtonDefault.chosen(parsed, newer))
        val taken = ProtonDefault.parseRequest("""{"seq": 5, "valve": false, "dir": "GE-Proton11-7"}""")
        assertEquals(true to "Proton 11.0 (ARM64)", ProtonDefault.chosen(parsed, taken))
    }

    @Test
    fun onlyToolsTheGuestCanStartAreOffered() {
        val parsed = ProtonDefault.parseState(state)
        assertTrue(ProtonDefault.runnable(parsed, proton("GE-Proton11-7", false)))
        assertFalse(ProtonDefault.runnable(parsed, proton("Proton Experimental", true)))
        assertTrue(ProtonDefault.runnable(ProtonDefault.parseState(null), proton("Proton Experimental", true)))
        assertTrue(ProtonDefault.listed(parsed, ProtonDefault.GameChoice(true, "Proton 11.0 (ARM64)")))
        assertFalse(ProtonDefault.listed(parsed, ProtonDefault.GameChoice(false, "Proton 11.0 (ARM64)")))
        assertFalse(ProtonDefault.listed(parsed, ProtonDefault.GameChoice(false, "GE-Proton10-1")))
    }

    @Test
    fun aNewRequestAlwaysOrdersAfterTheOldOnes() {
        val parsed = ProtonDefault.parseState(state)
        assertEquals(1_000L, ProtonDefault.nextSeq(1_000L, parsed, null))
        assertEquals(6L, ProtonDefault.nextSeq(2L, parsed, null))
        assertEquals(10_001L, ProtonDefault.nextSeq(2L, parsed, ProtonDefault.parseRequest("""{"seq": 10000, "dir": "x"}""")))
    }

    @Test
    fun brokenFilesMeanNoAnswer() {
        assertNull(ProtonDefault.chosen(ProtonDefault.parseState("{"), ProtonDefault.parseRequest("[]")))
        assertNull(ProtonDefault.parseRequest("""{"seq": 0, "dir": "x"}"""))
    }

    @Test
    fun perGameChoicesPreserveCustomizeAndInheritSemantics() {
        val games = ProtonDefault.parseGames(
            """{"version":1,"games":{"42":{"valve":false,"dir":"GE-Proton11-7"},"43":null,"0":null,"bad":{},"44":{"valve":"false","dir":"GE-Proton9-1"}}}""",
        )
        assertEquals(ProtonDefault.GameChoice(false, "GE-Proton11-7"), games["42"])
        assertTrue(games.containsKey("43"))
        assertNull(games["43"])
        assertFalse(games.containsKey("0"))
        assertFalse(games.containsKey("bad"))
        assertFalse(games.containsKey("44"))
        assertTrue(ProtonDefault.parseGames("""{"version":2,"games":{"42":null}}""").isEmpty())
    }

    @Test
    fun perGameRequestsPersistCustomizeThenInherit() {
        val context = RuntimeEnvironment.getApplication()
        val file = File(LinuxRuntime.rootDir(context), "root/.local/share/droiddeck-compat/games.json")
        file.parentFile?.deleteRecursively()
        val selected = proton("GE-Proton11-7", false)

        ProtonDefault.requestGame(context, "42", selected)
        assertEquals(ProtonDefault.GameChoice(false, "GE-Proton11-7"), ProtonDefault.parseGames(file.readText())["42"])

        ProtonDefault.requestGame(context, "42", null)
        val inherited = ProtonDefault.parseGames(file.readText())
        assertTrue(inherited.containsKey("42"))
        assertNull(inherited["42"])
    }

    @Test
    fun missingPerGameProtonIdentityRemainsStoredButUnresolved() {
        val context = RuntimeEnvironment.getApplication()
        val file = File(LinuxRuntime.rootDir(context), "root/.local/share/droiddeck-compat/games.json")
        file.parentFile?.deleteRecursively()
        ProtonDefault.requestGame(context, "42", proton("GE-Proton9-1", false))

        assertEquals(ProtonDefault.GameChoice(false, "GE-Proton9-1"), ProtonDefault.gameChoice(context, "42"))
        assertNull(ProtonDefault.gameSelectedId(context, "42", listOf(proton("GE-Proton11-7", false))))
        assertEquals(ProtonDefault.GameChoice(false, "GE-Proton9-1"), ProtonDefault.parseGames(file.readText())["42"])
    }

    @Test
    fun aReplacedBuildsPerGamePicksMoveToTheNewest() {
        val old = ProtonDefault.GameChoice(false, "DroidDeck-Proton 11-11.2")
        val ge = ProtonDefault.GameChoice(false, "GE-Proton11-7")
        val valve = ProtonDefault.GameChoice(true, "DroidDeck-Proton 11-11.2")
        val moved = ProtonDefault.movedGames(mapOf("42" to old, "43" to ge, "44" to null, "45" to valve), setOf("DroidDeck-Proton 11-11.2"), "DroidDeck-Proton 11-11.4")
        assertEquals(mapOf("42" to ProtonDefault.GameChoice(false, "DroidDeck-Proton 11-11.4"), "43" to ge, "44" to null, "45" to valve), moved)
        assertNull(ProtonDefault.movedGames(mapOf("43" to ge, "44" to null), setOf("DroidDeck-Proton 11-11.2"), "DroidDeck-Proton 11-11.4"))
    }

    @Test
    fun movingPicksRewritesTheGamesFile() {
        val context = RuntimeEnvironment.getApplication()
        val file = File(LinuxRuntime.rootDir(context), "root/.local/share/droiddeck-compat/games.json")
        file.parentFile?.deleteRecursively()
        ProtonDefault.requestGame(context, "42", proton("DroidDeck-Proton 11-11.2", false))
        ProtonDefault.requestGame(context, "43", null)
        ProtonDefault.moveGames(context, setOf("DroidDeck-Proton 11-11.2"), "DroidDeck-Proton 11-11.4")
        val games = ProtonDefault.parseGames(file.readText())
        assertEquals(ProtonDefault.GameChoice(false, "DroidDeck-Proton 11-11.4"), games["42"])
        assertTrue(games.containsKey("43"))
        assertNull(games["43"])
    }

    @Test
    fun anUpdateMovesTheDefaultThatNamesTheReplacedTool() {
        val bionic = """
            {"default": "DroidDeck-Bionic-12.8-r30-Proton", "applied": 7, "live": false,
             "tools": [{"name": "DroidDeck-Bionic-12.8-r30-Proton", "display": "r30", "dir": "DroidDeck-Bionic-12.8-r30", "valve": false},
                       {"name": "DroidDeck-Proton-11-12.8", "display": "DD", "dir": "DroidDeck-Proton 11-12.8", "valve": false}]}
        """.trimIndent()
        val parsed = ProtonDefault.parseState(bionic)
        val from = setOf("DroidDeck-Bionic-12.8-r30")
        // applied default, no request yet
        assertEquals(ProtonDefault.Request(100, false, "DroidDeck-Bionic-12.8-r31"),
            ProtonDefault.movedDefault(parsed, null, from, "DroidDeck-Bionic-12.8-r31", 100))
        // a pending request for the replaced tool wins over the applied default and the new seq is above both
        assertEquals(ProtonDefault.Request(51, false, "DroidDeck-Bionic-12.8-r31"),
            ProtonDefault.movedDefault(parsed, ProtonDefault.Request(50, false, "DroidDeck-Bionic-12.8-r30"), from, "DroidDeck-Bionic-12.8-r31", 3))
        // a default on another tool stays as it is
        assertNull(ProtonDefault.movedDefault(parsed, ProtonDefault.Request(50, false, "DroidDeck-Proton 11-12.8"), from, "DroidDeck-Bionic-12.8-r31", 100))
        assertNull(ProtonDefault.movedDefault(ProtonDefault.parseState(state), null, from, "DroidDeck-Bionic-12.8-r31", 100))
        // an applied request (seq not above "applied") no longer decides: the applied default does
        assertEquals("DroidDeck-Bionic-12.8-r31",
            ProtonDefault.movedDefault(parsed, ProtonDefault.Request(7, false, "DroidDeck-Proton 11-12.8"), from, "DroidDeck-Bionic-12.8-r31", 1)?.dir)
    }

    @Test
    fun aBionicDefaultOnAnotherBuildMovesToTheInstalledOne() {
        val r37 = "DroidDeck-Bionic-12.8-r37"
        val applied = ProtonDefault.parseState("""{"default": "DroidDeck-Bionic-12.8-r30-Proton", "applied": 7,
            "tools": [{"name": "DroidDeck-Bionic-12.8-r30-Proton", "display": "r30", "dir": "DroidDeck-Bionic-12.8-r30", "valve": false},
                      {"name": "droiddeck-proton-arm64", "display": "Proton ARM64", "dir": "Proton Experimental (ARM64)", "valve": true}]}""")
        // the applied default is an older build
        assertEquals(ProtonDefault.Request(100, false, r37), ProtonDefault.bionicDefault(applied, null, "DroidDeck-Bionic", r37, 100))
        // the guest fell back to its own tool because the requested build was gone: the request still names it
        val fallback = ProtonDefault.parseState("""{"default": "droiddeck-proton-arm64", "applied": 50, "source": "fallback",
            "tools": [{"name": "droiddeck-proton-arm64", "display": "Proton ARM64", "dir": "Proton Experimental (ARM64)", "valve": true}]}""")
        assertEquals(ProtonDefault.Request(51, false, r37),
            ProtonDefault.bionicDefault(fallback, ProtonDefault.Request(50, false, "DroidDeck-Bionic-12.8-r24"), "DroidDeck-Bionic", r37, 3))
        // already the installed build, another tool, or a fallback the request did not cause: left as it is
        assertNull(ProtonDefault.bionicDefault(fallback, ProtonDefault.Request(50, false, r37), "DroidDeck-Bionic", r37, 3))
        assertNull(ProtonDefault.bionicDefault(fallback, ProtonDefault.Request(50, false, "DroidDeck-Proton 11-12.8"), "DroidDeck-Bionic", r37, 3))
        assertNull(ProtonDefault.bionicDefault(ProtonDefault.parseState(state), null, "DroidDeck-Bionic", r37, 100))
        val steam = ProtonDefault.parseState("""{"default": "droiddeck-proton-arm64", "applied": 50, "source": "steam",
            "tools": [{"name": "droiddeck-proton-arm64", "display": "Proton ARM64", "dir": "Proton Experimental (ARM64)", "valve": true}]}""")
        assertNull(ProtonDefault.bionicDefault(steam, ProtonDefault.Request(50, false, "DroidDeck-Bionic-12.8-r24"), "DroidDeck-Bionic", r37, 3))
    }

    @Test
    fun keepingBionicCurrentRewritesTheDefaultAndThePicks() {
        val context = RuntimeEnvironment.getApplication()
        val d = File(LinuxRuntime.rootDir(context), "root/.local/share/droiddeck-compat").apply { deleteRecursively(); mkdirs() }
        File(d, "state.json").writeText("""{"default": "droiddeck-proton-arm64", "applied": 9, "source": "fallback",
            "tools": [{"name": "droiddeck-proton-arm64", "display": "Proton ARM64", "dir": "Proton Experimental (ARM64)", "valve": true}]}""")
        File(d, "request.json").writeText("""{"seq": 9, "valve": false, "dir": "DroidDeck-Bionic-12.8-r24"}""")
        ProtonDefault.requestGame(context, "42", proton("DroidDeck-Bionic-12.8-r29", false))
        ProtonDefault.requestGame(context, "43", proton("DroidDeck-Proton 11-12.8", false))
        ProtonDefault.requestGame(context, "44", null)
        ProtonDefault.keepBionicCurrent(context, "DroidDeck-Bionic", "DroidDeck-Bionic-12.8-r37")
        val request = ProtonDefault.parseRequest(File(d, "request.json").readText())
        assertEquals("DroidDeck-Bionic-12.8-r37", request?.dir)
        assertTrue(request!!.seq > 9)
        val games = ProtonDefault.parseGames(File(d, "games.json").readText())
        assertEquals(ProtonDefault.GameChoice(false, "DroidDeck-Bionic-12.8-r37"), games["42"])
        assertEquals(ProtonDefault.GameChoice(false, "DroidDeck-Proton 11-12.8"), games["43"])
        assertTrue(games.containsKey("44"))
        assertNull(games["44"])
        val before = File(d, "request.json").readText() + File(d, "games.json").readText()
        ProtonDefault.keepBionicCurrent(context, "DroidDeck-Bionic", "DroidDeck-Bionic-12.8-r37")
        assertEquals(before, File(d, "request.json").readText() + File(d, "games.json").readText())
    }

    @Test
    fun officialUpdatesPreserveAutomaticAndExplicitChoicesForTheRetiringDirectory() {
        val old = "DroidDeck-Proton-v1"
        val next = "DroidDeck-Proton-v2"
        val state = ProtonDefault.State("old", 5, false, null, listOf(ProtonDefault.Tool("old", "v1", old, false)))
        fun move(source: String?, request: ProtonDefault.Request? = null) =
            ProtonDefault.movedDefault(state.copy(source = source), request, setOf(old), next, 1, officialArm64 = true)
        for (source in listOf(null, "update", "fallback")) {
            assertEquals(ProtonDefault.Request(6, false, next, automatic = true), move(source))
            assertEquals(ProtonDefault.Request(6, false, next, automatic = true), move(source, ProtonDefault.Request(5, false, old)))
            assertEquals(ProtonDefault.Request(7, false, next), move(source, ProtonDefault.Request(6, false, old)))
            assertEquals(ProtonDefault.Request(7, false, next, automatic = true),
                move(source, ProtonDefault.Request(6, false, old, automatic = true)))
            assertNull(move(source, ProtonDefault.Request(6, true, old)))
            assertNull(move(source, ProtonDefault.Request(6, false, "other")))
        }
        for (source in listOf("app", "steam")) {
            assertEquals(ProtonDefault.Request(6, false, next), move(source))
            assertNull(move(source, ProtonDefault.Request(6, true, old)))
            assertNull(move(source, ProtonDefault.Request(6, false, "other")))
        }
    }

    @Test
    fun moveDefaultRewritesTheRequestFile() {
        val context = RuntimeEnvironment.getApplication()
        val d = File(LinuxRuntime.rootDir(context), "root/.local/share/droiddeck-compat").apply { mkdirs() }
        File(d, "state.json").writeText("""{"default": "DroidDeck-Bionic-12.8-r30-Proton", "applied": 7,
            "tools": [{"name": "DroidDeck-Bionic-12.8-r30-Proton", "display": "r30", "dir": "DroidDeck-Bionic-12.8-r30", "valve": false}]}""")
        File(d, "request.json").delete()
        ProtonDefault.moveDefault(context, setOf("DroidDeck-Bionic-12.8-r30"), "DroidDeck-Bionic-12.8-r31")
        val written = ProtonDefault.parseRequest(File(d, "request.json").readText())
        assertEquals("DroidDeck-Bionic-12.8-r31", written?.dir)
        assertFalse(written!!.valve)
        assertTrue(written.seq > 7)
        val before = File(d, "request.json").readText()
        ProtonDefault.moveDefault(context, setOf("DroidDeck-Bionic-12.8-r29"), "DroidDeck-Bionic-12.8-r31")
        assertEquals(before, File(d, "request.json").readText())
    }

    @Test
    fun aDefaultRequestNeverReplacesAPick() {
        val context = RuntimeEnvironment.getApplication()
        val file = File(LinuxRuntime.rootDir(context), "root/.local/share/droiddeck-compat/games.json")
        file.parentFile?.deleteRecursively()

        assertTrue(ProtonDefault.requestDefaultIfAbsent(context, "774361"))
        assertFalse(ProtonDefault.requestDefaultIfAbsent(context, "774361"))
        assertTrue(ProtonDefault.hasGameRequest(context, "774361"))
        assertNull(ProtonDefault.gameChoice(context, "774361"))

        file.parentFile?.deleteRecursively()
        ProtonDefault.requestGame(context, "1280930", proton("GE-Proton11-7", false))
        assertFalse(ProtonDefault.requestDefaultIfAbsent(context, "1280930"))
        assertEquals(ProtonDefault.GameChoice(false, "GE-Proton11-7"), ProtonDefault.gameChoice(context, "1280930"))
    }
}
