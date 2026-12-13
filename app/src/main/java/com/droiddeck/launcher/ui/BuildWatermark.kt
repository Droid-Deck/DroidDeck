package com.droiddeck.launcher.ui

import android.app.Activity
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.content.Context
import androidx.core.content.ContextCompat
import com.droiddeck.launcher.session.BuildWatermarkSetting
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Bundle
import android.os.FileObserver
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import java.io.File
import org.json.JSONObject
import android.text.TextPaint
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import java.util.WeakHashMap
import com.droiddeck.launcher.BuildConfig
import com.droiddeck.launcher.QuestXrActivity

object BuildWatermark {
    private const val TITLE_LIMIT = 80
    private val activities = WeakHashMap<Activity, Unit>()
    private const val MIRROR = ".dd-lease"
    private var observer: FileObserver? = null
    private val handler by lazy { Handler(Looper.getMainLooper()) }
    private var reservation: JSONObject? = null
    private val expire = Runnable { activities.keys.toList().forEach(::update) }

    private fun readReservation(context: Context) {
        val dir = context.getExternalFilesDir(null) ?: return
        reservation = runCatching {
            val file = File(dir, MIRROR)
            if (file.length() !in 1L..4096L) return@runCatching null
            val (boot, json) = file.readLines()
            if (boot.toInt() != Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT)) null
            else JSONObject(json)
        }.getOrNull()
        handler.removeCallbacks(expire)
        val now = SystemClock.elapsedRealtime()
        reservation?.let { data ->
            listOf("until", "hidden").map { data.optLong(it) * 1000 - now }
                .filter { it > 0 }.forEach { handler.postDelayed(expire, it) }
        }
    }

    @Suppress("DEPRECATION")
    private fun watchReservations(app: Application) {
        val dir = app.getExternalFilesDir(null) ?: return
        observer?.stopWatching()
        observer = object : FileObserver(dir.path, MOVED_TO or DELETE) {
            override fun onEvent(event: Int, path: String?) {
                if (path == MIRROR) handler.post { readReservation(app); refresh(app) }
            }
        }.also { it.startWatching() }
        readReservation(app)
    }
    internal var lineProvider: () -> List<String>? = { lines() }

    fun lines(
        pr: Int = BuildConfig.PR_NUMBER,
        ci: Boolean = BuildConfig.CI_BUILD,
        commit: String = BuildConfig.SOURCE_COMMIT,
        title: String = BuildConfig.PR_TITLE,
        branch: String = BuildConfig.BUILD_BRANCH,
    ): List<String>? {
        if (ci && pr <= 0) return null
        val hash = commit.take(7).ifEmpty { "unknown" }
        val head = if (pr > 0) "PR-$pr | $hash" else "LOCAL | $hash"
        val detail = (if (pr > 0) title else branch).trim()
        return if (detail.isEmpty()) listOf(head) else listOf(head, truncate(detail))
    }

    private fun truncate(text: String) =
        if (text.length <= TITLE_LIMIT) text else text.take(TITLE_LIMIT - 1).trimEnd() + "…"

    fun install(app: Application) {
        watchReservations(app)
        ContextCompat.registerReceiver(
            app,
            object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) { refresh(context) }
            },
            IntentFilter(BuildWatermarkSetting.CHANGED),
            "${app.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION",
            null,
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                if (activity is QuestXrActivity) return
                synchronized(activities) { activities[activity] = Unit }
                update(activity)
            }

            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityResumed(activity: Activity) {
                readReservation(activity)
                update(activity)
            }
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) { synchronized(activities) { activities.remove(activity) } }
        })
    }

    fun refresh(context: Context) {
        val current = synchronized(activities) { activities.keys.toList() }
        current.forEach(::update)
    }

    private fun update(activity: Activity) {
        if (activity is QuestXrActivity) return
        val decor = activity.window.decorView as? ViewGroup ?: return
        decor.findViewWithTag<View>(TAG)?.let(decor::removeView)
        val prefs = com.droiddeck.launcher.session.SessionPrefs
        val debugLogs = if (prefs.logsEnabled(activity) && prefs.gameDebugLogsEnabled(activity)) DEBUG_LOGS_LINE else null
        val now = SystemClock.elapsedRealtime() / 1000
        val lease = reservation?.takeIf { it.optLong("until") > now }
        if ((lease?.optLong("hidden") ?: 0) > now) return
        val enabled = prefs.buildWatermarkEnabled(activity)
        val build = if (enabled) {
            listOfNotNull(com.droiddeck.launcher.lab.LabOverlay.active?.let { "LAB | ${truncate(it.label)}" }) +
                lineProvider().orEmpty()
        } else emptyList()
        val active = lease?.takeIf { enabled }
        val content = build + listOfNotNull(debugLogs)
        if (content.isEmpty() && active == null) return
        val margin = (8 * activity.resources.displayMetrics.density).toInt()
        decor.addView(
            MarkView(activity, content, active).apply { tag = TAG },
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.END,
            ).apply { setMargins(margin, margin, margin, margin) },
        )
    }

    internal const val DEBUG_LOGS_LINE = "GAME DEBUG LOGS ON | slows games"

    private const val TAG = "build-watermark"

    internal fun countdown(seconds: Long) = "${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}"

    private class MarkView(context: Context, private val lines: List<String>, private val lease: JSONObject?) : View(context) {
        private val tick = object : Runnable {
            override fun run() {
                if (lease == null) return
                if (lease.optLong("until") <= SystemClock.elapsedRealtime() / 1000) {
                    (context as? Activity)?.let(::update)
                    return
                }
                requestLayout()
                invalidate()
                postDelayed(this, 1000)
            }
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            if (lease != null) postDelayed(tick, 1000)
        }

        override fun onDetachedFromWindow() {
            removeCallbacks(tick)
            super.onDetachedFromWindow()
        }

        private var shown = lines
        private val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xE6FFFFFF.toInt()
            typeface = Typeface.MONOSPACE
            textSize = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_SP, 9f, context.resources.displayMetrics,
            )
            setShadowLayer(1.5f * context.resources.displayMetrics.density, 0f, 0f, 0xFF000000.toInt())
            textAlign = Paint.Align.RIGHT
        }
        private val backdrop = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x66303030 }
        private val lineHeight get() = paint.fontSpacing

        init {
            isClickable = false
            isFocusable = false
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            setLayerType(LAYER_TYPE_SOFTWARE, null)
        }

        override fun onMeasure(widthSpec: Int, heightSpec: Int) {
            val pad = paddingForShadow() * 2
            val limit = if (MeasureSpec.getMode(widthSpec) == MeasureSpec.UNSPECIFIED) Float.MAX_VALUE
                else (MeasureSpec.getSize(widthSpec) - pad).coerceAtLeast(0).toFloat()
            val status = lease?.let {
                val remaining = (it.optLong("until") - SystemClock.elapsedRealtime() / 1000).coerceAtLeast(0)
                val label = if (it.optBoolean("human")) "PERSONAL" else "RESERVED"
                val waiting = it.optInt("waiting").takeIf { n -> n > 0 }?.let { n -> " | $n waiting" }.orEmpty()
                "$label ${countdown(remaining)} | ${it.optString("owner")}$waiting"
            }
            shown = (lines + listOfNotNull(status)).map {
                TextUtils.ellipsize(it, paint, limit, TextUtils.TruncateAt.END).toString()
            }
            val width = shown.maxOf { paint.measureText(it) }.toInt() + pad
            setMeasuredDimension(width, (lineHeight * shown.size).toInt() + pad)
        }

        override fun onDraw(canvas: Canvas) {
            val pad = paddingForShadow()
            val radius = 3f * resources.displayMetrics.density
            canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), radius, radius, backdrop)
            shown.forEachIndexed { i, line ->
                canvas.drawText(line, width - pad.toFloat(), pad - paint.ascent() + lineHeight * i, paint)
            }
        }

        override fun onTouchEvent(event: android.view.MotionEvent) = false

        private fun paddingForShadow() = (3 * resources.displayMetrics.density).toInt()
    }
}
