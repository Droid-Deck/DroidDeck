package com.droiddeck.launcher.glasses

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class XrealProtocolTest {
    @Test fun fragmentedAndCoalescedFramesRetainBoundariesAndDeviceUnits() {
        val bytes = frame(XrealProtocol.REPORT, sensor()) + frame(0x272e, byteArrayOf(1, 2))
        val input = object : ByteArrayInputStream(bytes) {
            override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(3, len))
        }
        val sample = XrealProtocol.sample(XrealProtocol.read(input))!!
        assertEquals(123456789L, sample.timeNs)
        assertEquals(0.5f, sample.gyro.y, 0f)
        assertEquals(9.81f, sample.accel.y, 0f)
        assertArrayEquals(byteArrayOf(1, 2), XrealProtocol.read(input).body)
    }

    @Test fun invalidLengthsAndTruncationFailWithoutUnboundedAllocation() {
        for (size in listOf(-1, Int.MAX_VALUE, XrealProtocol.MAX_BODY + 1)) {
            val bytes = ByteBuffer.allocate(6).putShort(0x2836).putInt(size).array()
            assertThrows(IOException::class.java) { XrealProtocol.read(bytes.inputStream()) }
        }
        assertThrows(IOException::class.java) { XrealProtocol.read(byteArrayOf(0x28).inputStream()) }
        assertThrows(IOException::class.java) { XrealProtocol.read(frame(0x2836, sensor()).dropLast(1).toByteArray().inputStream()) }
    }

    @Test fun onlyCompleteFiniteImuReportsAreAccepted() {
        assertNull(XrealProtocol.sample(XrealProtocol.Frame(0x2836, ByteArray(84))))
        assertNull(XrealProtocol.sample(XrealProtocol.Frame(0x272e, sensor())))
        for ((offset, value) in listOf(24 to 4, 28 to Float.NaN.toRawBits(), 40 to Float.POSITIVE_INFINITY.toRawBits())) {
            val bytes = sensor()
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putInt(offset, value)
            assertNull(XrealProtocol.sample(XrealProtocol.Frame(0x2836, bytes)))
        }
    }

    @Test fun commandAndTransactionMustBothMatchBeforeParsingAcknowledgement() {
        val body = ByteBuffer.allocate(6).putInt(7).put(byteArrayOf(0x22, 0)).array()
        val reply = XrealProtocol.Frame(0x271c, body)
        assertNull(XrealProtocol.response(reply, 0x271c, 8))
        assertNull(XrealProtocol.response(reply, 0x275f, 7))
        assertTrue(XrealProtocol.acknowledged(XrealProtocol.response(reply, 0x271c, 7)!!))
        assertFalse(XrealProtocol.acknowledged(byteArrayOf(0x22, 1, 0)))
        assertEquals(5, XrealProtocol.numeric(byteArrayOf(0x22, 2, 0x10, 5)))
        assertNull(XrealProtocol.numeric(byteArrayOf(0x22, 2, 8, 5)))
    }

    @Test fun getAndSetCommandsUseBigEndianHeaderAndProtobufBody() {
        assertArrayEquals(byteArrayOf(0x27, 0x5e, 0, 0, 0, 6, 0x80.toByte(), 0, 0, 1, 0x18, 0),
            XrealProtocol.request(XrealProtocol.GET_DISPLAY, 1))
        assertArrayEquals(byteArrayOf(0x27, 0x1c, 0, 0, 0, 8, 0x80.toByte(), 0, 0, 2, 0x1a, 2, 8, 9),
            XrealProtocol.request(XrealProtocol.SET_BRIGHTNESS, 2, 9))
    }

    @Test fun controlIgnoresUnsolicitedAndStaleRepliesAndRejectsFailure() {
        val output = ByteArrayOutputStream()
        val replies = frame(0x272e, ByteArray(8)) + response(0x275e, 99, byteArrayOf(0x22, 2, 0x10, 4)) +
            response(0x275e, 1, byteArrayOf(0x22, 2, 0x10, 2)) + response(0x271c, 2, byteArrayOf(0x22, 1, 1))
        val control = XrealControl(channels(replies.inputStream(), output))
        assertEquals(2, control.display())
        assertThrows(IOException::class.java) { control.set(0x271c, 5) }
        assertEquals(26, output.size())
    }

    @Test fun stereoOnlyControlSwitches3dWithoutDisplayModeCommands() {
        for (model in listOf(XrealModel.ONE_PRO, XrealModel.AURA)) {
            assertFalse(model.hardwareControls)
            assertFalse(model.hasSunblock)
            assertEquals(listOf(60), model.rates2d)
            assertFalse(model.supportsDisplayMode(9))
            assertFalse(model.supportsDisplayMode(3))
            val output = ByteArrayOutputStream()
            val replies = response(XrealProtocol.GET_INPUT, 1, byteArrayOf(0x22, 0)) +
                response(XrealProtocol.SET_INPUT, 2, byteArrayOf(0x22, 0)) +
                response(XrealProtocol.GET_INPUT, 3, byteArrayOf(0x22, 2, 0x10, 1))
            val control = XrealControl(channels(replies.inputStream(), output), model = model, settleDelayMs = 0)
            assertEquals(XrealModel.NATIVE_60HZ, control.display())
            assertEquals(5, control.changeDisplay(5))
            val written = output.toByteArray().inputStream()
            val commands = List(3) { XrealProtocol.read(written).command }
            assertEquals(listOf(XrealProtocol.GET_INPUT, XrealProtocol.SET_INPUT, XrealProtocol.GET_INPUT), commands)
            assertFalse(commands.any { it == XrealProtocol.GET_DISPLAY || it == XrealProtocol.SET_DISPLAY })
        }
    }

    @Test fun oneSetsTheStereoDisplayModeWhenTheInputCommandLeavesIn2d() {
        for (initial in listOf(2, 9)) {
            val output = ByteArrayOutputStream()
            val replies = response(XrealProtocol.SET_INPUT, 1, byteArrayOf(0x22, 0)) +
                response(XrealProtocol.GET_DISPLAY, 2, byteArrayOf(0x22, 2, 0x10, initial.toByte())) +
                response(XrealProtocol.SET_DISPLAY, 3, byteArrayOf(0x22, 0)) +
                response(XrealProtocol.GET_DISPLAY, 4, byteArrayOf(0x22, 0)) +
                response(XrealProtocol.GET_DISPLAY, 5, byteArrayOf(0x22, 2, 0x10, 5))
            val control = XrealControl(channels(replies.inputStream(), output), 0, XrealModel.ONE)
            assertEquals(5, control.changeDisplay(5))
            assertEquals(listOf(XrealProtocol.SET_INPUT, XrealProtocol.GET_DISPLAY, XrealProtocol.SET_DISPLAY,
                XrealProtocol.GET_DISPLAY, XrealProtocol.GET_DISPLAY), commands(output))
        }
    }

    @Test fun oneRetriesABusyWriteButDoesNotResendAnAcknowledgedWrite() {
        val busy = byteArrayOf(0x22, 3, 8, 0x89.toByte(), 0x27)
        val unchanged = byteArrayOf(0x22, 2, 0x10, 2)
        val output = ByteArrayOutputStream()
        val replies = response(XrealProtocol.SET_INPUT, 1, byteArrayOf(0x22, 0)) +
            response(XrealProtocol.GET_DISPLAY, 2, unchanged) +
            response(XrealProtocol.SET_DISPLAY, 3, busy) +
            response(XrealProtocol.GET_DISPLAY, 4, unchanged) +
            response(XrealProtocol.SET_DISPLAY, 5, byteArrayOf(0x22, 0)) +
            response(XrealProtocol.GET_DISPLAY, 6, unchanged) +
            response(XrealProtocol.GET_DISPLAY, 7, byteArrayOf(0x22, 2, 0x10, 5))
        assertEquals(5, XrealControl(channels(replies.inputStream(), output), 0, XrealModel.ONE).changeDisplay(5))
        assertEquals(2, commands(output).count { it == XrealProtocol.SET_DISPLAY })
    }

    @Test fun oneRejectsNonBusyDisplayErrors() {
        val replies = response(XrealProtocol.SET_INPUT, 1, byteArrayOf(0x22, 0)) +
            response(XrealProtocol.GET_DISPLAY, 2, byteArrayOf(0x22, 2, 0x10, 2)) +
            response(XrealProtocol.SET_DISPLAY, 3, byteArrayOf(0x22, 2, 8, 1))
        val error = assertThrows(IOException::class.java) {
            XrealControl(channels(replies.inputStream(), ByteArrayOutputStream()), 0, XrealModel.ONE).changeDisplay(5)
        }
        assertTrue(error.message!!.contains("275f"))
    }

    @Test fun oneBoundsAnUnconfirmedStereoSwitch() {
        val unchanged = ByteArrayOutputStream().apply {
            write(response(XrealProtocol.SET_INPUT, 1, byteArrayOf(0x22, 0)))
            write(response(XrealProtocol.GET_DISPLAY, 2, byteArrayOf(0x22, 2, 0x10, 2)))
            write(response(XrealProtocol.SET_DISPLAY, 3, byteArrayOf(0x22, 0)))
            repeat(39) { write(response(XrealProtocol.GET_DISPLAY, it + 4, byteArrayOf(0x22, 2, 0x10, 2))) }
        }
        assertThrows(IOException::class.java) {
            XrealControl(channels(unchanged.toByteArray().inputStream(), ByteArrayOutputStream()), 0,
                XrealModel.ONE).changeDisplay(5)
        }
    }

    @Test fun oneReturnsTo2dWithoutADisplayModeCommand() {
        val output = ByteArrayOutputStream()
        val replies = response(XrealProtocol.SET_INPUT, 1, byteArrayOf(0x22, 0)) +
            response(XrealProtocol.GET_DISPLAY, 2, byteArrayOf(0x22, 2, 0x10, 5)) +
            response(XrealProtocol.GET_DISPLAY, 3, byteArrayOf(0x22, 0)) +
            response(XrealProtocol.GET_DISPLAY, 4, byteArrayOf(0x22, 2, 0x10, 9))
        val control = XrealControl(channels(replies.inputStream(), output), 0, XrealModel.ONE)
        assertEquals(XrealModel.NATIVE_60HZ, control.changeDisplay(XrealModel.NATIVE_60HZ))
        assertEquals(listOf(XrealProtocol.SET_INPUT) + List(3) { XrealProtocol.GET_DISPLAY }, commands(output))
    }

    private fun commands(output: ByteArrayOutputStream): List<Int> {
        val written = output.toByteArray().inputStream()
        return buildList { while (written.available() > 0) add(XrealProtocol.read(written).command) }
    }

    @Test fun unrelatedResponsesCannotKeepControlWaitingForever() {
        val replies = ByteArrayOutputStream().apply { repeat(32) { write(frame(0x272e, ByteArray(8))) } }
        val control = XrealControl(channels(replies.toByteArray().inputStream(), ByteArrayOutputStream()))
        assertThrows(IOException::class.java) { control.display() }
    }

    @Test fun captured1sNativeDisplayResponsePreserves1200LineMode() {
        val reply = byteArrayOf(0x22, 2, 0x10, 0x1d)
        val control = XrealControl(channels(response(0x275e, 1, reply).inputStream(), ByteArrayOutputStream()))
        assertEquals(29, control.display())
        assertEquals(29, XrealModel.ONE_S.mode(60, false))
        assertEquals(29, XrealModel.AURA.mode(120, false))
        assertEquals(5, XrealModel.AURA.mode(60, true))
    }

    @Test fun stereoWaitsForEdidChangeWithoutSendingASecondModeCommandWhileBusy() {
        val output = ByteArrayOutputStream()
        val replies = response(0x2822, 1, byteArrayOf(0x22, 0)) +
            response(0x275e, 2, byteArrayOf(0x22, 2, 0x10, 29)) +
            response(0x275e, 3, byteArrayOf(0x22, 0)) +
            response(0x275e, 4, byteArrayOf(0x22, 2, 0x10, 5))
        assertEquals(5, XrealControl(channels(replies.inputStream(), output), 0).changeDisplay(5))
        val requests = output.toByteArray().inputStream()
        assertEquals(0x2822, XrealProtocol.read(requests).command)
        repeat(3) { assertEquals(0x275e, XrealProtocol.read(requests).command) }
        assertEquals(0, requests.available())
        assertFalse(XrealProtocol.acknowledged(byteArrayOf(0x22, 3, 8, 0x89.toByte(), 0x27)))
    }

    @Test fun stereoCanReturnToNative1200LinesAndAnUnfinishedTransitionIsBounded() {
        val replies = response(0x2822, 1, byteArrayOf(0x22, 0)) +
            response(0x275e, 2, byteArrayOf(0x22, 0)) +
            response(0x275e, 3, byteArrayOf(0x22, 2, 0x10, 29))
        assertEquals(29, XrealControl(channels(replies.inputStream(), ByteArrayOutputStream()), 0).changeDisplay(29))
        val stalled = ByteArrayOutputStream().apply {
            write(response(0x2822, 1, byteArrayOf(0x22, 0)))
            repeat(40) { write(response(0x275e, it + 2, byteArrayOf(0x22, 0))) }
        }
        val control = XrealControl(channels(stalled.toByteArray().inputStream(), ByteArrayOutputStream()), 0)
        assertThrows(IOException::class.java) { control.changeDisplay(5) }
    }

    @Test fun proPlusKeeps1080pModesSeparateFrom1sNative1200p() {
        val pro = XrealModel.ONE_PRO_PLUS
        assertEquals(9, pro.mode(60, false))
        assertEquals(3, pro.mode(90, false))
        assertEquals(4, pro.mode(120, false))
        assertEquals(5, pro.mode(120, true))
        assertFalse(pro.sbs90)
        assertEquals(listOf(60, 90, 120), pro.rates2d)
        assertEquals(57f, pro.diagonalFovDeg, 0f)
        assertEquals(29, XrealModel.ONE_S.mode(60, false))
        assertEquals(52f, XrealModel.ONE_S.diagonalFovDeg, 0f)
    }

    @Test fun proPlusRejects1sOnlyDisplayResponsesAndCommands() {
        for (mode in listOf(2, 29)) {
            val response = response(XrealProtocol.GET_DISPLAY, 1, byteArrayOf(0x22, 2, 0x10, mode.toByte()))
            val output = ByteArrayOutputStream()
            val control = XrealControl(channels(response.inputStream(), output), model = XrealModel.ONE_PRO_PLUS)
            assertThrows(IOException::class.java) { control.display() }
            output.reset()
            assertThrows(IllegalArgumentException::class.java) { control.changeDisplay(mode) }
            assertEquals(0, output.size())
        }
    }

    @Test fun proPlusCanReturnFromStereoToIts1080p60HzMode() {
        val output = ByteArrayOutputStream()
        val replies = response(XrealProtocol.SET_INPUT, 1, byteArrayOf(0x22, 0)) +
            response(XrealProtocol.GET_DISPLAY, 2, byteArrayOf(0x22, 0)) +
            response(XrealProtocol.GET_DISPLAY, 3, byteArrayOf(0x22, 2, 0x10, 9))
        val control = XrealControl(channels(replies.inputStream(), output), 0, XrealModel.ONE_PRO_PLUS)
        assertEquals(9, control.changeDisplay(XrealModel.ONE_PRO_PLUS.mode(60, false)))
        val requests = output.toByteArray().inputStream()
        assertEquals(XrealProtocol.SET_INPUT, XrealProtocol.read(requests).command)
        repeat(2) { assertEquals(XrealProtocol.GET_DISPLAY, XrealProtocol.read(requests).command) }
        assertEquals(0, requests.available())
    }

    companion object {
        fun sensor(time: Long = 123456789L): ByteArray = ByteBuffer.allocate(128).order(ByteOrder.LITTLE_ENDIAN)
            .putLong(8, time).putInt(24, 11).putFloat(32, 0.5f).putFloat(44, 9.81f).array()
        fun frame(command: Int, body: ByteArray): ByteArray = ByteBuffer.allocate(6 + body.size)
            .putShort(command.toShort()).putInt(body.size).put(body).array()
        fun response(command: Int, transaction: Int, body: ByteArray) = frame(command,
            ByteBuffer.allocate(4 + body.size).putInt(transaction).put(body).array())
        internal fun channels(input: InputStream, output: ByteArrayOutputStream) = object : XrealChannels {
            override val controlInput = input
            override val controlOutput = output
            override val reports = ByteArrayInputStream(ByteArray(0))
            override fun close() = Unit
        }
    }
}
