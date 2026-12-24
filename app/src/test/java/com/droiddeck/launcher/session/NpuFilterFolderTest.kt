package com.droiddeck.launcher.session

import org.junit.Assert.assertEquals
import org.junit.Test

class NpuFilterFolderTest {
    private val npu = UpscaleComponent.Npu("v79", systemLibs = false)
    private val given = mutableListOf<String?>()
    private val folder = NpuFilterFolder { given += it }

    @Test fun theSameFilterAgainKeepsItsFolderWhileItIsChecked() {
        folder.request("/npu", npu)(true)
        val again = folder.request("/npu", npu)
        assertEquals(listOf<String?>("/npu"), given)
        again(false)
        assertEquals(listOf("/npu", null), given)
    }

    @Test fun aFilterPickedAnewWaitsForItsOwnCheck() {
        folder.request("/npu", npu)(true)
        folder.withdraw()
        val picked = folder.request("/npu", npu)
        assertEquals(listOf("/npu", null), given)
        picked(true)
        assertEquals(listOf("/npu", null, "/npu"), given)
        folder.request("/npu", npu.copy(arch = "v81"))
        assertEquals("other files", null, given.last())
    }

    @Test fun anOlderAnswerChangesNothing() {
        val old = folder.request("/npu", npu)
        folder.withdraw()
        old(true)
        assertEquals(emptyList<String?>(), given)

        val first = folder.request("/npu", npu)
        val second = folder.request("/npu", npu)
        second(true)
        first(false)
        assertEquals(listOf<String?>("/npu"), given)
    }
}
