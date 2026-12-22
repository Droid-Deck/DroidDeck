package com.droiddeck.launcher.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DeviceReportBuildDateTest {
    @Test fun theFirmwareBuildTimeIsShownInUtc() {
        assertEquals("2024-11-08 17:47 UTC", DeviceReport.buildDate(1_731_088_027_000L))
    }

    @Test fun anUnsetBuildTimeIsUnknown() {
        assertNull(DeviceReport.buildDate(0L))
        assertNull(DeviceReport.buildDate(-1L))
    }
}
