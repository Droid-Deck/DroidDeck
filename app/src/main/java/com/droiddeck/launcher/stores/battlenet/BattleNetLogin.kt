package com.droiddeck.launcher.stores.battlenet

import android.util.Log
import android.webkit.WebView
import com.droiddeck.launcher.R
import com.droiddeck.launcher.stores.StoreLoginActivity

/**
 * Signs in on Blizzard's account page first, so the account pages (BattleTag, games) have a session,
 * then opens the game-ticket login, which hands out its ticket from that session without a second
 * form.
 */
internal class BattleNetLogin(private val region: String, override val userAgent: String) : StoreLoginActivity.Flow {
    override val startUrl: String get() = BattleNetLibrary.START

    private var handedOff = false

    override fun isRedirect(url: String): Boolean = BattleNetAuth.isRedirect(url)

    override fun forgetSignIn(done: () -> Unit) = BattleNetAuth.forget(done)

    private var retried = false

    override fun pageFinished(view: WebView, url: String) {
        val ticketLogin = BattleNetAuth.loginUrl(region, BattleNetAuth.SIGN_IN_CODE)
        if (!handedOff) {
            if (!BattleNetLibrary.onAccountPage(url, root = true)) return
            handedOff = true
            view.loadUrl(ticketLogin)
            return
        }
        // The ticket login came back to the account overview: once more with its own cookies cleared,
        // then the sign-in says it could not be verified.
        if (!BattleNetLibrary.onAccountPage(url)) return
        if (!retried) {
            retried = true
            BattleNetAuth.reopenLogin(view, this, region, ticketLogin)
        } else {
            (view.context as? StoreLoginActivity)?.let { it.reportProblem(it.getString(R.string.stores_login_error_verification)) }
        }
    }

    override fun finish(activity: StoreLoginActivity, view: WebView, url: String): String? {
        val ticket = BattleNetAuth.ticket(url) ?: return activity.getString(R.string.stores_login_error_verification)
        return try {
            val before = BattleNetAuth.generation
            val kept = activity.commitIfCurrent(this) { claim -> BattleNetAuth.save(activity, ticket, BattleNetAuth.SIGN_IN_CODE, claim = claim) }
            if (!kept) return StoreLoginActivity.NOT_KEPT
            // Another account's sign-in changes who the published library belongs to.
            if (BattleNetAuth.generation != before) com.droiddeck.launcher.stores.StoresState.invalidateLibrary(activity, com.droiddeck.launcher.stores.Store.BATTLENET)
            val app = activity.applicationContext
            Thread({ runCatching { BattleNetLibrary.account(app, force = true) } }, "battlenet-account").start()
            null
        } catch (e: Exception) {
            Log.w("BattleNetLogin", "saving the sign-in failed: ${e.javaClass.simpleName}")
            activity.getString(R.string.stores_login_error_generic)
        }
    }
}
