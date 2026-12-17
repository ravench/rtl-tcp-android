// SPDX-License-Identifier: GPL-2.0-or-later
package live.blackwings.rtltcpserver.core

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

    /** How the read reacts to a cancel. */
    enum class Hang { NONE, UNTIL_LOST, UNTIL_CLOSED }
    @Volatile var hang = Hang.NONE

    /** Order of cancel, read end, markLost and close, for checking the teardown order. */
    val events = CopyOnWriteArrayList<String>()

    /**
     * Byte i of the stream is (counter + i) xor tag, the counter running across reads and the
     * tag differing per read, so data of different reads never looks continuous. The counter
     * value at each read's start.
     */
    val readStartSeq = CopyOnWriteArrayList<Long>()

    /** The tag of each read. */
    val readTags = CopyOnWriteArrayList<Int>()
    /** Counter value of the next byte to be produced. */
    @Volatile var seq = 0L
        private set

    /** Reported by [takeDroppedBytes] (like drops in the JNI hand-over). */
    val driverDropped = AtomicLong()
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
        return resetResult
    }

    /** Transfer sizes asked for, per read (the fake produces [blockSize] blocks anyway). */
    val requestedBlockBytes = CopyOnWriteArrayList<Int>()

    /** Result of [resetBuffer]; < 0 simulates a stick that cannot start. */
    @Volatile var resetResult = 0

    /** Result of [recover] per step; it may also change the fake (e.g. start producing). */
    @Volatile var onRecover: (Int) -> Int = { 0 }

    override fun recover(step: Int): Int {
        check(!reading) { "recover during a read" }
        events.add("recover $step")
        return onRecover(step)
    }

    override fun readStats() = UsbReadStats(completed = reads.get().toLong(), bytes = bytesProduced.get())

    override fun readSamples(blockBytes: Int, sink: (ByteArray, Int) -> Unit): Int {
        requestedBlockBytes.add(blockBytes)
        check(!closed) { "read on a closed device" }
        // like librtlsdr: a cancel issued before the read started is forgotten
        cancel = false
        reading = true
        reads.incrementAndGet()
        readStartSeq.add(seq)
        val tag = (reads.get() * 37 + 11) and 0xff
        readTags.add(tag)
        var r = 0
        try {
            val buf = ByteArray(blockSize)
            while (true) {
                if (cancel && when (hang) {
                        Hang.NONE -> true
                        Hang.UNTIL_LOST -> lost
                        Hang.UNTIL_CLOSED -> closed
                    }
                ) {
                    r = if (lost) -5 else 0
                    return r
                }
                if (hang == Hang.UNTIL_CLOSED && closed) return 0
                if (failNextRead.getAndSet(false)) {
                    r = -1
                    return r
                }
                if (!producing || cancel) {
                    LockSupport.parkNanos(2_000_000)
                    continue
                }
                for (i in buf.indices) buf[i] = ((seq + i).toInt() xor tag).toByte()
                seq += buf.size
                sink(buf, buf.size)
                bytesProduced.addAndGet(buf.size.toLong())
                LockSupport.parkNanos(blockIntervalMs * 1_000_000)
            }
        } finally {
            reading = false
            events.add("read returned $r")
        }
    }

    override fun cancelRead() {
        events.add("cancel")
        cancel = true
    }

    /** Only flags the stick; does not end a read by itself (a cancel does). */
    override fun markLost() {
        events.add("markLost")
        lost = true
    }

    override fun takeDroppedBytes(): Long = driverDropped.getAndSet(0)

    override fun close() {
        events.add("close")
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

    /** Reads exactly [n] bytes. */
    fun readBytes(n: Int): ByteArray = ByteArray(n).also { input.readFully(it) }

    /** Bytes still waiting to be read. */
    fun available(): Int = input.available()

    /** Counts the bytes received until the server closes; fails if it does not within [timeoutMs]. */
    fun bytesUntilClosed(timeoutMs: Int): Long {
        socket.soTimeout = timeoutMs
        val buf = ByteArray(64 * 1024)
        var total = 0L
        try {
            while (true) {
                val r = input.read(buf)
                if (r < 0) return total
                total += r
            }
        } catch (_: SocketTimeoutException) {
            throw AssertionError("not closed within $timeoutMs ms")
        } catch (_: IOException) {
            return total // reset
        }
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
