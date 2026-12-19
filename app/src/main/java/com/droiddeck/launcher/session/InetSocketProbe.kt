package com.droiddeck.launcher.session

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants

object InetSocketProbe {
    const val FAILURE_CODE = "INET_SOCKET_BLOCKED"

    // Per-app firewall blocks on LineageOS-based ROMs refuse AF_INET socket creation with EPERM
    // (or EACCES when INTERNET is revoked) before connect, which also breaks 127.0.0.1 IPC.
    fun isBlocked(): Boolean = isBlocked {
        val fd = Os.socket(OsConstants.AF_INET, OsConstants.SOCK_STREAM, 0)
        runCatching { Os.close(fd) }
    }

    internal fun isBlocked(openSocket: () -> Unit): Boolean = try {
        openSocket()
        false
    } catch (e: ErrnoException) {
        e.errno == OsConstants.EPERM || e.errno == OsConstants.EACCES
    } catch (_: Throwable) {
        false
    }
}
