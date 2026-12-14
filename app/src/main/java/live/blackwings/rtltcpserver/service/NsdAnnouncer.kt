// SPDX-License-Identifier: GPL-2.0-or-later
package live.blackwings.rtltcpserver.service

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper

/**
 * Announces the server with DNS-SD (mDNS) as `_rtl_tcp._tcp`, so clients on the same network
 * find it by itself. Failures are logged and retried (after 5 s, 15 s, then every 60 s, and at
 * once on a network change), never fatal.
 *
 * Sequencing: one registration at a time; before registering again (new port, network change)
 * the old one is unregistered and its onServiceUnregistered awaited (or a timeout), because
 * registering the same name while the old one is still there yields "name (2)". TXT attributes
 * (tuner, gain steps) are sent only if known at registration time; learning them later does not
 * re-register, for the same reason. All state is guarded by one lock: the callbacks arrive on
 * another thread (below API 33 on NsdManager's own thread).
 */
class NsdAnnouncer internal constructor(
    private val registrar: Registrar,
    private val scheduler: Scheduler,
    private val serviceName: String,
    private val log: (String) -> Unit,
    private val onName: (String?) -> Unit,
) {
    constructor(context: Context, log: (String) -> Unit, onName: (String?) -> Unit) :
        this(AndroidRegistrar(context), HandlerScheduler(), NAME_PREFIX + Build.MODEL, log, onName)

    data class Txt(val tunerName: String?, val gainCount: Int?)

    interface Callbacks {
        fun registered(name: String)
        fun registrationFailed(errorCode: Int)
        fun unregistered()
    }

    /** The NsdManager operations; faked in tests. */
    interface Registrar {
        /** Starts a registration and returns a token for [unregister]; may throw. */
        fun register(name: String, type: String, port: Int, txt: Txt, callbacks: Callbacks): Any
        fun unregister(token: Any)
    }

    fun interface Cancellable {
        fun cancel()
    }

    interface Scheduler {
        fun schedule(delayMs: Long, task: () -> Unit): Cancellable
    }

    private enum class Phase { IDLE, REGISTERING, REGISTERED, UNREGISTERING, WAITING_RETRY }

    private val lock = Any()
    private var phase = Phase.IDLE
    private var desiredPort: Int? = null
    private var registeredPort: Int? = null
    private var txt = Txt(null, null)
    private var token: Any? = null
    private var currentCb: Cb? = null
    private var unregisteringCb: Cb? = null
    private var again = false
    private var failures = 0
    private var retryTask: Cancellable? = null
    private var unregisterTimeout: Cancellable? = null

    /** Announce [port] (null: withdraw). The TXT values are used from the next registration on. */
    fun update(port: Int?, tunerName: String?, gainCount: Int?) = synchronized(lock) {
        txt = Txt(tunerName, gainCount)
        if (port == desiredPort) return@synchronized
        desiredPort = port
        failures = 0
        cancelRetry()
        step()
    }

    /** The network changed: retry a failed announcement now, renew a working one. */
    fun networkChanged() = synchronized(lock) {
        when (phase) {
            Phase.WAITING_RETRY -> {
                cancelRetry()
                step()
            }
            Phase.REGISTERING, Phase.REGISTERED -> {
                again = true
                step()
            }
            Phase.IDLE, Phase.UNREGISTERING -> Unit
        }
    }

    fun stop() = synchronized(lock) {
        update(null, txt.tunerName, txt.gainCount)
    }

    /** Under [lock]: moves towards "registered on desiredPort" (or nothing). */
    private fun step() {
        when (phase) {
            Phase.UNREGISTERING, Phase.WAITING_RETRY -> Unit // continues on callback or timer
            Phase.REGISTERING, Phase.REGISTERED ->
                if (registeredPort != desiredPort || again) startUnregister()
            Phase.IDLE -> desiredPort?.let { startRegister(it) }
        }
    }

    private fun startRegister(port: Int) {
        again = false
        val cb = Cb()
        currentCb = cb
        registeredPort = port
        phase = Phase.REGISTERING
        try {
            token = registrar.register(serviceName, SERVICE_TYPE, port, txt, cb)
        } catch (e: Exception) {
            log("network announcement failed: ${e.message}")
            failed()
        }
    }

    private fun failed() {
        currentCb = null
        token = null
        registeredPort = null
        onName(null)
        val delay = RETRY_MS[minOf(failures, RETRY_MS.size - 1)]
        failures++
        phase = Phase.WAITING_RETRY
        retryTask = scheduler.schedule(delay) {
            synchronized(lock) {
                if (phase == Phase.WAITING_RETRY) {
                    retryTask = null
                    phase = Phase.IDLE
                    step()
                }
            }
        }
    }

    private fun cancelRetry() {
        retryTask?.cancel()
        retryTask = null
        if (phase == Phase.WAITING_RETRY) phase = Phase.IDLE
    }

    private fun startUnregister() {
        val cb = currentCb
        val t = token
        currentCb = null
        unregisteringCb = cb
        phase = Phase.UNREGISTERING
        onName(null)
        if (t == null || cb == null) {
            finishUnregister()
            return
        }
        unregisterTimeout = scheduler.schedule(UNREGISTER_TIMEOUT_MS) {
            synchronized(lock) { if (unregisteringCb === cb) finishUnregister() }
        }
        try {
            registrar.unregister(t)
        } catch (_: Exception) {
            finishUnregister()
        }
    }

    private fun finishUnregister() {
        unregisterTimeout?.cancel()
        unregisterTimeout = null
        unregisteringCb = null
        token = null
        registeredPort = null
        phase = Phase.IDLE
        step()
    }

    private inner class Cb : Callbacks {
        override fun registered(name: String) = synchronized(lock) {
            if (currentCb !== this) return@synchronized
            phase = Phase.REGISTERED
            failures = 0
            // the system may have renamed it to resolve a conflict
            onName(name)
            log("announced on the network as \"$name\"")
        }

        override fun registrationFailed(errorCode: Int) = synchronized(lock) {
            when {
                unregisteringCb === this -> finishUnregister()
                currentCb === this -> {
                    log("network announcement failed (error $errorCode), retrying")
                    failed()
                }
            }
        }

        override fun unregistered() = synchronized(lock) {
            if (unregisteringCb === this) finishUnregister()
        }
    }

    private class AndroidRegistrar(context: Context) : Registrar {
        private val nsd: NsdManager? = context.applicationContext.getSystemService(NsdManager::class.java)

        override fun register(name: String, type: String, port: Int, txt: Txt, callbacks: Callbacks): Any {
            val manager = nsd ?: throw IllegalStateException("network service discovery is not available")
            val info = NsdServiceInfo().apply {
                serviceName = name
                serviceType = type
                setPort(port)
                txt.tunerName?.let { setAttribute("tuner", it) }
                txt.gainCount?.let { setAttribute("gains", it.toString()) }
            }
            val listener = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(info: NsdServiceInfo) = callbacks.registered(info.serviceName)
                override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) = callbacks.registrationFailed(errorCode)
                override fun onServiceUnregistered(info: NsdServiceInfo) = callbacks.unregistered()
                override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) = callbacks.unregistered()
            }
            manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
            return listener
        }

        override fun unregister(token: Any) {
            nsd?.unregisterService(token as NsdManager.RegistrationListener)
        }
    }

    private class HandlerScheduler : Scheduler {
        private val handler = Handler(Looper.getMainLooper())
        override fun schedule(delayMs: Long, task: () -> Unit): Cancellable {
            val r = Runnable(task)
            handler.postDelayed(r, delayMs)
            return Cancellable { handler.removeCallbacks(r) }
        }
    }

    companion object {
        const val SERVICE_TYPE = "_rtl_tcp._tcp"
        const val NAME_PREFIX = "rtl_tcp on "
        internal val RETRY_MS = listOf(5_000L, 15_000L, 60_000L)
        internal const val UNREGISTER_TIMEOUT_MS = 3_000L
    }
}
