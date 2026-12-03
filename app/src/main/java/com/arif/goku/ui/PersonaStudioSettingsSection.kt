package com.arif.goku.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Face
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.arif.goku.data.db.PersonaEntity
import com.arif.goku.data.db.PersonaPresets
import com.example.ui.theme.ArcCyan
import com.example.ui.theme.ArcCyanContainer
import com.example.ui.theme.CrimsonEmergency
import com.example.ui.theme.DeepHudSurface
import com.example.ui.theme.ElevatedHudCard
import com.example.ui.theme.EmeraldOnline
import com.example.ui.theme.GokuAmber
import com.example.ui.theme.HudOutline
import com.example.ui.theme.ObsidianVoid
import com.example.ui.theme.TextSecondary
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PersonaStudioSettingsSection(
    personas: List<PersonaEntity>,
    activePersona: PersonaEntity,
    onSelectPersona: (String) -> Unit,
    onUpdateQuickTuning: (id: String, userCallName: String, pitch: Float, speed: Float) -> Unit,
    onSaveCustomOrEditedPersona: (
        id: String?,
        name: String,
        roleTitle: String,
        userCallName: String,
        languageStyle: String,
        toneTraits: String,
        systemRules: String,
        voicePitch: Float,
        voiceSpeed: Float
    ) -> Unit,
    onDeleteCustomPersona: (String) -> Unit,
    onResetPresetPersona: (String) -> Unit,
    onTestPersonaVoice: (PersonaEntity, Float, Float) -> Unit
) {
    val resolvedList = remember(personas) {
        personas.ifEmpty { PersonaPresets.builtInPresets() }
    }
    val presets = remember(resolvedList) { resolvedList.filter { it.isPreset } }
    val customPersonas = remember(resolvedList) { resolvedList.filter { !it.isPreset } }

    var editingCallName by remember(activePersona.id, activePersona.userCallName) {
        mutableStateOf(activePersona.userCallName)
    }
    var editingPitch by remember(activePersona.id, activePersona.voicePitch) {
        mutableFloatStateOf(activePersona.voicePitch.coerceIn(0.6f, 1.5f))
    }
    var editingSpeed by remember(activePersona.id, activePersona.voiceSpeed) {
        mutableFloatStateOf(activePersona.voiceSpeed.coerceIn(0.6f, 1.5f))
    }

    var dialogOpen by remember { mutableStateOf(false) }
    var dialogTargetPersona by remember { mutableStateOf<PersonaEntity?>(null) }

    // 1. Active Persona Overview + 1-Tap Test Voice
    SettingsCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f)
            ) {
                Icon(
                    imageVector = Icons.Filled.Face,
                    contentDescription = "Active Persona",
                    tint = ArcCyan,
                    modifier = Modifier.size(22.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Column {
                    Text(
                        text = activePersona.name,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "${activePersona.roleTitle} • Calls you '${activePersona.userCallName}'",
                        style = MaterialTheme.typography.bodySmall,
                        color = ArcCyan,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            StatusPillMini(label = activePersona.languageStyle.uppercase(), color = EmeraldOnline)
        }

        Text(
            text = "Tone: ${activePersona.toneTraits}",
            style = MaterialTheme.typography.bodySmall,
            color = TextSecondary
        )

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            StatusPillMini(
                label = "Pitch ${formatFactor(activePersona.voicePitch)}x",
                color = ArcCyan
            )
            StatusPillMini(
                label = "Speed ${formatFactor(activePersona.voiceSpeed)}x",
                color = GokuAmber
            )
            StatusPillMini(
                label = if (activePersona.isPreset) "PRESET" else "CUSTOM",
                color = EmeraldOnline
            )
        }

        OutlinedButton(
            onClick = { onTestPersonaVoice(activePersona, editingPitch, editingSpeed) },
            modifier = Modifier
                .fillMaxWidth()
                .testTag("persona_test_voice_active_button")
        ) {
            Icon(
                imageVector = Icons.Filled.RecordVoiceOver,
                contentDescription = "Test Persona Voice",
                modifier = Modifier.size(18.dp)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text("Test Voice (${activePersona.name})")
        }
    }

    // 2. Built-in Character Presets (1-Tap Switcher)
    SettingsCard {
        Text(
            text = "Character Presets (1-Tap Switch)",
            style = MaterialTheme.typography.titleSmall,
            color = ArcCyan
        )
        Text(
            text = "Select a built-in personality. Works 100% offline in Reflex, Local LLM, and Gemini.",
            style = MaterialTheme.typography.bodySmall,
            color = TextSecondary
        )

        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            presets.forEach { preset ->
                val isSelected = preset.id == activePersona.id
                PersonaItemCard(
                    persona = preset,
                    isSelected = isSelected,
                    onSelect = { onSelectPersona(preset.id) },
                    onEdit = {
                        dialogTargetPersona = preset
                        dialogOpen = true
                    },
                    onResetPreset = { onResetPresetPersona(preset.id) },
                    onDelete = null
                )
            }
        }
    }

    // 3. Quick Tuning (User Call Name, Voice Pitch, Voice Speed)
    SettingsCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = Icons.Filled.Tune,
                contentDescription = null,
                tint = GokuAmber,
                modifier = Modifier.size(20.dp)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = "Voice & Call-Name Tuning (${activePersona.name})",
                style = MaterialTheme.typography.titleSmall
            )
        }

        OutlinedTextField(
            value = editingCallName,
            onValueChange = { editingCallName = it },
            label = { Text("What should ${activePersona.name} call you?") },
            placeholder = { Text("Sir / Bhai / Boss / Arif") },
            singleLine = true,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("persona_call_name_input")
        )

        Column {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("Voice Pitch", style = MaterialTheme.typography.labelMedium)
                Text(
                    text = "${formatFactor(editingPitch)}x",
                    style = MaterialTheme.typography.labelMedium,
                    color = ArcCyan
                )
            }
            Slider(
                value = editingPitch,
                onValueChange = { editingPitch = it },
                valueRange = 0.6f..1.5f,
                colors = SliderDefaults.colors(
                    thumbColor = ArcCyan,
                    activeTrackColor = ArcCyan
                ),
                modifier = Modifier.testTag("persona_pitch_slider")
            )
        }

        Column {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("Voice Speed", style = MaterialTheme.typography.labelMedium)
                Text(
                    text = "${formatFactor(editingSpeed)}x",
                    style = MaterialTheme.typography.labelMedium,
                    color = GokuAmber
                )
            }
            Slider(
                value = editingSpeed,
                onValueChange = { editingSpeed = it },
                valueRange = 0.6f..1.5f,
                colors = SliderDefaults.colors(
                    thumbColor = GokuAmber,
                    activeTrackColor = GokuAmber
                ),
                modifier = Modifier.testTag("persona_speed_slider")
            )
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = {
                    onUpdateQuickTuning(
                        activePersona.id,
                        editingCallName,
                        editingPitch,
                        editingSpeed
                    )
                },
                modifier = Modifier
                    .weight(1f)
                    .testTag("persona_save_tuning_button")
            ) {
                Text("Apply Voice & Name")
            }
            OutlinedButton(
                onClick = {
                    onTestPersonaVoice(
                        activePersona.copy(userCallName = editingCallName.ifBlank { activePersona.userCallName }),
                        editingPitch,
                        editingSpeed
                    )
                },
                modifier = Modifier.testTag("persona_test_voice_tuned_button")
            ) {
                Icon(
                    imageVector = Icons.Filled.RecordVoiceOver,
                    contentDescription = "Preview tuned voice",
                    modifier = Modifier.size(16.dp)
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text("Test")
            }
        }
    }

    // 4. Custom Characters Studio (Create / Edit / Delete Unlimited Characters)
    SettingsCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Custom Characters", style = MaterialTheme.typography.titleSmall)
                Text(
                    text = "Create unlimited AI personalities saved locally in encrypted Room DB.",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            Button(
                onClick = {
                    dialogTargetPersona = null
                    dialogOpen = true
                },
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                modifier = Modifier.testTag("persona_create_custom_button")
            ) {
                Icon(Icons.Filled.Add, contentDescription = "Create Custom Character", modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(4.dp))
                Text("New")
            }
        }

        if (customPersonas.isEmpty()) {
            Text(
                text = "Abhi koi custom character nahi banaya gaya. '+ New' dabakar apna custom AI dost, coach ya butler banayein.",
                style = MaterialTheme.typography.bodySmall,
                color = GokuAmber
            )
        } else {
            HorizontalDivider(color = HudOutline)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                customPersonas.forEach { custom ->
                    PersonaItemCard(
                        persona = custom,
                        isSelected = custom.id == activePersona.id,
                        onSelect = { onSelectPersona(custom.id) },
                        onEdit = {
                            dialogTargetPersona = custom
                            dialogOpen = true
                        },
                        onResetPreset = null,
                        onDelete = { onDeleteCustomPersona(custom.id) }
                    )
                }
            }
        }
    }

    if (dialogOpen) {
        PersonaEditorDialog(
            initial = dialogTargetPersona,
            onDismiss = { dialogOpen = false },
            onTestVoice = { previewPersona, pitch, speed ->
                onTestPersonaVoice(previewPersona, pitch, speed)
            },
            onSave = { id, name, role, callName, lang, tone, rules, pitch, speed ->
                onSaveCustomOrEditedPersona(id, name, role, callName, lang, tone, rules, pitch, speed)
                dialogOpen = false
            }
        )
    }
}

@Composable
private fun PersonaItemCard(
    persona: PersonaEntity,
    isSelected: Boolean,
    onSelect: () -> Unit,
    onEdit: () -> Unit,
    onResetPreset: (() -> Unit)?,
    onDelete: (() -> Unit)?
) {
    Surface(
        color = if (isSelected) ArcCyanContainer.copy(alpha = 0.72f) else ObsidianVoid.copy(alpha = 0.65f),
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(
            width = if (isSelected) 1.5.dp else 1.dp,
            color = if (isSelected) ArcCyan else HudOutline
        ),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onSelect)
            .testTag("persona_card_${persona.id}")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (isSelected) {
                        Icon(
                            imageVector = Icons.Filled.CheckCircle,
                            contentDescription = "Selected Persona",
                            tint = ArcCyan,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                    Text(
                        text = persona.name,
                        style = MaterialTheme.typography.titleSmall,
                        color = if (isSelected) ArcCyan else MaterialTheme.colorScheme.onSurface
                    )
                    StatusPillMini(
                        label = persona.languageStyle,
                        color = if (isSelected) EmeraldOnline else GokuAmber
                    )
                }
                Text(
                    text = "${persona.roleTitle} • '${persona.userCallName}'",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "Pitch ${formatFactor(persona.voicePitch)}x • Speed ${formatFactor(persona.voiceSpeed)}x",
                    style = MaterialTheme.typography.labelSmall,
                    color = TextSecondary
                )
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(
                    onClick = onEdit,
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("persona_edit_${persona.id}")
                ) {
                    Icon(
                        imageVector = Icons.Filled.Edit,
                        contentDescription = "Edit ${persona.name}",
                        tint = ArcCyan,
                        modifier = Modifier.size(18.dp)
                    )
                }
                if (onResetPreset != null) {
                    IconButton(
                        onClick = onResetPreset,
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("persona_reset_${persona.id}")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.RestartAlt,
                            contentDescription = "Reset ${persona.name} defaults",
                            tint = GokuAmber,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
                if (onDelete != null) {
                    IconButton(
                        onClick = onDelete,
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("persona_delete_${persona.id}")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.DeleteOutline,
                            contentDescription = "Delete ${persona.name}",
                            tint = CrimsonEmergency,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PersonaEditorDialog(
    initial: PersonaEntity?,
    onDismiss: () -> Unit,
    onTestVoice: (PersonaEntity, Float, Float) -> Unit,
    onSave: (
        id: String?,
        name: String,
        roleTitle: String,
        userCallName: String,
        languageStyle: String,
        toneTraits: String,
        systemRules: String,
        voicePitch: Float,
        voiceSpeed: Float
    ) -> Unit
) {
    var name by remember(initial?.id) { mutableStateOf(initial?.name.orEmpty()) }
    var roleTitle by remember(initial?.id) { mutableStateOf(initial?.roleTitle ?: "Custom AI Companion") }
    var userCallName by remember(initial?.id) { mutableStateOf(initial?.userCallName ?: "Boss") }
    var languageStyle by remember(initial?.id) { mutableStateOf(initial?.languageStyle ?: "Hinglish") }
    var toneTraits by remember(initial?.id) { mutableStateOf(initial?.toneTraits ?: "Smart, loyal, expressive") }
    var systemRules by remember(initial?.id) {
        mutableStateOf(initial?.systemRules ?: "Keep answers sharp, helpful, and natural for Hindi TTS.")
    }
    var voicePitch by remember(initial?.id) { mutableFloatStateOf(initial?.voicePitch ?: 1.0f) }
    var voiceSpeed by remember(initial?.id) { mutableFloatStateOf(initial?.voiceSpeed ?: 1.0f) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = DeepHudSurface,
        title = {
            Text(
                text = when {
                    initial == null -> "Create Custom Character"
                    initial.isPreset -> "Customize ${initial.name}"
                    else -> "Edit ${initial.name}"
                },
                color = ArcCyan,
                style = MaterialTheme.typography.titleMedium
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Character Name") },
                    placeholder = { Text("e.g., Rocky / Coach / Alfred") },
                    singleLine = true,
                    enabled = initial?.isPreset != true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("persona_dialog_name_input")
                )

                OutlinedTextField(
                    value = roleTitle,
                    onValueChange = { roleTitle = it },
                    label = { Text("Role Title") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("persona_dialog_role_input")
                )

                OutlinedTextField(
                    value = userCallName,
                    onValueChange = { userCallName = it },
                    label = { Text("Calls You") },
                    placeholder = { Text("Sir / Bhai / Arif / Captain") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("persona_dialog_call_name_input")
                )

                Text("Language Style", style = MaterialTheme.typography.labelMedium)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    PersonaPresets.LANGUAGE_STYLES.forEach { lang ->
                        FilterChip(
                            selected = languageStyle == lang,
                            onClick = { languageStyle = lang },
                            label = { Text(lang) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = ArcCyanContainer,
                                selectedLabelColor = ArcCyan
                            ),
                            modifier = Modifier.testTag("persona_dialog_lang_${lang.lowercase()}")
                        )
                    }
                }

                OutlinedTextField(
                    value = toneTraits,
                    onValueChange = { toneTraits = it },
                    label = { Text("Tone & Personality Traits") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("persona_dialog_tone_input")
                )

                OutlinedTextField(
                    value = systemRules,
                    onValueChange = { systemRules = it },
                    label = { Text("Character Behavior Rules") },
                    minLines = 2,
                    maxLines = 4,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("persona_dialog_rules_input")
                )

                Text(
                    text = "Pitch: ${formatFactor(voicePitch)}x",
                    style = MaterialTheme.typography.labelSmall,
                    color = ArcCyan
                )
                Slider(
                    value = voicePitch,
                    onValueChange = { voicePitch = it },
                    valueRange = 0.6f..1.5f
                )

                Text(
                    text = "Speed: ${formatFactor(voiceSpeed)}x",
                    style = MaterialTheme.typography.labelSmall,
                    color = GokuAmber
                )
                Slider(
                    value = voiceSpeed,
                    onValueChange = { voiceSpeed = it },
                    valueRange = 0.6f..1.5f
                )

                OutlinedButton(
                    onClick = {
                        val preview = PersonaEntity(
                            id = initial?.id ?: "preview",
                            name = name.ifBlank { "Goku" },
                            roleTitle = roleTitle.ifBlank { "AI Assistant" },
                            userCallName = userCallName.ifBlank { "Boss" },
                            languageStyle = languageStyle,
                            toneTraits = toneTraits,
                            systemRules = systemRules,
                            voicePitch = voicePitch,
                            voiceSpeed = voiceSpeed
                        )
                        onTestVoice(preview, voicePitch, voiceSpeed)
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("persona_dialog_test_voice_button")
                ) {
                    Icon(Icons.Filled.RecordVoiceOver, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Test Voice Preview")
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onSave(
                        initial?.id,
                        name,
                        roleTitle,
                        userCallName,
                        languageStyle,
                        toneTraits,
                        systemRules,
                        voicePitch,
                        voiceSpeed
                    )
                },
                enabled = name.isNotBlank(),
                colors = ButtonDefaults.buttonColors(
                    containerColor = ArcCyan,
                    contentColor = ObsidianVoid
                ),
                modifier = Modifier.testTag("persona_dialog_save_button")
            ) {
                Text("Save & Activate")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel", color = TextSecondary)
            }
        }
    )
}

private fun formatFactor(value: Float): String =
    String.format(Locale.US, "%.2f", value)
