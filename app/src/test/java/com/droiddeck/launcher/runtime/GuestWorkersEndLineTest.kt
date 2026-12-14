package com.droiddeck.launcher.runtime

import org.junit.Assert.assertEquals
import org.junit.Test

class GuestWorkersEndLineTest {
    @Test fun aKillForMemoryNamesTheWorkerReasonAndImportance() {
        assertEquals(
            "worker 8 (pid 6315) ended: com.droiddeck.launcher:g8  LOW_MEMORY  status=0  lmkd  importance=125",
            GuestWorkers.endLine(8, 6315, "com.droiddeck.launcher:g8", 3, 0, "lmkd", 125),
        )
    }

    @Test fun aSignalAndAnOwnExitKeepTheirStatus() {
        assertEquals(
            "worker 1 (pid 6032) ended: com.droiddeck.launcher:g1  SIGNALED  status=9  importance=100",
            GuestWorkers.endLine(1, 6032, "com.droiddeck.launcher:g1", 2, 9, null, 100),
        )
        assertEquals(
            "worker 4 (pid 6102) ended: ?  EXIT_SELF  status=1  importance=400",
            GuestWorkers.endLine(4, 6102, null, 1, 1, "  ", 400),
        )
    }
}
