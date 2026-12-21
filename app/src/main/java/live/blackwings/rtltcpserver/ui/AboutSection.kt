// SPDX-License-Identifier: GPL-2.0-or-later
package live.blackwings.rtltcpserver.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import live.blackwings.rtltcpserver.R

object AboutLinks {
    const val SOURCE = "https://github.com/ravench/rtl-tcp-android"
    const val PRIVACY = "$SOURCE/blob/main/PRIVACY.md"

    /** Licence texts in the APK (assets/licences), by the name shown. */
    val LICENCES = listOf(
        "GPL-2.0" to "licences/GPL-2.0.txt",
        "LGPL-2.1" to "licences/LGPL-2.1.txt",
        "Apache-2.0" to "licences/Apache-2.0.txt",
    )
}

/** Version, licences, and the links to the source code and the privacy policy. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AboutSection(versionName: String) {
    val links = LocalUriHandler.current
    var noBrowserFor by remember { mutableStateOf<String?>(null) }
    var showLicences by rememberSaveable { mutableStateOf(false) }
    // The links open in the browser; the app itself never goes to the internet.
    fun open(url: String) {
        noBrowserFor = try {
            links.openUri(url)
            null
        } catch (_: Exception) {
            url // e.g. a TV box without a browser: show the address instead
        }
    }
    Section(stringResource(R.string.section_about)) {
        Text(
            stringResource(R.string.about_version, stringResource(R.string.app_name), versionName),
            style = MaterialTheme.typography.bodyMedium,
        )
        Hint(stringResource(R.string.about_privacy))
        Hint(stringResource(R.string.about_licence))
        Hint(stringResource(R.string.about_third_party))
        FlowRow {
            TextButton(onClick = { open(AboutLinks.SOURCE) }) { Text(stringResource(R.string.about_source)) }
            TextButton(onClick = { open(AboutLinks.PRIVACY) }) { Text(stringResource(R.string.about_privacy_policy)) }
            TextButton(onClick = { showLicences = true }) { Text(stringResource(R.string.about_licence_texts)) }
        }
        noBrowserFor?.let {
            Text(stringResource(R.string.about_no_browser, it), style = MaterialTheme.typography.bodyMedium)
        }
    }
    if (showLicences) LicenceDialog { showLicences = false }
}

@Composable
private fun LicenceDialog(onClose: () -> Unit) {
    val assets = LocalContext.current.assets
    var selected by rememberSaveable { mutableStateOf(AboutLinks.LICENCES.first().second) }
    val text = remember(selected) { assets.open(selected).bufferedReader().use { it.readText() } }
    AlertDialog(
        onDismissRequest = onClose,
        confirmButton = { TextButton(onClick = onClose) { Text(stringResource(R.string.close)) } },
        title = { Text(stringResource(R.string.about_licence_texts)) },
        text = {
            Column {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for ((name, file) in AboutLinks.LICENCES) {
                        FilterChip(selected = selected == file, onClick = { selected = file }, label = { Text(name) })
                    }
                }
                Text(
                    text,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                )
            }
        },
    )
}
