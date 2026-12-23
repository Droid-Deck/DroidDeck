package com.droiddeck.launcher.agent

import android.content.Context
import android.os.Parcel
import android.os.ParcelFileDescriptor
import java.io.File

object AgentAccess {
    const val MAX_REQUEST_CHARS = 256 * 1024
    private const val PREFS = "agent"
    private const val KEY_COMMANDS = "commands"

    const val PROTECTED_PREFS = PREFS

    private val commandLock = Any()
    private var commandGrant = CommandGrant()
    private var revocationPipe: Array<ParcelFileDescriptor>? = null

    internal class CommandGrant {
        fun isValid(context: Context) = synchronized(commandLock) {
            commandGrant === this && commandsAllowed(context)
        }

        private fun revocationReader(): ParcelFileDescriptor {
            // Only the app owns the writer. Revocation and app death both hang up every worker's reader.
            val pipe = revocationPipe ?: ParcelFileDescriptor.createPipe().also { revocationPipe = it }
            return pipe[0]
        }

        fun openRevocationSignal(context: Context): ParcelFileDescriptor = synchronized(commandLock) {
            check(isValid(context)) { "Camera authorization expired" }
            ParcelFileDescriptor.dup(revocationReader().fileDescriptor)
        }

        fun writeRevocationSignal(context: Context, reply: Parcel): Boolean = synchronized(commandLock) {
            if (!isValid(context)) return false
            reply.writeFileDescriptor(revocationReader().fileDescriptor)
            true
        }

        fun publishIfValid(context: Context, pending: File, target: File): Boolean = synchronized(commandLock) {
            isValid(context) && !target.exists() && pending.renameTo(target)
        }
    }

    fun commandsAllowed(context: Context): Boolean =
        prefs(context).getBoolean(KEY_COMMANDS, false)

    fun commandsEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_COMMANDS, false)

    fun setCommandsEnabled(context: Context, enabled: Boolean) {
        synchronized(commandLock) {
            // Re-enabling commands must not revive work queued under the previous grant.
            if (!enabled) {
                revocationPipe?.forEach { runCatching { it.close() } }
                revocationPipe = null
                commandGrant = CommandGrant()
            }
            prefs(context).edit().putBoolean(KEY_COMMANDS, enabled).apply()
        }
        if (!enabled) {
            runCatching { AgentEnv.revoke(context) }
                .onFailure { android.util.Log.w("AgentAccess", "Could not finish clearing debugging experiments") }
        }
    }

    fun requireCommands(context: Context) {
        if (!commandsAllowed(context)) throw AgentException(
            "AGENT_COMMANDS_DISABLED",
            "droiddeckctl is off: turn on Setup > Developer > droiddeckctl on the device",
        )
    }

    private val uiCaller = ThreadLocal<Context>()

    internal fun dispatchUiAction(context: Context, action: () -> Unit) {
        val previous = uiCaller.get()
        uiCaller.set(context)
        try {
            action()
        } finally {
            if (previous == null) uiCaller.remove() else uiCaller.set(previous)
        }
    }

    internal fun commandsAllowedForUiAction(): Boolean = uiCaller.get()?.let(::commandsAllowed) ?: true

    internal fun requireCommandGrant(context: Context): CommandGrant = synchronized(commandLock) {
        requireCommands(context)
        commandGrant
    }

    internal fun requireCommandsForUiAction(): CommandGrant? = uiCaller.get()?.let(::requireCommandGrant)

    internal fun requireWearerApproval() {
        if (uiCaller.get() != null) throw AgentException("PROTECTED_CONTROL", "Approve the SDK on the device")
    }

    fun requireStart(context: Context, request: org.json.JSONObject) {
        if (request.optString("mode") == "run") requireCommands(context)
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}

class AgentException(val code: String, message: String) : RuntimeException(message)
