package com.droiddeck.launcher.runtime

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Test

class ElfSeccompPatchTest {
    private fun elfWith(vararg words: Int): ByteArray {
        val data = ByteArray(0x200)
        val b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        b.put(0, 0x7f); b.put(1, 'E'.code.toByte()); b.put(2, 'L'.code.toByte()); b.put(3, 'F'.code.toByte())
        b.put(4, 2); b.put(5, 1)
        b.putShort(18, 183)
        b.putLong(32, 64)
        b.putShort(54, 56); b.putShort(56, 1)
        b.putInt(64, 1); b.putInt(68, 5)
        b.putLong(72, 0x100); b.putLong(96, 0x100)
        words.forEachIndexed { i, w -> b.putInt(0x100 + i * 4, w) }
        return data
    }

    @Test
    fun theSvcAfterEachBlockedCallIsAnsweredInPlace() {
        val svc = 0xd4000001.toInt()
        val data = elfWith(0xd2800c68.toInt(), 0xaa0003e1.toInt(), svc, 0xd28024a8.toInt(), svc, 0xd2803668.toInt(), svc)
        assertEquals(3, ElfSeccompPatch.patch(data))
        val b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0xd503201f.toInt(), b.getInt(0x108))
        assertEquals(0x928004a0.toInt(), b.getInt(0x110))
        assertEquals(0x928004a0.toInt(), b.getInt(0x118))
        assertEquals(0, ElfSeccompPatch.patch(data))
    }

    @Test
    fun aSecondRunLeavesTheNextCallAlone() {
        val svc = 0xd4000001.toInt()
        val exit = 0xd2800ba8.toInt()
        for (blocked in listOf(0xd2803668.toInt(), 0xd2800c68.toInt())) {
            val data = elfWith(blocked, svc, 0xaa1303e0.toInt(), exit, svc)
            assertEquals(1, ElfSeccompPatch.patch(data))
            assertEquals(0, ElfSeccompPatch.patch(data))
            assertEquals(svc, ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).getInt(0x110))
        }
    }

    @Test
    fun terminalRequestsUseTheOnesAndroidAllowsOnAPseudoTerminal() {
        // glibc 2.43's tcsetattr: TCSETS2 into x0, TCGETS2 into x1, with an unrelated instruction between
        val data = elfWith(
            0xd28a8560.toInt(), 0x910123e2.toInt(), 0xf2a80580.toInt(),
            0xd28a8541.toInt(), 0x93407ea0.toInt(), 0xf2b00581.toInt(),
            0x528a85a3.toInt(), 0x72a80583.toInt(),
        )
        assertEquals(3, ElfSeccompPatch.patch(data))
        val b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        val nop = 0xd503201f.toInt()
        assertEquals(0xd28a8040.toInt(), b.getInt(0x100)) // mov x0, #0x5402 (TCSETS)
        assertEquals(nop, b.getInt(0x108))
        assertEquals(0xd28a8021.toInt(), b.getInt(0x10c)) // mov x1, #0x5401 (TCGETS)
        assertEquals(nop, b.getInt(0x114))
        assertEquals(0x528a8083.toInt(), b.getInt(0x118)) // mov w3, #0x5404 (TCSETSF)
        assertEquals(nop, b.getInt(0x11c))
        assertEquals(0, ElfSeccompPatch.patch(data))
    }

    @Test
    fun aLookalikeConstantIsLeftAlone() {
        // 0x542a with another high half, and one whose high half goes to another register
        val data = elfWith(0xd28a8541.toInt(), 0xf2a00021.toInt(), 0xd28a8541.toInt(), 0xf2b00582.toInt())
        assertEquals(0, ElfSeccompPatch.patch(data))
    }

    @Test
    fun aSiteWhoseRegisterIsReadBeforeTheHighHalfIsLeftAlone() {
        // movz x1, #0x542a; add x2, x1, #1; movk x1, #0x802c, lsl #16; movk x2, #0x402c, lsl #16
        val data = elfWith(0xd28a8541.toInt(), 0x91000422.toInt(), 0xf2b00581.toInt(), 0xf2a80582.toInt())
        assertEquals(0, ElfSeccompPatch.patch(data))
    }

    @Test
    fun otherSystemCallsAreLeftAlone() {
        val svc = 0xd4000001.toInt()
        val data = elfWith(0xd2800ba8.toInt(), svc)
        assertEquals(0, ElfSeccompPatch.patch(data))
    }
}
