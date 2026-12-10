package com.droiddeck.launcher.session

import com.droiddeck.launcher.gpu.GpuInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class XboxBackCompatComponentsTest {
    private val fex = "FEXCore-2611.1-xbox-bionic.wcp"

    @Test fun aComponentIsSetOnceAndNeverOverAPlayersChoice() {
        assertEquals(fex, XboxBackCompatComponents.decide(current = null, assigned = null, wanted = fex))
        assertNull(XboxBackCompatComponents.decide(current = "FEXCore-2611.1-bionic.wcp", assigned = null, wanted = fex))
        assertNull(XboxBackCompatComponents.decide(current = null, assigned = fex, wanted = fex))
        assertNull(XboxBackCompatComponents.decide(current = fex, assigned = fex, wanted = fex))
        assertNull(XboxBackCompatComponents.decide(current = "DD-FEXCore-2611+76-nightly.wcp", assigned = fex, wanted = "FEXCore-2612-xbox-bionic.wcp"))
    }

    @Test fun aComponentSetHereFollowsANewerBuild() {
        assertEquals("FEXCore-2612-xbox-bionic.wcp", XboxBackCompatComponents.decide(current = fex, assigned = fex, wanted = "FEXCore-2612-xbox-bionic.wcp"))
    }

    @Test fun eachComponentComesFromTheReleaseThatListsIt() {
        val wanted = XboxBackCompatComponents.wanted(GpuInfo.Family.A7XX)
        assertEquals(listOf("fex", "vkd3d", "dxvk"), wanted.map { it.comp })
        assertEquals(ComponentsManager.DD_XBOX, wanted[0].release)
        assertEquals("vkd3d-proton-arm64ec-3.1-xbox-linux.wcp" to "Vkd3d-proton-Linux", wanted[1].file to wanted[1].release)
        assertEquals("dxvk-gplasync-3.2-1-linux.wcp" to "Dxvk-gplasync-Linux", wanted[2].file to wanted[2].release)
        for (w in wanted) assertEquals(w.comp, ComponentsManager.assetComp(w.release, w.file))
        assertEquals("dxvk-gplasync-3.2-a6xx-1-linux.wcp", XboxBackCompatComponents.wanted(GpuInfo.Family.A6XX)[2].file)
        assertEquals("dxvk-gplasync-3.2-1-linux.wcp", XboxBackCompatComponents.wanted(null)[2].file)
    }
}
