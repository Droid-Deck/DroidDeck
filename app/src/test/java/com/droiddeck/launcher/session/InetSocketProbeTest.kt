package com.droiddeck.launcher.session

import android.app.Application
import android.system.ErrnoException
import android.system.OsConstants
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class InetSocketProbeTest {
    @Test
    fun reportsBlockedOnEpermAndEacces() {
        assertTrue(InetSocketProbe.isBlocked { throw ErrnoException("socket", OsConstants.EPERM) })
        assertTrue(InetSocketProbe.isBlocked { throw ErrnoException("socket", OsConstants.EACCES) })
    }

    @Test
    fun doesNotReportBlockedWhenSocketOpensOrFailsForOtherReasons() {
        assertFalse(InetSocketProbe.isBlocked { })
        assertFalse(InetSocketProbe.isBlocked { throw ErrnoException("socket", OsConstants.EMFILE) })
        assertFalse(InetSocketProbe.isBlocked { throw ErrnoException("socket", OsConstants.ECONNREFUSED) })
        assertFalse(InetSocketProbe.isBlocked { throw IllegalStateException("unexpected") })
    }
}
