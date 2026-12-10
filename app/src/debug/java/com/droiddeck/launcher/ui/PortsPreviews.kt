package com.droiddeck.launcher.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import com.droiddeck.launcher.ports.PortApk
import com.droiddeck.launcher.ports.PortCatalog
import com.droiddeck.launcher.ports.PortMatch
import com.droiddeck.launcher.ports.PortsState
import com.droiddeck.launcher.stores.CatalogItem
import com.droiddeck.launcher.stores.Store
import java.io.File

// A sample Recomps catalog: a set-up port with an update, one DroidDeck can't verify, one whose files are on the device,
// one that reads its files through its own picker, one owned on another store with a folder only the app may write,
// and a failed install.

private fun apk(repo: String, tag: String, pkg: String, label: String? = null, dual: Boolean = false, beta: Boolean = false) = PortCatalog.Apk(
    repo = repo, label = label, url = "https://example.invalid/$repo.apk", fileName = "$repo.apk", size = 84_000_000, sha256 = null, tag = tag,
    published = "2026-12-01", pkg = pkg, signers = emptySet(), dualScreen = dual, beta = beta,
)

private fun need(id: String, label: String, text: String, path: String?, source: PortCatalog.PathSource = PortCatalog.PathSource.CATALOG,
                 picker: Boolean = false) = PortCatalog.DataNeed(
    id = id, label = label, instructions = text, delivery = if (picker) PortCatalog.Delivery.IN_APP_PICKER else PortCatalog.Delivery.SHARED_FOLDER,
    path = path, fileName = null, zipOk = true, pathSource = source,
)

private fun port(id: String, name: String, game: String, origin: String, apks: List<PortCatalog.Apk>, needs: List<PortCatalog.DataNeed>, downloads: Long,
                 vulkan: Boolean = false, description: String = "") = PortCatalog.Port(
    id = id, name = name, game = game, aliases = emptyList(), origin = origin, type = "port", description = description, cover = null,
    screenshots = emptyList(), apks = apks, needs = needs, abis = listOf("arm64-v8a"), minSdk = 26, vulkan = vulkan, steamAppIds = emptySet(),
    sources = listOf("recompa"), downloads = downloads, added = "2026-11-01", homepage = "https://example.invalid/$id",
)

private val samplePorts = listOf(
    port("sm64", "Super Mario 64 Port", "Super Mario 64", "pc",
        listOf(apk("sm64-droid", "v2.4", "com.example.sm64"), apk("sm64-dual", "v1.9", "com.example.sm64dual", "Dual screen build", dual = true, beta = true)),
        listOf(need("rom", "Game files", "Copy `baserom.z64` into the app's folder.", "Android/media/com.example.sm64")), 120_000,
        description = "Native port of the PC build with widescreen, touch controls and controller support."),
    port("doom", "DOOM Classic", "DOOM", "dos", listOf(apk("doom-droid", "v1.3", "com.example.doom")),
        listOf(need("wad", "WAD files", "Copy `DOOM.WAD` to the folder the port reads.", "Doom")), 90_000),
    port("hl", "Half-Life Port", "Half-Life", "pc", listOf(apk("hl-droid", "v0.5", "com.example.hl")),
        listOf(need("valve", "valve folder", "Copy the `valve` folder into `xash`.", "xash", PortCatalog.PathSource.INSTRUCTIONS)), 60_000),
    port("celeste", "Celeste Classic", "Celeste", "pc", listOf(apk("celeste-droid", "v0.8", "com.example.celeste")),
        listOf(need("content", "Content folder", "Copy the game folder, then pick it in the app's file picker.", null, picker = true)), 40_000, vulkan = true),
    port("sonic", "Sonic Mania Port", "Sonic Mania", "pc", listOf(apk("sm-droid", "v3.1", "com.example.sonic")),
        listOf(need("data", "Data.rsdk", "Copy `Data.rsdk`.", "Android/data/com.example.sonic/files")), 75_000),
    port("pizza", "Pizza Tower Port", "Pizza Tower", "pc", listOf(apk("pt-droid", "v1.0", "com.example.pt")), emptyList(), 22_000),
)

// Only Steam copies match by app ID; every other store matches by title.
private fun copy(store: Store, title: String, local: Boolean) = PortMatch.Found(
    PortMatch.Copy(store, "1", title, if (local) File("/storage/emulated/0/DroidDeck/Games/$title") else null,
        if (local) null else CatalogItem(store, "1", title, null)), PortMatch.How.TITLE)

// PortsState publishes its state through private setters, so the sample is written to their backing state.
@Suppress("UNCHECKED_CAST")
private fun put(target: Any, name: String, value: Any?) {
    val f = target::class.java.getDeclaredField(name + "\$delegate").apply { isAccessible = true }
    (f.get(target) as androidx.compose.runtime.MutableState<Any?>).value = value
}

private fun seed() {
    put(PortsState, "ports", samplePorts)
    put(PortsState, "found", mapOf(
        "sm64" to listOf(copy(Store.GOG, "Super Mario 64", true)), "doom" to listOf(copy(Store.GOG, "DOOM", true)),
        "hl" to listOf(copy(Store.GOG, "Half-Life", true)), "sonic" to listOf(copy(Store.EPIC, "Sonic Mania", false)),
    ))
    val inst = mapOf(
        "sm64" to PortApk.Installed("com.example.sm64", "2.3", "v2.3", "sm64-droid"),
        "doom" to PortApk.Installed("com.example.doom", "1.3", null, null, PortApk.Trust.UNVERIFIED),
    )
    put(PortsState, "installed", inst)
    put(PortsState, "installedAll", inst.mapValues { listOf(it.value) })
    put(PortsState, "errors", mapOf("pizza" to "The download is signed by someone other than the app's author, so it was not installed."))
    put(PortsState, "delivered", mapOf("sm64" to "/storage/emulated/0/Android/media/com.example.sm64"))
    // A refresh would replace the sample with the (empty) offline catalog.
    put(PortsState, "loading", true)
}

@Composable
private fun Recomps(open: String? = null, only: Pair<String, Set<String>>? = null) = PreviewHost {
    remember {
        seed()
        PortsView.open = open; PortsView.filter = PortFilter.ALL; PortsView.query = ""; PortsView.only = only; PortsView.sort = PortSort.SUGGESTED
        true
    }
    // Never resumed: the tab reads installed apps again on resume, which would replace the sample's.
    val created = remember {
        object : androidx.lifecycle.LifecycleOwner {
            override val lifecycle = androidx.lifecycle.LifecycleRegistry.createUnsafe(this).apply { currentState = androidx.lifecycle.Lifecycle.State.CREATED }
        }
    }
    androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalLifecycleOwner provides created) {
        FrontEndScreen(sampleState(navigate = PORTS_TAB), sampleActions)
    }
}

@DroidDeckPreviews @Composable private fun RecompsListPreview() = Recomps()
@DroidDeckPreviews @Composable private fun RecompsReadyPreview() = Recomps("sm64")
@DroidDeckPreviews @Composable private fun RecompsFilesFoundPreview() = Recomps("hl")

internal val portsPreviewCases: List<PreviewCase> = listOf(
    PreviewCase("recomps") { Recomps() },
    PreviewCase("recomps-from-library") { Recomps(only = "Super Mario 64" to setOf("sm64")) },
    PreviewCase("recomps-port-ready") { Recomps("sm64") },
    PreviewCase("recomps-port-unverified") { Recomps("doom") },
    PreviewCase("recomps-port-files-found") { Recomps("hl") },
    PreviewCase("recomps-port-picker") { Recomps("celeste") },
    PreviewCase("recomps-port-owned-elsewhere") { Recomps("sonic") },
    PreviewCase("recomps-port-failed") { Recomps("pizza") },
)
