package com.droiddeck.launcher.stores.epic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [33], application = android.app.Application::class)
class EpicUpdatesTest {
    @Test fun aDifferentBuildVersionIsAnUpdate() {
        val update = EpicUpdates.evaluate("1.3.0-abcdef", "1.2.0.4-8b4d44f-win")!!
        assertEquals("1.3.0-abcdef", update.buildVersion)
    }

    @Test fun theSameBuildVersionIsCurrent() {
        assertNull(EpicUpdates.evaluate("1.2.0.4-8b4d44f-win", "1.2.0.4-8b4d44f-win"))
    }

    @Test fun anUnknownLiveBuildIsNeverAnUpdate() {
        assertNull(EpicUpdates.evaluate("", "1.2.0.4-8b4d44f-win"))
    }

    @Test fun anUnknownInstalledVersionIsNeverAnUpdate() {
        assertNull(EpicUpdates.evaluate("1.3.0-abcdef", ""))
    }
}
