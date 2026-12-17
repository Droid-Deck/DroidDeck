package com.droiddeck.launcher.input

import android.app.PendingIntent
import android.content.Intent
import android.hardware.input.InputManager
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Looper
import android.view.InputDevice
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.InputDeviceBuilder
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter.from

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, shadows = [UsbMouseTest.Manager::class, UsbMouseTest.Connection::class])
@LooperMode(LooperMode.Mode.PAUSED)
class UsbMouseTest {
    private val app = RuntimeEnvironment.getApplication()
    private val events = mutableListOf<String>()
    private var held = 0
    private val mouse = UsbMouse(app, object : UsbMouse.Listener {
        override fun canClaim(inputDeviceIds: Set<Int>) = blockedInput !in inputDeviceIds
        override fun onReady(inputDeviceId: Int?): Int {
            events += "ready:$inputDeviceId"
            return held
        }
        override fun onDetached(inputDeviceId: Int) { events += "detached:$inputDeviceId" }
        override fun onMove(dx: Int, dy: Int) { events += "move" }
        override fun onButton(index: Int, down: Boolean) { events += "button:$index:$down" }
        override fun onWheel(steps: Int) { events += "wheel" }
        override fun onChanged() { events += "changed" }
        override fun onLost() { events += "lost" }
    })

    @Before fun setUp() {
        failure = null
        reports = byteArrayOf(1)
        blockedInput = -1
        blockOnOpen = -1
        claims = 0
        closes = 0
        needsPermission = null
        requested = null
        opened.clear()
        devices.clear()
        addMouse(91, 1)
    }

    private fun addMouse(id: Int, product: Int) {
        val input = InputDeviceBuilder.newBuilder().setId(id).setName("USB mouse")
            .setDescriptor("usb-mouse-$id").setVendorId(123).setProductId(product)
            .setSources(InputDevice.SOURCE_MOUSE).build()
        shadowOf(app.getSystemService(InputManager::class.java)).addInputDevice(input)
        val endpoint = ReflectionHelpers.callConstructor(UsbEndpoint::class.java,
            from(Int::class.javaPrimitiveType, 0x81), from(Int::class.javaPrimitiveType, UsbConstants.USB_ENDPOINT_XFER_INT),
            from(Int::class.javaPrimitiveType, 8), from(Int::class.javaPrimitiveType, 1))
        val iface = Shadow.newInstanceOf(UsbInterface::class.java)
        ReflectionHelpers.setField(iface, "mClass", UsbConstants.USB_CLASS_HID)
        ReflectionHelpers.setField(iface, "mSubclass", 1)
        ReflectionHelpers.setField(iface, "mProtocol", 2)
        ReflectionHelpers.setField(iface, "mEndpoints", arrayOf(endpoint))
        val device = Shadow.newInstanceOf(UsbDevice::class.java)
        ReflectionHelpers.setField(device, "mName", "/dev/bus/usb/001/$id")
        ReflectionHelpers.setField(device, "mVendorId", input.vendorId)
        ReflectionHelpers.setField(device, "mProductId", input.productId)
        ReflectionHelpers.setField(device, "mInterfaces", arrayOf(iface))
        devices[device.deviceName] = device
    }

    @After fun close() = mouse.close()

    private fun queueReader() {
        assertTrue(mouse.grab { error("unexpected deferred claim") })
        val thread = ReflectionHelpers.getField<Thread>(mouse, "lastReader")
        thread.join(3000)
        assertFalse(thread.isAlive)
        assertTrue(events.isEmpty())
    }

    @Test fun failedOpenClaimOrSetupNeverTakesOverTheDrag() {
        for (stage in listOf("open", "claim", "setup")) {
            failure = stage
            queueReader()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(mouse.active)
            assertTrue(events.isEmpty())
        }
    }

    @Test fun failedOpenResumesPermissionForTheOtherMouseWithoutReopeningTheFailedReader() {
        addMouse(92, 2)
        needsPermission = devices.keys.first()
        failure = "open"
        queueReader()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(mouse.active)
        assertEquals(listOf(devices.keys.last()), opened)
        val (asked, result) = requireNotNull(requested)
        assertEquals(needsPermission, asked)

        // Reordering USB enumeration must not select the failed reader again.
        devices[asked] = devices.remove(asked)!!
        needsPermission = null
        failure = null
        result.send(app, 0, Intent().putExtra(UsbManager.EXTRA_PERMISSION_GRANTED, true))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("changed"), events)
        events.clear()
        queueReader()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("ready:91", "move", "button:0:true", "lost"), events)
        assertEquals(devices.keys.toList(), opened)
    }

    @Test fun successfulOrCancelledReaderDoesNotPromptForAnotherMouse() {
        addMouse(92, 2)
        needsPermission = devices.keys.first()
        failure = "open"
        queueReader()
        mouse.release()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(null, requested)
        failure = null
        queueReader()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("ready:92", "move", "button:0:true", "lost"), events)
        assertEquals(null, requested)
    }

    @Test fun successfulHandoffPrecedesTheFirstReport() {
        queueReader()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("ready:91", "move", "button:0:true", "lost"), events)
    }

    @Test fun aHeldSurfaceButtonDefersTheGrabUntilRelease() {
        blockedInput = 91
        var retries = 0
        assertFalse(mouse.grab { retries++ })
        assertEquals(1, retries)
        assertFalse(mouse.active)
        assertEquals(0, claims)
        blockedInput = -1
        queueReader()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, claims)
        assertEquals(listOf("ready:91", "move", "button:0:true", "lost"), events)
    }

    @Test fun aHeldCandidateDoesNotBlockTheNextIndependentMouse() {
        addMouse(92, 2)
        blockedInput = 91
        queueReader()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, claims)
        assertEquals(listOf("ready:92", "move", "button:0:true", "lost"), events)
    }

    @Test fun anUnrelatedPressDuringOpenDoesNotPreventTheClaim() {
        addMouse(92, 2)
        blockOnOpen = 92
        queueReader()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, claims)
        assertEquals(listOf("ready:91", "move", "button:0:true", "lost"), events)
    }

    @Test fun eitherIdenticalMouseCanBlockItsGroupWithoutBlockingOtherModels() {
        addMouse(92, 1)
        for (id in listOf(91, 92)) {
            blockedInput = id
            var retries = 0
            assertFalse(mouse.grab { retries++ })
            assertEquals(1, retries)
            assertEquals(0, claims)
        }
        addMouse(93, 2)
        queueReader()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("ready:93", "move", "button:0:true", "lost"), events)
    }

    @Test fun aPressDuringOpenClosesWithoutClaimingAndAllowsRetry() {
        blockOnOpen = 91
        queueReader()
        assertEquals(0, claims)
        assertEquals(1, closes)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(mouse.active)
        assertEquals(listOf("changed"), events)
        events.clear()
        blockOnOpen = -1
        blockedInput = -1
        queueReader()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, claims)
        assertEquals(listOf("ready:91", "move", "button:0:true", "lost"), events)
    }

    @Test fun cancellingABlockedReaderDoesNotRescheduleOverItsReplacement() {
        blockOnOpen = 91
        queueReader()
        mouse.release()
        blockOnOpen = -1
        blockedInput = -1
        queueReader()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, claims)
        assertEquals(listOf("ready:91", "move", "button:0:true", "lost"), events)
    }

    @Test fun aHeldPressIsNotRepeatedWhenAndroidDetachesDuringSetup() {
        held = 1
        queueReader()
        assertFalse(mouse.deferRemoval(92))
        assertTrue(mouse.deferRemoval(91))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("ready:91", "move", "lost"), events)
    }

    @Test fun theFirstReportCanReleaseAnInheritedPress() {
        held = 1
        reports = byteArrayOf(0)
        queueReader()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("ready:91", "move", "button:0:false", "lost"), events)
    }

    @Test fun failedSetupFinishesADeferredRemoval() {
        failure = "setup"
        queueReader()
        assertTrue(mouse.deferRemoval(91))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("detached:91"), events)
        assertFalse(mouse.active)
    }

    @Test fun cancellationFinishesADeferredRemovalExactlyOnce() {
        queueReader()
        assertTrue(mouse.deferRemoval(91))
        mouse.release()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("detached:91"), events)
    }

    @Test fun aReaderExceptionAfterTransferSignalsLoss() {
        held = 1
        failure = "read"
        queueReader()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("ready:91", "lost"), events)
        assertFalse(mouse.active)
    }

    @Test fun ambiguousHandoffIgnoresInitiallyHeldButtonsUntilEachIsReleased() {
        addMouse(92, 1)
        // Primary and middle start held. Secondary can still click before either is released.
        reports = byteArrayOf(5, 5, 7, 6, 2, 0, 1, 0)
        queueReader()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("ready:null", "move", "button:1:true", "button:1:false",
            "button:0:true", "button:0:false", "lost"), events)
    }

    @Test fun aCancelledReaderCannotHandOffToOrDeliverOverItsReplacement() {
        queueReader()
        mouse.release()
        queueReader()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("ready:91", "move", "button:0:true", "lost"), events)
    }

    @Implements(UsbManager::class)
    class Manager {
        @Implementation fun getDeviceList(): HashMap<String, UsbDevice> = devices
        @Implementation fun hasPermission(device: UsbDevice) = device.deviceName != needsPermission
        @Implementation fun requestPermission(device: UsbDevice, result: PendingIntent) {
            check(requested == null)
            requested = device.deviceName to result
        }
        @Implementation fun openDevice(device: UsbDevice): UsbDeviceConnection? {
            opened += device.deviceName
            if (blockOnOpen != -1) blockedInput = blockOnOpen
            return if (failure == "open") null else Shadow.newInstanceOf(UsbDeviceConnection::class.java)
        }
    }

    @Implements(UsbDeviceConnection::class)
    class Connection {
        private var next = 0
        @Implementation fun claimInterface(iface: UsbInterface, force: Boolean): Boolean {
            claims++
            return failure != "claim"
        }
        @Implementation fun controlTransfer(type: Int, request: Int, value: Int, index: Int, data: ByteArray?,
                                            length: Int, timeout: Int) = if (failure == "setup") -1 else 0
        @Implementation fun bulkTransfer(endpoint: UsbEndpoint, data: ByteArray, length: Int, timeout: Int): Int {
            if (failure == "read") error("device disconnected")
            if (next >= reports.size) return -1
            data[0] = reports[next]
            data[1] = if (next == 0) 4 else 0
            data[2] = 0
            next++
            return 3
        }
        @Implementation fun releaseInterface(iface: UsbInterface) = true
        @Implementation fun close() { closes++ }
    }

    companion object {
        private val devices = linkedMapOf<String, UsbDevice>()
        private val opened = mutableListOf<String>()
        private var needsPermission: String? = null
        private var requested: Pair<String, PendingIntent>? = null
        private var reports = byteArrayOf(1)
        @Volatile private var blockedInput = -1
        private var blockOnOpen = -1
        private var claims = 0
        private var closes = 0
        private var failure: String? = null
    }
}
