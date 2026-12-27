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
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ShortNavigationBar
import androidx.compose.material3.ShortNavigationBarItem
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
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

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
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
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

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
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        topBar = {
            LargeFlexibleTopAppBar(
                title = {
                    Text(
                        text = stringResource(titleRes),
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                actions = {
                    FilledTonalIconButton(
                        onClick = { viewModel.refreshAll() },
                        shapes = IconButtonDefaults.shapes(
                            shape = IconButtonDefaults.smallRoundShape,
                            pressedShape = IconButtonDefaults.smallPressedShape,
                        ),
                        colors = IconButtonDefaults.filledTonalIconButtonColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        ),
                        enabled = uiState.connectionState == ConnectionState.CONNECTED && !uiState.isRefreshing,
                        modifier = Modifier
                            .padding(end = 8.dp)
                            .size(40.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = stringResource(R.string.action_refresh),
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainer,
                    scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                ),
                scrollBehavior = scrollBehavior,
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
            ShortNavigationBar {
                val destinations = listOf(
                    Triple(NavTab.RULES, R.string.nav_rules, R.drawable.ic_shield_lock),
                    Triple(NavTab.BLOCK_DM, R.string.nav_blocks, R.drawable.ic_storage),
                    Triple(NavTab.DSU, R.string.nav_dsu, R.drawable.ic_layers),
                    Triple(NavTab.APPS_LOGS, R.string.nav_apps, R.drawable.ic_apps),
                )
                destinations.forEach { (tab, labelRes, iconRes) ->
                    ShortNavigationBarItem(
                        selected = uiState.selectedTab == tab,
                        onClick = { viewModel.selectTab(tab) },
                        icon = {
                            Icon(
                                painter = painterResource(iconRes),
                                contentDescription = stringResource(labelRes),
                                modifier = Modifier.size(22.dp),
                            )
                        },
                        label = {
                            Text(
                                text = stringResource(labelRes),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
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
                LinearWavyProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                )
            }

            if (uiState.connectionState != ConnectionState.CONNECTED) {
                val containerColor = if (uiState.connectionState == ConnectionState.CONNECTING) {
                    StatusPalette.warningContainer()
                } else {
                    StatusPalette.dangerContainer()
                }
                val contentColor = if (uiState.connectionState == ConnectionState.CONNECTING) {
                    StatusPalette.warningContent()
                } else {
                    StatusPalette.dangerContent()
                }
                Surface(
                    shape = MaterialTheme.shapes.large,
                    color = containerColor,
                    contentColor = contentColor,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                ) {
                    ListItem(
                        headlineContent = {
                            Text(
                                text = stringResource(
                                    if (uiState.connectionState == ConnectionState.CONNECTING) {
                                        R.string.service_connecting
                                    } else {
                                        R.string.service_disconnected
                                    },
                                ),
                                fontWeight = FontWeight.Medium,
                            )
                        },
                        trailingContent = if (uiState.connectionState == ConnectionState.DISCONNECTED) {
                            {
                                FilledTonalButton(
                                    onClick = { viewModel.reconnect() },
                                    shapes = ButtonDefaults.shapes(),
                                ) {
                                    Text(stringResource(R.string.action_reconnect))
                                }
                            }
                        } else {
                            null
                        },
                        colors = ListItemDefaults.colors(
                            containerColor = Color.Transparent,
                            headlineColor = contentColor,
                        ),
                    )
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
