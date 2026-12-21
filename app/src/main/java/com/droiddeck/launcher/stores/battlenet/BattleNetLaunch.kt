package com.droiddeck.launcher.stores.battlenet

import android.content.Context
import com.droiddeck.launcher.runtime.BattleNet
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * What a Blizzard game started without the Battle.net app needs: the app's launch options for the
 * game (`HKCU\Software\Blizzard Entertainment\Battle.net\Launch Options\<code>`), every value the
 * app writes there, the protected ones protected for the prefix's Windows user the way Wine's DPAPI
 * protects them. A game's sign-in code reads them all and fails on one that is missing.
 */
object BattleNetLaunch {
    /** The entropy the Battle.net app passes to CryptProtectData for its protected launch options. */
    internal val ENTROPY = byteArrayOf(
        0xc8.toByte(), 0x76, 0xf4.toByte(), 0xae.toByte(), 0x4c, 0x95.toByte(), 0x2e, 0xfe.toByte(),
        0xf2.toByte(), 0xfa.toByte(), 0x0f, 0x54, 0x19, 0xc0.toByte(), 0x9c.toByte(), 0x43,
    )
    private val USER = Regex("^[A-Za-z0-9_.-]{1,64}$")

    internal fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(Locale.ROOT, it) }

    /** The launch options, as `[name, "sz" | "hex", value]`, in the order the Battle.net app writes them. */
    internal fun values(ticket: String, email: String, country: String, locale: String, user: String, now: Long): JSONArray {
        fun protect(text: String) = hex(WineDpapi.protect(text.toByteArray(Charsets.UTF_8), ENTROPY, user))
        val accountId = ticket.substringAfterLast('-').trimStart('0').ifEmpty { "0" }
        val state = "{\"account_country\":${JSONObject.quote(country)},\"account_id\":$accountId,\"game_account\":{\"has_game_time\":false," +
            "\"id\":0,\"is_trial\":false,\"name\":\"\",\"region\":\"\"},\"igr_detected\":false,\"ratings_board_min_age\":0,\"timestamp\":$now}"
        val out = JSONArray()
        fun put(name: String, type: String, value: String) = out.put(JSONArray().put(name).put(type).put(value))
        put("ACCOUNT", "hex", protect(email))
        put("ACCOUNT_STATE", "hex", protect(state))
        put("ACCOUNT_TS", "sz", now.toString())
        put("CONNECTION_STRING", "sz", "")
        put("GAME_ACCOUNT", "sz", "")
        put("LAUNCH_64BIT", "sz", "false")
        put("LOCALE", "sz", locale)
        put("LOCALE_AUDIO", "sz", locale)
        put("REGION", "sz", BattleNetAuth.regionOf(ticket).uppercase(Locale.ROOT))
        put("WEB_TOKEN", "hex", protect(ticket))
        return out
    }

    fun prepare(context: Context, request: JSONObject): JSONObject {
        val app = context.applicationContext
        val id = request.optString("id")
        val title = BattleNet.title(id) ?: return JSONObject().put("ok", false).put("reason", "unknown-game")
        val user = request.optString("user").takeIf { USER.matches(it) } ?: "steamuser"
        val account = BattleNetAuth.account(app) ?: return JSONObject().put("ok", false).put("reason", "signed-out")
        val ticket = BattleNetAuth.launchTicket(account, title.code) ?: return JSONObject().put("ok", false).put("reason", "no-ticket")
        val locale = request.optString("locale").takeIf { it.matches(Regex("^[a-z]{2}[A-Z]{2}$")) } ?: BattleNetInstall.localeTag(app)
        val country = account.country.ifEmpty { BattleNetInstall.country(Locale.getDefault()).first }
        val values = values(ticket, account.email, country, locale, user, System.currentTimeMillis() / 1000)
        val own = if (title.code in account.tickets) "its own ticket" else "no ticket of its own yet, the newest kept"
        com.droiddeck.launcher.stores.StoresState.logLine("battlenet: launch options for ${title.code} ready (${values.length()} values, $own)")
        return JSONObject().put("ok", true).put("code", title.code).put("values", values).put("keys", appKey(values))
    }

    /**
     * The Battle.net app's own launch options key. Games fall back to it for their connection string,
     * and the sign-in code reads a missing key as a crash, not as a missing value.
     */
    internal fun appKey(values: JSONArray): JSONArray {
        val region = (0 until values.length()).map { values.getJSONArray(it) }.firstOrNull { it.getString(0) == "REGION" }
        val bna = JSONArray()
        if (region != null) bna.put(JSONArray().put("REGION").put("sz").put(region.getString(2)))
        return JSONArray().put(JSONObject().put("code", APP_CODE).put("values", bna))
    }

    private const val APP_CODE = "BNA"
}
