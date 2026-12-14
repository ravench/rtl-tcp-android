// SPDX-License-Identifier: GPL-2.0-or-later
package live.blackwings.rtltcpserver.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NsdAnnouncerTest {
    private class Reg(val port: Int, val txt: NsdAnnouncer.Txt, val cb: NsdAnnouncer.Callbacks)

    private class FakeRegistrar : NsdAnnouncer.Registrar {
        val calls = mutableListOf<String>()
        val regs = mutableListOf<Reg>()
        override fun register(name: String, type: String, port: Int, txt: NsdAnnouncer.Txt, callbacks: NsdAnnouncer.Callbacks): Any {
            calls.add("register $port")
            assertEquals("_rtl_tcp._tcp", type)
            val r = Reg(port, txt, callbacks)
            regs.add(r)
            return r
        }
        override fun unregister(token: Any) {
            calls.add("unregister ${(token as Reg).port}")
        }
        val last get() = regs.last()
    }

    /** Runs tasks only when the test advances the clock. */
    private class ManualScheduler : NsdAnnouncer.Scheduler {
        var now = 0L
        val tasks = mutableListOf<Pair<Long, () -> Unit>>()
        override fun schedule(delayMs: Long, task: () -> Unit): NsdAnnouncer.Cancellable {
            val entry = (now + delayMs) to task
            tasks.add(entry)
            return NsdAnnouncer.Cancellable { tasks.remove(entry) }
        }
        fun advance(ms: Long) {
            now += ms
            while (true) {
                val due = tasks.filter { it.first <= now }.minByOrNull { it.first } ?: return
                tasks.remove(due)
                due.second()
            }
        }
    }

    private val reg = FakeRegistrar()
    private val sched = ManualScheduler()
    private val log = mutableListOf<String>()
    private var name: String? = null
    private val nsd = NsdAnnouncer(reg, sched, "rtl_tcp on Phone", { log.add(it) }, { name = it })

    @Test
    fun registersOnceAndReportsTheName() {
        nsd.update(1234, null, null)
        assertEquals(listOf("register 1234"), reg.calls)
        assertNull(name)
        reg.last.cb.registered("rtl_tcp on Phone (2)")
        assertEquals("rtl_tcp on Phone (2)", name)
    }

    @Test
    fun learningTheTunerDoesNotReRegister() {
        nsd.update(1234, null, null)
        reg.last.cb.registered("rtl_tcp on Phone")
        nsd.update(1234, "R820T", 29)
        assertEquals(listOf("register 1234"), reg.calls)
        // but the next registration carries it
        nsd.update(5555, "R820T", 29)
        reg.regs[0].cb.unregistered()
        assertEquals(NsdAnnouncer.Txt("R820T", 29), reg.last.txt)
    }

    @Test
    fun portChangeWaitsForTheUnregistration() {
        nsd.update(1234, "R820T", 29)
        reg.last.cb.registered("rtl_tcp on Phone")
        nsd.update(5555, "R820T", 29)
        assertEquals(listOf("register 1234", "unregister 1234"), reg.calls)
        assertNull(name)
        reg.regs[0].cb.unregistered()
        assertEquals(listOf("register 1234", "unregister 1234", "register 5555"), reg.calls)
    }

    @Test
    fun unregistrationTimeoutDoesNotBlockForever() {
        nsd.update(1234, null, null)
        reg.last.cb.registered("x")
        nsd.update(5555, null, null)
        sched.advance(NsdAnnouncer.UNREGISTER_TIMEOUT_MS)
        assertEquals("register 5555", reg.calls.last())
        // a late callback of the old registration changes nothing
        reg.regs[0].cb.unregistered()
        reg.regs[0].cb.registered("old")
        assertEquals(3, reg.calls.size)
        assertNull(name)
    }

    @Test
    fun failureIsRetriedWithBackoff() {
        nsd.update(1234, null, null)
        reg.last.cb.registrationFailed(3)
        assertEquals(1, reg.calls.size)
        sched.advance(4_999)
        assertEquals(1, reg.calls.size)
        sched.advance(1)
        assertEquals(2, reg.calls.size)
        reg.last.cb.registrationFailed(3)
        sched.advance(15_000)
        assertEquals(3, reg.calls.size)
        reg.last.cb.registrationFailed(3)
        sched.advance(59_999)
        assertEquals(3, reg.calls.size)
        sched.advance(1)
        assertEquals(4, reg.calls.size)
        reg.last.cb.registered("ok")
        assertEquals("ok", name)
    }

    @Test
    fun networkChangeRetriesAFailureAtOnce() {
        nsd.update(1234, null, null)
        reg.last.cb.registrationFailed(0)
        nsd.networkChanged()
        assertEquals(listOf("register 1234", "register 1234"), reg.calls)
        assertEquals(0, sched.tasks.size)
    }

    @Test
    fun networkChangeRenewsAWorkingAnnouncement() {
        nsd.update(1234, null, null)
        reg.last.cb.registered("x")
        nsd.networkChanged()
        assertEquals(listOf("register 1234", "unregister 1234"), reg.calls)
        reg.regs[0].cb.unregistered()
        assertEquals("register 1234", reg.calls.last())
    }

    @Test
    fun stopWithdrawsAndCancelsRetries() {
        nsd.update(1234, null, null)
        reg.last.cb.registrationFailed(0)
        nsd.stop()
        sched.advance(100_000)
        assertEquals(listOf("register 1234"), reg.calls)
        nsd.update(1234, null, null)
        reg.last.cb.registered("x")
        nsd.stop()
        assertEquals("unregister 1234", reg.calls.last())
        reg.last.cb.unregistered()
        assertNull(name)
        assertEquals("unregister 1234", reg.calls.last())
    }

    @Test
    fun throwingRegistrarIsRetried() {
        val throwing = object : NsdAnnouncer.Registrar {
            var n = 0
            override fun register(name: String, type: String, port: Int, txt: NsdAnnouncer.Txt, callbacks: NsdAnnouncer.Callbacks): Any {
                n++
                throw IllegalStateException("no NSD")
            }
            override fun unregister(token: Any) = Unit
        }
        val a = NsdAnnouncer(throwing, sched, "n", { log.add(it) }, {})
        a.update(1, null, null)
        sched.advance(5_000)
        assertEquals(2, throwing.n)
    }
}
