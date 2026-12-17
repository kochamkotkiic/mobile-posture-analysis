package com.postureguard.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.postureguard.remote.ClassifierMode
import com.postureguard.ui.components.ChoiceRow
import com.postureguard.ui.components.Gap
import com.postureguard.ui.components.SecondaryButton
import com.postureguard.ui.components.SectionLabel
import com.postureguard.ui.components.TextLink
import com.postureguard.ui.formatCalibrationTime

@Composable
fun SettingsScreen(
    viewModel: SettingsViewModel,
    onClose: () -> Unit,
    onRecalibrate: () -> Unit,
    modifier: Modifier = Modifier,
) {
    BackHandler(onBack = onClose)
    val state by viewModel.state.collectAsState()
    val settings = state.settings

    Box(modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(Modifier.widthIn(max = 640.dp).fillMaxWidth()) {
                TextLink("←  Back", onClick = onClose, modifier = Modifier.offset(x = (-8).dp))
                Gap(8.dp)
                Text("Settings", style = MaterialTheme.typography.headlineLarge)
                Gap(24.dp)

                // --- Calibration -------------------------------------------------------------------
                SectionLabel("Calibration")
                Gap(8.dp)
                SettingRow(
                    title = "Your sitting position",
                    detail = state.calibratedAtMillis?.let { "Calibrated ${formatCalibrationTime(it)} · ${state.calibrationFrames} frames" }
                        ?: "Not calibrated yet",
                ) {
                    SecondaryButton("Recalibrate", onClick = onRecalibrate, modifier = Modifier)
                }
                Text(
                    "Recalibrate whenever you move the phone or your chair.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                SectionDivider()

                // --- Classification ----------------------------------------------------------------
                SectionLabel("Classification")
                Gap(4.dp)
                Text("Where your posture is judged", style = MaterialTheme.typography.titleMedium)
                Gap(12.dp)
                ChoiceRow(
                    options = listOf(ClassifierMode.ON_DEVICE to "On this phone", ClassifierMode.CLOUD to "Cloud"),
                    selected = if (settings.classifierMode == ClassifierMode.EDGE) ClassifierMode.CLOUD else settings.classifierMode,
                    onSelect = viewModel::setClassifierMode,
                )
                Gap(8.dp)
                Text(
                    if (settings.classifierMode == ClassifierMode.ON_DEVICE) {
                        "Fastest and works offline. Recommended."
                    } else {
                        "Sends only 9 numbers per check to the server, never images. " +
                            "Needs internet; answers arrive about a second later than on the phone."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Gap(16.dp)
                ServerUrlField(settings.serverUrl)
                SectionDivider()

                // --- Developer ---------------------------------------------------------------------
                SectionLabel("Developer")
                Gap(8.dp)
                SettingRow(
                    title = "Developer tools",
                    detail = "Landmark dots, FPS and model timing, 30 s test alert, guided test and session recording.",
                ) {
                    Switch(checked = settings.developerTools, onCheckedChange = viewModel::setDeveloperTools)
                }
                SectionDivider()

                // --- Privacy -----------------------------------------------------------------------
                SectionLabel("Privacy")
                Gap(8.dp)
                Text(
                    "The camera image never leaves this phone. Pose detection always runs on the phone; " +
                        "in cloud mode only the 9 posture numbers are sent.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Gap(24.dp)
            }
        }
    }
}

/** Title + detail on the left, a control (button / switch) on the right. */
@Composable
private fun SettingRow(title: String, detail: String, control: @Composable () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(Modifier.weight(1f).padding(end = 16.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        control()
    }
}

/** The cloud server the app talks to: shown for information only, not editable. */
@Composable
private fun ServerUrlField(url: String) {
    OutlinedTextField(
        value = url,
        onValueChange = {},
        readOnly = true,
        modifier = Modifier.fillMaxWidth(),
        label = { Text("Server address") },
        singleLine = true,
        shape = MaterialTheme.shapes.medium,
    )
}

@Composable
private fun SectionDivider() {
    Spacer(Modifier.padding(top = 20.dp))
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    Spacer(Modifier.padding(top = 20.dp))
}
