package com.droiddeck.launcher.session

internal object ThreadSignals {
    init {
        System.loadLibrary("sdnative")
    }

    fun prepare() {}

    @JvmStatic external fun tgkill(tgid: Int, tid: Int, signal: Int): Int

    @JvmStatic external fun ignoreSignal(signal: Int): Int

    @JvmStatic external fun getAffinity(pid: Int): ByteArray?

    @JvmStatic external fun setAffinity(mask: ByteArray): Int
}
