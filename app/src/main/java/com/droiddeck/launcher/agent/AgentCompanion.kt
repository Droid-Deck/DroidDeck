package com.droiddeck.launcher.agent

import android.content.Context
import com.droiddeck.launcher.companion.CompanionStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** `droiddeckctl companion`: install packages pushed to the agent inbox and turn them on for a game. */
internal object AgentCompanion {
    fun handle(context: Context, request: JSONObject): JSONObject {
        AgentAccess.requireCommands(context)
        when (request.optString("op", "list")) {
            "list" -> Unit
            "import" -> {
                val name = request.getString("name")
                require(Regex("[A-Za-z0-9._-]{1,96}").matches(name) && name != "." && name != "..") { "Bad file name" }
                val file = File(AgentEnv.inbox(context), name)
                require(file.isFile) { "No $name in the agent inbox" }
                val pkg = try {
                    file.inputStream().use { CompanionStore.import(context, it) }
                } finally {
                    file.delete()
                }
                request.optLong("appId").takeIf { it > 0 }?.let { CompanionStore.setEnabled(context, it, pkg.manifest.id) }
            }
            "enable" -> CompanionStore.setEnabled(context, request.getLong("appId"), request.getString("id"))
            "disable" -> CompanionStore.setEnabled(context, request.getLong("appId"), null)
            "remove" -> CompanionStore.remove(context, request.getString("id"))
            else -> return JSONObject().put("ok", false).put("error", "UNKNOWN_OP")
        }
        val packages = JSONArray()
        for (pkg in CompanionStore.installed(context)) packages.put(JSONObject()
            .put("id", pkg.manifest.id).put("name", pkg.manifest.name).put("version", pkg.manifest.version)
            .put("games", JSONArray(pkg.manifest.steamApps)))
        val enabled = JSONObject()
        CompanionStore.enabledGames(context).forEach { (app, id) -> enabled.put(app.toString(), id) }
        return JSONObject().put("ok", true).put("command", "companion").put("packages", packages).put("enabled", enabled)
    }
}
