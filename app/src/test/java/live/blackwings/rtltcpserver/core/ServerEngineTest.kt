// SPDX-License-Identifier: GPL-2.0-or-later
package live.blackwings.rtltcpserver.core

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Runs every test in both read modes (ServerConfig.readWhileIdle). */
@RunWith(Parameterized::class)
class ServerEngineTest(private val readWhileIdle: Boolean) {
    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "readWhileIdle={0}")
        fun modes() = listOf(arrayOf<Any>(true), arrayOf<Any>(false))
    }

    private val provider = FakeProvider()
    /** Set: connections are refused for this reason (all test clients come from loopback). */
    @Volatile private var refuse: String? = null
    private val engine = ServerEngine(provider, filter = { _, _ -> refuse })
    private val clients = mutableListOf<TestClient>()

    private val config = ServerConfig(
        readWhileIdle = readWhileIdle,
        port = 0,
        bindAddress = "127.0.0.1",
        queueCapacity = 1 shl 20,
        clientStallTimeoutMs = 600,
        usbStallTimeoutMs = 300,
        usbStartTimeoutMs = 300,
        deviceWaitTimeoutMs = 400,
        takeoverIdleMs = 1_000,
        busyHoldMs = 300,
        probeGraceMs = 30,
        usbCancelTimeoutMs = 300,
        backoffMs = listOf(20, 50, 100),
        statusIntervalMs = 50,
    )

    private val status get() = engine.status.value
    private val header = RtlTcp.header(TunerTypes.R820T, FakeSdrDevice.R820T_GAINS.size)

    @Before
    fun checkNoLeftoverThreads() {
        waitFor("threads of an earlier test to end") { engineThreads().isEmpty() }
    }

    @After
    fun tearDown() {
        clients.forEach { it.close() }
        engine.stop()
    }

    private fun engineThreads() = Thread.getAllStackTraces().keys.filter { it.isAlive && it.name.startsWith("rtltcp-") }

    private fun startAndListen(cfg: ServerConfig = config): Int {
        engine.start(cfg)
        waitFor("listening") { status.listening }
        return status.port
    }

    private fun connect(port: Int = status.port, receiveBuffer: Int? = null) =
        TestClient(port, receiveBuffer).also { clients.add(it) }

    private fun log() = engine.log.entries.value.joinToString("\n") { it.message }

    private fun streamingClient(): TestClient {
        val c = connect()
        assertArrayEquals(header, c.readHeader())
        c.readAtLeast(100_000)
        return c
    }

    @Test
    fun connectGetsHeaderAndSamples() {
        startAndListen()
        waitFor("stick ready") { status.deviceState == DeviceState.Ready }
        val c = streamingClient()
        waitFor("status shows client streaming") { status.client?.streaming == true }
        assertEquals(DeviceState.Streaming, status.deviceState)
        // every read start re-selects the interface, clears the endpoint halt and the FIFO
        assertEquals(listOf("recover 2"), provider.last.events.filter { it.startsWith("recover") })
        assertEquals(0, provider.last.resets.get())
        // keep reading, or the client counts as stalled before the one second rate window ends
        waitFor("rate measured") {
            c.readAtLeast(50_000)
            (status.client?.samplesPerSecond ?: 0.0) > 0.0
        }
        assertTrue(status.client!!.bytesSent > 0)
        assertEquals("Fake RTL2832U", status.device?.name)
        assertEquals("R820T", status.device?.tunerName)
        c.close()
    }

    @Test
    fun startStateIsReplayedOnOpen() {
        startAndListen(config.copy(startFrequency = 433_920_000, startSampleRate = 2_048_000, startGain = 300))
        waitFor("stick ready") { status.deviceState == DeviceState.Ready }
        assertEquals(
            listOf(
                Command(CommandCode.FREQUENCY, 433_920_000),
                Command(CommandCode.SAMPLE_RATE, 2_048_000),
                Command(CommandCode.GAIN_MODE, 1),
                Command(CommandCode.GAIN, 300),
                Command(CommandCode.BIAS_TEE, 0),
            ),
            provider.last.commands.toList(),
        )
        assertEquals(433_920_000L, status.actualFrequency)
        assertEquals(2_048_000, status.actualSampleRate)
    }

    @Test
    fun commandsReachDeviceAndStatus() {
        startAndListen()
        val c = streamingClient()
        c.send(CommandCode.FREQUENCY, 1_090_000_000)
        c.send(CommandCode.GAIN_MODE, 1)
        c.send(CommandCode.GAIN, 496)
        c.send(CommandCode.BIAS_TEE, 1)
        waitFor("commands applied") { provider.last.commands.contains(Command(CommandCode.BIAS_TEE, 1)) }
        val d = provider.last
        assertTrue(d.commands.contains(Command(CommandCode.FREQUENCY, 1_090_000_000)))
        assertTrue(d.commands.contains(Command(CommandCode.GAIN, 496)))
        waitFor("status updated") { status.tuner.biasTee }
        assertEquals(1_090_000_000L, status.tuner.frequency)
        assertEquals(496, status.tuner.gain)
        assertEquals(1_090_000_000L, status.actualFrequency)
        assertEquals(496, status.actualGain)
        assertTrue(log().contains("gain 49.6 dB: ok"))
        c.readAtLeast(100_000)
    }

    @Test
    fun unknownCommandIsIgnored() {
        startAndListen()
        val c = streamingClient()
        c.socket.getOutputStream().write(Command(0x77, 1).encode())
        c.send(CommandCode.FREQUENCY, 200_000_000)
        waitFor("next command applied") { provider.last.commands.contains(Command(CommandCode.FREQUENCY, 200_000_000)) }
        assertTrue(provider.last.commands.none { it.code == 0x77 })
        assertTrue(log().contains("ignored unknown command 0x77"))
        c.readAtLeast(100_000)
    }

    @Test
    fun sampleRateRightAfterConnectKeepsSamplesFlowing() {
        startAndListen()
        waitFor("stick ready") { status.deviceState == DeviceState.Ready }
        val c = connect()
        // before even reading the header, like many clients do
        c.send(CommandCode.SAMPLE_RATE, 2_400_000)
        c.send(CommandCode.FREQUENCY, 145_000_000)
        assertArrayEquals(header, c.readHeader())
        c.readAtLeast(500_000)
        assertTrue(provider.last.commands.contains(Command(CommandCode.SAMPLE_RATE, 2_400_000)))
        assertEquals(2_400_000, status.tuner.sampleRate)
        waitFor("readback") { status.actualSampleRate == 2_400_000 }
        c.readAtLeast(500_000)
    }

    @Test
    fun reconnectSeveralTimesWithoutRestart() {
        startAndListen()
        repeat(5) { i ->
            val c = streamingClient()
            c.close()
            waitFor("client $i gone") { status.client == null && status.deviceState == DeviceState.Ready }
        }
        assertEquals(5, status.clientsServed)
        assertEquals(1, provider.opened.size)
        if (readWhileIdle) {
            // one read the whole time: clients coming and going never cancel it
            assertEquals(1, provider.last.reads.get())
            assertFalse(provider.last.events.contains("cancel"))
        } else {
            assertTrue(provider.last.reads.get() >= 5)
        }
        assertTrue(status.listening)
    }

    @Test
    fun discoveryProbeDoesNotStartTheStick() {
        startAndListen(config.copy(probeGraceMs = 300))
        waitFor("stick ready") { status.deviceState == DeviceState.Ready }
        val c = connect()
        assertArrayEquals(header, c.readHeader())
        c.close()
        waitFor("probe logged") { log().contains("left before streaming") }
        // reading only for clients: the probe did not start it; reading all the time: it was
        // already running and the probe did not touch it
        assertEquals(if (readWhileIdle) 1 else 0, provider.last.reads.get())
        assertEquals(0, status.clientsServed)
        assertEquals(DeviceState.Ready, status.deviceState)
        // and the next real client works
        streamingClient()
    }

    @Test
    fun secondClientWhileBusyGetsNothingAndIsClosedFirstKeepsStreaming() {
        startAndListen()
        val first = streamingClient()
        val second = connect()
        val t0 = System.nanoTime()
        // like a busy rtl_tcp: no header at all, then the connection ends
        assertEquals(0, second.bytesUntilClosed(3_000))
        val heldMs = (System.nanoTime() - t0) / 1_000_000
        assertTrue("held for $heldMs ms", heldMs >= config.busyHoldMs - 50)
        waitFor("busy counted") { status.busyRejected == 1 }
        first.readAtLeast(1_000_000)
        assertEquals(1, status.clientsServed)
        assertTrue(status.client?.streaming == true)
        assertTrue(status.client!!.address.isNotEmpty())
    }

    @Test
    fun refusedConnectionsAreNoClientsAndDisturbNobody() {
        startAndListen(config.copy(takeoverIdleMs = 60_000, busyHoldMs = 3_000, maxBusyHeld = 1))
        val c = streamingClient()
        refuse = "it came over mobile data"
        repeat(5) {
            val t0 = System.nanoTime()
            assertEquals(0L, connect().bytesUntilClosed(1_000))
            assertTrue("closed at once", System.nanoTime() - t0 < 500_000_000L)
        }
        c.readAtLeast(100_000)
        assertEquals(1, status.clientsServed)
        assertEquals(0, status.busyRejected)
        assertEquals("logged once", 1, Regex("refused 127.0.0.1:\\d+: it came over mobile data").findAll(log()).count())
        // the one place for a waiting connection is still free
        refuse = null
        connect()
        waitFor("held, not closed at once") { log().contains("held without data") }
    }

    @Test
    fun refusedConnectionsDoNotReplaceAWaitingClient() {
        provider.available = false
        startAndListen(config.copy(deviceWaitTimeoutMs = 3_000))
        connect()
        waitFor("client waits for the stick") { status.client != null }
        val waiting = status.client!!.address
        refuse = "it has a public address"
        assertEquals(0L, connect().bytesUntilClosed(1_000))
        assertEquals(waiting, status.client?.address)
        assertFalse(log().contains("replaces"))
    }

    @Test
    fun withoutTheRestrictionTheFilterIsNotAsked() {
        refuse = "never"
        startAndListen(config.copy(localNetworkOnly = false))
        assertFalse(status.localNetworkOnly)
        streamingClient()
    }

    @Test
    fun busyConnectionsBeyondTheCapAreClosedAtOnce() {
        startAndListen(config.copy(busyHoldMs = 3_000, maxBusyHeld = 2))
        val first = streamingClient()
        val held = List(2) { connect() }
        waitFor("two held") { status.busyRejected == 2 }
        val extra = connect()
        val t0 = System.nanoTime()
        assertEquals(0, extra.bytesUntilClosed(2_000))
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 1_500)
        held.forEach { assertEquals(0, it.available()) }
        first.readAtLeast(500_000)
    }

    @Test
    fun nonReadingClientIsDisconnectedAndNextOneConnects() {
        provider.configure = { it.blockSize = 32 * 1024; it.blockIntervalMs = 1 }
        startAndListen(config.copy(queueCapacity = 64 * 1024))
        // a client that reads the header and then nothing at all
        val lazy = connect(receiveBuffer = 4096)
        assertArrayEquals(header, lazy.readHeader())
        lazy.send(CommandCode.FREQUENCY, 100_000_000) // starts streaming without the grace delay
        waitFor("drops counted") { (status.client?.droppedSamples ?: 0) > 0 }
        assertTrue(status.totalDroppedSamples > 0)
        // USB reading goes on although nobody reads
        val produced = provider.last.bytesProduced.get()
        waitFor("still producing") { provider.last.bytesProduced.get() > produced + 1_000_000 }
        waitFor("stalled client disconnected", 3_000) { status.client == null }
        assertTrue(log().contains("has not read anything"))
        assertEquals(0, status.usbErrors)
        streamingClient()
    }

    @Test
    fun readErrorReopensStickAndSameClientKeepsReceiving() {
        startAndListen()
        val c = streamingClient()
        c.send(CommandCode.FREQUENCY, 162_000_000)
        waitFor("command applied") { provider.last.commands.contains(Command(CommandCode.FREQUENCY, 162_000_000)) }
        val first = provider.last
        first.failNextRead.set(true)
        waitFor("reopened") { provider.opened.size == 2 && status.deviceState == DeviceState.Streaming }
        assertTrue(first.closed)
        assertTrue(first.lost)
        val second = provider.last
        // state restored on the new stick
        assertTrue(second.commands.contains(Command(CommandCode.FREQUENCY, 162_000_000)))
        c.readAtLeast(1_000_000)
        assertTrue(second.bytesProduced.get() > 0)
        assertEquals(1, status.usbErrors)
        assertEquals(1, status.clientsServed)
    }

    @Test
    fun stallIsDetectedAndStickReopened() {
        startAndListen()
        val c = streamingClient()
        val first = provider.last
        first.producing = false
        waitFor("reopened after stall") { provider.opened.size == 2 && status.deviceState == DeviceState.Streaming }
        assertTrue(first.closed)
        assertTrue(log().contains("no samples from the stick"))
        // first in place (step 2), then a device reset, close and reopen
        assertEquals(2, status.usbErrors)
        c.readAtLeast(1_000_000)
    }

    @Test
    fun stickUnpluggedWhileStreamingClientWaitsForItsReturn() {
        startAndListen()
        val c = streamingClient()
        provider.available = false
        provider.last.failNextRead.set(true) // the read fails like with a removed stick
        waitFor("absent") { status.deviceState == DeviceState.Absent }
        assertTrue(status.client != null)
        provider.available = true
        engine.notifyDeviceChanged()
        waitFor("streaming again") { status.deviceState == DeviceState.Streaming }
        c.readAtLeast(1_000_000)
    }

    @Test
    fun noDeviceAtStartAppearsLater() {
        provider.available = false
        // long backoff: only the notification can bring it back quickly
        startAndListen(config.copy(backoffMs = listOf(60_000)))
        waitFor("absent") { status.deviceState == DeviceState.Absent }
        assertTrue(status.listening)
        provider.available = true
        engine.notifyDeviceChanged()
        waitFor("ready") { status.deviceState == DeviceState.Ready }
        streamingClient()
    }

    @Test
    fun noDeviceIsRetriedWithoutNotification() {
        provider.available = false
        startAndListen()
        waitFor("absent") { status.deviceState == DeviceState.Absent }
        provider.available = true
        waitFor("ready after retry") { status.deviceState == DeviceState.Ready }
    }

    @Test
    fun clientWaitsForStickNeverSeenThenIsClosed() {
        provider.available = false
        startAndListen()
        val c = connect()
        assertTrue(c.closedByServer(3_000))
        waitFor("logged") { log().contains("no stick within") }
        // the slot is free again
        provider.available = true
        engine.notifyDeviceChanged()
        streamingClient()
    }

    @Test
    fun clientWaitingForStickGetsHeaderWhenItAppears() {
        provider.available = false
        startAndListen(config.copy(deviceWaitTimeoutMs = 3_000))
        val c = connect()
        Thread.sleep(50)
        provider.available = true
        engine.notifyDeviceChanged()
        assertArrayEquals(header, c.readHeader())
        c.readAtLeast(100_000)
    }

    @Test
    fun knownStickAwayClientGetsHeaderAndWaits() {
        startAndListen()
        waitFor("ready") { status.deviceState == DeviceState.Ready }
        provider.present = false
        provider.available = false
        engine.notifyDeviceChanged()
        waitFor("absent") { status.deviceState == DeviceState.Absent }
        waitFor("closed") { provider.last.closed }
        val c = connect()
        assertArrayEquals(header, c.readHeader())
        c.send(CommandCode.FREQUENCY, 300_000_000) // stored, applied when the stick is back
        waitFor("stored") { status.tuner.frequency == 300_000_000L }
        Thread.sleep(config.deviceWaitTimeoutMs + 100) // longer than the wait for an unknown stick
        provider.present = true
        provider.available = true
        engine.notifyDeviceChanged()
        c.readAtLeast(100_000)
        assertTrue(provider.last.commands.contains(Command(CommandCode.FREQUENCY, 300_000_000)))
    }

    @Test
    fun failingAndSlowCommandsDoNotStopTheStream() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        provider.configure = { d ->
            d.commandHandler = { cmd ->
                if (cmd.code == CommandCode.GAIN.code) {
                    entered.countDown()
                    release.await(10, TimeUnit.SECONDS)
                    -5
                } else {
                    0
                }
            }
        }
        startAndListen()
        val c = streamingClient()
        try {
            c.send(CommandCode.GAIN, 100)
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            // the command is still blocked inside the stick, and the samples keep coming
            c.readAtLeast(2_000_000)
            assertEquals(1L, release.count)
        } finally {
            release.countDown()
        }
        waitFor("failure logged") { log().contains("gain 10.0 dB: failed (-5)") }
        assertEquals(0, status.usbErrors)
        c.readAtLeast(100_000)
    }

    @Test
    fun stopWhileStreamingEndsAllThreads() {
        startAndListen()
        val c = streamingClient()
        assertFalse(engineThreads().isEmpty())
        engine.stop()
        assertTrue(engineThreads().joinToString { it.name }, engineThreads().isEmpty())
        assertTrue(c.closedByServer(2_000))
        assertTrue(provider.last.closed)
        assertFalse(status.running)
        assertEquals(DeviceState.Stopped, status.deviceState)
    }

    @Test
    fun startStopRepeatedly() {
        repeat(3) {
            startAndListen()
            streamingClient()
            engine.stop()
            assertTrue(engineThreads().isEmpty())
        }
        assertEquals(3, provider.opened.size)
        assertTrue(provider.opened.all { it.closed })
    }

    @Test
    fun portInUseIsReportedAndRecoversWhenFreed() {
        val blocker = ServerSocket()
        blocker.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
        val port = blocker.localPort
        try {
            engine.start(config.copy(port = port))
            waitFor("bind error") { status.bindError != null }
            assertFalse(status.listening)
            assertTrue(status.running)
        } finally {
            blocker.close()
        }
        waitFor("listening after the port was freed") { status.listening }
        assertEquals(null, status.bindError)
        assertEquals(port, status.port)
        streamingClient()
    }

    // ---- teardown order (finding: cancel and join first, markLost only after errors) ----

    private fun List<String>.firstIndex(prefix: String) = indexOfFirst { it.startsWith(prefix) }

    @Test
    fun recoveryAfterReadErrorMarksLostAfterTheReadReturned() {
        startAndListen()
        streamingClient()
        val first = provider.last
        first.failNextRead.set(true)
        waitFor("reopened") { provider.opened.size == 2 }
        val e = first.events.toList()
        assertTrue(e.toString(), e.firstIndex("read returned -1") in 0 until e.indexOf("markLost"))
        assertTrue(e.toString(), e.indexOf("markLost") < e.indexOf("close"))
    }

    @Test
    fun stallStopsReadingRecoversInPlaceAndReadsAgain() {
        startAndListen()
        streamingClient()
        val first = provider.last
        // the in-place step gets it going again, so no further stall follows
        first.onRecover = { step ->
            if (step == 2) first.producing = true
            0
        }
        first.producing = false
        waitFor("read again after recovery step 2") { first.reads.get() >= 2 }
        val e = first.events.toList()
        assertTrue(e.toString(), e.indexOf("cancel") in 0 until e.firstIndex("read returned 0"))
        // the start's own step 2, then the in-place one after the read returned
        assertTrue(e.toString(), e.firstIndex("read returned") < e.lastIndexOf("recover 2"))
        assertEquals(e.toString(), 2, e.count { it == "recover 2" })
        // step 2 keeps the stick configured: no close, no markLost, same stick
        assertFalse(e.toString(), e.contains("close"))
        assertFalse(e.toString(), e.contains("markLost"))
        assertEquals(1, provider.opened.size)
    }

    @Test
    fun hangingReadIsMarkedLostOnlyAfterTheCancelTimeout() {
        startAndListen()
        val c = streamingClient()
        val first = provider.last
        first.hang = FakeSdrDevice.Hang.UNTIL_LOST
        first.producing = false
        waitFor("reopened", 8_000) { provider.opened.size == 2 && status.deviceState == DeviceState.Streaming }
        val e = first.events.toList()
        assertTrue(e.toString(), e.indexOf("cancel") in 0 until e.indexOf("markLost"))
        assertTrue(e.toString(), e.indexOf("markLost") < e.firstIndex("read returned"))
        assertTrue(e.toString(), e.firstIndex("read returned") < e.indexOf("close"))
        c.readAtLeast(500_000)
    }

    @Test
    fun clientLeavingStopsReadingWithoutMarkLost() {
        startAndListen()
        val c = streamingClient()
        c.close()
        waitFor("ready") { status.deviceState == DeviceState.Ready }
        engine.stop()
        val e = provider.last.events.toList()
        assertTrue(e.toString(), e.indexOf("cancel") in 0 until e.indexOf("read returned 0"))
        assertTrue(e.toString(), e.indexOf("read returned 0") < e.indexOf("close"))
        assertFalse(e.toString(), e.contains("markLost"))
    }

    // ---- stale samples ----

    @Test
    fun nextClientGetsOnlyFreshSamples() {
        provider.configure = { it.blockSize = 32 * 1024; it.blockIntervalMs = 1 }
        // long timeouts: the stick pauses below without counting as silent
        startAndListen(config.copy(queueCapacity = 256 * 1024, usbStartTimeoutMs = 10_000, usbStallTimeoutMs = 10_000))
        val lazy = connect(receiveBuffer = 4096)
        assertArrayEquals(header, lazy.readHeader())
        lazy.send(CommandCode.FREQUENCY, 100_000_000)
        waitFor("queue full of old samples") { (status.client?.droppedSamples ?: 0) > 0 }
        lazy.close()
        waitFor("slot free") { status.client == null }
        // pause the stick: everything the next client gets must be produced after this point
        val d = provider.last
        d.producing = false
        var seqAtPause = -1L
        waitFor("stick paused") {
            val a = d.seq
            Thread.sleep(20)
            (a == d.seq).also { if (it) seqAtPause = a }
        }
        val c = connect()
        assertArrayEquals(header, c.readHeader())
        c.send(CommandCode.FREQUENCY, 100_000_000)
        waitFor("client streaming") { status.client?.streaming == true }
        d.producing = true
        val data = c.readBytes(100_000)
        if (readWhileIdle) {
            assertEquals(1, d.reads.get()) // the same read the whole time
        } else {
            assertEquals(2, d.reads.get())
            assertEquals(seqAtPause, d.readStartSeq.last())
        }
        val start = seqAtPause
        val tag = d.readTags.last()
        for (i in data.indices) {
            assertEquals("byte $i", ((start + i).toInt() xor tag).toByte(), data[i])
        }
    }

    // ---- dead clients ----

    @Test
    fun clientLeavingWhileWaitingForTheStickIsNoticedAtOnce() {
        provider.available = false
        startAndListen(config.copy(deviceWaitTimeoutMs = 5_000))
        val c = connect()
        waitFor("client registered") { status.client != null }
        c.close()
        waitFor("slot free well before the wait ends", 1_500) { status.client == null }
        assertTrue(log().contains("left before streaming"))
    }

    @Test
    fun newConnectionReplacesAClientThatHasNotStarted() {
        startAndListen(config.copy(probeGraceMs = 5_000))
        waitFor("ready") { status.deviceState == DeviceState.Ready }
        val a = connect()
        assertArrayEquals(header, a.readHeader())
        val b = connect()
        assertArrayEquals(header, b.readHeader())
        assertTrue(a.closedByServer(2_000))
        b.send(CommandCode.FREQUENCY, 100_000_000)
        b.readAtLeast(200_000)
        assertTrue(log().contains("replaces"))
        assertEquals(0, status.busyRejected)
    }

    @Test
    fun newConnectionReplacesAClientIdleWhileTheStickIsAway() {
        startAndListen()
        val a = streamingClient()
        // the stick goes away; nothing is written to a for longer than takeoverIdleMs
        provider.present = false
        provider.available = false
        engine.notifyDeviceChanged()
        waitFor("absent") { status.deviceState == DeviceState.Absent }
        Thread.sleep(config.takeoverIdleMs + 200)
        val b = connect()
        assertArrayEquals(header, b.readHeader())
        b.send(CommandCode.FREQUENCY, 100_000_000)
        assertTrue(a.closedByServer(2_000))
        provider.present = true
        provider.available = true
        engine.notifyDeviceChanged()
        b.readAtLeast(200_000)
        assertTrue(log().contains("nothing sent to it"))
    }

    // ---- driver drops ----

    @Test
    fun driverDropsAreCounted() {
        startAndListen()
        val c = streamingClient()
        provider.last.driverDropped.set(4_000)
        waitFor("counted") { status.totalDroppedSamples >= 2_000 && (status.client?.droppedSamples ?: 0) >= 2_000 }
        c.readAtLeast(100_000)
    }

    // ---- recovery ladder ----

    private val silentConfig = config.copy(silentRetryMs = listOf(60_000))

    private fun recoverySteps() = provider.opened.map { d -> d.events.filter { it.startsWith("recover") } }

    @Test
    fun silentStickWalksTheLadderThenWaitsUntilAttachOrNewClient() {
        provider.configure = { it.producing = false }
        startAndListen(silentConfig)
        val c1 = connect()
        assertArrayEquals(header, c1.readHeader())
        c1.send(CommandCode.FREQUENCY, 100_000_000)
        waitFor("ladder exhausted", 10_000) { provider.opened.size == 2 && provider.opened[1].closed }
        assertTrue(status.recoveryExhausted)
        // stick 1: start (2), silent -> in place (2) and read again, silent -> device reset (3), close
        // stick 2: start (2), silent -> ladder exhausted: device reset (3) again, close, long wait
        assertEquals(
            listOf(
                listOf("recover 2", "recover 2", "recover 3"),
                listOf("recover 2", "recover 3"),
            ),
            recoverySteps(),
        )
        provider.opened.forEach { d ->
            assertFalse(d.events.toString(), d.events.contains("markLost"))
            assertTrue(d.events.toString(), d.events.indexOf("recover 3") < d.events.indexOf("close"))
        }
        assertEquals(2, status.failedRecoveries)
        assertTrue(log().contains("recovery 1 of 2: re-selecting the USB interface: ok"))
        assertTrue(log().contains("recovery 2 of 2: resetting the USB device: ok"))
        assertTrue(log().contains("transfers completed"))
        // the long wait: no reopen by itself
        Thread.sleep(300)
        assertEquals(2, provider.opened.size)
        // a USB event cuts it short
        engine.notifyDeviceChanged()
        waitFor("reopened after attach") { provider.opened.size == 3 }
        waitFor("exhausted again", 5_000) { provider.opened[2].closed }
        // a new client cuts it short too, and gets samples once the stick works again
        provider.configure = {}
        c1.close()
        waitFor("slot free") { status.client == null }
        val c2 = connect()
        assertArrayEquals(header, c2.readHeader())
        c2.send(CommandCode.FREQUENCY, 100_000_000)
        c2.readAtLeast(4_000_000)
        assertEquals(4, provider.opened.size)
        waitFor("recovery over") { status.recoveryStep == 0 && !status.recoveryExhausted }
    }

    @Test
    fun recoveryThatWorksInPlaceKeepsStickAndClient() {
        provider.configure = { d ->
            d.producing = false
            d.onRecover = { step ->
                // the read-start step does not help, the in-place recovery after a silent read does
                if (step == 2 && d.reads.get() >= 1) d.producing = true
                0
            }
        }
        startAndListen()
        val c = connect()
        assertArrayEquals(header, c.readHeader())
        c.send(CommandCode.FREQUENCY, 100_000_000)
        c.readAtLeast(4_000_000)
        assertEquals(1, provider.opened.size)
        assertEquals(listOf(listOf("recover 2", "recover 2")), recoverySteps())
        waitFor("no recovery shown") { status.recoveryStep == 0 && !status.recoveryExhausted }
        assertEquals(1, status.clientsServed)
        assertEquals(0, status.failedRecoveries)
    }

    @Test
    fun recoveryThatWorksAfterTheDeviceResetKeepsTheClient() {
        // the first stick stays silent; the one opened after the device reset delivers
        provider.configure = { d -> d.producing = provider.opened.size >= 1 }
        startAndListen()
        val c = connect()
        assertArrayEquals(header, c.readHeader())
        c.send(CommandCode.FREQUENCY, 100_000_000)
        c.readAtLeast(4_000_000)
        assertEquals(listOf(listOf("recover 2", "recover 2", "recover 3"), listOf("recover 2")), recoverySteps())
        waitFor("no recovery shown") { status.recoveryStep == 0 && !status.recoveryExhausted }
        assertEquals(1, status.clientsServed)
        assertEquals(1, status.failedRecoveries)
    }

    @Test
    fun failingRecoveryStepEscalatesAtOnce() {
        // step 2 fails: straight to the device reset, without another stall wait
        provider.configure = { d ->
            if (provider.opened.isEmpty()) {
                d.producing = false
                d.onRecover = { step -> if (step == 2) -9 else 0 }
            }
        }
        startAndListen()
        val c = connect()
        assertArrayEquals(header, c.readHeader())
        c.send(CommandCode.FREQUENCY, 100_000_000)
        c.readAtLeast(1_000_000)
        // start: step 2 fails, step 1 instead; silent -> in place step 2 fails -> device reset
        assertEquals(listOf("recover 2", "recover 1", "recover 2", "recover 3"), recoverySteps()[0])
        assertEquals(1, provider.opened[0].reads.get())
    }

    @Test
    fun endpointPreparationFailureRecoversAtOnce() {
        provider.configure = { d ->
            if (provider.opened.isEmpty()) d.onRecover = { step -> if (step <= 2) -7 else 0 }
        }
        startAndListen(config.copy(usbStallTimeoutMs = 30_000)) // a stall wait would time the test out
        val c = streamingClient()
        val first = provider.opened[0]
        assertEquals(0, first.reads.get())
        // start: step 2 and step 1 fail -> ladder: in place step 2 fails -> device reset, close
        assertEquals(listOf("recover 2", "recover 1", "recover 2", "recover 3", "close"), first.events.toList())
        assertTrue(log().contains("re-selecting the USB interface failed (-7), clearing the endpoint only"))
        assertTrue(log().contains("preparing the USB endpoint failed (-7)"))
        c.readAtLeast(100_000)
    }

    @Test
    fun goneStickAtReadStartIsTreatedAsRemoved() {
        provider.configure = { d ->
            if (provider.opened.isEmpty()) d.onRecover = { RECOVER_NO_DEVICE }
        }
        startAndListen()
        val c = streamingClient()
        val e = provider.opened[0].events.toList()
        assertEquals(listOf("recover 2", "markLost", "close"), e)
        c.readAtLeast(100_000)
    }

    @Test
    fun silentStartIsRepairedInPlaceWhileTheSameClientWaits() {
        // the first read of the stick starts silent; re-selecting the interface after the
        // short start timeout brings the samples
        provider.configure = { d ->
            d.producing = false
            d.onRecover = { step ->
                if (step == 2 && d.reads.get() >= 1) d.producing = true
                0
            }
        }
        // only the start timeout can fire here
        startAndListen(config.copy(usbStartTimeoutMs = 150, usbStallTimeoutMs = 30_000))
        val c = connect()
        assertArrayEquals(header, c.readHeader())
        c.send(CommandCode.SAMPLE_RATE, 2_400_000)
        c.readAtLeast(1_000_000) // the same socket, never closed
        val d = provider.last
        assertEquals(1, provider.opened.size)
        assertEquals(2, d.reads.get())
        val e = d.events.filter { it != "cancel" }
        assertEquals(listOf("recover 2", "read returned 0", "recover 2"), e.take(3))
        assertFalse(d.events.contains("close"))
        assertEquals(1, status.clientsServed)
        assertTrue(log().contains("no samples in the first 150 ms of the read"))
        assertFalse(log().contains("left"))
        waitFor("recovery over") { status.recoveryStep == 0 }
        // with the defaults the repair (start timeout plus one step) stays well inside the 5 s
        // clients wait for data, and far below the stall timeout of a running stream
        val defaults = ServerConfig()
        assertTrue(defaults.usbStartTimeoutMs * 2 < 5_000)
        assertTrue(defaults.usbStartTimeoutMs < defaults.usbStallTimeoutMs)
    }

    @Test
    fun transferSizeFollowsTheSampleRate() {
        startAndListen(config.copy(startSampleRate = 240_000))
        streamingClient()
        assertEquals(16_384, provider.last.requestedBlockBytes.last())
    }

    // ---- reading while idle (ServerConfig.readWhileIdle) ----

    @Test
    fun idleReadStartsAtOpenAndShowsTheUsbRate() {
        assumeTrue(readWhileIdle)
        startAndListen()
        waitFor("reading without a client") { provider.opened.size == 1 && provider.last.reads.get() == 1 }
        waitFor("idle rate measured") { status.usbSamplesPerSecond > 0.0 }
        assertEquals(DeviceState.Ready, status.deviceState)
        // discarded, not queued, and not counted as dropped
        provider.last.driverDropped.set(10_000)
        waitFor("driver drops collected") { provider.last.driverDropped.get() == 0L }
        assertEquals(0, status.queueBytes)
        assertEquals(0L, status.totalDroppedSamples)
    }

    @Test
    fun idleClientLeavingNeitherCancelsNorRecovers() {
        assumeTrue(readWhileIdle)
        startAndListen()
        val c = streamingClient()
        c.close()
        waitFor("client gone") { status.client == null }
        streamingClient().close()
        waitFor("second client gone") { status.client == null }
        val e = provider.last.events.toList()
        assertEquals(e.toString(), listOf("recover 2"), e.filter { it.startsWith("recover") || it == "cancel" })
        assertEquals(1, provider.last.reads.get())
    }

    @Test
    fun idleSilentStickIsRepairedBeforeAClientArrives() {
        assumeTrue(readWhileIdle)
        provider.configure = { d ->
            d.producing = false
            d.onRecover = { step ->
                if (step == 2 && d.reads.get() >= 1) d.producing = true
                0
            }
        }
        startAndListen()
        waitFor("repaired in place without a client") {
            provider.opened.isNotEmpty() && provider.last.reads.get() == 2 && provider.last.producing
        }
        waitFor("flowing again") { status.recoveryStep == 0 && status.usbSamplesPerSecond > 0.0 }
        assertEquals(1, provider.opened.size)
        assertEquals(0, status.clientsServed)
        assertTrue(log().contains("no samples in the first"))
        // and the first client streams at once
        streamingClient()
    }

    @Test
    fun legacyModeReadsOnlyForAClient() {
        assumeFalse(readWhileIdle)
        startAndListen()
        waitFor("ready") { status.deviceState == DeviceState.Ready }
        Thread.sleep(100)
        assertEquals(0, provider.last.reads.get())
        streamingClient().close()
        waitFor("read stopped") { provider.last.events.contains("cancel") }
    }
}

