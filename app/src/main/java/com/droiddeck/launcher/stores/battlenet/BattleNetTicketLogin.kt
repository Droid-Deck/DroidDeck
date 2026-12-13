package com.droiddeck.launcher.stores.battlenet

import android.webkit.WebView
import com.droiddeck.launcher.R
import com.droiddeck.launcher.stores.StoreLoginActivity

/**
 * The ticket for one game. Blizzard hands a ticket only to a login made for that game's code (an
 * existing web session is sent to the account page instead), and a game takes only its own code's.
 * Its tickets last, so this is once per game.
 */
internal class BattleNetTicketLogin(private val region: String, private val code: String, override val userAgent: String) :
    StoreLoginActivity.Flow {
    override val startUrl: String get() = BattleNetAuth.loginUrl(region, code)

    override fun isRedirect(url: String): Boolean = BattleNetAuth.isRedirect(url)

    override fun finish(activity: StoreLoginActivity, view: WebView, url: String): String? {
        val ticket = BattleNetAuth.ticket(url) ?: return activity.getString(R.string.stores_login_error_verification)
        BattleNetAuth.save(activity, ticket, code)
        return null
    }
}
