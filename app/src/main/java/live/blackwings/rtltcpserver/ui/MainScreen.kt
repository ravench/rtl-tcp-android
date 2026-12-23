// SPDX-License-Identifier: GPL-2.0-or-later
package live.blackwings.rtltcpserver.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import live.blackwings.rtltcpserver.R
import live.blackwings.rtltcpserver.core.DeviceState
import live.blackwings.rtltcpserver.core.Format
import live.blackwings.rtltcpserver.core.LogEntry
import live.blackwings.rtltcpserver.core.ServerStatus
import live.blackwings.rtltcpserver.service.NetAddresses
import live.blackwings.rtltcpserver.service.NotificationState
import live.blackwings.rtltcpserver.service.describe
import live.blackwings.rtltcpserver.settings.Parsed
import live.blackwings.rtltcpserver.settings.ServerSettings
import live.blackwings.rtltcpserver.settings.SettingError
import live.blackwings.rtltcpserver.settings.SettingsValidation
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Everything the screen shows, collected by the activity. */
data class ScreenState(
    val status: ServerStatus,
    val log: List<LogEntry>,
    /** Where clients reach the server as it runs. */
    val addresses: List<String>,
    /** All of the phone's addresses, to pick one from. */
    val allAddresses: List<String>,
    val discoveryName: String?,
    val serviceProblem: String?,
    val batteryExempt: Boolean,
    /** Doze or battery saver is active. */
    val powerRestricted: Boolean,
    val settings: ServerSettings,
    val versionName: String,
)

class ScreenActions(
    val start: () -> Unit,
    val stop: () -> Unit,
    val requestBatteryExemption: () -> Unit,
    val grantUsbPermission: () -> Unit,
    val clearLog: () -> Unit,
    val saveSettings: (ServerSettings) -> Unit,
)

@Composable
fun MainScreen(state: ScreenState, actions: ScreenActions) {
    Scaffold { padding ->
        Column(
            Modifier
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Header(state, actions)
            if (!state.batteryExempt) BatteryCard(actions)
            ServerSection(state)
            StickSection(state, actions)
            if (state.status.running) StreamSection(state.status)
            LogSection(state.log, actions)
            SettingsSection(state.settings, state.status.running, state.allAddresses, actions)
            AboutSection(state.versionName)
        }
    }
}

@Composable
private fun Header(state: ScreenState, actions: ScreenActions) {
    val res = LocalContext.current.resources
    val running = state.status.running
    val words = NotificationState.of(state.status, state.addresses).describe(res)
    val switchDescription = stringResource(if (running) R.string.server_switch_on else R.string.server_switch_off)
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineSmall)
                    Text(words, style = MaterialTheme.typography.bodyLarge)
                }
                Spacer(Modifier.width(12.dp))
                Switch(
                    checked = running,
                    onCheckedChange = { if (it) actions.start() else actions.stop() },
                    modifier = Modifier.semantics { contentDescription = switchDescription },
                )
            }
            state.serviceProblem?.let {
                Spacer(Modifier.padding(4.dp))
                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

@Composable
private fun BatteryCard(actions: ScreenActions) {
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
    ) {
        Column(Modifier.padding(16.dp)) {
            Text(stringResource(R.string.battery_title), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.battery_text), style = MaterialTheme.typography.bodyMedium)
            Button(onClick = actions.requestBatteryExemption, modifier = Modifier.padding(top = 8.dp)) {
                Text(stringResource(R.string.battery_button))
            }
        }
    }
}

@Composable
internal fun Section(title: String, content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            content()
        }
    }
}

@Composable
private fun Field(label: String, value: String, selectable: Boolean = false) {
    Row {
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(0.42f),
        )
        Spacer(Modifier.width(8.dp))
        val text = @Composable { Text(value, style = MaterialTheme.typography.bodyMedium) }
        Column(Modifier.weight(0.58f)) {
            if (selectable) SelectionContainer { text() } else text()
        }
    }
}

private fun time(ms: Long): String = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(ms))

@Composable
private fun ServerSection(state: ScreenState) {
    val st = state.status
    Section(stringResource(R.string.section_server)) {
        val addresses = NetAddresses.listening(state.addresses, st.bindAddress, st.port)
        Field(
            stringResource(R.string.label_addresses),
            if (addresses.isEmpty()) stringResource(R.string.no_network) else addresses.joinToString("\n"),
            selectable = true,
        )
        st.bindError?.let { Field(stringResource(R.string.label_bind_error), it) }
        if (state.powerRestricted && !state.batteryExempt) {
            Text(
                stringResource(R.string.doze_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
            )
        }
        if (st.running) {
            Field(stringResource(R.string.label_discovery), state.discoveryName ?: stringResource(R.string.not_announced))
            val c = st.client
            Field(
                stringResource(R.string.label_client),
                when {
                    c == null -> stringResource(R.string.no_client)
                    !c.streaming -> stringResource(R.string.client_waiting, NotificationState.hostOf(c.address))
                    else -> stringResource(
                        R.string.client_since,
                        NotificationState.hostOf(c.address),
                        time(c.connectedAtMs),
                        UiFormat.duration(System.currentTimeMillis() - c.connectedAtMs),
                    )
                },
            )
            Field(stringResource(R.string.label_clients_served), stringResource(R.string.clients_served_value, st.clientsServed, st.busyRejected))
        }
    }
}

@Composable
private fun deviceWords(st: ServerStatus): String = when (st.deviceState) {
    DeviceState.Stopped -> stringResource(R.string.device_stopped)
    DeviceState.Absent -> stringResource(R.string.device_absent)
    DeviceState.NeedPermission -> stringResource(R.string.device_need_permission)
    DeviceState.Opening -> stringResource(R.string.device_opening)
    DeviceState.Ready -> stringResource(R.string.device_ready)
    DeviceState.Streaming -> stringResource(R.string.device_streaming)
    DeviceState.Failed -> st.deviceError?.let { stringResource(R.string.device_failed, it) }
        ?: stringResource(R.string.device_failed_unknown)
}

@Composable
private fun onOff(v: Boolean) = stringResource(if (v) R.string.on else R.string.off)

@Composable
private fun StickSection(state: ScreenState, actions: ScreenActions) {
    val st = state.status
    val t = st.tuner
    Section(stringResource(R.string.section_stick)) {
        Field(stringResource(R.string.label_state), deviceWords(st))
        if (st.deviceState == DeviceState.Ready || st.deviceState == DeviceState.Streaming) {
            // what really arrives from USB, also without a client: a dead stick shows 0 here
            Field(stringResource(R.string.label_from_stick), Format.sampleRate(Math.round(st.usbSamplesPerSecond)))
        }
        if (st.deviceState == DeviceState.NeedPermission) {
            Button(onClick = actions.grantUsbPermission) { Text(stringResource(R.string.grant_permission)) }
        }
        st.device?.let { d ->
            Field(stringResource(R.string.label_name), d.name)
            Field(stringResource(R.string.label_tuner), d.tunerName)
            if (d.gains.isNotEmpty()) {
                Field(
                    stringResource(R.string.label_gain_steps),
                    stringResource(R.string.gain_steps_value, d.gainCount, Format.tenthsDb(d.gains.min()), Format.tenthsDb(d.gains.max())),
                )
            }
        }
        val unknown = stringResource(R.string.unknown)
        val setFreq = Format.frequency(t.frequency)
        Field(
            stringResource(R.string.label_frequency),
            st.actualFrequency?.takeIf { it != t.frequency }
                ?.let { stringResource(R.string.set_actual, setFreq, Format.frequency(it)) } ?: setFreq,
        )
        val setRate = Format.sampleRate(t.sampleRate.toLong() and 0xffffffffL)
        Field(
            stringResource(R.string.label_sample_rate),
            st.actualSampleRate?.takeIf { it != t.sampleRate }
                ?.let { stringResource(R.string.set_actual, setRate, Format.sampleRate(it.toLong())) } ?: setRate,
        )
        Field(
            stringResource(R.string.label_gain),
            when {
                !t.gainManual -> stringResource(R.string.gain_auto)
                t.gainIndex != null -> stringResource(R.string.gain_index, t.gainIndex)
                t.gain != null -> stringResource(R.string.gain_manual, Format.tenthsDb(t.gain))
                else -> unknown
            } + (st.actualGain?.let { " · " + Format.tenthsDb(it) } ?: ""),
        )
        Field(stringResource(R.string.label_agc), onOff(t.agc))
        Field(stringResource(R.string.label_ppm), stringResource(R.string.ppm_value, t.ppm))
        Field(stringResource(R.string.label_bias_tee), onOff(t.biasTee))
        Field(
            stringResource(R.string.label_direct_sampling),
            when (t.directSampling) {
                0 -> stringResource(R.string.off)
                1 -> stringResource(R.string.direct_i)
                2 -> stringResource(R.string.direct_q)
                else -> t.directSampling.toString()
            },
        )
        Field(stringResource(R.string.label_offset_tuning), onOff(t.offsetTuning))
        if (st.recoveryStep > 0 || st.recoveryExhausted || st.failedRecoveries > 0) {
            Field(
                stringResource(R.string.label_recovery),
                listOfNotNull(
                    when {
                        st.recoveryExhausted -> stringResource(R.string.recovery_exhausted)
                        st.recoveryStep > 0 -> stringResource(R.string.recovery_step, st.recoveryStep)
                        else -> null
                    },
                    st.failedRecoveries.takeIf { it > 0 }?.let { stringResource(R.string.recovery_failed_count, it) },
                ).joinToString("\n"),
            )
        }
        st.lastReadStats?.let {
            Text(
                stringResource(R.string.label_usb_stats) + ": " + it.describe(),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun StreamSection(st: ServerStatus) {
    Section(stringResource(R.string.section_stream)) {
        val c = st.client
        val set = st.tuner.sampleRate
        if (c != null) {
            Field(
                stringResource(R.string.label_delivered),
                stringResource(
                    R.string.delivered_value,
                    Format.sampleRate(Math.round(c.samplesPerSecond)),
                    Format.sampleRate(set.toLong() and 0xffffffffL),
                    UiFormat.percent(c.samplesPerSecond, set),
                ),
            )
            Field(stringResource(R.string.label_bytes_sent), UiFormat.bytes(c.bytesSent))
        }
        Field(stringResource(R.string.label_dropped), stringResource(R.string.dropped_value, c?.droppedSamples ?: 0L, st.totalDroppedSamples))
        Field(stringResource(R.string.label_queue), stringResource(R.string.queue_value, Math.round(st.queueFill * 100)))
        Field(stringResource(R.string.label_usb_errors), st.usbErrors.toString())
        st.startedAtMs?.let {
            Field(stringResource(R.string.label_uptime), UiFormat.duration(System.currentTimeMillis() - it))
        }
    }
}

@Composable
private fun LogSection(log: List<LogEntry>, actions: ScreenActions) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    Section(stringResource(R.string.section_log)) {
        if (log.isEmpty()) {
            Text(stringResource(R.string.log_empty), style = MaterialTheme.typography.bodyMedium)
        } else {
            SelectionContainer {
                Column {
                    for (e in UiFormat.visibleLog(log, expanded)) {
                        Text(
                            "${time(e.timeMs)}  ${e.message}",
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }
            }
            Row {
                if (log.size > UiFormat.LOG_LINES_SHORT) {
                    TextButton(onClick = { expanded = !expanded }) {
                        Text(stringResource(if (expanded) R.string.log_show_less else R.string.log_show_more))
                    }
                }
                TextButton(onClick = actions.clearLog) { Text(stringResource(R.string.log_clear)) }
            }
        }
    }
}

@Composable
private fun errorText(e: SettingError): String = stringResource(
    when (e) {
        SettingError.NOT_A_NUMBER -> R.string.error_not_a_number
        SettingError.PORT_RANGE -> R.string.error_port_range
        SettingError.ADDRESS_SYNTAX -> R.string.error_address
        SettingError.FREQUENCY_RANGE -> R.string.error_frequency
        SettingError.SAMPLE_RATE_RANGE -> R.string.error_sample_rate
        SettingError.GAIN_RANGE -> R.string.error_gain
    },
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SettingsSection(saved: ServerSettings, running: Boolean, addresses: List<String>, actions: ScreenActions) {
    var port by rememberSaveable { mutableStateOf(saved.port.toString()) }
    var bind by rememberSaveable { mutableStateOf(saved.bindAddress) }
    var freq by rememberSaveable { mutableStateOf(SettingsValidation.formatMhz(saved.startFrequencyHz)) }
    var rate by rememberSaveable { mutableStateOf(SettingsValidation.formatMsps(saved.startSampleRate)) }
    var autoGain by rememberSaveable { mutableStateOf(saved.startGainTenthsDb == null) }
    var gain by rememberSaveable { mutableStateOf(SettingsValidation.formatDb(saved.startGainTenthsDb)) }
    var boot by rememberSaveable { mutableStateOf(saved.startOnBoot) }
    var keepStreaming by rememberSaveable { mutableStateOf(saved.keepStreaming) }
    var message by remember { mutableStateOf<Int?>(null) }

    val pPort = SettingsValidation.port(port)
    val pBind = SettingsValidation.bindAddress(bind)
    val pFreq = SettingsValidation.frequencyMhz(freq)
    val pRate = SettingsValidation.sampleRateMsps(rate)
    val pGain: Parsed<Int?> = if (autoGain) Parsed.Ok(null) else SettingsValidation.gainDb(gain)

    Section(stringResource(R.string.section_settings)) {
        if (running) {
            Text(
                stringResource(R.string.settings_next_start),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        NumberField(stringResource(R.string.setting_port), port, pPort, KeyboardType.Number) { port = it; message = null }
        NumberField(stringResource(R.string.setting_bind), bind, pBind, KeyboardType.Uri) { bind = it; message = null }
        val allNetworks = SettingsValidation.isAllNetworks(bind)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            val choices = listOf(
                "" to stringResource(R.string.bind_local),
                ServerSettings.ALL_NETWORKS to stringResource(R.string.bind_all),
            ) + addresses.map { it to it }
            for ((value, label) in choices) {
                FilterChip(
                    selected = if (value == ServerSettings.ALL_NETWORKS) allNetworks else bind.trim() == value,
                    onClick = { bind = value; message = null },
                    label = { Text(label) },
                )
            }
        }
        if (bind.isBlank()) Hint(stringResource(R.string.setting_bind_local_hint))
        if (allNetworks) {
            Text(
                stringResource(R.string.setting_bind_all_warning),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        NumberField(stringResource(R.string.setting_frequency), freq, pFreq, KeyboardType.Decimal) { freq = it; message = null }
        NumberField(stringResource(R.string.setting_sample_rate), rate, pRate, KeyboardType.Decimal) { rate = it; message = null }
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (r in SettingsValidation.SAMPLE_RATE_CHOICES) {
                val text = SettingsValidation.formatMsps(r)
                FilterChip(
                    selected = (pRate as? Parsed.Ok)?.value == r,
                    onClick = { rate = text; message = null },
                    label = { Text(text) },
                )
            }
        }
        SwitchRow(stringResource(R.string.setting_auto_gain), autoGain) { autoGain = it; message = null }
        if (!autoGain) {
            NumberField(stringResource(R.string.setting_gain), gain, pGain, KeyboardType.Decimal) { gain = it; message = null }
        }
        SwitchRow(stringResource(R.string.setting_boot), boot) { boot = it; message = null }
        Hint(stringResource(R.string.setting_boot_hint))
        SwitchRow(stringResource(R.string.setting_keep_streaming), keepStreaming) { keepStreaming = it; message = null }
        Hint(stringResource(R.string.setting_keep_streaming_hint))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Button(
                onClick = {
                    val values = listOf(pPort, pBind, pFreq, pRate, pGain)
                    if (values.all { it is Parsed.Ok }) {
                        @Suppress("UNCHECKED_CAST")
                        actions.saveSettings(
                            ServerSettings(
                                port = (pPort as Parsed.Ok).value,
                                bindAddress = (pBind as Parsed.Ok).value,
                                startFrequencyHz = (pFreq as Parsed.Ok).value,
                                startSampleRate = (pRate as Parsed.Ok).value,
                                startGainTenthsDb = (pGain as Parsed.Ok<Int?>).value,
                                startOnBoot = boot,
                                keepStreaming = keepStreaming,
                            ),
                        )
                        message = if (running) R.string.settings_saved_running else R.string.settings_saved
                    }
                },
                enabled = listOf(pPort, pBind, pFreq, pRate, pGain).all { it is Parsed.Ok },
            ) { Text(stringResource(R.string.settings_save)) }
            message?.let {
                Spacer(Modifier.width(12.dp))
                Text(stringResource(it), style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

@Composable
private fun NumberField(label: String, value: String, parsed: Parsed<*>, type: KeyboardType, onChange: (String) -> Unit) {
    val error = (parsed as? Parsed.Invalid)?.error
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        singleLine = true,
        isError = error != null,
        supportingText = error?.let { e -> { Text(errorText(e)) } },
        keyboardOptions = KeyboardOptions(keyboardType = type),
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
internal fun Hint(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange, modifier = Modifier.semantics { contentDescription = label })
    }
}
