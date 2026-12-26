package com.droiddeck.launcher.input

import android.hardware.usb.UsbConstants
import android.os.Handler
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.util.ReflectionHelpers
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, shadows = [SteamControllerUsbTest.Writer::class])
class SteamControllerUsbTest {
    private val keys = ArrayList<Pair<Int, Boolean>>()
    private val router = InputRouter(object : InputOutput {
        override fun key(code: Int, down: Boolean) { keys += code to down }
        override fun button(code: Int, down: Boolean) {}
        override fun pointer(dx: Float, dy: Float) {}
        override fun scroll(steps: Int) {}
        override fun command(command: InputCommand) {}
        override fun requestMotion() {}
    })
    private var usb: SteamControllerUsb? = null
    private var handler: Handler? = null

    @Before fun setUp() {
        Writer.reset()
        keys.clear()
        PadBridge.setIgnoreTriton(false)
        router.setProfile(InputProfile.defaults(InputProfile.GAME)
            .withBinding(InputRole.PHYSICAL, InputControl.A, InputAction.Keys(listOf(57))))
    }

    @After fun tearDown() {
        usb?.stop()
        shadowOf(RuntimeEnvironment.getApplication().mainLooper).idle()
        handler?.looper?.let { looper ->
            runCatching { shadowOf(looper).idle() }
            looper.quit()
        }
        PadBridge.setIgnoreTriton(false)
    }

    @Test fun recognizesSupportedValveUsbIds() {
        assertTrue(SteamControllerUsb.isSupportedUsbIds(0x28DE, 0x1302))
        assertTrue(SteamControllerUsb.isSupportedUsbIds(0x28DE, 0x1304))
        assertTrue(SteamControllerUsb.isSupportedUsbIds(0x28DE, 0x1305))
        assertFalse(SteamControllerUsb.isSupportedUsbIds(0x28DE, 0x1303))
        assertFalse(SteamControllerUsb.isSupportedUsbIds(0x28DE, 0x1142))
        assertFalse(SteamControllerUsb.isSupportedUsbIds(0x045E, 0x1304))
    }

    @Test fun filtersProteusDongleAndWiredInterfaces() {
        assertFalse(SteamControllerUsb.isControllerInterface(0x1304, 0, UsbConstants.USB_CLASS_HID))
        assertFalse(SteamControllerUsb.isControllerInterface(0x1304, 1, UsbConstants.USB_CLASS_HID))
        for (iface in 2..5) {
            assertTrue(SteamControllerUsb.isControllerInterface(0x1304, iface, UsbConstants.USB_CLASS_HID))
            assertTrue(SteamControllerUsb.isControllerInterface(0x1305, iface, UsbConstants.USB_CLASS_HID))
            assertFalse(SteamControllerUsb.isControllerInterface(0x1304, iface, UsbConstants.USB_CLASS_VENDOR_SPEC))
        }
        assertFalse(SteamControllerUsb.isControllerInterface(0x1304, 6, UsbConstants.USB_CLASS_HID))
        assertTrue(SteamControllerUsb.isControllerInterface(0x1302, 0, UsbConstants.USB_CLASS_HID))
        assertFalse(SteamControllerUsb.isControllerInterface(0x1302, 0, UsbConstants.USB_CLASS_CDC_DATA))
    }

    @Test fun parsesFullBleTimestampBatteryWirelessAndIgnoresLizardPackets() {
        val full = ByteArray(54).apply {
            this[0] = 0x42
            this[1] = 0x07
            this[2] = 0x01
            this[45] = 0x5A
            this[53] = 0x7F
        }
        val parsedFull = SteamControllerUsb.parseInputPacket(full, full.size) as SteamControllerUsb.ParsedPacket.State
        assertEquals(0x45, parsedFull.reportId)
        assertEquals(45, parsedFull.payload.size)
        assertEquals(0x07.toByte(), parsedFull.payload[0])
        assertEquals(0x01.toByte(), parsedFull.payload[1])
        assertEquals(0x5A.toByte(), parsedFull.payload[44])

        val ble = ByteArray(46).apply { this[0] = 0x45; this[1] = 0x09 }
        val parsedBle = SteamControllerUsb.parseInputPacket(ble, ble.size) as SteamControllerUsb.ParsedPacket.State
        assertEquals(0x45, parsedBle.reportId)
        assertEquals(0x09.toByte(), parsedBle.payload[0])

        val ts = ByteArray(46).apply { this[0] = 0x47; this[1] = 0x11 }
        val parsedTs = SteamControllerUsb.parseInputPacket(ts, ts.size) as SteamControllerUsb.ParsedPacket.State
        assertEquals(0x47, parsedTs.reportId)
        assertEquals(0x11.toByte(), parsedTs.payload[0])

        val battery = ByteArray(15).apply {
            this[0] = 0x43
            this[1] = 1
            this[2] = 84
            this[3] = 0x88.toByte()
            this[4] = 0x0F // 3976 mV
        }
        val parsedBattery = SteamControllerUsb.parseInputPacket(battery, battery.size) as SteamControllerUsb.ParsedPacket.Battery
        assertEquals(84, parsedBattery.percent)
        assertEquals(3976, parsedBattery.voltageMv)

        val connect = SteamControllerUsb.parseInputPacket(byteArrayOf(0x79, 2), 2) as SteamControllerUsb.ParsedPacket.Wireless
        assertTrue(connect.connected)
        val disconnect = SteamControllerUsb.parseInputPacket(byteArrayOf(0x46, 1), 2) as SteamControllerUsb.ParsedPacket.Wireless
        assertFalse(disconnect.connected)

        assertNull(SteamControllerUsb.parseInputPacket(byteArrayOf(0x40, 1, 2, 3), 4))
        assertNull(SteamControllerUsb.parseInputPacket(ByteArray(40).apply { this[0] = 0x42 }, 40))
    }

    @Test fun buildsLizardOffAndNormalizesFeatureReports() {
        val lizardOff = SteamControllerUsb.buildLizardOffPacket()
        assertEquals(64, lizardOff.size)
        assertEquals(0x01.toByte(), lizardOff[0])
        assertEquals(0x87.toByte(), lizardOff[1])
        assertEquals(0x03.toByte(), lizardOff[2])
        assertEquals(0x09.toByte(), lizardOff[3])
        assertEquals(0x00.toByte(), lizardOff[4])
        assertEquals(0x00.toByte(), lizardOff[5])

        val fromZero = SteamControllerUsb.buildFeaturePacket(byteArrayOf(0x00, 0x83.toByte(), 0x00))
        assertEquals(64, fromZero.size)
        assertEquals(0x01.toByte(), fromZero[0])
        assertEquals(0x83.toByte(), fromZero[1])

        val fromDongle = SteamControllerUsb.buildFeaturePacket(byteArrayOf(0x02, 0xB4.toByte()))
        assertEquals(0x02.toByte(), fromDongle[0])
        assertEquals(0xB4.toByte(), fromDongle[1])
    }

    @Test fun retriesFeatureReadAcrossEpipeAndStaleCommand() {
        val transport = FakeTransport(productId = 0x1304, slots = listOf(2))
        var attempts = 0
        var now = 1_000L
        transport.featureReplyProvider = { _, reportId ->
            assertEquals(0x01, reportId)
            when (attempts++) {
                0, 1 -> null
                2 -> ByteArray(64).apply { this[0] = 0x01; this[1] = 0x87.toByte(); this[2] = 0x03 }
                else -> ByteArray(64).apply { this[0] = 0x01; this[1] = 0x83.toByte(); this[2] = 0x05; this[3] = 0x01 }
            }
        }
        val reply = SteamControllerUsb.readFeatureWithRetries(
            transport,
            2,
            0x83,
            nowMs = { now },
            sleep = { now += it },
        )
        assertNotNull(reply)
        assertEquals(0x83, reply!![1].toInt() and 0xFF)
        assertEquals(4, attempts)
    }

    @Test fun featureReadRejectsMismatchedCommandAndRespectsGuestBudget() {
        val transport = FakeTransport(productId = 0x1304, slots = listOf(2))
        var now = 5_000L
        val timeouts = mutableListOf<Int>()
        transport.featureReplyProvider = { _, _ ->
            ByteArray(64).apply { this[0] = 0x01; this[1] = 0x87.toByte(); this[2] = 0x03 }
        }
        transport.onGetFeatureTimeout = { timeoutMs ->
            timeouts += timeoutMs
            now += 200L
        }
        val reply = SteamControllerUsb.readFeatureWithRetries(
            transport,
            2,
            0x83,
            budgetMs = 500L,
            nowMs = { now },
            sleep = { now += it },
        )
        assertNull(reply)
        assertEquals(listOf(250, 250, 70), timeouts)
    }

    @Test fun startCreatesNoWorkerThreadWhenNoUsbDeviceAttached() {
        val controller = SteamControllerUsb(RuntimeEnvironment.getApplication(), router, routeActive = { true })
        usb = controller
        controller.start()
        shadowOf(RuntimeEnvironment.getApplication().mainLooper).idle()
        assertNull(ReflectionHelpers.getField<Any?>(controller, "thread"))
        assertNull(ReflectionHelpers.getField<Any?>(controller, "handler"))
    }

    @Test fun puckSessionConnectsActiveSlotBridgesInputFeaturesHapticsAndSwitchesOnReconnect() {
        val transport = FakeTransport(productId = 0x1304, slots = listOf(2, 3, 4, 5))
        transport.dongleConnectedSlots.add(3)
        transport.featureReplyProvider = { slotId, reportId ->
            if (reportId == 0x02) {
                ByteArray(64).apply {
                    this[0] = 0x02
                    this[1] = 0xB4.toByte()
                    this[2] = 0x01
                    this[3] = if (slotId in transport.dongleConnectedSlots) 2 else 1
                }
            } else {
                ByteArray(64).apply {
                    this[0] = 0x01
                    this[1] = 0x83.toByte()
                    this[2] = 0x05
                    this[3] = 0x01
                }
            }
        }

        val controller = SteamControllerUsb(RuntimeEnvironment.getApplication(), router, routeActive = { true })
        usb = controller
        controller.start()
        shadowOf(RuntimeEnvironment.getApplication().mainLooper).idle()
        handler = ReflectionHelpers.callInstanceMethod(controller, "ensureWorker")
        shadowOf(handler!!.looper).pause()
        controller.openTransport(transport)

        assertTrue(SteamControllerUsb.connected)
        assertTrue(Writer.connections.last())
        assertTrue(transport.sentFeatures.any { (slot, pkt) ->
            slot == 3 && pkt[0] == 0x01.toByte() && pkt[1] == 0x87.toByte() && pkt[3] == 0x09.toByte()
        })

        // Deliver a 54-byte 0x42 input packet on slot 3 with A pressed, and one on inactive slot 2.
        val inactive = ByteArray(54).apply { this[0] = 0x42; this[2] = 0x02 }
        val active = ByteArray(54).apply { this[0] = 0x42; this[1] = 0x12; this[2] = 0x01 }
        ReflectionHelpers.callInstanceMethod<Unit>(
            controller,
            "onPacket",
            ReflectionHelpers.ClassParameter.from(
                Class.forName("com.droiddeck.launcher.input.SteamControllerUsb\$DeviceSession"),
                ReflectionHelpers.getField<Any>(controller, "activeSession"),
            ),
            ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, 2),
            ReflectionHelpers.ClassParameter.from(ByteArray::class.java, inactive),
            ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, inactive.size),
        )
        assertTrue(keys.isEmpty())
        ReflectionHelpers.callInstanceMethod<Unit>(
            controller,
            "onPacket",
            ReflectionHelpers.ClassParameter.from(
                Class.forName("com.droiddeck.launcher.input.SteamControllerUsb\$DeviceSession"),
                ReflectionHelpers.getField<Any>(controller, "activeSession"),
            ),
            ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, 3),
            ReflectionHelpers.ClassParameter.from(ByteArray::class.java, active),
            ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, active.size),
        )
        assertEquals(listOf(57 to true), keys)
        assertEquals(0x45, Writer.reportIds.last())
        assertEquals(45, Writer.reports.last().size)
        assertEquals(0x12.toByte(), Writer.reports.last()[0])

        // Bridge SET_FEATURE + GET_FEATURE and haptic output report from Steam to slot 3.
        val outputs = ArrayDeque<ByteArray>().apply {
            add(outputEnvelope(seq = 2L, feature = true, payload = byteArrayOf(0x01, 0x83.toByte(), 0x00)))
            add(outputEnvelope(seq = 4L, feature = false, payload = byteArrayOf(0x80.toByte(), 0, 0, 0, 1, 2, 0, 3, 4, 0)))
        }
        Writer.tritonOutputProvider = { lastSeq ->
            val next = outputs.firstOrNull()
            if (next != null && ByteBuffer.wrap(next, 0, 8).order(ByteOrder.LITTLE_ENDIAN).long > lastSeq) outputs.removeFirst() else null
        }
        Writer.featureRequest = 7L
        shadowOf(handler!!.looper).idleFor(Duration.ofMillis(10))

        assertTrue(transport.sentFeatures.any { (slot, pkt) -> slot == 3 && pkt[1] == 0x83.toByte() })
        assertEquals(1, transport.sentOutputs.size)
        assertEquals(3, transport.sentOutputs[0].first)
        assertEquals(0x80.toByte(), transport.sentOutputs[0].second[0])
        assertEquals(10, transport.sentOutputs[0].second.size)
        assertEquals(1, Writer.featureReplies.size)
        assertEquals(7L, Writer.featureReplies[0].first)
        assertEquals(0x83.toByte(), Writer.featureReplies[0].second!![1])

        // Wireless disconnect on slot 3 releases keys and drops connection; slot 4 connect brings it back.
        val sessionObj = ReflectionHelpers.getField<Any>(controller, "activeSession")
        ReflectionHelpers.callInstanceMethod<Unit>(
            controller,
            "onPacket",
            ReflectionHelpers.ClassParameter.from(
                Class.forName("com.droiddeck.launcher.input.SteamControllerUsb\$DeviceSession"),
                sessionObj,
            ),
            ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, 3),
            ReflectionHelpers.ClassParameter.from(ByteArray::class.java, byteArrayOf(0x79, 1)),
            ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, 2),
        )
        shadowOf(handler!!.looper).idle()
        assertFalse(SteamControllerUsb.connected)
        assertFalse(Writer.connections.last())
        assertEquals(listOf(57 to true, 57 to false), keys)

        ReflectionHelpers.callInstanceMethod<Unit>(
            controller,
            "onPacket",
            ReflectionHelpers.ClassParameter.from(
                Class.forName("com.droiddeck.launcher.input.SteamControllerUsb\$DeviceSession"),
                sessionObj,
            ),
            ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, 4),
            ReflectionHelpers.ClassParameter.from(ByteArray::class.java, byteArrayOf(0x79, 2)),
            ReflectionHelpers.ClassParameter.from(Int::class.javaPrimitiveType, 2),
        )
        shadowOf(handler!!.looper).idle()
        assertTrue(SteamControllerUsb.connected)
        assertTrue(Writer.connections.last())
        assertTrue(transport.sentFeatures.any { (slot, pkt) ->
            slot == 4 && pkt[0] == 0x01.toByte() && pkt[1] == 0x87.toByte() && pkt[3] == 0x09.toByte()
        })
    }

    @Test fun tritonSlotPrefersUsbOverBleAndDoesNotClobberOnBleRelease() {
        val bleOwner = Any()
        val usbOwner = Any()
        assertTrue(TritonSlot.acquire(bleOwner, TritonSlot.Transport.BLE))
        assertTrue(TritonSlot.isOwnedBy(bleOwner))
        assertTrue(TritonSlot.acquire(usbOwner, TritonSlot.Transport.USB))
        assertTrue(TritonSlot.isOwnedBy(usbOwner))
        assertFalse(TritonSlot.isOwnedBy(bleOwner))
        assertFalse(TritonSlot.release(bleOwner))
        assertTrue(TritonSlot.connected)
        assertFalse(TritonSlot.acquire(bleOwner, TritonSlot.Transport.BLE))
        assertTrue(TritonSlot.release(usbOwner))
        assertFalse(TritonSlot.connected)
        assertTrue(TritonSlot.acquire(bleOwner, TritonSlot.Transport.BLE))
        assertTrue(TritonSlot.release(bleOwner))
    }

    private fun outputEnvelope(seq: Long, feature: Boolean, payload: ByteArray): ByteArray =
        ByteArray(9 + payload.size).also { out ->
            ByteBuffer.wrap(out, 0, 8).order(ByteOrder.LITTLE_ENDIAN).putLong(seq)
            out[8] = if (feature) 1 else 0
            System.arraycopy(payload, 0, out, 9, payload.size)
        }

    private class FakeTransport(
        override val productId: Int,
        private val slots: List<Int>,
    ) : SteamControllerUsb.UsbTransport {
        override val deviceName: String = "/dev/bus/usb/001/002"
        override val vendorId: Int = SteamControllerUsb.VALVE_VENDOR_ID
        override val isDongle: Boolean = SteamControllerUsb.isProteusDongle(productId)
        override val slotIds: List<Int> = slots

        val dongleConnectedSlots = mutableSetOf<Int>()
        val sentFeatures = CopyOnWriteArrayList<Pair<Int, ByteArray>>()
        val sentOutputs = CopyOnWriteArrayList<Pair<Int, ByteArray>>()
        var featureReplyProvider: ((Int, Int) -> ByteArray?)? = null
        var onGetFeatureTimeout: ((Int) -> Unit)? = null
        private val queues = slots.associateWith { LinkedBlockingQueue<ByteArray>() }
        @Volatile var closed = false

        override fun claimAll(): List<Int> = slots

        override fun readInput(slotId: Int, buffer: ByteArray, timeoutMs: Int): Int {
            if (closed) return -1
            val pkt = queues[slotId]?.poll(timeoutMs.toLong(), TimeUnit.MILLISECONDS) ?: return 0
            val len = minOf(pkt.size, buffer.size)
            System.arraycopy(pkt, 0, buffer, 0, len)
            return len
        }

        override fun writeOutput(slotId: Int, report: ByteArray, timeoutMs: Int): Int {
            sentOutputs.add(slotId to report.copyOf())
            return report.size
        }

        override fun sendFeature(slotId: Int, report: ByteArray, timeoutMs: Int): Int {
            sentFeatures.add(slotId to report.copyOf())
            return report.size
        }

        override fun getFeature(slotId: Int, reportId: Int, buffer: ByteArray, timeoutMs: Int): Int {
            onGetFeatureTimeout?.invoke(timeoutMs)
            val reply = featureReplyProvider?.invoke(slotId, reportId) ?: return -1
            val len = minOf(reply.size, buffer.size)
            System.arraycopy(reply, 0, buffer, 0, len)
            return len
        }

        override fun close() {
            closed = true
        }
    }

    @Implements(FakeInputWriter::class)
    class Writer {
        companion object {
            val reports = CopyOnWriteArrayList<ByteArray>()
            val reportIds = CopyOnWriteArrayList<Int>()
            val connections = CopyOnWriteArrayList<Boolean>()
            val featureReplies = CopyOnWriteArrayList<Pair<Long, ByteArray?>>()
            var featureRequest = 0L
            var tritonOutputProvider: ((Long) -> ByteArray?)? = null

            fun reset() {
                reports.clear()
                reportIds.clear()
                connections.clear()
                featureReplies.clear()
                featureRequest = 0L
                tritonOutputProvider = null
            }

            @JvmStatic @Implementation fun writeTritonState(slot: Int, reportId: Int, report: ByteArray) {
                reportIds += reportId
                reports += report.copyOf()
            }
            @JvmStatic @Implementation fun setTritonConnected(slot: Int, connected: Boolean) { connections += connected }
            @JvmStatic @Implementation fun writeTritonFeatureReply(slot: Int, request: Long, report: ByteArray?) {
                featureReplies += request to report?.copyOf()
            }
            @JvmStatic @Implementation fun readTritonFeatureRequest(slot: Int): Long = featureRequest
            @JvmStatic @Implementation fun readTritonOutput(slot: Int, lastSequence: Long): ByteArray? =
                tritonOutputProvider?.invoke(lastSequence)
        }
    }
}
