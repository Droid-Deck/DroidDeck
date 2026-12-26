package com.droiddeck.launcher.runtime

import android.content.Context
import java.util.UUID
import org.json.JSONObject

internal class SessionMounts(private val full: List<String>, identity: List<String>) {
    val shared = if (identity.isEmpty()) full else full - identity.toSet()
    private val deckSession = if (identity.isEmpty()) null else UUID.randomUUID().toString()
    val steamEnvironment = deckSession?.let { "$DECK_SESSION=$it" }

    companion object {
        private const val DECK_SESSION = "DD_STEAM_DECK_SESSION"

        @Volatile @JvmField var current: SessionMounts? = null

        fun forRequest(context: Context, request: JSONObject): List<String> {
            val mounts = current ?: return LinuxRuntime.lastBinds(context)
            val session = request.optJSONObject("env")?.optString(DECK_SESSION)
            return if (session != null && session == mounts.deckSession) mounts.full else mounts.shared
        }
    }
}
