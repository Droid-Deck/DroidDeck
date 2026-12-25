package com.droiddeck.launcher.stores.ea

import com.droiddeck.launcher.stores.CatalogItem
import com.droiddeck.launcher.stores.CloudSaves
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreGameSidecar
import com.droiddeck.launcher.stores.StoreLaunch
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.File
import java.nio.file.Files
import java.time.LocalDate

@RunWith(RobolectricTestRunner::class)
class EaTest {
    private val wine = EaOoa.Hardware(
        boardManufacturer = "Wine", boardSerial = "None", biosManufacturer = "The Wine Project", biosSerial = "0",
        osInstallDate = "20240101000000.000000+000", osSerial = "12345-OEM", volumeSerial = "43000000",
        gpuPnpId = "PCI\\VEN_5143&DEV_0001&SUBSYS_00000000&REV_00\\0&DEADBEEF&0&DEAD",
        cpuVendor = "GenuineIntel", cpuEdx = "BFEBFBFF", cpuEax = "000906EA", cpuEcx = "7ffafbbf", brand = "FEX CPU", hostname = "myhost",
    )

    @Test fun machineHashFollowsTheActivationVersion() {
        assertEquals("01804062be939efcd4462c65de292af3a56359b5", EaOoa.machineHash(wine, 4))
        assertEquals("41fa9c614390c5a82534becd338b798197cc5b", EaOoa.machineHash(wine, 3))
    }

    @Test fun launchCodeAndSessionKeyMatchTheProtocol() {
        assertEquals(1196115787L, EaCrypto.rtpCode(LocalDate.of(2026, 11, 7)))
        assertEquals("f057eb86a0bf8c57537b1aa6b98c6495", EaCrypto.hex(EaCrypto.lsxKey(0x6162)))
        assertEquals(EaCrypto.hex(EaCrypto.LSX_DEFAULT_KEY), EaCrypto.hex(EaCrypto.lsxKey(0)))
        val answer = EaCrypto.challengeAnswer("abc")
        assertEquals("abc", String(EaCrypto.ecbDecrypt(EaCrypto.unhex(answer), EaCrypto.LSX_DEFAULT_KEY)))
        assertEquals((answer[0].code shl 8) or answer[1].code, EaCrypto.challengeSeed("3", answer))
        assertNull(EaCrypto.challengeSeed("9", answer))
    }

    @Test fun onlyTokenRejectionsAreRetried() {
        val rejected = EaReply(409, "<error code=\"VALIDATION_FAILED\"><failure cause=\"AUTHENTICATION_FAILED\" field=\"ea_eadmtoken\"/></error>".toByteArray(), emptyMap())
        val notEntitled = EaReply(409, "<error code=\"VALIDATION_FAILED\"><failure cause=\"NOT_ENTITLED\" field=\"userId\" value=\"1\"/></error>".toByteArray(), emptyMap())
        var authCalls = 0
        val success = EaReply(200, ByteArray(0), emptyMap())
        val result = EaOoa.retryTokenRejected {
            authCalls++
            if (authCalls == 1) rejected else success
        }
        assertEquals(2, authCalls)
        assertEquals(200, result.status)

        var entitlementCalls = 0
        val refused = EaOoa.retryTokenRejected {
            entitlementCalls++
            notEntitled
        }
        assertEquals(1, entitlementCalls)
        assertEquals(409, refused.status)

        val otherAuthFailure = EaReply(409, "<error code=\"VALIDATION_FAILED\"><failure cause=\"AUTHENTICATION_FAILED\" field=\"machineHash\"/></error>".toByteArray(), emptyMap())
        var otherAuthCalls = 0
        val otherRefused = EaOoa.retryTokenRejected {
            otherAuthCalls++
            otherAuthFailure
        }
        assertEquals(1, otherAuthCalls)
        assertEquals(409, otherRefused.status)

        var failedCalls = 0
        EaOoa.retryTokenRejected {
            failedCalls++
            rejected
        }
        assertEquals(4, failedCalls)
    }

    @Test fun licenceRoundTripsThroughTheFileFormat() {
        val xml = "<?xml version=\"1.0\"?><License xmlns=\"http://ea.com/license\"><CipherKey>k</CipherKey><MachineHash>h</MachineHash>" +
            "<ContentId>1234</ContentId><UserId>9</UserId><GameToken>tok</GameToken><GrantTime>g</GrantTime><StartTime>s</StartTime><Nonce>n</Nonce></License>"
        val l = EaOoa.parseLicense(xml, "c2ln")
        assertEquals("tok", l.gameToken)
        assertEquals("1234", l.contentId)
        val blob = EaOoa.licenseBlob(l, encoded = true)
        assertEquals("c2ln", String(blob.copyOfRange(0, 4)))
        assertEquals(0, blob[64].toInt())
        val back = String(EaCrypto.licenseDecrypt(blob.copyOfRange(65, blob.size)))
        assertTrue(back.contains("<GameToken>tok</GameToken>"))
        assertEquals("sig", String(EaOoa.licenseBlob(l, encoded = false).copyOfRange(0, 3)))
    }

    @Test fun readsTheVersionOfTheActivationLibrary() {
        val pe = ByteArray(64)
        val fixed = byteArrayOf(0xBD.toByte(), 0x04, 0xEF.toByte(), 0xFE.toByte(), 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 7, 0, 4, 0, 0, 0, 6, 0)
        System.arraycopy(fixed, 0, pe, 10, fixed.size)
        assertEquals(Triple(4, 7, 6), EaOoa.productVersion(pe))
    }

    @Test fun manifestNamesTheLauncherAndTouchup() {
        val xml = """<?xml version="1.0" encoding="utf-8"?>
            <DiPManifest version="4.0">
              <buildMetaData><gameVersion version="1.0.64.43203"/></buildMetaData>
              <runtime>
                <launcher uid="trial"><filePath>[HKEY_LOCAL_MACHINE\SOFTWARE\EA Games\Game\Install Dir]trial.exe</filePath><trial>true</trial></launcher>
                <launcher uid="main"><filePath>[HKEY_LOCAL_MACHINE\SOFTWARE\EA Games\Game\Install Dir]bin\Game.exe</filePath><parameters>-dx12</parameters><trial>false</trial></launcher>
              </runtime>
              <touchup><filePath>/__Installer/Touchup.exe</filePath><parameters>-locale {locale} -installPath "{installLocation}"</parameters></touchup>
            </DiPManifest>"""
        val m = EaManifest.parse(xml)
        assertEquals("1.0.64.43203", m.version)
        assertEquals("bin/Game.exe", EaPaths.relative(m.launcher()!!.path))
        assertEquals("-dx12", m.launcher()!!.parameters)
        assertEquals("/__Installer/Touchup.exe", m.touchupPath)
        val r = EaPaths.registered(m.launcher()!!.path)!!
        assertEquals("HKEY_LOCAL_MACHINE\\SOFTWARE\\EA Games\\Game", r.key)
        assertEquals("Install Dir", r.value)
        val utf16 = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + "<DiPManifest><buildMetaData><gameVersion version=\"1.0\"/></buildMetaData></DiPManifest>".toByteArray(Charsets.UTF_16LE)
        assertEquals("1.0", EaManifest.parse(EaManifest.decode(utf16)).version)
    }

    @Test fun findsFilesWhateverTheirCase() {
        val dir = Files.createTempDirectory("ea").toFile()
        File(dir, "Bin").mkdirs()
        File(dir, "Bin/GAME.exe").writeText("x")
        assertEquals("Bin/GAME.exe", EaPaths.relativeOnDisk(dir, "bin/game.exe"))
        assertNull(EaPaths.relativeOnDisk(dir, "bin/other.exe"))
        assertEquals(listOf("-a", "two words", "-c"), EaPaths.splitArgs("-a \"two words\"  -c"))
        dir.deleteRecursively()
    }

    private object LsxAccount : EaLsx.Account {
        override val userId = "1000000000042"
        override val personaId = "1000000000043"
        override val persona = "Player"
        override fun authCode(clientId: String, scope: String?) = "code"
        override fun license(contentId: String, requestTicket: String, ticketEngine: String) = "licence"
        override fun entitlements(group: String) = emptyList<Map<String, String>>()
        override fun token() = "token"
    }

    private fun lsx(body: String) = EaLsx.parse("<LSX><Request recipient=\"EbisuSDK\" id=\"5\">$body</Request></LSX>")!!

    @Test fun theGamesSecondSessionGetsTheProfileButNoSecrets() {
        EaLsx.account = LsxAccount
        try {
            val sdk = EaLsx.Session(java.net.Socket(), java.io.ByteArrayOutputStream(), false, unverifiable = true).apply { claimed = true }
            val profile = EaLsx.answer(sdk, lsx("<GetProfile index=\"0\"/>"))!!
            assertTrue(profile, profile.contains("UserId=\"1000000000042\""))
            assertTrue(profile, profile.contains("PersonaId=\"1000000000043\""))
            assertTrue(profile, profile.contains("Persona=\"Player\""))
            assertTrue(EaLsx.answer(sdk, lsx("<GetPresence/>"))!!.contains("UserId=\"1000000000042\""))
            assertEquals("<AuthToken value=\"\"/>", EaLsx.answer(sdk, lsx("<GetAuthToken/>")))
            assertEquals("<AuthCode value=\"invalid\"/>", EaLsx.answer(sdk, lsx("<GetAuthCode ClientId=\"x\"/>")))

            val stranger = EaLsx.Session(java.net.Socket(), java.io.ByteArrayOutputStream(), false, unverifiable = true)
            assertTrue(EaLsx.answer(stranger, lsx("<GetProfile index=\"0\"/>"))!!.contains("UserId=\"\""))
        } finally {
            EaLsx.account = null
        }
    }

    @Test fun getSettingsAnswersWithTheSdksSettingsType() {
        val session = EaLsx.Session(java.net.Socket(), java.io.ByteArrayOutputStream(), false)
        assertEquals(
            "<GetSettingsResponse IsIGOAvailable=\"false\" IsIGOEnabled=\"false\" IsTelemetryEnabled=\"false\" IsManualOffline=\"false\"/>",
            EaLsx.answer(session, lsx("<GetSettings/>")),
        )
    }

    @Test fun lsxRequestsAreParsed() {
        val m = EaLsx.parse("<LSX><Request recipient=\"EbisuSDK\" id=\"4\"><GetSetting SettingId=\"ENVIRONMENT\" version=\"\"/></Request></LSX>")!!
        assertEquals("GetSetting", m.name)
        assertEquals("4", m.id)
        assertEquals("ENVIRONMENT", m.attrs["SettingId"])
        val c = EaLsx.parse("<LSX><Request recipient=\"EALS\" id=\"1\"><ChallengeResponse response=\"ab\" key=\"k\" version=\"3\"><ContentId>1</ContentId><Title>Game</Title></ChallengeResponse></Request></LSX>")!!
        assertEquals(listOf("ContentId" to "1", "Title" to "Game"), c.children)
        assertNull(EaLsx.parse("<LSX><Event sender=\"x\"><Challenge/></Event></LSX>"))
    }

    @Test fun socketOwnerIsReadFromTheProcTable() {
        val rows = listOf(
            "  sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode",
            "   0: 0100007F:C350 0100007F:0C90 01 00000000:00000000 00:00000000 00000000 10234        0 1 1 0",
        )
        assertEquals(10234, EaLsx.owner(rows, 0xC350))
        assertNull(EaLsx.owner(rows, 1234))
        assertNull(EaLsx.owner(emptyList(), 0xC350))
    }

    @Test fun rapidConnectionsNeverPassTheClientCap() {
        fun session() = EaLsx.Session(java.net.Socket(), java.io.ByteArrayOutputStream(), false)
        EaLsx.sessions.clear()
        val first = (1..8).map { session().also { s -> assertTrue(EaLsx.admit(s)) } }
        first[0].claimed = true
        repeat(20) { assertTrue(EaLsx.admit(session())) }
        assertEquals(8, EaLsx.sessions.count { !it.evicted })
        assertFalse(first[0].evicted)
        EaLsx.sessions.forEach { it.trusted = true }
        assertFalse(EaLsx.admit(session()))
        EaLsx.sessions.clear()
    }

    @Test fun anEvictedSessionCannotBecomeTrusted() {
        val s = EaLsx.Session(java.net.Socket(), java.io.ByteArrayOutputStream(), true)
        s.evicted = true
        EaLsx.promote(s, true)
        assertFalse(s.trusted)
        val ok = EaLsx.Session(java.net.Socket(), java.io.ByteArrayOutputStream(), true)
        EaLsx.promote(ok, true)
        assertTrue(ok.trusted)
        EaLsx.stop()
    }

    @Test fun aPeerAndroidCannotNameIsTrustedOnlyForTheClaimedGame() {
        val hidden = EaLsx.Session(java.net.Socket(), java.io.ByteArrayOutputStream(), false, unverifiable = true)
        assertFalse(hidden.mayTrust)
        hidden.claimed = true
        assertTrue(hidden.mayTrust)
        val other = EaLsx.Session(java.net.Socket(), java.io.ByteArrayOutputStream(), false)
        other.claimed = true
        assertFalse(other.mayTrust)
    }

    @Test fun aSessionFromAnOlderLaunchCannotBecomeTrusted() {
        val old = EaLsx.Session(java.net.Socket(), java.io.ByteArrayOutputStream(), true)
        EaLsx.generation++
        EaLsx.promote(old, true)
        assertFalse(old.trusted)
        EaLsx.stop()
    }

    @Test fun lateExitDoesNotStopANewerLaunch() {
        val game = EaLsx.Game("Origin.OFR.2", "2", "Two", "1", "en_US", null, 0)
        EaLsx.game = game
        EaLsx.stop("Origin.OFR.1")
        assertEquals(game, EaLsx.game)
        EaLsx.stop("Origin.OFR.2")
        assertNull(EaLsx.game)
    }

    @Test fun redirectCarriesTheCode() {
        assertEquals("QUOX", EaAuth.redirectValue("qrc:///html/login_successful.html?code=QUOX&state=1", "code"))
        assertEquals("tok", EaAuth.redirectValue("qrc:/html/login_successful.html#access_token=tok&token_type=Bearer", "access_token"))
        assertNull(EaAuth.redirectValue("https://signin.ea.com/p/x", "code"))
    }

    @Test fun pcSignIsSigned() {
        val sign = EaAuth.pcSign("ab12", java.util.Date(0), "v1")
        val (payload, signature) = sign.split('.')
        val json = JSONObject(String(java.util.Base64.getUrlDecoder().decode(payload)))
        assertEquals("v1", json.getString("sv"))
        assertEquals("1970-01-01 00:00:00:000", json.getString("ts"))
        assertEquals(EaCrypto.base64Url(EaCrypto.hmacSha256("ISa3dpGOc8wW7Adn4auACSQmaccrOyR2".toByteArray(), payload.toByteArray())), signature)
    }

    @Test fun libraryKeepsOneEntryPerGame() {
        fun owned(id: String, slug: String, base: String = "", type: String = "BASE_GAME", trial: Boolean = false) =
            EaApi.OwnedProduct(id, "p$id", "Game $id", slug, base, type, true, trial, emptyList())
        fun offer(id: String, type: String = "FullGame") = EaApi.Offer(id, "c$id", "", type, true, "", "", "", "", "", "1.0", "", emptyList())
        val list = listOf(owned("1", "game"), owned("2", "game-deluxe", base = "game"), owned("3", "other"), owned("4", "trial", trial = true), owned("5", "dlc", type = "EXTRA_CONTENT"))
        val picked = EaLibrary.pick(list, list.associate { it.offerId to offer(it.offerId) })
        assertEquals(listOf("1", "3"), picked.map { it.first.offerId })
    }

    @Test fun anOwnedProductWithoutAnActiveGameDownloadIsLeftOut() {
        fun row(id: String, type: String, tag: String = type, status: String = "ACTIVE") =
            JSONObject().put("productId", id).put("entitlementType", type).put("entitlementTag", tag).put("status", status)
        val rows = listOf(
            row("DR:106479900", "DEFAULT", "VALIDATED_ONLINE_ACCESS"),
            row("DR:231813200", "ORIGIN_DOWNLOAD", status = "DISABLED"),
            row("Origin.OFR.50.0003426", "ONLINE_ACCESS"),
            row("Origin.OFR.50.0003426", "ORIGIN_DOWNLOAD"),
            row("Origin.OFR.50.0005237", "ORIGIN_DOWNLOAD"),
        )
        assertEquals(setOf("DR:106479900", "DR:231813200"), EaLibrary.withoutGameDownload(rows).keys)
        assertTrue(EaLibrary.withoutGameDownload(emptyList()).isEmpty())
    }

    @Test fun theStorePageNamesEachGameWithItsPrice() {
        val game = { slug: String, title: String, date: String, price: String, sale: String, off: Int, free: Boolean ->
            """{"slug":"$slug","title":"$title
","isFreeToPlay":$free,"franchiseSlug":"f","tier":"Tier1","releaseDate":"$date",
              "packArt":{"ar16X9":"https://img/$slug-wide","ar2X3":"https://img/$slug-tall"},"genres":[{"name":"RPG"}],
              "price":{"displayTotal":"$price","displayTotalWithDiscount":"$sale","discountPercentage":$off,"currency":"USD"}}"""
        }
        val html = """<html><script id="__NEXT_DATA__" type="application/json">{"props":{"pageProps":{"totalItems":40,"games":[""" +
            game("ultima-7", "Ultima VII", "2026-11-05T18:00:00.000Z", "$4.99", "$2.49", 50, false) + "," +
            game("redsec", "REDSEC", "2025-10-28T15:00:00.000Z", "$0.00", "$0.00", 0, true) + "," +
            game("future", "Future", "2027-03-01T00:00:00.000Z", "$69.99", "$69.99", 0, false) + "]}}}</script></html>"
        val (items, total) = EaStore.parsePage(html, "USD")
        assertEquals("", EaStore.parsePage(html, "EUR").first.first().finalPrice)
        assertEquals(40, total)
        val ultima = items.first()
        assertEquals("Ultima VII", ultima.title)
        assertEquals("$2.49", ultima.finalPrice)
        assertEquals("$4.99", ultima.originalPrice)
        assertEquals(50, ultima.discountPercent)
        assertEquals("https://www.ea.com/games/f/ultima-7", ultima.storeUrl)
        assertTrue(items[1].isFree)
        val shelves = EaStore.shelves(items, java.time.Instant.parse("2026-11-12T00:00:00Z"))
        assertEquals(listOf("Ultima VII", "REDSEC"), shelves.whatsNew.map { it.title })
        assertEquals(listOf("Ultima VII"), shelves.deals.map { it.title })
        assertEquals(listOf("REDSEC"), shelves.free.map { it.title })
        val owned = CatalogItem(Store.EA, "Origin.OFR.1", "Ultima™ VII", null, owned = true, extra = mapOf("slug" to "other"))
        val marked = com.droiddeck.launcher.stores.StoreFront.markOwned(shelves, listOf(owned), EaStore::sameGame)
        assertEquals("Origin.OFR.1", marked.deals.single().id)
        assertEquals("https://img/ultima-7-wide", marked.deals.single().imageUrl)
        assertEquals("https://www.ea.com/games/f/ultima-7", marked.deals.single().storeUrl)
        val bf = CatalogItem(Store.EA, "Origin.OFR.50.0005511", "Battlefield™", null, owned = true, extra = mapOf("slug" to "glacier", "productName" to "Battlefield™ 6"))
        assertTrue(EaStore.sameGame(CatalogItem(Store.EA, "ea-store:battlefield-6", "Battlefield™ 6", null, extra = mapOf("slug" to "battlefield-6")), bf))
        assertFalse(EaStore.sameGame(CatalogItem(Store.EA, "ea-store:bf-2042", "Battlefield™ 2042", null), bf))
    }

    @Test fun cachedStoreCatalogEnrichesOwnedEaLibraryItems() {
        val app = RuntimeEnvironment.getApplication()
        val catalogJson = JSONObject()
            .put("new", JSONArray().put("ea-store:jedi-fallen-order"))
            .put("deals", JSONArray())
            .put("free", JSONArray())
            .put("trending", JSONArray().put("ea-store:jedi-fallen-order"))
            .put("art", JSONArray())
            .put(
                "items",
                JSONArray().put(
                    JSONObject()
                        .put("id", "ea-store:jedi-fallen-order")
                        .put("title", "STAR WARS Jedi: Fallen Order™")
                        .put("url", "https://www.ea.com/games/star-wars/jedi-fallen-order")
                        .put("extra", JSONObject().put("slug", "star-wars-jedi-fallen-order")),
                ),
            )
            .toString()
        try {
            EaPrefs.get(app).edit().putString("store_front_catalog", catalogJson).commit()
            val game = EaGame("Origin.OFR.50.0002", "c2", "STAR WARS Jedi: Fallen Order", "star-wars-jedi-fallen-order")
            val item = EaLibrary.toCatalogItem(app, game)
            assertEquals("https://www.ea.com/games/star-wars/jedi-fallen-order", item.storeUrl)
            assertEquals("https://www.ea.com/games/star-wars/jedi-fallen-order", EaStore.resolveStoreUrl(app, item.copy(storeUrl = EaLibrary.STORE_URL)))
        } finally {
            EaPrefs.get(app).edit().remove("store_front_catalog").commit()
        }
    }

    @Test fun expiredCatalogRefreshesOnResolveStoreUrlMissWhileFreshCatalogDoesNot() {
        val app = RuntimeEnvironment.getApplication()
        val key = "test_ea_resolve_refresh"
        val oldCatalogJson = JSONObject()
            .put("new", JSONArray().put("ea-store:old-game"))
            .put("deals", JSONArray())
            .put("free", JSONArray())
            .put("trending", JSONArray().put("ea-store:old-game"))
            .put("art", JSONArray())
            .put(
                "items",
                JSONArray().put(
                    JSONObject()
                        .put("id", "ea-store:old-game")
                        .put("title", "Old Game")
                        .put("url", "https://www.ea.com/games/old-game")
                        .put("extra", JSONObject().put("slug", "old-game")),
                ),
            )
            .toString()
        val newItem = CatalogItem(
            Store.EA, "ea-store:new-game", "New Game", null,
            storeUrl = "https://www.ea.com/games/franchise/new-game",
            extra = mapOf("slug" to "new-game"),
        )
        val missingOwned = CatalogItem(
            Store.EA, "Origin.OFR.NEW", "New Game", null, owned = true,
            storeUrl = EaLibrary.STORE_URL, extra = mapOf("slug" to "new-game"),
        )
        try {
            var fetches = 0
            EaPrefs.get(app).edit()
                .putString(key, oldCatalogJson)
                .putLong("${key}_at", System.currentTimeMillis())
                .commit()
            val freshFront = com.droiddeck.launcher.stores.StoreFront(
                Store.EA, { EaPrefs.get(app) },
                { fetches++; com.droiddeck.launcher.stores.StoreFront.Catalog(com.droiddeck.launcher.stores.StoreShelves(whatsNew = listOf(newItem)), listOf(newItem)) },
                key = key,
            )
            assertNull(EaStore.resolveStoreUrl(app, missingOwned, freshFront, probe = { false }))
            assertEquals(0, fetches)

            EaPrefs.get(app).edit()
                .putString(key, oldCatalogJson)
                .putLong("${key}_at", System.currentTimeMillis() - 4 * 60 * 60 * 1000L)
                .commit()
            val expiredFront = com.droiddeck.launcher.stores.StoreFront(
                Store.EA, { EaPrefs.get(app) },
                { fetches++; com.droiddeck.launcher.stores.StoreFront.Catalog(com.droiddeck.launcher.stores.StoreShelves(whatsNew = listOf(newItem)), listOf(newItem)) },
                key = key,
            )
            assertEquals("https://www.ea.com/games/franchise/new-game", EaStore.resolveStoreUrl(app, missingOwned, expiredFront, probe = { false }))
            assertEquals(1, fetches)
        } finally {
            EaPrefs.get(app).edit().remove(key).remove("${key}_at").remove("product_url_new-game").commit()
        }
    }

    @Test fun commerceProductProbeResolvesCachesAndHandlesFallbacksAndErrors() {
        val app = RuntimeEnvironment.getApplication()
        val key = "test_ea_commerce_probe"
        val emptyFront = com.droiddeck.launcher.stores.StoreFront(
            Store.EA, { EaPrefs.get(app) },
            { com.droiddeck.launcher.stores.StoreFront.Catalog(com.droiddeck.launcher.stores.StoreShelves(), emptyList()) },
            key = key,
        )
        val prefKeys = listOf(
            key, "${key}_at",
            "product_url_steamworld-dig",
            "product_url_plants-vs-zombies",
            "product_url_medal-of-honor-pacific-assault",
            "product_url_edition-only-slug",
            "product_url_base-game-slug",
            "product_url_delisted-game",
            "product_url_flaky-game",
        )
        try {
            // 1. Owned EA titles absent from www.ea.com/games/library/pc-download resolve via store.ea.com and cache synchronously for toCatalogItem
            for (slug in listOf("steamworld-dig", "plants-vs-zombies", "medal-of-honor-pacific-assault")) {
                var probes = 0
                val game = EaGame("Origin.OFR.$slug", "c", slug, slug)
                val item = EaLibrary.toCatalogItem(app, game)
                assertEquals(EaLibrary.STORE_URL, item.storeUrl)
                val resolved = EaStore.resolveStoreUrl(app, item, emptyFront, probe = { url ->
                    probes++
                    url == "${EaStore.COMMERCE_PRODUCT}$slug"
                })
                assertEquals("${EaStore.COMMERCE_PRODUCT}$slug", resolved)
                assertEquals(1, probes)
                // Cached in EaPrefs: subsequent toCatalogItem and resolveStoreUrl hit cache without probing
                assertEquals("${EaStore.COMMERCE_PRODUCT}$slug", EaLibrary.toCatalogItem(app, game).storeUrl)
                assertEquals("${EaStore.COMMERCE_PRODUCT}$slug", EaStore.resolveStoreUrl(app, item, emptyFront, probe = { probes++; false }))
                assertEquals(1, probes)
            }

            // 2. Edition slug 404 falls back to baseSlug 200
            val editionGame = EaGame("Origin.OFR.ED", "c", "Edition Game", "edition-only-slug", baseSlug = "base-game-slug")
            assertEquals(editionGame, EaGame.fromJson(editionGame.toJson()))
            val editionItem = EaLibrary.toCatalogItem(app, editionGame)
            val probedUrls = ArrayList<String>()
            val editionResolved = EaStore.resolveStoreUrl(app, editionItem, emptyFront, probe = { url ->
                probedUrls += url
                url.endsWith("/base-game-slug")
            })
            assertEquals("${EaStore.COMMERCE_PRODUCT}base-game-slug", editionResolved)
            assertEquals(
                listOf("${EaStore.COMMERCE_PRODUCT}edition-only-slug", "${EaStore.COMMERCE_PRODUCT}base-game-slug"),
                probedUrls,
            )

            // 3. Delisted 404 is negatively cached within TTL (returns null without re-probing)
            var delistedProbes = 0
            val delistedItem = CatalogItem(Store.EA, "Origin.OFR.DEL", "Delisted", null, storeUrl = EaLibrary.STORE_URL, extra = mapOf("slug" to "delisted-game"))
            val t0 = 1_700_000_000_000L
            assertNull(EaStore.resolveStoreUrl(app, delistedItem, emptyFront, probe = { delistedProbes++; false }, now = { t0 }))
            assertEquals(1, delistedProbes)
            assertNull(EaStore.resolveStoreUrl(app, delistedItem, emptyFront, probe = { delistedProbes++; true }, now = { t0 + 60_000L }))
            assertEquals(1, delistedProbes)

            // 4. Transient network failure or non-product 200 redirect (null) is NOT negatively cached so next call retries and succeeds
            assertNull(EaStore.classifyProbeResponse(200, java.net.URL("https://captive.example/login")))
            assertNull(EaStore.classifyProbeResponse(200, java.net.URL("https://www.ea.com/login")))
            assertEquals(true, EaStore.classifyProbeResponse(200, java.net.URL("https://store.ea.com/commerce/app/products/flaky-game")))
            assertEquals(false, EaStore.classifyProbeResponse(404, java.net.URL("https://store.ea.com/commerce/app/products/flaky-game")))
            var flakyProbes = 0
            val flakyItem = CatalogItem(Store.EA, "Origin.OFR.FLAKY", "Flaky", null, storeUrl = EaLibrary.STORE_URL, extra = mapOf("slug" to "flaky-game"))
            assertNull(EaStore.resolveStoreUrl(app, flakyItem, emptyFront, probe = {
                flakyProbes++
                EaStore.classifyProbeResponse(200, java.net.URL("https://captive.example/login"))
            }, now = { t0 }))
            assertEquals(1, flakyProbes)
            assertNull(EaPrefs.get(app).getString("product_url_flaky-game", null))
            assertEquals(
                "${EaStore.COMMERCE_PRODUCT}flaky-game",
                EaStore.resolveStoreUrl(app, flakyItem, emptyFront, probe = {
                    flakyProbes++
                    EaStore.classifyProbeResponse(200, java.net.URL("https://store.ea.com/commerce/app/products/flaky-game"))
                }, now = { t0 + 1_000L }),
            )
            assertEquals(2, flakyProbes)

            // 5. Invalid slugs are rejected before probing
            assertNull(EaStore.validSlug("../escape"))
            assertNull(EaStore.validSlug("-leading"))
            assertNull(EaStore.validSlug("has space"))
            assertEquals("steamworld-dig", EaStore.validSlug(" SteamWorld-Dig "))
        } finally {
            val edit = EaPrefs.get(app).edit()
            prefKeys.forEach { edit.remove(it) }
            edit.commit()
        }
    }

    @Test fun titlesMatchAcrossMarksAndAccentsButNeverWhenEmpty() {
        assertEquals("pokemon", com.droiddeck.launcher.stores.StoreFront.titleKey("Pokémon™"))
        assertEquals("ファイナル 7", com.droiddeck.launcher.stores.StoreFront.titleKey("ファイナル® 7"))
        val shelf = CatalogItem(Store.EA, "ea-store:a", "™", null)
        assertFalse(EaStore.sameGame(shelf, CatalogItem(Store.EA, "Origin.OFR.2", "®", null, owned = true)))
    }

    @Test fun ownedPageParses() {
        val page = JSONObject(
            """{"me":{"ownedGameProducts":{"next":"100","items":[{"originOfferId":"Origin.OFR.50.0001","product":{"id":"x","name":"N","downloadable":true,"gameSlug":"titanfall-2",
              "baseItem":{"title":"Titanfall 2","gameType":"BASE_GAME","baseGameSlug":null},"gameProductUser":{"ownershipMethods":["PURCHASE"]}}}]}}}""",
        )
        val (items, next) = EaApi.parseOwned(page)
        assertEquals("100", next)
        assertEquals("Titanfall 2", items.single().name)
        assertEquals("", items.single().baseSlug)
        val offers = EaApi.parseOffers(JSONObject("""{"legacyOffers":[{"offerId":"Origin.OFR.50.0001","contentId":"1035052","displayType":"FullGame","isDownloadable":true,
              "downloads":[{"downloadType":"LIVE","gameVersion":"2.0.11.0"}],"softwareLocales":["en_US","fr_FR"],"executeParameters":null}]}"""))
        assertEquals("2.0.11.0", offers.single().gameVersion)
        assertEquals("", offers.single().executeParameters)
        assertNotNull(EaApi.query("getPreloadedOwnedGames"))
    }

    @Test fun ownedGamesIncludeEpicCopiesTheEaAppInstallsButNotSteamCopies() {
        val variables = EaApi.ownedVariables("0")
        val storefronts = variables.getJSONArray("storefronts").let { a -> (0 until a.length()).map { a.getString(it) } }
        assertEquals(listOf("EA", "EPIC"), storefronts)
        assertEquals("0", variables.getString("next"))
        assertEquals("PC", variables.getJSONArray("platforms").getString(0))
    }

    @Test fun launcherReadsTheSessionFileOnce() {
        val text = StoreLaunch.launcherText(StoreGameSidecar(Store.EA, "Origin.OFR.1", "Game", exe = "bin/Game.exe", args = listOf("-dx12")))
        assertTrue(text.contains("for /f \"usebackq tokens=1,* delims==\" %%a in (\"%~dp0.droiddeck-ea-env\") do set \"%%a=%%b\""))
        assertTrue(text.contains("del \"%~dp0.droiddeck-ea-env\""))
        assertTrue(text.contains("start \"\" \"${StoreLaunch.EA_ORIGIN}\"\r\n\"%~dp0bin\\Game.exe\" -dx12 %*\r\n"))
        assertTrue(text.trimEnd().endsWith("taskkill /f /im Origin.exe >nul 2>&1"))
    }

    @Test fun environmentCarriesTheSession() {
        val account = EaAuth.Account("a", "r", 0, "1001", "2002", "Name", "EaId")
        val env = EaLaunch.environment("Origin.OFR.1", "1035052", "fr_FR", "generic", "jwt", "opaque", account, "session")
        assertEquals("generic", env["EAGenericAuthToken"])
        assertEquals("jwt", env["EAAccessTokenJWS"])
        assertEquals("3216", env["EALsxPort"])
        assertEquals("opaque", env["EALaunchUserAuthToken"])
        assertEquals("EaId", env["EALaunchEAID"])
        assertEquals("1035052", env["ContentId"])
        assertEquals("fr_FR", env["EAGameLocale"])
    }

    @Test fun activationCoreSitsBesideTheExe() {
        val dir = Files.createTempDirectory("ea").toFile()
        File(dir, "Binaries/Win32/Core").mkdirs()
        File(dir, "Binaries/Win32/Core/EACore.dll").writeText("x")
        val core = EaOoa.coreDir(dir, "Binaries/Win32/MassEffect3.exe")
        assertEquals(File(dir, "Binaries/Win32/Core").canonicalPath, core?.canonicalPath)
        assertTrue(EaOoa.legacyCore(core))
        assertNull(EaOoa.coreDir(dir, "Game.exe"))
        File(dir, "Core").mkdirs()
        assertEquals(File(dir, "Core").canonicalPath, EaOoa.coreDir(dir, "Game.exe")?.canonicalPath)
        dir.deleteRecursively()
    }

    @Test fun anIncompleteProbeIsNotHashed() {
        val empty = EaOoa.Hardware.fromJson(JSONObject())
        assertTrue(!empty.complete(0) && !empty.complete(4))
        val wmiOnly = EaOoa.Hardware.fromJson(JSONObject().put("boardManufacturer", "Intel Corporation").put("biosManufacturer", "The Wine Project")
            .put("osSerial", "00330").put("osInstallDate", "2026").put("hostname", "DROIDDECK"))
        assertTrue(wmiOnly.complete(0))
        assertTrue(!wmiOnly.complete(4))
        assertTrue(wine.complete(4))
        assertTrue(wine.complete(2))
        val noInstallDate = EaOoa.Hardware.fromJson(JSONObject().put("boardManufacturer", "Wine").put("biosManufacturer", "Wine").put("osSerial", "1")
            .put("volumeSerial", "43000000").put("cpuVendor", "GenuineIntel").put("cpuEdx", "BFEBFBFF").put("cpuEax", "000906EA").put("cpuEcx", "7ffafbbf"))
        assertTrue(!noInstallDate.complete(2))
        assertTrue(noInstallDate.complete(3) && noInstallDate.complete(4))
    }

    @Test fun legacyManifestNamesItsContentAndTitle() {
        val xml = """<game gameVersion="1.05.0.0" manifestVersion="2.1"><contentIDs><contentID>71073</contentID><contentID>71183</contentID></contentIDs>
            <metadata><localeInfo locale="ru_RU"><title>RU</title></localeInfo><localeInfo locale="en_US"><title>Mass Effect 3</title></localeInfo></metadata>
            <executable><filePath>/__Installer/touchup.exe</filePath><parameters>install -locale {locale}</parameters></executable></game>"""
        val m = EaManifest.parse(xml)
        assertEquals("1.05.0.0", m.version)
        assertEquals(listOf("71073", "71183"), m.contentIds)
        assertEquals("Mass Effect 3", m.title("en_US"))
        assertEquals("RU", m.title("ru_RU"))
        assertEquals("Mass Effect 3", m.title("de_DE"))
        assertEquals("/__Installer/touchup.exe", m.touchupPath)
    }

    @Test fun theLauncherComesFromTheFirstWantedOfferThatHasOne() {
        val offers = EaApi.parseOffers(JSONObject("""{"legacyOffers":[
            {"offerId":"DR:2","contentId":"22","executePathOverride":"[HKEY_LOCAL_MACHINE\\SOFTWARE\\EA\\Install Dir]two.exe","executeParameters":"-w"},
            {"offerId":"OFB-EAST:1","contentId":"11","executePathOverride":null}]}"""))
        val found = EaLaunch.launcher(listOf("OFB-EAST:1", "DR:2"), offers)
        assertTrue(found.getBoolean("ok"))
        assertEquals("[HKEY_LOCAL_MACHINE\\SOFTWARE\\EA\\Install Dir]two.exe", found.getString("path"))
        assertEquals("-w", found.getString("parameters"))
        assertEquals("22", found.getString("contentId"))
        assertEquals("DR:2", found.getString("offerId"))
        assertEquals("no-launcher", EaLaunch.launcher(listOf("OFB-EAST:1"), offers).getString("reason"))
        val both = EaApi.parseOffers(JSONObject("""{"legacyOffers":[
            {"offerId":"DR:2","contentId":"22","executePathOverride":"two.exe"},{"offerId":"DR:3","contentId":"33","executePathOverride":"three.exe"}]}"""))
        assertEquals("DR:3", EaLaunch.launcher(listOf("DR:3", "DR:2"), both).getString("offerId"))
    }

    @Test fun aNumericTrialFlagKeepsTheTrialExeOut() {
        val xml = """<DiPManifest version="4.0"><runtime>
            <launcher uid="1-2"><filePath>[HKEY_LOCAL_MACHINE\SOFTWARE\EA Games\Need for Speed Heat\Install Dir]NeedForSpeedHeatTrial.exe</filePath><parameters /><trial>1</trial></launcher>
            <launcher uid="2-2"><filePath>[HKEY_LOCAL_MACHINE\SOFTWARE\EA Games\Need for Speed Heat\Install Dir]NeedForSpeedHeat.exe</filePath><parameters /><trial>0</trial></launcher>
            </runtime></DiPManifest>"""
        assertTrue(EaManifest.parse(xml).launcher()!!.path.endsWith("NeedForSpeedHeat.exe"))
    }

    @Test fun aSyncRequestedWhileOneRunsIsNotLost() {
        val gate = SyncGate()
        assertTrue(gate.enter())
        assertTrue(!gate.enter())
        assertTrue(gate.leave())
        assertTrue(!gate.leave())
        assertTrue(gate.enter())
        assertTrue(!gate.leave())
    }

    @Test fun aRequestRacingTheRunnersExitIsPickedUpBySomeone() {
        repeat(200) {
            val gate = SyncGate()
            val runs = java.util.concurrent.atomic.AtomicInteger()
            assertTrue(gate.enter())
            val latch = java.util.concurrent.CountDownLatch(1)
            val requester = Thread { latch.await(); if (gate.enter()) { runs.incrementAndGet(); while (gate.leave()) runs.incrementAndGet() } }
            requester.start()
            latch.countDown()
            while (gate.leave()) runs.incrementAndGet()
            requester.join()
            assertTrue("the second request was dropped", runs.get() >= 1)
        }
    }

    @Test fun aSyncThatSnapshottedBeforeSignOutCannotWriteItsLibrary() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val game = EaGame("Origin.OFR.1", "1", "Old account game", "old")
        val (gen, _) = EaLibrary.snapshot(app)
        EaLibrary.reset(app)
        assertTrue(!EaLibrary.storeCache(app, listOf(game), gen))
        assertTrue(EaLibrary.cached(app).isEmpty())
        val (fresh, cache) = EaLibrary.snapshot(app)
        assertTrue(cache.isEmpty())
        assertTrue(EaLibrary.storeCache(app, listOf(game), fresh))
        assertEquals("Old account game", EaLibrary.cached(app).single().title)
        EaLibrary.reset(app)
    }

    @Test fun aRefreshFinishingAfterSignOutDoesNotRestoreTheSignIn() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        com.droiddeck.launcher.stores.StoreAccounts.write(app, Store.EA, JSONObject().put("access_token", "old").put("refresh_token", "r").put("user_id", "1"))
        assertTrue(EaAuth.storeRefreshed(app, "newer", 3600, "r2"))
        assertEquals("newer", EaAuth.load(app)?.accessToken)
        EaAuth.signOut(app)
        assertTrue(!EaAuth.storeRefreshed(app, "late", 3600, "r3"))
        assertNull(EaAuth.load(app))
    }

    private fun tokenServer(status: String, error: String = "invalid_grant"): java.net.ServerSocket {
        val server = java.net.ServerSocket(0)
        Thread {
            runCatching {
                server.accept().use { socket ->
                    val input = socket.getInputStream()
                    val head = StringBuilder()
                    while (!head.endsWith("\r\n\r\n")) head.append(input.read().takeIf { it >= 0 }?.toChar() ?: break)
                    val length = Regex("(?i)content-length: *(\\d+)").find(head)?.groupValues?.get(1)?.toInt() ?: 0
                    repeat(length) { input.read() }
                    val body = """{"error":"$error"}""".toByteArray()
                    socket.getOutputStream().apply {
                        write("HTTP/1.1 $status\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        write(body)
                        flush()
                    }
                }
            }
        }.apply { isDaemon = true; start() }
        return server
    }

    @Test fun aRejectedRefreshAsksForSignInWhileAnUnreachableOneKeepsTheSessionForARetry() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        val real = EaAuth.tokenUrl
        try {
            com.droiddeck.launcher.stores.StoreAccounts.write(app, Store.EA,
                JSONObject().put("access_token", "old").put("refresh_token", "r").put("expires_at", 1L).put("user_id", "1"))
            EaAuth.tokenUrl = "http://127.0.0.1:1/"
            assertNull(EaAuth.accessToken(app))
            assertTrue(CloudSaves.status(app, Store.EA, "x").signedIn)
            tokenServer("503 Service Unavailable", "temporarily_unavailable").use { server ->
                EaAuth.tokenUrl = "http://127.0.0.1:${server.localPort}/"
                assertNull(EaAuth.accessToken(app))
            }
            assertTrue(CloudSaves.status(app, Store.EA, "x").signedIn)
            tokenServer("400 Bad Request", "invalid_client").use { server ->
                EaAuth.tokenUrl = "http://127.0.0.1:${server.localPort}/"
                assertNull(EaAuth.accessToken(app))
            }
            assertTrue(CloudSaves.status(app, Store.EA, "x").signedIn)
            tokenServer("400 Bad Request").use { server ->
                EaAuth.tokenUrl = "http://127.0.0.1:${server.localPort}/"
                assertNull(EaAuth.accessToken(app))
            }
            assertFalse(CloudSaves.status(app, Store.EA, "x").signedIn)
            assertTrue(EaAuth.storeRefreshed(app, "new", 3600, "r2"))
            assertTrue(CloudSaves.status(app, Store.EA, "x").signedIn)
        } finally {
            EaAuth.tokenUrl = real
            EaAuth.signOut(app)
        }
    }

    private val heat = """<saveFileCriteria>
<include order="0">%Documents%/Need for Speed Heat/SaveGame/savegame/</include>
<include order="1">%Documents%/Need for Speed Heat/SaveGame/wraps/</include>
<include order="2">%Documents%/Need for Speed Heat/settings/PROFILEOPTIONS</include>
</saveFileCriteria>"""

    @Test fun rulesFindTheFolderTheyShareAndPickOnlyTheirFiles() {
        val rules = EaSaveRules.parse(heat)!!
        assertEquals("%Documents%/Need for Speed Heat/", rules.base())
        assertEquals("%DOCUMENTS%/Need for Speed Heat/", EaSaveRules.template(rules.base()!!))
        assertTrue(rules.matches("%Documents%/Need for Speed Heat/SaveGame/savegame/1"))
        assertTrue(rules.matches("%documents%\\need for speed heat\\settings\\PROFILEOPTIONS"))
        assertFalse(rules.matches("%Documents%/Need for Speed Heat/settings/PROFILEOPTIONS.bak"))
        assertFalse(rules.matches("%Documents%/Need for Speed Heat/Logs/crash.txt"))
    }

    @Test fun globsStayInsideTheirFolderAndExcludesWin() {
        val bf = EaSaveRules.parse("""<saveFileCriteria><include order="0">%Documents%/Battlefield 6/settings/*.xml</include>
            <include order="2">%Documents%/Battlefield 6/settings/*.sav</include></saveFileCriteria>""")!!
        assertEquals("%Documents%/Battlefield 6/settings/", bf.base())
        assertTrue(bf.matches("%Documents%/Battlefield 6/settings/a.sav"))
        assertFalse(bf.matches("%Documents%/Battlefield 6/settings/sub/a.sav"))
        val le = EaSaveRules.parse("""<saveFileCriteria>
   <exclude order="0">%Documents%/BioWare/Mass Effect Legendary Edition/Config/</exclude>
   <include order="1">%Documents%/BioWare/Mass Effect Legendary Edition/</include></saveFileCriteria>""")!!
        assertTrue(le.matches("%Documents%/BioWare/Mass Effect Legendary Edition/Save/ME1/x.pcsav"))
        assertFalse(le.matches("%Documents%/BioWare/Mass Effect Legendary Edition/Config/GamerSettings.ini"))
        assertNull(EaSaveRules.parse("<saveFileCriteria></saveFileCriteria>"))
        assertNull(EaSaveRules.parse("""<saveFileCriteria><include order="0">C:/Games/x/</include></saveFileCriteria>""")!!.base())
    }

    @Test fun rulesApplyInTheirOrderAndTheFirstMatchDecides() {
        val rules = EaSaveRules.parse("""<saveFileCriteria>
<exclude order="1">%Documents%/Game/Config/</exclude>
<include order="0">%Documents%/Game/Config/keys.ini</include>
<include order="2">%Documents%/Game/</include></saveFileCriteria>""")!!
        assertTrue(rules.matches("%Documents%/Game/Config/keys.ini"))
        assertFalse(rules.matches("%Documents%/Game/Config/video.ini"))
        assertTrue(rules.matches("%Documents%/Game/Save/1.sav"))
    }

    @Test fun aBarePatternMatchesFileNamesInsideTheSaveFolder() {
        val dig = EaSaveRules.parse("""<saveFileCriteria>
<exclude order="0">%Documents%/My Games/SteamWorld Dig/controls.cfg</exclude>
<exclude order="2">%Documents%/My Games/SteamWorld Dig/settings.xml</exclude>
<include order="3">*.xml</include>
<include order="4">%Documents%/My Games/SteamWorld Dig/profile.dat</include></saveFileCriteria>""")!!
        assertEquals("%Documents%/My Games/SteamWorld Dig/", dig.base())
        assertTrue(dig.matches("%Documents%/My Games/SteamWorld Dig/profile1.xml"))
        assertFalse(dig.matches("%Documents%/My Games/SteamWorld Dig/settings.xml"))
        assertFalse(dig.matches("%Documents%/Other Game/profile1.xml"))
        val witness = EaSaveRules.parse("""<saveFileCriteria><include order="0">%AppData%/The Witness/*</include><include order="1">*.png</include></saveFileCriteria>""")!!
        assertEquals("%AppData%/The Witness/", witness.base())
        assertTrue(witness.matches("%AppData%/The Witness/shot.png"))
    }

    @Test fun localLowAndInstallFoldersResolveToTheirTemplates() {
        val fe = EaSaveRules.parse("""<saveFileCriteria><exclude order="0">%LocalLowAppData%/Zoink Games/Fe/SystemSettings.sav</exclude>
<include order="1">%LocalLowAppData%/Zoink Games/Fe/Save1.sav</include></saveFileCriteria>""")!!
        assertEquals("%APPLICATION_DATA_LOCAL_LOW%/Zoink Games/Fe/", EaSaveRules.template(fe.base()!!))
        val castle = EaSaveRules.parse("""<saveFileCriteria><include order="0">%InstallDir%/x86/Lost_Castle_Data/lc_game_data</include>
<include order="1">%InstallDir%/x64/Lost_Castle_Data/lc_game_data</include></saveFileCriteria>""")!!
        assertEquals("%INSTALL%/", EaSaveRules.template(castle.base()!!))
        assertTrue(castle.matches("%InstallDir%/x64/Lost_Castle_Data/lc_game_data"))
        assertFalse(castle.matches("%InstallDir%/x64/Lost_Castle_Data/other"))
    }

    @Test fun aManifestWithSingleQuotedAttributesKeepsEveryField() {
        val m = EaCloud.parse("""<manifest xmlns='http://origin.com/cloudsaves/manifest' lineage='{1}'>
 <file size='12' href='content/12-ab' md5='q+w=='><localName created='2022-10-17T23:51:04ZZ' lastModified='2022-10-18T00:00:00ZZ'>%Documents%/A &amp; B/1</localName></file>
 <snapshot>s1</snapshot></manifest>""")
        val f = m.files.single()
        assertEquals(12L, f.size); assertEquals("content/12-ab", f.href); assertEquals("q+w==", f.md5)
        assertEquals("2022-10-17T23:51:04ZZ", f.created); assertEquals("2022-10-18T00:00:00ZZ", f.modified)
        assertEquals("%Documents%/A & B/1", f.localName)
        assertEquals("{1}", m.lineage); assertEquals(listOf("s1"), m.snapshots)
        assertTrue(runCatching { EaCloud.parse("<manifest><file size='1'>") }.isFailure)
    }

    @Test fun aManifestKeepsItsFilesSnapshotsAndEaTimestampsThroughAWrite() {
        val xml = """<manifest xmlns="http://origin.com/cloudsaves/manifest" lineage="{00000000-0000-0000-0000-000000000000}">
 <file size="115352" href="content/115352-c7996be80a6e38d1f8ef28866b114f8b" md5="x5lr6ApuONH47yiGaxFPiw==">
  <localName created="2022-10-17T23:51:04ZZ" lastModified="2022-10-17T23:51:04ZZ">%Documents%/Need for Speed Heat/SaveGame/savegame/1</localName>
 </file>
 <snapshot>80cmnqT/rIKQRmciINSVhQ==</snapshot>
</manifest>"""
        val m = EaCloud.parse(xml)
        assertEquals(1, m.files.size)
        assertEquals("c7996be80a6e38d1f8ef28866b114f8b", EaCloud.hex(m.files[0].md5))
        assertEquals(1666050664000L, EaCloud.parseTime(m.files[0].modified))
        assertEquals("2022-10-17T23:51:04ZZ", EaCloud.stamp(1666050664123L))
        val again = EaCloud.parse(EaCloud.write(m))
        assertEquals(m.files.single().localName, again.files.single().localName)
        assertEquals(m.files.single().href, again.files.single().href)
        assertEquals(m.files.single().created, again.files.single().created)
        assertEquals(m.files.single().modified, again.files.single().modified)
        assertEquals(m.files.single().size, again.files.single().size)
        assertEquals(m.files.single().md5, again.files.single().md5)
        assertEquals(listOf("80cmnqT/rIKQRmciINSVhQ=="), again.snapshots)
        assertEquals(m.lineage, again.lineage)
    }

    @Test fun commentedRulesAreIgnoredAndNamesKeepTheirSpaces() {
        val rules = EaSaveRules.parse("""<saveFileCriteria>
<!-- <exclude order="0">%Documents%/Game/Config/</exclude> -->
<include order="1"> %Documents%/Game/ </include></saveFileCriteria>""")!!
        assertEquals(listOf("%Documents%/Game/"), rules.includes)
        assertTrue(rules.excludes.isEmpty())
        assertTrue(rules.matches("%Documents%/Game/Config/a.ini"))
        assertEquals("%Documents%/Game/slot.sav ", EaSaveRules.normalize("%Documents%\\Game\\slot.sav "))
    }

    @Test fun aTruncatedManifestIsRefused() {
        val cut = runCatching { EaCloud.parse("""<manifest lineage="{1}"><file size="1" href="content/1-a" md5="x5lr6ApuONH47yiGaxFPiw==">""") }
        assertTrue(cut.isFailure)
        val open = runCatching { EaCloud.parse("""<manifest lineage="{1}"><file size="1" href="content/1-a" md5="x5lr6ApuONH47yiGaxFPiw=="><localName>%Documents%/a</localName></manifest>""") }
        assertTrue(open.isFailure)
    }

    @Test fun snapshotEntitiesAreDecodedOnceAndWrittenBackTheSame() {
        val m = EaCloud.parse("""<manifest lineage="{1}"><snapshot>abc&#x2B;def</snapshot></manifest>""")
        assertEquals(listOf("abc+def"), m.snapshots)
        assertEquals(listOf("abc+def"), EaCloud.parse(EaCloud.write(m)).snapshots)
    }

    @Test fun cloudKeysFollowTheMultiplayerId() {
        assertEquals(listOf("195133_195133"), EaCloud.keys("195133", "195133"))
        assertEquals(listOf("52209", "52209_52209", "52209_"), EaCloud.keys("52209", ""))
        assertEquals("https://x/y?a=1&b=2", EaCloud.manifestUrl("<sync><manifest>https://x/y?a=1&amp;b=2</manifest></sync>"))
        assertTrue(CloudSaves.supports(Store.EA))
    }

    @Test fun steamFolderFindsGamesInsideAndOutsideTheRootfs() {
        val dir = Files.createTempDirectory("ea").toFile()
        val rootfs = File(dir, "linuxfs")
        val internal = File(rootfs, "root/.local/share/Steam/steamapps/common/Game").apply { mkdirs() }
        val library = File(dir, "storage/Winlator/Games/steamapps/common/Game").apply { mkdirs() }
        assertEquals(internal.canonicalFile, EaLaunch.steamFolder(rootfs, internal))
        assertEquals(library.canonicalFile, EaLaunch.steamFolder(rootfs, library))
        assertNull(EaLaunch.steamFolder(rootfs, File(dir, "storage/Winlator/Games/steamapps/common/Missing")))
        assertNull(EaLaunch.steamFolder(rootfs, File(rootfs, "mnt/droiddeck-lib/1/steamapps/common/Game")))
        assertNull(EaLaunch.steamFolder(rootfs, rootfs))
        assertNull(EaLaunch.steamFolder(rootfs, null))
        val link = File(rootfs, "root/escape")
        Files.createSymbolicLink(link.toPath(), library.toPath())
        assertNull(EaLaunch.steamFolder(rootfs, link))
        dir.deleteRecursively()
    }

    @Test fun aSteamCopysSaveFolderComesFromTheOffersRulesInItsSteamPrefix() {
        val dir = Files.createTempDirectory("ea").toFile()
        val prefix = File(dir, "compatdata/1774580/pfx").apply { File(this, "drive_c/users/steamuser").mkdirs() }
        val install = File(dir, "steamapps/common/Jedi Survivor").apply { mkdirs() }
        val rules = """<saveFileCriteria><include order="0">%SavedGames%/Respawn/JediSurvivor/*.sav</include></saveFileCriteria>"""
        val (folder, reason) = com.droiddeck.launcher.stores.CloudSaves.steamSaveFolder(rules, "198300", prefix, install)
        assertEquals("ok", reason)
        assertEquals(File(prefix, "drive_c/users/steamuser/Saved Games/Respawn/JediSurvivor").canonicalPath, folder!!.canonicalPath)
        assertEquals(null to "no-cloud-saves", com.droiddeck.launcher.stores.CloudSaves.steamSaveFolder("", "198300", prefix, install))
        assertEquals(null to "unresolved", com.droiddeck.launcher.stores.CloudSaves.steamSaveFolder(rules, "", prefix, install))
        assertEquals(listOf("198300", "198300_198300", "198300_"), EaCloud.keys("198300", ""))
        dir.deleteRecursively()
    }

    @Test fun aSteamCopyUsesThePrefixOfItsOwnLibraryAndKeepsStatePerSaveFolder() {
        val dir = Files.createTempDirectory("ea").toFile()
        val files = File(dir, "files").apply { mkdirs() }
        val library = File(dir, "storage/Winlator/Games")
        val install = File(library, "steamapps/common/Jedi Survivor").apply { mkdirs() }
        val other = File(dir, "linuxfs/root/.local/share/Steam/steamapps/compatdata/1774580/pfx").apply { mkdirs() }
        assertNull(com.droiddeck.launcher.stores.CloudSaves.steamPrefix(files, install, 1774580))
        val own = File(library, "steamapps/compatdata/1774580/pfx").apply { mkdirs() }
        assertEquals(own, com.droiddeck.launcher.stores.CloudSaves.steamPrefix(files, install, 1774580))
        val privatePfx = File(com.droiddeck.launcher.session.SecondaryLibrary.privateRoot(files, library), "steamapps/compatdata/1774580/pfx").apply { mkdirs() }
        assertEquals(privatePfx, com.droiddeck.launcher.stores.CloudSaves.steamPrefix(files, install, 1774580))
        assertNull(com.droiddeck.launcher.stores.CloudSaves.steamPrefix(files, install, 0))
        assertNull(com.droiddeck.launcher.stores.CloudSaves.steamPrefix(files, File(dir, "Games/Jedi Survivor").apply { mkdirs() }, 1774580))
        assertTrue(other.isDirectory)
        val a = com.droiddeck.launcher.stores.CloudSaves.steamScope("Origin.OFR.50.0004640", File(own, "drive_c"))
        val b = com.droiddeck.launcher.stores.CloudSaves.steamScope("Origin.OFR.50.0004640", File(privatePfx, "drive_c"))
        assertTrue(a.startsWith("Origin.OFR.50.0004640@steam-"))
        assertFalse(a == b)
        dir.deleteRecursively()
    }

    @Test fun aSteamCopysSavesStayWithTheAccountThatStartedIt() {
        val app = RuntimeEnvironment.getApplication()
        val saves = com.droiddeck.launcher.stores.CloudSaves
        val prefix = File("/prefix")
        assertNull(saves.steamSavesTurn(app, "offer", prefix, "one"))
        assertEquals(0, saves.ownSteamSaves(app, "offer", prefix, "one"))
        assertEquals(0, saves.ownSteamSaves(app, "offer", prefix, "one"))
        assertEquals(0, saves.steamSavesTurn(app, "offer", prefix, "one"))
        assertNull(saves.steamSavesTurn(app, "offer", prefix, "two"))
        assertEquals(1, saves.ownSteamSaves(app, "offer", prefix, "two"))
        assertNull(saves.steamSavesTurn(app, "offer", prefix, "one"))
        assertEquals(2, saves.ownSteamSaves(app, "offer", prefix, "one"))
        assertNull(saves.steamSavesTurn(app, "offer", File("/other"), "one"))
    }

    @Test fun aNewOwnerNeverSharesTheEarlierOwnersSyncState() {
        val saves = com.droiddeck.launcher.stores.CloudSaves
        val dir = File("/prefix/saves")
        assertEquals(saves.steamScope("offer", dir), saves.steamScope("offer", dir, 0))
        assertEquals(3, (0..2).map { saves.steamScope("offer", dir, it) }.toSet().size)
    }

    @Test fun aFirstSyncWithAnEmptyBaselineKeepsDifferingLocalSaves() {
        val local = mapOf("SaveGame00.sav" to com.droiddeck.launcher.stores.CloudPlan.Local("aa"), "Same.sav" to com.droiddeck.launcher.stores.CloudPlan.Local("cc"))
        val remote = mapOf(
            "SaveGame00.sav" to com.droiddeck.launcher.stores.CloudPlan.Remote("bb", 1L),
            "Same.sav" to com.droiddeck.launcher.stores.CloudPlan.Remote("cc", 1L),
            "Missing.sav" to com.droiddeck.launcher.stores.CloudPlan.Remote("dd", 1L),
        )
        val plan = com.droiddeck.launcher.stores.CloudPlan.down(local, remote, emptyMap())
        assertEquals(listOf("SaveGame00.sav"), plan.conflicts)
        assertEquals(listOf("Missing.sav"), plan.transfer)
        assertEquals(listOf("Same.sav"), plan.same)
    }

    @Test fun theSnapshotIdMatchesWhatTheEaAppLogs() {
        // States and ids from EA Desktop's own log (STAR WARS Jedi: Survivor, five saves each).
        fun b64(hex: String) = android.util.Base64.encodeToString(ByteArray(16) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }, android.util.Base64.NO_WRAP)
        val pushed = listOf("96c03db8a8608b7d165c4e9a57a2a30d", "f145601ad6e7f99b05188f65fcf5e93a", "0e676fef132e9ed10e6c637c5d3a53c0",
            "b35eb7916bb1107995caf3b93ebacae2", "e8ee7201ee7f5de7191dbc113debac93").map(::b64)
        assertEquals("QSW6XasW/2QWqwAjX/6+/w==", EaCloud.snapshot(pushed))
        val earlier = listOf("f145601ad6e7f99b05188f65fcf5e93a", "63695b5f516928ae473546fa4408c8c9", "b35eb7916bb1107995caf3b93ebacae2",
            "e8ee7201ee7f5de7191dbc113debac93", "f154637fc702b10165e84648935aa71c").map(::b64)
        assertEquals("+53QxmciNDMvaet5ZZYvjg==", EaCloud.snapshot(earlier))
        assertEquals("+53QxmciNDMvaet5ZZYvjg==", EaCloud.snapshot(earlier.reversed()))
        assertEquals("1B2M2Y8AsgTpgAmY7PhCfg==", EaCloud.snapshot(emptyList()))
        assertNull(EaCloud.snapshot(listOf("not-a-checksum")))
    }
}
