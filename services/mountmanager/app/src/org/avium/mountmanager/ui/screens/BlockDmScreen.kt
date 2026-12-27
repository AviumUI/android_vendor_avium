// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0
package org.avium.mountmanager.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Clear
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.ContainedLoadingIndicator
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.util.Locale
import org.avium.mountmanager.AssetInfo
import org.avium.mountmanager.AvbInfoEntry
import org.avium.mountmanager.BlockDeviceEntry
import org.avium.mountmanager.DmDeviceEntry
import org.avium.mountmanager.ManagedResourceEntry
import org.avium.mountmanager.ui.R
import org.avium.mountmanager.ui.components.ConfirmActionDialog
import org.avium.mountmanager.ui.components.EmptyStateCard
import org.avium.mountmanager.ui.components.FormatUtils
import org.avium.mountmanager.ui.components.SectionHeader
import org.avium.mountmanager.ui.components.SegmentedSubTabs
import org.avium.mountmanager.ui.components.StatusPill
import org.avium.mountmanager.ui.components.SwitchSettingListItem
import org.avium.mountmanager.ui.components.groupedItemShape
import org.avium.mountmanager.ui.theme.StatusPalette

private val VERITY_MODES = listOf("eio", "restart", "ignore_corruption", "check_at_most_once")
private val FS_TYPES = listOf("ext4", "f2fs", "erofs", "exfat", "vfat", "ntfs")
private val FORMAT_FS_TYPES = listOf("ext4", "f2fs", "exfat", "vfat", "ntfs")

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun BlockDmScreen(
    blockDevices: List<BlockDeviceEntry>,
    dmDevices: List<DmDeviceEntry>,
    managedResources: List<ManagedResourceEntry>,
    assets: List<AssetInfo>,
    isBusy: Boolean,
    inspectAvb: suspend (String) -> Result<AvbInfoEntry>,
    onAttachLoop: (name: String, imageName: String, offsetBytes: Long, sizeLimitBytes: Long, readOnly: Boolean) -> Unit,
    onDetachLoop: (id: String) -> Unit,
    onCreateLinear: (name: String, device: String, offsetSectors: Long, sectors: Long, readOnly: Boolean) -> Unit,
    onCreateVerityFromAvb: (name: String, deviceOrId: String, verityMode: String) -> Unit,
    onCreateVerityManual: (
        name: String,
        dataDevice: String,
        hashDevice: String,
        dataBlockSize: Int,
        hashBlockSize: Int,
        dataBlocks: Long,
        hashStartBlock: Long,
        algorithm: String,
        rootDigest: String,
        salt: String,
    ) -> Unit,
    onCreateCrypt: (
        name: String,
        device: String,
        cipher: String,
        key: ByteArray,
        sectors: Long,
        offsetSectors: Long,
        ivOffsetSectors: Long,
        readOnly: Boolean,
    ) -> Unit,
    onRemoveMapping: (id: String) -> Unit,
    onSetSuspended: (id: String, suspended: Boolean) -> Unit,
    onForgetMissing: (id: String) -> Unit,
    onMountManaged: (id: String, fsType: String, readOnly: Boolean) -> Unit,
    onUnmountManaged: (id: String) -> Unit,
    onFormatManaged: (id: String, fsType: String) -> Unit,
    onCheckManaged: (id: String, fsType: String) -> Unit,
    onImportImage: () -> Unit,
    onImportFolder: () -> Unit,
    onDeleteAsset: (assetId: String) -> Unit,
    onShowError: (Int) -> Unit,
) {
    var subTab by remember { mutableIntStateOf(0) } // 0=Blocks, 1=DM & Verity, 2=Images & Assets
    var blockQuery by remember { mutableStateOf("") }
    var blockFilter by remember { mutableIntStateOf(0) } // 0=All, 1=DM, 2=Loop, 3=DSU, 4=Managed

    var avbInspectTarget by remember { mutableStateOf<String?>(null) }
    var showLinearDialog by remember { mutableStateOf(false) }
    var avbVerityPrefillDevice by remember { mutableStateOf<String?>(null) }
    var showAvbVerityDialog by remember { mutableStateOf(false) }
    var showManualVerityDialog by remember { mutableStateOf(false) }
    var showCryptDialog by remember { mutableStateOf(false) }
    var attachLoopImagePrefill by remember { mutableStateOf<String?>(null) }
    var showAttachLoopDialog by remember { mutableStateOf(false) }
    var mountTargetId by remember { mutableStateOf<String?>(null) }
    var formatTargetId by remember { mutableStateOf<String?>(null) }
    var deleteAssetTarget by remember { mutableStateOf<AssetInfo?>(null) }

    val managedByPath = remember(managedResources) {
        managedResources.associateBy { it.path.orEmpty() }
    }
    val managedById = remember(managedResources) {
        managedResources.associateBy { it.id.orEmpty() }
    }

    val filteredBlocks = remember(blockDevices, blockQuery, blockFilter) {
        val q = blockQuery.trim().lowercase(Locale.getDefault())
        blockDevices.filter { b ->
            val filterOk = when (blockFilter) {
                1 -> b.kind.equals("dm", ignoreCase = true) || !b.dmName.isNullOrBlank()
                2 -> b.kind.equals("loop", ignoreCase = true) || b.name.orEmpty().startsWith("loop")
                3 -> b.isDsu
                4 -> b.isManaged
                else -> true
            }
            val queryOk = q.isEmpty() ||
                b.name.orEmpty().lowercase(Locale.getDefault()).contains(q) ||
                b.devPath.orEmpty().lowercase(Locale.getDefault()).contains(q) ||
                b.dmName.orEmpty().lowercase(Locale.getDefault()).contains(q) ||
                b.byNameAlias.orEmpty().lowercase(Locale.getDefault()).contains(q) ||
                b.backingFile.orEmpty().lowercase(Locale.getDefault()).contains(q)
            filterOk && queryOk
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        SegmentedSubTabs(
            labels = listOf(
                stringResource(R.string.tab_block_devices),
                stringResource(R.string.tab_dm_verity),
                stringResource(R.string.tab_images_assets),
            ),
            selectedIndex = subTab,
            onSelected = { subTab = it },
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )

        when (subTab) {
            0 -> {
                LazyColumn(
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 96.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    item(key = "block_search") {
                        OutlinedTextField(
                            value = blockQuery,
                            onValueChange = { blockQuery = it },
                            placeholder = { Text(stringResource(R.string.search_blocks_hint)) },
                            leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                            trailingIcon = {
                                if (blockQuery.isNotEmpty()) {
                                    IconButton(
                                        onClick = { blockQuery = "" },
                                        shapes = IconButtonDefaults.shapes(),
                                    ) {
                                        Icon(Icons.Rounded.Clear, contentDescription = null)
                                    }
                                }
                            },
                            singleLine = true,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(bottom = 4.dp),
                        )
                    }
                    item(key = "block_filters") {
                        val chips = listOf(
                            0 to R.string.filter_all,
                            1 to R.string.filter_dm,
                            2 to R.string.filter_loop,
                            3 to R.string.filter_dsu,
                            4 to R.string.filter_managed,
                        )
                        LazyRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.padding(bottom = 6.dp),
                        ) {
                            items(chips) { (id, res) ->
                                FilterChip(
                                    selected = blockFilter == id,
                                    onClick = { blockFilter = id },
                                    label = { Text(stringResource(res)) },
                                )
                            }
                        }
                    }
                    if (filteredBlocks.isEmpty()) {
                        item(key = "empty_blocks") {
                            EmptyStateCard(
                                iconRes = R.drawable.ic_storage,
                                title = stringResource(R.string.empty_blocks),
                            )
                        }
                    } else {
                        itemsIndexed(
                            filteredBlocks,
                            key = { _, it -> it.devPath.orEmpty().ifBlank { it.name.orEmpty() } },
                        ) { index, dev ->
                            BlockDeviceCard(
                                entry = dev,
                                shape = groupedItemShape(index, filteredBlocks.size, outer = 20.dp, inner = 4.dp),
                                onInspectAvb = {
                                    avbInspectTarget = dev.devPath.orEmpty().ifBlank { dev.name.orEmpty() }
                                },
                            )
                        }
                    }
                }
            }

            1 -> {
                LazyColumn(
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 96.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    item(key = "dm_create_bar") {
                        Surface(
                            shape = MaterialTheme.shapes.large,
                            color = MaterialTheme.colorScheme.surfaceBright,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(bottom = 10.dp),
                        ) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.padding(14.dp),
                            ) {
                                FilledTonalButton(
                                    onClick = { showLinearDialog = true },
                                    shapes = ButtonDefaults.shapes(),
                                    enabled = !isBusy,
                                ) {
                                    Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text(stringResource(R.string.action_create_linear))
                                }
                                FilledTonalButton(
                                    onClick = {
                                        avbVerityPrefillDevice = null
                                        showAvbVerityDialog = true
                                    },
                                    shapes = ButtonDefaults.shapes(),
                                    enabled = !isBusy,
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_verified_user),
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Spacer(Modifier.width(4.dp))
                                    Text(stringResource(R.string.action_create_verity_avb))
                                }
                                OutlinedButton(
                                    onClick = { showManualVerityDialog = true },
                                    shapes = ButtonDefaults.shapes(),
                                    enabled = !isBusy,
                                ) {
                                    Text(stringResource(R.string.action_create_verity_manual))
                                }
                                OutlinedButton(
                                    onClick = { showCryptDialog = true },
                                    shapes = ButtonDefaults.shapes(),
                                    enabled = !isBusy,
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_shield_lock),
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Spacer(Modifier.width(4.dp))
                                    Text(stringResource(R.string.action_create_crypt))
                                }
                            }
                        }
                    }

                    if (dmDevices.isEmpty()) {
                        item(key = "empty_dm") {
                            EmptyStateCard(
                                iconRes = R.drawable.ic_memory,
                                title = stringResource(R.string.empty_dm),
                            )
                        }
                    } else {
                        itemsIndexed(
                            dmDevices,
                            key = { _, it -> it.name.orEmpty().ifBlank { it.devPath.orEmpty() } },
                        ) { index, dm ->
                            val managedRes = managedById["dm:${dm.name}"]
                                ?: managedByPath[dm.devPath.orEmpty()]
                            val resourceId = managedRes?.id.orEmpty().ifBlank { "dm:${dm.name}" }
                            DmDeviceCard(
                                entry = dm,
                                managedRes = managedRes,
                                shape = groupedItemShape(index, dmDevices.size, outer = 20.dp, inner = 4.dp),
                                isBusy = isBusy,
                                onToggleSuspend = { onSetSuspended(resourceId, !dm.suspended) },
                                onMount = { mountTargetId = resourceId },
                                onUnmount = { onUnmountManaged(resourceId) },
                                onCheckFs = { onCheckManaged(resourceId, "") },
                                onFormatFs = { formatTargetId = resourceId },
                                onRemove = { onRemoveMapping(resourceId) },
                                onForgetMissing = { onForgetMissing(resourceId) },
                            )
                        }
                    }
                }
            }

            else -> {
                LazyColumn(
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 96.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    item(key = "asset_actions") {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            FilledTonalButton(
                                onClick = onImportImage,
                                shapes = ButtonDefaults.shapes(),
                                enabled = !isBusy,
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_upload_file),
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.action_import_image))
                            }
                            OutlinedButton(
                                onClick = onImportFolder,
                                shapes = ButtonDefaults.shapes(),
                                enabled = !isBusy,
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_folder),
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.action_import_folder))
                            }
                            OutlinedButton(
                                onClick = {
                                    attachLoopImagePrefill = null
                                    showAttachLoopDialog = true
                                },
                                shapes = ButtonDefaults.shapes(),
                                enabled = !isBusy,
                            ) {
                                Text(stringResource(R.string.action_attach_loop))
                            }
                        }
                    }

                    if (managedResources.isEmpty() && assets.isEmpty()) {
                        item(key = "empty_assets") {
                            EmptyStateCard(
                                iconRes = R.drawable.ic_description,
                                title = stringResource(R.string.empty_assets),
                            )
                        }
                    } else {
                        if (managedResources.isNotEmpty()) {
                            item(key = "hdr_managed") {
                                SectionHeader(title = stringResource(R.string.section_managed_resources))
                            }
                            itemsIndexed(managedResources, key = { _, it -> "res:${it.id}" }) { index, res ->
                                ManagedResourceCard(
                                    res = res,
                                    shape = groupedItemShape(index, managedResources.size, outer = 20.dp, inner = 4.dp),
                                    isBusy = isBusy,
                                    onAttachLoop = {
                                        attachLoopImagePrefill = res.id.orEmpty().removePrefix("image:")
                                        showAttachLoopDialog = true
                                    },
                                    onDetachLoop = { onDetachLoop(res.id.orEmpty()) },
                                    onMount = { mountTargetId = res.id.orEmpty() },
                                    onUnmount = { onUnmountManaged(res.id.orEmpty()) },
                                    onCheckFs = { onCheckManaged(res.id.orEmpty(), "") },
                                    onFormatFs = { formatTargetId = res.id.orEmpty() },
                                    onRemoveMapping = { onRemoveMapping(res.id.orEmpty()) },
                                    onForgetMissing = { onForgetMissing(res.id.orEmpty()) },
                                )
                            }
                        }
                        if (assets.isNotEmpty()) {
                            item(key = "hdr_assets") {
                                SectionHeader(title = stringResource(R.string.section_imported_assets))
                            }
                            itemsIndexed(assets, key = { _, it -> "asset:${it.id}" }) { index, asset ->
                                AssetCard(
                                    asset = asset,
                                    shape = groupedItemShape(index, assets.size, outer = 20.dp, inner = 4.dp),
                                    isBusy = isBusy,
                                    onAttachLoop = {
                                        attachLoopImagePrefill = asset.name.orEmpty().ifBlank { asset.id.orEmpty() }
                                        showAttachLoopDialog = true
                                    },
                                    onDelete = { deleteAssetTarget = asset },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    avbInspectTarget?.let { target ->
        AvbInspectDialog(
            deviceOrId = target,
            inspectAvb = inspectAvb,
            onDismiss = { avbInspectTarget = null },
            onCreateAvbVerity = { dev ->
                avbInspectTarget = null
                avbVerityPrefillDevice = dev
                showAvbVerityDialog = true
            },
        )
    }

    if (showAttachLoopDialog) {
        AttachLoopDialog(
            initialImage = attachLoopImagePrefill.orEmpty(),
            onDismiss = { showAttachLoopDialog = false },
            onConfirm = { name, imageName, offset, limit, ro ->
                onAttachLoop(name, imageName, offset, limit, ro)
                showAttachLoopDialog = false
            },
            onInvalidInput = { onShowError(R.string.msg_invalid_number) },
        )
    }

    if (showLinearDialog) {
        CreateLinearDialog(
            onDismiss = { showLinearDialog = false },
            onConfirm = { name, dev, offset, sectors, ro ->
                onCreateLinear(name, dev, offset, sectors, ro)
                showLinearDialog = false
            },
            onInvalidInput = { onShowError(R.string.msg_invalid_number) },
        )
    }

    if (showAvbVerityDialog) {
        CreateVerityAvbDialog(
            initialDevice = avbVerityPrefillDevice.orEmpty(),
            onDismiss = { showAvbVerityDialog = false },
            onConfirm = { name, dev, mode ->
                onCreateVerityFromAvb(name, dev, mode)
                showAvbVerityDialog = false
            },
        )
    }

    if (showManualVerityDialog) {
        CreateVerityManualDialog(
            onDismiss = { showManualVerityDialog = false },
            onConfirm = { name, dataDev, hashDev, dataBs, hashBs, dataBlocks, hashStart, algo, digest, salt ->
                onCreateVerityManual(name, dataDev, hashDev, dataBs, hashBs, dataBlocks, hashStart, algo, digest, salt)
                showManualVerityDialog = false
            },
            onInvalidInput = { onShowError(R.string.msg_invalid_number) },
        )
    }

    if (showCryptDialog) {
        CreateCryptDialog(
            onDismiss = { showCryptDialog = false },
            onConfirm = { name, dev, cipher, key, sectors, offset, ivOffset, ro ->
                onCreateCrypt(name, dev, cipher, key, sectors, offset, ivOffset, ro)
                showCryptDialog = false
            },
            onInvalidHex = { onShowError(R.string.msg_invalid_hex_key) },
            onInvalidNumber = { onShowError(R.string.msg_invalid_number) },
        )
    }

    mountTargetId?.let { id ->
        var fsType by remember(id) { mutableStateOf("") }
        var readOnly by remember(id) { mutableStateOf(true) }
        val effectiveReadOnly = readOnly || fsType == "erofs"
        AlertDialog(
            onDismissRequest = { mountTargetId = null },
            shape = RoundedCornerShape(28.dp),
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            title = { Text(stringResource(R.string.dialog_mount_device_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(id, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        FilterChip(
                            selected = fsType.isEmpty(),
                            onClick = { fsType = "" },
                            label = { Text(stringResource(R.string.label_fs_auto)) },
                        )
                        FS_TYPES.forEach { fs ->
                            FilterChip(
                                selected = fsType == fs,
                                onClick = {
                                    fsType = fs
                                    if (fs == "erofs") readOnly = true
                                },
                                label = { Text(fs) },
                            )
                        }
                    }
                    SwitchSettingListItem(
                        headline = stringResource(R.string.field_read_only),
                        checked = effectiveReadOnly,
                        enabled = fsType != "erofs",
                        onCheckedChange = { readOnly = it },
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        onMountManaged(id, fsType, effectiveReadOnly)
                        mountTargetId = null
                    },
                    shapes = ButtonDefaults.shapes(),
                ) {
                    Text(stringResource(R.string.action_mount))
                }
            },
            dismissButton = {
                OutlinedButton(
                    onClick = { mountTargetId = null },
                    shapes = ButtonDefaults.shapes(),
                ) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }

    formatTargetId?.let { id ->
        var fsType by remember(id) { mutableStateOf("ext4") }
        AlertDialog(
            onDismissRequest = { formatTargetId = null },
            shape = RoundedCornerShape(28.dp),
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            title = { Text(stringResource(R.string.dialog_format_device_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        text = stringResource(R.string.dialog_format_device_warning, id),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        FORMAT_FS_TYPES.forEach { fs ->
                            FilterChip(
                                selected = fsType == fs,
                                onClick = { fsType = fs },
                                label = { Text(fs) },
                            )
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        onFormatManaged(id, fsType)
                        formatTargetId = null
                    },
                    shapes = ButtonDefaults.shapes(),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                ) {
                    Text(stringResource(R.string.action_format_fs))
                }
            },
            dismissButton = {
                OutlinedButton(
                    onClick = { formatTargetId = null },
                    shapes = ButtonDefaults.shapes(),
                ) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }

    deleteAssetTarget?.let { asset ->
        ConfirmActionDialog(
            title = stringResource(R.string.action_delete),
            body = asset.name.orEmpty().ifBlank { asset.id.orEmpty() },
            confirmText = stringResource(R.string.action_delete),
            isDestructive = true,
            onDismiss = { deleteAssetTarget = null },
            onConfirm = {
                onDeleteAsset(asset.id.orEmpty())
                deleteAssetTarget = null
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun BlockDeviceCard(
    entry: BlockDeviceEntry,
    shape: Shape,
    onInspectAvb: () -> Unit,
) {
    Surface(
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceBright,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.padding(bottom = 10.dp),
        ) {
            ListItem(
                headlineContent = {
                    Text(
                        text = entry.dmName.orEmpty().ifBlank { entry.name.orEmpty() },
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                    )
                },
                supportingContent = {
                    Text(
                        text = entry.devPath.orEmpty(),
                        fontFamily = FontFamily.Monospace,
                    )
                },
                trailingContent = {
                    Text(
                        text = FormatUtils.formatBytes(entry.sizeBytes),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            )

            Column(
                verticalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.padding(horizontal = 16.dp),
            ) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (!entry.kind.isNullOrBlank()) {
                        StatusPill(text = entry.kind.orEmpty())
                    }
                    if (!entry.fsType.isNullOrBlank()) {
                        StatusPill(
                            text = entry.fsType.orEmpty(),
                            containerColor = MaterialTheme.colorScheme.secondaryContainer,
                            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        )
                    }
                    StatusPill(
                        text = stringResource(
                            if (entry.readOnly) R.string.label_read_only else R.string.label_read_write,
                        ),
                    )
                    if (entry.isManaged) {
                        StatusPill(
                            text = stringResource(R.string.label_managed),
                            containerColor = StatusPalette.healthyContainer(),
                            contentColor = StatusPalette.healthyContent(),
                        )
                    }
                    if (entry.isDsu) {
                        StatusPill(
                            text = stringResource(R.string.label_dsu_badge),
                            containerColor = StatusPalette.warningContainer(),
                            contentColor = StatusPalette.warningContent(),
                        )
                    }
                }

                if (!entry.byNameAlias.isNullOrBlank()) {
                    Text(
                        text = "${stringResource(R.string.label_alias)}: ${entry.byNameAlias}",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (!entry.backingFile.isNullOrBlank()) {
                    Text(
                        text = "${stringResource(R.string.label_backing_file)}: ${entry.backingFile}",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                val slaves = entry.slaves?.toList().orEmpty()
                if (slaves.isNotEmpty()) {
                    Text(
                        text = "${stringResource(R.string.label_slaves)}: ${slaves.joinToString(", ")}",
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                val holders = entry.holders?.toList().orEmpty()
                if (holders.isNotEmpty()) {
                    Text(
                        text = "${stringResource(R.string.label_holders)}: ${holders.joinToString(", ")}",
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
                    TextButton(
                        onClick = onInspectAvb,
                        shapes = ButtonDefaults.shapes(),
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_verified_user),
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.action_inspect_avb))
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun DmDeviceCard(
    entry: DmDeviceEntry,
    managedRes: ManagedResourceEntry?,
    shape: Shape,
    isBusy: Boolean,
    onToggleSuspend: () -> Unit,
    onMount: () -> Unit,
    onUnmount: () -> Unit,
    onCheckFs: () -> Unit,
    onFormatFs: () -> Unit,
    onRemove: () -> Unit,
    onForgetMissing: () -> Unit,
) {
    val summaries = entry.targetSummaries?.toList().orEmpty()
    val targetTypes = remember(summaries) {
        summaries.mapNotNull { line ->
            line.trim().split(" ", "\t").firstOrNull { token ->
                token in setOf("linear", "verity", "crypt", "snapshot", "snapshot-origin", "bow", "thin")
            }
        }.distinct()
    }
    val isMounted = !managedRes?.mountPath.isNullOrBlank()
    val isMissing = managedRes?.status.orEmpty().contains("missing", ignoreCase = true)

    Surface(
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceBright,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.padding(bottom = 12.dp),
        ) {
            ListItem(
                headlineContent = {
                    Text(
                        text = entry.name.orEmpty(),
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                    )
                },
                supportingContent = {
                    Text(
                        text = entry.devPath.orEmpty(),
                        fontFamily = FontFamily.Monospace,
                    )
                },
                trailingContent = {
                    Text(
                        text = FormatUtils.formatBytes(entry.sizeBytes),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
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
                    targetTypes.forEach { t ->
                        StatusPill(
                            text = t,
                            containerColor = MaterialTheme.colorScheme.secondaryContainer,
                            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        )
                    }
                    when (entry.verityState.orEmpty().uppercase(Locale.US)) {
                        "V" -> StatusPill(
                            text = stringResource(R.string.label_verity_valid),
                            iconRes = R.drawable.ic_verified_user,
                            containerColor = StatusPalette.healthyContainer(),
                            contentColor = StatusPalette.healthyContent(),
                        )
                        "C" -> StatusPill(
                            text = stringResource(R.string.label_verity_corrupted),
                            iconRes = R.drawable.ic_shield_lock,
                            containerColor = StatusPalette.dangerContainer(),
                            contentColor = StatusPalette.dangerContent(),
                        )
                    }
                    if (entry.suspended) {
                        StatusPill(
                            text = stringResource(R.string.label_suspended),
                            containerColor = StatusPalette.warningContainer(),
                            contentColor = StatusPalette.warningContent(),
                        )
                    }
                    if (entry.managed) {
                        StatusPill(
                            text = stringResource(R.string.label_managed),
                            containerColor = StatusPalette.healthyContainer(),
                            contentColor = StatusPalette.healthyContent(),
                        )
                    }
                    StatusPill(
                        text = stringResource(
                            if (entry.readOnly) R.string.label_read_only else R.string.label_read_write,
                        ),
                    )
                }

                if (summaries.isNotEmpty()) {
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                            modifier = Modifier.padding(10.dp),
                        ) {
                            summaries.forEach { line ->
                                Text(
                                    text = line,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = FontFamily.Monospace,
                                )
                            }
                        }
                    }
                }

                if (isMounted) {
                    Text(
                        text = "${stringResource(R.string.label_mount_path)}: ${managedRes!!.mountPath}",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }

                if (entry.managed || managedRes != null) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        OutlinedButton(
                            onClick = onToggleSuspend,
                            shapes = ButtonDefaults.shapes(),
                            enabled = !isBusy,
                        ) {
                            Icon(
                                painter = painterResource(
                                    if (entry.suspended) R.drawable.ic_link else R.drawable.ic_pause_circle,
                                ),
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(
                                stringResource(
                                    if (entry.suspended) R.string.action_resume else R.string.action_suspend,
                                ),
                            )
                        }
                        if (!isMounted) {
                            FilledTonalButton(
                                onClick = onMount,
                                shapes = ButtonDefaults.shapes(),
                                enabled = !isBusy,
                            ) {
                                Text(stringResource(R.string.action_mount))
                            }
                            OutlinedButton(
                                onClick = onCheckFs,
                                shapes = ButtonDefaults.shapes(),
                                enabled = !isBusy,
                            ) {
                                Text(stringResource(R.string.action_check_fs))
                            }
                            if (!entry.readOnly && managedRes?.readOnly != true) {
                                OutlinedButton(
                                    onClick = onFormatFs,
                                    shapes = ButtonDefaults.shapes(),
                                    enabled = !isBusy,
                                ) {
                                    Text(
                                        stringResource(R.string.action_format_fs),
                                        color = MaterialTheme.colorScheme.error,
                                    )
                                }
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
                        if (isMissing) {
                            OutlinedButton(
                                onClick = onForgetMissing,
                                shapes = ButtonDefaults.shapes(),
                                enabled = !isBusy,
                            ) {
                                Text(stringResource(R.string.action_forget_missing))
                            }
                        }
                        TextButton(
                            onClick = onRemove,
                            shapes = ButtonDefaults.shapes(),
                            enabled = !isBusy,
                        ) {
                            Text(
                                stringResource(R.string.action_remove),
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ManagedResourceCard(
    res: ManagedResourceEntry,
    shape: Shape,
    isBusy: Boolean,
    onAttachLoop: () -> Unit,
    onDetachLoop: () -> Unit,
    onMount: () -> Unit,
    onUnmount: () -> Unit,
    onCheckFs: () -> Unit,
    onFormatFs: () -> Unit,
    onRemoveMapping: () -> Unit,
    onForgetMissing: () -> Unit,
) {
    val id = res.id.orEmpty()
    val kind = res.kind.orEmpty()
    val isMounted = !res.mountPath.isNullOrBlank()
    val isMissing = res.status.orEmpty().contains("missing", ignoreCase = true)

    Surface(
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceBright,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.padding(bottom = 12.dp),
        ) {
            ListItem(
                headlineContent = {
                    Text(
                        text = id,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                    )
                },
                supportingContent = res.path?.takeIf { it.isNotBlank() }?.let { path ->
                    {
                        Text(
                            text = path,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                },
                trailingContent = {
                    Text(
                        text = FormatUtils.formatBytes(res.sizeBytes),
                        style = MaterialTheme.typography.labelMedium,
                    )
                },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            )

            Column(
                verticalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.padding(horizontal = 16.dp),
            ) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (kind.isNotBlank()) StatusPill(text = kind)
                    if (!res.status.isNullOrBlank()) StatusPill(text = res.status.orEmpty())
                    StatusPill(
                        text = stringResource(
                            if (res.readOnly) R.string.label_read_only else R.string.label_read_write,
                        ),
                    )
                }
                if (isMounted) {
                    Text(
                        text = "${stringResource(R.string.label_mount_path)}: ${res.mountPath}",
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (kind == "image" || id.startsWith("image:")) {
                        FilledTonalButton(
                            onClick = onAttachLoop,
                            shapes = ButtonDefaults.shapes(),
                            enabled = !isBusy,
                        ) {
                            Text(stringResource(R.string.action_attach_loop))
                        }
                    }
                    if (kind == "loop" || id.startsWith("loop:")) {
                        if (!isMounted) {
                            FilledTonalButton(
                                onClick = onMount,
                                shapes = ButtonDefaults.shapes(),
                                enabled = !isBusy,
                            ) {
                                Text(stringResource(R.string.action_mount))
                            }
                            OutlinedButton(
                                onClick = onCheckFs,
                                shapes = ButtonDefaults.shapes(),
                                enabled = !isBusy,
                            ) {
                                Text(stringResource(R.string.action_check_fs))
                            }
                            if (!res.readOnly) {
                                OutlinedButton(
                                    onClick = onFormatFs,
                                    shapes = ButtonDefaults.shapes(),
                                    enabled = !isBusy,
                                ) {
                                    Text(
                                        stringResource(R.string.action_format_fs),
                                        color = MaterialTheme.colorScheme.error,
                                    )
                                }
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
                            onClick = onDetachLoop,
                            shapes = ButtonDefaults.shapes(),
                            enabled = !isBusy,
                        ) {
                            Text(stringResource(R.string.action_detach_loop))
                        }
                    }
                    if (kind == "dm" || id.startsWith("dm:")) {
                        if (!isMounted) {
                            FilledTonalButton(
                                onClick = onMount,
                                shapes = ButtonDefaults.shapes(),
                                enabled = !isBusy,
                            ) {
                                Text(stringResource(R.string.action_mount))
                            }
                            OutlinedButton(
                                onClick = onCheckFs,
                                shapes = ButtonDefaults.shapes(),
                                enabled = !isBusy,
                            ) {
                                Text(stringResource(R.string.action_check_fs))
                            }
                            if (!res.readOnly) {
                                OutlinedButton(
                                    onClick = onFormatFs,
                                    shapes = ButtonDefaults.shapes(),
                                    enabled = !isBusy,
                                ) {
                                    Text(
                                        stringResource(R.string.action_format_fs),
                                        color = MaterialTheme.colorScheme.error,
                                    )
                                }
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
                        TextButton(
                            onClick = onRemoveMapping,
                            shapes = ButtonDefaults.shapes(),
                            enabled = !isBusy,
                        ) {
                            Text(stringResource(R.string.action_remove), color = MaterialTheme.colorScheme.error)
                        }
                    }
                    if (isMissing) {
                        OutlinedButton(
                            onClick = onForgetMissing,
                            shapes = ButtonDefaults.shapes(),
                            enabled = !isBusy,
                        ) {
                            Text(stringResource(R.string.action_forget_missing))
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun AssetCard(
    asset: AssetInfo,
    shape: Shape,
    isBusy: Boolean,
    onAttachLoop: () -> Unit,
    onDelete: () -> Unit,
) {
    Surface(
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceBright,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.padding(bottom = 12.dp),
        ) {
            ListItem(
                headlineContent = {
                    Text(
                        text = asset.name.orEmpty().ifBlank { asset.id.orEmpty() },
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                supportingContent = {
                    Text(
                        text = asset.id.orEmpty(),
                        fontFamily = FontFamily.Monospace,
                    )
                },
                trailingContent = {
                    Text(
                        text = FormatUtils.formatBytes(asset.sizeBytes),
                        style = MaterialTheme.typography.labelMedium,
                    )
                },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            )

            Column(
                verticalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.padding(horizontal = 16.dp),
            ) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    StatusPill(
                        text = stringResource(if (asset.isImage) R.string.mode_block else R.string.mode_magic),
                    )
                    if (!asset.status.isNullOrBlank()) {
                        StatusPill(text = asset.status.orEmpty())
                    }
                    if (asset.createdMillis > 0L) {
                        StatusPill(text = FormatUtils.formatTimestamp(asset.createdMillis))
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (asset.isImage) {
                        FilledTonalButton(
                            onClick = onAttachLoop,
                            shapes = ButtonDefaults.shapes(),
                            enabled = !isBusy,
                        ) {
                            Text(stringResource(R.string.action_attach_loop))
                        }
                    }
                    TextButton(
                        onClick = onDelete,
                        shapes = ButtonDefaults.shapes(),
                        enabled = !isBusy,
                    ) {
                        Icon(
                            Icons.Rounded.Delete,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.action_delete), color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun AvbInspectDialog(
    deviceOrId: String,
    inspectAvb: suspend (String) -> Result<AvbInfoEntry>,
    onDismiss: () -> Unit,
    onCreateAvbVerity: (String) -> Unit,
) {
    var loading by remember(deviceOrId) { mutableStateOf(true) }
    var info by remember(deviceOrId) { mutableStateOf<AvbInfoEntry?>(null) }
    var err by remember(deviceOrId) { mutableStateOf<String?>(null) }

    LaunchedEffect(deviceOrId) {
        loading = true
        err = null
        val res = inspectAvb(deviceOrId)
        loading = false
        res.onSuccess { info = it }.onFailure { err = it.message ?: it.javaClass.simpleName }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(28.dp),
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        title = { Text(stringResource(R.string.avb_dialog_title)) },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.verticalScroll(rememberScrollState()),
            ) {
                Text(deviceOrId, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold)
                when {
                    loading -> Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(140.dp),
                    ) { ContainedLoadingIndicator() }
                    err != null -> Text(err!!, color = MaterialTheme.colorScheme.error)
                    info != null -> {
                        val avb = info!!
                        val yes = stringResource(R.string.label_yes)
                        val no = stringResource(R.string.label_no)
                        val rows = buildList {
                            add(stringResource(R.string.avb_footer_present) to if (avb.hasAvbFooter) yes else no)
                            add(stringResource(R.string.avb_hashtree_present) to if (avb.hasHashtree) yes else no)
                            if (avb.imageSize > 0L) {
                                add(stringResource(R.string.avb_image_size) to FormatUtils.formatBytes(avb.imageSize))
                            }
                            if (avb.hasHashtree) {
                                add(
                                    stringResource(R.string.avb_tree_offset_size) to
                                        "${avb.treeOffset} / ${FormatUtils.formatBytes(avb.treeSize)}",
                                )
                                add(
                                    stringResource(R.string.avb_block_sizes) to
                                        "${avb.dataBlockSize} / ${avb.hashBlockSize}",
                                )
                                add(stringResource(R.string.avb_algorithm) to avb.hashAlgorithm.orEmpty())
                                add(stringResource(R.string.avb_root_digest) to avb.rootDigest.orEmpty())
                                if (!avb.salt.isNullOrBlank()) {
                                    add(stringResource(R.string.avb_salt) to avb.salt.orEmpty())
                                }
                                if (avb.fecSize > 0L) {
                                    add(
                                        stringResource(R.string.avb_fec) to
                                            "${avb.fecOffset} / ${avb.fecSize} / ${avb.fecNumRoots}",
                                    )
                                }
                            }
                        }
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            rows.forEachIndexed { index, (label, value) ->
                                Surface(
                                    shape = groupedItemShape(index, rows.size, outer = 20.dp, inner = 4.dp),
                                    color = MaterialTheme.colorScheme.surfaceBright,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    ListItem(
                                        overlineContent = {
                                            Text(label, color = MaterialTheme.colorScheme.primary)
                                        },
                                        headlineContent = {
                                            Text(
                                                value,
                                                style = MaterialTheme.typography.bodySmall,
                                                fontFamily = FontFamily.Monospace,
                                            )
                                        },
                                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                                    )
                                }
                            }
                        }
                        if (!avb.message.isNullOrBlank()) {
                            Text(
                                text = avb.message.orEmpty(),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (info?.hasHashtree == true) {
                Button(
                    onClick = { onCreateAvbVerity(deviceOrId) },
                    shapes = ButtonDefaults.shapes(),
                ) {
                    Text(stringResource(R.string.action_create_verity_avb))
                }
            }
        },
        dismissButton = {
            OutlinedButton(
                onClick = onDismiss,
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(R.string.action_close))
            }
        },
    )
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun AttachLoopDialog(
    initialImage: String,
    onDismiss: () -> Unit,
    onConfirm: (name: String, imageName: String, offsetBytes: Long, sizeLimitBytes: Long, readOnly: Boolean) -> Unit,
    onInvalidInput: () -> Unit,
) {
    var name by remember { mutableStateOf("") }
    var imageName by remember { mutableStateOf(initialImage) }
    var offsetStr by remember { mutableStateOf("0") }
    var limitStr by remember { mutableStateOf("0") }
    var readOnly by remember { mutableStateOf(true) }

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(28.dp),
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        title = { Text(stringResource(R.string.dialog_attach_loop_title)) },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.verticalScroll(rememberScrollState()),
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(stringResource(R.string.field_name)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = imageName,
                    onValueChange = { imageName = it },
                    label = { Text(stringResource(R.string.field_image_name)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = offsetStr,
                    onValueChange = { offsetStr = it },
                    label = { Text(stringResource(R.string.field_offset_bytes)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = limitStr,
                    onValueChange = { limitStr = it },
                    label = { Text(stringResource(R.string.field_size_limit_bytes)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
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
                onClick = {
                    val off = offsetStr.trim().toLongOrNull()
                    val lim = limitStr.trim().toLongOrNull()
                    if (name.isBlank() || imageName.isBlank() || off == null || lim == null) {
                        onInvalidInput()
                    } else {
                        onConfirm(name.trim(), imageName.trim(), off, lim, readOnly)
                    }
                },
                shapes = ButtonDefaults.shapes(),
            ) { Text(stringResource(R.string.action_create)) }
        },
        dismissButton = {
            OutlinedButton(
                onClick = onDismiss,
                shapes = ButtonDefaults.shapes(),
            ) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun CreateLinearDialog(
    onDismiss: () -> Unit,
    onConfirm: (name: String, device: String, offsetSectors: Long, sectors: Long, readOnly: Boolean) -> Unit,
    onInvalidInput: () -> Unit,
) {
    var name by remember { mutableStateOf("") }
    var device by remember { mutableStateOf("") }
    var offsetStr by remember { mutableStateOf("0") }
    var sectorsStr by remember { mutableStateOf("0") }
    var readOnly by remember { mutableStateOf(true) }

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(28.dp),
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        title = { Text(stringResource(R.string.dialog_create_linear_title)) },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.verticalScroll(rememberScrollState()),
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(stringResource(R.string.field_name)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = device,
                    onValueChange = { device = it },
                    label = { Text(stringResource(R.string.field_device_or_id)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = offsetStr,
                    onValueChange = { offsetStr = it },
                    label = { Text(stringResource(R.string.field_offset_sectors)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = sectorsStr,
                    onValueChange = { sectorsStr = it },
                    label = { Text(stringResource(R.string.field_sectors)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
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
                onClick = {
                    val off = offsetStr.trim().toLongOrNull()
                    val sec = sectorsStr.trim().toLongOrNull()
                    if (name.isBlank() || device.isBlank() || off == null || sec == null) {
                        onInvalidInput()
                    } else {
                        onConfirm(name.trim(), device.trim(), off, sec, readOnly)
                    }
                },
                shapes = ButtonDefaults.shapes(),
            ) { Text(stringResource(R.string.action_create)) }
        },
        dismissButton = {
            OutlinedButton(
                onClick = onDismiss,
                shapes = ButtonDefaults.shapes(),
            ) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun CreateVerityAvbDialog(
    initialDevice: String,
    onDismiss: () -> Unit,
    onConfirm: (name: String, deviceOrId: String, verityMode: String) -> Unit,
) {
    var name by remember { mutableStateOf("") }
    var device by remember { mutableStateOf(initialDevice) }
    var verityMode by remember { mutableStateOf("eio") }

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(28.dp),
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        title = { Text(stringResource(R.string.dialog_create_verity_avb_title)) },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.verticalScroll(rememberScrollState()),
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(stringResource(R.string.field_name)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = device,
                    onValueChange = { device = it },
                    label = { Text(stringResource(R.string.field_device_or_id)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = stringResource(R.string.field_verity_mode),
                    style = MaterialTheme.typography.labelLarge,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    VERITY_MODES.forEach { m ->
                        FilterChip(
                            selected = verityMode == m,
                            onClick = { verityMode = m },
                            label = { Text(m, fontFamily = FontFamily.Monospace) },
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = name.isNotBlank() && device.isNotBlank(),
                onClick = { onConfirm(name.trim(), device.trim(), verityMode) },
                shapes = ButtonDefaults.shapes(),
            ) { Text(stringResource(R.string.action_create)) }
        },
        dismissButton = {
            OutlinedButton(
                onClick = onDismiss,
                shapes = ButtonDefaults.shapes(),
            ) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun CreateVerityManualDialog(
    onDismiss: () -> Unit,
    onConfirm: (
        name: String,
        dataDevice: String,
        hashDevice: String,
        dataBlockSize: Int,
        hashBlockSize: Int,
        dataBlocks: Long,
        hashStartBlock: Long,
        algorithm: String,
        rootDigest: String,
        salt: String,
    ) -> Unit,
    onInvalidInput: () -> Unit,
) {
    var name by remember { mutableStateOf("") }
    var dataDevice by remember { mutableStateOf("") }
    var hashDevice by remember { mutableStateOf("") }
    var dataBlockSize by remember { mutableStateOf("4096") }
    var hashBlockSize by remember { mutableStateOf("4096") }
    var dataBlocks by remember { mutableStateOf("") }
    var hashStartBlock by remember { mutableStateOf("0") }
    var algorithm by remember { mutableStateOf("sha256") }
    var rootDigest by remember { mutableStateOf("") }
    var salt by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(28.dp),
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        title = { Text(stringResource(R.string.dialog_create_verity_manual_title)) },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.verticalScroll(rememberScrollState()),
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(stringResource(R.string.field_name)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = dataDevice,
                    onValueChange = { dataDevice = it },
                    label = { Text(stringResource(R.string.field_data_device)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = hashDevice,
                    onValueChange = { hashDevice = it },
                    label = { Text(stringResource(R.string.field_hash_device)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = dataBlockSize,
                        onValueChange = { dataBlockSize = it },
                        label = { Text(stringResource(R.string.field_data_block_size)) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = hashBlockSize,
                        onValueChange = { hashBlockSize = it },
                        label = { Text(stringResource(R.string.field_hash_block_size)) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = dataBlocks,
                        onValueChange = { dataBlocks = it },
                        label = { Text(stringResource(R.string.field_data_blocks)) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = hashStartBlock,
                        onValueChange = { hashStartBlock = it },
                        label = { Text(stringResource(R.string.field_hash_start_block)) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                }
                OutlinedTextField(
                    value = algorithm,
                    onValueChange = { algorithm = it },
                    label = { Text(stringResource(R.string.field_algorithm)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = rootDigest,
                    onValueChange = { rootDigest = it },
                    label = { Text(stringResource(R.string.field_root_digest)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = salt,
                    onValueChange = { salt = it },
                    label = { Text(stringResource(R.string.field_salt)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val dbs = dataBlockSize.trim().toIntOrNull()
                    val hbs = hashBlockSize.trim().toIntOrNull()
                    val db = dataBlocks.trim().toLongOrNull()
                    val hsb = hashStartBlock.trim().toLongOrNull()
                    if (name.isBlank() || dataDevice.isBlank() || rootDigest.isBlank() ||
                        dbs == null || hbs == null || db == null || hsb == null
                    ) {
                        onInvalidInput()
                    } else {
                        onConfirm(
                            name.trim(),
                            dataDevice.trim(),
                            hashDevice.trim().ifBlank { dataDevice.trim() },
                            dbs,
                            hbs,
                            db,
                            hsb,
                            algorithm.trim().ifBlank { "sha256" },
                            rootDigest.trim(),
                            salt.trim(),
                        )
                    }
                },
                shapes = ButtonDefaults.shapes(),
            ) { Text(stringResource(R.string.action_create)) }
        },
        dismissButton = {
            OutlinedButton(
                onClick = onDismiss,
                shapes = ButtonDefaults.shapes(),
            ) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun CreateCryptDialog(
    onDismiss: () -> Unit,
    onConfirm: (
        name: String,
        device: String,
        cipher: String,
        key: ByteArray,
        sectors: Long,
        offsetSectors: Long,
        ivOffsetSectors: Long,
        readOnly: Boolean,
    ) -> Unit,
    onInvalidHex: () -> Unit,
    onInvalidNumber: () -> Unit,
) {
    var name by remember { mutableStateOf("") }
    var device by remember { mutableStateOf("") }
    var cipher by remember { mutableStateOf("aes-xts-plain64") }
    var keyIsHex by remember { mutableStateOf(true) }
    var keyInput by remember { mutableStateOf("") }
    var sectorsStr by remember { mutableStateOf("0") }
    var offsetStr by remember { mutableStateOf("0") }
    var ivOffsetStr by remember { mutableStateOf("0") }
    var readOnly by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(28.dp),
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        title = { Text(stringResource(R.string.dialog_create_crypt_title)) },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.verticalScroll(rememberScrollState()),
            ) {
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = StatusPalette.dangerContainer(),
                    contentColor = StatusPalette.dangerContent(),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = stringResource(R.string.crypt_warning_no_persist),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(10.dp),
                    )
                }
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(stringResource(R.string.field_name)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = device,
                    onValueChange = { device = it },
                    label = { Text(stringResource(R.string.field_device_or_id)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = cipher,
                    onValueChange = { cipher = it },
                    label = { Text(stringResource(R.string.field_cipher)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    TonalToggleButton(
                        checked = keyIsHex,
                        onCheckedChange = { if (it) keyIsHex = true },
                        shapes = ButtonGroupDefaults.connectedLeadingButtonShapes(),
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(
                            stringResource(R.string.field_key_mode_hex),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    TonalToggleButton(
                        checked = !keyIsHex,
                        onCheckedChange = { if (it) keyIsHex = false },
                        shapes = ButtonGroupDefaults.connectedTrailingButtonShapes(),
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(
                            stringResource(R.string.field_key_mode_passphrase),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                OutlinedTextField(
                    value = keyInput,
                    onValueChange = { keyInput = it },
                    label = { Text(stringResource(R.string.field_key_input)) },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = sectorsStr,
                        onValueChange = { sectorsStr = it },
                        label = { Text(stringResource(R.string.field_sectors)) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = offsetStr,
                        onValueChange = { offsetStr = it },
                        label = { Text(stringResource(R.string.field_offset_sectors)) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                }
                OutlinedTextField(
                    value = ivOffsetStr,
                    onValueChange = { ivOffsetStr = it },
                    label = { Text(stringResource(R.string.field_iv_offset_sectors)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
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
                onClick = {
                    val sec = sectorsStr.trim().toLongOrNull()
                    val off = offsetStr.trim().toLongOrNull()
                    val iv = ivOffsetStr.trim().toLongOrNull()
                    if (name.isBlank() || device.isBlank() || sec == null || off == null || iv == null) {
                        onInvalidNumber()
                        return@Button
                    }
                    val keyBytes = if (keyIsHex) {
                        FormatUtils.hexToBytes(keyInput)
                    } else {
                        if (keyInput.isEmpty()) null else FormatUtils.passphraseToKeyBytes(keyInput)
                    }
                    if (keyBytes == null) {
                        onInvalidHex()
                        return@Button
                    }
                    onConfirm(name.trim(), device.trim(), cipher.trim(), keyBytes, sec, off, iv, readOnly)
                },
                shapes = ButtonDefaults.shapes(),
            ) { Text(stringResource(R.string.action_create)) }
        },
        dismissButton = {
            OutlinedButton(
                onClick = onDismiss,
                shapes = ButtonDefaults.shapes(),
            ) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}
