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
     * error; returns 0 after a cancel, < 0 after an error. The buffer passed to [sink] is only
     * valid during the call.
     */
    fun readSamples(sink: (ByteArray, Int) -> Unit): Int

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

/** What is known about the stick, kept after it closes (for the header of later clients). */
data class DeviceInfo(val name: String, val tunerType: Int, val gains: List<Int>) {
    val tunerName: String get() = TunerTypes.name(tunerType)
    val gainCount: Int get() = gains.size
}
