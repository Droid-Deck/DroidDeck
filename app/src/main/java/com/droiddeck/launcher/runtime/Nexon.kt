package com.droiddeck.launcher.runtime

import android.content.Context
import com.droiddeck.launcher.frontend.Library
import com.droiddeck.launcher.session.NoSteamLaunch
import com.droiddeck.launcher.stores.Store

object Nexon {
    const val APP_ID = 2201491781L

    internal const val SETUP = "setup"

    val CLIENT = WindowsClient(
        Store.NEXON, APP_ID,
        "https://download.nxfs.nexon.com/download-launcher?file=NexonLauncherSetup.exe",
        "root/.cache/droiddeck/nexon/NexonLauncherSetup.exe",
        "Program Files (x86)/Nexon/Nexon Launcher/nexon_launcher.exe",
        "Program Files (x86)/Nexon/Nexon Launcher/nexon_launcher.exe",
        Library.NEXON_LAUNCHER, com.droiddeck.launcher.R.string.nexon_name,
    )

    fun entry(context: Context): Library.SteamGame? = when {
        CLIENT.installed(context) -> CLIENT.launcherEntry(true)
        WindowsClient.setupReady(CLIENT.setup(context)) -> Library.SteamGame(
            appId = APP_ID.toInt(), name = Store.NEXON.label, art = null, library = Library.NEXON_LAUNCHER,
            gameId = APP_ID, source = Store.NEXON.id, storeId = SETUP,
        )
        else -> null
    }

    fun command(game: Library.SteamGame): NoSteamLaunch.Command {
        val exe = if (game.storeId == SETUP) CLIENT.guestSetup else CLIENT.guestLauncher
        return NoSteamLaunch.Command(
            NoSteamLaunch.PROTON_RUN,
            listOf("--app", APP_ID.toString(), "--dir", exe.substringBeforeLast('/'), "--", exe),
            game.name,
        )
    }
}
