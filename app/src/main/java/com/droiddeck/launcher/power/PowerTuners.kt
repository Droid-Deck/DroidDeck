package com.droiddeck.launcher.power

import android.content.Context

/**
 * Other power tuners DroidDeck knows by name, so the page can say who may own a limit. Both re-apply their own limits:
 * ClusterTune when its profile changes, PULSE every couple of seconds while its switch is on.
 */
internal object PowerTuners {
    private val KNOWN = linkedMapOf(
        "com.aure.clustertune" to "ClusterTune",
        "com.kei.pulse" to "PULSE",
    )

    fun installed(context: Context): List<String> = KNOWN.filterKeys { pkg ->
        runCatching { context.packageManager.getPackageInfo(pkg, 0) }.isSuccess
    }.values.toList()
}
