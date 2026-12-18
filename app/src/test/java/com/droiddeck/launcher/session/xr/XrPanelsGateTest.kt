package com.droiddeck.launcher.session.xr

import android.content.Context
import android.view.Surface
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBuild
import java.nio.ByteBuffer

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class XrPanelsGateTest {
    private val layers = object : XrLayerSource {
        override val context: Context get() = RuntimeEnvironment.getApplication()
        override fun createLayer(width: Int, height: Int) = -1
        override fun layerSurface(id: Int): Surface? = null
        override fun destroyLayer(id: Int) = Unit
        override fun setOrbImage(image: android.graphics.Bitmap) = Unit
        override fun leave() = Unit
    }

    private fun attach() = XrPanels.attach(
        layers, ByteBuffer.allocateDirect(XrHostLayout.STATE_SIZE), ByteBuffer.allocateDirect(XrHostLayout.CONTROL_SIZE),
    )

    @After
    fun detach() = XrPanels.detach()

    @Test
    fun onlyAQuestInTheImmersiveViewOpensTheGate() {
        assertTrue(XrPanels.gateOpen("Quest 3", "eureka", "Oculus", immersive = true))
        assertTrue(XrPanels.gateOpen("Quest 3S", "panther", "Oculus", immersive = true))
        assertFalse(XrPanels.gateOpen("Quest 3", "eureka", "Oculus", immersive = false))
        assertFalse(XrPanels.gateOpen("BKQ_N49", "BKQ", "HONOR", immersive = true))
        assertFalse(XrPanels.gateOpen("Pixel 9", "tokay", "Google", immersive = true))
        assertFalse(XrPanels.gateOpen("Rift", "rift", "Oculus", immersive = true))
    }

    @Test
    fun offQuestTheMenuStaysInTheSessionWindow() {
        ShadowBuild.setModel("BKQ_N49")
        ShadowBuild.setDevice("BKQ")
        ShadowBuild.setManufacturer("HONOR")
        attach()
        assertFalse(XrPanels.immersiveActive)
        assertFalse(XrPanels.showMenu())
    }

    @Test
    fun onQuestTheImmersiveViewTakesTheMenu() {
        ShadowBuild.setModel("Quest 3")
        ShadowBuild.setDevice("eureka")
        ShadowBuild.setManufacturer("Oculus")
        assertFalse(XrPanels.showMenu())
        attach()
        assertTrue(XrPanels.immersiveActive)
        assertTrue(XrPanels.showMenu())
        XrPanels.detach()
        assertFalse(XrPanels.immersiveActive)
        assertFalse(XrPanels.showMenu())
    }

    private class Host : XrMenuHost {
        val immersive = mutableListOf<Boolean>()
        @androidx.compose.runtime.Composable
        override fun XrMenuContent() = Unit
        override fun xrSetMenuOpen(open: Boolean) = Unit
        override fun xrMenuBack() = Unit
        override fun xrSendKey(code: Int, down: Boolean) = Unit
        override fun xrTypeText(text: String) = Unit
        override fun xrTapKey(keyCode: Int) = Unit
        override fun xrImmersiveChanged(active: Boolean) { immersive += active }
    }

    @Test
    fun aFocusChangeInTheImmersiveViewSizesSteamsScreenAgain() {
        ShadowBuild.setModel("Quest 3")
        ShadowBuild.setDevice("eureka")
        ShadowBuild.setManufacturer("Oculus")
        val host = Host()
        XrPanels.setMenuHost(host)
        try {
            attach()
            settle()
            val opened = host.immersive.size
            assertTrue(opened >= 1 && host.immersive.all { it })
            com.droiddeck.launcher.agent.AgentGuest.focusRevision++
            settle()
            assertTrue(host.immersive.size > opened)
            assertTrue(host.immersive.all { it })
            XrPanels.detach()
            val left = host.immersive.size
            com.droiddeck.launcher.agent.AgentGuest.focusRevision++
            settle()
            assertEquals(false, host.immersive.last())
            assertEquals(left, host.immersive.size)
        } finally {
            XrPanels.clearMenuHost(host)
        }
    }

    private fun settle() {
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
    }
}
