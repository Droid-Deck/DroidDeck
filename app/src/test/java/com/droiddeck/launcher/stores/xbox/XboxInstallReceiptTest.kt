package com.droiddeck.launcher.stores.xbox

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class XboxInstallReceiptTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun matchesTitleEvenWhenTheDeliveryServiceResolvedADifferentBuild() {
        val folder = temporary.newFolder()
        val receipt = receipt(folder, "new\nTitle\nolder-licensed-build")
        val ready = File(receipt.parentFile, ".publish-ready").apply { writeText("don't touch") }
        XboxInstallReceipt.acknowledge(folder, "TITLE", "catalog-build")
        assertFalse(receipt.exists())
        assertEquals("don't touch", ready.readText())
        XboxInstallReceipt.acknowledge(folder, "TITLE", "catalog-build")
    }

    @Test fun neverAcknowledgesAnotherTitleOrAnOversizedReceipt() {
        val folder = temporary.newFolder()
        val receipt = receipt(folder, "update\nOTHER\ncontent")
        assertTrue(runCatching { XboxInstallReceipt.acknowledge(folder, "TITLE", "content") }.isFailure)
        assertTrue(receipt.isFile)
        receipt.writeText("new\nTITLE\n" + "x".repeat(300))
        assertTrue(runCatching { XboxInstallReceipt.acknowledge(folder, "TITLE", "content") }.isFailure)
        assertTrue(receipt.isFile)
    }

    @Test fun olderReceiptOnlyMatchesTheExplicitlySelectedContent() {
        val folder = temporary.newFolder()
        val receipt = receipt(folder, "new\nexpected")
        assertTrue(runCatching { XboxInstallReceipt.acknowledge(folder, "TITLE", "different") }.isFailure)
        XboxInstallReceipt.acknowledge(folder, "TITLE", "EXPECTED")
        assertFalse(receipt.exists())
    }

    private fun receipt(folder: File, text: String) =
        File(folder, ".xodus-container/.droiddeck-legacy-unpack/.publish-complete").apply {
            parentFile?.mkdirs()
            writeText(text)
        }
}
