package com.droiddeck.launcher.stores.humble

import android.net.Uri
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebView
import com.droiddeck.launcher.R
import com.droiddeck.launcher.stores.StoreLoginActivity
import com.droiddeck.launcher.stores.WebCookies

/** Humble's own sign-in page; it returns to the library once signed in, and the session's cookies are kept. */
internal class HumbleLogin(override val userAgent: String) : StoreLoginActivity.Flow {
    override val startUrl: String get() = HumbleApi.LOGIN

    override fun isRedirect(url: String): Boolean {
        val uri = Uri.parse(url)
        return uri.host == "www.humblebundle.com" && uri.path.orEmpty().startsWith("/home")
    }

    override fun forgetSignIn(done: () -> Unit) {
        runCatching { WebCookies.expire(listOf(HumbleApi.SITE, HumbleApi.AUTH), "humblebundle.com", listOf("/")) { done() } }
            .onFailure {
                Log.w(TAG, "could not clear the previous web sign-in: ${it.javaClass.simpleName}")
                done()
            }
    }

    override fun finish(activity: StoreLoginActivity, view: WebView, url: String): String? {
        val manager = CookieManager.getInstance()
        manager.flush()
        val cookies = LinkedHashMap<String, String>()
        for (site in listOf(HumbleApi.AUTH, HumbleApi.LIBRARY)) cookies.putAll(HumbleAuth.parse(manager.getCookie(site).orEmpty()))
        if (cookies.isEmpty()) {
            Log.w(TAG, "no cookies after the sign-in redirect")
            return activity.getString(R.string.stores_login_error_verification)
        }
        val header = cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }
        val email = HumbleAuth.check(null, header, userAgent).email
        Log.d(TAG, "verify: cookies=${cookies.keys.joinToString(",")} signedIn=${email != null}")
        if (email == null) return activity.getString(R.string.stores_login_error_verification)
        return try {
            var replaced = false
            val kept = activity.commitIfCurrent(this) { claim ->
                when (HumbleAuth.save(activity, cookies, email, userAgent, forgetOld = false, claim = claim)) {
                    null -> false
                    true -> { replaced = true; true }
                    false -> true
                }
            }
            if (!kept) {
                Log.d(TAG, "sign-in closed, replaced or overtaken before it was kept")
                return StoreLoginActivity.NOT_KEPT
            }
            if (replaced) HumbleLibrary.forgetAccount(activity.applicationContext)
            null
        } catch (e: Exception) {
            Log.w(TAG, "saving the sign-in failed: ${e.javaClass.simpleName}")
            activity.getString(R.string.stores_login_error_generic)
        }
    }

    companion object {
        private const val TAG = "HumbleLogin"
    }
}
