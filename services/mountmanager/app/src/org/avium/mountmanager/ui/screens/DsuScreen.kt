// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0
package org.avium.mountmanager.ui.screens

import android.content.Context
import android.content.Intent
import android.provider.DocumentsContract
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TonalToggleButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import org.avium.mountmanager.DsuPartitionEntry
import org.avium.mountmanager.DsuSlotEntry
import org.avium.mountmanager.ServiceState
import org.avium.mountmanager.ui.DsuFbePasswordPrompt
import org.avium.mountmanager.ui.R
import org.avium.mountmanager.ui.RuleDraft
import org.avium.mountmanager.ui.components.EmptyStateCard
import org.avium.mountmanager.ui.components.FormatUtils
import org.avium.mountmanager.ui.components.StatusPill
import org.avium.mountmanager.ui.components.SwitchSettingListItem
import org.avium.mountmanager.ui.components.groupedItemShape
import org.avium.mountmanager.ui.theme.StatusPalette

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun DsuScreen(
    serviceState: ServiceState?,
    slots: List<DsuSlotEntry>,
    isBusy: Boolean,
    fbePasswordPrompt: DsuFbePasswordPrompt?,
    onMapPartition: (slot: String, partitionName: String, enableVerity: Boolean, readOnly: Boolean) -> Unit,
    onUnmapPartition: (slot: String, partitionName: String) -> Unit,
    onMountPartition: (slot: String, partitionName: String, fsType: String, readOnly: Boolean) -> Unit,
    onUnmountPartition: (slot: String, partitionName: String) -> Unit,
    onMountUserdataExternal: (
        slot: String,
        userId: Int,
        secret: String,
        readOnly: Boolean,
        fromPasswordDialog: Boolean,
    ) -> Unit,
    onUnmountUserdataExternal: (slot: String) -> Unit,
    onDismissFbePasswordPrompt: () -> Unit,
    onShowError: (resId: Int) -> Unit,
    onBindToApp: (RuleDraft) -> Unit,
) {
    val context = LocalContext.current
    var mapTarget by remember { mutableStateOf<Pair<String, DsuPartitionEntry>?>(null) }
    var mountTarget by remember { mutableStateOf<Pair<String, DsuPartitionEntry>?>(null) }
    var userdataMountTarget by remember { mutableStateOf<String?>(null) }

    val anyRunning = remember(slots) { slots.any { it.running } }

    LazyColumn(
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 96.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        item(key = "dsu_status") {
            Surface(
                shape = MaterialTheme.shapes.large,
                color = MaterialTheme.colorScheme.surfaceBright,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.padding(bottom = if (anyRunning) 16.dp else 4.dp),
                ) {
                    val avail = serviceState?.dsuAvailable == true
                    ListItem(
                        headlineContent = {
                            Text(
                                text = stringResource(R.string.dsu_title),
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.Bold,
                            )
                        },
                        trailingContent = {
                            StatusPill(
                                text = stringResource(
                                    if (avail) R.string.dsu_available else R.string.dsu_unavailable,
                                ),
                                containerColor = if (avail) StatusPalette.healthyContainer() else StatusPalette.dangerContainer(),
                                contentColor = if (avail) StatusPalette.healthyContent() else StatusPalette.dangerContent(),
                                iconRes = R.drawable.ic_layers,
                            )
                        },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    )
                    if (anyRunning) {
                        Surface(
                            shape = MaterialTheme.shapes.medium,
                            color = StatusPalette.warningContainer(),
                            contentColor = StatusPalette.warningContent(),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.dsu_running_warning),
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.padding(12.dp),
                            )
                        }
                    }
                }
            }
        }

        if (slots.isEmpty()) {
            item(key = "empty_dsu") {
                EmptyStateCard(
                    iconRes = R.drawable.ic_layers,
                    title = stringResource(R.string.empty_dsu_title),
                    subtitle = stringResource(R.string.empty_dsu_subtitle),
                )
            }
        } else {
            items(slots, key = { it.slot.orEmpty() }) { slotEntry ->
                val slotName = slotEntry.slot.orEmpty()
                Surface(
                    shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.surfaceBright,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.padding(bottom = 16.dp),
                    ) {
                        ListItem(
                            headlineContent = {
                                Text(
                                    text = stringResource(R.string.dsu_slot_header, slotName),
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    fontFamily = FontFamily.Monospace,
                                )
                            },
                            trailingContent = {
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    if (slotEntry.running) {
                                        StatusPill(
                                            text = stringResource(R.string.dsu_badge_running),
                                            containerColor = StatusPalette.warningContainer(),
                                            contentColor = StatusPalette.warningContent(),
                                        )
                                    }
                                    if (slotEntry.active) {
                                        StatusPill(
                                            text = stringResource(R.string.dsu_badge_active),
                                            containerColor = StatusPalette.healthyContainer(),
                                            contentColor = StatusPalette.healthyContent(),
                                        )
                                    }
                                    if (slotEntry.enabled) {
                                        StatusPill(text = stringResource(R.string.dsu_badge_enabled))
                                    }
                                }
                            },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                        )

                        Column(
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.padding(horizontal = 14.dp),
                        ) {
                            if (!slotEntry.running) {
                                DsuUserdataExternalSection(
                                    slotEntry = slotEntry,
                                    isBusy = isBusy,
                                    onRequestMount = { userdataMountTarget = slotName },
                                    onOpenFiles = { uuid ->
                                        if (!openExternalStorageInFiles(context, uuid)) {
                                            onShowError(R.string.msg_open_file_manager_failed)
                                        }
                                    },
                                    onUnmount = { onUnmountUserdataExternal(slotName) },
                                )
                            }

                            val partitions = slotEntry.partitions?.toList().orEmpty()
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                partitions.forEachIndexed { index, part ->
                                    DsuPartitionCard(
                                        slotName = part.slot.orEmpty().ifEmpty { slotName },
                                        partition = part,
                                        shape = groupedItemShape(index, partitions.size, outer = 20.dp, inner = 4.dp),
                                        isBusy = isBusy,
                                        onMap = { mapTarget = (part.slot.orEmpty().ifEmpty { slotName }) to part },
                                        onUnmap = {
                                            onUnmapPartition(
                                                part.slot.orEmpty().ifEmpty { slotName },
                                                part.name.orEmpty(),
                                            )
                                        },
                                        onMount = { mountTarget = (part.slot.orEmpty().ifEmpty { slotName }) to part },
                                        onUnmount = {
                                            onUnmountPartition(
                                                part.slot.orEmpty().ifEmpty { slotName },
                                                part.name.orEmpty(),
                                            )
                                        },
                                        onBindToApp = {
                                            val s = part.slot.orEmpty().ifEmpty { slotName }
                                            val n = part.name.orEmpty()
                                            val extra = if (part.hasAvbHashtree) "$s/$n:verity" else "$s/$n"
                                            onBindToApp(
                                                RuleDraft(
                                                    mode = "dsu",
                                                    extra = extra,
                                                    filesystem = part.fsType.orEmpty().ifBlank { "ext4" },
                                                ),
                                            )
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    userdataMountTarget?.let { slotName ->
        DsuUserdataMountDialog(
            slotName = slotName,
            isBusy = isBusy,
            onDismiss = { userdataMountTarget = null },
            onConfirm = { secret, readOnly ->
                userdataMountTarget = null
                onMountUserdataExternal(slotName, 0, secret, readOnly, false)
            },
        )
    }

    fbePasswordPrompt?.let { prompt ->
        DsuFbePasswordDialog(
            prompt = prompt,
            isBusy = isBusy,
            onDismiss = onDismissFbePasswordPrompt,
            onSubmit = { secret, readOnly ->
                onMountUserdataExternal(prompt.slot, prompt.userId, secret, readOnly, true)
            },
        )
    }

    mapTarget?.let { (slotName, part) ->
        var enableVerity by remember(slotName, part.name) { mutableStateOf(part.hasAvbHashtree) }
        var readOnly by remember(slotName, part.name) { mutableStateOf(true) }
        AlertDialog(
            onDismissRequest = { mapTarget = null },
            shape = RoundedCornerShape(28.dp),
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            title = { Text(stringResource(R.string.dialog_map_dsu_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "$slotName / ${part.name.orEmpty()}",
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        SwitchSettingListItem(
                            headline = stringResource(R.string.editor_enable_avb_verity),
                            checked = enableVerity,
                            enabled = part.hasAvbHashtree,
                            onCheckedChange = { enableVerity = it },
                            shape = groupedItemShape(0, 2, outer = 20.dp, inner = 4.dp),
                        )
                        SwitchSettingListItem(
                            headline = stringResource(R.string.field_read_only),
                            checked = readOnly,
                            onCheckedChange = { readOnly = it },
                            shape = groupedItemShape(1, 2, outer = 20.dp, inner = 4.dp),
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        onMapPartition(slotName, part.name.orEmpty(), enableVerity, readOnly)
                        mapTarget = null
                    },
                    shapes = ButtonDefaults.shapes(),
                ) {
                    Text(stringResource(R.string.action_map))
                }
            },
            dismissButton = {
                OutlinedButton(
                    onClick = { mapTarget = null },
                    shapes = ButtonDefaults.shapes(),
                ) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }

    mountTarget?.let { (slotName, part) ->
        var fsType by remember(slotName, part.name) {
            mutableStateOf(part.fsType.orEmpty().ifBlank { "ext4" })
        }
        var readOnly by remember(slotName, part.name) { mutableStateOf(true) }
        val fsOptions = listOf("ext4", "erofs", "f2fs")
        AlertDialog(
            onDismissRequest = { mountTarget = null },
            shape = RoundedCornerShape(28.dp),
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            title = { Text(stringResource(R.string.dialog_mount_dsu_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        text = "$slotName / ${part.name.orEmpty()}",
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        fsOptions.forEachIndexed { index, fs ->
                            val shapes = when (index) {
                                0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                                fsOptions.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                                else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                            }
                            TonalToggleButton(
                                checked = fsType == fs,
                                onCheckedChange = { if (it) fsType = fs },
                                shapes = shapes,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp),
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(fs)
                            }
                        }
                    }
                    SwitchSettingListItem(
                        headline = stringResource(R.string.field_read_only),
                        checked = readOnly,
                        onCheckedChange = { readOnly = it },
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        onMountPartition(slotName, part.name.orEmpty(), fsType, readOnly)
                        mountTarget = null
                    },
                    shapes = ButtonDefaults.shapes(),
                ) {
                    Text(stringResource(R.string.action_mount))
                }
            },
            dismissButton = {
                OutlinedButton(
                    onClick = { mountTarget = null },
                    shapes = ButtonDefaults.shapes(),
                ) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun DsuUserdataExternalSection(
    slotEntry: DsuSlotEntry,
    isBusy: Boolean,
    onRequestMount: () -> Unit,
    onOpenFiles: (uuid: String) -> Unit,
    onUnmount: () -> Unit,
) {
    val mounted = slotEntry.userdataExternalMounted
    val uuid = slotEntry.userdataExternalUuid.orEmpty()
    val volId = slotEntry.userdataExternalVolId.orEmpty()
    val externalPath = slotEntry.userdataExternalPath.orEmpty().ifBlank {
        if (uuid.isNotBlank()) "/storage/$uuid" else ""
    }

    Surface(
        shape = MaterialTheme.shapes.medium,
        color = if (mounted) {
            StatusPalette.healthyContainer().copy(alpha = 0.55f)
        } else {
            MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.5f)
        },
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.padding(bottom = 12.dp),
        ) {
            ListItem(
                leadingContent = {
                    Icon(
                        painter = painterResource(R.drawable.ic_storage),
                        contentDescription = null,
                        tint = if (mounted) {
                            StatusPalette.healthyContent()
                        } else {
                            MaterialTheme.colorScheme.onSecondaryContainer
                        },
                        modifier = Modifier.size(20.dp),
                    )
                },
                headlineContent = {
                    Text(
                        text = stringResource(R.string.dsu_userdata_external_title),
                        fontWeight = FontWeight.SemiBold,
                    )
                },
                supportingContent = if (!mounted) {
                    {
                        Text(text = stringResource(R.string.dsu_userdata_external_subtitle))
                    }
                } else {
                    null
                },
                trailingContent = if (mounted) {
                    {
                        StatusPill(
                            text = stringResource(R.string.dsu_userdata_badge_mounted),
                            containerColor = StatusPalette.healthyContainer(),
                            contentColor = StatusPalette.healthyContent(),
                            iconRes = R.drawable.ic_verified_user,
                        )
                    }
                } else {
                    null
                },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            )

            Column(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(horizontal = 16.dp),
            ) {
                if (!mounted) {
                    FilledTonalButton(
                        onClick = onRequestMount,
                        shapes = ButtonDefaults.shapes(),
                        enabled = !isBusy,
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_shield_lock),
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.action_mount_dsu_userdata_external))
                    }
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        if (externalPath.isNotBlank()) {
                            Text(
                                text = "${stringResource(R.string.label_mount_path)}: $externalPath",
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        if (volId.isNotBlank()) {
                            Text(
                                text = "volId: $volId",
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (uuid.isNotBlank()) {
                            Text(
                                text = "UUID: $uuid",
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        FilledTonalButton(
                            onClick = { onOpenFiles(uuid) },
                            shapes = ButtonDefaults.shapes(),
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_folder),
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.action_open_file_manager))
                        }
                        OutlinedButton(
                            onClick = onUnmount,
                            shapes = ButtonDefaults.shapes(),
                            enabled = !isBusy,
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_link_off),
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.action_unmount_dsu_userdata_external))
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun DsuUserdataMountDialog(
    slotName: String,
    isBusy: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (secret: String, readOnly: Boolean) -> Unit,
) {
    var secret by remember(slotName) { mutableStateOf("") }
    var showSecret by remember(slotName) { mutableStateOf(false) }
    var readOnly by remember(slotName) { mutableStateOf(true) }

    val closeSafely = {
        secret = ""
        showSecret = false
        onDismiss()
    }

    AlertDialog(
        onDismissRequest = closeSafely,
        shape = RoundedCornerShape(28.dp),
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        title = { Text(stringResource(R.string.dialog_mount_dsu_userdata_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    text = stringResource(R.string.dsu_slot_header, slotName),
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = stringResource(R.string.dialog_mount_dsu_userdata_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = secret,
                    onValueChange = { secret = it },
                    label = { Text(stringResource(R.string.field_dsu_secret_label)) },
                    supportingText = { Text(stringResource(R.string.field_dsu_secret_helper)) },
                    singleLine = true,
                    visualTransformation = if (showSecret) {
                        VisualTransformation.None
                    } else {
                        PasswordVisualTransformation()
                    },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    trailingIcon = {
                        IconButton(
                            onClick = { showSecret = !showSecret },
                            shapes = IconButtonDefaults.shapes(),
                        ) {
                            Icon(
                                painter = painterResource(
                                    if (showSecret) R.drawable.ic_visibility_off else R.drawable.ic_visibility,
                                ),
                                contentDescription = stringResource(R.string.cd_toggle_password_visibility),
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                SwitchSettingListItem(
                    headline = stringResource(R.string.field_read_only),
                    checked = readOnly,
                    onCheckedChange = { readOnly = it },
                )
            }
        },
        confirmButton = {
            Button(
                enabled = !isBusy,
                onClick = {
                    val submitted = secret
                    secret = ""
                    showSecret = false
                    onConfirm(submitted, readOnly)
                },
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(R.string.action_mount))
            }
        },
        dismissButton = {
            OutlinedButton(
                onClick = closeSafely,
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun DsuFbePasswordDialog(
    prompt: DsuFbePasswordPrompt,
    isBusy: Boolean,
    onDismiss: () -> Unit,
    onSubmit: (secret: String, readOnly: Boolean) -> Unit,
) {
    var secret by remember(prompt.slot, prompt.isRetry, prompt.errorDetail) { mutableStateOf("") }
    var showSecret by remember(prompt.slot) { mutableStateOf(false) }
    var readOnly by remember(prompt.slot, prompt.readOnly) { mutableStateOf(prompt.readOnly) }

    val closeSafely = {
        if (!isBusy) {
            secret = ""
            showSecret = false
            onDismiss()
        }
    }

    AlertDialog(
        onDismissRequest = closeSafely,
        shape = RoundedCornerShape(28.dp),
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        title = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_shield_lock),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(22.dp),
                )
                Text(stringResource(R.string.dialog_dsu_fbe_password_title))
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    text = stringResource(R.string.dialog_dsu_fbe_password_desc, prompt.slot),
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (prompt.isRetry || !prompt.errorDetail.isNullOrBlank()) {
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = StatusPalette.dangerContainer(),
                        contentColor = StatusPalette.dangerContent(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                            modifier = Modifier.padding(10.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.dialog_dsu_fbe_password_retry),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                            if (!prompt.errorDetail.isNullOrBlank()) {
                                Text(
                                    text = prompt.errorDetail,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                )
                            }
                        }
                    }
                }
                OutlinedTextField(
                    value = secret,
                    onValueChange = { secret = it },
                    enabled = !isBusy,
                    label = { Text(stringResource(R.string.field_dsu_fbe_secret_required)) },
                    isError = prompt.isRetry && secret.isEmpty(),
                    singleLine = true,
                    visualTransformation = if (showSecret) {
                        VisualTransformation.None
                    } else {
                        PasswordVisualTransformation()
                    },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    trailingIcon = {
                        IconButton(
                            onClick = { showSecret = !showSecret },
                            shapes = IconButtonDefaults.shapes(),
                            enabled = !isBusy,
                        ) {
                            Icon(
                                painter = painterResource(
                                    if (showSecret) R.drawable.ic_visibility_off else R.drawable.ic_visibility,
                                ),
                                contentDescription = stringResource(R.string.cd_toggle_password_visibility),
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                SwitchSettingListItem(
                    headline = stringResource(R.string.field_read_only),
                    checked = readOnly,
                    enabled = !isBusy,
                    onCheckedChange = { readOnly = it },
                )
            }
        },
        confirmButton = {
            Button(
                enabled = !isBusy && secret.isNotEmpty(),
                onClick = {
                    val submitted = secret
                    secret = ""
                    showSecret = false
                    onSubmit(submitted, readOnly)
                },
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(R.string.action_unlock_and_mount))
            }
        },
        dismissButton = {
            OutlinedButton(
                enabled = !isBusy,
                onClick = closeSafely,
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )
}

private fun openExternalStorageInFiles(context: Context, uuid: String): Boolean {
    val candidates = buildList {
        if (uuid.isNotBlank()) {
            val rootUri = DocumentsContract.buildRootUri(
                "com.android.externalstorage.documents",
                uuid,
            )
            add(
                Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(rootUri, DocumentsContract.Root.MIME_TYPE_ITEM)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                },
            )
            val docUri = DocumentsContract.buildDocumentUri(
                "com.android.externalstorage.documents",
                "$uuid:",
            )
            add(
                Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(docUri, DocumentsContract.Document.MIME_TYPE_DIR)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                },
            )
        }
        add(
            Intent(Intent.ACTION_VIEW).apply {
                type = DocumentsContract.Root.MIME_TYPE_ITEM
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            },
        )
        add(
            Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            },
        )
    }
    for (intent in candidates) {
        if (runCatching { context.startActivity(intent) }.isSuccess) {
            return true
        }
    }
    return false
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun DsuPartitionCard(
    slotName: String,
    partition: DsuPartitionEntry,
    shape: Shape,
    isBusy: Boolean,
    onMap: () -> Unit,
    onUnmap: () -> Unit,
    onMount: () -> Unit,
    onUnmount: () -> Unit,
    onBindToApp: () -> Unit,
) {
    val isMounted = !partition.mountPath.isNullOrBlank()
    Surface(
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.padding(bottom = 12.dp),
        ) {
            ListItem(
                headlineContent = {
                    Text(
                        text = partition.name.orEmpty(),
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                    )
                },
                trailingContent = {
                    Text(
                        text = FormatUtils.formatBytes(partition.sizeBytes),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            )

            Column(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(horizontal = 16.dp),
            ) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (partition.mapped) {
                        StatusPill(
                            text = stringResource(R.string.dsu_badge_mapped),
                            containerColor = StatusPalette.healthyContainer(),
                            contentColor = StatusPalette.healthyContent(),
                        )
                    }
                    if (partition.hasAvbHashtree) {
                        StatusPill(
                            text = stringResource(R.string.dsu_badge_avb),
                            iconRes = R.drawable.ic_verified_user,
                            containerColor = MaterialTheme.colorScheme.secondaryContainer,
                            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        )
                    }
                    if (!partition.fsType.isNullOrBlank()) {
                        StatusPill(text = partition.fsType.orEmpty())
                    }
                    StatusPill(
                        text = stringResource(
                            if (partition.readOnly) R.string.label_read_only else R.string.label_read_write,
                        ),
                    )
                }

                if (partition.inUseByRunningDsu) {
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = StatusPalette.dangerContainer(),
                        contentColor = StatusPalette.dangerContent(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = stringResource(R.string.dsu_badge_locked),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        )
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    if (!partition.blockDevice.isNullOrBlank()) {
                        Text(
                            text = "dev: ${partition.blockDevice}",
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (!partition.verityDevice.isNullOrBlank()) {
                        Text(
                            text = "verity: ${partition.verityDevice}",
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    if (isMounted) {
                        Text(
                            text = "${stringResource(R.string.label_mount_path)}: ${partition.mountPath}",
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (!partition.mapped) {
                        FilledTonalButton(
                            onClick = onMap,
                            shapes = ButtonDefaults.shapes(),
                            enabled = !isBusy,
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_link),
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(stringResource(R.string.action_map))
                        }
                    } else {
                        if (!isMounted) {
                            FilledTonalButton(
                                onClick = onMount,
                                shapes = ButtonDefaults.shapes(),
                                enabled = !isBusy,
                            ) {
                                Text(stringResource(R.string.action_mount))
                            }
                        } else {
                            OutlinedButton(
                                onClick = onUnmount,
                                shapes = ButtonDefaults.shapes(),
                                enabled = !isBusy,
                            ) {
                                Text(stringResource(R.string.action_unmount))
                            }
                        }
                        OutlinedButton(
                            onClick = onUnmap,
                            shapes = ButtonDefaults.shapes(),
                            enabled = !isBusy && !partition.inUseByRunningDsu,
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_link_off),
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(stringResource(R.string.action_unmap))
                        }
                    }
                    OutlinedButton(
                        onClick = onBindToApp,
                        shapes = ButtonDefaults.shapes(),
                        enabled = !isBusy,
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_apps),
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.action_bind_to_app))
                    }
                }
            }
        }
    }
}
