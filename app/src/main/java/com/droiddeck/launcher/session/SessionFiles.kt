package com.droiddeck.launcher.session

import com.droiddeck.launcher.core.AddonPack
import android.content.Context
import android.os.Environment
import android.util.Log
import com.droiddeck.launcher.R
import com.droiddeck.launcher.core.CpuFeatures
import com.droiddeck.launcher.core.DeviceSupport
import com.droiddeck.launcher.core.FileUtils
import com.droiddeck.launcher.runtime.BwrapSpawner
import com.droiddeck.launcher.runtime.DesktopCatalog
import com.droiddeck.launcher.runtime.LegacyNames
import com.droiddeck.launcher.runtime.LinuxRuntime
import com.droiddeck.launcher.runtime.ProotFastPath
import org.json.JSONObject
import java.io.File

object SessionFiles {
    // Session start and Flatpak staging can both rewrite Steam's config.vdf; one writer at a time.
    internal val STEAM_CONFIG = Any()

    private const val TAG = "SessionFiles"
    private const val NO_PAD_SWITCH = "Download/droiddeck-no-pad"
    const val DIRECTAUDIO_DIR = "usr/local/lib/directaudio"
    private const val STAGED_LEDGER = "usr/local/.droiddeck-staged"
    internal const val LSE_EMU = "usr/local/lib/droiddeck-lse/liblse_emu.so"

    internal fun lsePreload(lacksAtomics: Boolean, staged: Boolean, lseEmu: String? = null): String =
        if (lacksAtomics && staged && lseEmu != "0") "/$LSE_EMU\n" else ""
    private const val IME_MANIFEST = "usr/local/share/droiddeck/ime-files.json"
    private const val IME_DEFAULT_MODE = 420
    val DIRECTAUDIO_SETS = arrayOf("linux-wine11", "linux-wine11-systhread")

    internal val DESKTOP_FILES = arrayOf(
        "usr/local/bin/droiddeck-desktop" to "usr/local/bin/droiddeck-desktop",
        "usr/local/bin/droiddeck-bottom-desktop" to "usr/local/bin/droiddeck-bottom-desktop",
        "usr/local/bin/droiddeck-gpu" to "usr/local/bin/droiddeck-gpu",
        "usr/local/bin/droiddeck-desktop-gpu" to "usr/local/bin/droiddeck-desktop-gpu",
        "usr/local/bin/droiddeck-device-info" to "usr/local/bin/droiddeck-device-info",
        "usr/local/bin/droiddeck-desktop-window-rules" to "usr/local/bin/droiddeck-desktop-window-rules",
        "usr/local/bin/droiddeck-kwin-vulkan" to "usr/local/bin/droiddeck-kwin-vulkan",
        "usr/local/bin/droiddeck-library-perms" to "usr/local/bin/droiddeck-library-perms",
        "usr/local/bin/droiddeck-flatpak-home" to "usr/local/bin/droiddeck-flatpak-home",
        "usr/local/bin/droiddeck-ime" to "usr/local/bin/droiddeck-ime",
        "usr/local/bin/droiddeck-xwayland-redraw" to "usr/local/bin/droiddeck-xwayland-redraw",
        "usr/local/bin/droiddeck-xwayland" to "usr/local/libexec/droiddeck-kwin/Xwayland",
        "usr/local/bin/droiddeck-kwin-mesa" to "usr/local/bin/droiddeck-kwin-mesa",
        "usr/local/bin/kwin_wayland_wrapper" to "usr/local/bin/kwin_wayland_wrapper",
        "usr/lib/firefox/defaults/pref/droiddeck.js" to "usr/lib/firefox/defaults/pref/droiddeck.js",
        "etc/xdg/autostart/droiddeck-clipboard.desktop" to "etc/xdg/autostart/droiddeck-clipboard.desktop",
        "usr/share/applications/droiddeck-return-gaming.desktop" to "usr/share/applications/droiddeck-return-gaming.desktop",
        "usr/share/kio/servicemenus/droiddeck-add-to-steam.desktop" to "usr/share/kio/servicemenus/droiddeck-add-to-steam.desktop",
        "usr/share/plasma/kickeractions/droiddeck-add-to-steam.desktop" to "usr/share/plasma/kickeractions/droiddeck-add-to-steam.desktop",
        "etc/xdg/fastfetch/config.jsonc" to "etc/xdg/fastfetch/config.jsonc",
    )

    private val vrEntries = (listOf(
        "droiddeck/bin/linuxarm64/driver_droiddeck.so",
        "droiddeck/bin/linuxarm64/xr-display-mode",
        "droiddeck/driver.vrdrivermanifest",
        "droiddeck/resources/settings/default.vrsettings",
        "layer/libVkLayer_droiddeck_vr.so",
        "layer/libdroiddeck_vr_scheduling.so",
        "layer/VK_LAYER_DROIDDECK_vr.json",
    ) + listOf("left", "right").flatMap { side ->
        val name = "droiddeck_hand_$side"
        listOf("$name.json", "hand.mtl", "hand.png", "hand_open.obj", "hand_fist.obj", "thumb_index_open.obj",
            "thumb_index_pinch.obj").map { "droiddeck/resources/rendermodels/$name/$it" } +
            "droiddeck/resources/rendermodels/${name}_xr/${name}_xr.json"
    }).map { it to "usr/local/lib/droiddeck-vr/$it" } +
        listOf("layer/VK_LAYER_DROIDDECK_vr_implicit.json" to "usr/share/vulkan/implicit_layer.d/droiddeck_vr.json")

    internal val maliXwaylandFiles = (listOf(
        "libgallium-26.0.8.so", "libgbm.so.1", "libEGL_mesa.so.0", "libGLX_mesa.so.0",
        "dri/zink_dri.so", "gbm/dri_gbm.so", "libdroiddeck-server-env.so",
    ).map { "usr/local/lib/droiddeck-x11-mesa-26.0.8/$it" } +
        "usr/local/libexec/droiddeck-panvk-x11/Xwayland").map { it to it }

    // Removal can run after clearing the install marker, independently of the current GPU.
    internal val allDesktopAssets = DESKTOP_FILES.asList() + maliXwaylandFiles

    internal fun desktopAssets(installed: Boolean, mali: Boolean = installed && DeviceSupport.mali()): List<Pair<String, String>> {
        if (!installed) return emptyList()
        return if (mali) allDesktopAssets else DESKTOP_FILES.asList()
    }

    internal fun guardMaliRedraw(context: Context, root: File, guest: MutableList<String>) {
        // A saved Off must also win over custom, agent and inherited environment assignments.
        val disabled = SessionPrefs.xwaylandRedraw(context) == SessionPrefs.XwaylandRedraw.OFF
        // A failed per-file rename leaves a readable file from the previous APK.
        val ready = !disabled && synchronized(STAGE_LOCK) {
            val ledger = StageLedger(File(root, STAGED_LEDGER), apkIdentity(context))
            maliXwaylandFiles.all { (_, path) ->
                val file = File(root, path)
                file.canRead() && file.canExecute() && ledger.current(path, file)
            }
        }
        if (!ready) {
            guest.removeAll { it.startsWith("DD_XWAYLAND_REDRAW=") }
            guest.add("DD_XWAYLAND_REDRAW=off")
            if (!disabled) Log.w(TAG, "Mali desktop bundle incomplete for this APK; using stock Xwayland")
        }
    }

    private val SERVICE_PACKS = mapOf(
        AddonPack.UBISOFT to "usr/local/lib/droiddeck-ubisoft",
        AddonPack.ROCKSTAR to "usr/local/lib/droiddeck-rockstar",
        AddonPack.EPIC to "usr/local/lib/droiddeck-epic",
        AddonPack.DIRT to "usr/local/lib/droiddeck-dirt",
    )

    /** Fetches the Ubisoft pack and, once it lands, stages the service so a running session gets it without restarting. */
    fun ensureUbisoftService(context: Context) = ensureStoreService(context, AddonPack.UBISOFT)

    fun ensureRockstarService(context: Context) = ensureStoreService(context, AddonPack.ROCKSTAR)

    fun ensureEpicParent(context: Context) = ensureStoreService(context, AddonPack.EPIC)

    /** The DiRT 3 / DiRT Showdown ws2_32 stand-in; droiddeck-game-env applies it only when it is staged. */
    fun ensureDirtStandIn(context: Context) = ensureStoreService(context, AddonPack.DIRT)

    private fun ensureStoreService(context: Context, pack: AddonPack) {
        pack.ensure(context) { app ->
            com.droiddeck.launcher.runtime.LinuxRuntime.rootDir(app).takeIf { it.isDirectory }
                ?.let { stageStoreService(app, it, pack, null) }
        }
    }

    /** Blocks until the store's service pack is installed and staged in [root]; false when it could not be fetched. */
    fun awaitStoreService(context: Context, store: String, root: File): Boolean {
        val pack = SERVICE_PACKS.keys.firstOrNull { it.name == store } ?: return false
        if (!pack.await(context)) return false
        return stageStoreService(context, root, pack, null)
    }

    @Synchronized
    private fun stageStoreService(context: Context, root: File, pack: AddonPack, ledger: StageLedger?): Boolean {
        val dir = pack.takeIf { it.installed(context) }?.dir(context) ?: return false
        val base = SERVICE_PACKS.getValue(pack)
        var all = true
        for (file in dir.listFiles().orEmpty().filter { it.isFile && it.name != AddonPack.COMPLETE }.sortedBy { it.name }) {
            val relative = "$base/${file.name}"
            val target = File(root, relative)
            if (ledger?.current(relative, target) == true) continue
            val staged = File(target.parentFile, target.name + ".staged")
            var installed = false
            try {
                target.parentFile?.mkdirs()
                file.inputStream().use { input ->
                    staged.outputStream().use { output -> FileUtils.copy(input, output) }
                }
                installed = staged.setExecutable(true, false) && staged.renameTo(target)
            } catch (e: Exception) {
                Log.w(TAG, "could not stage the ${pack.name} pack", e)
            } finally {
                if (!installed) staged.delete()
            }
            if (installed) ledger?.staged(relative, target) else Log.e(TAG, "$relative NOT staged")
            all = all && installed
        }
        return all
    }

    private val STAGE_LOCK = Any()
    @Volatile private var activeSessionLseEmu: String? = null

    fun bundled(context: Context, asset: String): Boolean = runCatching {
        context.assets.list("linuxfs/" + asset.substringBeforeLast('/'))?.contains(asset.substringAfterLast('/')) == true
    }.getOrDefault(false)

    fun stage(context: Context, root: File, startsSession: Boolean = false) =
        stage(context, root, startsSession, lseEmu = null)

    fun stage(context: Context, root: File, startsSession: Boolean, lseEmu: String?) =
        synchronized(STAGE_LOCK) {
            val selection = if (startsSession) {
                activeSessionLseEmu = lseEmu
                lseEmu
            } else {
                lseEmu ?: activeSessionLseEmu
            }
            stageNow(context, root, startsSession, selection)
        }

    private fun stageNow(context: Context, root: File, startsSession: Boolean, lseEmu: String?) {
        if (DesktopCatalog.desktopInstalled(root) && !DesktopCatalog.desktopFromPack(root)) try { DesktopCatalog.cleanLegacy(context) }
        catch (e: Exception) { Log.w(TAG, "LXQt cleanup will retry next session", e) }
        GameEnvironmentStore.publish(context)
        WinComponents.publish(context)
        runCatching { MacGames.stage(context, root) }.onFailure { Log.w(TAG, "Machlator runtime not staged", it) }
        val files = arrayOf(
            "usr/local/bin/droiddeck-game-env" to "usr/local/bin/droiddeck-game-env",
            "usr/local/bin/droiddeck-anticheat-scan" to "usr/local/bin/droiddeck-anticheat-scan",
            "usr/local/bin/droiddeck-game-debug" to "usr/local/bin/droiddeck-game-debug",
            "usr/local/bin/droiddeck-game-gpu" to "usr/local/bin/droiddeck-game-gpu",
            "usr/local/bin/droiddeck-diagnostic-inventory" to "usr/local/bin/droiddeck-diagnostic-inventory",
            "usr/local/bin/droiddeck-wincomponents" to "usr/local/bin/droiddeck-wincomponents",
            "usr/local/bin/droiddeck-wine-pe" to "usr/local/bin/droiddeck-wine-pe",
            "usr/local/bin/droiddeck-msi-install" to "usr/local/bin/droiddeck-msi-install",
            "usr/local/bin/droiddeck-esync" to "usr/local/bin/droiddeck-esync",
            "usr/local/bin/droiddeck-steam-compat" to "usr/local/bin/droiddeck-steam-compat",
            "usr/local/bin/droiddeck-steam-taskset" to "usr/local/libexec/droiddeck-steam/taskset",
            "usr/local/bin/droiddeck-fex" to "usr/local/bin/droiddeck-fex",
            "libddsession.so" to "usr/local/lib/libddsession.so",
            "libfakeinput.so" to "usr/local/lib/libfakeinput.so",
            "libddfastpath.so" to "usr/local/lib/libddfastpath.so",
            "libddnatv-hook.so" to "usr/lib/libddnatv-hook.so",
            "libddaudit.so" to "usr/local/lib/libddaudit.so",
            "libssbs.so" to "usr/local/lib/libssbs.so",
            "usr/local/bin/droiddeck-session" to "usr/local/bin/droiddeck-session",
            "usr/local/bin/droiddeck-tegra-xwayland" to "usr/local/bin/droiddeck-tegra-xwayland",
            "usr/local/bin/droiddeck-fonts" to "usr/local/bin/droiddeck-fonts",
            "usr/local/bin/droiddeck-helper" to "usr/local/bin/droiddeck-helper",
            "usr/local/bin/droiddeck-agent" to "usr/local/bin/droiddeck-agent",
            "usr/local/bin/steam-compatibility" to "usr/local/bin/steam-compatibility",
            "usr/local/bin/droiddeck-unpack-game" to "usr/local/bin/droiddeck-unpack-game",
            "usr/local/bin/droiddeck-machlator-cloud" to "usr/local/bin/droiddeck-machlator-cloud",
            "usr/local/bin/droiddeck-clipboard" to "usr/local/bin/droiddeck-clipboard",
            "usr/local/bin/droiddeck-spawn" to "usr/local/bin/droiddeck-spawn",
            "usr/local/bin/droiddeck-log-writer" to "usr/local/bin/droiddeck-log-writer",
            "usr/local/bin/droiddeck-desktop-clipboard" to "usr/local/bin/droiddeck-desktop-clipboard",
            "usr/local/bin/droiddeck-text-input" to "usr/local/bin/droiddeck-text-input",
            "usr/local/bin/droiddeck-steam-ime" to "usr/local/bin/droiddeck-steam-ime",
            "usr/local/bin/droiddeck-gpu-window" to "usr/local/bin/droiddeck-gpu-window",
            "usr/local/bin/droiddeck-steam-install" to "usr/local/bin/droiddeck-steam-install",
            "usr/local/bin/droiddeck-steam-preapply" to "usr/local/bin/droiddeck-steam-preapply",
            "usr/local/bin/droiddeck-steam-ui-scale" to "usr/local/bin/droiddeck-steam-ui-scale",
            "usr/local/bin/droiddeck-steam-language" to "usr/local/bin/droiddeck-steam-language",
            "usr/local/bin/droiddeck-steam-shaders" to "usr/local/bin/droiddeck-steam-shaders",
            "usr/local/bin/droiddeck-steam-desktop-ui" to "usr/local/bin/droiddeck-steam-desktop-ui",
            "usr/local/bin/droiddeck-steam-library" to "usr/local/bin/droiddeck-steam-library",
            "usr/local/bin/droiddeck-steam-share" to "usr/local/bin/droiddeck-steam-share",
            "usr/local/bin/droiddeck-seed-redists" to "usr/local/bin/droiddeck-seed-redists",
            "usr/local/bin/droiddeck-launcher-cores" to "usr/local/bin/droiddeck-launcher-cores",
            "usr/local/bin/droiddeck-pace-cores" to "usr/local/bin/droiddeck-pace-cores",
            "usr/local/bin/droiddeck-proton-extra" to "usr/local/bin/droiddeck-proton-extra",
            "usr/local/bin/droiddeck-netmanager" to "usr/local/bin/droiddeck-netmanager",
            "usr/local/bin/droiddeck-login1" to "usr/local/bin/droiddeck-login1",
            "usr/local/bin/droiddeck-documents" to "usr/local/bin/droiddeck-documents",
            "usr/local/bin/droiddeck-steam-launch" to "usr/local/bin/droiddeck-steam-launch",
            "usr/local/bin/droiddeck-qam-relay" to "usr/local/bin/droiddeck-qam-relay",
            "usr/local/bin/droiddeck-desktop-games" to "usr/local/bin/droiddeck-desktop-games",
            "usr/local/bin/droiddeck-desktop-programs" to "usr/local/bin/droiddeck-desktop-programs",
            "usr/local/bin/droiddeck-electron-compat" to "usr/local/bin/droiddeck-electron-compat",
            "usr/local/bin/droiddeck-desktop-bookmarks" to "usr/local/bin/droiddeck-desktop-bookmarks",
            "usr/local/bin/droiddeck-downloads" to "usr/local/bin/droiddeck-downloads",
            "usr/local/bin/droiddeck-root" to "usr/local/bin/droiddeck-root",
            "usr/local/bin/droiddeck-user" to "usr/local/bin/droiddeck-user",
            "usr/local/bin/droiddeck-text" to "usr/local/bin/droiddeck-text",
            "usr/local/bin/droiddeck-snapd" to "usr/local/bin/droiddeck-snapd",
            "usr/local/bin/droiddeck-emulators" to "usr/local/bin/droiddeck-emulators",
            "usr/local/bin/droiddeck-snap-run" to "usr/local/bin/droiddeck-snap-run",
            "usr/local/bin/droiddeck-snap-confine" to "usr/local/bin/droiddeck-snap-confine",
            "usr/local/bin/droiddeck-diversion-stub" to "usr/local/bin/droiddeck-diversion-stub",
            "usr/local/bin/droiddeck-snapctl" to "usr/local/bin/droiddeck-snapctl",
            "usr/local/bin/droiddeck-systemd-run" to "usr/local/bin/systemd-run",
            "usr/local/bin/droiddeck-snap-cli" to "usr/local/bin/snap",
            "usr/local/bin/droiddeck-steam-shim" to "usr/local/bin/droiddeck-steam-shim",
            "usr/local/bin/droiddeck-steam-shortcuts" to "usr/local/bin/droiddeck-steam-shortcuts",
            "usr/local/bin/droiddeck-android-app" to "usr/local/bin/droiddeck-android-app",
            "usr/local/bin/droiddeck-xbox" to "usr/local/bin/droiddeck-xbox",
            "usr/local/bin/droiddeck-store-launch" to "usr/local/bin/droiddeck-store-launch",
            "usr/local/bin/droiddeck-gog-maintenance" to "usr/local/bin/droiddeck-gog-maintenance",
            "usr/local/bin/droiddeck-battlenet" to "usr/local/bin/droiddeck-battlenet",
            "usr/local/bin/droiddeck-epic" to "usr/local/bin/droiddeck-epic",
            "usr/local/bin/droiddeck-epic-steam" to "usr/local/bin/droiddeck-epic-steam",
            "usr/local/bin/droiddeck-open-url" to "usr/local/bin/droiddeck-open-url",
            "usr/local/bin/droiddeck-steam-games" to "usr/local/bin/droiddeck-steam-games",
            "usr/local/bin/droiddeck-pad-defaults" to "usr/local/bin/droiddeck-pad-defaults",
            "usr/local/bin/droiddeck-steam-x64" to "usr/local/bin/droiddeck-steam-x64",
            "usr/local/bin/droiddeck-fex-update" to "usr/local/bin/droiddeck-fex-update",
            "usr/local/bin/droiddeck-steamrt-shim" to "usr/local/bin/droiddeck-steamrt-shim",
            "usr/local/bin/droiddeck-x64-arm-proton" to "usr/local/bin/droiddeck-x64-arm-proton",
            "usr/local/bin/droiddeck-x64-arm-webhelper" to "usr/local/bin/droiddeck-x64-arm-webhelper",
            "usr/local/bin/droiddeck-x64-webhelper" to "usr/local/bin/droiddeck-x64-webhelper",
            "usr/local/bin/droiddeck-steamvr" to "usr/local/bin/droiddeck-steamvr",
            "usr/local/bin/droiddeck-pipewire" to "usr/local/bin/droiddeck-pipewire",
            "usr/local/bin/droiddeck-steamvr-settings" to "usr/local/bin/droiddeck-steamvr-settings",
            "usr/local/bin/droiddeck-steamvr-game" to "usr/local/bin/droiddeck-steamvr-game",
            "usr/local/bin/droiddeck-steamvr-flat" to "usr/local/bin/droiddeck-steamvr-flat",
            "usr/local/bin/droiddeck-bwrap" to "usr/local/bin/droiddeck-bwrap",
            "usr/local/bin/droiddeck-flatpak" to "usr/local/bin/droiddeck-flatpak",
            "usr/local/bin/droiddeck-flatpak-setup" to "usr/local/bin/droiddeck-flatpak-setup",
            "usr/local/bin/droiddeck-chromium-desktop" to "usr/local/bin/droiddeck-chromium-desktop",
            "usr/local/bin/droiddeck-flatpak-run" to "usr/local/bin/droiddeck-flatpak-run",
            "usr/local/bin/droiddeck-appimage-run" to "usr/local/bin/droiddeck-appimage-run",
            "usr/local/bin/droiddeck-appimage-exec" to "usr/local/bin/droiddeck-appimage-exec",
            "usr/local/bin/droiddeck-curseforge" to "usr/local/bin/droiddeck-curseforge",
            "usr/local/bin/droiddeck-headless" to "usr/local/bin/droiddeck-headless",
            "usr/local/bin/droiddeck-script-run" to "usr/local/bin/droiddeck-script-run",
            "usr/local/bin/droiddeck-session-bus" to "usr/local/bin/droiddeck-session-bus",
            "usr/local/bin/droiddeck-open" to "usr/local/bin/droiddeck-open",
            "usr/local/bin/droiddeck-proton-run" to "usr/local/bin/droiddeck-proton-run",
            "usr/local/bin/droiddeck-trainers" to "usr/local/bin/droiddeck-trainers",
            "usr/local/bin/droiddeck-innoextract" to "usr/local/bin/droiddeck-innoextract",
            "usr/local/lib/droiddeck-inno/innoextract" to "usr/local/lib/droiddeck-inno/innoextract",
            "usr/local/lib/droiddeck-inno/libboost_container.so.1.92.0" to "usr/local/lib/droiddeck-inno/libboost_container.so.1.92.0",
            "usr/local/lib/droiddeck-inno/libboost_filesystem.so.1.92.0" to "usr/local/lib/droiddeck-inno/libboost_filesystem.so.1.92.0",
            "usr/local/lib/droiddeck-inno/libboost_iostreams.so.1.92.0" to "usr/local/lib/droiddeck-inno/libboost_iostreams.so.1.92.0",
            "usr/local/lib/droiddeck-inno/libboost_program_options.so.1.92.0" to "usr/local/lib/droiddeck-inno/libboost_program_options.so.1.92.0",
            "usr/local/lib/droiddeck-inno/libboost_random.so.1.92.0" to "usr/local/lib/droiddeck-inno/libboost_random.so.1.92.0",
            "usr/local/share/licenses/droiddeck-inno/LICENSE.innoextract" to "usr/local/share/licenses/droiddeck-inno/LICENSE.innoextract",
            "usr/local/share/licenses/droiddeck-inno/LICENSE.boost" to "usr/local/share/licenses/droiddeck-inno/LICENSE.boost",
            "usr/share/drirc.d/00-droiddeck-mesa.conf" to "usr/share/drirc.d/00-droiddeck-mesa.conf",
            "usr/bin/steamos-update" to "usr/bin/steamos-update",
            "usr/bin/steamos-select-branch" to "usr/bin/steamos-select-branch",
            "usr/bin/steamos-session-select" to "usr/bin/steamos-session-select",
            "usr/bin/steamos-add-to-steam" to "usr/bin/steamos-add-to-steam",
            "usr/bin/jupiter-biosupdate" to "usr/bin/jupiter-biosupdate",
            "usr/bin/steamos-polkit-helpers/steamos-priv-write" to "usr/bin/steamos-polkit-helpers/steamos-priv-write",
            "usr/bin/steamos-polkit-helpers/steamos-set-timezone" to "usr/bin/steamos-polkit-helpers/steamos-set-timezone",
            "usr/bin/steamos-polkit-helpers/steamos-update" to "usr/bin/steamos-polkit-helpers/steamos-update",
            "usr/bin/steamos-polkit-helpers/steamos-select-branch" to "usr/bin/steamos-polkit-helpers/steamos-select-branch",
            "usr/bin/steamos-polkit-helpers/jupiter-biosupdate" to "usr/bin/steamos-polkit-helpers/jupiter-biosupdate",
            "usr/bin/steamos-polkit-helpers/jupiter-dock-updater" to "usr/bin/steamos-polkit-helpers/jupiter-dock-updater",
        )
        val mangoapp = listOf(
            "usr/local/bin/mangoapp",
            "usr/local/lib/mangoapp/mangoapp",
            "usr/local/lib/mangoapp/libfmt.so.10",
            "usr/local/lib/mangoapp/libspdlog.so.1.13",
            "usr/local/lib/mangoapp/libglfw.so.3",
            "usr/local/lib/mangoapp/libtraceevent.so.1",
            "usr/local/lib/mangoapp/libtracefs.so.1",
        ).map { it to it }
        val xclipse = listOf("libVkLayer_droiddeck_xclipse.so", "VkLayer_droiddeck_xclipse.json")
            .map { "usr/local/lib/droiddeck-xclipse/$it" }
        val msitools = listOf("msiinfo", "cabextract", "7z", "7z.so", "libmsi-1.0.so.0", "libgsf-1.so.114", "libgcab-1.0.so.0")
            .map { "usr/local/lib/droiddeck-msitools/$it" } +
            listOf("NOTICE", "GPL-2", "GPL-3", "LGPL-2.1", "7zip-License", "7zip-unRarLicense").map { "usr/local/share/licenses/droiddeck-msitools/$it" }
        // HUD GPU load where Android hides it (GpuStatsComponent.guestEnv turns the layer on).
        val gpuLoad = listOf(
            "usr/local/lib/droiddeck-gpuload/libVkLayer_droiddeck_gpuload.so" to "usr/local/lib/droiddeck-gpuload/libVkLayer_droiddeck_gpuload.so",
            "usr/local/lib/droiddeck-gpuload/VK_LAYER_DROIDDECK_gpu_load.json" to "usr/share/vulkan/implicit_layer.d/droiddeck_gpu_load.json",
            // Settings > Performance > Graphics memory limit (VramCap.guestEnv turns it on).
            "usr/local/lib/droiddeck-gpuload/libVkLayer_droiddeck_vramcap.so" to "usr/local/lib/droiddeck-gpuload/libVkLayer_droiddeck_vramcap.so",
            "usr/local/lib/droiddeck-gpuload/VK_LAYER_DROIDDECK_vram_cap.json" to "usr/share/vulkan/implicit_layer.d/droiddeck_vram_cap.json",
        )
        // The in-game upscaler's layer for PRoot games (UpscaleComponent; off unless DROIDDECK_UPSCALE=1).
        val upscaleLayer = listOf(
            "usr/local/lib/droiddeck-upscale-layer/libVkLayer_droiddeck_upscale.so" to "usr/local/lib/droiddeck-upscale-layer/libVkLayer_droiddeck_upscale.so",
            "usr/local/lib/droiddeck-upscale-layer/VK_LAYER_DROIDDECK_upscale.json" to "usr/share/vulkan/implicit_layer.d/droiddeck_upscale.json",
        )
        val shaderReplay = (listOf(ShaderPrecompManager.REPLAY) +
            listOf("LICENSE", "LICENSE.miniz", "LICENSE.rapidjson", "LICENSE.volk").map { "usr/local/share/doc/droiddeck-fossilize/$it" })
            .map { it to it }
        val fexPreloads = listOf("x86_64", "i386").flatMap { arch ->
            listOf("libddsession.so", "libfakeinput.so", "libfaultreport.so").map { "$arch/$it" to "usr/local/lib/droiddeck-fex/$arch/$it" }
        } + listOf("libvulkan-thunk.so", "libwebkitinput.so").map { "x86_64/$it" to "usr/local/lib/droiddeck-fex/x86_64/$it" }
        // The Mali compatibility layer (tools/venus/layer, David Cimo): an implicit Vulkan layer that
        // fills in the features DXVK requires and Mali lacks. Idle outside Wine and on GPUs that have them.
        // Never staged on an Adreno: an implicit layer is loaded into every Vulkan program there.
        val maliCompat = if (com.droiddeck.launcher.core.DeviceSupport.adreno()) emptyList() else listOf(
            "usr/local/lib/droiddeck-mali/libVkLayer_droiddeck_mali_compat.so",
            "usr/local/share/vulkan/implicit_layer.d/VkLayer_droiddeck_mali_compat.json",
        ).map { it to it }
        val optional = (arrayOf(
            "usr/local/bin/gamescope" to "usr/local/bin/gamescope",
            "usr/local/bin/droiddeck-glprobe" to "usr/local/bin/droiddeck-glprobe",
            "usr/lib/libVkLayer_FROG_gamescope_wsi_aarch64.so" to "usr/lib/libVkLayer_FROG_gamescope_wsi_aarch64.so",
            "usr/local/lib/vkbridge/libvulkan_droidbridge.so" to "usr/local/lib/vkbridge/libvulkan_droidbridge.so",
            "usr/local/share/vkbridge/droidbridge_icd.json" to "usr/local/share/vkbridge/droidbridge_icd.json",
            "usr/local/bin/droiddeck-vkbridge-smoke" to "usr/local/bin/droiddeck-vkbridge-smoke",
            "usr/local/lib/droiddeck/uruntime" to "usr/local/lib/droiddeck/uruntime",
            "usr/local/lib/droiddeck/dwarfsextract" to "usr/local/lib/droiddeck/dwarfsextract",
            "usr/local/lib/droiddeck-pipewire.tzst" to "usr/local/lib/droiddeck-pipewire.tzst",
            "usr/local/share/licenses/dwarfs/LICENSE" to "usr/local/share/licenses/dwarfs/LICENSE",
            "usr/local/share/licenses/uruntime/LICENSE" to "usr/local/share/licenses/uruntime/LICENSE",
            // Session snapshots (tools/snapshot): the checkpoint tool, the Wayland relay and the Vulkan shim.
            // ddspill moves memory Steam's web helpers do not use during a game to storage.
            "usr/local/bin/ddsnap" to "usr/local/bin/ddsnap",
            "usr/local/bin/ddspill" to "usr/local/bin/ddspill",
            "usr/local/bin/ddwlrelay" to "usr/local/bin/ddwlrelay",
            "usr/local/lib/droiddeck-snapshot/libvkshim.so" to "usr/local/lib/droiddeck-snapshot/libvkshim.so",
            "usr/local/lib/droiddeck-snapshot/vkshim_icd.json" to "usr/local/lib/droiddeck-snapshot/vkshim_icd.json",
            LSE_EMU to LSE_EMU,
        ) + mangoapp + xclipse.map { it to it } + maliCompat + msitools.map { it to it } + gpuLoad + upscaleLayer + fexPreloads + shaderReplay).filter { (asset, _) -> bundled(context, asset) }
        val desktopInstalled = DesktopCatalog.desktopInstalled(root)
        val all = files + (if (desktopInstalled) DESKTOP_FILES.asList() else emptyList()) + optional
        val ledger = StageLedger(File(root, STAGED_LEDGER), apkIdentity(context))
        for ((asset, relative) in all) {
            val target = File(root, relative)
            if (ledger.current(relative, target)) continue
            val staged = File(target.parentFile, target.name + ".staged")
            var installed = false
            try {
                target.parentFile?.mkdirs()
                context.assets.open("linuxfs/$asset").use { input ->
                    staged.outputStream().use { output -> FileUtils.copy(input, output) }
                }
                installed = staged.setExecutable(true, false) && staged.renameTo(target)
            } catch (e: Exception) {
                Log.w(TAG, "could not stage $relative", e)
            } finally {
                if (!installed) staged.delete()
            }
            if (installed) ledger.staged(relative, target) else Log.e(TAG, "$relative NOT staged")
        }
        if (desktopInstalled && DeviceSupport.mali()) stageMaliXwaylandFiles(context, root, ledger)
        stageVrEntries(context, root, vrEntries, ledger)
        File(root, "usr/local/bin/bannerlator-steam-compat").delete()
        LegacyNames.migrateRootfs(root)
        ComponentsManager.migrateLaunchDir(context)
        runCatching { ComponentsManager.migrateBattleNetFex(context) }.onFailure { Log.w(TAG, "Battle.net FEX selection", it) }
        EsyncPacks.stageBundled(context, root)
        val directAudio = arrayOf(
            "aarch64-unix/winedirectaudio.so",
            "aarch64-windows/winedirectaudio.drv",
            "i386-windows/winedirectaudio.drv",
            "version.txt",
        )
        val directAudioPack = AddonPack.DIRECTAUDIO.takeIf { it.installed(context) }?.dir(context)
        if (directAudioPack == null) Log.w(TAG, "DirectAudio pack is not installed; drivers not staged")
        if (directAudioPack != null) for (set in DIRECTAUDIO_SETS) for (relative in directAudio) {
            val key = "$DIRECTAUDIO_DIR/$set/lib/wine/$relative"
            val target = File(root, key)
            if (ledger.current(key, target)) continue
            val staged = File(target.parentFile, target.name + ".staged")
            var installed = false
            try {
                target.parentFile?.mkdirs()
                File(directAudioPack, "$set/$relative").inputStream().use { input ->
                    staged.outputStream().use { output -> FileUtils.copy(input, output) }
                }
                installed = staged.setReadable(true, false) && staged.renameTo(target)
            } catch (e: Exception) {
                Log.w(TAG, "could not stage DirectAudio $set/$relative", e)
            } finally {
                if (!installed) staged.delete()
            }
            if (installed) ledger.staged(key, target) else Log.e(TAG, "DirectAudio $set/$relative NOT staged")
        }
        for (pack in SERVICE_PACKS.keys) stageStoreService(context, root, pack, ledger)
        stageImeFiles(context, root, ledger)
        ledger.save()
        for (old in arrayOf("aarch64-unix", "aarch64-windows", "i386-windows")) File(root, "$DIRECTAUDIO_DIR/lib/wine/$old").deleteRecursively()
        val preload = StringBuilder(lsePreload(CpuFeatures.lacksAtomics, File(root, LSE_EMU).isFile, lseEmu))
        preload.append("/usr/local/lib/libddsession.so\n")
        if (!File(Environment.getExternalStorageDirectory(), NO_PAD_SWITCH).exists()) {
            preload.append("/usr/local/lib/libfakeinput.so\n")
        }
        com.droiddeck.launcher.runtime.NativeGuest.prepare(context, root)
        val native = com.droiddeck.launcher.runtime.NativeGuest.available(root)
        val nativePreload = preload.toString()
        if (ProotFastPath.enabled(context, native)) {
            val library = com.droiddeck.launcher.agent.AgentEnv.fastPathLibrary(context)
            preload.append(library + "\n")
            if (startsSession && library != ProotFastPath.LIBRARY) Log.i(TAG, "fast path preload: $library (debugging override)")
        }
        val etc = File(root, "etc").apply { mkdirs() }
        File(etc, "droiddeck").mkdirs()
        FileUtils.writeString(File(etc, "droiddeck/native-preload"), nativePreload)
        val staged = File(etc, "ld.so.preload.staged")
        if (!FileUtils.writeString(staged, preload.toString())
            || !staged.renameTo(File(etc, "ld.so.preload"))) {
            staged.delete()
            Log.e(TAG, "could not write ld.so.preload")
        }
        if (!FileUtils.writeString(File(etc, "steam-compatibility-label"), context.getString(R.string.steam_compat_label))) {
            Log.e(TAG, "could not write steam-compatibility-label")
        }
        writeCjkFontConfig(root, etc)
        writeSessionBusPolicy(etc)
        writeDesktopStrings(context, File(etc, "droiddeck").apply { mkdirs() })
        val droiddeckEtc = File(etc, "droiddeck").apply { mkdirs() }
        val stagedSocket = File(droiddeckEtc, "bwrap-socket.staged")
        if (!FileUtils.writeString(stagedSocket, BwrapSpawner.socket(context) + "\n")
            || !stagedSocket.renameTo(File(droiddeckEtc, "bwrap-socket"))) {
            stagedSocket.delete()
            Log.e(TAG, "could not write bwrap-socket")
        }
        val stagedRoot = File(droiddeckEtc, "root-socket.staged")
        if (!FileUtils.writeString(stagedRoot, com.droiddeck.launcher.runtime.RootSpawner.socket(context) + "\n")
            || !stagedRoot.renameTo(File(droiddeckEtc, "root-socket"))) {
            stagedRoot.delete()
            Log.e(TAG, "could not write root-socket")
        }

        BootMovie.syncFromSteam(context)
        val startupMovie = BootMovie.prepare(context)
        val force = SessionPrefs.bootMovieApplyNext(context)
        val steamHomes = listOf(File(root, "root/.local/share/Steam")) +
            listOf(File(root, "root/.droiddeck-x64/.local/share/Steam")).filter { File(it, "config").isDirectory }
        var allDone = true
        var allInstalled = true
        var seen: String? = null
        val activeIsX64 = SessionPrefs.activeSteamClientArch(context) == "x86_64"
        for (home in steamHomes) {
            val movieDir = File(home, "config/uioverrides/movies")
            val config = File(home, "config/config.vdf")
            if (startupMovie == null) {
                for (name in listOf("bigpicture_startup.webm", "steam_os_startup.webm")) {
                    File(movieDir, name).delete()
                    File(movieDir, ".$name.source").delete()
                }
            }
            val bigPictureMovieInstalled = startupMovie != null && stageStartupMovie(startupMovie, movieDir, "bigpicture_startup.webm")
            if (startupMovie != null) stageStartupMovie(startupMovie, movieDir, "steam_os_startup.webm")
            val before = startupMoviePath(config)
            val done = if (bigPictureMovieInstalled) ensureStartupMovieDefault(config, force) else resetMissingStartupMovie(config, force)
            BootMovieReport.note(
                context,
                "stage session=$startsSession pending=$force choice=${SessionPrefs.bootMovie(context)} movie=${startupMovie?.path} " +
                    "staged=$bigPictureMovieInstalled done=$done steam=${home.path} config: $before -> ${startupMoviePath(config)}",
            )
            if (startsSession) {
                synchronized(STEAM_CONFIG) {
                    val shuffle = SessionPrefs.bootMovieShuffle(context)
                    setStartupMovieShuffle(config, shuffle)
                    if (startupMovieShuffle(config) == shuffle) SessionPrefs.setBootMovieShuffleSeen(context, config, shuffle)
                }
                disableIdleSleep(home)
                seedUserDefaults(home)
            }
            if (!done) allDone = false
            if (!bigPictureMovieInstalled) allInstalled = false
            if (done && home.path.contains(".droiddeck-x64") == activeIsX64) seen = if (bigPictureMovieInstalled) BOOT_MOVIE_PATH else ""
        }
        if (force && allDone && allInstalled && startsSession) SessionPrefs.setBootMovieApplyNext(context, false)
        seen?.let { SessionPrefs.setBootMovieSteamSeen(context, it) }
    }

    fun stageVr(context: Context, root: File) = synchronized(STAGE_LOCK) {
        val ledger = StageLedger(File(root, STAGED_LEDGER), apkIdentity(context), partial = true)
        stageVrEntries(context, root, vrEntries, ledger)
        ledger.save()
    }

    private fun stageMaliXwaylandFiles(context: Context, root: File, ledger: StageLedger) {
        val packDir = AddonPack.MALI_XWAYLAND.takeIf { it.installed(context) }?.dir(context)
        for ((asset, relative) in maliXwaylandFiles) {
            val target = File(root, relative)
            if (ledger.current(relative, target)) continue
            val packed = packDir?.let { File(it, "linuxfs/$asset") }?.takeIf { it.isFile }
            if (packed == null && !bundled(context, asset)) continue
            val staged = File(target.parentFile, target.name + ".staged")
            var installed = false
            try {
                target.parentFile?.mkdirs()
                (packed?.inputStream() ?: context.assets.open("linuxfs/$asset")).use { input ->
                    staged.outputStream().use { output -> FileUtils.copy(input, output) }
                }
                installed = staged.setExecutable(true, false) && staged.renameTo(target)
            } catch (e: Exception) {
                Log.w(TAG, "could not stage $relative", e)
            } finally {
                if (!installed) staged.delete()
            }
            if (installed) ledger.staged(relative, target) else Log.e(TAG, "$relative NOT staged")
        }
    }

    private fun stageVrEntries(context: Context, root: File, entries: List<Pair<String, String>>, ledger: StageLedger) {
        val packDir = AddonPack.VR.takeIf { it.installed(context) }?.dir(context)
        for ((packRel, relative) in entries) {
            val target = File(root, relative)
            if (ledger.current(relative, target)) continue
            val packed = packDir?.let { File(it, packRel) }?.takeIf { it.isFile }
            val assetRel = "usr/local/lib/droiddeck-vr/$packRel"
            if (packed == null && !bundled(context, assetRel)) continue
            val staged = File(target.parentFile, target.name + ".staged")
            var installed = false
            try {
                target.parentFile?.mkdirs()
                (packed?.inputStream() ?: context.assets.open("linuxfs/$assetRel")).use { input ->
                    staged.outputStream().use { output -> FileUtils.copy(input, output) }
                }
                installed = staged.setExecutable(true, false) && staged.renameTo(target)
            } catch (e: Exception) {
                Log.w(TAG, "could not stage $relative", e)
            } finally {
                if (!installed) staged.delete()
            }
            if (installed) ledger.staged(relative, target) else Log.e(TAG, "$relative NOT staged")
        }
    }

    private fun stageImeFiles(context: Context, root: File, ledger: StageLedger) {
        val packDir = AddonPack.IME.takeIf { it.installed(context) }?.dir(context)
        if (packDir == null && AddonPack.IME.available) return
        val entries = LinkedHashMap<String, Int>()
        try {
            val text = packDir?.let { File(it, IME_MANIFEST) }?.takeIf { it.isFile }?.readText()
                ?: context.assets.open("linuxfs/$IME_MANIFEST").bufferedReader().use { it.readText() }
            val files = JSONObject(text).getJSONObject("files")
            for (name in files.keys()) {
                entries[name] = files.optJSONObject(name)?.optString("mode").orEmpty().toIntOrNull(8) ?: IME_DEFAULT_MODE
            }
            entries[IME_MANIFEST] = IME_DEFAULT_MODE
        } catch (e: Exception) {
            Log.w(TAG, "the Chinese input payload is not bundled; Steam sessions start without it", e)
            return
        }
        for ((relative, mode) in entries) {
            val target = File(root, relative)
            if (ledger.current(relative, target)) continue
            val packed = packDir?.let { File(it, relative) }?.takeIf { it.isFile }
            val staged = File(target.parentFile, target.name + ".staged")
            var installed = false
            try {
                target.parentFile?.mkdirs()
                (packed?.inputStream() ?: context.assets.open("linuxfs/$relative")).use { input ->
                    staged.outputStream().use { output -> FileUtils.copy(input, output) }
                }
                installed = staged.setReadable(true, false) &&
                    staged.setWritable((mode and 0x80) != 0, true) &&
                    staged.setExecutable((mode and 0x49) != 0, false) &&
                    staged.renameTo(target)
            } catch (e: Exception) {
                Log.w(TAG, "could not stage $relative", e)
            } finally {
                if (!installed) staged.delete()
            }
            if (installed) ledger.staged(relative, target) else Log.e(TAG, "$relative NOT staged")
        }
    }

    internal fun resetMissingStartupMovie(config: File, force: Boolean): Boolean {
        synchronized(STEAM_CONFIG) {
            if (!config.isFile) return true
            val text = runCatching { config.readText() }.getOrElse {
                Log.w(TAG, "could not read Steam config to reset the startup movie", it)
                return false
            }
            val movie = activeStartupMovie(text) ?: return true
            val block = text.substring(movie.keyStart, movie.close + 1)
            val path = scalar(block, "LocalPath").orEmpty()
            if (path.isEmpty()) return true
            val missing = File(config.parentFile, "uioverrides/movies/" + path.removePrefix(BOOT_MOVIES_DIR))
            val gone = path.startsWith(BOOT_MOVIES_DIR) && !missing.isFile && (force || path == BOOT_MOVIE_PATH)
            if (!gone) return false
            val newline = if (text.contains("\r\n")) "\r\n" else "\n"
            val updated = setScalar(setScalar(block, "MovieID", "0", newline), "LocalPath", "", newline)
            val staged = File(config.parentFile, config.name + ".staged")
            return try {
                staged.writeText(text.replaceRange(movie.keyStart, movie.close + 1, updated))
                (staged.renameTo(config)).also { if (!it) staged.delete() }
            } catch (e: Exception) {
                staged.delete()
                Log.w(TAG, "could not reset Steam startup movie selection", e)
                false
            }
        }
    }

    private fun apkIdentity(context: Context): String {
        val apk = File(context.applicationInfo.sourceDir)
        return "${apk.path} ${apk.length()} ${apk.lastModified()}"
    }

    private class StageLedger(private val file: File, private val identity: String, partial: Boolean = false) {
        private val before: Map<String, String> = FileUtils.readString(file)?.lines()
            ?.takeIf { it.firstOrNull() == identity }
            ?.drop(1)?.mapNotNull { line -> line.split('\t').takeIf { it.size == 2 }?.let { it[0] to it[1] } }?.toMap()
            .orEmpty()
        private val after = if (partial) LinkedHashMap(before) else LinkedHashMap()

        fun current(relative: String, target: File): Boolean {
            val mark = mark(target) ?: return false
            if (before[relative] != mark) return false
            after[relative] = mark
            return true
        }

        fun staged(relative: String, target: File) {
            mark(target)?.let { after[relative] = it }
        }

        fun save() {
            if (after == before) return
            val text = (listOf(identity) + after.map { (relative, mark) -> "$relative\t$mark" }).joinToString("\n")
            val staged = File(file.parentFile, file.name + ".staged")
            if (!FileUtils.writeString(staged, text) || !staged.renameTo(file)) {
                staged.delete()
                file.delete()
            }
        }

        private fun mark(target: File): String? =
            if (target.isFile) "${target.length()} ${target.lastModified()} ${target.canExecute()}" else null
    }

    private fun stageStartupMovie(source: File, directory: File, name: String): Boolean {
        val movie = File(directory, name)
        val stamp = File(directory, ".$name.source")
        val identity = "${source.absolutePath}\n${source.length()}\n${source.lastModified()}"
        if (movie.length() == source.length() && runCatching { stamp.readText() }.getOrNull() == identity) return true
        val staged = File(directory, "$name.staged")
        var installed = false
        try {
            directory.mkdirs()
            source.inputStream().use { input ->
                staged.outputStream().use { output -> FileUtils.copy(input, output) }
            }
            installed = staged.setReadable(true, false) && staged.renameTo(movie)
            if (installed) {
                FileUtils.writeString(stamp, identity)
                File(directory, name.removeSuffix(".webm") + ".jpg").delete()
            }
        } catch (e: Exception) {
            Log.w(TAG, "could not stage Steam startup movie $name", e)
        } finally {
            if (!installed) staged.delete()
        }
        if (!installed) Log.e(TAG, "Steam startup movie $name NOT staged")
        return installed
    }

    private data class VdfBlock(val keyStart: Int, val open: Int, val close: Int)

    internal const val BOOT_MOVIES_DIR = "/uioverrides/movies/"
    internal const val BOOT_MOVIE_PATH = "/uioverrides/movies/bigpicture_startup.webm"

    private fun customizationMovie(text: String): VdfBlock? {
        var from = 0
        while (true) {
            val customization = findObject(text, "Customization", from, text.length) ?: return null
            findObject(text, "StartupMovie", customization.open + 1, customization.close)?.let { return it }
            from = customization.close + 1
        }
    }

    private fun olderMovie(text: String): VdfBlock? {
        val inside = customizationMovie(text)
        var from = 0
        while (true) {
            val movie = findObject(text, "StartupMovie", from, text.length) ?: return null
            if (inside == null || movie.keyStart != inside.keyStart) return movie
            from = movie.close + 1
        }
    }

    private fun activeStartupMovie(text: String): VdfBlock? = customizationMovie(text) ?: olderMovie(text)

    internal fun startupMoviePath(config: File): String? = startupMovieLocalPath(config)?.takeIf { it.isNotEmpty() }

    internal fun startupMovieLocalPath(config: File): String? {
        val text = runCatching { config.readText() }.getOrNull() ?: return null
        val movie = activeStartupMovie(text) ?: return null
        return scalar(text.substring(movie.keyStart, movie.close + 1), "LocalPath")
    }

    internal fun startupMovieShuffle(config: File): Boolean? {
        val text = runCatching { config.readText() }.getOrNull() ?: return null
        val movie = activeStartupMovie(text) ?: return false
        return scalar(text.substring(movie.keyStart, movie.close + 1), "Shuffle") == "1"
    }

    internal fun withStartupMovieShuffle(text: String, on: Boolean): String {
        val newline = if (text.contains("\r\n")) "\r\n" else "\n"
        val value = if (on) "1" else "0"
        return listOfNotNull(customizationMovie(text), olderMovie(text)).sortedByDescending { it.keyStart }.fold(text) { acc, movie ->
            val block = acc.substring(movie.keyStart, movie.close + 1)
            if (!on && scalar(block, "Shuffle") == null) acc else acc.replaceRange(movie.keyStart, movie.close + 1, setScalar(block, "Shuffle", value, newline))
        }
    }

    internal fun setStartupMovieShuffle(config: File, on: Boolean): Boolean {
        synchronized(STEAM_CONFIG) {
            if (!config.isFile) return false
            val text = runCatching { config.readText() }.getOrElse {
                Log.w(TAG, "could not read Steam config to set the startup movie shuffle", it)
                return false
            }
            val updated = withStartupMovieShuffle(text, on)
            if (updated == text) return true
            val staged = File(config.parentFile, config.name + ".staged")
            return try {
                staged.writeText(updated)
                staged.renameTo(config).also { if (!it) staged.delete() }
            } catch (e: Exception) {
                staged.delete()
                Log.w(TAG, "could not set Steam startup movie shuffle", e)
                false
            }
        }
    }

    internal fun startupMovieBlock(config: File): String? {
        val text = runCatching { config.readText() }.getOrNull() ?: return null
        val parts = listOfNotNull(
            customizationMovie(text)?.let { "under Customization:\n" + text.substring(it.keyStart, it.close + 1) },
            olderMovie(text)?.let { "older place:\n" + text.substring(it.keyStart, it.close + 1) },
        )
        return parts.takeIf { it.isNotEmpty() }?.joinToString("\n")
    }

    internal fun customizationBlock(config: File): String? {
        val text = runCatching { config.readText() }.getOrNull() ?: return null
        val customization = findObject(text, "Customization", 0, text.length) ?: return null
        val before = text.substring(0, customization.keyStart).lines().takeLast(4).joinToString("\n")
        return (before + "\n" + text.substring(customization.keyStart, customization.close + 1)).take(4000)
    }

    private fun pointAt(text: String, movie: VdfBlock, path: String, newline: String): String {
        val block = text.substring(movie.keyStart, movie.close + 1)
        return text.replaceRange(movie.keyStart, movie.close + 1, setScalar(setScalar(block, "MovieID", "0", newline), "LocalPath", path, newline))
    }

    internal fun ensureStartupMovieDefault(config: File, force: Boolean = false): Boolean {
        synchronized(STEAM_CONFIG) {
            val path = BOOT_MOVIE_PATH
            val legacyPath = "/uioverrides/movies/droiddeck-startup.webm"
            var text = if (config.isFile) runCatching { config.readText() }.getOrElse {
                Log.w(TAG, "could not read Steam config for startup movie", it)
                return false
            } else ""
            val newline = if (text.contains("\r\n")) "\r\n" else "\n"
            val custom = customizationMovie(text)
            val active = custom ?: olderMovie(text)
            if (active != null) {
                val block = text.substring(active.keyStart, active.close + 1)
                val selectedId = scalar(block, "MovieID")
                val selectedPath = scalar(block, "LocalPath")
                if (selectedPath == path && custom != null) {
                    Log.i(TAG, "Steam startup movie is set to DroidDeck")
                    return true
                }
                val legacyDefault = selectedId == "0" && selectedPath == legacyPath
                val hasExplicitSelection =
                    (!selectedId.isNullOrEmpty() && selectedId != "0") || !selectedPath.isNullOrEmpty()
                if (!force && !legacyDefault && hasExplicitSelection && selectedPath != path) {
                    Log.i(TAG, "Steam startup movie selection preserved")
                    return false
                }
            }
            val targets = listOfNotNull(customizationMovie(text), olderMovie(text)).sortedByDescending { it.keyStart }
            for (target in targets) text = pointAt(text, target, path, newline)
            if (olderMovie(text) == null) {
                val steam = findSteamBlock(text)
                if (steam == null) {
                    if (text.isNotBlank() && customizationMovie(text) == null) {
                        Log.w(TAG, "Steam config has no Steam settings block; startup movie default not set")
                        return false
                    }
                    if (text.isBlank()) {
                        text = "\"InstallConfigStore\"${newline}{${newline}\t\"Software\"${newline}\t{${newline}\t\t\"Valve\"${newline}\t\t{${newline}\t\t\t\"Steam\"${newline}\t\t\t{${newline}"
                        val section = startupMovieSection("\t\t\t\t", path, newline)
                        text += section + newline + "\t\t\t}" + newline + "\t\t}" + newline + "\t}" + newline + "}"
                    }
                } else {
                    val lineStart = text.lastIndexOf('\n', steam.close).let { if (it < 0) 0 else it + 1 }
                    val indent = text.substring(lineStart, steam.close).takeWhile { it == '\t' || it == ' ' }
                    val section = startupMovieSection(indent + "\t", path, newline)
                    text = text.substring(0, lineStart) + section + newline + indent + text.substring(lineStart)
                }
            }
            if (customizationMovie(text) == null) text = withCustomization(text, path, newline)
            val staged = File(config.parentFile, config.name + ".staged")
            return try {
                config.parentFile?.mkdirs()
                staged.writeText(text)
                if (!staged.renameTo(config)) {
                    staged.delete()
                    Log.e(TAG, "could not write Steam startup movie selection")
                    false
                } else {
                    Log.i(TAG, "Steam startup movie default selected")
                    true
                }
            } catch (e: Exception) {
                staged.delete()
                Log.w(TAG, "could not write Steam startup movie selection", e)
                false
            }
        }
    }

    private const val USER_DEFAULTS_MARKER = "droiddeck-user-defaults-initialized"
    private const val BATTERY_PREFERENCES = "CachedBatteryPreferences"
    private const val UI_STATE = "UIStoreLocalSteamUIState"
    private const val SORT_RECENT_OFF = "\\\"bSortedByRecent\\\":false"
    private const val SORT_RECENT_ON = "\\\"bSortedByRecent\\\":true"
    private const val LIBRARY_BIG_ART = "LibraryHomeBigArt"
    private const val BATTERY_PERCENT_ON = "{\\\"bShowBatteryPercentage\\\":true}"

    /**
     * Seeds opinionated first-run defaults into each Steam account's localconfig.vdf: battery percentage shown and
     * download speeds in bytes rather than bits, and the library sorted by recently played. A value is written once per account and only when the key is
     * absent, so a later choice made in Steam is never overridden. Runs while Steam is stopped, as it keeps the
     * file in memory and rewrites it.
     */
    internal fun seedUserDefaults(steamHome: File) {
        val users = File(steamHome, "userdata").listFiles { f -> f.isDirectory && f.name.all(Char::isDigit) && f.name != "0" } ?: return
        for (user in users) {
            val configDir = File(user, "config")
            val marker = File(configDir, USER_DEFAULTS_MARKER)
            val file = File(configDir, "localconfig.vdf")
            if (marker.exists() || !file.isFile) continue
            try {
                val text = file.readText()
                val updated = withUserDefaults(text) ?: continue
                if (updated != text) {
                    val staged = File(configDir, file.name + ".staged")
                    staged.writeText(updated)
                    if (!staged.renameTo(file)) { staged.delete(); continue }
                }
                marker.writeText("1\n")
            } catch (e: Exception) {
                Log.w(TAG, "could not seed Steam user defaults", e)
            }
        }
    }

    internal fun withUserDefaults(text: String): String? {
        val newline = if (text.contains("\r\n")) "\r\n" else "\n"
        val root = findObject(text, "UserLocalConfigStore", 0, text.length) ?: return null
        var out = text
        val system = findObject(out, "system", root.open + 1, root.close)
        if (system == null) {
            out = insertInto(out, root, listOf("\"system\"", "{", "\t\"displayratesasbits\"\t\t\"0\"", "}"), newline)
        } else if (!hasKey(out.substring(system.keyStart, system.close + 1), "displayratesasbits")) {
            val block = out.substring(system.keyStart, system.close + 1)
            out = out.replaceRange(system.keyStart, system.close + 1, setScalar(block, "displayratesasbits", "0", newline))
        }
        val reroot = findObject(out, "UserLocalConfigStore", 0, out.length) ?: return out
        val web = findObject(out, "WebStorage", reroot.open + 1, reroot.close)
        if (web == null) {
            out = insertInto(out, reroot, listOf("\"WebStorage\"", "{", "\t\"$BATTERY_PREFERENCES\"\t\t\"$BATTERY_PERCENT_ON\"", "}"), newline)
        } else if (!hasKey(out.substring(web.keyStart, web.close + 1), BATTERY_PREFERENCES)) {
            val block = out.substring(web.keyStart, web.close + 1)
            out = out.replaceRange(web.keyStart, web.close + 1, setScalar(block, BATTERY_PREFERENCES, BATTERY_PERCENT_ON, newline))
        }
        out = seedRecentSort(out, newline)
        val last = findObject(out, "UserLocalConfigStore", 0, out.length) ?: return out
        if (!hasKey(out.substring(last.open + 1, last.close), LIBRARY_BIG_ART)) {
            out = insertInto(out, last, listOf("\"$LIBRARY_BIG_ART\"\t\t\"1\""), newline)
        }
        return out
    }

    // The library sort lives inside a JSON string; Steam writes bSortedByRecent:false until the player picks a sort,
    // so the first seed flips it once and the marker file keeps a later choice.
    private fun seedRecentSort(text: String, newline: String): String {
        val root = findObject(text, "UserLocalConfigStore", 0, text.length) ?: return text
        val web = findObject(text, "WebStorage", root.open + 1, root.close) ?: return text
        val block = text.substring(web.keyStart, web.close + 1)
        if (!hasKey(block, UI_STATE)) {
            return text.replaceRange(web.keyStart, web.close + 1,
                setScalar(block, UI_STATE, "{\\\"nVersion\\\":1,$SORT_RECENT_ON}", newline))
        }
        return text.replaceRange(web.keyStart, web.close + 1, block.replace(SORT_RECENT_OFF, SORT_RECENT_ON))
    }

    private fun hasKey(block: String, key: String) = Regex("(?m)^[\\t ]*\"${Regex.escape(key)}\"[\\t ]").containsMatchIn(block)

    private fun insertInto(text: String, parent: VdfBlock, lines: List<String>, newline: String): String {
        val lineStart = text.lastIndexOf('\n', parent.close).let { if (it < 0) 0 else it + 1 }
        val before = text.substring(lineStart, parent.close)
        val indent = before.takeWhile { it == '\t' || it == ' ' } + "\t"
        val section = lines.joinToString(newline) { indent + it } + newline
        if (before.isBlank()) return text.substring(0, lineStart) + section + text.substring(lineStart)
        return text.substring(0, parent.close) + newline + section + text.substring(parent.close)
    }

    private val IDLE_SLEEP_TIMERS = listOf("IdleSuspendBatterySeconds", "IdleSuspendACSeconds")

    internal fun disableIdleSleep(steamHome: File): Boolean {
        synchronized(STEAM_CONFIG) {
            val config = File(steamHome, "config/config.vdf")
            val text = runCatching { config.readText() }.getOrNull() ?: return false
            val newline = if (text.contains("\r\n")) "\r\n" else "\n"
            val steam = findSteamBlock(text) ?: return false
            val system = findObject(text, "system", steam.open + 1, steam.close)
            val updated = if (system != null) {
                val block = text.substring(system.keyStart, system.close + 1)
                text.replaceRange(system.keyStart, system.close + 1, IDLE_SLEEP_TIMERS.fold(block) { acc, key -> setScalar(acc, key, "0", newline) })
            } else {
                val lineStart = text.lastIndexOf('\n', steam.close).let { if (it < 0) 0 else it + 1 }
                val indent = text.substring(lineStart, steam.close).takeWhile { it == '\t' || it == ' ' } + "\t"
                val section = (listOf(indent + "\"system\"", indent + "{") +
                    IDLE_SLEEP_TIMERS.map { "$indent\t\"$it\"\t\t\"0\"" } + (indent + "}")).joinToString(newline) + newline
                text.substring(0, lineStart) + section + text.substring(lineStart)
            }
            val staged = File(config.parentFile, config.name + ".staged")
            return try {
                if (updated != text) {
                    staged.writeText(updated)
                    if (!staged.renameTo(config)) { staged.delete(); return false }
                }
                true
            } catch (e: Exception) {
                staged.delete()
                Log.w(TAG, "could not disable Steam's idle sleep", e)
                false
            }
        }
    }

    private fun withCustomization(text: String, path: String, newline: String): String {
        val root = findObject(text, "InstallConfigStore", 0, text.length) ?: return text
        val lineStart = text.lastIndexOf('\n', root.close).let { if (it < 0) 0 else it + 1 }
        val indent = text.substring(lineStart, root.close).takeWhile { it == '\t' || it == ' ' }
        val section = listOf(indent + "\t\"Customization\"", indent + "\t{", startupMovieSection(indent + "\t\t", path, newline), indent + "\t}").joinToString(newline)
        return text.substring(0, lineStart) + section + newline + text.substring(lineStart)
    }

    private fun findSteamBlock(text: String): VdfBlock? {
        val install = findObject(text, "InstallConfigStore", 0, text.length) ?: return null
        val software = findObject(text, "Software", install.open + 1, install.close) ?: return null
        val valve = findObject(text, "Valve", software.open + 1, software.close) ?: return null
        return findObject(text, "Steam", valve.open + 1, valve.close)
    }

    private fun findObject(text: String, key: String, start: Int, end: Int): VdfBlock? {
        val pattern = Regex("(?m)^[\\t ]*\"${Regex.escape(key)}\"[\\t ]*(?:\\r?\\n[\\t ]*)?\\{")
        val match = pattern.find(text, start)?.takeIf { it.range.first < end && it.range.last < end } ?: return null
        val open = text.indexOf('{', match.range.first).takeIf { it < end } ?: return null
        var depth = 0
        var quoted = false
        var escaped = false
        for (index in open until end) {
            val char = text[index]
            if (quoted) {
                if (escaped) escaped = false
                else if (char == '\\') escaped = true
                else if (char == '\"') quoted = false
            } else {
                when (char) {
                    '\"' -> quoted = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) return VdfBlock(match.range.first, open, index)
                    }
                }
            }
        }
        return null
    }

    private fun scalar(block: String, key: String): String? {
        val pattern = Regex("(?m)^[\\t ]*\"${Regex.escape(key)}\"[\\t ]+\"([^\"\\r\\n]*)\"")
        return pattern.find(block)?.groupValues?.get(1)
    }

    private fun setScalar(block: String, key: String, value: String, newline: String): String {
        val pattern = Regex("(?m)^([\\t ]*\"${Regex.escape(key)}\"[\\t ]+)\"[^\"\\r\\n]*\"([\\t ]*(?://[^\\r\\n]*)?)$")
        val match = pattern.find(block)
        if (match != null) return block.replaceRange(match.range, match.groupValues[1] + "\"" + value + "\"" + match.groupValues[2])
        val close = block.lastIndexOf('}')
        if (close < 0) return block
        val lineStart = block.lastIndexOf('\n', close).let { if (it < 0) 0 else it + 1 }
        val indent = block.substring(lineStart, close).takeWhile { it == '\t' || it == ' ' } + "\t"
        val entry = indent + "\"" + key + "\"\t\t\"" + value + "\"" + newline
        return block.substring(0, lineStart) + entry + block.substring(lineStart)
    }

    private fun startupMovieSection(indent: String, path: String, newline: String): String = listOf(
        indent + "\"StartupMovie\"",
        indent + "{",
        indent + "\t\"MovieID\"\t\t\"0\"",
        indent + "\t\"LocalPath\"\t\t\"" + path + "\"",
        indent + "}",
    ).joinToString(newline)

    fun logDirectory(context: Context): File = LinuxRuntime.logDir(context).apply { mkdirs() }

    private val DESKTOP_STRINGS = listOf(
        "desktop_restore_title" to R.string.desktop_restore_title,
        "desktop_restore_body" to R.string.desktop_restore_body,
        "desktop_restore_done_title" to R.string.desktop_restore_done_title,
        "desktop_restore_done_body" to R.string.desktop_restore_done_body,
        "desktop_restore_failed_title" to R.string.desktop_restore_failed_title,
        "desktop_restore_failed_body" to R.string.desktop_restore_failed_body,
    )

    private fun writeDesktopStrings(context: Context, dir: File) {
        val text = DESKTOP_STRINGS.joinToString("") { (key, id) ->
            key + "=" + context.getString(id).replace("\\", "\\\\").replace("%", "%%").replace("\n", "\\n") + "\n"
        }
        val target = File(dir, "strings")
        if (FileUtils.readString(target) == text) return
        val staged = File(dir, "strings.staged")
        if (!FileUtils.writeString(staged, text) || !staged.renameTo(target)) {
            staged.delete()
            Log.e(TAG, "could not write desktop strings")
        }
    }

    /**
     * A session bus admits only its owner, and with droiddeck-user (the native hook's ordinary
     * user) a root process and a user's share the bus while the kernel sees one Android uid.
     */
    private fun writeSessionBusPolicy(etc: File) {
        val xml = """<!DOCTYPE busconfig PUBLIC "-//freedesktop//DTD D-Bus Bus Configuration 1.0//EN"
 "http://www.freedesktop.org/standards/dbus/1.0/busconfig.dtd">
<busconfig>
  <policy context="default">
    <allow user="*"/>
  </policy>
</busconfig>
"""
        val conf = File(etc, "dbus-1/session.d/droiddeck-users.conf")
        conf.parentFile?.mkdirs()
        if (!FileUtils.writeString(conf, xml)) Log.e(TAG, "could not write the session bus policy")
    }

    private fun writeCjkFontConfig(root: File, etc: File) {
        try {
            val confDir = File(etc, "fonts/conf.d").apply { mkdirs() }
            val conf = File(confDir, "99-droiddeck-cjk.conf")
            val xml = """<?xml version="1.0"?>
<!DOCTYPE fontconfig SYSTEM "fonts.dtd">
<fontconfig>
  <dir>/usr/local/share/fonts/android</dir>
  <dir>/system/fonts</dir>
  <match target="pattern">
    <test name="lang" compare="contains"><string>ja</string></test>
    <test name="family" qual="any"><string>sans-serif</string></test>
    <edit name="family" mode="prepend" binding="strong"><string>Noto Sans CJK JP</string></edit>
  </match>
  <match target="pattern">
    <test name="lang" compare="contains"><string>ja</string></test>
    <test name="family" qual="any"><string>serif</string></test>
    <edit name="family" mode="prepend" binding="strong"><string>Noto Serif CJK JP</string></edit>
  </match>
  <match target="pattern">
    <test name="lang" compare="eq"><string>zh</string></test>
    <test name="family" qual="any"><string>sans-serif</string></test>
    <edit name="family" mode="prepend" binding="strong"><string>Noto Sans CJK SC</string></edit>
  </match>
  <match target="pattern">
    <test name="lang" compare="eq"><string>zh</string></test>
    <test name="family" qual="any"><string>serif</string></test>
    <edit name="family" mode="prepend" binding="strong"><string>Noto Serif CJK SC</string></edit>
  </match>
  <match target="pattern">
    <test name="lang" compare="eq"><string>zh-cn</string></test>
    <test name="family" qual="any"><string>sans-serif</string></test>
    <edit name="family" mode="prepend" binding="strong"><string>Noto Sans CJK SC</string></edit>
  </match>
  <match target="pattern">
    <test name="lang" compare="eq"><string>zh-cn</string></test>
    <test name="family" qual="any"><string>serif</string></test>
    <edit name="family" mode="prepend" binding="strong"><string>Noto Serif CJK SC</string></edit>
  </match>
  <match target="pattern">
    <test name="lang" compare="eq"><string>zh-tw</string></test>
    <test name="family" qual="any"><string>sans-serif</string></test>
    <edit name="family" mode="prepend" binding="strong"><string>Noto Sans CJK TC</string></edit>
  </match>
  <match target="pattern">
    <test name="lang" compare="eq"><string>zh-tw</string></test>
    <test name="family" qual="any"><string>serif</string></test>
    <edit name="family" mode="prepend" binding="strong"><string>Noto Serif CJK TC</string></edit>
  </match>
  <match target="pattern">
    <test name="lang" compare="eq"><string>zh-hk</string></test>
    <test name="family" qual="any"><string>sans-serif</string></test>
    <edit name="family" mode="prepend" binding="strong"><string>Noto Sans CJK TC</string></edit>
  </match>
  <match target="pattern">
    <test name="lang" compare="eq"><string>zh-hk</string></test>
    <test name="family" qual="any"><string>serif</string></test>
    <edit name="family" mode="prepend" binding="strong"><string>Noto Serif CJK TC</string></edit>
  </match>
  <match target="pattern">
    <test name="lang" compare="contains"><string>ko</string></test>
    <test name="family" qual="any"><string>sans-serif</string></test>
    <edit name="family" mode="prepend" binding="strong"><string>Noto Sans CJK KR</string></edit>
  </match>
  <match target="pattern">
    <test name="lang" compare="contains"><string>ko</string></test>
    <test name="family" qual="any"><string>serif</string></test>
    <edit name="family" mode="prepend" binding="strong"><string>Noto Serif CJK KR</string></edit>
  </match>
</fontconfig>
"""
            if (!conf.isFile || FileUtils.readString(conf) != xml) {
                val staged = File(confDir, conf.name + ".staged")
                if (FileUtils.writeString(staged, xml) && staged.renameTo(conf)) {
                    Log.i(TAG, "Wrote CJK fontconfig 99-droiddeck-cjk.conf")
                } else {
                    staged.delete()
                    Log.e(TAG, "Could not write CJK fontconfig")
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "CJK fontconfig setup failed", e)
        }
    }
}
