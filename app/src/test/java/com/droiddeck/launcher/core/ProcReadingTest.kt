package com.droiddeck.launcher.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ProcReadingTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun kb(line: String) = line.toByteArray().let { ProcBytes.kbValue(it, line.indexOf(':') + 1, it.size) }

    @Test fun aKbFieldNeedsItsSeparatorAndUnit() {
        assertEquals(1500000L, kb("RssAnon:\t 1500000 kB"))
        assertEquals(0L, kb("RssShmem:       0 kB"))
        assertEquals(-1L, kb("RssAnon:1500000 kB"))
        assertEquals(-1L, kb("RssAnon: 1500000"))
        assertEquals(-1L, kb("RssAnon: kB"))
        assertEquals(-1L, kb("RssAnon: 99999999999999999999 kB"))
    }

    @Test fun theFirstNumberIsTheFirstRunOfDigits() {
        fun first(text: String) = text.toByteArray().let { ProcBytes.firstNumber(it, 0, it.size) }
        assertEquals(2745600L, first("2745600\n"))
        assertEquals(800L, first("gpu: 800 MHz of 900\n"))
        assertEquals(-1L, first("\n"))
        assertEquals(-1L, first("99999999999999999999"))
    }

    @Test fun aHeldFileIsReadFromItsStartEveryTime() {
        val node = tmp.newFile("node")
        val buffer = ByteArray(8)
        KernelFile(node).use { file ->
            node.writeText("123456")
            assertEquals("123456", String(buffer, 0, file.read(buffer)))
            node.writeText("78")
            assertEquals("78", String(buffer, 0, file.read(buffer)))
            node.writeText("0123456789")
            assertEquals("01234567", String(buffer, 0, file.read(buffer)))
        }
        assertEquals(-1, KernelFile(File(tmp.root, "missing")).read(buffer))
    }

    @Test fun manyNodesShareOneBuffer() {
        val a = tmp.newFile("a").apply { writeText("300000\n") }
        val b = tmp.newFile("b").apply { writeText("none\n") }
        KernelFiles().use {
            assertEquals(300000L, it.firstNumber(a.path))
            assertEquals(null, it.firstNumber(b.path))
            assertEquals(300000L, it.firstNumber(a.path))
        }
    }

    @Test fun theReadBufferGrowsToTheWholeFile() {
        val file = tmp.newFile("big").apply { writeText("x".repeat(100)) }
        val buffer = ReadBuffer(16)
        assertEquals(100, buffer.read(file))
        assertTrue(buffer.holds(file, "x".repeat(100).toByteArray()))
        assertFalse(buffer.holds(file, "x".repeat(99).toByteArray()))
        assertFalse(buffer.holds(file, "y".repeat(100).toByteArray()))
        assertEquals(-1, buffer.read(File(tmp.root, "missing")))
    }
}
