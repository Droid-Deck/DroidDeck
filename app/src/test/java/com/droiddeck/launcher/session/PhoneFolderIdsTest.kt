package com.droiddeck.launcher.session

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PhoneFolderIdsTest {
    @get:Rule val temp = TemporaryFolder()

    private fun pair(file: File, slot: Int): Pair<Long, Long> =
        ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN).let { it.getLong(slot * 16) to it.getLong(slot * 16 + 8) }

    // the slots tools/tests/test_native_hook_phone_folders.py reads the hook's with
    @Test fun slotsAreTheHooks() {
        assertEquals(listOf(20251, 134, 26386), listOf(1L, 123456L, 0x7fffffff1234L).map(PhoneFolderIds::slotOf))
    }

    @Test fun aReplacementOfAReplacementHasTheFirstNumber() {
        val file = File(temp.root, "phonefolders.ids")
        val ids = PhoneFolderIds(file)
        assertTrue(ids.put(11, 10))
        assertTrue(ids.put(12, 11))
        assertEquals(PhoneFolderIds.SLOTS * 16L, file.length())
        assertEquals(11L to 10L, pair(file, PhoneFolderIds.slotOf(11)))
        assertEquals(12L to 10L, pair(file, PhoneFolderIds.slotOf(12)))
        ids.close()
    }

    @Test fun inodesOfOneSlotAreBothKept() {
        val file = File(temp.root, "phonefolders.ids")
        val ids = PhoneFolderIds(file)
        val slot = PhoneFolderIds.slotOf(1)
        val other = generateSequence(2L) { it + 1 }.first { PhoneFolderIds.slotOf(it) == slot }
        ids.put(1, 500)
        ids.put(other, 600)
        assertEquals(1L to 500L, pair(file, slot))
        assertEquals(other to 600L, pair(file, (slot + 1) % PhoneFolderIds.SLOTS))
        ids.close()
    }

    @Test fun aFullTableIsRefusedAndANewSessionStartsEmpty() {
        val file = File(temp.root, "phonefolders.ids")
        val ids = PhoneFolderIds(file)
        for (i in 1L..PhoneFolderIds.SLOTS / 2) assertTrue(ids.put(i, i + 1_000_000))
        assertFalse(ids.put(999_999, 5))
        ids.close()
        PhoneFolderIds(file).close()
        assertTrue(file.readBytes().all { it == 0.toByte() })
    }
}
