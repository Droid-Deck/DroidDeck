package com.droiddeck.launcher.runtime

import android.content.Context
import java.util.UUID
import org.json.JSONObject

internal class SessionMounts(private val full: List<String>, identity: List<String>, restored: UUID? = null) {
    val shared = if (identity.isEmpty()) full else full - identity.toSet()
    val deckSession = if (identity.isEmpty()) null else restored ?: UUID.randomUUID()
    val steamEnvironment = deckSession?.let { "$DECK_SESSION=$it" }

    companion object {
        const val DECK_SESSION = "DD_STEAM_DECK_SESSION"

        @Volatile @JvmField var current: SessionMounts? = null

        // Snapshot metadata is guest-writable. Keep the caller token on the Android side.
        private fun snapshots(context: Context) = context.getSharedPreferences("deck_sessions", Context.MODE_PRIVATE)

        fun remember(context: Context, slot: String, savedAt: Long, token: UUID?) {
            if (token == null) return
            if (!snapshots(context).edit().putString("$slot:$savedAt", token.toString()).commit()) {
                android.util.Log.w("SessionMounts", "Could not persist the snapshot's Deck identity")
            }
        }

        fun forget(context: Context, slot: String) {
            removeWhere(context) { it.substringBeforeLast(':') == slot }
        }

        fun prune(context: Context, kept: Map<String, Long>, pending: Set<String>) {
            removeWhere(context) { key ->
                val slot = key.substringBeforeLast(':')
                slot !in pending && kept[slot]?.toString() != key.substringAfterLast(':')
            }
        }

        private fun removeWhere(context: Context, obsolete: (String) -> Boolean) {
            val prefs = snapshots(context)
            val keys = prefs.all.keys.filter(obsolete)
            if (keys.isEmpty()) return
            val editor = prefs.edit()
            keys.forEach { editor.remove(it) }
            editor.apply()
        }

        fun restore(context: Context, slot: String, savedAt: Long): UUID? {
            val value = snapshots(context).getString("$slot:$savedAt", null) ?: return null
            return runCatching { UUID.fromString(value) }.getOrNull()
        }

        fun forRequest(context: Context, request: JSONObject) =
            select(context, request.optJSONObject("env")?.optString(DECK_SESSION))

        fun select(context: Context, session: String?): List<String> {
            val mounts = current ?: return LinuxRuntime.lastBinds(context)
            return if (session != null && session == mounts.deckSession?.toString()) mounts.full else mounts.shared
        }
    }
}
