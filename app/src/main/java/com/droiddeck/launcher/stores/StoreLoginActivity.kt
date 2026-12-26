package com.droiddeck.launcher.stores

import android.annotation.SuppressLint
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.os.Bundle
import android.os.Message
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import com.droiddeck.launcher.R
import com.droiddeck.launcher.stores.gog.GogAuth
import java.util.concurrent.atomic.AtomicBoolean

class StoreLoginActivity : ComponentActivity() {
    companion object {
        private var sessionHolds = 0

        /** What a flow's `finish` returns when [commitIfCurrent] refused to keep the sign-in: nothing was saved. */
        internal const val NOT_KEPT = "\u0000not-kept"

        internal val claims = java.util.concurrent.atomic.AtomicLong()

        /** The newest claim handed out; a sign-out takes it as its floor, so no earlier sign-in can be stored after it. */
        internal fun lastClaim(): Long = claims.get()
        private const val TAG = "StoreLogin"
        const val EXTRA_STORE = "store"
        const val EXTRA_CLIENT_URL = "client_url"
        const val EXTRA_BNET_CODE = "bnet_code"
        const val EXTRA_BNET_REGION = "bnet_region"
        private const val KEY_STATE = "oauth_state"
        private const val KEY_SIGN_IN_CLEARED = "sign_in_cleared"
        @Volatile internal var floodColor: Int? = null
        internal fun chromeUserAgent(webView: String?): String =
            webView?.replace(Regex(" Build/[^;)]*"), "")?.replace("; wv)", ")")?.replace(" Version/4.0", "")
                ?.takeIf { "Chrome/" in it }
                ?: "Mozilla/5.0 (Linux; Android ${Build.VERSION.RELEASE}; ${Build.MODEL}) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/127.0.6533.103 Mobile Safari/537.36"

        private const val PAGE_TRIES = 20
        private const val PAGE_RETRY_MS = 500L

        fun generateState(): String {
            val bytes = ByteArray(24)
            java.security.SecureRandom().nextBytes(bytes)
            return android.util.Base64.encodeToString(bytes, android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING)
        }
    }

    internal interface Flow {
        val startUrl: String
        val userAgent: String
        fun isRedirect(url: String): Boolean
        fun finish(activity: StoreLoginActivity, view: WebView, url: String): String?
        val readsPage: Boolean get() = false
        val browserUrl: String? get() = null
        val pageScript: String get() = "(function(){ try { return document.body.innerText; } catch(e){ return ''; } })()"
        fun pageReady(result: String): Boolean = true
        fun browserStep(page: String): String? = null
        fun forgetSignIn(done: () -> Unit) = done()
        fun pageFinished(view: WebView, url: String) {}
    }

    private var store: Store? = null
    private var clientUrl: String? = null
    private var holdsSession = false
    @Volatile private var flow: Flow? = null
    private val attemptLock = Any()
    @Volatile private var closed = false

    /**
     * Runs [commit] (storing the sign-in) only if [attempt] is still this screen's sign-in, not replaced by a reload and not
     * closed, at the moment it is claimed. The claim is atomic with reload and close; the storing itself runs outside the
     * lock, so closing the screen never waits for disk or encryption. Claims are numbered across all sign-in screens, and
     * [commit] stores only a claim newer than the last stored one and than the last sign-out, so they land in claim order.
     */
    internal fun commitIfCurrent(attempt: Flow, commit: (claim: Long) -> Boolean): Boolean {
        val claim = synchronized(attemptLock) {
            if (closed || flow !== attempt) return false
            claims.incrementAndGet()
        }
        return commit(claim)
    }
    private var pendingBrowserStep: String? = null
    private var webViewRef: WebView? = null
    private var popupWebView: WebView? = null
    private lateinit var contentHost: FrameLayout
    private lateinit var popupHost: FrameLayout
    private lateinit var progressBar: ProgressBar
    private lateinit var errorPanel: LinearLayout
    private lateinit var errorText: TextView
    private lateinit var titleText: TextView
    private lateinit var topBar: LinearLayout
    private lateinit var reloadButton: ImageButton
    private lateinit var closeButton: ImageButton
    private lateinit var retryButton: Button
    private var oauthState: String? = null
    private val captured = AtomicBoolean(false)
    private var flooded = false
    private val chromeUa by lazy { chromeUserAgent(runCatching { WebSettings.getDefaultUserAgent(this) }.getOrNull()) }
    private var signInCleared = false

    private fun dp(value: Int): Int = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedOrientation = com.droiddeck.launcher.core.AppUiPrefs.orientation(this)
        store = Store.byId(intent.getStringExtra(EXTRA_STORE))
        clientUrl = intent.getStringExtra(EXTRA_CLIENT_URL)?.takeIf { store == Store.EPIC }
        oauthState = savedInstanceState?.getString(KEY_STATE) ?: generateState()
        flow = newFlow(oauthState!!)
        floodColor?.let { c ->
            floodColor = null
            flooded = true
            window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(c))
            @Suppress("DEPRECATION") overridePendingTransition(0, 0)
        }
        if (flow == null) { finish(); return }
        val chrome = buildChrome()
        setContentView(chrome)
        if (flooded) {
            chrome.alpha = 0f
            chrome.translationY = dp(14).toFloat()
            chrome.animate().alpha(1f).translationY(0f).setStartDelay(60).setDuration(320).start()
        }
        val webView = newWebView(flow!!.userAgent, isPopup = false)
        webViewRef = webView
        contentHost.addView(webView, 0, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    popupWebView != null -> dismissPopup()
                    webViewRef?.canGoBack() == true -> webViewRef?.goBack()
                    else -> finish()
                }
            }
        })
        val start = flow!!.startUrl
        signInCleared = savedInstanceState?.getBoolean(KEY_SIGN_IN_CLEARED) == true
        val opening = flow
        if (signInCleared) webView.loadUrl(start)
        else opening!!.forgetSignIn {
            signInCleared = true
            // Only the attempt this clear was for may start navigation: a Reload asked for meanwhile waited for it.
            if (reloadWhenCleared) { reloadWhenCleared = false; if (!isDestroyed) reloadLogin() }
            else if (!isDestroyed && flow === opening) webView.loadUrl(start)
        }
    }

    private fun newFlow(state: String): Flow? {
        val url = clientUrl
        if (url != null) return com.droiddeck.launcher.stores.epic.EpicClient.loginFlow(url, chromeUa)
        if (store == Store.BATTLENET) {
            // The game and region come with the Intent, so a screen Android restores opens the same sign-in.
            return com.droiddeck.launcher.stores.battlenet.BattleNetBackend.loginFlow(
                intent.getStringExtra(EXTRA_BNET_CODE), intent.getStringExtra(EXTRA_BNET_REGION), chromeUa,
            )
        }
        return store?.let { LoginFlows.forStore(it, state, chromeUa) }
    }

    override fun finish() {
        synchronized(attemptLock) { closed = true }
        super.finish()
        @Suppress("DEPRECATION") if (flooded) overridePendingTransition(0, 0)
    }

    private fun buildChrome(): View {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(0xFF0A0B0D.toInt()) }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setBackgroundColor(0xFF121417.toInt())
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48))
        }
        titleText = TextView(this).apply {
            text = getString(R.string.stores_login_title, store?.label ?: "")
            setTextColor(0xFFF2F4F7.toInt()); textSize = 16f; setPadding(dp(16), 0, dp(8), 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val browser = Button(this, null, android.R.attr.borderlessButtonStyle).apply {
            text = getString(R.string.stores_login_in_browser); setTextColor(0xFFF2F4F7.toInt()); isAllCaps = false
            visibility = if (store == Store.EPIC && (clientUrl == null || flow?.browserUrl != null)) View.VISIBLE else View.GONE
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48))
            setOnClickListener {
                // The in-app login stays until the browser is up, so a failed start leaves it usable.
                isEnabled = false
                val page = flow?.browserUrl
                if (page != null) openInBrowser(page)
                else com.droiddeck.launcher.stores.epic.EpicCodeLogin.begin(this@StoreLoginActivity) { finish() }
                postDelayed({ isEnabled = true }, 3000)
            }
        }
        val reload = ImageButton(this).apply {
            setImageResource(android.R.drawable.ic_menu_rotate); setBackgroundColor(Color.TRANSPARENT)
            defaultFocusHighlightEnabled = true
            contentDescription = getString(R.string.stores_login_reload); layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
            setOnClickListener { reloadLogin() }
        }
        val close = ImageButton(this).apply {
            setImageResource(android.R.drawable.ic_menu_close_clear_cancel); setBackgroundColor(Color.TRANSPARENT)
            defaultFocusHighlightEnabled = true
            contentDescription = getString(R.string.stores_login_close); layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
            setOnClickListener { finish() }
        }
        topBar = bar; reloadButton = reload; closeButton = close
        bar.addView(titleText); bar.addView(browser); bar.addView(reload); bar.addView(close)
        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100; isIndeterminate = false
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3))
        }
        contentHost = FrameLayout(this).apply { setBackgroundColor(0xFF0A0B0D.toInt()); layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f) }
        popupHost = FrameLayout(this).apply { setBackgroundColor(0xFF0A0B0D.toInt()); visibility = View.GONE }
        contentHost.addView(popupHost, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        errorPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setBackgroundColor(0xFF0A0B0D.toInt())
            setPadding(dp(24), dp(24), dp(24), dp(24)); visibility = View.GONE
        }
        errorText = TextView(this).apply { setTextColor(0xFFF2F4F7.toInt()); textSize = 15f; gravity = Gravity.CENTER }
        val retry = Button(this).apply { text = getString(R.string.stores_login_retry); setOnClickListener { reloadLogin() } }
        retryButton = retry
        errorPanel.addView(errorText)
        errorPanel.addView(retry, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(16) })
        contentHost.addView(errorPanel, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(bar); root.addView(progressBar); root.addView(contentHost)
        return root
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!::topBar.isInitialized) return
        topBar.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48))
        titleText.setPadding(dp(16), 0, dp(8), 0)
        titleText.textSize = 16f
        errorText.textSize = 15f
        reloadButton.layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
        closeButton.layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
        progressBar.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3))
        errorPanel.setPadding(dp(24), dp(24), dp(24), dp(24))
        retryButton.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(16) }
    }

    /** Whether [f] is still this screen's sign-in attempt and the screen is still open. */
    internal fun isCurrent(f: Flow): Boolean = !isFinishing && !isDestroyed && flow === f

    /** For a flow that finds, from the page it was sent to, that its sign-in cannot finish. */
    internal fun reportProblem(message: String) = showError(message)

    private fun showError(message: String) {
        runOnUiThread { errorText.text = message; errorPanel.visibility = View.VISIBLE; errorPanel.bringToFront(); progressBar.visibility = View.GONE }
    }

    private fun clearError() { runOnUiThread { errorPanel.visibility = View.GONE } }

    private var reloadWhenCleared = false

    private fun reloadLogin() {
        if (!signInCleared) { reloadWhenCleared = true; return }
        dismissPopup(); clearError()
        pendingBrowserStep = null
        captured.set(false)
        val fresh = generateState()
        oauthState = fresh
        val next = newFlow(fresh) ?: return
        synchronized(attemptLock) { flow = next }
        webViewRef?.let { it.settings.userAgentString = flow!!.userAgent; it.loadUrl(flow!!.startUrl) }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun newWebView(userAgent: String, isPopup: Boolean): WebView = WebView(this).apply {
        setBackgroundColor(0xFF0A0B0D.toInt())
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.userAgentString = userAgent
        settings.setSupportMultipleWindows(true)
        settings.javaScriptCanOpenWindowsAutomatically = true
        if (isPopup) CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
        webViewClient = Client(isPopup)
        webChromeClient = Chrome(isPopup)
    }

    private inner class Chrome(private val isPopup: Boolean) : WebChromeClient() {
        override fun onProgressChanged(view: WebView?, newProgress: Int) {
            progressBar.progress = newProgress
            progressBar.visibility = if (newProgress in 1..99) View.VISIBLE else View.GONE
        }

        override fun onCreateWindow(view: WebView?, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message?): Boolean {
            if (resultMsg == null) return false
            dismissPopup()
            val child = newWebView(chromeUa, isPopup = true)
            popupWebView = child
            popupHost.addView(child, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            popupHost.visibility = View.VISIBLE
            popupHost.bringToFront()
            titleText.text = getString(R.string.stores_login_provider_title)
            (resultMsg.obj as WebView.WebViewTransport).webView = child
            resultMsg.sendToTarget()
            return true
        }

        override fun onCloseWindow(window: WebView?) { if (isPopup || window === popupWebView) dismissPopup() }
    }

    private fun dismissPopup() {
        val child = popupWebView ?: return
        popupWebView = null
        popupHost.post { destroyPopupView(child) }
    }

    private fun destroyPopupView(child: WebView) {
        child.stopLoading(); child.webChromeClient = null; child.loadUrl("about:blank")
        popupHost.removeView(child); child.destroy()
        if (popupWebView == null) {
            popupHost.visibility = View.GONE
            if (!isFinishing) titleText.text = getString(R.string.stores_login_title, store?.label ?: "")
        }
    }

    private inner class Client(private val isPopup: Boolean) : WebViewClient() {
        private var mainFrameUrl: String? = null

        override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
            Log.d(TAG, "page[popup=$isPopup]: ${StoreLog.redactUrl(url)}")
            if (url != null && view != null && flow?.isRedirect(url) == true && flow?.readsPage != true) complete(view, url)
        }

        override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
            if (!isPopup && (store == Store.GAMEJOLT || store == Store.HUMBLE) && url != null && view != null && flow?.isRedirect(url) == true && flow?.readsPage != true) complete(view, url)
        }

        override fun onPageFinished(view: WebView?, url: String?) {
            if (!isPopup && url != null && view != null) flow?.pageFinished(view, url)
            if (url != null && view != null && flow?.readsPage == true && flow?.isRedirect(url) == true) complete(view, url)
        }

        override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
            if (request?.isForMainFrame == true) showError(getString(R.string.stores_login_error_network, error?.description ?: ""))
        }

        override fun onReceivedHttpError(view: WebView?, request: WebResourceRequest?, errorResponse: WebResourceResponse?) {
            val status = errorResponse?.statusCode ?: 0
            if (request?.isForMainFrame != true) return
            if (GogAuth.isIdentityProviderHost(request.url?.host) && (status == 403 || status == 400)) showError(getString(R.string.stores_login_error_idp_blocked))
            else showError(getString(R.string.stores_login_error_http, status))
        }

        override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
            handler?.cancel()
            val url = error?.url
            if (url == null || url == view?.url || url == mainFrameUrl) showError(getString(R.string.stores_login_error_ssl))
        }

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            if (request.isForMainFrame) mainFrameUrl = request.url.toString()
            return route(view, request.url)
        }

        @Suppress("DEPRECATION")
        override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean = route(view, Uri.parse(url))

        private fun route(view: WebView, uri: Uri): Boolean {
            val f = flow ?: return false
            val url = uri.toString()
            if (f.isRedirect(url) && !f.readsPage) { complete(view, url); return true }
            if (!isPopup && store == Store.GOG) {
                if (GogAuth.isGogHost(uri.host) && view.settings.userAgentString != f.userAgent) { view.settings.userAgentString = f.userAgent; return false }
                if (GogAuth.isIdentityProviderHost(uri.host) && view.settings.userAgentString != chromeUa) {
                    view.settings.userAgentString = chromeUa
                    CookieManager.getInstance().setAcceptThirdPartyCookies(view, true)
                    view.loadUrl(url)
                    return true
                }
            }
            return false
        }
    }

    private fun readPage(view: WebView, f: Flow, left: Int) {
        view.evaluateJavascript(f.pageScript) { json ->
            if (flow !== f) return@evaluateJavascript
            val result = json ?: ""
            if (!f.pageReady(result) && left > 0) view.postDelayed({ readPage(view, f, left - 1) }, PAGE_RETRY_MS)
            else {
                val step = f.browserStep(result)
                if (step == null || !continueInBrowser(step)) Thread({ settle(f, f.finish(this, view, result)) }, "store-login").start()
            }
        }
    }

    private fun complete(view: WebView, url: String) {
        if (!captured.compareAndSet(false, true)) return
        val f = flow ?: return
        dismissPopup()
        runOnUiThread {
            clearError()
            titleText.text = getString(R.string.stores_login_finishing)
            if (!f.readsPage) view.stopLoading()
        }
        if (f.readsPage) readPage(view, f, PAGE_TRIES) else Thread({ settle(f, f.finish(this, view, url)) }, "store-login").start()
    }

    private fun continueInBrowser(url: String): Boolean {
        if (isFinishing || isDestroyed) return false
        if (!lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) {
            pendingBrowserStep = url
            return true
        }
        val opened = runCatching { startBrowser(url) }
            .onFailure { Log.w(TAG, "no browser took the sign-in step: ${it.javaClass.simpleName}") }
            .isSuccess
        if (!opened) return false
        titleText.text = getString(R.string.stores_login_title, store?.label ?: "")
        showError(getString(R.string.stores_login_continue_in_browser, store?.label ?: ""))
        return true
    }

    private fun startBrowser(url: String) =
        com.droiddeck.launcher.session.SessionState.openPage(android.os.SystemClock.uptimeMillis()) {
            startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, Uri.parse(url)))
        }

    private fun openInBrowser(url: String) {
        val opened = runCatching { startBrowser(url) }
            .onFailure { Log.w(TAG, "no browser took the page: ${it.javaClass.simpleName}") }
            .isSuccess
        if (!opened) return
        com.droiddeck.launcher.session.SessionService.holdForBrowserHandoff(this)
        finish()
    }

    private fun settle(attempt: Flow, problem: String?) {
        runOnUiThread {
            if (problem == NOT_KEPT) {
                if (!closed && flow === attempt) {
                    captured.set(false)
                    reloadLogin()
                }
                return@runOnUiThread
            }
            if (closed || flow !== attempt) {
                if (problem == null) StoresState.refresh(applicationContext)
                return@runOnUiThread
            }
            if (problem == null) { StoresState.refresh(this); finish(); return@runOnUiThread }
            captured.set(false)
            if (!isFinishing && !isDestroyed) android.widget.Toast.makeText(this, problem, android.widget.Toast.LENGTH_LONG).show()
            reloadLogin()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        oauthState?.let { outState.putString(KEY_STATE, it) }
        outState.putBoolean(KEY_SIGN_IN_CLEARED, signInCleared)
    }

    override fun onStart() {
        super.onStart()
        pendingBrowserStep?.let { step ->
            pendingBrowserStep = null
            if (!continueInBrowser(step)) reloadLogin()
        }
        if (clientUrl != null && !isFinishing && !holdsSession) {
            holdsSession = true
            sessionHolds++
            com.droiddeck.launcher.session.SessionService.holdForSignIn(this, true, resume = flow?.browserUrl == null)
        }
    }

    override fun onStop() {
        if (holdsSession) {
            holdsSession = false
            sessionHolds--
            if (sessionHolds == 0 && !isChangingConfigurations) com.droiddeck.launcher.session.SessionService.holdForSignIn(this, false)
        }
        super.onStop()
    }

    override fun onDestroy() {
        synchronized(attemptLock) { closed = true }
        popupWebView?.let { popupWebView = null; destroyPopupView(it) }
        webViewRef?.let { it.webChromeClient = null; (it.parent as? ViewGroup)?.removeView(it); it.destroy() }
        webViewRef = null
        super.onDestroy()
    }
}
