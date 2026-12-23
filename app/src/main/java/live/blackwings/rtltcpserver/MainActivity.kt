// SPDX-License-Identifier: GPL-2.0-or-later
package live.blackwings.rtltcpserver

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import live.blackwings.rtltcpserver.service.ServerRuntime
import live.blackwings.rtltcpserver.service.ServerService
import live.blackwings.rtltcpserver.settings.SettingsStore
import live.blackwings.rtltcpserver.ui.MainScreen
import live.blackwings.rtltcpserver.ui.ScreenActions
import live.blackwings.rtltcpserver.ui.ScreenState

/** The one screen. Also the target of USB attach intents (so Android can remember the stick). */
class MainActivity : ComponentActivity() {
    private lateinit var runtime: ServerRuntime
    private lateinit var store: SettingsStore

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        runtime = ServerRuntime.get(this)
        store = SettingsStore(this)
        handleIntent(intent)
        setContent { AppTheme { Screen() } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        runtime.refreshAddresses()
        // the server should run but is not (e.g. Android refused a start from the background):
        // from the foreground it is allowed
        if (store.shouldRun && !runtime.engine.isRunning) ServerService.start(this)
    }

    /** A stick was plugged in: only tell the engine; start nothing unless the server should run. */
    private fun handleIntent(intent: Intent?) {
        if (intent?.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) {
            // the running service logs it itself; the engine is told in any case, because the
            // USB permission can come with this intent
            if (!runtime.engine.isRunning) runtime.log.add("USB device attached")
            runtime.engine.notifyDeviceChanged()
        }
    }

    private fun batteryExempt(): Boolean =
        getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(packageName) ?: true

    // The app's core function is a server on the local network that streams for hours with the
    // screen off; Doze would cut its network access, so the user is offered the exemption.
    @SuppressLint("BatteryLife")
    private fun requestBatteryExemption() {
        try {
            startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, "package:$packageName".toUri()),
            )
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    private fun versionName(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: ""
    } catch (_: Exception) {
        ""
    }

    @Composable
    private fun Screen() {
        val status by runtime.engine.status.collectAsStateWithLifecycle()
        val log by runtime.log.entries.collectAsStateWithLifecycle()
        val addresses by runtime.addresses.collectAsStateWithLifecycle()
        val discoveryName by runtime.discoveryName.collectAsStateWithLifecycle()
        val problem by runtime.serviceProblem.collectAsStateWithLifecycle()
        val idle by runtime.deviceIdle.collectAsStateWithLifecycle()
        val powerSave by runtime.powerSave.collectAsStateWithLifecycle()
        var exempt by remember { mutableStateOf(batteryExempt()) }
        var settings by remember { mutableStateOf(store.load()) }
        LifecycleResumeEffect(Unit) {
            exempt = batteryExempt()
            onPauseOrDispose { }
        }
        val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
            // the server runs either way; without the permission the notification is just hidden
            ServerService.start(this)
        }
        val actions = remember {
            ScreenActions(
                start = {
                    store.shouldRun = true
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                        ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                    ) {
                        notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                    } else {
                        ServerService.start(this)
                    }
                },
                stop = { ServerService.stop(this) },
                requestBatteryExemption = ::requestBatteryExemption,
                grantUsbPermission = {
                    runtime.control.execute { runtime.sticks.requestPermission(force = true) }
                },
                clearLog = { runtime.log.clear() },
                saveSettings = {
                    store.save(it)
                    settings = it
                },
            )
        }
        // while stopped: what the next start will serve
        val config = settings.toConfig()
        val shown = if (status.running) {
            status
        } else {
            status.copy(port = config.port, bindAddress = config.bindAddress, localNetworkOnly = config.localNetworkOnly)
        }
        MainScreen(
            ScreenState(
                status = shown,
                log = log,
                addresses = addresses.served(shown),
                allAddresses = addresses.all,
                discoveryName = discoveryName,
                serviceProblem = problem,
                batteryExempt = exempt,
                powerRestricted = idle || powerSave,
                settings = settings,
                versionName = remember { versionName() },
            ),
            actions,
        )
    }
}

@Composable
private fun AppTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val context = LocalContext.current
    val colors = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        dark -> darkColorScheme()
        else -> lightColorScheme()
    }
    MaterialTheme(colorScheme = colors, content = content)
}
