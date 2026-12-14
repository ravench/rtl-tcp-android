// SPDX-License-Identifier: GPL-2.0-or-later
package app.rtltcpserver.core

import java.io.DataInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport

/**
 * A stick that produces [blockSize] bytes every [blockIntervalMs] while [producing], records the
 * commands it gets and can be told to fail.
 */
class FakeSdrDevice(
    override val name: String = "Fake RTL2832U",
    override val tunerType: Int = TunerTypes.R820T,
    override val gains: List<Int> = R820T_GAINS,
    @Volatile var blockSize: Int = 16 * 1024,
    @Volatile var blockIntervalMs: Long = 2,
) : SdrDevice {
    val commands = CopyOnWriteArrayList<Command>()

    /** Replaces the default result 0; may sleep to simulate a slow command. */
    @Volatile var commandHandler: (Command) -> Int = { 0 }
    @Volatile var producing = true
    val failNextRead = AtomicBoolean(false)
    val bytesProduced = AtomicLong()
    val resets = AtomicInteger()
    val reads = AtomicInteger()
    @Volatile var closed = false
    @Volatile var lost = false
    @Volatile private var cancel = false
    @Volatile var reading = false
        private set

    private var rate = 0
    private var freq = 0L
    private var gain = 0

    override fun command(code: Int, value: Int): Int {
        check(!closed) { "command on a closed device" }
        val c = Command(code, value)
        commands.add(c)
        when (c.known) {
            CommandCode.SAMPLE_RATE -> rate = value
            CommandCode.FREQUENCY -> freq = c.unsignedValue
            CommandCode.GAIN -> gain = value
            else -> Unit
        }
        return commandHandler(c)
    }

    override fun sampleRate() = rate
    override fun centerFreq() = freq
    override fun tunerGain() = gain

    override fun resetBuffer(): Int {
        resets.incrementAndGet()
        return 0
    }

    override fun readSamples(sink: (ByteArray, Int) -> Unit): Int {
        check(!closed) { "read on a closed device" }
        // like librtlsdr: a cancel issued before the read started is forgotten
        cancel = false
        reading = true
        reads.incrementAndGet()
        try {
            val buf = ByteArray(blockSize)
            var counter = 0
            while (true) {
                if (cancel) return 0
                if (lost) return -5
                if (failNextRead.getAndSet(false)) return -1
                if (!producing) {
                    LockSupport.parkNanos(2_000_000)
                    continue
                }
                for (i in buf.indices) buf[i] = (counter++).toByte()
                sink(buf, buf.size)
                bytesProduced.addAndGet(buf.size.toLong())
                LockSupport.parkNanos(blockIntervalMs * 1_000_000)
            }
        } finally {
            reading = false
        }
    }

    override fun cancelRead() {
        cancel = true
    }

    override fun markLost() {
        lost = true
    }

    override fun close() {
        closed = true
    }

    fun commandsWith(code: CommandCode) = commands.filter { it.code == code.code }

    companion object {
        val R820T_GAINS = listOf(
            0, 9, 14, 27, 37, 77, 87, 125, 144, 157, 166, 197, 207, 229, 254, 280, 297, 328, 338,
            364, 372, 386, 402, 421, 434, 439, 445, 480, 496,
        )
    }
}

/** Opens a new [FakeSdrDevice] per call while [available]; records them. */
class FakeProvider(@Volatile var available: Boolean = true) : DeviceProvider {
    val opened = CopyOnWriteArrayList<FakeSdrDevice>()
    val openCalls = AtomicInteger()

    /** Overrides the result when set. */
    @Volatile var result: (() -> OpenResult)? = null
    @Volatile var configure: (FakeSdrDevice) -> Unit = {}
    @Volatile var present = true

    override fun open(): OpenResult {
        openCalls.incrementAndGet()
        result?.let { return it() }
        if (!available) return OpenResult.NoDevice
        val d = FakeSdrDevice()
        configure(d)
        opened.add(d)
        return OpenResult.Opened(d)
    }

    override fun isPresent(device: SdrDevice) = present

    val last: FakeSdrDevice get() = opened.last()
}

/** A plain rtl_tcp client. */
class TestClient(port: Int, receiveBuffer: Int? = null) : AutoCloseable {
    val socket = Socket().apply {
        if (receiveBuffer != null) receiveBufferSize = receiveBuffer
        soTimeout = 5_000
        connect(InetSocketAddress("127.0.0.1", port), 2_000)
    }
    private val input = DataInputStream(socket.getInputStream())
    private val output = socket.getOutputStream()

    fun readHeader(): ByteArray = ByteArray(RtlTcp.HEADER_SIZE).also { input.readFully(it) }

    /** Reads and discards at least [n] bytes; fails on EOF or timeout. */
    fun readAtLeast(n: Long): Long {
        val buf = ByteArray(64 * 1024)
        var total = 0L
        while (total < n) {
            val r = input.read(buf)
            if (r < 0) throw IOException("EOF after $total bytes")
            total += r
        }
        return total
    }

    fun send(code: CommandCode, value: Int) {
        output.write(Command(code, value).encode())
        output.flush()
    }

    /** True if the server closed the connection within [timeoutMs] (data before EOF is skipped). */
    fun closedByServer(timeoutMs: Int = 5_000): Boolean {
        socket.soTimeout = timeoutMs
        val buf = ByteArray(64 * 1024)
        return try {
            while (true) {
                if (input.read(buf) < 0) return true
            }
            @Suppress("UNREACHABLE_CODE")
            false
        } catch (_: SocketTimeoutException) {
            false
        } catch (_: IOException) {
            true // reset
        }
    }

    override fun close() {
        try {
            socket.close()
        } catch (_: IOException) {
        }
    }
}

/** Polls [condition] until true; fails with [message] after [timeoutMs]. */
fun waitFor(message: String, timeoutMs: Long = 5_000, condition: () -> Boolean) {
    val deadline = System.nanoTime() + timeoutMs * 1_000_000
    while (!condition()) {
        if (System.nanoTime() > deadline) throw AssertionError("timed out waiting for: $message")
        Thread.sleep(5)
    }
}
