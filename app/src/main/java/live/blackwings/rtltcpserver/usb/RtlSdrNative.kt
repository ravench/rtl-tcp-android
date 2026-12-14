// SPDX-License-Identifier: GPL-2.0-or-later
package live.blackwings.rtltcpserver.usb

/** Receives raw unsigned 8-bit I/Q from [RtlSdrNative.readAsync], on the thread that called it. */
fun interface SampleSink { fun onSamples(data: ByteArray, length: Int) }

/**
 * JNI binding to librtlsdr (rtl-sdr-blog fork) in librtltcpserver.so.
 *
 * Threading and order of operations:
 * - [command], [cancelAsync] and [markLost] may be called from other threads while one
 *   thread is blocked in [readAsync]; no call may race with [close].
 * - Stop streaming with [cancelAsync] (after [markLost] if the stick is gone or hangs),
 *   wait until [readAsync] has returned, then [close], then close the
 *   UsbDeviceConnection. After [markLost], [close] no longer waits for a running
 *   [readAsync], so it must not be called before [readAsync] has returned.
 * - The `data` array passed to [SampleSink.onSamples] is reused for the next block:
 *   copy what you need before returning. Do not call [command] from inside onSamples.
 */
internal object RtlSdrNative {
    init { System.loadLibrary("rtltcpserver") }
    /** Opens the stick behind a file descriptor from UsbDeviceConnection.getFileDescriptor(). > 0: handle; < 0: error code. Never 0. The fd is not closed by close(). */
    external fun open(fd: Int): Long
    external fun close(handle: Long)
    /** rtlsdr_tuner enum value (1 E4000, 2 FC0012, 3 FC0013, 4 FC2580, 5 R820T, 6 R828D), 0 unknown. */
    external fun tunerType(handle: Long): Int
    /** Tuner gain steps in tenths of a dB, as rtlsdr_get_tuner_gains; empty on error. */
    external fun tunerGains(handle: Long): IntArray
    /** Executes one rtl_tcp command exactly as rtl_tcp.c's command worker does (value is the raw 32-bit big-endian parameter, already in host order, to be treated as unsigned where rtl_tcp.c does). Returns the librtlsdr result (0 ok, < 0 error), UNKNOWN_COMMAND for a code rtl_tcp.c does not know. */
    external fun command(handle: Long, code: Int, value: Int): Int
    external fun sampleRate(handle: Long): Int      // actual rate in Hz (rtlsdr_get_sample_rate), 0 on error
    external fun centerFreq(handle: Long): Long     // Hz, 0 on error
    external fun tunerGain(handle: Long): Int       // tenths of dB
    external fun resetBuffer(handle: Long): Int
    /** Blocks in rtlsdr_read_async until cancelAsync or a USB error; calls sink.onSamples on this thread. bufNum/bufLen as librtlsdr (bufLen a multiple of 512). Returns the librtlsdr result. */
    external fun readAsync(handle: Long, sink: SampleSink, bufNum: Int, bufLen: Int): Int
    external fun cancelAsync(handle: Long): Int
    /** The caller knows the stick is gone or hangs: later cancel/close skip register writes. */
    external fun markLost(handle: Long)
    /** Sample bytes dropped in the JNI hand-over queue since the last call; any thread. */
    external fun takeDroppedBytes(handle: Long): Long
    /**
     * Only while no read is running. step 1: clear the halt on the bulk endpoint and reset the
     * stick's FIFO; 2: re-select the USB interface, then as 1; 3: USB device reset.
     * 0 ok, < 0 libusb error.
     */
    external fun recover(handle: Long, step: Int): Int
    /** [completed, zeroLength, bytes, errors, timedOut, stall, overflow] of the current or last read; any thread. */
    external fun readStats(handle: Long): LongArray
    const val UNKNOWN_COMMAND = -1000
}
