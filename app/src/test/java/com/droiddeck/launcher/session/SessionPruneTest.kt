package com.droiddeck.launcher.session

import com.droiddeck.launcher.runtime.LinuxRuntime
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class SessionPruneTest {
    @Test fun onlyTheNewestFinishedSessionsAndUnfinishedOnesStay() {
        val context: android.content.Context = RuntimeEnvironment.getApplication()
        val logs = LinuxRuntime.logDir(context).apply { mkdirs() }
        val finished = (1..6).map { n ->
            File(logs, "2026-12-20-%02d-steam".format(n)).apply {
                mkdirs()
                File(this, SessionArtifacts.COMPLETE_MARKER).writeText("collected\n")
            }
        }
        val unfinished = File(logs, "2026-12-19-01-steam").apply { mkdirs() }

        SessionArtifacts.prune(context)

        val kept = logs.listFiles().orEmpty().filter { it.isDirectory }.map { it.name }.sorted()
        assertEquals((listOf(unfinished) + finished.takeLast(SessionPaths.KEEP_SESSIONS)).map { it.name }.sorted(), kept)
    }
}
