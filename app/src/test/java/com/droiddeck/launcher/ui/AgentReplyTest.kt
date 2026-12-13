package com.droiddeck.launcher.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class AgentReplyTest {
    @Test
    fun anImageOnItsOwnLineSplitsTheReply() {
        val parts = replyParts("Here it is:\n\n![Proposed Updates tab](/tmp/updates.png)\n\nWant changes?")
        assertEquals(
            listOf(
                ReplyPart.Prose("Here it is:"),
                ReplyPart.Picture("Proposed Updates tab", "/tmp/updates.png"),
                ReplyPart.Prose("\nWant changes?"),
            ),
            parts,
        )
    }

    @Test
    fun fileUrlsAndAngleBracketsNameTheSamePath() {
        assertEquals(listOf(ReplyPart.Picture("", "/root/a b.png")), replyParts("![](<file:///root/a b.png>)"))
        assertEquals(listOf(ReplyPart.Picture("chart", "/root/chart (1).png")), replyParts("![chart](</root/chart (1).png>)"))
    }

    @Test
    fun imagesInCodeInlineOrRemoteStayText() {
        val fenced = "```\n![x](/tmp/x.png)\n```"
        assertEquals(listOf(ReplyPart.Prose(fenced)), replyParts(fenced))
        val inline = "See ![x](/tmp/x.png) here"
        assertEquals(listOf(ReplyPart.Prose(inline)), replyParts(inline))
        val nested = "````\n```\n![x](/tmp/x.png)\n```python\n![y](/tmp/y.png)\n````"
        assertEquals(listOf(ReplyPart.Prose(nested)), replyParts(nested))
        val remote = "![x](https://example.com/x.png)"
        assertEquals(listOf(ReplyPart.Prose(remote)), replyParts(remote))
    }
}
