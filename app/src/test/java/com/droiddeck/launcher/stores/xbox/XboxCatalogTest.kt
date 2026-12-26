package com.droiddeck.launcher.stores.xbox

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [33], application = android.app.Application::class)
class XboxCatalogTest {
    private val now = Instant.parse("2026-10-19T12:00:00Z")
    private val game = "9AAAAAAAAAAA"
    private val parent = "9BBBBBBBBBBB"
    private val plan = "CFQ7TTC0KGQ8"
    private fun row(id: String, parent: String? = null) = JSONObject().put("productId", id).put("status", "Active")
        .put("isTrial", false).put("special", false).put("sharingSource", "None")
        .put("endDate", "2099-01-01T00:00:00Z").put("satisfiedByProductId", parent ?: JSONObject.NULL)
    private fun envelope(vararg rows: JSONObject) = JSONObject().put("schema", 1).put("account", "test@example.test")
        .put("market", "US").put("checkedAt", now.toString()).put("entitlements", JSONArray(rows.toList()))
    private fun access(vararg rows: JSONObject) = XboxCatalog.access(envelope(*rows), "test@example.test", "US", now)
    private fun membership(id: String = plan) = JSONObject().put("productId", id).put("status", "Active").put("endDate", "2099-01-01T00:00:00Z")
    private fun withMembership(json: JSONObject, vararg plans: JSONObject) = json.put("subscriptions", JSONArray(plans.toList()))

    @Test fun separateMembershipRestoresSubscriptionChildrenWithoutInventingOwnership() {
        val json = withMembership(envelope(row(game), row(parent, plan)), membership())
        assertEquals(mapOf(game to "owned", parent to "gamepass"), XboxCatalog.access(json, "test@example.test", "US", now))
        assertTrue(XboxCatalog.access(withMembership(envelope(), membership()), "test@example.test", "US", now).isEmpty())
        assertEquals(mapOf(game to "gamepass", parent to "gamepass"), XboxCatalog.access(
            withMembership(envelope(row(game, parent), row(parent, plan)), membership()), "test@example.test", "US", now))
    }

    @Test fun separateMembershipPreservesProductRestrictionsAndExistingPlanEvidence() {
        for (member in listOf(membership().put("status", "Expired"), membership().put("endDate", now.toString()))) {
            assertTrue(XboxCatalog.access(withMembership(envelope(row(game, plan)), member), "test@example.test", "US", now).isEmpty())
        }
        assertEquals(mapOf(game to "gamepass"), XboxCatalog.access(
            withMembership(envelope(row(game, plan), row(plan))), "test@example.test", "US", now))
        for ((key, value) in listOf("status" to "Expired", "isTrial" to true, "special" to true,
            "sharingSource" to "Family", "endDate" to now.toString())) {
            for (rows in listOf(arrayOf(row(game, plan).put(key, value)), arrayOf(row(game, plan), row(plan).put(key, value)))) {
                assertTrue(XboxCatalog.access(withMembership(envelope(*rows), membership()), "test@example.test", "US", now).isEmpty())
            }
        }
    }

    @Test fun malformedMembershipFailsTheRefreshInsteadOfBecomingAnEmptySuccessfulLibrary() {
        for (json in listOf(
            withMembership(envelope(row(game, plan)), membership().put("endDate", "invalid")),
            withMembership(envelope(row(game, plan)), membership(), membership()),
            withMembership(envelope(row(game, plan)), membership().put("productId", game)),
            envelope(row(game, plan)).put("subscriptions", JSONObject.NULL),
        )) {
            assertThrows(Exception::class.java) { XboxCatalog.access(json, "test@example.test", "US", now) }
        }
    }

    @Test fun membershipCannotCrossAccountMarketOrFreshnessBoundaries() {
        for ((key, value) in listOf("account" to "other@example.test", "market" to "GB", "checkedAt" to "2020-01-01T00:00:00Z")) {
            val json = withMembership(envelope(row(game, plan)).put(key, value), membership())
            assertThrows(IllegalArgumentException::class.java) { XboxCatalog.access(json, "test@example.test", "US", now) }
        }
    }

    @Test fun libraryDiagnosticsContainCountsWithoutAccountOrProductIdentifiers() {
        val lines = mutableListOf<String>()
        XboxCatalog.access(envelope(row(game), row(parent, plan)), "test@example.test", "US", now, lines::add)
        assertEquals(listOf("library entitlements=2 invalid=0 restricted=0 unverified-plan=1 owned=1 gamepass=0 plan-rows=0 unlisted-parent=0"), lines)
        assertFalse(lines.single().contains(game) || lines.single().contains(parent) || lines.single().contains("@"))
    }

    @Test fun libraryDiagnosticsCountActiveRowsWhoseParentIsNotListed() {
        val lines = mutableListOf<String>()
        val unlisted = "9CCCCCCCCCCC"
        val access = XboxCatalog.access(envelope(row(game, unlisted), row(parent, unlisted).put("status", "Expired"), row(plan)),
            "test@example.test", "US", now, lines::add)
        assertTrue(access.isEmpty())
        assertEquals(listOf("library entitlements=3 invalid=0 restricted=1 unverified-plan=0 owned=0 gamepass=0 plan-rows=1 unlisted-parent=1"), lines)
        assertFalse(listOf(game, parent, unlisted, plan, "@").any { lines.single().contains(it) })
    }

    @Test fun catalogDropReasonsNameTheFailingStepWithoutChangingWhatIsListed() {
        fun sku(vararg packages: Pair<String, String>, bundle: Boolean = false) = JSONObject().put("Sku", JSONObject().put("Properties",
            JSONObject().put("IsBundle", bundle).put("Packages", JSONArray(packages.map { (format, platform) ->
                JSONObject().put("PackageFormat", format).put("PlatformDependencies", JSONArray().put(JSONObject().put("PlatformName", platform)))
            }))))
        fun offer(vararg skus: JSONObject, type: String = "Game", title: String = "A Game") = JSONObject().put("ProductId", game)
            .put("ProductType", type).put("LocalizedProperties", JSONArray().put(JSONObject().put("ProductTitle", title)))
            .put("DisplaySkuAvailabilities", JSONArray(skus.toList()))
        val owned = mapOf(game to "owned")
        fun reasons(json: JSONObject, cloud: XboxCloudCatalog? = null) = mutableListOf<String>().also { found ->
            XboxCatalog.product(json, owned, cloud) { found.add(it) }
        }
        assertEquals(listOf("not-game"), reasons(offer(sku("MSIXVC" to "Windows.Desktop"), type = "Durable")))
        assertEquals(listOf("no-title"), reasons(offer(sku("MSIXVC" to "Windows.Desktop"), title = "")))
        assertEquals(listOf("console-only"), reasons(offer(sku("XVC" to "Windows.Xbox"))))
        assertEquals(listOf("pc-format"), reasons(offer(sku("APPX" to "Windows.Desktop"))))
        assertEquals(listOf("bundle"), reasons(offer(sku(bundle = true))))
        assertEquals(listOf("no-package"), reasons(offer(sku())))
        assertEquals(emptyList<String>(), reasons(offer(sku("XVC" to "Windows.Xbox", "MSIXVC" to "Windows.Desktop"))))
        assertEquals(emptyList<String>(), reasons(offer(sku("XVC" to "Windows.Xbox")), XboxCloudCatalog(emptySet(), setOf(game))))
        assertNull(XboxCatalog.product(offer(sku("XVC" to "Windows.Xbox")), owned))
        assertNull(XboxCatalog.product(offer(sku(bundle = true)), owned))
        assertTrue(XboxCatalog.product(offer(sku("XVC" to "Windows.Xbox", "MSIXVC" to "Windows.Desktop")), owned)!!.xboxPc)
    }

    @Test fun purchasedAndSubscriptionAccessRemainDistinct() {
        assertEquals(mapOf(game to "owned", parent to "gamepass"), access(row(game), row(parent, plan), row(plan)))
        assertFalse(access(row(plan)).containsKey(plan))
    }

    @Test fun subscriptionRequiresAnActivePlanRow() {
        assertTrue(access(row(game, plan)).isEmpty())
        for ((key, value) in listOf("status" to "Expired", "isTrial" to true, "special" to true,
            "sharingSource" to "Family", "endDate" to now.toString())) {
            assertTrue(access(row(game, plan), row(plan).put(key, value)).isEmpty())
        }
        assertEquals(mapOf(game to "gamepass", parent to "gamepass"), access(row(game, parent), row(parent, plan), row(plan)))
    }

    @Test fun everyActivePlanGrantsSubscriptionAccess() {
        for (plan in listOf("CFQ7TTC0KGQ8", "CFQ7TTC0KHS0", "CFQ7TTC0P85B", "CFQ7TTC0K5DJ", "CFQ7TTC10QFD", "CFQ7TTC0K6L8")) {
            assertEquals(mapOf(game to "gamepass"), access(row(game, plan), row(plan)))
        }
        val console = "CFQ7TTC0K6L8"
        assertEquals(mapOf(game to "gamepass"), XboxCatalog.access(withMembership(envelope(row(game, console)), membership(console)),
            "test@example.test", "US", now))
        assertTrue(XboxCatalog.access(withMembership(envelope(row(game, console)), membership(console).put("status", "Expired")),
            "test@example.test", "US", now).isEmpty())
    }

    @Test fun backendRfc3339OffsetsAndNanosecondsAreAccepted() {
        val checked = "2026-10-19T19:02:38.173609086+00:00"
        val response = envelope(row(game).put("endDate", "2099-01-01T01:00:00.000000001+01:00"))
            .put("checkedAt", checked)
        assertEquals(mapOf(game to "owned"), XboxCatalog.access(response, "test@example.test", "US",
            Instant.parse("2026-10-19T19:02:39Z")))
    }

    @Test fun expiredTrialSharedAndUnknownFlagsDoNotGrantAccess() {
        for ((key, value) in listOf("status" to "Expired", "isTrial" to true, "special" to true,
            "sharingSource" to "Family", "endDate" to "2020-01-01T00:00:00Z")) {
            assertTrue(access(row(game).put(key, value)).isEmpty())
        }
    }

    @Test fun malformedAndConflictingParentsCannotGrantDependentAccess() {
        assertTrue(access(row(game, parent), row(parent).put("isTrial", JSONObject.NULL)).isEmpty())
        assertTrue(access(row(game, plan), row(plan).put("endDate", "invalid")).isEmpty())
        assertTrue(access(row(game), row(game, plan)).isEmpty())
        assertTrue(access(row(game, parent), row(parent, game)).isEmpty())
    }

    @Test fun mismatchedAccountAndStaleResultsAreRejected() {
        for (json in listOf(envelope(row(game)).put("account", "other@example.test"),
            envelope(row(game)).put("checkedAt", "2020-01-01T00:00:00Z"))) {
            assertThrows(IllegalArgumentException::class.java) { XboxCatalog.access(json, "test@example.test", "US", now) }
        }
    }

    @Test fun installedSubscriptionDoesNotBecomeOwnershipWithoutACachedLibrary() {
        val sidecar = com.droiddeck.launcher.stores.StoreGameSidecar(com.droiddeck.launcher.stores.Store.XBOX,
            game, "A game", "Game.exe", extra = mapOf("access" to "gamepass"))
        val card = com.droiddeck.launcher.stores.installedCards(com.droiddeck.launcher.stores.Store.XBOX,
            listOf(com.droiddeck.launcher.stores.InstalledStoreGame(sidecar, java.io.File("/synthetic-game"))), emptyList()).single()
        assertFalse(card.owned); assertTrue(card.subscription)
    }

    @Test fun pcSubscriptionAffirmationsOfferAnInstallWithoutClaimingOwnership() {
        fun offer(vararg affirmations: String) = JSONObject().put("ProductId", game).put("ProductType", "Game")
            .put("LocalizedProperties", JSONArray().put(JSONObject().put("ProductTitle", "A Pass game")
                .put("EligibilityProperties", JSONObject().put("Affirmations", JSONArray(affirmations.map {
                    JSONObject().put("AffirmationProductId", it)
                })))))
            .put("DisplaySkuAvailabilities", JSONArray().put(JSONObject().put("Sku", JSONObject().put("Properties", JSONObject()
                .put("Packages", JSONArray().put(JSONObject().put("PackageFormat", "MSIXVC").put("PlatformDependencies",
                    JSONArray().put(JSONObject().put("PlatformName", "Windows.Desktop")))))))))

        val pc = XboxCatalog.product(offer("CFQ7TTC0KGQ8"), emptyMap())!!
        assertEquals("PC Game Pass", pc.includedWith)
        assertFalse(pc.accessible); assertTrue(pc.installable)

        assertEquals("Game Pass Ultimate", XboxCatalog.product(offer("CFQ7TTC0KHS0"), emptyMap())!!.includedWith)
        assertEquals("Xbox Game Pass Premium", XboxCatalog.product(offer("CFQ7TTC0P85B"), emptyMap())!!.includedWith)
        assertEquals("Xbox Game Pass Essential", XboxCatalog.product(offer("CFQ7TTC0K5DJ"), emptyMap())!!.includedWith)
        assertEquals("Xbox Game Pass (Starter Edition)", XboxCatalog.product(offer("CFQ7TTC10QFD"), emptyMap())!!.includedWith)
        val console = XboxCatalog.product(offer("CFQ7TTC0K6L8"), emptyMap())!!
        assertEquals("", console.includedWith); assertFalse(console.installable)
        assertFalse(XboxCatalog.product(offer(), emptyMap())!!.installable)
    }

    @Test fun consoleAndUwpOffersAreFilteredOut() {
        fun product(platform: String, format: String) = JSONObject().put("ProductId", game).put("ProductType", "Game")
            .put("LocalizedProperties", JSONArray().put(JSONObject().put("ProductTitle", "A PC game")))
            .put("DisplaySkuAvailabilities", JSONArray().put(JSONObject().put("Sku", JSONObject().put("Properties", JSONObject()
                .put("Packages", JSONArray().put(JSONObject().put("PackageFormat", format).put("PlatformDependencies",
                    JSONArray().put(JSONObject().put("PlatformName", platform)))))))))
        assertNull(XboxCatalog.product(product("Xbox.One", "MSIXVC"), mapOf(game to "owned")))
        assertNull(XboxCatalog.product(product("Windows.Desktop", "APPX"), mapOf(game to "owned")))
        val pc = XboxCatalog.product(product("Windows.Desktop", "MSIXVC"), mapOf(game to "gamepass"))!!
        assertEquals(game, XboxCatalog.product(product("Windows.Desktop", "MSIXVC").put("ProductId", game.lowercase()), mapOf(game to "owned"))!!.id)
        assertTrue(pc.accessible); assertTrue(pc.subscription); assertFalse(pc.owned)
    }

    private fun product(id: String, platform: String?) = JSONObject().put("ProductId", id).put("ProductType", "Game")
        .put("LocalizedProperties", JSONArray().put(JSONObject().put("ProductTitle", "A Game")))
        .put("DisplaySkuAvailabilities", JSONArray().put(JSONObject().put("Sku", JSONObject().put("Properties", JSONObject()
            .put("Packages", if (platform == null) JSONArray() else JSONArray().put(JSONObject().put("PackageFormat", "MSIXVC")
                .put("PlatformDependencies", JSONArray().put(JSONObject().put("PlatformName", platform)))))))))

    @Test fun cloudListsKeepStreamOnlyGamesAndMarkStreamablePcGames() {
        val cloud = XboxCloudCatalog(gamePass = setOf(game), all = setOf(game, parent))
        val pc = XboxCatalog.product(product(game, "Windows.Desktop"), mapOf(game to "gamepass"), cloud)!!
        assertTrue(pc.xboxPc); assertTrue(pc.xboxCloud)
        val consoleOnly = XboxCatalog.product(product(parent, "Xbox.One"), mapOf(parent to "owned"), cloud)!!
        assertFalse(consoleOnly.xboxPc); assertTrue(consoleOnly.xboxCloud); assertEquals(0L, consoleOnly.sizeBytes)
        assertNull(XboxCatalog.product(product(parent, "Xbox.One"), mapOf(parent to "gamepass"), cloud))
        assertNull(XboxCatalog.product(product(parent, "Xbox.One"), mapOf(parent to "owned"), null))
        assertFalse(XboxCatalog.product(product(game, "Windows.Desktop"), mapOf(game to "gamepass"), null)!!.xboxCloud)
    }

    @Test fun trialAndPreorderSkusDoNotMakeAGamePcInstallable() {
        fun sku(format: String, vararg flags: String) = JSONObject().put("Sku", JSONObject().put("Properties", JSONObject().apply {
            flags.forEach { put(it, true) }
            put("Packages", JSONArray().put(JSONObject().put("PackageFormat", format).put("MaxDownloadSizeInBytes", 7L)
                .put("PlatformDependencies", JSONArray().put(JSONObject().put("PlatformName", "Windows.Desktop")))))
        }))
        fun offer(vararg skus: JSONObject) = JSONObject().put("ProductId", game).put("ProductType", "Game")
            .put("LocalizedProperties", JSONArray().put(JSONObject().put("ProductTitle", "A Game")))
            .put("DisplaySkuAvailabilities", JSONArray(skus.toList()))
        assertNull(XboxCatalog.product(offer(sku("EAPPX", "IsTrial")), mapOf(game to "owned")))
        assertNull(XboxCatalog.product(offer(sku("MSIXVC", "IsPreOrder")), mapOf(game to "owned")))
        val streamed = XboxCatalog.product(offer(sku("EAPPX", "IsTrial")), mapOf(game to "gamepass"), XboxCloudCatalog(setOf(game), emptySet()))!!
        assertFalse(streamed.xboxPc); assertTrue(streamed.xboxCloud); assertEquals("", streamed.extra["format"]); assertEquals(0L, streamed.sizeBytes)
        val retail = XboxCatalog.product(offer(sku("MSIXVC", "IsTrial"), sku("EAPPX")), mapOf(game to "owned"))!!
        assertTrue(retail.xboxPc); assertEquals("EAPPX", retail.extra["format"]); assertEquals(7L, retail.sizeBytes)
    }

    @Test fun anOriginalXboxGameShowsTheSizeOfItsConsolePackage() {
        fun pkg(family: String?, format: String, platform: String, size: Long) = JSONObject().put("PackageFormat", format)
            .put("MaxDownloadSizeInBytes", size).apply { if (family != null) put("PackageFamilyName", family) }
            .put("PlatformDependencies", JSONArray().put(JSONObject().put("PlatformName", platform)))
        fun offer(vararg packages: JSONObject) = JSONObject().put("ProductId", game).put("ProductType", "Game")
            .put("LocalizedProperties", JSONArray().put(JSONObject().put("ProductTitle", "Fuzion Frenzy")))
            .put("DisplaySkuAvailabilities", JSONArray().put(JSONObject().put("Sku", JSONObject().put("Properties",
                JSONObject().put("Packages", JSONArray(packages.toList()))))))
        val console = pkg(null, "XVC", "Windows.Xbox", 2_670_796_800L)
        val emulator = pkg("Xbox360BackwardCompatibil.PrimaryFuzionFrenzyFuzio_ksqcvrsvwz2jp", "MSIXVC", "Windows.Desktop", 753_313L)
        assertEquals(2_670_796_800L, XboxCatalog.product(offer(console, emulator), mapOf(game to "gamepass"))!!.sizeBytes)
        assertEquals(753_313L, XboxCatalog.product(offer(emulator), mapOf(game to "gamepass"))!!.sizeBytes)
        val native = pkg("Microsoft.SomeGame_8wekyb3d8bbwe", "MSIXVC", "Windows.Desktop", 40_000_000L)
        assertEquals(40_000_000L, XboxCatalog.product(offer(console, native), mapOf(game to "owned"))!!.sizeBytes)
    }

    @Test fun aCloudOnlyEditionFoldsIntoThePcCardWithTheSameTitle() {
        val cloud = XboxCloudCatalog(gamePass = setOf(parent), all = emptySet())
        val pc = XboxCatalog.product(product(game, "Windows.Desktop"), mapOf(game to "gamepass"), cloud)!!
        val console = XboxCatalog.product(product(parent, "Xbox.One"), mapOf(parent to "gamepass"), cloud)!!
        val merged = mergeEditions(listOf(pc, console)).single()
        assertEquals(game, merged.id); assertTrue(merged.xboxPc); assertTrue(merged.xboxCloud); assertEquals(parent, merged.xboxCloudId)
    }

    @Test fun anOwnedCloudEditionMakesTheGamePassPcCardOwned() {
        val cloud = XboxCloudCatalog(gamePass = setOf(game), all = setOf(game, parent))
        val pc = XboxCatalog.product(product(game, "Windows.Desktop"), mapOf(game to "gamepass"), cloud)!!
        val console = XboxCatalog.product(product(parent, "Xbox.One"), mapOf(parent to "owned"), cloud)!!
        val merged = mergeEditions(listOf(pc, console)).single()
        assertEquals(game, merged.id); assertTrue(merged.owned); assertFalse(merged.subscription); assertEquals("owned", merged.extra["access"])
        assertTrue(merged.xboxCloud); assertEquals(game, merged.xboxCloudId)
    }

    @Test fun launchArtIsHeroArtThenScreenshotsFromStoreImagesOnly() {
        fun img(purpose: String, uri: String) = JSONObject().put("ImagePurpose", purpose).put("Uri", uri)
        val json = JSONObject().put("LocalizedProperties", JSONArray().put(JSONObject().put("Images", JSONArray()
            .put(img("Screenshot", "//store-images.s-microsoft.com/image/shot1"))
            .put(img("BoxArt", "https://store-images.s-microsoft.com/image/box"))
            .put(img("SuperHeroArt", "https://store-images.s-microsoft.com/image/hero"))
            .put(img("Screenshot", "https://evil.example/shot2"))
            .put(img("Screenshot", "https://store-images.s-microsoft.com/image/shot1")))))
        assertEquals(listOf("https://store-images.s-microsoft.com/image/hero", "https://store-images.s-microsoft.com/image/shot1"),
            XboxCatalog.launchArtUrls(json))
        assertEquals(emptyList<String>(), XboxCatalog.launchArtUrls(JSONObject()))
    }

    @Test fun cloudOnlyEditionsWithTheSameTitleBecomeOneOwnedCard() {
        val third = "9CCCCCCCCCCC"
        val cloud = XboxCloudCatalog(gamePass = setOf(game), all = setOf(game, third))
        val pass = XboxCatalog.product(product(game, "Xbox.One"), mapOf(game to "gamepass"), cloud)!!
        val owned = XboxCatalog.product(product(third, "Xbox.One"), mapOf(third to "owned"), cloud)!!
        val merged = mergeEditions(listOf(pass, owned)).single()
        assertEquals(third, merged.id); assertTrue(merged.owned)
    }

    @Test fun nonLatinTitlesStaySeparateEditions() {
        val third = "9CCCCCCCCCCC"
        val cloud = XboxCloudCatalog(gamePass = setOf(game, parent, third), all = setOf(game, parent, third))
        val first = XboxCatalog.product(product(game, "Xbox.One"), mapOf(game to "gamepass"), cloud)!!.copy(title = "原神")
        val second = XboxCatalog.product(product(parent, "Xbox.One"), mapOf(parent to "gamepass"), cloud)!!.copy(title = "逆転裁判")
        val pc = XboxCatalog.product(product(third, "Windows.Desktop"), mapOf(third to "gamepass"), cloud)!!.copy(title = "鉄拳")
        val merged = mergeEditions(listOf(first, second, pc))
        assertEquals(setOf(game, parent, third), merged.map { it.id }.toSet())
        assertFalse(merged.single { it.id == third }.extra["cloudId"] in setOf(game, parent))
    }

    @Test fun supplementaryPlaneLettersKeepEditionsApart() {
        val cloud = XboxCloudCatalog(gamePass = setOf(game, parent), all = setOf(game, parent))
        val first = XboxCatalog.product(product(game, "Xbox.One"), mapOf(game to "gamepass"), cloud)!!.copy(title = "\uD840\uDC00 2")
        val second = XboxCatalog.product(product(parent, "Xbox.One"), mapOf(parent to "gamepass"), cloud)!!.copy(title = "\uD840\uDC01 2")
        assertEquals(2, mergeEditions(listOf(first, second)).size)
    }

    @Test fun productReadsReleaseDateAndIgnoresSentinelPlaceholders() {
        fun withMarket(base: JSONObject, original: String?) = base.apply {
            if (original != null) put("MarketProperties", JSONArray().put(JSONObject().put("OriginalReleaseDate", original)))
        }
        val owned = mapOf(game to "owned")
        val dated = XboxCatalog.product(withMarket(product(game, "Windows.Desktop"), "2025-10-15T00:00:00.0000000Z"), owned)!!
        assertEquals("2025-10-15", dated.releaseDate)

        for (sentinel in listOf("0001-01-01T00:00:00.0000000Z", "2799-12-30T00:00:00.0000000Z", "9999-12-30T00:00:00.0000000Z", "TBA")) {
            val item = XboxCatalog.product(withMarket(product(game, "Windows.Desktop"), sentinel), owned)!!
            assertEquals("", item.releaseDate)
        }

        val fallbackOffer = withMarket(product(game, "Windows.Desktop"), "9999-12-30T00:00:00.0000000Z").apply {
            val sku = getJSONArray("DisplaySkuAvailabilities").getJSONObject(0).getJSONObject("Sku")
            sku.put("MarketProperties", JSONArray().put(JSONObject().put("FirstAvailableDate", "2024-03-19T16:00:00Z")))
        }
        assertEquals("2024-03-19", XboxCatalog.product(fallbackOffer, owned)!!.releaseDate)
    }

    @Test fun xboxCatalogItemsSortByReleaseDateNewestFirst() {
        val third = "9CCCCCCCCCCC"
        fun offer(id: String, title: String, released: String?) = product(id, "Windows.Desktop").apply {
            getJSONArray("LocalizedProperties").getJSONObject(0).put("ProductTitle", title)
            if (released != null) put("MarketProperties", JSONArray().put(JSONObject().put("OriginalReleaseDate", released)))
        }
        val access = mapOf(game to "gamepass", parent to "gamepass", third to "gamepass")
        val items = listOf(
            XboxCatalog.product(offer(game, "Alpha", "9999-12-30T00:00:00Z"), access)!!,
            XboxCatalog.product(offer(parent, "Beta", "2023-04-01T00:00:00Z"), access)!!,
            XboxCatalog.product(offer(third, "Gamma", "2025-10-15T00:00:00Z"), access)!!,
        )
        val sorted = com.droiddeck.launcher.stores.sortGames(items, "releaseDateDesc", { it.title }, { it.releaseDate })
        assertEquals(listOf("Gamma", "Beta", "Alpha"), sorted.map { it.title })
    }

    @Test fun mergingEditionsKeepsCloudReleaseDateWhenPcEditionHasNone() {
        val cloud = XboxCloudCatalog(gamePass = setOf(parent), all = emptySet())
        val pc = XboxCatalog.product(product(game, "Windows.Desktop"), mapOf(game to "gamepass"), cloud)!!
        val console = XboxCatalog.product(
            product(parent, "Xbox.One").put("MarketProperties", JSONArray().put(JSONObject().put("OriginalReleaseDate", "2024-05-06T00:00:00Z"))),
            mapOf(parent to "gamepass"), cloud,
        )!!
        assertEquals("2024-05-06", mergeEditions(listOf(pc, console)).single().releaseDate)
        assertEquals("2025-01-10", mergeEditions(listOf(pc.copy(releaseDate = "2025-01-10"), console)).single().releaseDate)
    }
}
