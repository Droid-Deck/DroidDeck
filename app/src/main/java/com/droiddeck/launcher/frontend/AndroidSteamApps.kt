package com.droiddeck.launcher.frontend

import android.content.Context
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import android.text.TextPaint
import android.text.TextUtils
import android.util.AtomicFile
import android.util.Log
import androidx.core.graphics.drawable.toBitmap
import com.droiddeck.launcher.agent.AgentAdb
import com.droiddeck.launcher.core.WirelessAdbFix
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.zip.CRC32

internal object AndroidSteamApps {
    const val MIN_ANDROID = 35
    private const val TAG = "AndroidSteamApps"
    const val LAUNCHER = "/usr/local/bin/droiddeck-android-app"
    private val packagePattern = Regex("[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+")

    private fun prefs(context: Context) =
        context.getSharedPreferences("android-steam-apps", Context.MODE_PRIVATE)

    fun contains(context: Context, pkg: String): Boolean = prefs(context).contains(pkg)

    fun set(context: Context, pkg: String, enabled: Boolean) {
        require(packagePattern.matches(pkg))
        val editor = prefs(context).edit()
        if (enabled) editor.putBoolean(pkg, true) else editor.remove(pkg)
        editor.apply()
    }

    fun supports(pkg: String): Boolean = Build.VERSION.SDK_INT >= MIN_ANDROID && packagePattern.matches(pkg)

    fun running(proc: File): Boolean? {
        val pids = proc.list().orEmpty().filter { it.all(Char::isDigit) }
        val programs = pids.map { pid ->
            runCatching { File(proc, "$pid/cmdline").readText() }.getOrElse { if (File(proc, pid).exists()) null else "" }
        }
        return when {
            programs.any { program -> program?.split('\u0000')?.any { it.endsWith(LAUNCHER) } == true } -> true
            programs.isEmpty() || null in programs -> null
            else -> false
        }
    }

    private data class Artwork(val slot: String, val width: Int, val height: Int, val iconSize: Float = 0f)

    private val artwork = listOf(
        Artwork("p", 600, 900, 236f),
        Artwork("header", 460, 215, 104f),
        Artwork("hero", 1920, 620),
    )

    private fun iconHue(icon: Bitmap): Float {
        val bins = FloatArray(12)
        val hsv = FloatArray(3)
        for (y in 8 until icon.height step 16) for (x in 8 until icon.width step 16) {
            val pixel = icon.getPixel(x, y)
            if (Color.alpha(pixel) < 128) continue
            Color.colorToHSV(pixel, hsv)
            if (hsv[1] >= 0.25f && hsv[2] >= 0.3f) {
                bins[(hsv[0] / 30f).toInt()] += hsv[1] * hsv[1] * hsv[2]
            }
        }
        val strongest = bins.indices.maxByOrNull { bins[it] } ?: return 210f
        return if (bins[strongest] == 0f) 210f else strongest * 30f + 15f
    }

    private fun renderArtwork(canvas: Canvas, slot: Artwork, icon: Bitmap, hue: Float, label: String) {
        val w = slot.width.toFloat()
        val h = slot.height.toFloat()
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        paint.shader = LinearGradient(0f, h, w, 0f, 0xff111721.toInt(),
            Color.HSVToColor(floatArrayOf((hue + 335f) % 360f, 0.45f, 0.26f)), Shader.TileMode.CLAMP)
        canvas.drawPaint(paint)
        val glow = Color.HSVToColor(floatArrayOf(hue, 0.65f, 0.53f))
        val wide = w > h
        paint.shader = RadialGradient(if (wide) w * 0.83f else w * 0.49f, h * 0.36f,
            if (wide) w * 0.58f else h * 0.62f, glow, glow and 0x00ffffff, Shader.TileMode.CLAMP)
        canvas.drawPaint(paint)
        if (slot.iconSize == 0f) return

        paint.shader = null
        val cx = if (wide) w * 0.19f else w * 0.5f
        val cy = if (wide) h * 0.5f else h * 0.42f
        val radius = slot.iconSize * 0.5f
        canvas.drawBitmap(icon, null, RectF(cx - radius, cy - radius, cx + radius, cy + radius), paint)

        val title = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            typeface = Typeface.DEFAULT_BOLD
            textSize = if (wide) 30f else 46f
            textAlign = if (wide) Paint.Align.LEFT else Paint.Align.CENTER
        }
        val titleWidth = w * if (wide) 0.60f else 0.82f
        val text = TextUtils.ellipsize(label, title, titleWidth, TextUtils.TruncateAt.END).toString()
        val baseline = if (wide) cy - (title.ascent() + title.descent()) / 2f else h * 0.66f
        canvas.drawText(text, if (wide) w * 0.35f else w * 0.5f, baseline, title)
    }

    private fun savePng(file: File, bitmap: Bitmap) {
        val atomic = AtomicFile(file)
        val out = atomic.startWrite()
        try {
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
            atomic.finishWrite(out)
        } catch (e: Exception) {
            atomic.failWrite(out)
            throw e
        }
    }

    @Synchronized
    private fun exportArtwork(context: Context, id: Long, activity: ActivityInfo, label: String): JSONObject {
        val pm = context.packageManager
        val dir = File(context.filesDir, "session/android-steam-art/$id").apply { mkdirs() }
        val iconFile = File(dir, "icon.png")
        val covers = artwork.associateWith { File(dir, "${it.slot}.png") }
        val art = JSONObject().put("icon", iconFile.absolutePath)
        covers.forEach { (slot, file) -> art.put(slot.slot, file.absolutePath) }
        val stamp = File(dir, "version")
        val version = "2:${pm.getPackageInfo(activity.packageName, 0).lastUpdateTime}:$label"
        if (stamp.isFile && stamp.readText() == version && iconFile.isFile && covers.values.all(File::isFile)) return art

        val icon = activity.loadIcon(pm).toBitmap(384, 384, Bitmap.Config.ARGB_8888)
        savePng(iconFile, icon)
        val hue = iconHue(icon)
        for ((slot, file) in covers) {
            val bitmap = Bitmap.createBitmap(slot.width, slot.height, Bitmap.Config.ARGB_8888)
            try {
                renderArtwork(Canvas(bitmap), slot, icon, hue, label)
                savePng(file, bitmap)
            } finally {
                bitmap.recycle()
            }
        }
        stamp.writeText(version)
        return art
    }

    fun sessionEnvironment(context: Context, sessionDir: File): List<String> {
        if (Build.VERSION.SDK_INT < MIN_ANDROID) return emptyList()
        val packages = prefs(context).all.keys.sorted()
        val apps = JSONArray()
        val appIds = mutableListOf<Long>()
        for (pkg in packages) {
            if (!supports(pkg)) continue
            val pm = context.packageManager
            val launch = pm.getLaunchIntentForPackage(pkg) ?: continue
            val component = launch.component ?: continue
            val activity = runCatching { pm.getActivityInfo(component, 0) }.getOrNull()
            val label = runCatching { activity?.loadLabel(pm)?.toString() }.getOrNull().orEmpty().ifBlank { pkg }
            val id = CRC32().apply { update("droiddeck-android-app:$pkg".toByteArray()) }.value or 0x80000000L
            appIds.add(id)
            val entry = JSONObject().put("name", label).put("appid", id)
                .put("exe", LAUNCHER).put("dir", "/usr/local/bin").put("launch", pkg).put("native", true)
            if (activity != null) runCatching {
                entry.put("art", exportArtwork(context, id, activity, label))
            }.onFailure { Log.w(TAG, "Steam artwork for $pkg", it) }
            apps.put(entry)
        }
        if (apps.length() == 0) return emptyList()
        val listing = File(sessionDir, "android-apps.json").apply { writeText(apps.toString()) }
        val env = mutableListOf("DD_ANDROID_APPS=${listing.absolutePath}",
            "DD_ANDROID_APP_IDS=${appIds.joinToString(" ")}")
        if (WirelessAdbFix.hasSavedPairing(context)) {
            // Without a link the launcher asks to pair again; the shortcuts themselves must stay in Steam.
            runCatching { AgentAdb.prepare(context) }
                .onFailure { Log.w(TAG, "Android shortcut ADB link", it) }
                .getOrNull()?.takeIf { it.paired }?.let { link ->
                    env.add("DD_ANDROID_ADB_SERIAL=${link.serial}")
                    env.add("DD_ANDROID_ADB_KEY=${link.vendorKeys}")
                }
        }
        return env
    }
}
