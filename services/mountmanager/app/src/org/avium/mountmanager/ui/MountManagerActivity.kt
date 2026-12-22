// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0
package org.avium.mountmanager.ui

import android.content.ContentProvider
import android.net.Uri
import android.os.Bundle
import android.os.UserHandle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.avium.mountmanager.ui.components.RuleEditorSheet
import org.avium.mountmanager.ui.screens.AppsStatusScreen
import org.avium.mountmanager.ui.screens.BlockDmScreen
import org.avium.mountmanager.ui.screens.DsuScreen
import org.avium.mountmanager.ui.screens.RulesScreen
import org.avium.mountmanager.ui.theme.MountManagerTheme
import org.avium.mountmanager.ui.theme.StatusPalette

class MountManagerActivity : ComponentActivity() {

    private val viewModel: MountManagerViewModel by viewModels()

    private var pendingImportIsImage: Boolean = false
    private var pendingImportCallback: ((String) -> Unit)? = null

    private val openTreeLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            handlePickedUri(uri, isImage = false)
        }

    private val openDocumentLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            handlePickedUri(uri, isImage = pendingImportIsImage)
        }

    private fun handlePickedUri(uri: Uri?, isImage: Boolean) {
        val cb = pendingImportCallback
        pendingImportCallback = null
        if (uri == null) return
        val userScoped = ContentProvider.maybeAddUserId(uri, UserHandle.myUserId())
        viewModel.importAsset(userScoped, isImage) { assetId ->
            cb?.invoke(assetId)
        }
    }

    private fun launchImportFolder(onImported: (String) -> Unit = {}) {
        pendingImportIsImage = false
        pendingImportCallback = onImported
        openTreeLauncher.launch(null)
    }

    private fun launchImportFile(isImage: Boolean, onImported: (String) -> Unit = {}) {
        pendingImportIsImage = isImage
        pendingImportCallback = onImported
        openDocumentLauncher.launch(arrayOf("*/*"))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MountManagerTheme {
                MountManagerApp(
                    viewModel = viewModel,
                    onImportFolder = ::launchImportFolder,
                    onImportFile = { cb -> launchImportFile(isImage = false, onImported = cb) },
                    onImportImage = { cb -> launchImportFile(isImage = true, onImported = cb) },
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MountManagerApp(
    viewModel: MountManagerViewModel,
    onImportFolder: ((String) -> Unit) -> Unit,
    onImportFile: ((String) -> Unit) -> Unit,
    onImportImage: ((String) -> Unit) -> Unit,
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val context = LocalContext.current
    var editorDraft by remember { mutableStateOf<RuleDraft?>(null) }

    LaunchedEffect(viewModel) {
        viewModel.messages.collect { msg ->
            val text = if (msg.args.isEmpty()) {
                context.getString(msg.resId)
            } else {
                context.getString(msg.resId, *msg.args.toTypedArray())
            }
            snackbarHostState.showSnackbar(text)
        }
    }

    LaunchedEffect(uiState.pendingRuleDraft) {
        val pending = uiState.pendingRuleDraft
        if (pending != null) {
            editorDraft = pending
            viewModel.consumePendingRuleDraft()
        }
    }

    val titleRes = when (uiState.selectedTab) {
        NavTab.RULES -> R.string.rules_title
        NavTab.BLOCK_DM -> R.string.blocks_title
        NavTab.DSU -> R.string.dsu_title
        NavTab.APPS_LOGS -> R.string.apps_logs_title
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = stringResource(titleRes),
                        fontWeight = FontWeight.Bold,
                    )
                },
                actions = {
                    IconButton(
                        onClick = { viewModel.refreshAll() },
                        enabled = uiState.connectionState == ConnectionState.CONNECTED && !uiState.isRefreshing,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = stringResource(R.string.action_refresh),
                        )
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        floatingActionButton = {
            if (uiState.selectedTab == NavTab.RULES && uiState.connectionState == ConnectionState.CONNECTED) {
                ExtendedFloatingActionButton(
                    onClick = { editorDraft = RuleDraft() },
                    icon = { Icon(Icons.Rounded.Add, contentDescription = null) },
                    text = { Text(stringResource(R.string.action_add_rule)) },
                )
            }
        },
        bottomBar = {
            NavigationBar {
                val destinations = listOf(
                    Triple(NavTab.RULES, R.string.nav_rules, R.drawable.ic_shield_lock),
                    Triple(NavTab.BLOCK_DM, R.string.nav_blocks, R.drawable.ic_storage),
                    Triple(NavTab.DSU, R.string.nav_dsu, R.drawable.ic_layers),
                    Triple(NavTab.APPS_LOGS, R.string.nav_apps, R.drawable.ic_apps),
                )
                destinations.forEach { (tab, labelRes, iconRes) ->
                    NavigationBarItem(
                        selected = uiState.selectedTab == tab,
                        onClick = { viewModel.selectTab(tab) },
                        icon = {
                            Icon(
                                painter = painterResource(iconRes),
                                contentDescription = stringResource(labelRes),
                                modifier = Modifier.size(22.dp),
                            )
                        },
                        label = { Text(stringResource(labelRes), maxLines = 1) },
                    )
                }
            }
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            if (uiState.isRefreshing || uiState.isBusy) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            if (uiState.connectionState != ConnectionState.CONNECTED) {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = if (uiState.connectionState == ConnectionState.CONNECTING) {
                        StatusPalette.warningContainer()
                    } else {
                        StatusPalette.dangerContainer()
                    },
                    contentColor = if (uiState.connectionState == ConnectionState.CONNECTING) {
                        StatusPalette.warningContent()
                    } else {
                        StatusPalette.dangerContent()
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    ) {
                        Text(
                            text = stringResource(
                                if (uiState.connectionState == ConnectionState.CONNECTING) {
                                    R.string.service_connecting
                                } else {
                                    R.string.service_disconnected
                                },
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.weight(1f),
                        )
                        if (uiState.connectionState == ConnectionState.DISCONNECTED) {
                            FilledTonalButton(onClick = { viewModel.reconnect() }) {
                                Text(stringResource(R.string.action_reconnect))
                            }
                        }
                    }
                }
            }

            Box(modifier = Modifier.weight(1f)) {
                when (uiState.selectedTab) {
                    NavTab.RULES -> RulesScreen(
                        serviceState = uiState.serviceState,
                        rules = uiState.rules,
                        apps = uiState.apps,
                        isBusy = uiState.isBusy,
                        onApplyNow = { viewModel.applyNow() },
                        onToggleRule = { id, enabled -> viewModel.setRuleEnabled(id, enabled) },
                        onEditRule = { rule -> editorDraft = RuleDraft.fromRule(rule) },
                        onDeleteRule = { id -> viewModel.deleteRule(id) },
                        onForceStop = { pkg, uid -> viewModel.forceStopPackage(pkg, uid) },
                        onAddHideRuleForApp = { draft -> editorDraft = draft },
                        loadMountView = { pkg, pid -> viewModel.loadMountView(pkg, pid) },
                    )

                    NavTab.BLOCK_DM -> BlockDmScreen(
                        blockDevices = uiState.blockDevices,
                        dmDevices = uiState.dmDevices,
                        managedResources = uiState.managedResources,
                        assets = uiState.assets,
                        isBusy = uiState.isBusy,
                        inspectAvb = { dev -> viewModel.inspectAvbHashtree(dev) },
                        onAttachLoop = viewModel::attachLoop,
                        onDetachLoop = viewModel::detachLoop,
                        onCreateLinear = viewModel::createLinear,
                        onCreateVerityFromAvb = viewModel::createVerityFromAvb,
                        onCreateVerityManual = viewModel::createVerityManual,
                        onCreateCrypt = viewModel::createCrypt,
                        onRemoveMapping = viewModel::removeMapping,
                        onSetSuspended = viewModel::setMappingSuspended,
                        onForgetMissing = viewModel::forgetMissingResource,
                        onMountManaged = viewModel::mountManagedDevice,
                        onUnmountManaged = viewModel::unmountManagedDevice,
                        onFormatManaged = viewModel::formatManagedDevice,
                        onCheckManaged = viewModel::checkManagedDevice,
                        onImportImage = { onImportImage {} },
                        onImportFolder = { onImportFolder {} },
                        onDeleteAsset = viewModel::deleteAsset,
                        onShowError = { resId -> viewModel.emitMessage(resId) },
                    )

                    NavTab.DSU -> DsuScreen(
                        serviceState = uiState.serviceState,
                        slots = uiState.dsuSlots,
                        isBusy = uiState.isBusy,
                        fbePasswordPrompt = uiState.dsuFbePasswordPrompt,
                        onMapPartition = viewModel::mapDsuPartition,
                        onUnmapPartition = viewModel::unmapDsuPartition,
                        onMountPartition = viewModel::mountDsuPartition,
                        onUnmountPartition = viewModel::unmountDsuPartition,
                        onMountUserdataExternal = { slot, userId, secret, readOnly, fromPasswordDialog ->
                            viewModel.mountDsuUserdataAsExternal(
                                slot = slot,
                                userId = userId,
                                secret = secret,
                                readOnly = readOnly,
                                fromPasswordDialog = fromPasswordDialog,
                            )
                        },
                        onUnmountUserdataExternal = viewModel::unmountDsuUserdataExternal,
                        onDismissFbePasswordPrompt = viewModel::dismissDsuFbePasswordPrompt,
                        onShowError = { resId -> viewModel.emitMessage(resId) },
                        onBindToApp = { draft -> viewModel.openNewRuleWithDraft(draft) },
                    )

                    NavTab.APPS_LOGS -> AppsStatusScreen(
                        apps = uiState.apps,
                        logs = uiState.logs,
                        isBusy = uiState.isBusy,
                        loadMountView = { pkg, pid -> viewModel.loadMountView(pkg, pid) },
                        onForceStop = { pkg, uid -> viewModel.forceStopPackage(pkg, uid) },
                        onAddHideRule = { draft -> viewModel.openNewRuleWithDraft(draft) },
                        onRefresh = { viewModel.refreshAll() },
                        onClearLogs = { viewModel.clearLogs() },
                    )
                }
            }
        }
    }

    editorDraft?.let { draft ->
        RuleEditorSheet(
            initialDraft = draft,
            apps = uiState.apps,
            assets = uiState.assets,
            managedResources = uiState.managedResources,
            dsuSlots = uiState.dsuSlots,
            listDirectory = { path -> viewModel.listDirectory(path) },
            onRequestImportFolder = onImportFolder,
            onRequestImportFile = onImportFile,
            onRequestImportImage = onImportImage,
            onDismiss = { editorDraft = null },
            onSave = { saved ->
                viewModel.saveRule(saved)
                editorDraft = null
            },
        )
    }
}
