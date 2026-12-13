package com.droiddeck.launcher.stores.battlenet

import com.droiddeck.launcher.runtime.BattleNet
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
