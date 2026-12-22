package com.droiddeck.launcher.stores.epic

import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Browser
import android.util.Log
import android.widget.Toast
import com.droiddeck.launcher.DeviceCodeActivity
import com.droiddeck.launcher.R
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoresState
import org.json.JSONObject

/**
 * Epic's login page in the browser ends on the launcher's authorization code shown as text, since
 * its page script keeps the launcher client from being sent back to an app; the user copies it and
 * DroidDeck takes it from the clipboard when it is in front again.
 */
internal object EpicCodeLogin {
    private const val TAG = "EpicCodeLogin"
    private const val CHROME = "com.android.chrome"
    private const val PENDING_MS = 15 * 60 * 1000L
    private val ANY_CODE = Regex("(?<![0-9a-fA-F])[0-9a-fA-F]{32}(?![0-9a-fA-F])")
    private val BARE_CODE = Regex("[0-9a-fA-F]{32}")

    private val main = Handler(Looper.getMainLooper())

    /** The code Epic last refused: the automatic read leaves it alone until something else is copied. */
    @Volatile private var rejected = ""

    /** The deadline lives in preferences, so a copied code still counts after Android recreated the process. */
    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences("epic_code_login", Context.MODE_PRIVATE)
    private fun pendingUntil(context: Context) = prefs(context).getLong("pendingUntil", 0L)
    private fun setPendingUntil(context: Context, at: Long) = prefs(context).edit().putLong("pendingUntil", at).apply()

    /** [started] runs on the main thread once the browser (or the card over it) is up; nothing runs when it could not start. */
    fun begin(context: Context, started: (() -> Unit)? = null) {
        val app = context.applicationContext
        Thread({
            val url = EpicNative.call("auth.config")?.optString("startUrl").orEmpty()
            if (url.isEmpty()) {
                Log.w(TAG, "no sign-in page")
                main.post { failed(app) }
                return@Thread
            }
            main.post {
                setPendingUntil(app, System.currentTimeMillis() + PENDING_MS)
                DeviceCodeActivity.onPaste = ::offerPasted
                val floated = DeviceCodeActivity.show(app, "", url, 0, Store.EPIC.label, app.getString(R.string.epic_copy_code), paste = true)
                if (!floated) {
                    // No card can float here: say what to do before the browser takes the screen.
                    Toast.makeText(app, R.string.epic_copy_code, Toast.LENGTH_LONG).show()
                    if (!openBrowser(app, url)) { setPendingUntil(app, 0); failed(app); return@post }
                }
                started?.invoke()
            }
        }, "epic-code-login").apply { isDaemon = true }.start()
    }

    /** Called when a DroidDeck window gains focus, the only moment Android lets it read the clipboard. */
    fun resumed(activity: Activity) {
        val until = pendingUntil(activity)
        if (until == 0L) return
        val text = runCatching {
            activity.getSystemService(ClipboardManager::class.java)?.primaryClip?.getItemAt(0)?.coerceToText(activity)?.toString()
        }.getOrNull()
        if (System.currentTimeMillis() > until) {
            // Too late for that attempt. Only someone who copied a code is told; a closed card just lets it lapse.
            setPendingUntil(activity, 0)
            DeviceCodeActivity.close(Store.EPIC.label)
            val copied = text?.trim()?.let { t ->
                chooseCode(EpicNative.call("auth.codeFromPage", JSONObject().put("text", t))?.optString("code").orEmpty(), t, explicit = false)
            }.orEmpty()
            if (copied.isNotEmpty()) Toast.makeText(activity, R.string.store_account_expired, Toast.LENGTH_LONG).show()
            return
        }
        if (text != null) offer(activity, text, explicit = false)
    }

    /** The card's Paste button (and its focus-time read) hands over what was copied; the button accepts a code anywhere in the text. */
    fun offerPasted(context: Context, text: String, explicit: Boolean): Boolean = offer(context, text, explicit)

    /**
     * An automatic read only takes Epic's own response or a clipboard that is nothing but the code, so an unrelated value that
     * merely contains 32 hex digits is left alone; the Paste button takes a code from anywhere in the text.
     */
    private fun offer(context: Context, text: String, explicit: Boolean): Boolean {
        val until = pendingUntil(context)
        if (until == 0L || System.currentTimeMillis() > until) return false
        val trimmed = text.trim()
        val parsed = EpicNative.call("auth.codeFromPage", JSONObject().put("text", trimmed))?.optString("code").orEmpty()
        val code = chooseCode(parsed, trimmed, explicit)
        if (code.isEmpty() || (!explicit && code == rejected)) return false
        setPendingUntil(context, 0)
        val app = context.applicationContext
        DeviceCodeActivity.close(Store.EPIC.label)
        Thread({
            val problem = signIn(app, code)
            main.post {
                if (problem == null) {
                    rejected = ""
                    // Only a code Epic took is taken off the clipboard, and only if nothing else was copied meanwhile.
                    runCatching {
                        val clipboard = app.getSystemService(ClipboardManager::class.java)
                        val now = clipboard?.primaryClip?.getItemAt(0)?.coerceToText(app)?.toString()?.trim()
                        if (now == null || now == trimmed) clipboard?.clearPrimaryClip()
                    }
                    StoresState.refresh(app)
                } else {
                    rejected = code
                    // Epic's codes last only minutes; the page in the signed-in browser hands out a fresh one.
                    Toast.makeText(app, problem, Toast.LENGTH_LONG).show()
                    begin(app)
                }
            }
        }, "epic-code-login").apply { isDaemon = true }.start()
        return true
    }

    /** [parsed] is what Epic's response parser found in [text]; an empty result means nothing here is taken as a code. */
    internal fun chooseCode(parsed: String, text: String, explicit: Boolean): String = when {
        parsed.isNotEmpty() -> parsed
        BARE_CODE.matches(text) -> text
        explicit -> ANY_CODE.find(text)?.value.orEmpty()
        else -> ""
    }

    private fun signIn(app: Context, code: String): String? {
        val answer = EpicNative.call("auth.signIn", JSONObject().put("code", code))
        val tokens = answer?.let(EpicCredentialStore.TokenResult::from)
        if (tokens == null) {
            Log.w(TAG, "code exchange failed: ${answer?.optString("error").orEmpty().ifEmpty { "no answer" }}")
            return app.getString(R.string.stores_login_error_generic)
        }
        return try {
            EpicCredentialStore.save(app, tokens, merge = false)
            null
        } catch (e: Exception) {
            Log.w(TAG, "saving the sign-in failed: ${e.javaClass.simpleName}")
            app.getString(R.string.stores_login_error_generic)
        }
    }

    private fun openBrowser(app: Context, url: String): Boolean {
        for (pkg in listOf(CHROME, null)) {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
                .addCategory(Intent.CATEGORY_BROWSABLE)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(Browser.EXTRA_APPLICATION_ID, app.packageName)
            if (pkg != null) intent.setPackage(pkg)
            if (runCatching { app.startActivity(intent) }.isSuccess) return true
        }
        Log.w(TAG, "no browser took the sign-in")
        return false
    }

    private fun failed(app: Context) = Toast.makeText(app, R.string.stores_login_error_generic, Toast.LENGTH_LONG).show()
}
