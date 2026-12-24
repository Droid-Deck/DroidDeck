package com.droiddeck.launcher.session

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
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

    @Test fun filesFoundMissingAreWithdrawnUntilTheyAreReplaced() {
        folder.request("/npu", npu)(true)
        val again = folder.request("/npu", npu)
        val events = LinkedBlockingQueue<String>()
        UpscaleComponent.ensure(
            setOf(UpscaleComponent.Group.NPU), FetchQueue("check-test"), FetchQueue("fetch-test"),
            onDone = { again(it); events += "done" }, onMissing = { again(false) }, check = { false },
        ) {
            events += "replaced after $given"
            true
        }
        assertEquals("replaced after [/npu, null]", events.poll(5, TimeUnit.SECONDS))
        assertEquals("done", events.poll(5, TimeUnit.SECONDS))
        assertEquals(listOf("/npu", null, "/npu"), given)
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
