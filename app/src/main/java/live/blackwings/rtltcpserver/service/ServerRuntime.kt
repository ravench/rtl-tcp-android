// SPDX-License-Identifier: GPL-2.0-or-later
package live.blackwings.rtltcpserver.service

import android.content.Context
import android.util.Log
import live.blackwings.rtltcpserver.core.EventLog
import live.blackwings.rtltcpserver.core.LocalNetworkRule
import live.blackwings.rtltcpserver.core.ServerEngine
import live.blackwings.rtltcpserver.usb.UsbSticks
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * The one engine of the process and what the screen needs besides its status. The service
 * drives it; the activity only observes (and forwards USB notices), no binding needed.
 */
class ServerRuntime private constructor(context: Context) {
    val log = EventLog().apply {
        listener = { Log.i(TAG, it.message) }
    }
    val sticks = UsbSticks(context) { log.add(it) }
    private val networks = PhoneNetworks(context)
    val engine = ServerEngine(sticks, log, LocalNetworkRule(networks::interfaces))

    /** Start and stop block while threads end; they run here, in order, off the main thread. */
    val control: ExecutorService = Executors.newSingleThreadExecutor { r -> Thread(r, "rtltcp-control").apply { isDaemon = true } }

    private val _addresses = MutableStateFlow(PhoneAddresses())
    /** Up, non-loopback IPv4 addresses of this device. */
    val addresses: StateFlow<PhoneAddresses> = _addresses.asStateFlow()

    private val _discoveryName = MutableStateFlow<String?>(null)
    /** The DNS-SD name as registered (null while not announced). */
    val discoveryName: StateFlow<String?> = _discoveryName.asStateFlow()

    private val _deviceIdle = MutableStateFlow(false)
    /** Android is in Doze (deep idle); kept up to date while the service runs. */
    val deviceIdle: StateFlow<Boolean> = _deviceIdle.asStateFlow()

    private val _powerSave = MutableStateFlow(false)
    /** Battery saver is on; kept up to date while the service runs. */
    val powerSave: StateFlow<Boolean> = _powerSave.asStateFlow()

    fun setPowerState(idle: Boolean, powerSave: Boolean) {
        _deviceIdle.value = idle
        _powerSave.value = powerSave
    }

    private val _serviceProblem = MutableStateFlow<String?>(null)
    /** Why the service could not start (e.g. not allowed from the background); null if fine. */
    val serviceProblem: StateFlow<String?> = _serviceProblem.asStateFlow()

    fun refreshAddresses() {
        // unreadable for a moment: keep the last ones
        networks.interfaces()?.let { _addresses.value = NetAddresses.of(it) }
    }

    fun setDiscoveryName(name: String?) {
        _discoveryName.value = name
    }

    fun setServiceProblem(problem: String?) {
        _serviceProblem.value = problem
        problem?.let { log.add(it) }
    }

    companion object {
        private const val TAG = "RtlTcpServer"

        @Volatile private var instance: ServerRuntime? = null

        fun get(context: Context): ServerRuntime =
            instance ?: synchronized(this) {
                instance ?: ServerRuntime(context.applicationContext).also { instance = it }
            }
    }
}
