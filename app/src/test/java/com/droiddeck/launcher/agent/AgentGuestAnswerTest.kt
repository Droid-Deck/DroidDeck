package com.droiddeck.launcher.agent

import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentGuestAnswerTest {
    private val dir = Files.createTempDirectory("agent-answer").toFile().apply { deleteOnExit() }

    @Test fun aSettlingRequestWaitsPastItsDeadlineForTheLateAnswer() {
        val answer = File(dir, "late.json")
        val deadline = System.currentTimeMillis() + 50
        val writer = Thread {
            Thread.sleep(300)
            answer.writeText("{}")
        }.apply { start() }
        assertTrue(AgentGuest.awaitAnswer(answer, deadline, pollMs = 10) { true })
        assertTrue(System.currentTimeMillis() >= deadline + 200)
        writer.join()
    }

    @Test fun aSettlingRequestStopsWaitingOnceTheAgentIsGone() {
        val answer = File(dir, "never.json")
        val agentUp = AtomicBoolean(true)
        Thread {
            Thread.sleep(200)
            agentUp.set(false)
        }.start()
        assertFalse(AgentGuest.awaitAnswer(answer, System.currentTimeMillis() + 50, pollMs = 10) { agentUp.get() })
    }

    @Test fun otherRequestsGiveUpAtTheirDeadline() {
        val answer = File(dir, "plain.json")
        val deadline = System.currentTimeMillis() + 100
        val writer = Thread {
            Thread.sleep(500)
            answer.writeText("{}")
        }.apply { start() }
        assertFalse(AgentGuest.awaitAnswer(answer, deadline, pollMs = 10) { false })
        assertTrue(System.currentTimeMillis() < deadline + 400)
        writer.join()
    }

    @Test fun anAnswerBeforeTheDeadlineReturnsAtOnce() {
        val answer = File(dir, "ready.json").apply { writeText("{}") }
        assertTrue(AgentGuest.awaitAnswer(answer, System.currentTimeMillis() + 5_000, pollMs = 10) { false })
    }
}
