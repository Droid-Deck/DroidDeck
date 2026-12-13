package com.droiddeck.launcher.stores.battlenet

import android.util.Log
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

    private var retried = false

    /**
     * A login that Blizzard answers with the account overview has found a live session instead of a
     * form for this code: the game's own cookies are cleared and the login opened once more, and if the
     * overview still comes back the sign-in says so rather than sitting on the account page.
     */
    override fun pageFinished(view: WebView, url: String) {
        if (!BattleNetLibrary.onAccountPage(url)) return
        if (!retried) {
            retried = true
            BattleNetAuth.reopenLogin(view, this, region, startUrl)
        } else {
            (view.context as? StoreLoginActivity)?.let { it.reportProblem(it.getString(R.string.stores_login_error_verification)) }
        }
    }

    override fun finish(activity: StoreLoginActivity, view: WebView, url: String): String? {
        val ticket = BattleNetAuth.ticket(url) ?: return activity.getString(R.string.stores_login_error_verification)
        return try {
            val before = BattleNetAuth.generation
            val kept = activity.commitIfCurrent(this) { claim -> BattleNetAuth.save(activity, ticket, code, claim = claim) }
            // A game sign-in that keeps another account's ticket changes who the library belongs to.
            if (kept && BattleNetAuth.generation != before) com.droiddeck.launcher.stores.StoresState.invalidateLibrary(activity, com.droiddeck.launcher.stores.Store.BATTLENET)
            if (kept) null else StoreLoginActivity.NOT_KEPT
        } catch (e: Exception) {
            Log.w("BattleNetTicketLogin", "saving the sign-in failed: ${e.javaClass.simpleName}")
            activity.getString(R.string.stores_login_error_generic)
        }
    }
}
