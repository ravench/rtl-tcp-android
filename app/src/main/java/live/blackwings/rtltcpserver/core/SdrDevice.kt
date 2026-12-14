// SPDX-License-Identifier: GPL-2.0-or-later
package live.blackwings.rtltcpserver.core

/** One opened stick. Implemented over JNI by the app; faked in tests. */
interface SdrDevice {
    /** E.g. the USB product name. */
    val name: String

    /** See [TunerTypes]. */
    val tunerType: Int

    /** Supported tuner gains, tenths of dB. */
    val gains: List<Int>

    /**
     * Executes one rtl_tcp command (see [CommandCode]); 0 ok, < 0 error. Called from the command
     * thread, concurrently with [readSamples], never concurrently with [close].
     */
    fun command(code: Int, value: Int): Int

    /** Actual values read back from the stick. */
    fun sampleRate(): Int
    fun centerFreq(): Long
    fun tunerGain(): Int

    fun resetBuffer(): Int

    /**
     * Blocks delivering samples to [sink] on the calling thread until [cancelRead] or a USB
     * error; returns 0 after a cancel, < 0 after an error. [blockBytes] is the size of one USB
     * transfer (a multiple of 512, see [UsbBlockSize]). The buffer passed to [sink] is only
     * valid during the call.
     */
    fun readSamples(blockBytes: Int, sink: (ByteArray, Int) -> Unit): Int

    /** Makes a running [readSamples] return. May be called from any thread. */
    fun cancelRead()

    /**
     * The stick is known to be gone or hanging, or its read ended with an error: later cancel
     * and close skip register writes. Does not end a running read by itself.
     */
    fun markLost()

    /** Sample bytes the driver dropped (not delivered to [readSamples]) since the last call. */
    fun takeDroppedBytes(): Long = 0

    /**
     * Prepares or repairs the sample endpoint. Only while no read is running. [step] 1: clear
     * the halt on the bulk endpoint and reset the stick's FIFO (done at every read start; legal
     * and harmless when no halt is set); 2: re-select the USB interface, then as 1; 3: USB device
     * reset, after which the device is lost and must be closed and opened again. Steps 1 and 2
     * leave the device configured. 0 ok, [RECOVER_NO_DEVICE] the stick is gone, other < 0 error.
     */
    fun recover(step: Int): Int = 0

    /** What the USB layer saw during the current or last read; any thread. Null if unknown. */
    fun readStats(): UsbReadStats? = null

    /**
     * Releases the stick. The engine calls it only after [readSamples] has returned, except
     * when the reader hangs: then it calls [markLost], gives up waiting after a timeout and
     * calls close while [readSamples] may still be running on the abandoned reader thread.
     * An implementation must handle that case without freeing anything the running read still
     * uses (if need be by leaking it), may block for a few seconds, and must make every later
     * call fail instead of touching freed resources.
     */
    fun close()
}

/** Outcome of [DeviceProvider.open]. */
sealed interface OpenResult {
    data class Opened(val device: SdrDevice) : OpenResult
    data object NoDevice : OpenResult
    data object NoPermission : OpenResult
    data class Failed(val message: String) : OpenResult
}

/** Finds and opens a stick. Called on the engine's device thread only. */
fun interface DeviceProvider {
    /**
     * Opens the first usable stick. Must not show UI by itself on every call: after
     * [OpenResult.NoPermission] the engine waits for [ServerEngine.notifyDeviceChanged] instead
     * of retrying.
     */
    fun open(): OpenResult

    /**
     * Whether [device] is still attached. Asked after [ServerEngine.notifyDeviceChanged] while a
     * stick is open, so a detached idle stick is noticed without a read error.
     */
    fun isPresent(device: SdrDevice): Boolean = true
}

/** [SdrDevice.recover] result: the stick is gone (libusb's LIBUSB_ERROR_NO_DEVICE). */
const val RECOVER_NO_DEVICE = -4

/** Counters of one USB read (librtlsdr's async transfers). */
data class UsbReadStats(
    val completed: Long = 0,
    val zeroLength: Long = 0,
    val bytes: Long = 0,
    val errors: Long = 0,
    val timedOut: Long = 0,
    val stall: Long = 0,
    val overflow: Long = 0,
) {
    /** For the log: "0 transfers completed, 0 empty, 0 bytes, 0 errors, 0 timed out, 0 stalled, 0 overflows". */
    fun describe(): String =
        "$completed transfers completed, $zeroLength empty, $bytes bytes, $errors errors, " +
            "$timedOut timed out, $stall stalled, $overflow overflows"

    companion object {
        /** From the native array [completed, zeroLength, bytes, errors, timedOut, stall, overflow]. */
        fun of(a: LongArray?): UsbReadStats? {
            if (a == null || a.isEmpty()) return null
            fun at(i: Int) = if (i < a.size) a[i] else 0L
            return UsbReadStats(at(0), at(1), at(2), at(3), at(4), at(5), at(6))
        }
    }
}

/** USB transfer size per read. */
object UsbBlockSize {
    const val MIN = 16_384
    const val MAX = 65_536

    /**
     * About 30 ms of samples per transfer, a multiple of 512, within [MIN]..[MAX]: short blocks
     * keep the latency low at small rates (one 64 KiB block lasts 137 ms at 240 kS/s).
     * 240 kS/s -> 16384, 1.92 MS/s and up -> 65536.
     */
    fun forRate(samplesPerSecond: Int): Int {
        val bytes = samplesPerSecond.toLong().coerceAtLeast(0) * 2 * 30 / 1000
        val rounded = (bytes / 512) * 512
        return rounded.coerceIn(MIN.toLong(), MAX.toLong()).toInt()
    }
}

/** What is known about the stick, kept after it closes (for the header of later clients). */
data class DeviceInfo(val name: String, val tunerType: Int, val gains: List<Int>) {
    val tunerName: String get() = TunerTypes.name(tunerType)
    val gainCount: Int get() = gains.size
}
