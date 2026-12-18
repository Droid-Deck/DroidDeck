package com.droiddeck.launcher.input

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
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
import org.robolectric.shadows.ShadowBluetoothAdapter
import org.robolectric.shadows.ShadowBluetoothGatt
import org.robolectric.util.ReflectionHelpers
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

    @Test fun withoutBluetoothConnectPermissionPollingPausesUntilPermissionIsGranted() {
        val app = RuntimeEnvironment.getApplication()
        val adapter = BluetoothAdapter.getDefaultAdapter()
        shadowOf(adapter).setEnabled(true)
        shadowOf(app).denyPermissions(Manifest.permission.BLUETOOTH_CONNECT)

        assertFalse(SteamControllerBle.hasPairedController(app))
        shadowOf(handler.looper).idle()
        assertTrue(ReflectionHelpers.getField<Boolean>(controller, "awaitingPermission"))
        assertFalse(handler.hasMessages(0))

        // Still denied: retryIfPermitted rechecks on the handler thread and stays paused.
        controller.retryIfPermitted()
        shadowOf(handler.looper).idle()
        assertTrue(ReflectionHelpers.getField<Boolean>(controller, "awaitingPermission"))
        assertFalse(handler.hasMessages(0))

        // Once granted, retryIfPermitted resumes lookup and normal retry polling.
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        controller.retryIfPermitted()
        shadowOf(handler.looper).idle()
        assertFalse(ReflectionHelpers.getField<Boolean>(controller, "awaitingPermission"))
        assertTrue(handler.hasMessages(0))
    }

    @Test fun retryIfPermittedBeforeAwaitingPermissionIsSetStillResumesAfterGrant() {
        val app = RuntimeEnvironment.getApplication()
        val adapter = BluetoothAdapter.getDefaultAdapter()
        shadowOf(adapter).setEnabled(true)
        shadowOf(app).denyPermissions(Manifest.permission.BLUETOOTH_CONNECT)

        // Grant and resume before connect() has set awaitingPermission on the handler thread.
        assertFalse(ReflectionHelpers.getField<Boolean>(controller, "awaitingPermission"))
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        controller.retryIfPermitted()
        shadowOf(handler.looper).idle()
        assertFalse(ReflectionHelpers.getField<Boolean>(controller, "awaitingPermission"))
        assertTrue(handler.hasMessages(0))
    }

    @Test fun suspendedSessionDoesNotScheduleRetriesWhenPermissionIsDenied() {
        val app = RuntimeEnvironment.getApplication()
        val adapter = BluetoothAdapter.getDefaultAdapter()
        shadowOf(adapter).setEnabled(true)
        shadowOf(app).denyPermissions(Manifest.permission.BLUETOOTH_CONNECT)

        val prevSuspended = com.droiddeck.launcher.session.SessionState.suspended
        com.droiddeck.launcher.session.SessionState.suspended = true
        try {
            shadowOf(handler.looper).idle()
            assertTrue(ReflectionHelpers.getField<Boolean>(controller, "awaitingPermission"))
            assertFalse(handler.hasMessages(0))

            controller.retryIfPermitted()
            shadowOf(handler.looper).idle()
            assertTrue(ReflectionHelpers.getField<Boolean>(controller, "awaitingPermission"))
            assertFalse(handler.hasMessages(0))

            shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
            controller.retryIfPermitted()
            shadowOf(handler.looper).idle()
            assertFalse(ReflectionHelpers.getField<Boolean>(controller, "awaitingPermission"))
            assertTrue(handler.hasMessages(0))
        } finally {
            com.droiddeck.launcher.session.SessionState.suspended = prevSuspended
        }
    }

    @Config(shadows = [ThrowingBondedAdapter::class])
    @Test fun securityExceptionFromBondedDevicesStopsPolling() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)
        ThrowingBondedAdapter.calls = 0

        shadowOf(handler.looper).idle()
        assertEquals(1, ThrowingBondedAdapter.calls)
        assertTrue(ReflectionHelpers.getField<Boolean>(controller, "awaitingPermission"))
        assertFalse(handler.hasMessages(0))

        // Repeated retryIfPermitted calls while a connect is queued deduplicate to one lookup.
        controller.retryIfPermitted()
        controller.retryIfPermitted()
        shadowOf(handler.looper).idle()
        assertEquals(2, ThrowingBondedAdapter.calls)
        assertTrue(ReflectionHelpers.getField<Boolean>(controller, "awaitingPermission"))
        assertFalse(handler.hasMessages(0))
    }

    @Implements(BluetoothAdapter::class)
    class ThrowingBondedAdapter : ShadowBluetoothAdapter() {
        @Implementation override fun isEnabled(): Boolean = true
        @Implementation override fun getBondedDevices(): Set<BluetoothDevice> {
            calls++
            throw SecurityException("Need android.permission.BLUETOOTH_CONNECT permission")
        }
        companion object {
            var calls = 0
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
