package com.thermiq.android.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.AssistChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import com.thermiq.android.model.CookMilestoneDto
import com.thermiq.android.model.FOOD_PROFILE_OPTIONS
import com.thermiq.android.model.ProbeInfo
import com.thermiq.android.model.TemperatureUnit
import com.thermiq.android.model.celsiusToDisplayValue
import com.thermiq.android.model.displayValueToCelsius
import com.thermiq.android.ui.theme.ThermIqColors
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ProbeTargetDialog(
    probe: ProbeInfo,
    probeCount: Int,
    unit: TemperatureUnit,
    onDismiss: () -> Unit,
    onSave: (
        foodType: String?,
        targetTempC: Double?,
        targetAmbientC: Double?,
        applyCookerToAll: Boolean,
        minAmbientC: Double?,
        maxAmbientC: Double?,
        milestones: List<CookMilestoneDto>,
    ) -> Unit,
) {
    var selectedFood by remember(probe.id) {
        mutableStateOf(
            FOOD_PROFILE_OPTIONS.firstOrNull { it.id == probe.food_type }
                ?: FOOD_PROFILE_OPTIONS.first(),
        )
    }
    var menuExpanded by remember { mutableStateOf(false) }
    var targetText by remember(probe.id, unit) {
        val initial = probe.target_temp_c?.let {
            String.format(Locale.US, "%.1f", celsiusToDisplayValue(it, unit))
        }.orEmpty()
        mutableStateOf(initial)
    }
    var cookerText by remember(probe.id, unit) {
        val initial = probe.target_ambient_c?.let {
            String.format(Locale.US, "%.1f", celsiusToDisplayValue(it, unit))
        }.orEmpty()
        mutableStateOf(initial)
    }
    var applyCookerToAll by remember(probe.id) { mutableStateOf(false) }
    var minAmbText by remember(probe.id, unit) {
        mutableStateOf(probe.min_ambient_c?.let { String.format(Locale.US, "%.0f", celsiusToDisplayValue(it, unit)) }.orEmpty())
    }
    var maxAmbText by remember(probe.id, unit) {
        mutableStateOf(probe.max_ambient_c?.let { String.format(Locale.US, "%.0f", celsiusToDisplayValue(it, unit)) }.orEmpty())
    }
    var milestonesDraft by remember(probe.id) { mutableStateOf(probe.milestones) }
    var errorText by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = ThermIqColors.Surface,
        title = {
            Text(
                text = "Target · ${probe.name}",
                color = ThermIqColors.TextPrimary,
            )
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                ExposedDropdownMenuBox(
                    expanded = menuExpanded,
                    onExpandedChange = { menuExpanded = !menuExpanded },
                ) {
                    OutlinedTextField(
                        value = selectedFood.label,
                        onValueChange = {},
                        readOnly = true,
                        label = { Text("Food profile") },
                        trailingIcon = {
                            ExposedDropdownMenuDefaults.TrailingIcon(expanded = menuExpanded)
                        },
                        modifier = Modifier
                            .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable)
                            .fillMaxWidth()
                            .clickable { menuExpanded = true },
                    )
                    DropdownMenu(
                        expanded = menuExpanded,
                        onDismissRequest = { menuExpanded = false },
                    ) {
                        FOOD_PROFILE_OPTIONS.forEach { option ->
                            DropdownMenuItem(
                                text = { Text(option.label) },
                                onClick = {
                                    selectedFood = option
                                    option.defaultTargetC?.let { defaultC ->
                                        targetText = String.format(
                                            Locale.US,
                                            "%.1f",
                                            celsiusToDisplayValue(defaultC, unit),
                                        )
                                    }
                                    menuExpanded = false
                                    errorText = null
                                },
                            )
                        }
                    }
                }

                OutlinedTextField(
                    value = targetText,
                    onValueChange = {
                        targetText = it
                        errorText = null
                    },
                    label = { Text("Target core temperature (${unit.symbol})") },
                    placeholder = { Text("Leave blank to clear") },
                    trailingIcon = if (targetText.isNotBlank()) {
                        {
                            TextButton(
                                onClick = {
                                    targetText = ""
                                    errorText = null
                                },
                            ) {
                                Text("Clear")
                            }
                        }
                    } else {
                        null
                    },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                OutlinedTextField(
                    value = cookerText,
                    onValueChange = {
                        cookerText = it
                        errorText = null
                    },
                    label = { Text("Cooker temperature (${unit.symbol})") },
                    placeholder = { Text("Auto") },
                    supportingText = {
                        Text("Optional oven/grill setpoint; blank uses Auto")
                    },
                    trailingIcon = if (cookerText.isNotBlank()) {
                        {
                            TextButton(
                                onClick = {
                                    cookerText = ""
                                    errorText = null
                                },
                            ) {
                                Text("Auto")
                            }
                        }
                    } else {
                        null
                    },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                if (probeCount > 1) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { applyCookerToAll = !applyCookerToAll },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = applyCookerToAll,
                            onCheckedChange = { applyCookerToAll = it },
                        )
                        Text(
                            text = "Apply cooker temp to all $probeCount probes",
                            style = MaterialTheme.typography.bodyMedium,
                            color = ThermIqColors.TextSecondary,
                        )
                    }
                }

                HorizontalDivider(color = ThermIqColors.BorderSubtle)
                Text(
                    text = "Cooker guardrails (flame-out / flare-up)",
                    style = MaterialTheme.typography.labelLarge,
                    color = ThermIqColors.TextSecondary,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = minAmbText,
                        onValueChange = { minAmbText = it; errorText = null },
                        label = { Text("Min (${unit.symbol})") },
                        placeholder = { Text("Off") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = maxAmbText,
                        onValueChange = { maxAmbText = it; errorText = null },
                        label = { Text("Max (${unit.symbol})") },
                        placeholder = { Text("Off") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                }

                HorizontalDivider(color = ThermIqColors.BorderSubtle)
                Text(
                    text = "Milestones & checklist",
                    style = MaterialTheme.typography.labelLarge,
                    color = ThermIqColors.TextSecondary,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    AssistChip(
                        onClick = {
                            if (milestonesDraft.none { it.label == "Wrap" }) {
                                milestonesDraft = milestonesDraft + CookMilestoneDto("wrap-${System.currentTimeMillis() % 10000}", "Wrap", "temp_c", 73.9)
                            }
                        },
                        label = { Text("+ Wrap 165°F") },
                    )
                    AssistChip(
                        onClick = {
                            if (milestonesDraft.none { it.label == "Spritz" }) {
                                milestonesDraft = milestonesDraft + CookMilestoneDto("spritz-${System.currentTimeMillis() % 10000}", "Spritz", "repeat_minutes", 45.0)
                            }
                        },
                        label = { Text("+ Spritz q45m") },
                    )
                    AssistChip(
                        onClick = {
                            if (milestonesDraft.none { it.label == "Flip" }) {
                                milestonesDraft = milestonesDraft + CookMilestoneDto("flip-${System.currentTimeMillis() % 10000}", "Flip", "elapsed_minutes", 15.0)
                            }
                        },
                        label = { Text("+ Flip @15m") },
                    )
                }
                milestonesDraft.forEach { ms ->
                    val desc = when (ms.kind) {
                        "temp_c" -> String.format(Locale.US, "%.0f%s", celsiusToDisplayValue(ms.value, unit), unit.symbol)
                        "elapsed_minutes" -> "@${ms.value.toInt()}m"
                        else -> "every ${ms.value.toInt()}m"
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "• ${ms.label} ($desc)",
                            style = MaterialTheme.typography.bodySmall,
                            color = ThermIqColors.TextPrimary,
                        )
                        TextButton(onClick = { milestonesDraft = milestonesDraft.filterNot { it.id == ms.id } }) {
                            Text("Remove")
                        }
                    }
                }

                errorText?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodySmall,
                        color = ThermIqColors.ErrorText,
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val targetC = parseOptionalTempC(
                        raw = targetText,
                        unit = unit,
                        invalidMessage = "Enter a valid target core temperature.",
                        rangeMessage = "Target core temperature out of supported range.",
                        onError = { errorText = it },
                    ) ?: return@Button

                    val cookerC = parseOptionalTempC(
                        raw = cookerText,
                        unit = unit,
                        invalidMessage = "Enter a valid cooker temperature.",
                        rangeMessage = "Cooker temperature out of supported range.",
                        onError = { errorText = it },
                    ) ?: return@Button

                    val minAmbC = parseOptionalTempC(
                        raw = minAmbText,
                        unit = unit,
                        invalidMessage = "Enter a valid minimum cooker temperature.",
                        rangeMessage = "Minimum cooker temperature out of range.",
                        onError = { errorText = it },
                    ) ?: return@Button
                    val maxAmbC = parseOptionalTempC(
                        raw = maxAmbText,
                        unit = unit,
                        invalidMessage = "Enter a valid maximum cooker temperature.",
                        rangeMessage = "Maximum cooker temperature out of range.",
                        onError = { errorText = it },
                    ) ?: return@Button
                    if (minAmbC.value != null && maxAmbC.value != null && minAmbC.value >= maxAmbC.value) {
                        errorText = "Minimum cooker temperature must be below maximum."
                        return@Button
                    }

                    val foodSlug = selectedFood.id.takeUnless { it == "general" }
                    onSave(
                        foodSlug,
                        targetC.value,
                        cookerC.value,
                        applyCookerToAll && probeCount > 1,
                        minAmbC.value,
                        maxAmbC.value,
                        milestonesDraft,
                    )
                },
            ) {
                Text("Save")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}

private data class OptionalTempResult(val value: Double?)

private fun parseOptionalTempC(
    raw: String,
    unit: TemperatureUnit,
    invalidMessage: String,
    rangeMessage: String,
    onError: (String) -> Unit,
): OptionalTempResult? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return OptionalTempResult(null)
    val number = trimmed.toDoubleOrNull()
    if (number == null || !number.isFinite()) {
        onError(invalidMessage)
        return null
    }
    val celsius = displayValueToCelsius(number, unit)
    if (celsius < -100.0 || celsius > 1000.0) {
        onError(rangeMessage)
        return null
    }
    return OptionalTempResult(celsius)
}

@Composable
fun RenameProbeDialog(
    probe: ProbeInfo,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
) {
    var nameDraft by remember(probe.id) { mutableStateOf(probe.name) }
    var errorText by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = ThermIqColors.Surface,
        title = { Text("Rename probe", color = ThermIqColors.TextPrimary) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "ID: ${probe.id}",
                    style = MaterialTheme.typography.bodySmall,
                    color = ThermIqColors.TextMuted,
                )
                OutlinedTextField(
                    value = nameDraft,
                    onValueChange = {
                        nameDraft = it
                        errorText = null
                    },
                    label = { Text("Display name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                errorText?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodySmall,
                        color = ThermIqColors.ErrorText,
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val trimmed = nameDraft.trim()
                    if (trimmed.isEmpty()) {
                        errorText = "Enter a probe name."
                        return@Button
                    }
                    onSave(trimmed)
                },
            ) {
                Text("Save")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}
