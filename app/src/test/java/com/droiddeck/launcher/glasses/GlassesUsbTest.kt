package com.droiddeck.launcher.glasses

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import kotlinx.coroutines.flow.MutableStateFlow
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
import org.robolectric.shadows.ShadowDisplayManager
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.shadows.ShadowUsbManager
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter.from
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, shadows = [GlassesUsbTest.RecordingUsbManager::class])
@LooperMode(LooperMode.Mode.PAUSED)
class GlassesUsbTest {
    private lateinit var manager: RecordingUsbManager
    private lateinit var state: MutableStateFlow<GlassesState>
    private fun field(name: String) = Glasses::class.java.getDeclaredField(name).apply { isAccessible = true }

    @Before fun prepare() {
        val context = RuntimeEnvironment.getApplication()
        val usb = context.getSystemService(Context.USB_SERVICE) as UsbManager
        manager = Shadow.extract(usb)
        field("app").set(null, context)
        field("usb").set(null, usb)
        field("displays").set(null, context.getSystemService(Context.DISPLAY_SERVICE))
        field("handler").set(null, Handler(Looper.getMainLooper()))
        field("asked").setBoolean(null, false)
        field("pendingPermissionDevice").set(null, null)
        context.getSharedPreferences("glasses", Context.MODE_PRIVATE).edit().clear().commit()
        @Suppress("UNCHECKED_CAST")
        state = field("_state").get(null) as MutableStateFlow<GlassesState>
        state.value = GlassesState()
    }

    @Test fun controllableGlassesTakePriorityOverDockAndUnsupportedGlasses() {
        val dock = device(0x3011)
        val beast = device(0x1201)
        val pro = device(0x101d)
        manager.devices.putAll(listOf(dock, beast, pro).associateBy { it.deviceName })
        refresh()
        assertEquals(listOf(pro), manager.requests)
        assertTrue(state.value.controllable)
        assertEquals(Glasses.Permission.ASKING, state.value.permission)
    }

    @Test fun sdkDependentGlassesOfferImportBeforeUsbPermission() {
        val ultra = device(0x1104)
        manager.devices[ultra.deviceName] = ultra
        refresh()
        assertTrue(state.value.present)
        assertTrue(state.value.vitureDetected)
        assertFalse(state.value.vitureSdkAvailable)
        assertFalse(state.value.supportsSpatial)
        assertTrue(manager.requests.isEmpty())
    }

    @Test fun namedVitureWithUnknownPidOffersImportWithoutClaimingControl() {
        for (name in listOf("VITURE Phantom Beast XR GLASSES", "VITURE Phantom XR Glasses")) {
            val phantom = device(0x7fff, name = name)
            manager.devices.clear()
            manager.devices[phantom.deviceName] = phantom
            state.value = GlassesState()
            refresh()
            assertTrue(state.value.present)
            assertTrue(state.value.vitureDetected)
            assertEquals(name, state.value.model)
            assertFalse(state.value.controllable)
            assertFalse(state.value.supportsSpatial)
            assertTrue(manager.requests.isEmpty())
        }
    }

    @Test fun verifiedPhantomOffersImportWithoutAdvertisingSdkFeaturesBeforeImport() {
        val phantom = device(0x1221, name = "VITURE Phantom XR Glasses")
        manager.devices[phantom.deviceName] = phantom
        refresh(ask = true)
        assertEquals("VITURE Phantom Beast", state.value.model)
        assertTrue(state.value.present)
        assertTrue(state.value.vitureDetected)
        assertFalse(state.value.vitureSdkAvailable)
        assertFalse(state.value.controllable)
        assertFalse(state.value.connected)
        assertFalse(state.value.supportsSpatial)
        assertEquals(Glasses.Permission.NONE, state.value.permission)
        assertTrue(manager.requests.isEmpty())
    }

    @Test fun legacyVitureAlsoOffersSdkImport() {
        val pro = device(0x101d)
        manager.devices[pro.deviceName] = pro
        refresh()
        assertTrue(state.value.vitureDetected)
        assertTrue(state.value.controllable)
    }

    @Test fun docksAndOtherBrandsDoNotOfferVitureSdkImport() {
        for (device in listOf(device(0x3011), device(0xaf50, 0x1bbb, "RayNeo Air 4 Pro"),
            device(0x7fff, name = "VITURE Phantom Camera"), device(0x7ffe, name = "VITURE Phantom Microphone"))) {
            manager.devices.clear()
            manager.devices[device.deviceName] = device
            refresh()
            assertFalse(state.value.vitureDetected)
        }
    }

    @Test fun unpluggingVitureClearsSdkImportVisibility() {
        val ultra = device(0x1104)
        manager.devices[ultra.deviceName] = ultra
        refresh()
        assertTrue(state.value.vitureDetected)
        manager.devices.clear()
        refresh()
        assertFalse(state.value.vitureDetected)
    }

    @Test fun vitureDisplayOffersImportWithoutAUsbControlConnection() {
        val hdmi = ReflectionHelpers.getStaticField<Int>(Display::class.java, "TYPE_HDMI")
        val displayId = ShadowDisplayManager.addDisplay("w1920dp-h1080dp", hdmi)
        val displays = RuntimeEnvironment.getApplication().getSystemService(DisplayManager::class.java)
        shadowOf(displays.getDisplay(displayId)).apply {
            setFlags(Display.FLAG_PRESENTATION)
            setName("VITURE Luma Ultra")
        }
        refresh()
        assertTrue(state.value.present)
        assertTrue(state.value.vitureDetected)
        assertFalse(state.value.controllable)
        assertTrue(manager.requests.isEmpty())
    }

    @Test fun unsupportedDevicesNeverRequestOrAdvertiseUsbPermission() {
        for (pid in listOf(0x3011, 0xffff, 0x1201, 0x1221)) {
            val device = device(pid)
            manager.devices.clear()
            manager.devices[device.deviceName] = device
            state.value = GlassesState()
            refresh(ask = true)
            assertTrue(manager.requests.isEmpty())
            assertEquals(Glasses.Permission.NONE, state.value.permission)
            manager.granted.add(device.deviceName)
            state.value = GlassesState(permission = Glasses.Permission.ASKING)
            refresh(ask = true)
            assertTrue(manager.requests.isEmpty())
            assertEquals(Glasses.Permission.NONE, state.value.permission)
            assertEquals(pid == 0x1201 || pid == 0x1221, state.value.present)
            assertFalse(state.value.controllable)
            assertFalse(state.value.connected)
        }
    }

    @Test fun dockPresenceStillIdentifiesAnUnnamedPresentationDisplay() {
        val hdmi = ReflectionHelpers.getStaticField<Int>(Display::class.java, "TYPE_HDMI")
        val displayId = ShadowDisplayManager.addDisplay("w1920dp-h1080dp", hdmi)
        val displays = RuntimeEnvironment.getApplication().getSystemService(DisplayManager::class.java)
        val display = displays.getDisplay(displayId)
        shadowOf(display).setFlags(Display.FLAG_PRESENTATION)
        assertEquals(displayId, displays.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION).single().displayId)
        assertFalse(display.name.contains("VITURE", ignoreCase = true))
        val dock = device(0x3011)
        manager.devices[dock.deviceName] = dock
        refresh()
        assertEquals(displayId, state.value.displayId)
        assertTrue(manager.requests.isEmpty())
        assertEquals(Glasses.Permission.NONE, state.value.permission)
    }

    @Test fun noSignalStereoFailureIsRememberedPerModel() {
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("glasses", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val hdmi = ReflectionHelpers.getStaticField<Int>(Display::class.java, "TYPE_HDMI")
        val displayId = ShadowDisplayManager.addDisplay("w640dp-h480dp", hdmi)
        val displays = RuntimeEnvironment.getApplication().getSystemService(DisplayManager::class.java)
        shadowOf(displays.getDisplay(displayId)).setFlags(Display.FLAG_PRESENTATION)
        val pro = device(0x1019)
        manager.devices[pro.deviceName] = pro
        refresh()
        assertTrue(state.value.noSignal)
        (field("modeState").get(null) as GlassesModeState).sent(true, SystemClock.uptimeMillis())
        ShadowSystemClock.advanceBy(Duration.ofSeconds(21))
        refresh()
        assertEquals(GlassesState.SBS_FAILS, state.value.sbsSupport)
        assertEquals(setOf("1019"), prefs.getStringSet("sbsFailed", null))
        ShadowDisplayManager.removeDisplay(displayId)

        val xr = device(0x101d)
        manager.devices.clear()
        manager.devices[xr.deviceName] = xr
        refresh()
        assertEquals(GlassesState.SBS_UNKNOWN, state.value.sbsSupport)
        manager.devices.clear()
        manager.devices[pro.deviceName] = pro
        refresh()
        assertEquals(GlassesState.SBS_FAILS, state.value.sbsSupport)
        assertFalse(state.value.can3d)
    }

    @Test fun rayNeoRequestsPermissionWithoutClaimingUnrelatedTclDevices() {
        val air = device(0xaf50, 0x1bbb, "RayNeo Air 4 Pro")
        manager.devices[air.deviceName] = air
        refresh(ask = true)
        assertEquals("RayNeo Air 4 Pro", state.value.model)
        assertTrue(state.value.controllable)
        assertFalse(state.value.hardwareControls)
        assertEquals(listOf(air), manager.requests)

        manager.devices.clear()
        manager.devices["phone"] = device(0x1234, 0x1bbb, "TCL Phone")
        manager.requests.clear()
        refresh(ask = true)
        assertFalse(state.value.present)
        assertTrue(manager.requests.isEmpty())
    }

    @Test fun alternateBridgeRequiresRayNeoModelIdentity() {
        val gt = device(0x1234, 0x22d9, "RayNeo GT")
        manager.devices[gt.deviceName] = gt
        refresh(ask = true)
        assertEquals("RayNeo GT", state.value.model)
        assertEquals(listOf(gt), manager.requests)
    }

    @Test fun pro2RequestsPermissionWithoutTheSdkAndDoesNotClaimCompanionProducts() {
        val pro2 = device(0x1301, name = "VITURE Luma Ultra")
        manager.devices[pro2.deviceName] = pro2
        refresh(ask = true)
        assertEquals("VITURE Pro 2", state.value.model)
        assertTrue(state.value.controllable)
        assertTrue(state.value.experimental)
        assertFalse(state.value.hardwareControls)
        assertFalse(state.value.supportsDisplayModeControl)
        assertFalse(state.value.supportsScreen3dof)
        assertFalse(state.value.supportsSpatial)
        assertEquals(listOf(pro2), manager.requests)
        assertEquals(null, Glasses.deviceModel(device(0x1301, 0x1234, "VITURE Pro 2")))
        assertEquals(null, Glasses.deviceModel(device(0x1102, name = "VITURE Pro 2")))
        assertEquals(null, Glasses.deviceModel(device(0x1302, name = "VITURE Pro 2")))
        val ultra = Glasses.deviceModel(device(0x1104)) as VitureProtocol.Model
        assertEquals(VitureProtocol.Family.ULTRA, ultra.family)
        assertTrue(ultra.needsSdk)
    }

    @Test fun pro2PoseAvailabilityDoesNotEnableDisplayOrHardwareWrites() {
        val pro2 = device(0x1301)
        manager.devices[pro2.deviceName] = pro2
        manager.granted.add(pro2.deviceName)
        val sent = mutableListOf<Int>()
        field("linkDevice").set(null, pro2)
        field("link").set(null, object : GlassesLink {
            override val hasImu = true
            override fun send(msgId: Int, payload: ByteArray): Boolean { sent += msgId; return true }
            override fun close() {}
        })
        try {
            refresh()
            assertTrue(state.value.canControl)
            assertTrue(state.value.supportsScreen3dof)
            assertFalse(state.value.can3d)
            assertFalse(state.value.supportsDisplayModeControl)
            assertFalse(state.value.hardwareControls)
            assertEquals(0, state.value.brightnessMax)
            assertEquals(0, state.value.volumeMax)
            Glasses.sendMode(0x32)
            Glasses.setBrightness(5)
            Glasses.setVolume(5)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(sent.isEmpty())
        } finally {
            field("link").set(null, null)
            field("linkDevice").set(null, null)
            (field("handler").get(null) as Handler).removeCallbacksAndMessages(null)
        }
    }

    @Test fun gtVendorRequestsPermissionAndRetainsMaxProductName() {
        val gt = device(0xaf50, 0x3941, "RayNeo GT MAX")
        manager.devices[gt.deviceName] = gt
        refresh(ask = true)
        assertEquals("RayNeo GT MAX", state.value.model)
        assertTrue(state.value.controllable)
        assertFalse(state.value.hardwareControls)
        assertEquals(listOf(gt), manager.requests)
    }

    @Test fun screen3dofAvailabilityFollowsTheTrackingTransportAcrossBrands() {
        val devices = listOf(device(0x1011), device(0x1019), device(0x1131),
            device(0xaf50, 0x1bbb, "RayNeo Air 4 Pro"),
            device(0xaf50, 0x3941, "RayNeo GT MAX"),
            device(0x043e, 0x3318, "XREAL 1S"))
        try {
            for (device in devices) for (imu in listOf(false, true)) {
                manager.devices.clear()
                manager.devices[device.deviceName] = device
                manager.granted.add(device.deviceName)
                field("linkDevice").set(null, device)
                field("link").set(null, object : GlassesLink {
                    override val hasImu = imu
                    override fun send(msgId: Int, payload: ByteArray) = true
                    override fun close() {}
                })
                refresh()
                assertTrue(state.value.canControl)
                assertEquals(imu, state.value.supportsScreen3dof)
            }
            manager.devices.clear()
            refresh()
            assertFalse(state.value.supportsScreen3dof)
        } finally {
            field("link").set(null, null)
            field("linkDevice").set(null, null)
            (field("handler").get(null) as Handler).removeCallbacksAndMessages(null)
        }
    }

    private fun refresh(ask: Boolean = false) {
        Glasses::class.java.getDeclaredMethod("refresh", Boolean::class.javaPrimitiveType, UsbDevice::class.java)
            .apply { isAccessible = true }.invoke(Glasses, ask, null)
    }

    @Test fun xrealOneFamilyUsesExactIdentityAndExcludesAirAndRecoveryProducts() {
        assertEquals(XrealModel.ONE_S, Glasses.deviceModel(device(0x043e, 0x3318, "XREAL 1S")))
        assertEquals(XrealModel.ONE, Glasses.deviceModel(device(0x0438, 0x3318, "XREAL One")))
        assertEquals(XrealModel.ONE_PRO, Glasses.deviceModel(device(0x0436, 0x3318, "XREAL One Pro")))
        assertEquals(XrealModel.ONE_PRO_PLUS, Glasses.deviceModel(device(0x0444, 0x3318, "XREAL 1 Pro+")))
        assertEquals(XrealModel.AURA, Glasses.deviceModel(device(0x043a, 0x3318, "XREAL Aura")))
        assertTrue(Glasses.isGlassesDisplayName("XREAL 1S"))
        for (pid in listOf(0x043d, 0x0435, 0x0437, 0x0439, 0x0443, 0x0424, 0xffff)) {
            assertEquals(null, Glasses.deviceModel(device(pid, 0x3318, "XREAL 1S")))
        }
        assertEquals(null, Glasses.deviceModel(device(0x043e, 0x1234, "XREAL 1S")))
    }

    @Test fun xrealProPlusUsesEthernetPermissionAndItsOwnOptics() {
        val pro = device(0x0444, 0x3318, "XREAL 1 Pro+")
        manager.devices[pro.deviceName] = pro
        field("linkDevice").set(null, pro)
        field("link").set(null, object : GlassesLink {
            override val hasImu = true
            override fun send(msgId: Int, payload: ByteArray) = true
            override fun close() {}
        })
        try {
            refresh(ask = true)
            assertEquals("XREAL One Pro+", state.value.model)
            assertEquals(Glasses.Permission.GRANTED, state.value.permission)
            assertTrue(manager.requests.isEmpty())
            assertTrue(state.value.canControl)
            assertTrue(state.value.hardwareControls)
            assertTrue(state.value.supportsScreen3dof)
            assertFalse(state.value.supportsSpatial)
            assertEquals(57f, state.value.diagonalFovDeg, 0f)
            assertEquals(9, state.value.brightnessMax)
            assertEquals(0, state.value.volumeMax)
        } finally {
            field("link").set(null, null)
            field("linkDevice").set(null, null)
            (field("handler").get(null) as Handler).removeCallbacksAndMessages(null)
        }
    }

    @Test fun rokidMaxRoutesThroughItsOwnModelAndSharedVendorIdNeedsTheName() {
        val max = Glasses.deviceModel(device(0x162f, 0x04d2, "Rokid Max"))
        assertTrue(max is RokidModel)
        assertEquals("Rokid Max", max?.name)
        assertEquals(null, Glasses.deviceModel(device(0x162f, 0x04d2, "Generic HID")))
        assertTrue(Glasses.isGlassesDisplayName("Rokid Max"))
    }

    @Test fun rokidMax2RequestsPermissionForItsOwnProductId() {
        val max2 = device(0x2002, 0x04d2, "Rokid Max2")
        manager.devices[max2.deviceName] = max2
        refresh(ask = true)
        assertEquals("Rokid Max2", state.value.model)
        assertTrue(state.value.controllable)
        assertEquals(listOf(max2), manager.requests)
        assertTrue(Glasses.isGlassesDisplayName("Rokid Max 2"))
        assertEquals(null, Glasses.deviceModel(device(0x2002, 0x04d2, "Generic HID")))
    }

    @Test fun declinedUsbPermissionIsRememberedAcrossRestartsUntilRequestedManually() {
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("glasses", Context.MODE_PRIVATE)
        val air = device(0xaf50, 0x1bbb, "RayNeo Air 4 Pro")
        manager.devices[air.deviceName] = air
        refresh()
        assertEquals(listOf(air), manager.requests)
        assertEquals(Glasses.Permission.ASKING, state.value.permission)

        sendPermissionResult(air, granted = false)
        assertEquals(Glasses.Permission.DENIED, state.value.permission)
        assertEquals(setOf("1bbb:af50"), prefs.getStringSet("permissionDenied", null))

        manager.requests.clear()
        field("asked").setBoolean(null, false)
        state.value = GlassesState()
        refresh()
        assertTrue(manager.requests.isEmpty())
        assertEquals(Glasses.Permission.DENIED, state.value.permission)

        manager.devices.clear()
        sendUsbEvent(UsbManager.ACTION_USB_DEVICE_DETACHED, air)
        assertEquals(Glasses.Permission.NONE, state.value.permission)
        manager.devices[air.deviceName] = air
        sendUsbEvent(UsbManager.ACTION_USB_DEVICE_ATTACHED, air)
        assertTrue(manager.requests.isEmpty())
        assertEquals(Glasses.Permission.DENIED, state.value.permission)

        Glasses.requestControl()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(air), manager.requests)
        assertEquals(Glasses.Permission.ASKING, state.value.permission)

        manager.granted.add(air.deviceName)
        field("linkDevice").set(null, air)
        field("link").set(null, object : GlassesLink {
            override val hasImu = true
            override fun send(msgId: Int, payload: ByteArray) = true
            override fun close() {}
        })
        try {
            sendPermissionResult(air, granted = true)
            assertEquals(Glasses.Permission.GRANTED, state.value.permission)
            assertTrue(prefs.getStringSet("permissionDenied", null).orEmpty().isEmpty())
        } finally {
            field("link").set(null, null)
            field("linkDevice").set(null, null)
            (field("handler").get(null) as Handler).removeCallbacksAndMessages(null)
        }
    }

    @Test fun declinedUsbPermissionIsScopedPerModel() {
        val air = device(0xaf50, 0x1bbb, "RayNeo Air 4 Pro")
        val pro = device(0x101d)
        manager.devices[air.deviceName] = air
        refresh()
        sendPermissionResult(air, granted = false)

        manager.devices.clear()
        sendUsbEvent(UsbManager.ACTION_USB_DEVICE_DETACHED, air)
        manager.requests.clear()
        manager.devices[pro.deviceName] = pro
        sendUsbEvent(UsbManager.ACTION_USB_DEVICE_ATTACHED, pro)
        assertEquals(listOf(pro), manager.requests)
        assertEquals(Glasses.Permission.ASKING, state.value.permission)
    }

    @Test fun unpluggingDuringUsbPermissionPromptDoesNotSaveDecline() {
        val air = device(0xaf50, 0x1bbb, "RayNeo Air 4 Pro")
        manager.devices[air.deviceName] = air
        refresh()
        assertEquals(listOf(air), manager.requests)

        manager.devices.clear()
        sendUsbEvent(UsbManager.ACTION_USB_DEVICE_DETACHED, air)
        sendPermissionResult(air, granted = false)

        manager.requests.clear()
        manager.devices[air.deviceName] = air
        sendUsbEvent(UsbManager.ACTION_USB_DEVICE_ATTACHED, air)
        assertEquals(listOf(air), manager.requests)
        assertEquals(Glasses.Permission.ASKING, state.value.permission)
    }

    private fun sendPermissionResult(device: UsbDevice, granted: Boolean) {
        val receiver = field("receiver").get(null) as BroadcastReceiver
        val intent = Intent("com.droiddeck.launcher.glasses.USB_PERMISSION")
            .putExtra(UsbManager.EXTRA_DEVICE, device)
            .putExtra(UsbManager.EXTRA_PERMISSION_GRANTED, granted)
        receiver.onReceive(RuntimeEnvironment.getApplication(), intent)
    }

    private fun sendUsbEvent(action: String, device: UsbDevice) {
        val receiver = field("receiver").get(null) as BroadcastReceiver
        val intent = Intent(action).putExtra(UsbManager.EXTRA_DEVICE, device)
        receiver.onReceive(RuntimeEnvironment.getApplication(), intent)
    }

    private fun device(pid: Int, vid: Int = VitureProtocol.VENDOR_ID, name: String = "VITURE device"): UsbDevice = ReflectionHelpers.callConstructor(
        UsbDevice::class.java,
        from(String::class.java, "/dev/bus/usb/$pid"),
        from(Int::class.javaPrimitiveType, vid),
        from(Int::class.javaPrimitiveType, pid),
        from(Int::class.javaPrimitiveType, 0),
        from(Int::class.javaPrimitiveType, 0),
        from(Int::class.javaPrimitiveType, 0),
        from(String::class.java, "VITURE"),
        from(String::class.java, name),
        from(String::class.java, "1.0"),
        from(String::class.java, "test-$pid"),
    )

    @Implements(UsbManager::class)
    class RecordingUsbManager : ShadowUsbManager() {
        val devices = linkedMapOf<String, UsbDevice>()
        val granted = mutableSetOf<String>()
        val requests = mutableListOf<UsbDevice>()

        @Implementation override fun getDeviceList(): HashMap<String, UsbDevice> = LinkedHashMap(devices)
        @Implementation override fun hasPermission(device: UsbDevice): Boolean = device.deviceName in granted
        @Implementation fun requestPermission(device: UsbDevice, intent: PendingIntent) { requests += device }
    }
}
