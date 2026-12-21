// SPDX-License-Identifier: GPL-2.0-or-later
package live.blackwings.rtltcpserver.service

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.hardware.usb.UsbManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import live.blackwings.rtltcpserver.MainActivity
import live.blackwings.rtltcpserver.R
import live.blackwings.rtltcpserver.core.ServerStatus
import live.blackwings.rtltcpserver.settings.SettingsStore
import live.blackwings.rtltcpserver.usb.UsbSticks
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * The foreground service that keeps the server alive: owns nothing but the run of the
 * process-wide [ServerRuntime] engine, the wake and Wi-Fi locks, the USB and network
 * listeners, the DNS-SD announcement and the notification.
 */
class ServerService : Service() {
    private lateinit var runtime: ServerRuntime
    private lateinit var store: SettingsStore
    private lateinit var nsd: NsdAnnouncer
    private var scope: CoroutineScope? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var receiverRegistered = false
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private val main = Handler(Looper.getMainLooper())
    private var lastNotification: NotificationState? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        runtime = ServerRuntime.get(this)
        store = SettingsStore(this)
        nsd = NsdAnnouncer(this, { msg -> runtime.log.add(msg) }, runtime::setDiscoveryName)
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            store.shouldRun = false
            shutdown()
            stopSelf()
            return START_NOT_STICKY
        }
        // a restart after the process was killed (null intent) only resumes a wanted server
        if (intent == null && !store.shouldRun) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!goForeground()) {
            stopSelf()
            return START_NOT_STICKY
        }
        runtime.setServiceProblem(null)
        store.shouldRun = true
        if (scope == null) startServer()
        return START_STICKY
    }

    override fun onDestroy() {
        shutdown()
        super.onDestroy()
    }

    private fun goForeground(): Boolean = try {
        val first = lastNotification ?: NotificationState.Starting
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(first),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0,
        )
        getSystemService(NotificationManager::class.java)?.cancel(PROBLEM_NOTIFICATION_ID)
        true
    } catch (e: Exception) {
        // ForegroundServiceStartNotAllowedException (API 31+, e.g. a restart after Android
        // killed the process, without the battery exemption) or SecurityException (API 34+, a
        // precondition of the service type is missing)
        runtime.setServiceProblem(getString(R.string.service_start_failed, e.javaClass.simpleName, e.message ?: ""))
        postProblemNotification()
        false
    }

    /** A plain notification that brings the user to the app, where starting is allowed. */
    private fun postProblemNotification() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (!nm.areNotificationsEnabled()) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(PROBLEM_CHANNEL_ID, getString(R.string.notification_channel_problems), NotificationManager.IMPORTANCE_DEFAULT),
            )
        }
        val open = PendingIntent.getActivity(
            this, 2,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val n = NotificationCompat.Builder(this, PROBLEM_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.notif_restart_failed))
            .setStyle(NotificationCompat.BigTextStyle().bigText(getString(R.string.notif_restart_failed)))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        try {
            nm.notify(PROBLEM_NOTIFICATION_ID, n)
        } catch (_: Exception) {
            // not allowed: the problem is still in the app's log
        }
    }

    private fun startServer() {
        val s = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        scope = s
        acquireLocks()
        registerReceivers()
        registerNetworkCallback()
        runtime.refreshAddresses()
        val config = store.load().toConfig()
        // the engine's status does not have the new settings yet
        val starting = ServerStatus(bindAddress = config.bindAddress, localNetworkOnly = config.localNetworkOnly)
        if (runtime.addresses.value.served(starting).isEmpty()) runtime.log.add(NO_NETWORK_LOG)
        updatePowerState(logChanges = false)
        main.postDelayed(networkChanged, NETWORK_POLL_MS)
        val engine = runtime.engine
        runtime.control.execute { engine.start(config) }

        s.launch {
            combine(engine.status, runtime.addresses) { st, a -> NotificationState.of(st, a.served(st)) }
                // the engine is started on the control thread: "stopped" here means "starting"
                .map { if (it == NotificationState.Stopped) NotificationState.Starting else it }
                .distinctUntilChanged()
                .collect { updateNotification(it) }
        }
        s.launch {
            combine(engine.status, runtime.addresses) { st, a ->
                Triple(st.port.takeIf { st.running && st.listening && a.announced(st) }, st.device?.tunerName, st.device?.gainCount)
            }
                .distinctUntilChanged()
                // a change of the tuner alone only updates what the next registration sends
                .collect { (port, tuner, gains) -> nsd.update(port, tuner, gains) }
        }
    }

    /** Idempotent; every exit path comes here. */
    private fun shutdown() {
        val s = scope ?: return
        scope = null
        s.cancel()
        main.removeCallbacksAndMessages(null)
        nsd.stop()
        unregisterNetworkCallback()
        unregisterReceivers()
        val engine = runtime.engine
        runtime.control.execute { engine.stop() }
        releaseLocks()
        lastNotification = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    }

    // ---- locks ----

    // Held exactly as long as the server runs and released in shutdown(), which every exit
    // path (stop action, stopService, onDestroy) goes through: a timeout would end streaming.
    @SuppressLint("WakelockTimeout")
    private fun acquireLocks() {
        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RtlTcpServer:server")?.apply {
            setReferenceCounted(false)
            acquire()
        }
        val wm = applicationContext.getSystemService(WifiManager::class.java)
        // WIFI_MODE_FULL_HIGH_PERF keeps Wi-Fi out of power save with the screen off. From API
        // 34 the platform maps it to WIFI_MODE_FULL_LOW_LATENCY, which only acts while the
        // screen is on and the app is in the foreground, so with the screen off it may do
        // nothing there.
        @Suppress("DEPRECATION")
        wifiLock = wm?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "RtlTcpServer:server")?.apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun releaseLocks() {
        try {
            wakeLock?.takeIf { it.isHeld }?.release()
        } catch (_: Exception) {
        }
        try {
            wifiLock?.takeIf { it.isHeld }?.release()
        } catch (_: Exception) {
        }
        wakeLock = null
        wifiLock = null
    }

    // ---- USB ----

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> runtime.log.add("USB device attached")
                UsbManager.ACTION_USB_DEVICE_DETACHED -> runtime.log.add("USB device detached")
                UsbSticks.ACTION_USB_PERMISSION -> runtime.log.add(
                    if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) {
                        "USB permission granted"
                    } else {
                        "USB permission denied"
                    },
                )
            }
            runtime.engine.notifyDeviceChanged()
        }
    }

    private fun registerReceivers() {
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(UsbSticks.ACTION_USB_PERMISSION)
        }
        // not exported: the USB broadcasts come from the system, the permission result from our
        // own PendingIntent; no other app may poke the server
        ContextCompat.registerReceiver(this, usbReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        // Doze and battery saver: system broadcasts, only for the log and the on-screen hint
        val powerFilter = IntentFilter().apply {
            addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
            addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
        }
        ContextCompat.registerReceiver(this, powerReceiver, powerFilter, ContextCompat.RECEIVER_NOT_EXPORTED)
        receiverRegistered = true
    }

    private val powerReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = updatePowerState(logChanges = true)
    }

    private fun updatePowerState(logChanges: Boolean) {
        val pm = getSystemService(PowerManager::class.java) ?: return
        val idle = pm.isDeviceIdleMode
        val save = pm.isPowerSaveMode
        if (logChanges) {
            if (idle != runtime.deviceIdle.value) {
                runtime.log.add(if (idle) "Android entered Doze (deep sleep)" else "Android left Doze")
            }
            if (save != runtime.powerSave.value) {
                runtime.log.add(if (save) "battery saver on" else "battery saver off")
            }
        } else {
            if (idle) runtime.log.add("Android is in Doze (deep sleep)")
            if (save) runtime.log.add("battery saver is on")
        }
        runtime.setPowerState(idle, save)
    }

    private fun unregisterReceivers() {
        if (!receiverRegistered) return
        receiverRegistered = false
        try {
            unregisterReceiver(powerReceiver)
        } catch (_: Exception) {
        }
        try {
            unregisterReceiver(usbReceiver)
        } catch (_: Exception) {
        }
    }

    // ---- network ----

    private val networkChanged: Runnable = Runnable {
        if (scope == null) return@Runnable // shut down; ends the polling too
        val status = runtime.engine.status.value
        val addressesBefore = runtime.addresses.value
        runtime.refreshAddresses()
        val addressesNow = runtime.addresses.value
        val before = addressesBefore.served(status)
        val now = addressesNow.served(status)
        if (now != before) {
            runtime.log.add(
                when {
                    now.isEmpty() -> NO_NETWORK_LOG
                    before.isEmpty() -> "network is back: ${now.joinToString()}"
                    else -> "network addresses: ${now.joinToString()}"
                },
            )
        }
        // Announce again on the new network (or retry a failed announcement now). When the first
        // local address comes or the last one goes, the collector in startServer does it.
        if (addressesNow.local != addressesBefore.local &&
            addressesBefore.announced(status) && addressesNow.announced(status)
        ) {
            nsd.networkChanged()
        }
        // the phone's own hotspot and USB tethering come and go without a network callback
        scheduleNetworkCheck(NETWORK_POLL_MS)
    }

    private fun registerNetworkCallback() {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = scheduleNetworkCheck()
            override fun onLost(network: Network) = scheduleNetworkCheck()
            override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) = scheduleNetworkCheck()
        }
        // all networks, including local ones without internet access
        val request = NetworkRequest.Builder()
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        try {
            cm.registerNetworkCallback(request, cb)
            networkCallback = cb
        } catch (e: Exception) {
            runtime.log.add("cannot watch network changes: ${e.message}")
        }
    }

    /** Callbacks come in bursts on a binder thread; settle for a second on the main thread. */
    private fun scheduleNetworkCheck(delayMs: Long = NETWORK_SETTLE_MS) {
        main.removeCallbacks(networkChanged)
        main.postDelayed(networkChanged, delayMs)
    }

    private fun unregisterNetworkCallback() {
        val cb = networkCallback ?: return
        networkCallback = null
        try {
            getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb)
        } catch (_: Exception) {
        }
    }

    // ---- notification ----

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(CHANNEL_ID, getString(R.string.notification_channel), NotificationManager.IMPORTANCE_LOW).apply {
            setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
    }

    private fun updateNotification(state: NotificationState) {
        if (scope == null || state == lastNotification) return
        lastNotification = state
        try {
            getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, buildNotification(state))
        } catch (_: Exception) {
            // no notification permission: the service keeps running anyway
        }
    }

    private fun buildNotification(state: NotificationState): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, ServerService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(state.describe(resources))
            .setContentIntent(open)
            .addAction(0, getString(R.string.notif_action_stop), stop)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    companion object {
        private const val ACTION_START = "live.blackwings.rtltcpserver.START"
        private const val ACTION_STOP = "live.blackwings.rtltcpserver.STOP"
        private const val CHANNEL_ID = "server"
        private const val NOTIFICATION_ID = 1
        private const val PROBLEM_CHANNEL_ID = "problems"
        private const val PROBLEM_NOTIFICATION_ID = 2
        private const val NETWORK_SETTLE_MS = 1_000L
        private const val NETWORK_POLL_MS = 10_000L
        private const val NO_NETWORK_LOG = "No local network — Wi-Fi is off or Android suspended it"

        /** Starts (or resumes) the server; false if Android did not allow it (logged). */
        fun start(context: Context): Boolean = try {
            ContextCompat.startForegroundService(context, Intent(context, ServerService::class.java).setAction(ACTION_START))
            true
        } catch (e: Exception) {
            // e.g. ForegroundServiceStartNotAllowedException when started from the background
            ServerRuntime.get(context).setServiceProblem(
                context.getString(R.string.service_start_failed, e.javaClass.simpleName, e.message ?: ""),
            )
            false
        }

        /** Stops the server and remembers that it should not run. */
        // lint (AGP 8.9) takes the new Intent for a lambda that must be the same instance;
        // stopService matches the service by component, not by Intent instance
        @SuppressLint("ImplicitSamInstance")
        fun stop(context: Context) {
            SettingsStore(context).shouldRun = false
            context.stopService(Intent(context, ServerService::class.java))
        }
    }
}
