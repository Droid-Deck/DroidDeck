package com.droiddeck.launcher.input

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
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
import org.robolectric.shadows.ShadowBluetoothGatt
import java.time.Duration
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, shadows = [SteamControllerBleTest.Writer::class])
class SteamControllerBleTest {
    private val keys = ArrayList<Pair<Int, Boolean>>()
    private val router = InputRouter(object : InputOutput {
        override fun key(code: Int, down: Boolean) { keys += code to down }
        override fun button(code: Int, down: Boolean) {}
        override fun pointer(dx: Float, dy: Float) {}
        override fun scroll(steps: Int) {}
        override fun command(command: InputCommand) {}
        override fun requestMotion() {}
    })
    private lateinit var controller: SteamControllerBle
    private lateinit var handler: Handler

    @Before fun setUp() {
        Writer.reports.clear()
        Writer.connections.clear()
        Writer.features = 0
        router.setProfile(InputProfile.defaults(InputProfile.GAME)
            .withBinding(InputRole.PHYSICAL, InputControl.A, InputAction.Keys(listOf(57))))
        controller = SteamControllerBle(RuntimeEnvironment.getApplication(), router)
        handler = ReflectionHelpers.getField(controller, "handler")
        shadowOf(handler.looper).pause()
        controller.start()
    }

    /** Runs what stop() posted unless stop() already quit the looper, then quits it. */
    private fun drain(looper: android.os.Looper) {
        runCatching { shadowOf(looper).idle() }
        looper.quit()
    }

    @After fun close() {
        controller.stop()
        // The stop posts a disconnect; run it now, while Robolectric's environment still exists.
        drain(handler.looper)
    }

    @Test fun tritonRumbleUsesTwoLittleEndianMotorSpeeds() {
        assertArrayEquals(byteArrayOf(0x80.toByte(), 0, 0, 0, 0x34, 0x12, 0, 0xcd.toByte(), 0xab.toByte(), 0),
            SteamControllerBle.rumblePacket(0x1234, 0xabcd))
    }

    @Test fun fallbackRespectsNativeSubmissionAndEffectExpiry() {
        assertFalse(SteamControllerBle.fallbackRumbleAllowed(168, 300, 140, 160))
        assertTrue(SteamControllerBle.fallbackRumbleAllowed(210, 300, 140, 160))
        assertFalse(SteamControllerBle.fallbackRumbleAllowed(300, 300, 140, 160))
        assertFalse(SteamControllerBle.fallbackRumbleAllowed(210, 0, 140, 160))
        assertFalse(SteamControllerBle.OutputKind.FALLBACK_RUMBLE.retry)
        assertTrue(SteamControllerBle.OutputKind.NATIVE_RUMBLE.retry)
        assertTrue(SteamControllerBle.OutputKind.OTHER.retry)
    }

    @Test fun stopReleasesAndDetachesInputBeforeQueuedCallbacksCanPublish() {
        state(ByteArray(45).apply { this[1] = 1 })
        assertEquals(listOf(57 to true), keys)
        handler.post { state(ByteArray(45).apply { this[1] = 1 }) }
        controller.stop()
        assertEquals(listOf(57 to true, 57 to false), keys)
        assertNull(ReflectionHelpers.getField<Any?>(controller, "routedInput"))
        assertTrue(Writer.reports.last().all { it == 0.toByte() })
        val reports = Writer.reports.size
        val connections = Writer.connections.toList()
        shadowOf(handler.looper).idle()
        state(ByteArray(45))
        state(ByteArray(45).apply { this[1] = 1 })
        ReflectionHelpers.callInstanceMethod<Unit>(controller, "release")
        ReflectionHelpers.setField(controller, "featureRead", 7L)
        ReflectionHelpers.callInstanceMethod<Unit>(controller, "onFeatureRead", ReflectionHelpers.ClassParameter.from(ByteArray::class.java, ByteArray(2)))
        controller.stop()
        assertEquals(reports, Writer.reports.size)
        assertEquals(connections, Writer.connections)
        assertEquals(0, Writer.features)
        assertEquals(listOf(57 to true, 57 to false), keys)
    }

    @Test fun deniedBluetoothSkipsServiceLookupsAndRecoversAfterGrant() {
        val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            var allowed = false
            var lookups = 0
            override fun checkSelfPermission(permission: String): Int =
                if (permission != android.Manifest.permission.BLUETOOTH_CONNECT) super.checkSelfPermission(permission)
                else if (allowed) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED

            override fun getSystemService(name: String): Any? {
                if (name != Context.BLUETOOTH_SERVICE) return super.getSystemService(name)
                lookups++
                return null
            }
        }
        val retrying = SteamControllerBle(context)
        val looper = ReflectionHelpers.getField<Handler>(retrying, "handler").looper
        val clock = shadowOf(looper)
        clock.pause()
        try {
            assertFalse(SteamControllerBle.hasPairedController(context))
            retrying.start()
            clock.idle()
            clock.idleFor(Duration.ofSeconds(10))
            assertEquals(0, context.lookups)
            context.allowed = true
            clock.idleFor(Duration.ofSeconds(5))
            assertEquals(1, context.lookups)
            assertFalse(SteamControllerBle.hasPairedController(context))
            assertEquals(2, context.lookups)
        } finally {
            retrying.stop()
            drain(looper)
        }
    }

    @Test fun stoppingBeforeQueuedStartPreservesAnotherSourcesHeldKey() {
        val other = router.channel(InputRole.PRIMARY, InputControl.B, InputAction.Keys(listOf(57)))
        other.update(1f)
        state(ByteArray(45).apply { this[1] = 1 })
        controller.start()
        controller.stop()
        shadowOf(handler.looper).idle()
        assertFalse(ReflectionHelpers.getField<Boolean>(controller, "running"))
        assertEquals(listOf(57 to true), keys)
        other.close()
        assertEquals(listOf(57 to true, 57 to false), keys)
    }

    @Test fun staleControllerCannotClearOrPublishIntoItsReplacementsSlot() {
        state(ByteArray(45).apply { this[1] = 1 })
        assertEquals(listOf(57 to true), keys)
        val replacement = SteamControllerBle(RuntimeEnvironment.getApplication())
        val replacementHandler = ReflectionHelpers.getField<Handler>(replacement, "handler")
        shadowOf(replacementHandler.looper).pause()
        try {
            replacement.start()
            subscribe(replacement)
            val report = ByteArray(45).apply { this[1] = 2 }
            state(report, replacement)
            val reports = Writer.reports.size
            val connections = Writer.connections.toList()
            controller.start()
            shadowOf(handler.looper).idle()
            subscribe(controller)
            state(ByteArray(45))
            ReflectionHelpers.setField(controller, "featureRead", 7L)
            ReflectionHelpers.callInstanceMethod<Unit>(controller, "onFeatureRead",
                ReflectionHelpers.ClassParameter.from(ByteArray::class.java, ByteArray(2)))
            ReflectionHelpers.callInstanceMethod<Unit>(controller, "disconnect",
                ReflectionHelpers.ClassParameter.from(String::class.java, "old link lost"))
            controller.stop()
            shadowOf(handler.looper).idle()
            assertTrue(SteamControllerBle.connected)
            assertEquals(connections, Writer.connections)
            assertEquals(reports, Writer.reports.size)
            assertArrayEquals(report, Writer.reports.last())
            assertEquals(0, Writer.features)
            assertEquals(listOf(57 to true, 57 to false), keys)
            assertNull(ReflectionHelpers.getField<Any?>(controller, "routedInput"))
            replacement.stop()
            assertFalse(SteamControllerBle.connected)
            assertFalse(Writer.connections.last())
            assertTrue(Writer.reports.last().all { it == 0.toByte() })
        } finally {
            replacement.stop()
            drain(replacementHandler.looper)
        }
    }

    @Test fun stoppingAnUnstartedControllerPreservesTheActiveSlot() {
        subscribe(controller)
        val unused = SteamControllerBle(RuntimeEnvironment.getApplication())
        try {
            val reports = Writer.reports.size
            val connections = Writer.connections.toList()
            unused.stop()
            assertTrue(SteamControllerBle.connected)
            assertEquals(connections, Writer.connections)
            assertEquals(reports, Writer.reports.size)
        } finally {
            unused.stop()
            drain(ReflectionHelpers.getField<Handler>(unused, "handler").looper)
        }
    }

    private fun subscribe(target: SteamControllerBle) {
        val device = BluetoothAdapter.getDefaultAdapter().getRemoteDevice("00:11:22:33:44:55")
        val gatt = ShadowBluetoothGatt.newInstance(device)
        val input = UUID.fromString("100F6C7A-1735-4313-B402-38567131E5F3")
        val characteristic = BluetoothGattCharacteristic(input, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
        val descriptor = BluetoothGattDescriptor(UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"), 0)
        characteristic.addDescriptor(descriptor)
        ReflectionHelpers.setField(target, "gatt", gatt)
        ReflectionHelpers.setField(target, "input", input)
        ReflectionHelpers.setField(target, "reportId", 0x45)
        ReflectionHelpers.getField<BluetoothGattCallback>(target, "callback")
            .onDescriptorWrite(gatt, descriptor, BluetoothGatt.GATT_SUCCESS)
    }

    private fun state(bytes: ByteArray, target: SteamControllerBle = controller) = ReflectionHelpers.callInstanceMethod<Unit>(target, "onState",
        ReflectionHelpers.ClassParameter.from(ByteArray::class.java, bytes))

    @Implements(FakeInputWriter::class)
    class Writer {
        companion object {
            val reports = ArrayList<ByteArray>()
            val connections = ArrayList<Boolean>()
            var features = 0
            @JvmStatic @Implementation fun writeTritonState(slot: Int, reportId: Int, report: ByteArray) { reports += report.copyOf() }
            @JvmStatic @Implementation fun setTritonConnected(slot: Int, connected: Boolean) { connections += connected }
            @JvmStatic @Implementation fun writeTritonFeatureReply(slot: Int, request: Long, report: ByteArray?) { features++ }
        }
    }
}
