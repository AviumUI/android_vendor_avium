// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0
package org.avium.mountmanager.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.avium.mountmanager.AppEntry
import org.avium.mountmanager.AssetInfo
import org.avium.mountmanager.DsuSlotEntry
import org.avium.mountmanager.ManagedResourceEntry
import org.avium.mountmanager.ui.R
import org.avium.mountmanager.ui.RuleDraft
import org.avium.mountmanager.ui.theme.StatusPalette

private val HIDE_PRESETS = listOf(
    "/data/adb",
    "/data/local/tmp",
    "/system/bin/su",
    "/vendor/bin",
    "/sbin",
)

private val HIDE_CONTENTS_PRESETS = listOf(
    "/storage/emulated/0/Download/Private",
    "/storage/emulated/0/Documents/Private",
    "/data/local/tmp",
)

private val FILESYSTEM_OPTIONS = listOf("ext4", "f2fs", "erofs", "exfat", "vfat", "ntfs")

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun RuleEditorSheet(
    initialDraft: RuleDraft,
    apps: List<AppEntry>,
    assets: List<AssetInfo>,
    managedResources: List<ManagedResourceEntry>,
    dsuSlots: List<DsuSlotEntry>,
    listDirectory: suspend (String) -> Result<List<String>>,
    onRequestImportFolder: (onImported: (String) -> Unit) -> Unit,
    onRequestImportFile: (onImported: (String) -> Unit) -> Unit,
    onRequestImportImage: (onImported: (String) -> Unit) -> Unit,
    onDismiss: () -> Unit,
    onSave: (RuleDraft) -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var draft by remember(initialDraft) { mutableStateOf(initialDraft) }
    var dsuVerityEnabled by remember(initialDraft) {
        mutableStateOf(initialDraft.extra.endsWith(":verity"))
    }
    var selectedDsuKey by remember(initialDraft) {
        mutableStateOf(initialDraft.extra.removeSuffix(":verity"))
    }
    var showAppPicker by remember { mutableStateOf(false) }
    var showDirBrowser by remember { mutableStateOf(false) }
    var validationErrorRes by remember { mutableStateOf<Int?>(null) }

    val selectedApp = remember(draft.packageName, draft.userId, apps) {
        apps.firstOrNull { it.packageName == draft.packageName && it.userId == draft.userId }
            ?: apps.firstOrNull { it.packageName == draft.packageName }
    }

    val allDsuPartitions = remember(dsuSlots) {
        dsuSlots.flatMap { slot ->
            slot.partitions?.toList().orEmpty().map { part ->
                val s = part.slot.orEmpty().ifEmpty { slot.slot.orEmpty() }
                val n = part.name.orEmpty()
                "$s/$n" to part
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(14.dp),
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .navigationBarsPadding()
                .padding(bottom = 20.dp),
        ) {
            Text(
                text = stringResource(
                    if (draft.id.isBlank()) R.string.editor_title_new else R.string.editor_title_edit,
                ),
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
            )

            Text(
                text = stringResource(R.string.editor_step_app),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.SemiBold,
            )
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { showAppPicker = true },
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.padding(14.dp),
                ) {
                    if (draft.packageName.isNotBlank()) {
                        val label = selectedApp?.label.orEmpty().ifBlank { draft.packageName }
                        AppIconBadge(packageName = draft.packageName, label = label)
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = label,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = draft.packageName,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        TextButton(onClick = { showAppPicker = true }) {
                            Text(stringResource(R.string.editor_change_app))
                        }
                    } else {
                        Icon(
                            painter = painterResource(R.drawable.ic_apps),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            text = stringResource(R.string.editor_pick_app),
                            style = MaterialTheme.typography.bodyLarge,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }

            Text(
                text = stringResource(R.string.editor_step_mode),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.SemiBold,
            )
            val modes = listOf(
                "hide" to R.string.mode_hide_desc,
                "hide_contents" to R.string.mode_hide_contents_desc,
                "magic" to R.string.mode_magic_desc,
                "bind_file" to R.string.mode_bind_file_desc,
                "block" to R.string.mode_block_desc,
                "dsu" to R.string.mode_dsu_desc,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                modes.forEach { (modeKey, _) ->
                    FilterChip(
                        selected = draft.mode == modeKey,
                        onClick = {
                            draft = draft.copy(mode = modeKey)
                            validationErrorRes = null
                        },
                        leadingIcon = {
                            Icon(
                                painter = painterResource(FormatUtils.modeIconRes(modeKey)),
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                        },
                        label = { Text(stringResource(FormatUtils.modeLabelRes(modeKey))) },
                    )
                }
            }
            val currentDescRes = modes.firstOrNull { it.first == draft.mode }?.second
                ?: R.string.mode_hide_desc
            Text(
                text = stringResource(currentDescRes),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            HorizontalDivider()
            Text(
                text = stringResource(R.string.editor_step_config),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.SemiBold,
            )

            if (draft.mode == "hide_contents") {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = StatusPalette.warningContainer(),
                    contentColor = StatusPalette.warningContent(),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = stringResource(R.string.editor_hide_contents_warning),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                OutlinedTextField(
                    value = draft.target,
                    onValueChange = {
                        draft = draft.copy(target = it)
                        validationErrorRes = null
                    },
                    label = { Text(stringResource(R.string.editor_target_path)) },
                    placeholder = { Text(stringResource(R.string.editor_target_path_hint)) },
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                    modifier = Modifier.weight(1f),
                )
                FilledTonalButton(onClick = { showDirBrowser = true }) {
                    Icon(
                        painter = painterResource(R.drawable.ic_folder),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.action_browse))
                }
            }

            if (draft.mode == "hide" || draft.mode == "hide_contents") {
                Text(
                    text = stringResource(R.string.editor_presets_label),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                val presets = if (draft.mode == "hide") HIDE_PRESETS else HIDE_CONTENTS_PRESETS
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    presets.forEach { preset ->
                        AssistChip(
                            onClick = {
                                draft = draft.copy(target = preset)
                                validationErrorRes = null
                            },
                            label = {
                                Text(
                                    preset,
                                    fontFamily = FontFamily.Monospace,
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            },
                        )
                    }
                }
            }

            when (draft.mode) {
                "magic", "bind_file" -> {
                    Text(
                        text = stringResource(R.string.editor_select_asset),
                        style = MaterialTheme.typography.labelLarge,
                    )
                    val matchingAssets = assets.filter { !it.isImage }
                    if (matchingAssets.isEmpty()) {
                        Text(
                            text = stringResource(R.string.editor_no_assets),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            matchingAssets.forEach { asset ->
                                val id = asset.id.orEmpty()
                                FilterChip(
                                    selected = draft.assetId == id,
                                    onClick = { draft = draft.copy(assetId = id) },
                                    label = {
                                        Text(
                                            asset.name.orEmpty().ifBlank { id },
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    },
                                )
                            }
                        }
                    }
                    OutlinedButton(
                        onClick = {
                            if (draft.mode == "magic") {
                                onRequestImportFolder { id -> draft = draft.copy(assetId = id) }
                            } else {
                                onRequestImportFile { id -> draft = draft.copy(assetId = id) }
                            }
                        },
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_upload_file),
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            stringResource(
                                if (draft.mode == "magic") R.string.action_import_folder else R.string.action_import_file,
                            ),
                        )
                    }
                }

                "block" -> {
                    Text(
                        text = stringResource(R.string.editor_select_resource),
                        style = MaterialTheme.typography.labelLarge,
                    )
                    val imageAssets = assets.filter { it.isImage }
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        imageAssets.forEach { asset ->
                            val id = asset.id.orEmpty()
                            FilterChip(
                                selected = draft.assetId == id,
                                onClick = { draft = draft.copy(assetId = id) },
                                label = { Text(asset.name.orEmpty().ifBlank { id }) },
                            )
                        }
                        managedResources.forEach { res ->
                            val id = res.id.orEmpty()
                            FilterChip(
                                selected = draft.assetId == id,
                                onClick = { draft = draft.copy(assetId = id) },
                                label = { Text(id) },
                            )
                        }
                    }
                    OutlinedButton(
                        onClick = {
                            onRequestImportImage { id -> draft = draft.copy(assetId = id) }
                        },
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_upload_file),
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.action_import_image))
                    }
                    Text(
                        text = stringResource(R.string.editor_filesystem),
                        style = MaterialTheme.typography.labelLarge,
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FILESYSTEM_OPTIONS.forEach { fs ->
                            FilterChip(
                                selected = draft.filesystem == fs,
                                onClick = { draft = draft.copy(filesystem = fs) },
                                label = { Text(fs) },
                            )
                        }
                    }
                    OutlinedTextField(
                        value = draft.relativePath,
                        onValueChange = { draft = draft.copy(relativePath = it) },
                        label = { Text(stringResource(R.string.editor_relative_path)) },
                        placeholder = { Text(stringResource(R.string.editor_relative_path_hint)) },
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                "dsu" -> {
                    Text(
                        text = stringResource(R.string.editor_select_dsu_partition),
                        style = MaterialTheme.typography.labelLarge,
                    )
                    if (allDsuPartitions.isEmpty()) {
                        Text(
                            text = stringResource(R.string.editor_no_dsu_partitions),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            allDsuPartitions.forEach { (key, part) ->
                                FilterChip(
                                    selected = selectedDsuKey == key,
                                    onClick = {
                                        selectedDsuKey = key
                                        dsuVerityEnabled = part.hasAvbHashtree
                                    },
                                    label = { Text(key, fontFamily = FontFamily.Monospace) },
                                )
                            }
                        }
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = stringResource(R.string.editor_enable_avb_verity),
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f),
                        )
                        Switch(
                            checked = dsuVerityEnabled,
                            onCheckedChange = { dsuVerityEnabled = it },
                        )
                    }
                    OutlinedTextField(
                        value = draft.relativePath,
                        onValueChange = { draft = draft.copy(relativePath = it) },
                        label = { Text(stringResource(R.string.editor_relative_path)) },
                        placeholder = { Text(stringResource(R.string.editor_relative_path_hint)) },
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = stringResource(R.string.editor_rule_enabled),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Switch(
                    checked = draft.enabled,
                    onCheckedChange = { draft = draft.copy(enabled = it) },
                )
            }

            if (validationErrorRes != null) {
                Text(
                    text = stringResource(validationErrorRes!!),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                )
            }

            Spacer(Modifier.height(4.dp))
            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                OutlinedButton(
                    onClick = onDismiss,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(stringResource(R.string.action_cancel))
                }
                Button(
                    onClick = {
                        val trimmedTarget = draft.target.trim().trimEnd('/').ifEmpty { "/" }
                        val err = when {
                            draft.packageName.isBlank() -> R.string.editor_validation_app
                            !draft.target.trim().startsWith("/") -> R.string.editor_validation_target
                            draft.mode == "hide_contents" && (
                                trimmedTarget == "/storage/emulated/0" ||
                                    trimmedTarget == "/sdcard" ||
                                    trimmedTarget == "/"
                                ) -> R.string.editor_validation_sdcard_root
                            draft.mode in setOf("magic", "bind_file", "block") && draft.assetId.isBlank() ->
                                R.string.editor_validation_asset
                            draft.mode == "dsu" && selectedDsuKey.isBlank() ->
                                R.string.editor_validation_dsu
                            else -> null
                        }
                        if (err != null) {
                            validationErrorRes = err
                        } else {
                            val finalDraft = if (draft.mode == "dsu") {
                                val extraVal = if (dsuVerityEnabled) "$selectedDsuKey:verity" else selectedDsuKey
                                draft.copy(extra = extraVal)
                            } else {
                                draft
                            }
                            onSave(finalDraft)
                        }
                    },
                    modifier = Modifier.weight(1f),
                ) {
                    Text(stringResource(R.string.action_save))
                }
            }
        }
    }

    if (showAppPicker) {
        AppPickerDialog(
            apps = apps,
            onDismiss = { showAppPicker = false },
            onSelected = { app ->
                draft = draft.copy(
                    packageName = app.packageName.orEmpty(),
                    userId = app.userId,
                )
                validationErrorRes = null
                showAppPicker = false
            },
        )
    }

    if (showDirBrowser) {
        DirectoryBrowserDialog(
            initialPath = draft.target.ifBlank { "/" },
            listDirectory = listDirectory,
            onDismiss = { showDirBrowser = false },
            onPathSelected = { selected ->
                draft = draft.copy(target = selected)
                validationErrorRes = null
                showDirBrowser = false
            },
        )
    }
}
