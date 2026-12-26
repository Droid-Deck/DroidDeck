package com.droiddeck.launcher.session

import android.net.LocalServerSocket
import android.system.Os
import android.system.OsConstants

internal fun LocalServerSocket.stopListening() {
    runCatching { Os.shutdown(fileDescriptor, OsConstants.SHUT_RDWR) }
    runCatching { close() }
}
