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

    @Test fun aRestoredJobKeepsItsReceiptEvenAfterTheInstalledRecordIsWritten() {
        val folder = temporary.newFolder()
        val receipt = receipt(folder, "update\nTitle\nbuild")
        XboxInstallReceipt.Attempt(started = true).begin(installed = true) {
            XboxInstallReceipt.acknowledge(folder, "TITLE", "build")
        }
        assertTrue(receipt.isFile)
    }

    @Test fun anExplicitUpdateRetiresTheOldReceiptOnlyOnItsFirstRun() {
        val folder = temporary.newFolder()
        val old = receipt(folder, "new\nTitle\nold")
        val attempt = XboxInstallReceipt.Attempt(started = false)
        attempt.begin(installed = true) { XboxInstallReceipt.acknowledge(folder, "TITLE", "old") }
        assertFalse(old.exists())
        val current = receipt(folder, "update\nTitle\ncurrent")
        attempt.begin(installed = true) { XboxInstallReceipt.acknowledge(folder, "TITLE", "current") }
        assertTrue(current.isFile)
    }

    @Test fun anUpdateRestoredBeforeItsFirstRunDoesNotReuseItsPredecessorsReceipt() {
        val folder = temporary.newFolder()
        val old = receipt(folder, "update\nTitle\nbuild-a")
        val queuedUpdate = XboxInstallReceipt.Attempt(started = false)
        val restoredUpdate = XboxInstallReceipt.Attempt(started = queuedUpdate.started)
        restoredUpdate.begin(installed = true) { XboxInstallReceipt.acknowledge(folder, "TITLE", "build-b") }
        assertFalse(old.exists())
        assertTrue(restoredUpdate.started)

        val current = receipt(folder, "update\nTitle\nbuild-b")
        val afterPublication = XboxInstallReceipt.Attempt(started = restoredUpdate.started)
        afterPublication.begin(installed = true) { error("Do not retire the same operation's receipt") }
        assertEquals("update\nTitle\nbuild-b", current.readText())
    }

    @Test fun failedRetirementDoesNotMarkTheUpdateStarted() {
        val attempt = XboxInstallReceipt.Attempt(started = false)
        assertTrue(runCatching { attempt.begin(installed = true) { error("receipt cannot be removed") } }.isFailure)
        assertFalse(attempt.started)
    }

    private fun receipt(folder: File, text: String) =
        File(folder, ".xodus-container/.droiddeck-legacy-unpack/.publish-complete").apply {
            parentFile?.mkdirs()
            writeText(text)
        }
}
