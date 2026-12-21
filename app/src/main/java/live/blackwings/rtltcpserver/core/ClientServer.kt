// SPDX-License-Identifier: GPL-2.0-or-later
package live.blackwings.rtltcpserver.core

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

    /** nanoTime of activation or of the last completed write. */
    @Volatile var lastProgressNanos = System.nanoTime()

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
        lastProgressNanos = System.nanoTime()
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
 * rebound with backoff if binding fails) and one streaming client at a time with a writer thread
 * (queue to socket) and a command thread (socket to stick). A new connection replaces a client
 * that has not started streaming or to which nothing could be written for a while; otherwise it
 * is held without any data for a moment and closed, as a busy rtl_tcp would leave it waiting.
 */
internal class ClientServer(
    private val config: ServerConfig,
    private val log: EventLog,
    private val queue: SampleQueue,
    private val device: DeviceController,
    private val filter: ConnectionFilter,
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
    // the last refused connection that was logged; accept thread only
    private var refusedLogged = ""
    private var refusedLoggedNanos = 0L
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
        val t = Thread(block, name).apply { isDaemon = true }
        threads.add(t)
        try {
            t.start()
        } catch (e: Throwable) {
            threads.remove(t)
            throw e
        }
        t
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
            } catch (e: Throwable) {
                // also e.g. OutOfMemoryError from Thread.start: drop this client, keep accepting
                closeQuietly(s)
                try {
                    log.add("client setup failed: ${e.javaClass.simpleName}: ${e.message}")
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun accepted(s: Socket) {
        val address = (s.remoteSocketAddress as? InetSocketAddress)
            ?.let { "${it.address.hostAddress}:${it.port}" } ?: s.remoteSocketAddress.toString()
        // before anything else: a refused connection is no client and takes no place
        if (config.localNetworkOnly) {
            val refusal = filter.refusal(s.localAddress, s.inetAddress)
            if (refusal != null) {
                closeQuietly(s)
                logRefused(address, refusal)
                return
            }
        }
        s.tcpNoDelay = true
        s.keepAlive = true
        if (!active) {
            closeQuietly(s)
            return
        }
        val session = ClientSession(s, address, clock(), queue.dropped)
        while (true) {
            val cur = current.get()
            if (cur == null) {
                if (current.compareAndSet(null, session)) break
                continue
            }
            val why = takeoverReason(cur, System.nanoTime())
            if (why == null) {
                holdBusy(s, address, cur.address)
                return
            }
            if (current.compareAndSet(cur, session)) {
                log.add("client $address replaces ${cur.address} ($why)")
                endSession(cur, "replaced by $address")
                break
            }
        }
        log.add("client $address connected")
        onChange()
        val previous = lastWriter
        val writer = spawn("rtltcp-writer") { writerLoop(session, previous) }
        if (writer == null) endSession(session, "server stopped") else lastWriter = writer
    }

    /** Repeated attempts from one address are logged once a minute, so they do not flood the log. */
    private fun logRefused(address: String, refusal: String) {
        val key = address.substringBeforeLast(':') + refusal
        val now = System.nanoTime()
        if (key == refusedLogged && now - refusedLoggedNanos < REFUSED_LOG_NANOS) return
        refusedLogged = key
        refusedLoggedNanos = now
        log.add("refused $address: $refusal; only the local network is served (see Settings)")
    }

    /** Why [cur] may be replaced by a new connection; null if it is a live streaming client. */
    private fun takeoverReason(cur: ClientSession, nowNanos: Long): String? {
        if (cur.isClosed) return "it has left"
        if (!cur.activated) return "it had not started streaming"
        val idle = nowNanos - cur.lastProgressNanos
        if (idle > TimeUnit.MILLISECONDS.toNanos(config.takeoverIdleMs)) {
            return "nothing sent to it for ${TimeUnit.NANOSECONDS.toMillis(idle) / 1000} s"
        }
        return null
    }

    /**
     * Another client is streaming. Like a busy rtl_tcp (where the connection waits in the
     * backlog), send nothing: clients treat a header as a successful connect. Hold the
     * connection for [ServerConfig.busyHoldMs], reading and discarding what it sends, then close.
     */
    private fun holdBusy(s: Socket, address: String, streamingTo: String) {
        busyRejected.incrementAndGet()
        onChange()
        if (extraSockets.size >= config.maxBusyHeld) {
            closeQuietly(s)
            log.add("client $address closed: busy streaming to $streamingTo")
            return
        }
        log.add("client $address held without data: busy streaming to $streamingTo")
        extraSockets.add(s)
        val t = spawn("rtltcp-busy") {
            try {
                val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(config.busyHoldMs)
                val input = s.getInputStream()
                val sink = ByteArray(256)
                while (true) {
                    val left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                    if (left <= 0) break
                    s.soTimeout = left.toInt().coerceAtLeast(1)
                    if (input.read(sink) < 0) break
                }
            } catch (_: IOException) {
                // timeout or gone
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
            // read commands from the start, so a client that goes away is noticed in every phase
            if (spawn("rtltcp-commands") { commandLoop(s) } == null) return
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
            // a discovery sweep disconnects right after the header: do not start the stick for it
            s.firstCommand.await(config.probeGraceMs, TimeUnit.MILLISECONDS)
            // the previous client's writer must not take samples from the queue any more
            previousWriter?.join(WRITER_HANDOVER_MS)
            // samples in the queue before reading (re)starts for this client are not its own
            val epoch = device.streamEpoch
            if (!s.activate()) return
            clientsServed.incrementAndGet()
            if (device.readWhileIdle) {
                // the read is already running: from the next block on its samples are ours
                device.beginDelivery()
                device.clientConnected()
                onChange()
            } else {
                device.clientConnected()
                onChange()
                while (active && !s.isClosed && device.streamEpoch == epoch) {
                    Thread.sleep(EPOCH_POLL_MS)
                }
            }
            val buf = ByteArray(WRITE_CHUNK)
            while (active && !s.isClosed) {
                val n = queue.read(buf, 0, buf.size, QUEUE_POLL_MS)
                if (n <= 0) continue
                s.writeStartedNanos = System.nanoTime()
                out.write(buf, 0, n)
                s.lastProgressNanos = System.nanoTime()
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
                "client ${s.address} left before streaming ($reason)"
            },
        )
        onChange()
    }

    private fun where(p: Int) = when {
        config.bindAddress != null -> "${config.bindAddress}:$p"
        config.localNetworkOnly -> "port $p, local network only"
        else -> "port $p, all networks"
    }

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
        const val EPOCH_POLL_MS = 10L
        const val WRITER_HANDOVER_MS = 1_000L
        const val ACCEPT_ERROR_PAUSE_MS = 200L
        const val REFUSED_LOG_NANOS = 60_000_000_000L
        const val RATE_WINDOW_NANOS = 1_000_000_000L
    }
}
