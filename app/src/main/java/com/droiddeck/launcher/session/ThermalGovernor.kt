package com.droiddeck.launcher.session

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.util.Log
import java.util.concurrent.CopyOnWriteArraySet

object ThermalGovernor {
    private const val TAG = "ThermalGovernor"
    private const val POLL_MS = 3_000L
    internal const val COOLDOWN_MS = 15_000L
    private const val MEM_PRESSURE_COOLDOWN_MS = 30_000L
    private const val LOW_MEM_FRACTION = 0.12

    enum class Tier(val refreshCapHz: Int) {
        NORMAL(60),
        WARM(60),
        HOT(60),
        CRITICAL(60),
    }

    @Volatile private var active = false
    @Volatile private var currentTier = Tier.NORMAL
    private var ownerToken: Any? = null
    private var lastElevatedMs = 0L
    private var lastMemWarnMs = 0L
    private var worker: Thread? = null
    private val listeners = CopyOnWriteArraySet<() -> Unit>()

    @Synchronized
    fun start(context: Context, owner: Any? = null): String {
        if (!SessionPrefs.thermalGovernor(context)) {
            active = false
            ownerToken = null
            currentTier = Tier.NORMAL
            return "thermal governor: off"
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            active = false
            ownerToken = null
            return "thermal governor: Android 10+ required"
        }
        val pm = context.getSystemService(PowerManager::class.java)
            ?: return "thermal governor: no PowerManager"
        val am = context.getSystemService(ActivityManager::class.java)
        active = true
        ownerToken = owner
        currentTier = Tier.NORMAL
        lastElevatedMs = 0L
        lastMemWarnMs = 0L
        worker?.interrupt()
        worker = Thread({ run(pm, am) }, "thermal-governor").apply {
            isDaemon = true
            start()
        }
        notifyListeners()
        return "thermal governor: active"
    }

    @Synchronized
    fun stop(owner: Any? = null) {
        if (!ownsStop(owner, ownerToken)) return
        worker?.interrupt()
        worker = null
        val wasActive = active
        active = false
        ownerToken = null
        currentTier = Tier.NORMAL
        if (wasActive) notifyListeners()
    }

    internal fun ownsStop(owner: Any?, currentOwner: Any?): Boolean =
        owner == null || currentOwner == null || owner == currentOwner

    fun refreshCapHz(): Int = if (active) currentTier.refreshCapHz else 0

    fun tier(): Tier = currentTier

    fun addListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    fun onTrimMemory(level: Int) {
        @Suppress("DEPRECATION")
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            val now = System.currentTimeMillis()
            if (now - lastMemWarnMs >= MEM_PRESSURE_COOLDOWN_MS) {
                lastMemWarnMs = now
                Log.w(TAG, "memory trim signal level=$level")
            }
        }
    }

    private fun run(pm: PowerManager, am: ActivityManager?) {
        try {
            while (!Thread.currentThread().isInterrupted) {
                val now = System.currentTimeMillis()
                val status = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) pm.currentThermalStatus else 0
                val (next, elevatedAt) = stepTier(currentTier, status, now, lastElevatedMs)
                lastElevatedMs = elevatedAt
                if (next != currentTier) {
                    val prev = currentTier
                    currentTier = next
                    Log.i(TAG, "tier $prev -> $next (status=$status cap=${next.refreshCapHz}Hz)")
                    notifyListeners()
                }
                if (am != null && now - lastMemWarnMs >= MEM_PRESSURE_COOLDOWN_MS) {
                    val info = ActivityManager.MemoryInfo()
                    am.getMemoryInfo(info)
                    val freeRatio = if (info.totalMem > 0) info.availMem.toDouble() / info.totalMem else 1.0
                    if (info.lowMemory || freeRatio < LOW_MEM_FRACTION) {
                        lastMemWarnMs = now
                        Log.w(TAG, "low memory pressure: avail=${info.availMem / (1024 * 1024)}MB/${info.totalMem / (1024 * 1024)}MB")
                    }
                }
                Thread.sleep(POLL_MS)
            }
        } catch (_: InterruptedException) {
        } catch (t: Throwable) {
            Log.w(TAG, "stopped", t)
        }
    }

    private fun notifyListeners() {
        listeners.forEach { runCatching { it() } }
    }

    internal fun rawTier(thermalStatus: Int): Tier = when {
        thermalStatus >= PowerManager.THERMAL_STATUS_CRITICAL -> Tier.CRITICAL
        thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE -> Tier.HOT
        thermalStatus >= PowerManager.THERMAL_STATUS_LIGHT -> Tier.WARM
        else -> Tier.NORMAL
    }

    internal fun stepTier(current: Tier, thermalStatus: Int, nowMs: Long, lastElevatedMs: Long): Pair<Tier, Long> {
        val raw = rawTier(thermalStatus)
        if (raw.ordinal > current.ordinal) {
            return raw to nowMs
        }
        if (raw == current) {
            return current to (if (current == Tier.NORMAL) lastElevatedMs else nowMs)
        }
        // Step down only one tier at a time after COOLDOWN_MS below the current tier.
        if (nowMs - lastElevatedMs >= COOLDOWN_MS) {
            val stepped = Tier.entries[(current.ordinal - 1).coerceAtLeast(0)]
            return stepped to nowMs
        }
        return current to lastElevatedMs
    }

    internal fun minNonZero(a: Int, b: Int): Int = when {
        a <= 0 -> b
        b <= 0 -> a
        else -> minOf(a, b)
    }
}
