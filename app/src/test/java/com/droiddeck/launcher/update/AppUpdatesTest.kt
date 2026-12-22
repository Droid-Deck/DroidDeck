package com.droiddeck.launcher.update

import com.droiddeck.launcher.BuildConfig
import com.droiddeck.launcher.update.AppUpdates.Channel
import com.droiddeck.launcher.update.AppUpdates.Follow
import com.droiddeck.launcher.update.AppUpdates.Installed
import com.droiddeck.launcher.update.AppUpdates.Offer
import com.droiddeck.launcher.update.AppUpdates.PreviewChange
import com.droiddeck.launcher.update.AppUpdates.PreviewHistoryKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
class AppUpdatesTest {
    private fun apk(versionCode: Int = 9) = AppUpdates.Apk(
        "DroidDeck.apk",
        "https://github.com/Droid-Deck/DroidDeck-CI/releases/download/t/DroidDeck.apk",
        10,
        "a".repeat(64),
        "com.droiddeck.launcher",
        versionCode,
        BuildConfig.RELEASE_SIGNER,
    )

    private fun release(
        commit: String,
        pr: Int = 0,
        version: String? = null,
        versionCode: Int = 9,
        withApk: Boolean = true,
    ) = AppUpdates.Release(
        "t",
        "title",
        "",
        commit,
        pr,
        version,
        versionCode,
        0L,
        "",
        if (withApk) apk(versionCode) else null,
    )

    private val stable = release(
        "aaaaaaa1111111111111111111111111111111",
        version = "0.2.0",
    )
    private val catalog = AppUpdates.Catalog(
        stable = stable,
        preview = release("bbbbbbb"),
        tests = listOf(release("ccccccc2222222222222222222222222222222", pr = 93)),
        checkedAt = 0L,
    )

    private fun me(
        commit: String,
        pr: Int = 0,
        version: String = "0.2.0",
        versionCode: Int = 9,
        ciBuild: Boolean = true,
    ) = Installed(commit, pr, version, versionCode, updatable = true, ciBuild = ciBuild)

    private fun change(commit: String, title: String, publishedAt: Long) =
        PreviewChange(commit, title, "Summary for $title", publishedAt)

    private val recentPreview = listOf(
        change("1".repeat(40), "Newest", 300L),
        change("2".repeat(40), "Middle", 200L),
        change("3".repeat(40), "Oldest", 100L),
    )

    @Test
    fun exactSameBuildDoesNotNeedSaveStateConfirmation() {
        val sha = "a".repeat(40)
        assertTrue(AppUpdates.saveStatesNeedingConfirmation(sha, emptySet(), sha) { error("No slot scan needed") }.isEmpty())
    }

    @Test
    fun differentOrUnverifiedBuildWarnsOnlyWhenSaveStatesExist() {
        val current = "a".repeat(40)
        val slots = setOf("f1", "f2")
        for (target in listOf("b".repeat(40), "", current.take(7))) {
            assertEquals(slots, AppUpdates.saveStatesNeedingConfirmation(target, emptySet(), current) { slots })
            assertTrue(AppUpdates.saveStatesNeedingConfirmation(target, emptySet(), current) { emptySet() }.isEmpty())
        }
    }

    @Test
    fun aNewlySavedSlotRequiresFreshConfirmation() {
        val current = "a".repeat(40)
        val target = "b".repeat(40)
        val before = setOf("f1")
        val after = before + "f2"
        assertTrue(AppUpdates.saveStatesNeedingConfirmation(target, before, current) { before }.isEmpty())
        assertEquals(after, AppUpdates.saveStatesNeedingConfirmation(target, before, current) { after })
    }

    @Test
    fun theStableBuildIsCurrentOnStable() {
        assertEquals(Offer.CURRENT, AppUpdates.offer(catalog, Follow(Channel.STABLE), me(stable.commit)))
    }

    @Test
    fun aPreviewPastStableIsAheadNotBehind() {
        assertEquals(Offer.AHEAD, AppUpdates.offer(catalog, Follow(Channel.STABLE), me("ddddddd999")))
    }

    @Test
    fun aNewerStableVersionIsAnUpdate() {
        assertEquals(
            Offer.UPDATE,
            AppUpdates.offer(catalog, Follow(Channel.STABLE), me("eeeeeee999", version = "0.1.9")),
        )
    }

    @Test
    fun previewMatchesItsShortShaAndOffersTheNewest() {
        assertEquals(Offer.CURRENT, AppUpdates.offer(catalog, Follow(Channel.NIGHTLY), me("bbbbbbb0123456789")))
        assertEquals(Offer.UPDATE, AppUpdates.offer(catalog, Follow(Channel.NIGHTLY), me(stable.commit)))
    }

    @Test
    fun testBuildsUpdateWithinTheirPrAndSwitchOtherwise() {
        assertEquals(Offer.UPDATE, AppUpdates.offer(catalog, Follow(Channel.TEST, 93), me("fffffff000", pr = 93)))
        assertEquals(Offer.SWITCH, AppUpdates.offer(catalog, Follow(Channel.TEST, 93), me(stable.commit)))
        assertEquals(Offer.SWITCH, AppUpdates.offer(catalog, Follow(Channel.NIGHTLY), me("ccccccc2", pr = 93)))
        assertEquals(Offer.GONE, AppUpdates.offer(catalog, Follow(Channel.TEST, 12), me("ccccccc2", pr = 12)))
    }

    @Test
    fun aTestBuildIsNeverThePreviewBuildOfTheSameCommit() {
        assertEquals(Offer.SWITCH, AppUpdates.offer(catalog, Follow(Channel.NIGHTLY), me("bbbbbbb", pr = 5)))
    }

    @Test
    fun versionsCompareByNumberNotText() {
        assertTrue(AppUpdates.compareVersions("0.10.0", "0.9.2") > 0)
        assertTrue(AppUpdates.compareVersions("v0.2.1", "0.2") > 0)
        assertEquals(0, AppUpdates.compareVersions("0.2", "0.2.0"))
    }

    @Test
    fun aVersionCodeDowngradeIsBlockedBeforeDownload() {
        val older = release("ddddddd", versionCode = 8)
        assertNotNull(AppUpdates.installBlock(older, me("eeeeeee", versionCode = 9)))
        assertNull(AppUpdates.installBlock(stable, me("eeeeeee", versionCode = 9)))
    }

    @Test
    fun theNonAdrenoTestBuildIsNeverReplacedByAnOfficialBuild() {
        val testBuild = AppUpdates.Installed("eeeeeee", 0, "0.2.0", 9, updatable = true, nonAdrenoTest = true)
        assertNotNull(AppUpdates.installBlock(stable, testBuild))
    }

    @Test
    fun aMissingVariantIsBlockedBeforeDownload() {
        val missing = release("ddddddd", withApk = false)
        assertNotNull(AppUpdates.installBlock(missing, me("eeeeeee")))
    }

    @Test
    fun previewHistoryCountsOnlyAnUnambiguousPublishedPreviewCommit() {
        val withHistory = AppUpdates.Catalog(stable, release("1111111"), emptyList(), 0L, recentPreview)
        val result = AppUpdates.previewHistory(withHistory, me("2".repeat(40), version = "0.3.0"))!!
        assertEquals(PreviewHistoryKind.BEHIND, result.kind)
        assertEquals(1, result.buildsBehind)
        assertEquals(listOf("Newest"), result.changes.map { it.title })
    }

    @Test
    fun currentPreviewHasNoRedundantChangeRows() {
        val withHistory = AppUpdates.Catalog(stable, release("1111111"), emptyList(), 0L, recentPreview)
        val result = AppUpdates.previewHistory(withHistory, me("1".repeat(40), version = "0.3.0"))!!
        assertEquals(PreviewHistoryKind.CURRENT, result.kind)
        assertTrue(result.changes.isEmpty())
    }

    @Test
    fun missingOrAmbiguousPreviewCommitsUseNeutralRecentHistory() {
        val withHistory = AppUpdates.Catalog(stable, release("1111111"), emptyList(), 0L, recentPreview)
        assertEquals(
            PreviewHistoryKind.RECENT,
            AppUpdates.previewHistory(withHistory, me("9".repeat(40), version = "0.3.0"))!!.kind,
        )

        val ambiguous = listOf(
            change("abcdef0" + "1".repeat(33), "First", 300L),
            change("abcdef0" + "2".repeat(33), "Second", 200L),
        )
        val ambiguousCatalog = AppUpdates.Catalog(stable, release("abcdef0"), emptyList(), 0L, ambiguous)
        val result = AppUpdates.previewHistory(ambiguousCatalog, me("abcdef0", version = "0.3.0"))!!
        assertEquals(PreviewHistoryKind.RECENT, result.kind)
        assertEquals(2, result.changes.size)
    }

    @Test
    fun prStableAndLocalBuildsDoNotGetPreviewDistance() {
        val withHistory = AppUpdates.Catalog(stable, release("1111111"), emptyList(), 0L, recentPreview)
        assertEquals(
            PreviewHistoryKind.RECENT,
            AppUpdates.previewHistory(withHistory, me("2".repeat(40), pr = 93, version = "0.3.0"))!!.kind,
        )
        assertEquals(
            PreviewHistoryKind.RECENT,
            AppUpdates.previewHistory(withHistory, me(stable.commit))!!.kind,
        )
        assertNull(AppUpdates.previewHistory(withHistory, me("2".repeat(40), version = "0.3.0", ciBuild = false)))
        assertEquals(
            PreviewHistoryKind.RECENT,
            AppUpdates.previewHistory(withHistory, me("2".repeat(40), version = "0.1.0"))!!.kind,
        )
    }

    @Test
    fun cachedPreviewHistorySurvivesRoundTrip() {
        val withHistory = AppUpdates.Catalog(stable, release("1111111"), emptyList(), 123L, recentPreview)
        val cached = AppUpdates.readCachedCatalog(AppUpdates.writeCatalog(withHistory))
        assertEquals(123L, cached.checkedAt)
        assertEquals(3, cached.recentPreviews.size)
        assertEquals("Newest", cached.recentPreviews.first().title)
        assertEquals(recentPreview.first().commit, cached.recentPreviews.first().commit)
    }

    @Test
    fun oldCachedCatalogWithoutPreviewHistoryRemainsReadable() {
        val cached = AppUpdates.readCachedCatalog(JSONObject().put("tests", JSONArray()).put("checkedAt", 123L))
        assertEquals(123L, cached.checkedAt)
        assertTrue(cached.recentPreviews.isEmpty())
    }

    private fun publishedCatalog(signer: String = BuildConfig.RELEASE_SIGNER): JSONObject {
        val raw = """
            {
              "schema": 1,
              "sourceRepo": "Droid-Deck/DroidDeck",
              "ciRepo": "Droid-Deck/DroidDeck-CI",
              "stable": null,
              "preview": {
                "tag": "main-deadbee",
                "title": "Preview",
                "summary": "",
                "commit": "deadbee1234567890",
                "pr": 0,
                "version": null,
                "versionCode": 9,
                "publishedAt": 1,
                "url": "https://github.com/Droid-Deck/DroidDeck-CI/releases/tag/main-deadbee",
                "apks": {
                  "com.droiddeck.launcher": {
                    "name": "DroidDeck-main-deadbee.apk",
                    "url": "https://github.com/Droid-Deck/DroidDeck-CI/releases/download/main-deadbee/DroidDeck-main-deadbee.apk",
                    "size": 10,
                    "sha256": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                    "packageName": "com.droiddeck.launcher",
                    "versionCode": 9,
                    "signerSha256": "__SIGNER__"
                  }
                }
              },
              "tests": []
            }
        """.trimIndent().replace("__SIGNER__", signer)
        return JSONObject(raw)
    }

    @Test
    fun publishedCatalogSelectsThisPackagesApk() {
        val parsed = AppUpdates.readPublishedCatalog(
            publishedCatalog(),
            "com.droiddeck.launcher",
            123L,
        )
        assertEquals("main-deadbee", parsed.preview!!.tag)
        assertEquals("com.droiddeck.launcher", parsed.preview!!.apk!!.packageName)
        assertEquals(9, parsed.preview!!.apk!!.versionCode)
        assertNull(parsed.preview!!.version)
        assertEquals(123L, parsed.checkedAt)
        assertTrue(parsed.recentPreviews.isEmpty())
    }

    @Test
    fun publishedCatalogReadsOptionalPreviewHistoryAndDeduplicates() {
        val first = "a".repeat(40)
        val newest = "b".repeat(40)
        val raw = publishedCatalog().put(
            "recentPreviews",
            JSONArray()
                .put(JSONObject().put("commit", first).put("title", "Older").put("summary", "Old").put("publishedAt", 1L))
                .put(JSONObject().put("commit", newest).put("title", "Newest").put("summary", "New").put("publishedAt", 2L))
                .put(JSONObject().put("commit", first).put("title", "Duplicate").put("summary", "Again").put("publishedAt", 3L))
                .put(JSONObject().put("commit", "shortsha").put("title", "Invalid")),
        )
        val parsed = AppUpdates.readPublishedCatalog(raw, "com.droiddeck.launcher", 123L)
        assertEquals(2, parsed.recentPreviews.size)
        assertEquals("Duplicate", parsed.recentPreviews.first().title)
        assertEquals(newest, parsed.recentPreviews.last().commit)
    }

    @Test
    fun publishedCatalogRejectsAnotherSigner() {
        try {
            AppUpdates.readPublishedCatalog(
                publishedCatalog("0".repeat(64)),
                "com.droiddeck.launcher",
                123L,
            )
            fail("wrong signer should be rejected")
        } catch (_: IOException) {
        }
    }

    @Test fun anOlderStableIsGuessedStableAndSaved() {
        val g = AppUpdates.guessFollow(catalog, me("eeeeeee999", version = "0.1.9"))
        assertEquals(AppUpdates.Channel.STABLE, g.follow.channel)
        assertTrue(g.certain)
    }

    @Test fun anOlderBuildInPreviewHistoryKeepsStableAsAnUncertainGuess() {
        val withHistory = AppUpdates.Catalog(stable, release("1111111"), emptyList(), 0L, recentPreview)
        val g = AppUpdates.guessFollow(withHistory, me("2".repeat(40), version = "0.1.0"))
        assertEquals(Channel.STABLE, g.follow.channel)
        assertFalse(g.certain)
    }

    @Test fun anOlderCataloguedBuildDoesNotPersistAGuessAndExplicitChoicesStillWin() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val preferences = context.getSharedPreferences("app_updates", android.content.Context.MODE_PRIVATE)
        preferences.edit().clear().commit()
        try {
            val installed = me("2".repeat(40), version = "0.1.0")
            val newerStable = release("0".repeat(40), version = "9999.0.0")
            val currentPreview = release(installed.commit)
            val newerCatalog = AppUpdates.Catalog(newerStable, currentPreview, emptyList(), 0L)
            assertEquals(Channel.STABLE, AppUpdates.follow(context, newerCatalog, installed).channel)
            assertNull(preferences.getString("channel", null))
            assertEquals(Channel.STABLE, AppUpdates.follow(context, null, installed).channel)
            assertNull(preferences.getString("channel", null))
            for (choice in listOf(Follow(Channel.STABLE), Follow(Channel.NIGHTLY), Follow(Channel.TEST, 93))) {
                AppUpdates.setFollow(context, choice)
                val actual = AppUpdates.follow(context, newerCatalog, installed)
                assertEquals(choice.channel, actual.channel)
                assertEquals(choice.pr, actual.pr)
            }
        } finally {
            preferences.edit().clear().commit()
        }
    }

    @Test fun runningTheCatalogStableIsCertainStable() {
        val g = AppUpdates.guessFollow(catalog, me(stable.commit))
        assertEquals(AppUpdates.Channel.STABLE, g.follow.channel)
        assertTrue(g.certain)
    }

    @Test fun aPublishedPreviewPastStableIsGuessedNightlyWithoutSaving() {
        val withHistory = AppUpdates.Catalog(stable, release("1111111"), emptyList(), 0L, recentPreview)
        val g = AppUpdates.guessFollow(withHistory, me("2".repeat(40), version = "0.3.0"))
        assertEquals(AppUpdates.Channel.NIGHTLY, g.follow.channel)
        assertFalse(g.certain)
    }

    @Test fun anUncataloguedNewerBuildStaysStableForNow() {
        val g = AppUpdates.guessFollow(catalog, me("9".repeat(40), version = "0.3.0"))
        assertEquals(AppUpdates.Channel.STABLE, g.follow.channel)
        assertFalse(g.certain)
        val offline = AppUpdates.guessFollow(null, me("9".repeat(40), version = "0.3.0"))
        assertEquals(AppUpdates.Channel.STABLE, offline.follow.channel)
        assertFalse(offline.certain)
    }

    @Test fun aPullRequestBuildIsCertainTest() {
        val g = AppUpdates.guessFollow(catalog, me("ccccccc2222222222222222222222222222222", pr = 93))
        assertEquals(AppUpdates.Channel.TEST, g.follow.channel)
        assertTrue(g.certain)
    }

    private fun preview(commit: String, committedAt: Long, versionCode: Int = 9) = AppUpdates.Release(
        "main-${commit.take(7)}", commit, "", commit, 0, null, versionCode, committedAt, "", apk(versionCode),
        committedAt = committedAt,
    )

    private val history = listOf(
        preview("1".repeat(40), 300L),
        preview("2".repeat(40), 200L),
        preview("3".repeat(40), 100L, versionCode = 8),
    )
    private val withHistory = AppUpdates.Catalog(stable, history.first(), emptyList(), 0L, previews = history)

    @Test
    fun previewOffersOnlyNewerBuildsAsUpdates() {
        val nightly = Follow(Channel.NIGHTLY)
        assertEquals(Offer.CURRENT, AppUpdates.offer(withHistory, nightly, me("1".repeat(40))))
        assertEquals(Offer.UPDATE, AppUpdates.offer(withHistory, nightly, me("2222222")))
        val newer = Installed("4".repeat(40), 0, "0.2.0", 9, updatable = true, committedAt = 400L)
        assertEquals(Offer.AHEAD, AppUpdates.offer(withHistory, nightly, newer))
        val older = Installed("5".repeat(40), 0, "0.2.0", 9, updatable = true, committedAt = 50L)
        assertEquals(Offer.UPDATE, AppUpdates.offer(withHistory, nightly, older))
    }

    @Test
    fun previewHistoryListsEveryBuildAndWhereTheInstalledOneSits() {
        val behind = AppUpdates.previewHistory(withHistory, me("2".repeat(40), ciBuild = false))!!
        assertEquals(PreviewHistoryKind.BEHIND, behind.kind)
        assertEquals(1, behind.installedIndex)
        assertEquals(3, behind.builds.size)
        assertEquals(PreviewHistoryKind.RECENT, AppUpdates.previewHistory(withHistory, me("9".repeat(40)))!!.kind)
    }

    @Test
    fun anOlderVersionCodePreviewCannotBeInstalledButASameCodeRollbackCan() {
        val mine = me("1".repeat(40))
        assertFalse(AppUpdates.installable(history[0], mine))
        assertTrue(AppUpdates.installable(history[1], mine))
        assertFalse(AppUpdates.installable(history[2], mine))
    }

    @Test
    fun aTestBuildBehindItsPrHeadIsFlaggedAndCountsLaterPreviews() {
        val test = AppUpdates.Release("pr-7", "t", "", "abcdef1", 7, null, 9, 150L, "", apk(), headCommit = "1234567890")
        assertTrue(test.newerCommitPushed)
        val current = AppUpdates.Release("pr-7", "t", "", "abcdef1", 7, null, 9, 150L, "", apk(), headCommit = "abcdef1234")
        assertFalse(current.newerCommitPushed)
        val rebuiltHigher = AppUpdates.Release("pr-7", "t", "", "abcdef1", 7, null, 10, 150L, "", apk(10))
        assertFalse(AppUpdates.isRunning(rebuiltHigher, me("abcdef1234", pr = 7)))
        assertTrue(AppUpdates.isRunning(current, me("abcdef1234", pr = 7)))
        assertEquals(2, AppUpdates.previewsSince(withHistory, test))
        val rebuilt = AppUpdates.Release("pr-7", "t", "", "abcdef1", 7, null, 9, 150L, "", apk(), builtAt = 250L)
        assertEquals(1, AppUpdates.previewsSince(withHistory, rebuilt))
    }

    @Test
    fun publishedCatalogReadsEveryPreviewWithItsAuthorAndKeepsThemInTheCache() {
        val entry = JSONObject(publishedCatalog().getJSONObject("preview").toString())
            .put("author", "maxjivi05").put("committedAt", 5L).put("mergedPr", 2602)
        val bad = JSONObject(entry.toString()).put("commit", "feedbee1234567").put("author", "not a login")
        val raw = publishedCatalog().put("previews", JSONArray().put(entry).put(bad))
        val parsed = AppUpdates.readPublishedCatalog(raw, "com.droiddeck.launcher", 1L)
        assertEquals(2, parsed.previews.size)
        assertEquals("maxjivi05", parsed.previews[0].author)
        assertEquals(2602, parsed.previews[0].linkedPr)
        assertEquals("", parsed.previews[1].author)
        val cached = AppUpdates.readCachedCatalog(AppUpdates.writeCatalog(parsed))
        assertEquals(2, cached.previews.size)
        assertEquals(5L, cached.previews[0].committedAt)
    }

    @Test
    fun aCatalogWithoutTheFullListStillOffersItsNewestPreview() {
        val parsed = AppUpdates.readPublishedCatalog(publishedCatalog(), "com.droiddeck.launcher", 1L)
        assertEquals(listOf("main-deadbee"), parsed.previewBuilds.map { it.tag })
    }
}
