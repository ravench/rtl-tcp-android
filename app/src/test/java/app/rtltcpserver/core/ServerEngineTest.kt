// SPDX-License-Identifier: GPL-2.0-or-later
package app.rtltcpserver.core

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket

class ServerEngineTest {
    private val provider = FakeProvider()
    private val engine = ServerEngine(provider)
    private val clients = mutableListOf<TestClient>()

    private val config = ServerConfig(
        port = 0,
        bindAddress = "127.0.0.1",
        queueCapacity = 1 shl 20,
        clientStallTimeoutMs = 600,
        usbStallTimeoutMs = 300,
        deviceWaitTimeoutMs = 400,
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
        assertEquals(1, provider.last.resets.get())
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
                Command(CommandCode.SAMPLE_RATE, 2_048_000),
                Command(CommandCode.FREQUENCY, 433_920_000),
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
        assertTrue(provider.last.reads.get() >= 5)
        assertTrue(status.listening)
    }

    @Test
    fun discoveryProbeDoesNotStartTheStick() {
        startAndListen(config.copy(probeGraceMs = 300))
        waitFor("stick ready") { status.deviceState == DeviceState.Ready }
        val c = connect()
        assertArrayEquals(header, c.readHeader())
        c.close()
        waitFor("probe logged") { log().contains("left after the header") }
        assertEquals(0, provider.last.reads.get())
        assertEquals(DeviceState.Ready, status.deviceState)
        // and the next real client works
        streamingClient()
    }

    @Test
    fun secondClientWhileBusyGetsHeaderAndCloseFirstKeepsStreaming() {
        startAndListen()
        val first = streamingClient()
        val second = connect()
        assertArrayEquals(header, second.readHeader())
        assertTrue("busy client closed", second.closedByServer(2_000))
        waitFor("busy counted") { status.busyRejected == 1 }
        first.readAtLeast(1_000_000)
        assertEquals(1, status.clientsServed)
        assertTrue(status.client?.streaming == true)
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
        assertEquals(1, status.usbErrors)
        c.readAtLeast(1_000_000)
    }

    @Test
    fun stickUnpluggedWhileStreamingClientWaitsForItsReturn() {
        startAndListen()
        val c = streamingClient()
        provider.available = false
        provider.last.lost = true // reads fail like a removed stick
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
        assertTrue(provider.last.closed)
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
        provider.configure = { d ->
            d.commandHandler = { cmd ->
                if (cmd.code == CommandCode.GAIN.code) {
                    Thread.sleep(200)
                    -5
                } else {
                    0
                }
            }
        }
        startAndListen()
        val c = streamingClient()
        repeat(3) { c.send(CommandCode.GAIN, 100) }
        val t0 = System.nanoTime()
        c.readAtLeast(2_000_000)
        assertTrue("samples kept flowing during the slow commands", (System.nanoTime() - t0) / 1_000_000 < 600)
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
}
