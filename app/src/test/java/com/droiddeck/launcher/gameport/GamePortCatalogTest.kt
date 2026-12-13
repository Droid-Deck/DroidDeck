package com.droiddeck.launcher.gameport

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class GamePortCatalogTest {
    private val json = """{"v":1,"apps":[
        {"appid":438100,"name":"VRChat","type":"game","vrMode":"supported","android":"ready","installable":true,
         "developer":["VRChat Inc."],"release":"2017-02-01","reviewPercent":73,"controller":"full","installBytes":373331779,"downloadBytes":373000000},
        {"appid":617830,"name":"SUPERHOT VR","vrMode":"only","android":"ready","installable":true},
        {"appid":1,"name":"Soon","vrMode":"none","android":"unreleased","installable":false},
        {"appid":0,"name":"No id"},{"appid":5,"name":" "}]}"""

    @Test
    fun readsGamesAndSkipsEntriesWithoutIdOrName() {
        val games = GamePortCatalog.parse(json)
        assertEquals(listOf(438100, 617830, 1), games.map { it.appId })
        val chat = games.first()
        assertEquals("VRChat Inc.", chat.developer)
        assertEquals(73, chat.reviewPercent)
        assertEquals("full", chat.controller)
        assertEquals("https://store.steampowered.com/app/438100", chat.store)
    }

    @Test
    fun vrModeDecidesWhetherAHandheldCanPlayIt() {
        val (supported, only, flat) = GamePortCatalog.parse(json)
        assertTrue(supported.flat && supported.vr)
        assertFalse(only.flat)
        assertTrue(flat.flat && !flat.vr)
        assertFalse(flat.ready)
    }

    @Test
    fun anUpdateIsOfferedOnlyForAnInstallWithARecordedBuild() {
        assertTrue(GamePortState.updateAvailable("2026-10-01", "2026-11-02"))
        assertFalse(GamePortState.updateAvailable("2026-11-02", "2026-11-02"))
        assertFalse(GamePortState.updateAvailable(null, "2026-11-02"))
        assertFalse(GamePortState.updateAvailable("2026-10-01", ""))
    }
}
