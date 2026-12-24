package com.droiddeck.launcher.session

import android.app.Activity
import android.graphics.Rect
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.util.Consumer
import androidx.window.java.layout.WindowInfoTrackerCallbackAdapter
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowInfoTracker
import androidx.window.layout.WindowLayoutInfo

class HingeWatcher(private val activity: Activity, private val onChange: () -> Unit) {
    /** Window coordinates; set only while a horizontal hinge is half folded. */
    var hinge: Rect? = null
        private set
    private val tracker by lazy { WindowInfoTrackerCallbackAdapter(WindowInfoTracker.getOrCreate(activity)) }
    private val listener = Consumer<WindowLayoutInfo> { info ->
        val bounds = info.displayFeatures.filterIsInstance<FoldingFeature>().firstOrNull {
            it.state == FoldingFeature.State.HALF_OPENED && it.orientation == FoldingFeature.Orientation.HORIZONTAL
        }?.bounds
        if (bounds != hinge) {
            hinge = bounds
            Log.i("HingeWatcher", if (bounds != null) "half folded, hinge at $bounds" else "not half folded")
            onChange()
        }
    }

    fun start() = tracker.addWindowLayoutInfoListener(activity, ContextCompat.getMainExecutor(activity), listener)

    fun stop() = tracker.removeWindowLayoutInfoListener(listener)
}
