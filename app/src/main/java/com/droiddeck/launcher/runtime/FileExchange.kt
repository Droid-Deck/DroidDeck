package com.droiddeck.launcher.runtime

import java.io.File

internal object FileExchange {
    /** Has two files or folders change names in one step; false, with nothing changed, where that cannot be done. */
    internal var exchange: (File, File) -> Boolean = { a, b -> loaded && native(a.path, b.path) }

    @JvmStatic private external fun native(a: String, b: String): Boolean

    private val loaded = try {
        System.loadLibrary("sdnative")
        true
    } catch (e: UnsatisfiedLinkError) {
        android.util.Log.e("FileExchange", "sdnative", e)
        false
    }
}
