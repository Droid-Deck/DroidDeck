package com.droiddeck.launcher.stores.battlenet

import com.droiddeck.launcher.runtime.BattleNet
import com.droiddeck.launcher.stores.CatalogItem
import com.droiddeck.launcher.stores.InstalledStoreGame
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreGameSidecar
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
class BattleNetNativeTest {
    private val ticket = "US-0123456789abcdef0123456789abcdef-123456789"

    @Test fun theLoginRedirectGivesTheTicket() {
        assertEquals(ticket, BattleNetAuth.ticket("http://localhost:0/?ST=$ticket&accountId=1"))
        assertNull(BattleNetAuth.ticket("http://localhost:0/?ST=not-a-ticket"))
        assertNull(BattleNetAuth.ticket("https://us.battle.net/?ST=$ticket"))
        assertEquals("us", BattleNetAuth.regionOf(ticket))
        assertEquals("eu", BattleNetAuth.regionOf("EU-" + ticket.drop(3)))
    }

    @Test fun theSignInPageIsTheRegionsOwn() {
        assertEquals("https://eu.battle.net/login/en/?externalChallenge=login&app=WoW", BattleNetAuth.loginUrl("eu", "WoW"))
        assertEquals("https://account.battlenet.com.cn/login/zh/?externalChallenge=login&app=Pro", BattleNetAuth.loginUrl("cn", "Pro"))
        assertEquals("eu", BattleNetAuth.defaultRegion(Locale.GERMANY))
        assertEquals("kr", BattleNetAuth.defaultRegion(Locale.TAIWAN))
        assertEquals("us", BattleNetAuth.defaultRegion(Locale.US))
    }

    @Test fun aWineDpapiBlobRoundTripsOnlyForItsUserAndEntropy() {
        val blob = WineDpapi.protect(ticket.toByteArray(), BattleNetLaunch.ENTROPY, "steamuser")
        assertArrayEquals(ticket.toByteArray(), WineDpapi.unprotect(blob, BattleNetLaunch.ENTROPY, "steamuser"))
        assertNull(WineDpapi.unprotect(blob, BattleNetLaunch.ENTROPY, "root"))
        assertNull(WineDpapi.unprotect(blob, null, "steamuser"))
        assertEquals("Wine Crypt32 ok", String(blob, 4, 15))
        assertEquals(1, blob[0].toInt())
    }

    @Test fun aBlobMatchesTheOneWineDecrypts() {
        val blob = WineDpapi.protect(ticket.toByteArray(), BattleNetLaunch.ENTROPY, "steamuser", ByteArray(16) { it.toByte() })
        assertEquals(
            "0100000057696e652043727970743332206f6b000100000057696e652043727970743332206f6b0000000000020000000000036600" +
                "00a80000001000000057696e652043727970743332206f6b000000000004800000a000000010000000000102030405060708090a0b0c0d" +
                "0e0f30000000631b1adb6eb6af073cfaadf8512936ff95c41d600f5cbb7504c049523069c5c4918c559442369783a09d47bf1ba7b4e1" +
                "14000000cae97b7c7bb62d1f4e58e1516c2815dec036f243",
            BattleNetLaunch.hex(blob),
        )
    }

    @Test fun theLaunchOptionsAreTheOnesTheBattleNetAppWrites() {
        val values = BattleNetLaunch.values(ticket, "a@b.c", "USA", "enUS", "steamuser", 1797000000L)
        val rows = (0 until values.length()).map { values.getJSONArray(it) }
        assertEquals(listOf("ACCOUNT", "ACCOUNT_STATE", "ACCOUNT_TS", "CONNECTION_STRING", "GAME_ACCOUNT", "LAUNCH_64BIT", "LOCALE",
            "LOCALE_AUDIO", "REGION", "WEB_TOKEN"), rows.map { it.getString(0) })
        fun plain(name: String): String {
            val row = rows.first { it.getString(0) == name }
            assertEquals("hex", row.getString(1))
            val bytes = row.getString(2).chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            return String(WineDpapi.unprotect(bytes, BattleNetLaunch.ENTROPY, "steamuser")!!)
        }
        assertEquals(ticket, plain("WEB_TOKEN"))
        assertEquals("a@b.c", plain("ACCOUNT"))
        val state = JSONObject(plain("ACCOUNT_STATE"))
        assertEquals(123456789L, state.getLong("account_id"))
        assertEquals("USA", state.getString("account_country"))
        assertEquals("US", rows.first { it.getString(0) == "REGION" }.getString(2))
        val app = BattleNetLaunch.appKey(values).getJSONObject(0)
        assertEquals("BNA", app.getString("code"))
        assertEquals("[[\"REGION\",\"sz\",\"US\"]]", app.getJSONArray("values").toString())
    }

    @Test fun theKeyIsTheHashExpandedLikeCryptDeriveKey() {
        val key = WineDpapi.key("steamuser", ByteArray(16), null)
        assertEquals(24, key.size)
        val sha = java.security.MessageDigest.getInstance("SHA-1")
        sha.update("steamuser".toByteArray() + 0)
        sha.update("I'm hunting wabbits".toByteArray())
        sha.update(ByteArray(16))
        val hash = sha.digest()
        val pad = ByteArray(64) { 0x36 }.also { p -> hash.forEachIndexed { i, b -> p[i] = (p[i].toInt() xor b.toInt()).toByte() } }
        assertArrayEquals(java.security.MessageDigest.getInstance("SHA-1").digest(pad), key.copyOf(20))
    }

    @Test fun launchesFollowTheProductConfiguration() {
        val sc2 = BattleNetDownload.launchOf(
            BattleNet.title("s2")!!,
            JSONObject().put("exe", "Support64/SC2Switcher_x64.exe").put("sso", "-sso=1").put("args", JSONArray().put("-launch")),
        )
        assertEquals("Support64/SC2Switcher_x64.exe", sc2.exe)
        assertEquals("", sc2.workdir)
        assertEquals(listOf("-sso=1", "-launch", "-uid", "s2"), sc2.args)
        val wow = BattleNetDownload.launchOf(BattleNet.title("wow")!!, JSONObject().put("exe", "Wow.exe").put("subfolder", "_retail_"))
        assertEquals("_retail_/Wow.exe", wow.exe)
        assertEquals("_retail_", wow.workdir)
        assertEquals(listOf("-launcherlogin", "-uid", "wow"), wow.args)
        val d4 = BattleNetDownload.launchOf(
            BattleNet.title("fenris")!!,
            JSONObject().put("exe", "Diablo IV.exe").put("args", JSONArray().put("-nostreamline").put("-sso").put("-launch")),
        )
        assertEquals(listOf("-nostreamline", "-sso", "-launch", "-uid", "fenris"), d4.args)
        assertEquals(listOf("-launcherlogin", "-uid", "wowf"), BattleNetDownload.launchOf(BattleNet.title("wow_forever")!!, JSONObject()).args)
        val sc = BattleNetDownload.launchOf(BattleNet.title("s1")!!,
            JSONObject().put("exe", "x86_64/StarCraft.exe").put("exe32", "x86/StarCraft.exe").put("args", JSONArray().put("-launch")))
        assertEquals("x86/StarCraft.exe", sc.exe)
        assertEquals(listOf("-launch", "-uid", "s1"), sc.args)
    }

    private val context get() = org.robolectric.RuntimeEnvironment.getApplication()

    @Test fun aSignInOlderThanOneAlreadyKeptIsRefused() {
        val base = System.nanoTime()
        assertTrue(BattleNetAuth.save(context, ticket, "WoW", claim = base + 2))
        val other = "US-fedcba9876543210fedcba9876543210-123456789"
        assertEquals(false, BattleNetAuth.save(context, other, "WoW", claim = base + 1))
        assertEquals(ticket, BattleNetAuth.account(context)!!.tickets["WoW"]!!.first)
    }

    @Test fun aProfileReadForAnEarlierAccountIsNotKeptForTheNext() {
        val base = System.nanoTime()
        BattleNetAuth.save(context, ticket, "WoW", battleTag = "First#1", claim = base + 1)
        val readUnder = BattleNetAuth.generation
        BattleNetAuth.save(context, "US-fedcba9876543210fedcba9876543210-987654321", "WoW", battleTag = "Second#2", claim = base + 2)
        BattleNetAuth.rememberProfile(context, readUnder, "First#1", "first@example.com", "USA")
        val account = BattleNetAuth.account(context)!!
        assertEquals("Second#2", account.battleTag)
        assertEquals("", account.email)
    }

    @Test fun theLaunchTicketComesFromTheSnapshotItIsGiven() {
        val account = BattleNetAuth.Account("us", "1", "A#1", mapOf("WoW" to ("US-aa-1" to 5L), "S1" to ("US-bb-1" to 9L)))
        assertEquals("US-aa-1", BattleNetAuth.launchTicket(account, "WoW"))
        assertEquals("US-bb-1", BattleNetAuth.launchTicket(account, "D3"))
    }

    @Test fun theLoginEndsOnlyOnTheDocumentedEndpoint() {
        assertEquals(true, BattleNetAuth.isRedirect("http://localhost:0/?ST=$ticket"))
        assertEquals(false, BattleNetAuth.isRedirect("http://localhost:8080/?ST=$ticket"))
        assertEquals(false, BattleNetAuth.isRedirect("http://localhost.example.com:0/?ST=$ticket"))
        assertEquals(false, BattleNetAuth.isRedirect("https://localhost:0/?ST=$ticket"))
        assertNull(BattleNetAuth.ticket("http://localhost:8080/?ST=$ticket"))
    }

    @Test fun anOwnedClassicEntitlementIsMatchedToAClassicTitle() {
        val codes = BattleNetLibrary.titles("""{"classicGames":[{"localizedGameName":"World of Warcraft Classic"}]}""").map { it.code }
        assertEquals(listOf("WoWC"), codes)
    }

    @Test fun aRootWhoseBuildInfoCannotBeReadIsNotTakenForASingleProduct() {
        val dir = java.nio.file.Files.createTempDirectory("wow").toFile()
        assertEquals(false, BattleNetInstall.sharedRoot(dir))
        java.io.File(dir, ".build.info").writeText("")
        assertTrue(BattleNetInstall.sharedRoot(dir))
        java.io.File(dir, ".build.info").writeText("Branch!STRING:0|Active!DEC:1\nus|1\n")
        assertTrue(BattleNetInstall.sharedRoot(dir))
        java.io.File(dir, ".build.info").writeText("Branch!STRING:0|Product!STRING:0\nus|\n")
        assertTrue(BattleNetInstall.sharedRoot(dir))
        java.io.File(dir, ".build.info").writeText("Branch!STRING:0|Product!STRING:0\nus|wow\nus|\n")
        assertTrue(BattleNetInstall.sharedRoot(dir))
        java.io.File(dir, ".build.info").writeText("Branch!STRING:0|Product!STRING:0\nus|wow\neu|wow\n")
        assertEquals(false, BattleNetInstall.sharedRoot(dir))
        dir.deleteRecursively()
    }

    @Test fun anUpdateNamedByTheRequestNeedsTheInstalledBranchEvenWithoutABuildInfo() {
        val dir = java.nio.file.Files.createTempDirectory("upd").toFile()
        val fresh = CatalogItem(Store.BATTLENET, "wow", "World of Warcraft", null)
        assertEquals(false, BattleNetDownload.needsInstalledBranch(fresh, dir, false))
        val update = BattleNetInstall.updateItem(InstalledStoreGame(StoreGameSidecar(Store.BATTLENET, "wow", "World of Warcraft", "Wow.exe"), dir), "wow_enus")
        assertTrue(BattleNetDownload.needsInstalledBranch(update, dir, false))
        assertTrue(BattleNetDownload.needsInstalledBranch(fresh, dir, true))
        java.io.File(dir, ".build.info").writeText("x")
        assertTrue(BattleNetDownload.needsInstalledBranch(fresh, dir, false))
        dir.deleteRecursively()
    }

    @Test fun anUpdateQueuedAgainstOurRecordStaysAnEngineUpdate() {
        val dir = java.nio.file.Files.createTempDirectory("eng").toFile()
        val agent = StoreGameSidecar(Store.BATTLENET, "wow", "World of Warcraft", "")
        assertEquals(false, BattleNetInstall.isEngineUpdate(BattleNetInstall.updateItem(InstalledStoreGame(agent, dir), "wow_enus")))
        val ours = agent.copy(exe = "Wow.exe", extra = mapOf(BattleNetDownload.PRODUCT to "wow"))
        // The marker comes from the entry the update started from, not from what the folder holds when it is queued.
        assertTrue(BattleNetInstall.isEngineUpdate(BattleNetInstall.updateItem(InstalledStoreGame(ours, dir), "wow_enus")))
        dir.deleteRecursively()
    }

    @Test fun anotherGamesRecordIsNotSwitchedToUpdating() {
        val dir = java.nio.file.Files.createTempDirectory("rec").toFile()
        StoreGameSidecar(Store.BATTLENET, "wow", "World of Warcraft", "Wow.exe").write(dir)
        assertEquals(false, com.droiddeck.launcher.stores.StoreInstalls.markUpdatingChecked(dir) { it.id == "s2" })
        assertTrue(StoreGameSidecar.read(dir)!!.isInstalled)
        assertTrue(com.droiddeck.launcher.stores.StoreInstalls.markUpdatingChecked(dir) { it.id == "wow" })
        assertEquals(StoreGameSidecar.STATE_UPDATING, StoreGameSidecar.read(dir)!!.state)
        dir.deleteRecursively()
    }

    @Test fun theInstalledLanguageIsReadFromTheActiveRowsTags() {
        val table = "Branch!STRING:0|Active!DEC:1|Tags!STRING:0\neu|0|Windows x86_64 EU? enUS speech?\neu|1|Windows x86_64 EU? deDE speech?:Windows x86_64 EU? deDE text?\n"
        assertEquals("deDE", BattleNetInstall.localeOf(table))
        assertNull(BattleNetInstall.localeOf("Branch!STRING:0|Active!DEC:1\neu|1\n"))
    }

    @Test fun aWowForeverEntitlementIsNotAlsoRetail() {
        val codes = BattleNetLibrary.titles(listOf("World of Warcraft: Forever")).map { it.code }
        assertEquals(listOf("WoWF"), codes)
    }

    @Test fun theInstalledBranchIsReadWithoutAValidBuildKey() {
        assertEquals("eu", BattleNetInstall.branchOf("Branch!STRING:0|Active!DEC:1|Build Key!HEX:16\neu|1|nothex\n"))
        assertNull(BattleNetInstall.branchOf("Active!DEC:1\n1\n"))
    }

    @Test fun anInstallOfARootWithTwoProductsStaysWithTheAgent() {
        val dir = java.nio.file.Files.createTempDirectory("wow").toFile()
        java.io.File(dir, ".build.info").writeText("Branch!STRING:0|Active!DEC:1|Build Key!HEX:16|Product!STRING:0\nus|1|a|wow\nus|1|b|wow_classic\n")
        assertTrue(BattleNetInstall.sharedRoot(dir))
        java.io.File(dir, ".build.info").writeText("Branch!STRING:0|Active!DEC:1|Build Key!HEX:16|Product!STRING:0\nus|1|a|hsb\n")
        assertEquals(false, BattleNetInstall.sharedRoot(dir))
        dir.deleteRecursively()
    }

    @Test fun accountPagesAreMatchedToInstallableTitles() {
        val body = """{"gameAccounts":[{"localizedGameName":"StarCraft II","gameAccountStatus":"Good"},{"localizedGameName":"Overwatch®"},
            {"localizedGameName":"World of Warcraft®"}],"classicGames":[{"localizedGameName":"Diablo III"}]}"""
        val codes = BattleNetLibrary.titles(body).map { it.code }.toSet()
        assertTrue("S2" in codes)
        assertTrue("Pro" in codes)
        assertTrue("WoW" in codes)
        assertTrue("D3" in codes)
        assertTrue("S1" !in codes)
    }
}
