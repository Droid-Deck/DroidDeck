// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/patch/src/main/kotlin/app/gameport/core/patch/PatchVersioning.kt
package com.droiddeck.launcher.gameport.patch

import android.content.Context
import android.content.pm.ApplicationInfo
import java.util.zip.CRC32

/**
 * Which patch generation a game carries, and whether a newer one exists.
 *
 * - A release build uses [GENERATION] plus [DEV_REVISION]. [GENERATION] is raised when the patches or the binaries they inject (shim, hook, OpenXR layer,
 *   OpenXR loader) change.
 * - A debug build adds a fingerprint of the injected binaries, so a rebuilt binary makes games patched earlier show as outdated. A change to the patches' own
 *   logic, which no fingerprint can see, raises [DEV_REVISION] instead (reset to 0 when [GENERATION] is raised).
 */
object PatchVersioning {
    const val GENERATION = 15

    /** Raised during development when the patches' logic changes; back to 0 at each release. A release build counts it too, so an alpha carries it. */
    const val DEV_REVISION = 0

    private const val STEP = 1_000
    private val injected = listOf(
        GamePortAssets.SHIM,
        GamePortAssets.HOOK_DEX,
        GamePortAssets.XR_LAYER,
        GamePortAssets.XR_LOADER,
    )

    @Volatile private var cached: Int? = null

    /** The number written into a game patched by this build of GamePort. */
    fun current(context: Context): Int = cached ?: compute(context).also { cached = it }

    /** Whether a game recorded as patched by [installed] should be patched again. */
    fun isOutdated(installed: Int, context: Context): Boolean {
        val current = current(context)
        // Any difference counts: development fingerprints do not grow with time, and going back from an alpha to the release must patch the games again too.
        return installed != current
    }

    private fun compute(context: Context): Int {
        val base = GENERATION * STEP
        if (!isDebuggable(context)) return base + DEV_REVISION
        val crc = CRC32()
        crc.update(DEV_REVISION)
        val buffer = ByteArray(BUFFER)
        for (name in injected) {
            runCatching {
                context.assets.open(name).use { stream ->
                    while (true) {
                        val read = stream.read(buffer)
                        if (read < 0) break
                        crc.update(buffer, 0, read)
                    }
                }
            }
        }
        // 1..999: never equal to the release number of the same generation.
        return base + 1 + (crc.value % (STEP - 1)).toInt()
    }

    private fun isDebuggable(context: Context) = context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0

    private const val BUFFER = 64 * 1024
}
