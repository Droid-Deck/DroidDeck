package com.droiddeck.launcher.gameport.core.steam.session

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/steam/session/AndroidGameCatalog.kt

import com.droiddeck.launcher.gameport.core.model.Artwork
import kotlinx.coroutines.flow.flow
import android.util.Log
import com.droiddeck.launcher.gameport.core.model.AgePolicy
import com.droiddeck.launcher.gameport.core.model.AndroidApp
import com.droiddeck.launcher.gameport.core.model.AndroidBuild
import com.droiddeck.launcher.gameport.core.model.AppKind
import com.droiddeck.launcher.gameport.core.model.AndroidDepot
import com.droiddeck.launcher.gameport.core.model.DlcContent
import com.droiddeck.launcher.gameport.core.model.SaveRule
import com.droiddeck.launcher.gameport.core.model.Game
import com.droiddeck.launcher.gameport.core.model.Library
import com.droiddeck.launcher.gameport.core.model.Ownership
import com.droiddeck.launcher.gameport.core.model.ScanProgress
import com.droiddeck.launcher.gameport.core.model.UpdateChannel
import com.droiddeck.launcher.gameport.core.model.UpdateChannels
import com.droiddeck.launcher.gameport.core.steam.cache.CACHE_VERSION
import com.droiddeck.launcher.gameport.core.steam.cache.CachedDepot
import com.droiddeck.launcher.gameport.core.steam.cache.CachedDlcApp
import com.droiddeck.launcher.gameport.core.steam.cache.CachedGame
import com.droiddeck.launcher.gameport.core.steam.cache.CachedLibrary
import com.droiddeck.launcher.gameport.core.steam.cache.CachedChannel
import com.droiddeck.launcher.gameport.core.steam.cache.CachedSaveRule
import com.droiddeck.launcher.gameport.core.steam.cache.LibraryCacheStore
import com.droiddeck.launcher.gameport.core.steam.cache.SaveRulesChange
import `in`.dragonbra.javasteam.steam.handlers.steamapps.PICSRequest
import `in`.dragonbra.javasteam.types.KeyValue
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.future.await
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit

/**
 * Finds the games of the signed-in account that ship a native Android build (a depot tagged
 * `oslist=android`, the Steam Frame / Lepton builds), following Steam's PICS chain:
 * licenses -> packages -> app ids -> app info.
 *
 * Speed comes from three things: a disk cache (known packages and inspected apps are not asked
 * again, and the cached list is shown at once), batched requests, and chunks running in parallel.
 */
internal fun SteamSession.androidGames(
    cacheStore: LibraryCacheStore,
    /** The apps the public catalogue says have an Android build (see [com.droiddeck.launcher.gameport.core.steam.KnownAndroidApps]): read first, and all the list needs; null reads every app, as before. */
    known: Set<Int>? = null,
    now: () -> Long = System::currentTimeMillis,
): Flow<Library> = channelFlow {
    val startedAt = now()
    val licenses = licenses.filterNotNull().first()
    Log.d(TAG, "licenses: ${licenses.size} after ${now() - startedAt} ms")
    val me = accountId
    val cached = cacheStore.load(me)
    val cacheIsFresh = cached != null && now() - cached.savedAt < CACHE_TTL_MS

    val packageApps = HashMap<Int, List<Int>>(cached?.packageApps.orEmpty())
    val checkedApps = HashSet<Int>(if (cacheIsFresh) cached!!.checkedApps else emptySet())
    val games = HashMap<Int, CachedGame>()
    cached?.games?.forEach { games[it.appId] = it }
    val dlcNames = HashMap<Int, String>(cached?.dlcNames.orEmpty())
    val dlcApps = HashMap<Int, CachedDlcApp>()
    cached?.dlcApps?.forEach { dlcApps[it.appId] = it }
    // The save rules of the games as an earlier version read them (a cache of another shape is not shown, but it still says what was known): a game whose rules are read
    // differently now is noted, for the sync to compare its two sides afresh instead of trusting what it agreed on under the old rules.
    val knownRules: Map<Int, List<CachedSaveRule>> = if (cached == null) cacheStore.loadPrevious(me)?.games?.associate { it.appId to it.saveRules }.orEmpty() else emptyMap()
    val rulesChanged = HashSet<Int>(cached?.rulesChanged.orEmpty())

    val ownersOfPackage = licenses.groupBy({ it.packageID }, { it.ownerAccountID.toLong() })
    val ownedPackages = licenses.filter { it.ownerAccountID.toLong() == me }.map { it.packageID }.toSet()
    val packageIds = licenses.map { it.packageID }.toSet()
    val lock = Mutex()
    // True once what every licence grants is known (or was asked for): only then can a game be said to be granted by none.
    var grantsRead = false

    // The games read before that no licence grants. Null while what the licences grant is not all known.
    fun goneGames(): List<CachedGame>? {
        if (!grantsRead && (packageIds.isEmpty() || !packageIds.all { it in packageApps })) return null
        val granted = packageIds.flatMapTo(HashSet()) { packageApps[it].orEmpty() }
        return games.values.filter { it.appId !in granted }
    }

    // Rebuilt from the licenses on every emission, so a lost family share disappears at once.
    fun snapshot(scanning: Boolean, scan: ScanProgress? = null): Library {
        val owned = HashSet<Int>()
        val visible = HashSet<Int>()
        val owners = HashMap<Int, MutableSet<Long>>()
        for (pkg in packageIds) {
            val apps = packageApps[pkg] ?: continue
            visible += apps
            if (pkg in ownedPackages) owned += apps
            ownersOfPackage[pkg]?.let { who -> apps.forEach { owners.getOrPut(it) { linkedSetOf() } += who } }
        }
        // When each game came into the account: the earliest date of the licences that grant it.
        val added = HashMap<Int, Long>()
        for (license in licenses) {
            val grants = packageApps[license.packageID] ?: continue
            val at = license.timeCreated.time / 1000
            grants.forEach { app -> added.merge(app, at) { a, b -> minOf(a, b) } }
        }
        val gone = goneGames().orEmpty()
        return libraryOf(games.values.filter { it.appId in visible }, owned, visible, dlcNames, scanning, dlcApps.values, scan, owners, added, gone)
    }

    fun persist() = cacheStore.save(
        me,
        CachedLibrary(CACHE_VERSION, now(), packageApps.toMap(), checkedApps.toSet(), games.values.toList(), dlcNames.toMap(), dlcApps.values.toList(), rulesChanged.toSet(),
            // Kept for the reading without a connection, which has no licence to go by.
            gone = goneGames()?.mapTo(HashSet()) { it.appId } ?: cached?.gone.orEmpty()),
    )

    val unknownPackages = packageIds.filter { it !in packageApps }
    if (cached != null) send(snapshot(scanning = unknownPackages.isNotEmpty() || !cacheIsFresh))

    val semaphore = Semaphore(PARALLEL_REQUESTS)
    // The packages Steam answered about, the unknown ones included: an answer that misses some says nothing about what they grant.
    val answered = HashSet<Int>()

    // 1. Packages we have not seen: which apps do they grant?
    val requests = licenses.distinctBy { it.packageID }.filter { it.packageID in unknownPackages }
        .map { PICSRequest(it.packageID, it.accessToken) }
    requests.chunked(PICS_CHUNK).map { chunk ->
        async {
            semaphore.withPermit {
                val result = apps.picsGetProductInfo(emptyList(), chunk).await()
                lock.withLock {
                    for (callback in result.results) {
                        answered += callback.unknownPackages
                        for (pkg in callback.packages.values) {
                            answered += pkg.id
                            packageApps[pkg.id] = pkg.keyValues["appids"].children.map { it.asInteger() }
                        }
                    }
                }
            }
        }
    }.awaitAll()

    grantsRead = packageIds.isNotEmpty() && requests.all { it.id in answered }
    Log.d(TAG, "packages resolved: ${requests.size} asked, ${packageApps.size} known, at ${now() - startedAt} ms")

    // 2. Apps we have not inspected yet: is there an Android depot? The ones the public catalogue lists come first and are all the library shows (a few dozen out of the
    // thousands of apps an account holds), so the games are there within seconds; the others are read afterwards, quietly, in case one is not in the catalogue yet.
    val toInspect = packageApps.entries.filter { it.key in packageIds }.flatMap { it.value }.distinct()
        .filter { it !in checkedApps }
    val urgent = if (known == null) toInspect else toInspect.filter { it in known }
    val later = if (known == null) emptyList() else toInspect.filter { it !in known }
    var inspected = 0

    /** Reads [chunk] and keeps its Android builds. With a [total] the library says how far the games have got; without one (the quiet read) it only says so when something was found. */
    suspend fun inspectChunk(chunk: List<Int>, total: Int?, gate: Semaphore) {
        gate.withPermit {
            val tokens = apps.picsGetAccessTokens(chunk, emptyList()).await().appTokens
            val chunkStart = now()
            val result = apps.picsGetProductInfo(chunk.map { PICSRequest(it, tokens[it] ?: 0L) }, emptyList()).await()
            Log.d(TAG, "app chunk of ${chunk.size}: ${now() - chunkStart} ms, ${result.results.sumOf { it.apps.size }} apps, ${result.results.sumOf { it.unknownApps.size }} unknown")
            lock.withLock {
                val before = games.size + dlcApps.size
                for (callback in result.results) {
                    for (app in callback.apps.values) {
                        checkedApps += app.id
                        app.keyValues.toAndroidGame(app.id)?.let { game ->
                            if (SaveRulesChange.differ(games[app.id]?.saveRules ?: knownRules[app.id], game.saveRules)) rulesChanged += app.id
                            games[app.id] = game
                        }
                        app.keyValues.toAndroidDlc(app.id)?.let { dlc -> dlcApps[app.id] = dlc; dlcNames[app.id] = dlc.name }
                    }
                }
                // Saved at each block, not only at the end: a scan that is cancelled (another one starts, the headset sleeps) resumes with what it already read.
                persist()
                if (total != null) {
                    inspected += chunk.size
                    send(snapshot(scanning = true, scan = ScanProgress(inspected, total)))
                } else if (games.size + dlcApps.size != before) {
                    send(snapshot(scanning = false))
                }
            }
        }
    }

    if (urgent.isNotEmpty()) send(snapshot(scanning = true, scan = ScanProgress(0, urgent.size)))
    // Small blocks for the games, so the figure moves block after block instead of staying still until the first big one is done.
    urgent.chunked(if (known == null) PICS_CHUNK else URGENT_CHUNK).map { chunk -> async { inspectChunk(chunk, urgent.size, semaphore) } }.awaitAll()

    // 3. Names of the DLC that games' depots belong to, so they can be listed.
    val unnamedDlc = games.values.flatMap { g -> g.depots.mapNotNull { it.dlcAppId } }.distinct().filter { it !in dlcNames }
    unnamedDlc.chunked(PICS_CHUNK).forEach { chunk ->
        val tokens = apps.picsGetAccessTokens(chunk, emptyList()).await().appTokens
        val result = apps.picsGetProductInfo(chunk.map { PICSRequest(it, tokens[it] ?: 0L) }, emptyList()).await()
        for (callback in result.results) {
            for (app in callback.apps.values) {
                app.keyValues["common"]["name"].value?.let { dlcNames[app.id] = it }
            }
        }
    }

    Log.d(TAG, "apps inspected: ${urgent.size}, android games: ${games.size}, done at ${now() - startedAt} ms")
    lock.withLock {
        persist()
        send(snapshot(scanning = false))
    }
    // The rest of the account, once the games are shown: two requests at a time, nothing on screen unless something is found.
    if (later.isNotEmpty()) {
        val quiet = Semaphore(QUIET_PARALLEL_REQUESTS)
        later.chunked(PICS_CHUNK).map { chunk -> async { inspectChunk(chunk, null, quiet) } }.awaitAll()
        lock.withLock { persist() }
        Log.d(TAG, "the rest of the account read: ${later.size} apps, android games: ${games.size}, done at ${now() - startedAt} ms")
    }
    awaitClose()
}

/** The library as the screens see it, from the cached games. [owned] and [visible] are app ids. */
internal fun libraryOf(
    shown: Collection<CachedGame>,
    owned: Set<Int>,
    visible: Set<Int>,
    dlcNames: Map<Int, String>,
    scanning: Boolean,
    dlcApps: Collection<CachedDlcApp> = emptyList(),
    scan: ScanProgress? = null,
    owners: Map<Int, Set<Long>> = emptyMap(),
    /** When each game came into the account, in seconds. */
    addedAt: Map<Int, Long> = emptyMap(),
    /** The games no licence grants any more. */
    gone: Collection<CachedGame> = emptyList(),
): Library {
    fun read(game: CachedGame, ownership: Ownership): Game {
        val depots = game.depots.map { AndroidDepot(it.id, it.dlcAppId, it.installBytes, it.downloadBytes, it.manifestId) }
        return Game(
            appId = game.appId,
            name = game.name,
            ownership = ownership,
            kind = when (game.kind) {
                "demo" -> AppKind.DEMO
                "beta" -> AppKind.BETA
                else -> AppKind.GAME
            },
            artwork = Artwork(game.capsule, game.hero, game.header),
            parentAppId = game.parent,
            isAdult = game.adult,
            owners = owners[game.appId]?.toList().orEmpty(),
            addedAt = addedAt[game.appId],
            androidBuild = AndroidBuild(
                packageName = null,
                isVr = game.isVr,
                baseDepots = depots.filter { it.dlcAppId == null },
                saveRules = game.saveRules.map { SaveRule(it.localDir, it.pattern, it.recursive, it.cloudPrefix, it.pcCloudPrefix) },
                channels = channelsOf(game.channels),
                hasWorkshop = game.workshop,
                // The DLC the game's own depots name, and the DLC apps that carry their depots themselves (a game that sells its content as DLC).
                dlc = (
                    depots.filter { it.dlcAppId != null }.groupBy { it.dlcAppId!! }.map { (dlcAppId, dlcDepots) ->
                        DlcContent(dlcAppId, dlcNames[dlcAppId] ?: "DLC $dlcAppId", owned = dlcAppId in visible, depots = dlcDepots)
                    } + dlcApps.filter { it.parent == game.appId }.map { app ->
                        DlcContent(
                            app.appId, app.name, owned = app.appId in visible,
                            depots = app.depots.map { AndroidDepot(it.id, app.appId, it.installBytes, it.downloadBytes, it.manifestId, declaredBy = app.appId) },
                        )
                    }
                    ).distinctBy { it.appId }.sortedBy { it.name.lowercase() },
            ),
        )
    }
    val list = shown.map { read(it, if (it.appId in owned) Ownership.OWNED else Ownership.FAMILY_SHARED) }.sortedBy { it.name.lowercase() }
    return Library(list, scanning, ownedAppIds = visible, scan = scan, gone = gone.map { read(it, Ownership.GONE) })
}

/** The channels of a game as the screens see them: whether each one carries the very Android build of the normal channel is told by the text that names the build. */
internal fun channelsOf(cached: List<CachedChannel>): List<UpdateChannel> {
    val normalKey = cached.firstOrNull { it.name == UpdateChannels.NORMAL }?.androidKey
    return UpdateChannels.ordered(
        cached.map { channel ->
            UpdateChannel(
                name = channel.name,
                description = channel.description,
                updatedSeconds = channel.updated,
                androidBytes = channel.androidBytes,
                sameAsNormal = channel.name != UpdateChannels.NORMAL && normalKey != null && channel.androidKey == normalKey,
                passwordRequired = channel.passwordRequired,
            )
        },
    )
}

/** The library from the last scan, for when Steam is not reachable: every cached game counts as owned. */
internal fun offlineLibrary(cacheStore: LibraryCacheStore, accountId: Long): Flow<Library> = flow {
    val cached = cacheStore.load(accountId)
    val (gone, everything) = cached?.games.orEmpty().partition { it.appId in cached?.gone.orEmpty() }
    val ids = everything.map { it.appId }.toSet()
    emit(libraryOf(everything, ids, ids, cached?.dlcNames.orEmpty(), scanning = false, dlcApps = cached?.dlcApps.orEmpty(), gone = gone))
}

/**
 * A DLC app that carries Android depots of its own: type DLC with a parent game, and a depot tagged Android with a public build. Null for any other app, and for a DLC
 * without such a depot (the usual one, whose content is in the game's own depots).
 */
internal fun KeyValue.toAndroidDlc(appId: Int): CachedDlcApp? {
    val common = this["common"]
    if (common["type"].value?.lowercase() != "dlc") return null
    val parent = common["parent"].asInteger(0).takeIf { it > 0 } ?: return null
    val depots = this["depots"].children.filter { depot ->
        depot.name?.toIntOrNull() != null &&
            depot["config"]["oslist"].value.orEmpty().split(',').any { it.trim() == "android" } &&
            depot["manifests"]["public"] != KeyValue.INVALID
    }.map { depot ->
        CachedDepot(
            id = depot.name!!.toInt(),
            dlcAppId = depot["dlcappid"].asInteger(appId).takeIf { it > 0 } ?: appId,
            installBytes = depot["manifests"]["public"]["size"].asLong(),
            downloadBytes = depot["manifests"]["public"]["download"].asLong(),
            manifestId = depot["manifests"]["public"]["gid"].asLong(),
        )
    }
    if (depots.isEmpty()) return null
    return CachedDlcApp(appId, parent, common["name"].value ?: return null, depots)
}

internal fun KeyValue.toAndroidGame(appId: Int): CachedGame? {
    val common = this["common"]
    // Games, and also demos and betas (playtests): separate Steam apps that can carry an Android build of their own.
    val kind = common["type"].value?.lowercase()?.takeIf { it in LISTED_TYPES } ?: return null
    // A depot tagged Android is only usable once a build is published on the public branch;
    // Steam lists some ahead of release, and those have nothing to download yet.
    val publicDepots = this["depots"].children.filter { depot ->
        depot.name?.toIntOrNull() != null &&
            depot["config"]["oslist"].value.orEmpty().split(',').any { it.trim() == "android" } &&
            depot["manifests"]["public"] != KeyValue.INVALID
    }.map { depot ->
        CachedDepot(
            id = depot.name!!.toInt(),
            dlcAppId = depot["dlcappid"].asInteger(0).takeIf { it > 0 },
            installBytes = depot["manifests"]["public"]["size"].asLong(),
            downloadBytes = depot["manifests"]["public"]["download"].asLong(),
            manifestId = depot["manifests"]["public"]["gid"].asLong(),
        )
    }
    val channels = ChannelsParser.parse(this["depots"])
    // Without a base-game depot there is nothing to play, whatever DLC depots exist. When the normal channel has none, a test channel that asks no password may have one (an Android
    // version published for testing only): the game is listed with what that channel holds, and is installed from a channel (see AndroidBuild.onlyOnOtherChannels).
    val depots = if (publicDepots.any { it.dlcAppId == null }) {
        publicDepots
    } else {
        val fallback = ChannelsParser.fallbackChannel(channels) ?: return null
        ChannelsParser.depotsOf(this["depots"], fallback.name).takeIf { list -> list.any { it.dlcAppId == null } } ?: return null
    }
    return CachedGame(
        appId = appId,
        name = common["name"].value ?: return null,
        isVr = isVr(),
        adult = isAdult(),
        depots = depots,
        saveRules = SaveRulesParser.parse(this["ufs"]),
        channels = channels,
        workshop = "category_30" in common["category"].children.mapNotNull { it.name },
        kind = kind,
        capsule = common["library_assets_full"]["library_capsule"]["image"]["english"].value?.takeIf { it.isNotBlank() },
        hero = common["library_assets_full"]["library_hero"]["image"]["english"].value?.takeIf { it.isNotBlank() },
        header = (common["header_image"]["english"].value ?: common["library_assets_full"]["library_header"]["image"]["english"].value)?.takeIf { it.isNotBlank() },
        parent = if (kind != "game") common["parent"].asInteger(0).takeIf { it > 0 } else null,
    )
}

// category_53 / category_54 are Valve's "VR Supported" / "VR Only" flags; store tag 21978 is "VR".
private fun KeyValue.isVr(): Boolean {
    val common = this["common"]
    val categories = common["category"].children.mapNotNull { it.name }
    val tags = common["store_tags"].children.map { it.asInteger(-1) }
    return "category_53" in categories || "category_54" in categories || VR_TAG in tags
}

// Adult content: the store tags for nudity and sexual content, an age of 18 or more, or a content descriptor for sexual content (3, 4).
private fun KeyValue.isAdult(): Boolean {
    val common = this["common"]
    val tags = common["store_tags"].children.map { it.asInteger(-1) }
    val descriptors = common["content_descriptors"].children.map { it.asInteger(-1) }
    return tags.any { it in AndroidApp.ADULT_TAGS } || common["required_age"].asInteger(0) >= AgePolicy.ADULT_AGE || descriptors.any { it == 3 || it == 4 }
}

/** The Steam app types listed in the library. */
private val LISTED_TYPES = setOf("game", "demo", "beta")

private const val TAG = "GPLibrary"
private const val PICS_CHUNK = 200
private const val PARALLEL_REQUESTS = 6

/** The apps read at a time when the games are known from the catalogue: few, so a small block answers fast and the figure of the library moves. */
private const val URGENT_CHUNK = 12

/** The requests at a time for the rest of the account, read once the games are shown. */
private const val QUIET_PARALLEL_REQUESTS = 2
private const val VR_TAG = 21978
private const val CACHE_TTL_MS = 24L * 60 * 60 * 1000
