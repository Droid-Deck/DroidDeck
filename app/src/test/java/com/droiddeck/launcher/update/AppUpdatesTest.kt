package com.droiddeck.launcher.update

import com.droiddeck.launcher.BuildConfig
import com.droiddeck.launcher.artifact.RepositorySources
import com.droiddeck.launcher.artifact.GitHubArtifacts
import com.droiddeck.launcher.R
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
import org.junit.Assert.assertSame
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.HttpURLConnection

@RunWith(RobolectricTestRunner::class)
class AppUpdatesTest {
    private fun apk(versionCode: Int = 9, signer: String = BuildConfig.RELEASE_SIGNER) = AppUpdates.Apk(
        "DroidDeck.apk",
        "https://github.com/Droid-Deck/DroidDeck-CI/releases/download/t/DroidDeck.apk",
        10,
        "a".repeat(64),
        "com.droiddeck.launcher",
        versionCode,
        signer,
    )

    private fun release(
        commit: String,
        pr: Int = 0,
        version: String? = null,
        versionCode: Int = 9,
        withApk: Boolean = true,
        signer: String = BuildConfig.RELEASE_SIGNER,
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
        if (withApk) apk(versionCode, signer) else null,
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
        updatable: Boolean = true,
        signers: Set<String> = if (updatable) setOf(BuildConfig.RELEASE_SIGNER) else emptySet(),
        lineage: Set<String> = emptySet(),
    ) = Installed(commit, pr, version, versionCode, updatable, ciBuild = ciBuild,
        signerDigests = signers, signerLineageDigests = lineage)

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
    fun signerPreflightBlocksLocalBuildsButDefersTrustedRotationToApkVerification() {
        val rotated = "0".repeat(64)
        val candidate = release("ddddddd", signer = rotated)
        val trusted = me("eeeeeee", signers = setOf(BuildConfig.RELEASE_SIGNER))
        assertEquals(AppUpdates.SignerCompatibility.NEEDS_APK_LINEAGE,
            AppUpdates.signerCompatibility(candidate.apk!!, trusted))
        assertNull(AppUpdates.installBlock(candidate, trusted))

        val local = me("eeeeeee", updatable = false, signers = setOf("f".repeat(64)))
        assertEquals(AppUpdates.SignerCompatibility.INCOMPATIBLE,
            AppUpdates.signerCompatibility(candidate.apk!!, local))
        assertNotNull(AppUpdates.installBlock(candidate, local))
        val localCandidate = release("ddddddd", signer = "f".repeat(64))
        assertEquals(AppUpdates.SignerCompatibility.INCOMPATIBLE,
            AppUpdates.signerCompatibility(localCandidate.apk!!, local))
        assertNotNull(AppUpdates.installBlock(localCandidate, local))
    }

    @Test
    fun installedTrustAcceptsTheEmbeddedSignerInLineageButRejectsASibling() {
        val root = "1".repeat(64)
        val embedded = "2".repeat(64)
        val sibling = "3".repeat(64)
        assertTrue(AppUpdates.trustedInstalledIdentity(
            SelfInstaller.VerifiedIdentity(setOf(root), setOf(root, embedded)), embedded,
        ))
        assertFalse(AppUpdates.trustedInstalledIdentity(
            SelfInstaller.VerifiedIdentity(setOf(sibling), setOf(root, sibling)), embedded,
        ))
    }

    @Test
    fun completedSignerVerificationPublishesANewInstalledSnapshot() {
        val before = AppUpdates.signerRevision
        val identity = SelfInstaller.VerifiedIdentity(setOf(BuildConfig.RELEASE_SIGNER), emptySet())
        try {
            AppUpdates.applyInstalledSignerIdentity(identity, true)
            val installed = AppUpdates.installed()
            assertEquals(before + 1, installed.signerRevision)
            assertTrue(installed.updatable)
            assertEquals(identity.current, installed.signerDigests)
        } finally {
            AppUpdates.applyInstalledSignerIdentity(SelfInstaller.VerifiedIdentity(emptySet(), emptySet()), false)
        }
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
    fun apkUrlsAllowGitHubRepositoryCaseDifferencesButRequireTheDeclaredRelease() {
        val raw = publishedCatalog().put("ciRepo", "droid-deck/droiddeck-ci")
        val pkg = "com.droiddeck.launcher"
        val apk = raw.getJSONObject("preview").getJSONObject("apks").getJSONObject(pkg)
        val url = apk.getString("url")
        assertEquals(url, AppUpdates.readPublishedCatalog(raw, pkg, 1).preview!!.apk!!.url)
        for (invalid in listOf(
            url.replace("https://", "http://"), url.replace("github.com/", "github.com.example/"),
            url.replace("DroidDeck-CI/", "DroidDeck-CI-other/"), url.replace("/download/", "/tag/"),
            url.replace("/main-deadbee/", "/other/"), url.replace(".apk", "-other.apk"),
        )) {
            apk.put("url", invalid)
            assertTrue(invalid, runCatching { AppUpdates.readPublishedCatalog(raw, pkg, 1) }.isFailure)
        }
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
    fun publishedCatalogRejectsMalformedSigner() {
        try {
            AppUpdates.readPublishedCatalog(
                publishedCatalog("not-a-sha256"),
                "com.droiddeck.launcher",
                123L,
            )
            fail("wrong signer should be rejected")
        } catch (_: IOException) {
        }
    }

    @Test
    fun officialCatalogCanDeclareARotatedSignerForApkLineageVerification() {
        val rotated = "0".repeat(64)
        val parsed = AppUpdates.readPublishedCatalog(
            publishedCatalog(rotated),
            "com.droiddeck.launcher",
            123L,
        )
        val release = parsed.preview!!
        assertEquals(rotated, release.apk!!.signerSha256)
        val trusted = me("eeeeeee", signers = setOf(BuildConfig.RELEASE_SIGNER))
        assertEquals(AppUpdates.SignerCompatibility.NEEDS_APK_LINEAGE,
            AppUpdates.signerCompatibility(release.apk!!, trusted))
        assertNull(AppUpdates.installBlock(release, trusted))
    }

    @Test
    fun customCatalogIsBoundToTheSelectedRepositoryAndCarriesItsSource() {
        val raw = publishedCatalog("0".repeat(64))
            .put("sourceRepo", "example/DroidDeck")
            .put("ciRepo", "example/DroidDeck-CI")
        raw.getJSONObject("preview").getJSONObject("apks").getJSONObject("com.droiddeck.launcher")
            .put("url", "https://github.com/example/DroidDeck-CI/releases/download/main-deadbee/DroidDeck-main-deadbee.apk")
        val parsed = AppUpdates.readPublishedCatalog(
            raw, "com.droiddeck.launcher", 123L,
            expectedSourceRepo = null,
            expectedCiRepo = "example/DroidDeck-CI",
            sourceId = "source-1",
        )
        assertEquals("source-1", parsed.sourceId)
        assertEquals("0".repeat(64), parsed.preview!!.apk!!.signerSha256)
    }

    @Test
    fun legacyOfficialCacheCannotBecomeACustomSourcesCatalog() {
        val context = RuntimeEnvironment.getApplication()
        val official = AppUpdates.sources(context).single()
        val custom = RepositorySources.source("example/droiddeck-ci")
        AppUpdates.saveSources(context, listOf(official.copy(hidden = true), custom))
        context.getSharedPreferences("app_updates", 0).edit()
            .putString("catalog", AppUpdates.writeCatalog(catalog).toString())
            .commit()
        assertNull(AppUpdates.cached(context, custom.id))
        AppUpdates.saveSources(context, AppUpdates.sources(context).map {
            if (it.id == official.id) it.copy(hidden = false) else it
        })
        assertNotNull(AppUpdates.cached(context, official.id))
        assertFalse(context.getSharedPreferences("app_updates", 0).contains("catalog"))

        val main = AppUpdates.saveSources(context, AppUpdates.sources(context).map {
            if (it.id == official.id) it.copy(catalogBranch = "main") else it
        }).single { it.id == official.id }
        context.getSharedPreferences("app_updates", 0).edit()
            .remove(AppUpdates.catalogCacheKey(main))
            .putString("catalog:${official.id}", AppUpdates.writeCatalog(catalog).toString())
            .commit()
        assertNotNull(AppUpdates.cached(context, official.id))
        assertTrue(context.getSharedPreferences("app_updates", 0).contains(AppUpdates.catalogCacheKey(main)))
        assertFalse(context.getSharedPreferences("app_updates", 0).contains("catalog:${official.id}"))
    }

    @Test
    fun pendingPermissionUsesTheReparsedOfferOnlyWhenTheSourceChannelAndApkStillMatch() {
        val selected = Follow(Channel.TEST, 93, "source-1")
        val pending = AppUpdates.PendingInstall(selected, "dev", catalog.tests.single())
        fun parsed(json: JSONObject = AppUpdates.writeCatalog(catalog)) =
            AppUpdates.readCachedCatalog(json, selected.sourceId, "dev")
        val fresh = parsed()
        assertSame(fresh.tests.single(), pending.resolve(fresh, selected))
        assertNull(pending.resolve(fresh, selected.copy(channel = Channel.STABLE)))
        assertNull(pending.resolve(fresh, selected.copy(pr = 94)))
        assertNull(pending.resolve(fresh, selected.copy(sourceId = "source-2")))
        assertNull(pending.resolve(AppUpdates.readCachedCatalog(AppUpdates.writeCatalog(catalog), "source-2", "dev"), selected))
        assertNull(pending.resolve(AppUpdates.readCachedCatalog(AppUpdates.writeCatalog(catalog), selected.sourceId, "other"), selected))
        assertNull(pending.resolve(parsed(JSONObject()), selected))
        for ((key, value) in listOf("commit" to "bbbbbbb", "tag" to "replacement", "pr" to 94)) {
            val json = AppUpdates.writeCatalog(catalog)
            json.getJSONArray("tests").getJSONObject(0).put(key, value)
            assertNull(key, pending.resolve(parsed(json), selected))
        }
        for ((key, value) in listOf("url" to "https://github.com/other", "sha256" to "b".repeat(64),
            "signerSha256" to "c".repeat(64), "packageName" to "other", "versionCode" to 10)) {
            val json = AppUpdates.writeCatalog(catalog)
            json.getJSONArray("tests").getJSONObject(0).getJSONObject("apk").put(key, value)
            assertNull(key, pending.resolve(parsed(json), selected))
        }
        val history = AppUpdates.Catalog(stable, release("bbbbbbb"), emptyList(), 0L,
            sourceId = selected.sourceId, previews = listOf(release("bbbbbbb"), release("aaaaaaa")))
        val follow = Follow(Channel.NIGHTLY, sourceId = selected.sourceId)
        val older = AppUpdates.PendingInstall(follow, "dev", history.previewBuilds.last())
        val reparsed = parsed(AppUpdates.writeCatalog(history))
        assertSame(reparsed.previewBuilds.last(), older.resolve(reparsed, follow))
    }

    @Test
    fun checkingAnAlternateBranchDoesNotConsumeTheLegacyCompiledFeed() {
        val context = RuntimeEnvironment.getApplication()
        val official = AppUpdates.sources(context).single()
        val prefs = context.getSharedPreferences("app_updates", 0)
        val other = if (BuildConfig.UPDATE_CATALOG_BRANCH == "dev") "other" else "dev"
        prefs.edit().putString("catalog", AppUpdates.writeCatalog(catalog).toString()).commit()
        AppUpdates.saveSources(context, listOf(official.copy(catalogBranch = other)))
        assertNull(AppUpdates.cached(context, official.id))
        assertTrue(prefs.contains("catalog"))
        AppUpdates.saveSources(context, listOf(official))
        assertEquals(stable.tag, AppUpdates.cached(context, official.id)?.stable?.tag)
        assertFalse(prefs.contains("catalog"))
    }

    @Test
    fun compiledBranchAppliesOnlyWhenTheOfficialBranchIsBlank() {
        val official = RepositorySources.source("Droid-Deck/DroidDeck-CI")
        val fork = RepositorySources.source("example/droiddeck-ci")
        assertEquals("main", AppUpdates.catalogRef(official, "main"))
        assertEquals("vendor", AppUpdates.catalogRef(official, "vendor"))
        assertEquals("main", AppUpdates.catalogRef(official.copy(catalogBranch = "main"), "vendor"))
        assertEquals("dev", AppUpdates.catalogRef(official.copy(catalogBranch = "dev"), "vendor"))
        assertNull(AppUpdates.catalogRef(fork, "vendor"))
        assertEquals("fork-release", AppUpdates.catalogRef(fork.copy(catalogBranch = "fork-release"), "vendor"))
    }

    @Test
    fun officialCatalogUsesItsCompiledFeedAndForksUseTheirOwnDefault() {
        val context = RuntimeEnvironment.getApplication()
        val official = AppUpdates.sources(context).single()
        val custom = RepositorySources.source("example/droiddeck-ci")
        AppUpdates.saveSources(context, listOf(official, custom))
        val compiled = BuildConfig.UPDATE_CATALOG_BRANCH
        assertEquals(AppUpdates.catalogCacheKey(official.copy(catalogBranch = compiled)), AppUpdates.catalogCacheKey(official))
        assertTrue(AppUpdates.catalogCacheKey(custom).endsWith(":default"))
        val production = GitHubArtifacts.openConnection
        val queries = mutableListOf<String?>()
        try {
            GitHubArtifacts.clearRateLimits()
            GitHubArtifacts.openConnection = { url ->
                val repo = if (url.path.startsWith("/repos/")) url.path.removePrefix("/repos/") else
                    if (url.path.contains("/123/")) official.repository else custom.repository
                val body = if (url.path.startsWith("/repos/")) {
                    JSONObject().put("id", if (repo == official.repository) 123 else 456).put("full_name", repo)
                } else {
                    queries.add(url.query)
                    val bytes = JSONObject().put("schema", 1).put("ciRepo", repo)
                        .put("sourceRepo", "Droid-Deck/DroidDeck").toString().toByteArray()
                    JSONObject().put("type", "file").put("path", "catalog.json").put("encoding", "base64")
                        .put("size", bytes.size).put("content", android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP))
                }.toString().toByteArray()
                object : HttpURLConnection(url) {
                    override fun connect() {}
                    override fun disconnect() {}
                    override fun usingProxy() = false
                    override fun getResponseCode() = 200
                    override fun getInputStream() = ByteArrayInputStream(body)
                }
            }
            AppUpdates.refresh(context, official.id)
            AppUpdates.refresh(context, custom.id)
            val rows = AppUpdates.sources(context).map { if (it.id == custom.id) it.copy(catalogBranch = "dev") else it }
            AppUpdates.saveSources(context, rows)
            assertEquals("dev", AppUpdates.refresh(context, custom.id).catalogBranch)
            assertEquals("dev", AppUpdates.cached(context, custom.id)?.catalogBranch)
            assertEquals(listOf("ref=$compiled", null, "ref=dev"), queries)
        } finally {
            GitHubArtifacts.openConnection = production
            GitHubArtifacts.clearRateLimits()
        }
    }

    @Test
    fun anEmptySavedSourceFallsBackToTheFirstVisibleSource() {
        val context = RuntimeEnvironment.getApplication()
        val original = AppUpdates.sources(context)
        val prefs = context.getSharedPreferences("app_updates", 0)
        try {
            val visible = AppUpdates.saveSources(context, original.map { it.copy(hidden = false) }).first()
            prefs.edit().clear().putString("channel", "nightly").putString("source", "").commit()
            assertEquals(Follow(Channel.NIGHTLY, sourceId = visible.id), AppUpdates.follow(context, null))
        } finally {
            prefs.edit().clear().commit()
            AppUpdates.saveSources(context, original)
        }
    }

    @Test
    fun anEmptyFollowInputPreservesTheExistingSourceSelection() {
        val context = RuntimeEnvironment.getApplication()
        val original = AppUpdates.sources(context)
        val prefs = context.getSharedPreferences("app_updates", 0)
        try {
            val custom = RepositorySources.source("example/updates")
            AppUpdates.saveSources(context, original + custom)
            prefs.edit().clear().commit()
            AppUpdates.setFollow(context, Follow(Channel.STABLE, sourceId = custom.id))
            AppUpdates.setFollow(context, Follow(Channel.TEST, 93))
            assertEquals(custom.id, prefs.getString("source", null))
            assertEquals(Follow(Channel.TEST, 93, custom.id), AppUpdates.follow(context, null))
        } finally {
            prefs.edit().clear().commit()
            AppUpdates.saveSources(context, original)
        }
    }

    @Test
    fun noVisibleSourceStaysEmptyUntilOneBecomesVisible() {
        val context = RuntimeEnvironment.getApplication()
        val original = AppUpdates.sources(context)
        val prefs = context.getSharedPreferences("app_updates", 0)
        try {
            AppUpdates.saveSources(context, original.map { it.copy(hidden = true) })
            prefs.edit().clear().commit()
            AppUpdates.setFollow(context, Follow(Channel.TEST, 93))
            assertFalse(prefs.contains("source"))
            assertEquals(Follow(Channel.TEST, 93), AppUpdates.follow(context, null))
            val visible = AppUpdates.saveSources(context, original.map { it.copy(hidden = false) }).first()
            assertEquals(Follow(Channel.TEST, 93, visible.id), AppUpdates.follow(context, null))
        } finally {
            prefs.edit().clear().commit()
            AppUpdates.saveSources(context, original)
        }
    }

    @Test
    fun aSavedHiddenSourceIsNotSilentlyReplacedByAnotherVisibleSource() {
        val context = RuntimeEnvironment.getApplication()
        val original = AppUpdates.sources(context)
        val prefs = context.getSharedPreferences("app_updates", 0)
        try {
            val hidden = original.first().copy(hidden = true)
            val custom = RepositorySources.source("example/updates")
            AppUpdates.saveSources(context, original.map { it.copy(hidden = true) } + custom)
            prefs.edit().clear().commit()
            AppUpdates.setFollow(context, Follow(Channel.STABLE, sourceId = hidden.id))
            AppUpdates.setFollow(context, Follow(Channel.NIGHTLY))
            assertEquals(Follow(Channel.NIGHTLY, sourceId = hidden.id), AppUpdates.follow(context, null))
        } finally {
            prefs.edit().clear().commit()
            AppUpdates.saveSources(context, original)
        }
    }

    @Test
    fun catalogCachesAreIsolatedByBranchAndReuseTheSameSelectionWhenReturning() {
        val context = RuntimeEnvironment.getApplication()
        val original = AppUpdates.sources(context).single()
        val preferences = context.getSharedPreferences("app_updates", 0)
        preferences.edit().putString(
            AppUpdates.catalogCacheKey(original), AppUpdates.writeCatalog(catalog).toString(),
        ).commit()
        AppUpdates.setFollow(context, Follow(Channel.TEST, 93, original.id))

        val alternate = if (BuildConfig.UPDATE_CATALOG_BRANCH == "dev") "other" else "dev"
        val dev = AppUpdates.saveSources(context, listOf(original.copy(catalogBranch = alternate))).single()
        assertNull(AppUpdates.cached(context, dev.id))
        assertEquals(Follow(Channel.TEST, 93, original.id), AppUpdates.follow(context, null))
        preferences.edit().putString(
            AppUpdates.catalogCacheKey(dev), AppUpdates.writeCatalog(catalog).toString(),
        ).commit()
        assertNotNull(AppUpdates.cached(context, dev.id))

        val restored = AppUpdates.saveSources(context, listOf(dev.copy(catalogBranch = null))).single()
        assertNotNull(AppUpdates.cached(context, restored.id))
        assertEquals(Follow(Channel.TEST, 93, original.id), AppUpdates.follow(context, null))
    }

    @Test
    fun branchChangeAfterParsingRejectsTheStaleCatalogBeforeCacheCommit() {
        val context = RuntimeEnvironment.getApplication()
        val source = AppUpdates.sources(context).single()
        val preferences = context.getSharedPreferences("app_updates", 0)
        val previous = AppUpdates.writeCatalog(AppUpdates.Catalog(stable, null, emptyList(), 17L)).toString()
        preferences.edit().putString(AppUpdates.catalogCacheKey(source), previous).commit()
        val generation = RepositorySources.generation(context, AppUpdates.SOURCE_SCOPE, AppUpdates.sourceBuiltIns())
        val alternate = if (BuildConfig.UPDATE_CATALOG_BRANCH == "dev") "other" else "dev"
        val dev = AppUpdates.saveSources(context, listOf(source.copy(catalogBranch = alternate))).single()

        assertTrue(runCatching { AppUpdates.cacheCatalog(context, source, generation, catalog) }.isFailure)
        assertEquals(previous, preferences.getString(AppUpdates.catalogCacheKey(source), null))
        assertFalse(preferences.contains(AppUpdates.catalogCacheKey(dev)))
    }

    @Test
    fun missingCatalogDoesNotOverrideAutomaticChannelInference() {
        val context = RuntimeEnvironment.getApplication()
        val preferences = context.getSharedPreferences("app_updates", 0)
        preferences.edit().clear().commit()
        try {
            val installed = me("bbbbbbb", version = "0.3.0")
            val provisional = AppUpdates.follow(context, null, installed)
            assertEquals(Channel.STABLE, provisional.channel)
            assertEquals(AppUpdates.sources(context).single().id, provisional.sourceId)
            assertFalse(preferences.contains("channel"))

            val inferred = AppUpdates.follow(context, catalog, installed)
            assertEquals(Channel.NIGHTLY, inferred.channel)
            assertEquals(provisional.sourceId, inferred.sourceId)
            assertFalse(preferences.contains("channel"))
            assertEquals(provisional, AppUpdates.follow(context, null, installed))
            AppUpdates.setFollow(context, inferred)
            assertEquals(inferred, AppUpdates.follow(context, null, installed))
        } finally {
            preferences.edit().clear().commit()
        }
    }

    @Test
    fun missingCatalogAndRateLimitReportDifferentErrorsAndPreserveCachedUpdate() {
        val context = RuntimeEnvironment.getApplication()
        val source = AppUpdates.saveSources(
            context, listOf(AppUpdates.sources(context).single().copy(catalogBranch = "dev")),
        ).single()
        val cachedJson = AppUpdates.writeCatalog(catalog).toString()
        val prefs = context.getSharedPreferences("app_updates", 0)
        prefs.edit().putString(AppUpdates.catalogCacheKey(source), cachedJson).commit()
        val production = GitHubArtifacts.openConnection
        try {
            for (status in listOf(404, 429)) {
                GitHubArtifacts.clearRateLimits()
                GitHubArtifacts.openConnection = { url -> object : HttpURLConnection(url) {
                    override fun connect() {}
                    override fun disconnect() {}
                    override fun usingProxy() = false
                    override fun getResponseCode() = status
                } }
                val error = runCatching { AppUpdates.refresh(context, source.id) }.exceptionOrNull()!!
                if (status == 404) assertEquals(context.getString(R.string.sources_update_catalog_missing), error.message)
                else assertTrue(GitHubArtifacts.isRateLimited(error))
                assertEquals(cachedJson, prefs.getString(AppUpdates.catalogCacheKey(source), null))
                assertEquals(catalog.stable!!.tag, AppUpdates.cached(context, source.id)!!.stable!!.tag)
            }
            GitHubArtifacts.clearRateLimits()
            GitHubArtifacts.openConnection = { throw IOException("offline") }
            assertTrue(runCatching { AppUpdates.refresh(context, source.id) }.exceptionOrNull() is IOException)
            assertEquals(cachedJson, prefs.getString(AppUpdates.catalogCacheKey(source), null))
            assertEquals(catalog.stable!!.tag, AppUpdates.cached(context, source.id)!!.stable!!.tag)
        } finally {
            GitHubArtifacts.openConnection = production
            GitHubArtifacts.clearRateLimits()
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
