// SPDX-License-Identifier: GPL-2.0-or-later
package live.blackwings.rtltcpserver.usb

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import live.blackwings.rtltcpserver.core.DeviceProvider
import live.blackwings.rtltcpserver.core.OpenResult
import live.blackwings.rtltcpserver.core.SdrDevice

/**
 * Finds an RTL2832U stick among the attached USB devices, asks for permission and opens it.
 * The engine calls [open] on its device thread.
 *
 * Permission is asked at most once per attach (keyed by the device id, which changes on every
 * plug-in), so a declined dialog does not come back in a loop; [requestPermission] with
 * force = true asks again on the user's request. The result arrives as [ACTION_USB_PERMISSION]
 * broadcast, which the service forwards to the engine.
 */
class UsbSticks(context: Context, private val log: (String) -> Unit) : DeviceProvider {
    private val app = context.applicationContext
    private val usb: UsbManager? = app.getSystemService(UsbManager::class.java)

    @Volatile private var askedForDeviceId: Int? = null

    /** The first supported stick (lowest bus address), or null. */
    fun find(): UsbDevice? = try {
        usb?.deviceList?.values
            ?.filter { RtlSdrIds.isKnown(it.vendorId, it.productId) }
            ?.minByOrNull { it.deviceName }
    } catch (_: Exception) {
        null
    }

    fun hasPermission(): Boolean {
        val d = find() ?: return false
        return usb?.hasPermission(d) == true
    }

    /** Shows the system permission dialog for the stick, once per attach unless [force]. */
    fun requestPermission(force: Boolean = false) {
        val manager = usb ?: return
        val d = find() ?: return
        if (manager.hasPermission(d)) return
        if (!force && askedForDeviceId == d.deviceId) return
        askedForDeviceId = d.deviceId
        // the system fills in EXTRA_DEVICE and EXTRA_PERMISSION_GRANTED, so the intent must be
        // mutable (API 31+); it names our package, so it is not an implicit intent (API 34+)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0)
        val intent = Intent(ACTION_USB_PERMISSION).setPackage(app.packageName)
        val pi = PendingIntent.getBroadcast(app, 0, intent, flags)
        try {
            manager.requestPermission(d, pi)
            log("asking for permission to use the USB stick")
        } catch (e: Exception) {
            log("cannot ask for USB permission: ${e.message}")
        }
    }

    override fun open(): OpenResult {
        val manager = usb ?: return OpenResult.Failed("this device has no USB host support")
        val d = find() ?: return OpenResult.NoDevice
        if (!manager.hasPermission(d)) {
            requestPermission()
            return OpenResult.NoPermission
        }
        val connection = try {
            manager.openDevice(d)
        } catch (e: SecurityException) {
            return OpenResult.NoPermission
        } ?: return OpenResult.Failed("Android could not open the USB device")
        val handle = try {
            RtlSdrNative.open(connection.fileDescriptor)
        } catch (e: Throwable) {
            // e.g. UnsatisfiedLinkError: the native library is missing for this ABI
            connection.close()
            return OpenResult.Failed("native library: ${e.javaClass.simpleName}: ${e.message}")
        }
        if (handle <= 0) {
            connection.close()
            return OpenResult.Failed("librtlsdr could not open the stick (error $handle)")
        }
        val name = stickName(
            safe { d.manufacturerName },
            safe { d.productName },
        )
        return try {
            OpenResult.Opened(
                RtlSdrDevice(NativeRtlSdrApi, handle, name, d.deviceName, connection::close, log),
            )
        } catch (e: Exception) {
            NativeRtlSdrApi.close(handle)
            connection.close()
            OpenResult.Failed("reading the tuner failed: ${e.message}")
        }
    }

    override fun isPresent(device: SdrDevice): Boolean {
        val d = device as? RtlSdrDevice ?: return true
        return try {
            usb?.deviceList?.containsKey(d.usbDeviceName) ?: false
        } catch (_: Exception) {
            true
        }
    }

    private inline fun safe(block: () -> String?): String? = try {
        block()
    } catch (_: Exception) {
        null // the strings need permission on some versions
    }

    companion object {
        const val ACTION_USB_PERMISSION = "live.blackwings.rtltcpserver.USB_PERMISSION"

        /** "Realtek RTL2838UHIDIR" from manufacturer and product, without repeating a prefix. */
        fun stickName(manufacturer: String?, product: String?): String {
            val m = manufacturer?.trim().orEmpty()
            val p = product?.trim().orEmpty()
            return when {
                m.isEmpty() && p.isEmpty() -> "RTL2832U stick"
                m.isEmpty() -> p
                p.isEmpty() -> m
                p.startsWith(m, ignoreCase = true) -> p
                else -> "$m $p"
            }
        }
    }
}
