package com.droiddeck.launcher.ui

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.provider.Settings
import android.system.Os
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** Only the main process writes personal policy. Host tools own the independent lease mirror. */
internal class DeviceReservation(
    val boot: Int,
    val now: Long,
    val policy: JSONObject,
    mirror: JSONObject?,
) {
    val blocked = policy.optBoolean("blocked")
    val sameBoot = policy.optInt("boot", -1) == boot
    val until = if (sameBoot) policy.optLong("until") else 0L
    val hidden = if (sameBoot) policy.optLong("hidden") else 0L
    val indicator = policy.optBoolean("indicator", true)
    private val request = policy.optString("request")
    private val current = mirror?.takeIf {
        it.optLong("until") > now && it.optString("generation") == policy.optString("generation")
    }
    val pending = request.isNotEmpty() && request == current?.optString("claim")
    val personal = policy.optBoolean("forever") || until > now || (request.isNotEmpty() && !pending)
    val lease = current?.takeUnless { blocked || personal }
    val agent = lease?.takeUnless { it.optBoolean("human") }
    val claim = agent?.optString("claim").orEmpty()
    val waiting = mirror?.optInt("waiting") ?: 0
    val deadline = lease?.optLong("until") ?: until
    val identity = listOf(policy.toString(), lease?.optString("claim"), personal, pending)

    fun display(): JSONObject? {
        if (hidden > now) return JSONObject().put("hidden", hidden).put("until", hidden)
        if (!indicator && (lease?.optLong("hidden") ?: 0) <= now) return null
        if (!personal) return lease
        return JSONObject().put("human", true).put("owner", "Personal use")
            .put("until", if (until > now) until else Long.MAX_VALUE / 1000)
            .put("forever", until <= now).put("waiting", waiting)
    }

    enum class Action { RESERVE, EXTEND, RELEASE, REQUEST, CANCEL, HIDE, INDICATOR, ALLOW }

    fun changed(action: Action, minutes: Int = 0): JSONObject {
        val next = JSONObject(policy.toString())
        if (!sameBoot) {
            next.remove("until")
            next.remove("hidden")
        }
        next.put("boot", boot)
        when (action) {
            Action.REQUEST -> next.put("request", claim.ifEmpty { error("No active task") })
            Action.CANCEL -> next.remove("request")
            Action.HIDE -> next.put("hidden", if (hidden > now) 0 else now + 300)
            Action.INDICATOR -> next.put("indicator", !indicator)
            else -> {
                // Rotate even on release so a revoked lease can never spring back to life.
                next.put("generation", UUID.randomUUID().toString())
                next.remove("request")
                if (action == Action.ALLOW) {
                    next.put("blocked", !blocked)
                    if (personal && until <= now) next.put("forever", true)
                } else {
                    next.put("forever", action == Action.RESERVE && minutes == 0)
                    next.put("until", when {
                        action == Action.EXTEND -> maxOf(now, deadline) + 1800
                        action == Action.RESERVE && minutes > 0 -> now + minutes * 60
                        else -> 0L
                    })
                }
            }
        }
        return next
    }

    fun save(context: Context, action: Action, minutes: Int = 0) {
        val dir = requireNotNull(context.getExternalFilesDir(null))
        check(read(context).identity == identity)
        val tmp = File(dir, ".dd-personal-next")
        tmp.writeText(changed(action, minutes).toString())
        Os.rename(tmp.path, File(dir, ".dd-personal").path)
        context.sendBroadcast(Intent(CHANGED).setPackage(context.packageName))
        BuildWatermark.reload(context)
    }

    companion object {
        const val STANDARD = "com.droiddeck.launcher"
        const val CHANGED = "com.droiddeck.launcher.RESERVATION_CHANGED"

        fun read(context: Context): DeviceReservation {
            val dir = requireNotNull(context.getExternalFilesDir(null))
            val boot = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT)
            val policy = File(dir, ".dd-personal")
            val mirror = File(dir, ".dd-lease")
            val data = if (mirror.length() in 1L..4096L) {
                val (count, json) = mirror.readLines()
                if (count.toInt() == boot) JSONObject(json) else null
            } else null
            return DeviceReservation(boot, SystemClock.elapsedRealtime() / 1000,
                if (policy.exists()) JSONObject(policy.readText()) else JSONObject(), data)
        }
    }
}
