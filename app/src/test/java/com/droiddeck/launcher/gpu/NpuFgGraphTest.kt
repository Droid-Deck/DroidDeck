package com.droiddeck.launcher.gpu

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NpuFgGraphTest {
    @Test fun packagePathUsesTheVelaGraphLayoutForEachHtp() {
        assertEquals("./graphs/rife415_lite_288x160_pyr_gs16_b23.bin", NpuFgGraph.packagePath("v73"))
        assertEquals("./graphs/rife415_lite_288x160_pyr_gs16_b23.bin", NpuFgGraph.packagePath("v75"))
        assertEquals("./graphs/v79/rife415_lite_288x160_pyr_gs16_b23.bin", NpuFgGraph.packagePath("v79"))
        assertEquals("./graphs/v81/rife415_lite_288x160_pyr_gs16_b23.bin", NpuFgGraph.packagePath("v81"))
        assertNull(NpuFgGraph.packagePath("v99"))
    }

    @Test fun expectedSizesMatchPackage38() {
        assertEquals(3600384L, NpuFgGraph.expectedSize("v73"))
        assertEquals(3600384L, NpuFgGraph.expectedSize("v75"))
        assertEquals(3657728L, NpuFgGraph.expectedSize("v79"))
        assertEquals(3682304L, NpuFgGraph.expectedSize("v81"))
        assertEquals(-1L, NpuFgGraph.expectedSize("v99"))
    }
}
