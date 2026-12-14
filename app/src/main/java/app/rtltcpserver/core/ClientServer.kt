// SPDX-License-Identifier: GPL-2.0-or-later
package app.rtltcpserver.core

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** One streaming client connection. */
internal class ClientSession(
    val socket: Socket,
    val address: String,
    val connectedAtMs: Long,
    val droppedAtStart: Long,
) {
    val bytesSent = AtomicLong()

    /** nanoTime when the current socket write began; 0 while not writing. */
    @Volatile var writeStartedNanos = 0L

    /** Released by the first command or the end of the session. */
    val firstCommand = CountDownLatch(1)

    /** Written under the session's monitor. */
    @Volatile var activated = false
        private set
    @Volatile var closed = false
        private set

    @Volatile var samplesPerSecond = 0.0

    // rate measurement, monitor thread only
    var rateBytes = 0L
    var rateNanos = System.nanoTime()

    /** Marks the session streaming unless it already ended; returns whether it did. */
    @Synchronized fun activate(): Boolean {
        if (closed) return false
        activated = true
        return true
    }

    /** Marks the session ended; returns null if it already was, else whether it was activated. */
    @Synchronized fun close(): Boolean? {
        if (closed) return null
        closed = true
        return activated
    }

    val isClosed: Boolean get() = closed
}

/**
 * The TCP side of one server run: the listening socket (kept open while the server runs,
 * rebound with backoff if binding fails), one streaming client at a time with a writer thread
 * (queue to socket) and a command thread (socket to stick), and a quick header-and-close for
 * further connections while one is streaming.
 */
internal class ClientServer(
    private val config: ServerConfig,
    private val log: EventLog,
    private val queue: SampleQueue,
    private val device: DeviceController,
    private val clock: () -> Long,
    private val onChange: () -> Unit,
) {
    @Volatile var listening = false
        private set
    @Volatile var port = config.port
        private set
    @Volatile var bindError: String? = null
        private set

    val clientsServed = AtomicInteger()
    val busyRejected = AtomicInteger()

    private val current = AtomicReference<ClientSession?>()
    val session: ClientSession? get() = current.get()

    @Volatile private var active = true
    private val stopLatch = CountDownLatch(1)
    private val lock = Any()
    private var serverSocket: ServerSocket? = null // guarded by lock
    private val threads = ArrayList<Thread>() // guarded by itself
    private val extraSockets: MutableSet<Socket> = ConcurrentHashMap.newKeySet()
    @Volatile private var lastWriter: Thread? = null

    fun start() {
        spawn("rtltcp-accept") { acceptLoop() }
    }

    fun stop(timeoutMs: Long): Boolean {
        active = false
        stopLatch.countDown()
        synchronized(lock) { closeQuietly(serverSocket) }
        current.get()?.let { endSession(it, "server stopped") }
        extraSockets.forEach { closeQuietly(it) }
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (true) {
            val snapshot = synchronized(threads) { threads.toList() }
            for (t in snapshot) {
                val left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                if (left > 0) t.join(left)
            }
            synchronized(threads) {
                threads.removeAll { !it.isAlive }
                if (threads.isEmpty()) return true
            }
            if (System.nanoTime() >= deadline) return false
        }
    }

    /** Monitor tick: client stall check and rate measurement. */
    fun tick(nowNanos: Long) {
        val s = current.get() ?: return
        val ws = s.writeStartedNanos
        if (ws != 0L && nowNanos - ws > TimeUnit.MILLISECONDS.toNanos(config.clientStallTimeoutMs)) {
            log.add("client ${s.address} has not read anything for ${config.clientStallTimeoutMs / 1000.0} s, disconnecting it")
            endSession(s, "stalled")
            return
        }
        val dt = nowNanos - s.rateNanos
        if (dt >= RATE_WINDOW_NANOS) {
            val bytes = s.bytesSent.get()
            s.samplesPerSecond = (bytes - s.rateBytes) / 2.0 * 1e9 / dt
            s.rateBytes = bytes
            s.rateNanos = nowNanos
        }
    }

    private fun spawn(name: String, block: () -> Unit): Thread? = synchronized(threads) {
        if (!active) return null
        threads.removeAll { !it.isAlive }
        Thread(block, name).apply {
            isDaemon = true
            threads.add(this)
            start()
        }
    }

    // ---- listening ----

    private fun acceptLoop() {
        var failures = 0
        while (active) {
            val ss = try {
                bind()
            } catch (e: IOException) {
                val msg = e.message ?: e.javaClass.simpleName
                if (msg != bindError) {
                    log.add("cannot listen on ${where(config.port)}: $msg; retrying")
                }
                bindError = msg
                onChange()
                val delay = config.backoffMs[minOf(failures, config.backoffMs.size - 1)]
                failures++
                stopLatch.await(delay, TimeUnit.MILLISECONDS)
                continue
            }
            synchronized(lock) {
                if (!active) {
                    closeQuietly(ss)
                    return
                }
                serverSocket = ss
            }
            failures = 0
            port = ss.localPort
            bindError = null
            listening = true
            log.add("listening on ${where(port)}")
            onChange()
            try {
                acceptUntilClosed(ss)
            } finally {
                listening = false
                closeQuietly(ss)
                onChange()
            }
        }
    }

    private fun bind(): ServerSocket {
        val ss = ServerSocket()
        try {
            ss.reuseAddress = true
            val addr = config.bindAddress?.let { InetAddress.getByName(it) }
            ss.bind(InetSocketAddress(addr, config.port), BACKLOG)
        } catch (e: IOException) {
            closeQuietly(ss)
            throw e
        }
        return ss
    }

    private fun acceptUntilClosed(ss: ServerSocket) {
        while (active && !ss.isClosed) {
            val s = try {
                ss.accept()
            } catch (e: IOException) {
                if (!active || ss.isClosed) return
                // e.g. out of file descriptors: keep the socket, try again shortly
                log.add("accept failed: ${e.message}")
                stopLatch.await(ACCEPT_ERROR_PAUSE_MS, TimeUnit.MILLISECONDS)
                continue
            }
            try {
                accepted(s)
            } catch (e: Exception) {
                log.add("client setup failed: ${e.javaClass.simpleName}: ${e.message}")
                closeQuietly(s)
            }
        }
    }

    private fun accepted(s: Socket) {
        val address = (s.remoteSocketAddress as? InetSocketAddress)
            ?.let { "${it.address.hostAddress}:${it.port}" } ?: s.remoteSocketAddress.toString()
        s.tcpNoDelay = true
        s.keepAlive = true
        if (!active) {
            closeQuietly(s)
            return
        }
        val session = ClientSession(s, address, clock(), queue.dropped)
        if (!current.compareAndSet(null, session)) {
            rejectBusy(s, address)
            return
        }
        log.add("client $address connected")
        onChange()
        val previous = lastWriter
        val writer = spawn("rtltcp-writer") { writerLoop(session, previous) }
        if (writer == null) endSession(session, "server stopped") else lastWriter = writer
    }

    /** Another client is streaming: send the header so discovery works, then close. */
    private fun rejectBusy(s: Socket, address: String) {
        busyRejected.incrementAndGet()
        log.add("client $address turned away: busy streaming to ${current.get()?.address}")
        onChange()
        extraSockets.add(s)
        val t = spawn("rtltcp-busy") {
            try {
                device.info?.let { s.getOutputStream().write(RtlTcp.header(it.tunerType, it.gainCount)) }
                s.shutdownOutput()
                // read what the client sent so closing does not reset the connection before it
                // has read the header
                s.soTimeout = BUSY_DRAIN_MS
                val sink = ByteArray(256)
                val input = s.getInputStream()
                while (input.read(sink) >= 0) Unit
            } catch (_: IOException) {
                // gone already
            } finally {
                closeQuietly(s)
                extraSockets.remove(s)
            }
        }
        if (t == null) {
            closeQuietly(s)
            extraSockets.remove(s)
        }
    }

    // ---- streaming client ----

    private fun writerLoop(s: ClientSession, previousWriter: Thread?) {
        var reason = "disconnected"
        try {
            val info = device.awaitInfo(config.deviceWaitTimeoutMs) { s.isClosed || !active }
            if (info == null) {
                if (!s.isClosed && active) {
                    log.add("no stick within ${config.deviceWaitTimeoutMs} ms, closing client ${s.address}")
                    reason = "no stick"
                }
                return
            }
            val out = s.socket.getOutputStream()
            out.write(RtlTcp.header(info.tunerType, info.gainCount))
            if (spawn("rtltcp-commands") { commandLoop(s) } == null) return
            // a discovery sweep disconnects right after the header: do not start the stick for it
            s.firstCommand.await(config.probeGraceMs, TimeUnit.MILLISECONDS)
            // the previous client's writer must not take samples from the queue any more
            previousWriter?.join(WRITER_HANDOVER_MS)
            if (!s.activate()) return
            clientsServed.incrementAndGet()
            device.clientConnected()
            onChange()
            val buf = ByteArray(WRITE_CHUNK)
            while (active && !s.isClosed) {
                val n = queue.read(buf, 0, buf.size, QUEUE_POLL_MS)
                if (n <= 0) continue
                s.writeStartedNanos = System.nanoTime()
                out.write(buf, 0, n)
                s.writeStartedNanos = 0L
                s.bytesSent.addAndGet(n.toLong())
            }
        } catch (e: IOException) {
            reason = "write failed: ${e.message}"
        } catch (_: InterruptedException) {
            reason = "interrupted"
        } finally {
            s.writeStartedNanos = 0L
            endSession(s, reason)
        }
    }

    private fun commandLoop(s: ClientSession) {
        var reason = "disconnected"
        try {
            val input = s.socket.getInputStream()
            val parser = CommandParser()
            val buf = ByteArray(1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                parser.feed(buf, 0, n) { cmd ->
                    s.firstCommand.countDown()
                    device.applyCommand(cmd)
                }
            }
        } catch (e: IOException) {
            reason = if (s.isClosed) "closed" else "connection error: ${e.message}"
        } finally {
            endSession(s, reason)
        }
    }

    /** Idempotent: closes the client and frees the slot for the next one. */
    fun endSession(s: ClientSession, reason: String) {
        val wasActive = s.close() ?: return
        s.firstCommand.countDown()
        closeQuietly(s.socket)
        current.compareAndSet(s, null)
        if (wasActive) device.clientLeft()
        val seconds = (clock() - s.connectedAtMs) / 1000.0
        val dropped = (queue.dropped - s.droppedAtStart) / 2
        log.add(
            if (wasActive) {
                String.format(
                    Locale.ROOT,
                    "client %s left (%s) after %.1f s, %.1f MB sent, %d samples dropped",
                    s.address, reason, seconds, s.bytesSent.get() / 1e6, dropped,
                )
            } else {
                "client ${s.address} left after the header ($reason)"
            },
        )
        onChange()
    }

    private fun where(p: Int) = "${config.bindAddress ?: "*"}:$p"

    private fun closeQuietly(c: AutoCloseable?) {
        try {
            c?.close()
        } catch (_: Exception) {
            // nothing to do
        }
    }

    private companion object {
        const val BACKLOG = 16
        const val WRITE_CHUNK = 64 * 1024
        const val QUEUE_POLL_MS = 100L
        const val BUSY_DRAIN_MS = 1_000
        const val WRITER_HANDOVER_MS = 1_000L
        const val ACCEPT_ERROR_PAUSE_MS = 200L
        const val RATE_WINDOW_NANOS = 1_000_000_000L
    }
}
