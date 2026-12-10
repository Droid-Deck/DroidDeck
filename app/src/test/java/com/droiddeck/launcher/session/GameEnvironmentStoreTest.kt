package com.droiddeck.launcher.session

import android.content.Context
import com.droiddeck.launcher.core.GameEnvironment
import com.droiddeck.launcher.runtime.LinuxRuntime
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class GameEnvironmentStoreTest {
    private lateinit var context: Context
    private lateinit var guest: File

    @Before fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("session", Context.MODE_PRIVATE).edit()
            .remove("logs")
            .remove("gameDebugLogsEnabled")
            .commit()
        guest = File(LinuxRuntime.rootDir(context), "root/.config/droiddeck/game-environment.json")
        File(context.filesDir, "game-environment.json").delete()
    }

    @After fun tearDown() {
        context.getSharedPreferences("session", Context.MODE_PRIVATE).edit()
            .remove("logs")
            .remove("gameDebugLogsEnabled")
            .remove("gameCpus")
            .remove("paceCores")
            .remove("clientCpusOverride")
            .commit()
        listOf("game-environment.json.new", "game-cores.new").forEach { File(guest.parentFile, it).delete() }
    }

    @Test fun gameCoresChangedInSettingsReachTheGuestAtOnce() {
        val live = File(LinuxRuntime.rootDir(context), "root/.config/droiddeck/game-cores")
        val all = com.droiddeck.launcher.core.CpuCores.all

        SessionPrefs.setGameCpus(context, all.last().toString())
        assertEquals("${all.last()}\n", live.readText())

        SessionPrefs.setGameCpus(context, com.droiddeck.launcher.core.CpuCores.format(all.toSet()))
        assertEquals("\n", live.readText())
    }

    @Test fun sustainedGameCoresReachGuestUnlessOverriddenOrPaceCoresDisabled() {
        val live = File(LinuxRuntime.rootDir(context), "root/.config/droiddeck/game-cores")
        val all = com.droiddeck.launcher.core.CpuCores.all

        GameEnvironmentStore.publishGameCores(context, sustainedOverride = "0,1,2,3,4,5")
        assertEquals("0,1,2,3,4,5\n", live.readText())

        SessionPrefs.setPaceCores(context, false)
        GameEnvironmentStore.publishGameCores(context, sustainedOverride = "0,1,2,3,4,5")
        assertEquals("\n", live.readText())

        SessionPrefs.setPaceCores(context, true)
        SessionPrefs.setClientCpusOverride(context, true)
        assertEquals("", SessionPrefs.sustainedCoresIfActive(context, sustainedOverride = "0,1,2,3,4,5"))
        GameEnvironmentStore.publishGameCores(context, sustainedOverride = "0,1,2,3,4,5")
        assertEquals("\n", live.readText())

        SessionPrefs.setClientCpusOverride(context, false)
        SessionPrefs.setGameCpus(context, com.droiddeck.launcher.core.CpuCores.format(all.toSet()))
        GameEnvironmentStore.publishGameCores(context, sustainedOverride = "0,1,2,3,4,5")
        assertEquals("\n", live.readText())
    }

    @Config(sdk = [34])
    @Test fun gameCoresStillReachTheGuestWhenTheRestOfTheEnvironmentCannotBeWritten() {
        val dir = File(LinuxRuntime.rootDir(context), "root/.config/droiddeck")
        val last = com.droiddeck.launcher.core.CpuCores.all.last()
        assertTrue(File(dir, "game-environment.json.new").mkdirs())

        context.getSharedPreferences("session", Context.MODE_PRIVATE).edit().putString("gameCpus", last.toString()).commit()

        assertTrue(runCatching { GameEnvironmentStore.publish(context) }.isFailure)
        assertEquals("$last\n", File(dir, "game-cores").readText())
    }

    @Test fun gameCoresThatCannotBeWrittenLeaveNoOlderValueForTheGuest() {
        val dir = File(LinuxRuntime.rootDir(context), "root/.config/droiddeck")
        val all = com.droiddeck.launcher.core.CpuCores.all
        SessionPrefs.setGameCpus(context, all.last().toString())
        assertTrue(File(dir, "game-cores.new").mkdirs())

        SessionPrefs.setGameCpus(context, all.first().toString())

        assertFalse(File(dir, "game-cores").exists())
    }

    @Test fun gameDebugLogsAreOffByDefault() {
        assertFalse(SessionPrefs.gameDebugLogsEnabled(context))

        GameEnvironmentStore.save(context, GameEnvironment.Config())

        assertFalse(JSONObject(guest.readText()).getBoolean(GameEnvironmentStore.GAME_DEBUG_LOGS))
    }

    @Test fun gameDebugLogsRequireSessionLogsAndPreserveCustomDiagnostics() {
        val config = GameEnvironment.Config(shared = mapOf("PROTON_LOG" to "0", "WINEDEBUG" to "+warn"))
        GameEnvironmentStore.save(context, config)

        SessionPrefs.setGameDebugLogsEnabled(context, true)
        var published = JSONObject(guest.readText())
        assertTrue(published.getBoolean(GameEnvironmentStore.GAME_DEBUG_LOGS))
        assertEquals("0", published.getJSONObject("shared").getString("PROTON_LOG"))
        assertEquals("+warn", published.getJSONObject("shared").getString("WINEDEBUG"))
        assertEquals(config, GameEnvironmentStore.read(context))

        SessionPrefs.setLogsEnabled(context, false)
        published = JSONObject(guest.readText())
        assertFalse(published.getBoolean(GameEnvironmentStore.GAME_DEBUG_LOGS))
        assertTrue(SessionPrefs.gameDebugLogsEnabled(context))

        SessionPrefs.setLogsEnabled(context, true)
        assertTrue(JSONObject(guest.readText()).getBoolean(GameEnvironmentStore.GAME_DEBUG_LOGS))
    }

    @Test fun failedGameDebugOptOutLeavesTheEnabledPreferenceVisible() {
        assertTrue(SessionPrefs.setGameDebugLogsEnabled(context, true))
        assertTrue(SessionPrefs.gameDebugLogsEnabled(context))
        val guestDirectory = guest.parentFile!!
        guestDirectory.deleteRecursively()
        guestDirectory.parentFile!!.mkdirs()
        guestDirectory.writeText("blocks the guest configuration directory\n")
        try {
            assertFalse(SessionPrefs.setGameDebugLogsEnabled(context, false))
            assertTrue(SessionPrefs.gameDebugLogsEnabled(context))
        } finally {
            guestDirectory.delete()
            guestDirectory.mkdirs()
            GameEnvironmentStore.publish(context)
        }
        assertTrue(JSONObject(guest.readText()).getBoolean(GameEnvironmentStore.GAME_DEBUG_LOGS))
    }

    @Test fun unchangedEffectiveDiagnosticsDoNotRequireGuestPublication() {
        assertFalse(SessionPrefs.gameDebugLogsEnabled(context))
        val guestDirectory = guest.parentFile!!
        guestDirectory.deleteRecursively()
        guestDirectory.parentFile!!.mkdirs()
        guestDirectory.writeText("blocks the guest configuration directory\n")
        try {
            assertTrue(SessionPrefs.setLogsEnabled(context, false))
            assertFalse(SessionPrefs.logsEnabled(context))
        } finally {
            guestDirectory.delete()
            guestDirectory.mkdirs()
            SessionPrefs.setLogsEnabled(context, true)
            GameEnvironmentStore.publish(context)
        }
    }

    @Test fun logPreferenceUpdatesUseThePublisherLock() {
        GameEnvironmentStore.publish(context)
        val entered = CountDownLatch(1)
        val finished = CountDownLatch(1)
        lateinit var thread: Thread
        synchronized(GameEnvironmentStore) {
            thread = Thread {
                entered.countDown()
                SessionPrefs.setGameDebugLogsEnabled(context, true)
                finished.countDown()
            }
            thread.start()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertFalse(finished.await(100, TimeUnit.MILLISECONDS))
            assertFalse(SessionPrefs.gameDebugLogsEnabled(context))
            assertFalse(JSONObject(guest.readText()).getBoolean(GameEnvironmentStore.GAME_DEBUG_LOGS))
        }
        assertTrue(finished.await(5, TimeUnit.SECONDS))
        thread.join()
        assertTrue(SessionPrefs.gameDebugLogsEnabled(context))
        assertTrue(JSONObject(guest.readText()).getBoolean(GameEnvironmentStore.GAME_DEBUG_LOGS))
    }

    @Test fun gameDebugLogsWaitForARetainedSessionFolder() {
        assertNull(SessionPaths.current())
        assertTrue(SessionPaths.currentSessionLogsRetained(context))
        GameEnvironmentStore.publish(context)
        SessionPrefs.setLogsEnabled(context, false)
        val cacheSession = SessionPaths.beginOrCurrent(context, "game-debug-logs")
        try {
            assertFalse(SessionPaths.currentSessionLogsRetained(context))

            SessionPrefs.setLogsEnabled(context, true)
            SessionPrefs.setGameDebugLogsEnabled(context, true)
            assertTrue(SessionPrefs.gameDebugLogsEnabled(context))
            assertFalse(JSONObject(guest.readText()).getBoolean(GameEnvironmentStore.GAME_DEBUG_LOGS))

            assertEquals(cacheSession, SessionPaths.take())
            SessionPaths.release(context, cacheSession)
            val retainedSession = SessionPaths.beginOrCurrent(context, "game-debug-logs")
            assertTrue(SessionPaths.currentSessionLogsRetained(context))

            GameEnvironmentStore.publish(context)
            assertTrue(JSONObject(guest.readText()).getBoolean(GameEnvironmentStore.GAME_DEBUG_LOGS))
            assertEquals(retainedSession, SessionPaths.current())
        } finally {
            SessionPaths.take()?.let { ended ->
                SessionPaths.release(context, ended)
                ended.deleteRecursively()
            }
        }
    }

    @Test fun savedSettingsAndPublishedSettingsPreserveUnsetsAndLiteralValues() {
        val config = GameEnvironment.Config(
            shared = mapOf("LITERAL" to "a=b 'quoted' $(echo test)", "EMPTY" to ""),
            games = mapOf("42" to mapOf("LITERAL" to null, "VKD3D_SHADER_MODEL" to "6_9")),
        )
        GameEnvironmentStore.save(context, config)
        assertEquals(config, GameEnvironmentStore.read(context))
        val published = GameEnvironmentStore.decode(JSONObject(guest.readText()))
        assertEquals("false", published.shared["MESA_SHADER_CACHE_DISABLE"])
        assertFalse(published.shared.containsKey("VKD3D_FEATURE_LEVEL"))
        assertFalse(published.shared.containsKey("VKD3D_SHADER_MODEL"))
        assertEquals(config.games + GameEnvironment.knownGames, published.games)
        assertEquals(config.shared["LITERAL"], published.shared["LITERAL"])
        assertEquals("", published.shared["EMPTY"])
    }

    @Test fun aKnownGamesFixReachesTheGuestWithoutBeingSavedAsTheUsersSetting() {
        GameEnvironmentStore.save(context, GameEnvironment.Config())
        assertEquals(emptyMap<String, Map<String, String?>>(), GameEnvironmentStore.read(context).games)
        val published = GameEnvironmentStore.decode(JSONObject(guest.readText()))
        assertEquals(GameEnvironment.knownGames, published.games)
        assertEquals("0", published.entries("12100")["FEX_X87REDUCEDPRECISION"])
    }

    @Test fun publishingPreservesExplicitSharedGraphicsCapabilities() {
        val config = GameEnvironment.Config(shared = mapOf(
            "VKD3D_FEATURE_LEVEL" to "12_1", "VKD3D_SHADER_MODEL" to "6_6",
        ))
        GameEnvironmentStore.save(context, config)
        val published = GameEnvironmentStore.decode(JSONObject(guest.readText()))
        assertEquals(config, GameEnvironmentStore.read(context))
        assertEquals("12_1", published.shared["VKD3D_FEATURE_LEVEL"])
        assertEquals("6_6", published.shared["VKD3D_SHADER_MODEL"])
    }

    @Test fun changingFexPresetPublishesForNextGameLaunch() {
        GameEnvironmentStore.save(context, GameEnvironment.Config())
        SessionPrefs.setFexPreset(context, "EXTREME")
        assertEquals("none", JSONObject(guest.readText()).getJSONObject("shared").getString("FEX_SMCCHECKS"))
        SessionPrefs.setFexPreset(context, "")
        assertFalse(JSONObject(guest.readText()).getJSONObject("shared").has("FEX_SMCCHECKS"))
    }

    @Test fun textureFilteringPublishesDxvkOptionsBesideTheProfiles() {
        GameEnvironmentStore.save(context, GameEnvironment.Config(shared = mapOf("DXVK_CONFIG" to "dxvk.tearFree = True")))
        assertFalse(JSONObject(guest.readText()).has(GameEnvironmentStore.DXVK_CONFIG))
        SessionState.upscaleRatio = 1.5f
        SessionPrefs.setTextureAnisotropy(context, 16)
        SessionPrefs.setTextureLodBias(context, com.droiddeck.launcher.core.TextureFiltering.LOD_BIAS_AUTO)
        val json = JSONObject(guest.readText())
        assertEquals(
            "d3d9.samplerAnisotropy = 16; d3d11.samplerAnisotropy = 16; d3d9.samplerLodBias = -0.58; d3d11.samplerLodBias = -0.58",
            json.getString(GameEnvironmentStore.DXVK_CONFIG),
        )
        assertEquals("dxvk.tearFree = True", json.getJSONObject("shared").getString("DXVK_CONFIG"))
        assertEquals(GameEnvironment.Config(shared = mapOf("DXVK_CONFIG" to "dxvk.tearFree = True")), GameEnvironmentStore.read(context))
        SessionPrefs.setTextureAnisotropy(context, 0)
        SessionPrefs.setTextureLodBias(context, "0")
        assertFalse(JSONObject(guest.readText()).has(GameEnvironmentStore.DXVK_CONFIG))
        SessionState.upscaleRatio = 0f
    }

    @Test fun changingGameFexPresetPreservesDefaultAndOtherGameSettings() {
        SessionPrefs.setFexPreset(context, "PERFORMANCE_TSO")
        val original = GameEnvironment.withGameFexPreset(
            GameEnvironment.Config(
                shared = mapOf("PROTON_LOG" to "1"),
                games = mapOf("42" to mapOf("DXVK_HUD" to "fps")),
            ),
            "43",
            "COMPATIBILITY",
        )
        GameEnvironmentStore.save(context, original)

        GameEnvironmentStore.setGameFexPreset(context, "42", "STABILITY")

        val saved = GameEnvironmentStore.read(context)
        assertEquals("STABILITY", GameEnvironment.gameFexPreset(saved, "42"))
        assertEquals("fps", saved.entries("42")["DXVK_HUD"])
        assertEquals(original.shared, saved.shared)
        assertEquals(original.entries("43"), saved.entries("43"))
        assertEquals("PERFORMANCE_TSO", SessionPrefs.fexPreset(context))
        val published = GameEnvironmentStore.decode(JSONObject(guest.readText()))
        assertEquals(saved.games + GameEnvironment.knownGames, published.games)
        assertEquals("0", published.shared["FEX_HALFBARRIERTSOENABLED"])
        assertEquals("1", published.entries("42")["FEX_HALFBARRIERTSOENABLED"])
    }

    @Test fun gameFexDefaultsAndInheritanceRemainDistinct() {
        SessionPrefs.setFexPreset(context, "EXTREME")
        val original = GameEnvironment.Config(
            games = mapOf("42" to mapOf("DXVK_HUD" to "fps")),
        )
        GameEnvironmentStore.save(context, original)

        GameEnvironmentStore.setGameFexPreset(context, "42", "")

        val explicitDefaults = GameEnvironmentStore.read(context)
        assertEquals("", GameEnvironment.gameFexPreset(explicitDefaults, "42"))
        val published = GameEnvironmentStore.decode(JSONObject(guest.readText()))
        assertTrue(published.entries("42").containsKey("FEX_SMCCHECKS"))
        assertNull(published.entries("42")["FEX_SMCCHECKS"])

        GameEnvironmentStore.setGameFexPreset(context, "42", null)

        assertEquals(original, GameEnvironmentStore.read(context))
        val inherited = GameEnvironmentStore.decode(JSONObject(guest.readText()))
        assertFalse(inherited.entries("42").containsKey("FEX_SMCCHECKS"))
        assertEquals("none", inherited.shared["FEX_SMCCHECKS"])
        assertEquals("EXTREME", SessionPrefs.fexPreset(context))
    }

    @Test fun invalidGamePresetEditsCannotChangeSavedOrPublishedSettings() {
        val original = GameEnvironment.Config(shared = mapOf("PROTON_LOG" to "1"))
        GameEnvironmentStore.save(context, original)
        val published = guest.readText()

        assertThrows(IllegalArgumentException::class.java) {
            GameEnvironmentStore.setGameFexPreset(context, "", "STABILITY")
        }
        assertThrows(IllegalArgumentException::class.java) {
            GameEnvironmentStore.setGameFexPreset(context, "42", GameEnvironment.CUSTOM_FEX_PRESET)
        }

        assertEquals(original, GameEnvironmentStore.read(context))
        assertEquals(published, guest.readText())
    }

    @Test fun targetedFexUpdateDoesNotRestoreEnvironmentClearedByACompletedReset() {
        val original = GameEnvironment.withGameFexPreset(
            GameEnvironment.Config(games = mapOf("42" to mapOf("DXVK_HUD" to "fps"))),
            "42",
            "COMPATIBILITY",
        )
        GameEnvironmentStore.save(context, original)
        val staleEditorSnapshot = GameEnvironmentStore.read(context)
        val resetEnvironment = staleEditorSnapshot.withEntries("42", emptyMap())
        GameEnvironmentStore.save(context, resetEnvironment)

        GameEnvironmentStore.setGameFexPreset(context, "43", "PERFORMANCE_TSO")

        val saved = GameEnvironmentStore.read(context)
        assertTrue(saved.entries("42").isEmpty())
        assertEquals("PERFORMANCE_TSO", GameEnvironment.gameFexPreset(saved, "43"))
        assertFalse(saved.games.containsKey("42"))
    }

    @Test fun unchosenFexPresetPublishesPerformanceTso() {
        GameEnvironmentStore.save(context, GameEnvironment.Config())
        val shared = JSONObject(guest.readText()).getJSONObject("shared")
        assertEquals("1", shared.getString("FEX_TSOENABLED"))
        assertEquals("0", shared.getString("FEX_HALFBARRIERTSOENABLED"))
        assertEquals("1", shared.getString("FEX_X87REDUCEDPRECISION"))
        assertEquals("1", shared.getString("FEX_MULTIBLOCK"))
    }

    @Test fun invalidDataCannotReplaceSavedConfiguration() {
        val original = GameEnvironment.Config(shared = mapOf("CUSTOM" to "ok"))
        GameEnvironmentStore.save(context, original)
        assertTrue(runCatching { GameEnvironmentStore.save(context, GameEnvironment.Config(shared = mapOf("BAD=NAME" to "x"))) }.isFailure)
        assertEquals(original, GameEnvironmentStore.read(context))
    }

    @Test fun customComponentVariablesRemainEditable() {
        val config = GameEnvironment.Config(shared = mapOf("DXVK_ASYNC" to "1"))
        GameEnvironmentStore.save(context, config)
        assertEquals(config, GameEnvironmentStore.read(context))
    }

    @Test fun savedSettingsFromBeforeTheRenameKeepTheirValues() {
        val json = JSONObject("""{"version":1,"shared":{"BL_SYNC":"1","DXVK_HUD":"fps"},
            "games":{"440":{"BL_FSYNC_FIRST":"1","BL_SYNC_FALLBACK":"0","DD_SYNC_FALLBACK":"1"}}}""")
        val config = GameEnvironmentStore.decode(json)
        assertEquals(mapOf("DD_SYNC" to "1", "DXVK_HUD" to "fps"), config.shared)
        assertEquals(mapOf("DD_FSYNC_FIRST" to "1", "DD_SYNC_FALLBACK" to "1"), config.games["440"])
    }

    @Test fun unreadableSettingsAreSetAsideAndSessionsStillStart() {
        val settings = File(context.filesDir, "game-environment.json")
        val aside = File(context.filesDir, "game-environment.json.unreadable")
        aside.delete()
        for (broken in listOf("", """{"version":1,"shared":{"bad name":"1"}}""")) {
            settings.writeText(broken)
            assertEquals(GameEnvironment.Config(), GameEnvironmentStore.read(context))
            assertFalse(settings.exists())
            assertEquals(broken, aside.readText())
        }
        GameEnvironmentStore.publish(context)
        assertEquals(1, JSONObject(guest.readText()).getInt("version"))
        aside.delete()
    }
}
