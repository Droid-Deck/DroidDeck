package com.droiddeck.launcher.agent

import android.content.Context
import com.droiddeck.launcher.gpu.DriverBundle
import com.droiddeck.launcher.gpu.LinuxVulkanDriver
import com.droiddeck.launcher.gpu.LinuxVulkanDriverManager
import com.droiddeck.launcher.gpu.TurnipDriver
import com.droiddeck.launcher.session.SessionPrefs
import com.droiddeck.launcher.session.SessionState
import com.droiddeck.launcher.wayland.CompositorHost
import org.json.JSONArray
import org.json.JSONObject

/** The driver menus (Settings > GPU > Linux / Host Vulkan) as a machine API. Selection persists
 * exactly like a row tap in the menus; nothing starts or restarts anything. */
object AgentDrivers {

    fun handle(context: Context, request: JSONObject): JSONObject = when (request.optString("op", "show")) {
        "show" -> show(context)
        "select" -> select(context, request)
        else -> throw AgentException("INVALID_REQUEST", "driver op is show or select")
    }

    private fun show(context: Context): JSONObject {
        val td = TurnipDriver(context)
        val lm = LinuxVulkanDriverManager(context)
        val linuxSelected = SessionPrefs.linuxDriver(context)
        val androidSelected = SessionPrefs.androidDriver(context)
        val mode = SessionPrefs.gpuDriverMode(context)
        val running = SessionState.running
        val runtime = SessionState.runtimeDriver
        val display = CompositorHost.displayChoice

        val linuxRows = JSONArray()
        for (id in LinuxVulkanDriver.optionValues(context)) {
            val detail = if (id.isEmpty()) "builtin"
            else listOfNotNull(
                lm.getDriverVersion(id).takeIf { it.isNotEmpty() },
                lm.getMinGlibc(id).takeIf { it.isNotEmpty() }?.let { "glibc $it+" },
            ).joinToString(" · ")
            linuxRows.put(JSONObject()
                .put("id", id)
                .put("name", if (id.isEmpty()) "default" else lm.getDriverName(id))
                .put("detail", detail)
                .put("selected", id == linuxSelected))
        }

        val androidRows = JSONArray()
        val autoId = td.autoId()
        androidRows.put(JSONObject()
            .put("id", TurnipDriver.AUTO)
            .put("name", "auto")
            .put("detail", if (autoId == "system") "system Vulkan" else "bundled ${td.displayName(autoId)}")
            .put("selected", androidSelected == TurnipDriver.AUTO))
        for (id in td.visibleBundled()) androidRows.put(row(td, id, androidSelected == id))
        for (id in td.enumerateImported()) androidRows.put(row(td, id, androidSelected == id))

        val bundle = DriverBundle.active(context)
        return JSONObject()
            .put("command", "driver")
            .put("mode", mode)
            .put("linux", linuxRows)
            .put("android", androidRows)
            .put("bundle", bundle?.label ?: JSONObject.NULL)
            .put("session", JSONObject()
                .put("running", running)
                .put("liveLinux", if (running) runtime ?: JSONObject.NULL else JSONObject.NULL)
                .put("liveAndroid", if (CompositorHost.isStarted) display ?: JSONObject.NULL else JSONObject.NULL)
                .put("pendingLinux", running && runtime != null && runtime != linuxSelected)
                .put("pendingAndroid", CompositorHost.isStarted && display != null && display != androidSelected))
    }

    private fun row(td: TurnipDriver, id: String, selected: Boolean): JSONObject =
        JSONObject()
            .put("id", id)
            .put("name", td.displayName(id))
            .put("detail", td.driverVersion(id).ifEmpty { "bundled" })
            .put("selected", selected)

    private fun select(context: Context, request: JSONObject): JSONObject {
        AgentAccess.requireCommands(context)
        if (!request.has("id") || request.isNull("id")) throw AgentException("INVALID_REQUEST", "driver select needs an id from 'show'")
        val id = request.optString("id")
        val linux = request.optString("side", "linux").lowercase() != "android"
        val td = TurnipDriver(context)
        if (!linux && id != TurnipDriver.AUTO && id !in td.visibleBundled() && id !in td.enumerateImported())
            throw AgentException("NOT_FOUND", "No host Vulkan driver '$id'; run 'driver show'")
        if (linux && id !in LinuxVulkanDriver.optionValues(context))
            throw AgentException("NOT_FOUND", "No Linux driver '$id'; run 'driver show'")

        val applied = DriverBundle.selectRow(context, id, linux)
        val state = show(context)
        val session = state.optJSONObject("session") ?: JSONObject()
        val live = session.optString(if (linux) "liveLinux" else "liveAndroid")
        val effect = when {
            live.isEmpty() || live == id -> JSONObject.NULL
            session.optBoolean(if (linux) "pendingLinux" else "pendingAndroid") -> "next-session"
            else -> JSONObject.NULL
        }
        return JSONObject()
            .put("command", "driver")
            .put("ok", true)
            .put("id", id)
            .put("side", if (linux) "linux" else "android")
            .put("bundle", applied?.label ?: JSONObject.NULL)
            .put("effect", effect)
            .put("selectedNow", state)
    }
}
