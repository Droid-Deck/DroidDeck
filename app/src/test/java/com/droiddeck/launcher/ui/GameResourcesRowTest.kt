package com.droiddeck.launcher.ui

import android.content.Context
import android.content.Intent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import com.droiddeck.launcher.R
import com.droiddeck.launcher.frontend.Library
import com.droiddeck.launcher.stores.CatalogItem
import com.droiddeck.launcher.stores.InstalledStoreGame
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreBackend
import com.droiddeck.launcher.stores.StoresState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@OptIn(androidx.compose.ui.test.ExperimentalTestApi::class, androidx.compose.ui.ExperimentalComposeUiApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h640dp-port", application = android.app.Application::class)
class GameResourcesRowTest {
    @get:Rule val compose = createRobolectricComposeRule()
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val game = Library.SteamGame(292030, "The Witcher 3", null, "/steam")

    private fun labelOf(link: GameResource): String =
        if (link.labelArg != null) ctx.getString(link.label, link.labelArg) else ctx.getString(link.label)

    @Test fun everyResourceIsReachableOnANarrowPageAndOpensTheExpectedBrowserUrl() {
        compose.setContent { DroidDeckTheme { GameResourcesRow(game.name, game) } }
        for (link in gameResources(game.name, game)) {
            compose.onNodeWithText(labelOf(link)).assertIsDisplayed().performClick()
            val intent = shadowOf(ctx).nextStartedActivity
            assertEquals(Intent.ACTION_VIEW, intent.action)
            assertEquals(link.url, intent.dataString)
        }
    }

    @Test fun uninstalledStoreGameRendersStoreLinkAndOpensStoreUrl() {
        val item = CatalogItem(Store.ITCH, "celeste", "Celeste", null, storeUrl = "https://mattmakesgames.itch.io/celeste")
        compose.setContent { DroidDeckTheme { GameResourcesRow(item.title, game = null, store = Store.ITCH, storeId = item.id, item = item) } }
        compose.onNodeWithText(ctx.getString(R.string.stores_view_on, Store.ITCH.shortLabel)).assertIsDisplayed().performClick()
        val intent = shadowOf(ctx).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals(item.storeUrl, intent.dataString)
    }

    @Test fun controllerCanMoveBetweenLinksAndOpenAResource() {
        lateinit var inputMode: InputModeManager
        compose.setContent { DroidDeckTheme {
            inputMode = LocalInputModeManager.current
            GameResourcesRow(game.name, game)
        } }
        compose.runOnIdle { inputMode.requestInputMode(InputMode.Keyboard) }
        compose.onNodeWithText(ctx.getString(R.string.stores_view_on, Store.STEAM.shortLabel)).requestFocus().assertIsFocused().performKeyInput { pressKey(Key.DirectionRight) }
        compose.onNodeWithText(ctx.getString(R.string.game_resource_pcgw)).assertIsFocused().performKeyInput { pressKey(Key.ButtonA) }
        assertEquals(
            gameResources(game.name, game).single { it.label == R.string.game_resource_pcgw }.url,
            shadowOf(ctx).nextStartedActivity.dataString,
        )
    }

    @Test @Config(qualifiers = "w640dp-h360dp-land")
    fun shortLandscapeWindowsKeepEveryResourceVisible() {
        compose.setContent { DroidDeckTheme { GameResourcesRow(game.name, game) } }
        for (link in gameResources(game.name, game)) {
            compose.onNodeWithText(labelOf(link)).assertIsDisplayed()
        }
    }

    @Test fun switchingGamesDoesNotCarryOverResolvedStoreUrlFromPreviousGame() {
        val gateB = CountDownLatch(1)
        val prev = StoresState.backend(Store.EA)
        val fakeBackend = object : StoreBackend {
            override val store = Store.EA
            override fun signIn(context: Context) {}
            override fun signOut(context: Context) {}
            override fun syncLibrary(context: Context, force: Boolean) {}
            override fun loadShelves(context: Context, force: Boolean) {}
            override fun install(context: Context, item: CatalogItem, root: File) {}
            override fun uninstall(context: Context, game: InstalledStoreGame) {}
            override fun resolveStoreUrl(context: Context, item: CatalogItem): String? = when (item.id) {
                "game-a" -> "https://www.ea.com/games/mass-effect/game-a"
                else -> {
                    gateB.await(5, TimeUnit.SECONDS)
                    null
                }
            }
        }
        StoresState.register(fakeBackend)
        try {
            var currentId by mutableStateOf("game-a")
            compose.setContent {
                DroidDeckTheme {
                    val item = CatalogItem(Store.EA, currentId, "Title $currentId", null)
                    val resolved = rememberResolvedStoreUrl(null, Store.EA, currentId, item, null, null)
                    GameResourcesRow(item.title, null, Store.EA, currentId, item, resolvedStoreUrl = resolved)
                }
            }
            val viewOnEa = ctx.getString(R.string.stores_view_on, Store.EA.shortLabel)
            compose.waitUntil(timeoutMillis = 5_000) {
                compose.onAllNodes(androidx.compose.ui.test.hasText(viewOnEa)).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText(viewOnEa).assertIsDisplayed()

            compose.runOnUiThread { currentId = "game-b" }
            compose.waitForIdle()
            compose.onNodeWithText(viewOnEa).assertDoesNotExist()
        } finally {
            gateB.countDown()
            if (prev != null) StoresState.register(prev)
        }
    }

    @Test fun coldStartInstalledEaGameForwardsSidecarExtraToResolveStoreUrl() {
        val prev = StoresState.backend(Store.EA)
        var receivedSlug: String? = null
        val fakeBackend = object : StoreBackend {
            override val store = Store.EA
            override fun signIn(context: Context) {}
            override fun signOut(context: Context) {}
            override fun syncLibrary(context: Context, force: Boolean) {}
            override fun loadShelves(context: Context, force: Boolean) {}
            override fun install(context: Context, item: CatalogItem, root: File) {}
            override fun uninstall(context: Context, game: InstalledStoreGame) {}
            override fun resolveStoreUrl(context: Context, item: CatalogItem): String? {
                receivedSlug = item.extra["slug"]
                return receivedSlug?.let { "https://store.ea.com/commerce/app/products/$it" }
            }
        }
        StoresState.register(fakeBackend)
        try {
            val installed = InstalledStoreGame(
                com.droiddeck.launcher.stores.StoreGameSidecar(
                    Store.EA, "Origin.OFR.50.0001234", "SteamWorld Dig", "SteamWorldDig.exe",
                    extra = mapOf("slug" to "steamworld-dig"),
                ),
                File("/tmp/steamworld-dig"),
            )
            compose.setContent {
                DroidDeckTheme {
                    val resolved = rememberResolvedStoreUrl(null, Store.EA, installed.sidecar.id, item = null, listed = null, installed = installed)
                    GameResourcesRow(installed.sidecar.title, null, Store.EA, installed.sidecar.id, item = null, listed = null, installed = installed, resolvedStoreUrl = resolved)
                }
            }
            val viewOnEa = ctx.getString(R.string.stores_view_on, Store.EA.shortLabel)
            compose.waitUntil(timeoutMillis = 5_000) {
                compose.onAllNodes(androidx.compose.ui.test.hasText(viewOnEa)).fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals("steamworld-dig", receivedSlug)
            compose.onNodeWithText(viewOnEa).assertIsDisplayed().performClick()
            val intent = shadowOf(ctx).nextStartedActivity
            assertEquals(Intent.ACTION_VIEW, intent.action)
            assertEquals("https://store.ea.com/commerce/app/products/steamworld-dig", intent.dataString)
        } finally {
            if (prev != null) StoresState.register(prev)
        }
    }
}
