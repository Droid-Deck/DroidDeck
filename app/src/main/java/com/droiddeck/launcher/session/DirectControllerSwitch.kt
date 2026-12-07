package com.droiddeck.launcher.session

import android.content.Context
import com.droiddeck.launcher.core.GameEnvironment
import com.droiddeck.launcher.runtime.LinuxRuntime
import java.io.File

/**
 * dd-directcontroller's mode file. DroidDeck-Bionic's launch.sh writes it beside the controller folder when a game set to start
 * without Steam reads XInput through dd-directcontroller; the game's DLLs read it while it runs ('1' the pad state, '0' Wine's own
 * xinput). No file = the session's game does not use dd-directcontroller.
 */
object DirectControllerSwitch {
    const val FILE = "dd-directcontroller.mode"

    fun file(context: Context): File = File(LinuxRuntime.sessionRoot(context), "dev/$FILE")

    /** The running game's mode, or null when it does not use dd-directcontroller. */
    fun state(context: Context): Boolean? = runCatching {
        when (file(context).takeIf { it.isFile }?.readText()?.trim()) {
            "1" -> true
            "0" -> false
            else -> null
        }
    }.getOrNull()

    /** One request after another, in call order: the last switch sets both the live mode and the saved choice. */
    private val queue = java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it, "dd-directcontroller") }

    /** Switches the running game now and remembers the choice for its next start. */
    fun set(context: Context, on: Boolean) {
        val app = context.applicationContext
        queue.execute {
            runCatching { file(app).takeIf { it.isFile }?.writeText(if (on) "1\n" else "0\n") }
            val scope = NoSteamLaunch.scopeOf(SessionState.program, SessionState.programArgs) { NoSteamLaunch.battleNetTitleScope(app, it) }
            if (!scope.isNullOrEmpty() && GameEnvironment.validScope(scope)) runCatching {
                GameEnvironmentStore.setGameDirectController(app, scope, on)
            }
        }
    }

    /** A session starts without the file: only a launch that uses dd-directcontroller writes it again. */
    fun clear(context: Context) {
        file(context).delete()
    }
}
