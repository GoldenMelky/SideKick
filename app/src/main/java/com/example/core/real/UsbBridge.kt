package com.example.core.real

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.util.Log

/**
 * Thin Kotlin layer over Android's UsbManager that produces a raw,
 * usbmux-ready connection for the Rust core.
 *
 * The Rust side (sidekick-usbmux) speaks the mux protocol directly on the
 * file descriptor obtained from [UsbDeviceConnection.getFileDescriptor];
 * this bridge only does device/interface/endpoint discovery and keeps the
 * [UsbDeviceConnection] alive for the whole session: closing the connection
 * invalidates the fd, so Rust must stop using it first (DeviceHandle.close()).
 */
object UsbBridge {
    private const val TAG = "SideKickUsb"

    /** Apple Inc. USB vendor id (all iPhone/iPad). */
    const val APPLE_VENDOR_ID = 0x05AC

    /**
     * System broadcast sent after the user answers the USB permission dialog.
     * UsbManager exposes no constant for it (only EXTRA_PERMISSION_GRANTED).
     */
    const val ACTION_USB_PERMISSION = "android.hardware.usb.action.USB_PERMISSION"

    // Apple usbmux interface identifiers (verified wire facts).
    private const val IFACE_CLASS = 0xFF // vendor specific
    private const val IFACE_SUBCLASS = 0xFE
    private const val IFACE_PROTOCOL = 2 // usbmux

    /** True for Apple devices. */
    fun isAppleDevice(device: UsbDevice): Boolean = device.vendorId == APPLE_VENDOR_ID

    /**
     * An opened USB connection, ready to be handed to the Rust mux.
     *
     * Ownership: the caller must call [close] exactly once, AFTER the Rust
     * DeviceHandle has been closed (the fd becomes invalid otherwise).
     */
    class Session(
        val device: UsbDevice,
        private val connection: UsbDeviceConnection,
        private val usbInterface: UsbInterface,
        /** Raw fd from UsbDeviceConnection.getFileDescriptor(). */
        val fd: Int,
        /** Address of the bulk IN endpoint (Rust mux). */
        val epIn: UInt,
        /** Address of the bulk OUT endpoint (Rust mux). */
        val epOut: UInt,
        /** maxPacketSize of the bulk endpoints (Rust mux). */
        val maxPacketSize: UInt,
        /** USB descriptor serial, or "" when absent. */
        val serialNumber: String,
    ) {
        private var closed = false

        fun close() {
            if (closed) return
            closed = true
            connection.releaseInterface(usbInterface)
            connection.close()
        }
    }

    /**
     * Opens [device] for usbmux: finds the Apple interface, claims it and
     * returns a [Session]. Returns null when the device is not Apple, the
     * usbmux interface/endpoints are missing, or open/claim fails.
     *
     * Caller must have the USB permission (check UsbManager.hasPermission).
     */
    fun open(manager: UsbManager, device: UsbDevice): Session? {
        if (!isAppleDevice(device)) return null

        val iface = findAppleInterface(device) ?: run {
            Log.w(TAG, "${device.deviceName}: nessuna interfaccia usbmux (0xFF/0xFE/2)")
            return null
        }

        val endpoints = findBulkEndpoints(iface) ?: run {
            Log.w(TAG, "${device.deviceName}: interfaccia usbmux senza endpoint bulk")
            return null
        }

        val connection = manager.openDevice(device) ?: run {
            Log.w(TAG, "${device.deviceName}: openDevice fallita")
            return null
        }
        if (!connection.claimInterface(iface, true)) {
            Log.w(TAG, "${device.deviceName}: claimInterface fallita")
            connection.close()
            return null
        }

        // getFileDescriptor() was @hide for years but is a public API in the
        // current SDK stubs (no "since" attribute in api-versions.xml, i.e.
        // present since API 1). Returns -1 when the device is not open.
        val fd = connection.fileDescriptor
        if (fd < 0) {
            Log.e(TAG, "${device.deviceName}: getFileDescriptor ha restituito $fd")
            connection.releaseInterface(iface)
            connection.close()
            return null
        }

        val (epIn, epOut) = endpoints
        Log.i(
            TAG,
            "aperto ${device.deviceName}: fd=$fd epIn=${epIn.address} epOut=${epOut.address} " +
                "maxPkt=${epIn.maxPacketSize} serial=${device.serialNumber ?: "N/D"}"
        )
        return Session(
            device = device,
            connection = connection,
            usbInterface = iface,
            fd = fd,
            epIn = epIn.address.toUInt(),
            epOut = epOut.address.toUInt(),
            maxPacketSize = epIn.maxPacketSize.toUInt(),
            serialNumber = device.serialNumber ?: "",
        )
    }

    /** PendingIntent for the system USB permission dialog (package-scoped, immutable). */
    fun permissionPendingIntent(manager: UsbManager, device: UsbDevice, context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            device.deviceId,
            Intent(UsbBridge.ACTION_USB_PERMISSION)
                .setPackage(context.packageName),
            PendingIntent.FLAG_IMMUTABLE,
        )

    /** Finds the vendor-specific usbmux interface (class 0xFF, subclass 0xFE, protocol 2). */
    fun findAppleInterface(device: UsbDevice): UsbInterface? {
        for (i in 0 until device.interfaceCount) {
            val iface = device.getInterface(i)
            if (iface.interfaceClass == IFACE_CLASS &&
                iface.interfaceSubclass == IFACE_SUBCLASS &&
                iface.interfaceProtocol == IFACE_PROTOCOL
            ) {
                return iface
            }
        }
        return null
    }

    /** Finds the bulk IN/OUT endpoint pair of an interface. */
    private fun findBulkEndpoints(iface: UsbInterface): Pair<UsbEndpoint, UsbEndpoint>? {
        var epIn: UsbEndpoint? = null
        var epOut: UsbEndpoint? = null
        for (i in 0 until iface.endpointCount) {
            val ep = iface.getEndpoint(i)
            if (ep.type != UsbConstants.USB_ENDPOINT_XFER_BULK) continue
            when (ep.direction) {
                UsbConstants.USB_DIR_IN -> if (epIn == null) epIn = ep
                UsbConstants.USB_DIR_OUT -> if (epOut == null) epOut = ep
            }
        }
        val inEp = epIn ?: return null
        val outEp = epOut ?: return null
        return inEp to outEp
    }
}