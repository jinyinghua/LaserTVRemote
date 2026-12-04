package com.laserremote.mobile.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothHidDeviceAppQosSettings
import android.bluetooth.BluetoothHidDeviceAppSdpSettings
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import java.util.concurrent.Executors

/**
 * Zero-Install Mode: Turns the Android smartphone into a standard Bluetooth LE HID Air Mouse + Media Remote.
 *
 * Works out-of-the-box with Android TV, Google TV, LG webOS, Samsung Tizen, Apple TV, and projectors
 * without installing any receiver app on the TV.
 */
@SuppressLint("MissingPermission")
class BleHidMouseController(
    context: Context,
    private val onConnectionStateChanged: (connected: Boolean, deviceName: String?) -> Unit
) {
    private val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val bluetoothAdapter: BluetoothAdapter? = bluetoothManager.adapter
    private var hidDevice: BluetoothHidDevice? = null
    private var connectedTv: BluetoothDevice? = null
    private val executor = Executors.newSingleThreadExecutor()

    companion object {
        const val REPORT_ID_MOUSE: Int = 1

        /**
         * Standard USB HID Report Descriptor for a 3-Button Relative Mouse with Scroll Wheel.
         * - Byte 0: Buttons bitmask (Bit 0 = Left Click, Bit 1 = Right/Back Click, Bit 2 = Middle)
         * - Byte 1: X delta (-127..127)
         * - Byte 2: Y delta (-127..127)
         * - Byte 3: Vertical Scroll Wheel (-127..127)
         */
        val MOUSE_REPORT_DESCRIPTOR = byteArrayOf(
            0x05.toByte(), 0x01.toByte(), // Usage Page (Generic Desktop)
            0x09.toByte(), 0x02.toByte(), // Usage (Mouse)
            0xA1.toByte(), 0x01.toByte(), // Collection (Application)
            0x85.toByte(), REPORT_ID_MOUSE.toByte(), // Report ID (1)
            0x09.toByte(), 0x01.toByte(), //   Usage (Pointer)
            0xA1.toByte(), 0x00.toByte(), //   Collection (Physical)
            0x05.toByte(), 0x09.toByte(), //     Usage Page (Buttons)
            0x19.toByte(), 0x01.toByte(), //     Usage Minimum (1)
            0x29.toByte(), 0x03.toByte(), //     Usage Maximum (3)
            0x15.toByte(), 0x00.toByte(), //     Logical Minimum (0)
            0x25.toByte(), 0x01.toByte(), //     Logical Maximum (1)
            0x95.toByte(), 0x03.toByte(), //     Report Count (3 Buttons)
            0x75.toByte(), 0x01.toByte(), //     Report Size (1 bit)
            0x81.toByte(), 0x02.toByte(), //     Input (Data, Variable, Absolute)
            0x95.toByte(), 0x01.toByte(), //     Report Count (1)
            0x75.toByte(), 0x05.toByte(), //     Report Size (5 bits padding)
            0x81.toByte(), 0x03.toByte(), //     Input (Constant)
            0x05.toByte(), 0x01.toByte(), //     Usage Page (Generic Desktop)
            0x09.toByte(), 0x30.toByte(), //     Usage (X)
            0x09.toByte(), 0x31.toByte(), //     Usage (Y)
            0x09.toByte(), 0x38.toByte(), //     Usage (Wheel)
            0x15.toByte(), 0x81.toByte(), //     Logical Minimum (-127)
            0x25.toByte(), 0x7F.toByte(), //     Logical Maximum (127)
            0x75.toByte(), 0x08.toByte(), //     Report Size (8 bits)
            0x95.toByte(), 0x03.toByte(), //     Report Count (3 axes: X, Y, Wheel)
            0x81.toByte(), 0x06.toByte(), //     Input (Data, Variable, Relative)
            0xC0.toByte(),                //   End Collection
            0xC0.toByte()                 // End Collection
        )
    }

    fun registerHidProfile(context: Context) {
        bluetoothAdapter?.getProfileProxy(context, object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                if (profile == BluetoothProfile.HID_DEVICE) {
                    hidDevice = proxy as BluetoothHidDevice
                    val sdp = BluetoothHidDeviceAppSdpSettings(
                        "Laser TV AirMouse",
                        "Smartphone Spatial Laser Pointer",
                        "LaserRemote",
                        BluetoothHidDevice.SUBCLASS1_MOUSE,
                        MOUSE_REPORT_DESCRIPTOR
                    )
                    // 7.5ms (7500us) minimum BLE connection interval for >100Hz pointer responsiveness
                    val qosOut = BluetoothHidDeviceAppQosSettings(
                        BluetoothHidDeviceAppQosSettings.SERVICE_BEST_EFFORT,
                        800, 9, 0, 7500, BluetoothHidDeviceAppQosSettings.MAX
                    )
                    hidDevice?.registerApp(sdp, null, qosOut, executor, object : BluetoothHidDevice.Callback() {
                        override fun onConnectionStateChanged(device: BluetoothDevice, state: Int) {
                            if (state == BluetoothProfile.STATE_CONNECTED) {
                                connectedTv = device
                                onConnectionStateChanged(true, device.name)
                            } else if (state == BluetoothProfile.STATE_DISCONNECTED) {
                                if (connectedTv == device) connectedTv = null
                                onConnectionStateChanged(false, null)
                            }
                        }
                    })
                }
            }

            override fun onServiceDisconnected(profile: Int) {
                hidDevice = null
                connectedTv = null
                onConnectionStateChanged(false, null)
            }
        }, BluetoothProfile.HID_DEVICE)
    }

    fun sendMouseReport(dx: Float, dy: Float, leftButtonDown: Boolean = false, rightButtonDown: Boolean = false, wheel: Int = 0) {
        val device = connectedTv ?: return
        val hid = hidDevice ?: return

        val buttons = (if (leftButtonDown) 0x01 else 0x00) or (if (rightButtonDown) 0x02 else 0x00)
        val clampedDx = dx.toInt().coerceIn(-127, 127).toByte()
        val clampedDy = dy.toInt().coerceIn(-127, 127).toByte()
        val clampedWheel = wheel.coerceIn(-127, 127).toByte()

        val payload = byteArrayOf(buttons.toByte(), clampedDx, clampedDy, clampedWheel)
        hid.sendReport(device, REPORT_ID_MOUSE, payload)
    }

    fun sendClick(isRightClickBack: Boolean = false) {
        sendMouseReport(0f, 0f, leftButtonDown = !isRightClickBack, rightButtonDown = isRightClickBack)
        executor.execute {
            Thread.sleep(25)
            sendMouseReport(0f, 0f, leftButtonDown = false, rightButtonDown = false)
        }
    }
}
