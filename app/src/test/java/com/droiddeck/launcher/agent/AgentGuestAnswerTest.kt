package com.droiddeck.launcher.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentGuestAnswerTest {
    private var clock = 0L
    private var polls = 0

    private fun await(deadline: Long, settleDeadline: Long, answered: () -> Boolean, agentAlive: () -> Boolean) =
        AgentGuest.awaitAnswer(answered, deadline, settleDeadline, pollMs = 10, now = { clock }, sleep = {
            polls++
            clock += it
        }, agentAlive = agentAlive)

    @Test fun aSettlingRequestWaitsPastItsDeadlineForTheLateAnswer() {
        assertTrue(await(deadline = 50, settleDeadline = 1_000, answered = { clock >= 300 }) { true })
        assertEquals(300L, clock)
    }

    @Test fun aSettlingRequestStopsWaitingOnceTheAgentIsGone() {
        assertFalse(await(deadline = 50, settleDeadline = 1_000, answered = { false }) { clock < 200 })
        assertEquals(200L, clock)
    }

    @Test fun aSettlingRequestGivesUpAtItsSettleDeadlineWhileTheAgentStaysUp() {
        assertFalse(await(deadline = 50, settleDeadline = 1_000, answered = { false }) { true })
        assertEquals(1_000L, clock)
    }

    @Test fun anAnswerLandingAtTheSettleDeadlineStillCounts() {
        assertTrue(await(deadline = 50, settleDeadline = 100, answered = { clock >= 100 }) { true })
    }

    @Test fun otherRequestsGiveUpAtTheirDeadline() {
        var asked = false
        assertFalse(await(deadline = 100, settleDeadline = 100, answered = { clock >= 500 }) {
            asked = true
            true
        })
        assertEquals(100L, clock)
        assertFalse(asked)
    }

    @Test fun anAnswerBeforeTheDeadlineReturnsAtOnce() {
        assertTrue(await(deadline = 5_000, settleDeadline = 5_000, answered = { true }) { false })
        assertEquals(0, polls)
    }
}
