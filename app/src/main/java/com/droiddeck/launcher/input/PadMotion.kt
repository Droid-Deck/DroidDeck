package com.droiddeck.launcher.input

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.util.Log
import android.view.Surface
import com.droiddeck.launcher.agent.AgentGuest
import com.droiddeck.launcher.session.SessionService
import com.droiddeck.launcher.session.SessionState
import kotlin.math.roundToInt

class PadMotion(private val context: Context, private val rotation: () -> Int) {
    internal data class MotionPlan(
        val wantGyro: Boolean,
        val wantAccel: Boolean,
        val samplingUs: Int,
        val maxReportLatencyUs: Int,
        val highPriority: Boolean,
    ) {
        val active: Boolean get() = wantGyro || wantAccel

        companion object {
            val OFF = MotionPlan(false, false, 0, 0, false)
        }
    }

    private val sensors = context.getSystemService(SensorManager::class.java)
    @Volatile private var activeWorker: Worker? = null

    fun start() {
        if (activeWorker != null || sensors == null) return
        val gyroscope = sensors.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
        val accelerometer = sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        if (gyroscope == null && accelerometer == null) {
            Log.i(TAG, "pad motion: this device has no gyro or accelerometer")
            return
        }
        val thread = HandlerThread("pad-motion", Process.THREAD_PRIORITY_BACKGROUND).apply { start() }
        val worker = Worker(thread, gyroscope, accelerometer)
        activeWorker = worker
        worker.start()
        Log.i(TAG, "pad motion: gyro ${gyroscope?.name ?: "none"}, accelerometer ${accelerometer?.name ?: "none"}")
    }

    fun stop() {
        val worker = activeWorker ?: return
        activeWorker = null
        worker.stop()
    }

    private inner class Worker(
        private val thread: HandlerThread,
        private val gyroscope: Sensor?,
        private val accelerometer: Sensor?,
    ) : SensorEventListener {
        private val handler = Handler(thread.looper)
        @Volatile private var stopped = false
        private val accel = ShortArray(3)
        private val gyro = ShortArray(3)
        private var activePlan = MotionPlan.OFF
        private var currentPriority = Process.THREAD_PRIORITY_BACKGROUND
        private var idlePolls = 0
        private var turn = Surface.ROTATION_0
        private var turnAt = 0L

        fun start() {
            handler.post(object : Runnable {
                private var settled = false

                override fun run() {
                    if (stopped) return
                    follow()
                    if (!settled) {
                        settled = true
                        if (!activePlan.active) still()
                    }
                    handler.postDelayed(this, POLL_MS)
                }
            })
        }

        fun stop() {
            stopped = true
            handler.post {
                sensors?.unregisterListener(this)
                activePlan = MotionPlan.OFF
                idlePolls = 0
                setWorkerPriority(false)
                if (activeWorker == null) still()
            }
            thread.quitSafely()
        }

        private fun follow() {
            val request = FakeInputWriter.readImuRequest(SLOT)
            val touch = SteamTouchDevice.current
            val touchWanted = touch != null && touch.plugged && touch.gyroRequested && touch.motionEnabled
            val focusedApp = if (SessionState.running) AgentGuest.focusedApp else null
            val desired = planFor(
                imuMode = request.mode,
                remoteWanted = request.remoteWanted,
                touchWanted = touchWanted,
                sessionMode = SessionState.mode,
                steamUi = SessionState.steamUi,
                focusedApp = focusedApp,
                hasGyro = gyroscope != null,
                hasAccel = accelerometer != null,
            )
            idlePolls = if (desired.active) 0 else idlePolls + 1
            if (desired.active && desired != activePlan) {
                val droppedGyro = activePlan.wantGyro && !desired.wantGyro
                val droppedAccel = activePlan.wantAccel && !desired.wantAccel
                if (activePlan.active) sensors?.unregisterListener(this)
                if (droppedGyro) gyro.fill(0)
                if (droppedAccel) accel.fill(0)
                if (droppedGyro || droppedAccel) publish(sampling = false)
                turnAt = 0L
                setWorkerPriority(desired.highPriority)
                val targets = buildList {
                    if (desired.wantGyro && gyroscope != null) add(gyroscope)
                    if (desired.wantAccel && accelerometer != null) add(accelerometer)
                }
                val registered = targets.isNotEmpty() && targets.all {
                    sensors?.registerListener(this, it, desired.samplingUs, desired.maxReportLatencyUs, handler) == true
                }
                if (registered) {
                    activePlan = desired
                    Log.i(
                        TAG,
                        "pad motion: reading ${describeSensors(desired)} at ${1_000_000 / desired.samplingUs} Hz" +
                            if (desired.maxReportLatencyUs > 0) " (batch ${desired.maxReportLatencyUs / 1000} ms)" else "",
                    )
                } else {
                    // a half-registered pair stays off, so the next poll registers them again
                    sensors?.unregisterListener(this)
                    activePlan = MotionPlan.OFF
                    setWorkerPriority(false)
                    still()
                    Log.w(TAG, "pad motion: could not read at ${1_000_000 / desired.samplingUs} Hz; retrying")
                }
            } else if (activePlan.active && idlePolls >= 2) {
                activePlan = MotionPlan.OFF
                sensors?.unregisterListener(this)
                setWorkerPriority(false)
                still()
                Log.i(TAG, "pad motion: paused, the client wants none")
            }
        }

        private fun setWorkerPriority(high: Boolean) {
            val target = if (high) Process.THREAD_PRIORITY_DISPLAY else Process.THREAD_PRIORITY_BACKGROUND
            if (currentPriority == target) return
            runCatching { Process.setThreadPriority(target) }
            currentPriority = target
        }

        private fun publish(sampling: Boolean) {
            FakeInputWriter.writeMotion(SLOT, accel, gyro, sampling)
            SteamTouchDevice.current?.setMotion(accel, gyro)
        }

        private fun still() {
            gyro.fill(0)
            publish(sampling = false)
        }

        override fun onSensorChanged(event: SensorEvent) {
            if (stopped) return
            val values = event.values
            if (event.timestamp - turnAt > ROTATION_REFRESH_NS) {
                turn = rotation()
                turnAt = event.timestamp
            }
            val target: ShortArray
            val scale: Float
            when (event.sensor.type) {
                Sensor.TYPE_GYROSCOPE -> { target = gyro; scale = GYRO_COUNTS_PER_RAD_S }
                Sensor.TYPE_ACCELEROMETER -> { target = accel; scale = ACCEL_COUNTS_PER_M_S2 }
                else -> return
            }
            deckAxes(values, turn, scale, target)
            publish(sampling = true)
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    companion object {
        private const val TAG = "PadMotion"
        private const val SLOT = 0
        internal const val SAMPLING_US = 4000
        internal const val MENU_SAMPLING_US = 20_000
        internal const val MENU_BATCH_US = 50_000
        internal const val STEAM_UI_APP = 769L
        private const val POLL_MS = 500L
        private const val ROTATION_REFRESH_NS = 250_000_000L
        private const val ACCEL_COUNTS_PER_M_S2 = 16384f / SensorManager.GRAVITY_EARTH
        private const val GYRO_COUNTS_PER_RAD_S = (32768f / 2000f) * (180f / Math.PI.toFloat())
        private const val KNOWN_SENSOR_BITS = ImuModes.ACCEL_BIT or ImuModes.GYRO_BIT

        internal fun deckAxes(values: FloatArray, turn: Int, scale: Float, into: ShortArray) {
            val x: Float
            val y: Float
            when (turn) {
                Surface.ROTATION_90 -> { x = -values[1]; y = values[0] }
                Surface.ROTATION_180 -> { x = -values[0]; y = -values[1] }
                Surface.ROTATION_270 -> { x = values[1]; y = -values[0] }
                else -> { x = values[0]; y = values[1] }
            }
            into[0] = counts(x * scale)
            into[1] = counts(y * scale)
            into[2] = counts(values[2] * scale)
        }

        private fun counts(value: Float): Short = value.roundToInt().coerceIn(-32768, 32767).toShort()

        // gamescope reports no focused app in Steam's desktop interface, not even while a game runs.
        internal fun isNonGameSteamUi(sessionMode: String, focusedApp: Long?, steamUi: String? = null): Boolean =
            sessionMode == SessionService.MODE_STEAM && steamUi != "desktop" &&
                (focusedApp == null || focusedApp == 0L || focusedApp == STEAM_UI_APP)

        internal fun planFor(
            imuMode: Int,
            remoteWanted: Boolean,
            touchWanted: Boolean,
            sessionMode: String,
            focusedApp: Long?,
            hasGyro: Boolean = true,
            hasAccel: Boolean = true,
            steamUi: String? = null,
        ): MotionPlan {
            val nonGameSteamUi = isNonGameSteamUi(sessionMode, focusedApp, steamUi)
            if (nonGameSteamUi && !remoteWanted) {
                if (!touchWanted) return MotionPlan.OFF
                val wantGyro = hasGyro
                val wantAccel = hasAccel
                return if (wantGyro || wantAccel) {
                    MotionPlan(wantGyro, wantAccel, MENU_SAMPLING_US, MENU_BATCH_US, highPriority = false)
                } else MotionPlan.OFF
            }
            val deckWanted = imuMode != 0
            if (!deckWanted && !touchWanted) return MotionPlan.OFF
            var wantGyro = touchWanted
            var wantAccel = touchWanted
            if (deckWanted) {
                if (imuMode > 0 && (imuMode and KNOWN_SENSOR_BITS.inv()) == 0) {
                    wantAccel = wantAccel || (imuMode and ImuModes.ACCEL_BIT) != 0
                    wantGyro = wantGyro || (imuMode and ImuModes.GYRO_BIT) != 0
                } else {
                    wantAccel = true
                    wantGyro = true
                }
            }
            wantGyro = wantGyro && hasGyro
            wantAccel = wantAccel && hasAccel
            return if (wantGyro || wantAccel) {
                MotionPlan(wantGyro, wantAccel, SAMPLING_US, 0, highPriority = true)
            } else MotionPlan.OFF
        }

        private fun describeSensors(plan: MotionPlan): String = when {
            plan.wantGyro && plan.wantAccel -> "gyro+accel"
            plan.wantGyro -> "gyro"
            else -> "accel"
        }
    }
}
