// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0
package org.avium.mountmanager.ui.screens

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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Clear
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.util.Locale
import org.avium.mountmanager.AppEntry
import org.avium.mountmanager.MountLogEntry
import org.avium.mountmanager.ui.R
import org.avium.mountmanager.ui.RuleDraft
import org.avium.mountmanager.ui.components.AppIconBadge
import org.avium.mountmanager.ui.components.EmptyStateCard
import org.avium.mountmanager.ui.components.FormatUtils
import org.avium.mountmanager.ui.components.MountInfoDialog
import org.avium.mountmanager.ui.components.SegmentedSubTabs
import org.avium.mountmanager.ui.components.StatusPill
import org.avium.mountmanager.ui.components.groupedItemShape
import org.avium.mountmanager.ui.theme.StatusPalette

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun AppsStatusScreen(
    apps: List<AppEntry>,
    logs: List<MountLogEntry>,
    isBusy: Boolean,
    loadMountView: suspend (String, Int) -> Result<String>,
    onForceStop: (String, Int) -> Unit,
    onAddHideRule: (RuleDraft) -> Unit,
    onRefresh: () -> Unit,
    onClearLogs: () -> Unit,
) {
    var subTab by remember { mutableIntStateOf(0) } // 0=Apps, 1=Logs
    var query by remember { mutableStateOf("") }
    var appFilter by remember { mutableIntStateOf(0) } // 0=All, 1=Running, 2=User, 3=System
    var logLevelFilter by remember { mutableStateOf("ALL") }
    var inspectedApp by remember { mutableStateOf<AppEntry?>(null) }

    val filteredApps = remember(apps, query, appFilter) {
        val q = query.trim().lowercase(Locale.getDefault())
        apps.filter { app ->
            val running = (app.pids?.size ?: 0) > 0
            val modeOk = when (appFilter) {
                1 -> running
                2 -> !app.isSystem
                3 -> app.isSystem
                else -> true
            }
            val qOk = q.isEmpty() ||
                app.label.orEmpty().lowercase(Locale.getDefault()).contains(q) ||
                app.packageName.orEmpty().lowercase(Locale.getDefault()).contains(q)
            modeOk && qOk
        }.sortedWith(
            compareByDescending<AppEntry> { it.ruleCount > 0 }
                .thenByDescending { (it.pids?.size ?: 0) > 0 }
                .thenBy { it.label.orEmpty().lowercase(Locale.getDefault()) },
        )
    }

    val filteredLogs = remember(logs, logLevelFilter) {
        if (logLevelFilter == "ALL") {
            logs
        } else {
            logs.filter { it.level.orEmpty().uppercase(Locale.US).startsWith(logLevelFilter) }
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        SegmentedSubTabs(
            labels = listOf(
                stringResource(R.string.tab_apps),
                stringResource(R.string.tab_logs),
            ),
            selectedIndex = subTab,
            onSelected = { subTab = it },
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )

        if (subTab == 0) {
            LazyColumn(
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 96.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                item(key = "app_search") {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        placeholder = { Text(stringResource(R.string.search_apps_hint)) },
                        leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
                        trailingIcon = {
                            if (query.isNotEmpty()) {
                                IconButton(
                                    onClick = { query = "" },
                                    shapes = IconButtonDefaults.shapes(),
                                ) {
                                    Icon(Icons.Rounded.Clear, contentDescription = null)
                                }
                            }
                        },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 6.dp),
                    )
                }
                item(key = "app_filters") {
                    val chips = listOf(
                        0 to R.string.filter_all,
                        1 to R.string.filter_running,
                        2 to R.string.filter_user,
                        3 to R.string.filter_system,
                    )
                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.padding(bottom = 8.dp),
                    ) {
                        items(chips) { (id, res) ->
                            FilterChip(
                                selected = appFilter == id,
                                onClick = { appFilter = id },
                                label = { Text(stringResource(res)) },
                            )
                        }
                    }
                }
                if (filteredApps.isEmpty()) {
                    item(key = "empty_apps") {
                        EmptyStateCard(
                            iconRes = R.drawable.ic_apps,
                            title = stringResource(R.string.empty_apps),
                        )
                    }
                } else {
                    itemsIndexed(filteredApps, key = { _, it -> "${it.userId}:${it.packageName}" }) { index, app ->
                        AppRowCard(
                            app = app,
                            shape = groupedItemShape(index, filteredApps.size, outer = 20.dp, inner = 4.dp),
                            onClick = { inspectedApp = app },
                        )
                    }
                }
            }
        } else {
            LazyColumn(
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 96.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                item(key = "log_toolbar") {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 6.dp),
                    ) {
                        LazyRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.weight(1f),
                        ) {
                            items(listOf("ALL", "E", "W", "I", "D")) { lvl ->
                                FilterChip(
                                    selected = logLevelFilter == lvl,
                                    onClick = { logLevelFilter = lvl },
                                    label = {
                                        Text(
                                            if (lvl == "ALL") stringResource(R.string.filter_all) else lvl,
                                        )
                                    },
                                )
                            }
                        }
                        Spacer(Modifier.width(8.dp))
                        FilledTonalIconButton(
                            onClick = onRefresh,
                            shapes = IconButtonDefaults.shapes(
                                shape = IconButtonDefaults.smallRoundShape,
                                pressedShape = IconButtonDefaults.smallPressedShape,
                            ),
                            enabled = !isBusy,
                            modifier = Modifier.size(40.dp),
                        ) {
                            Icon(Icons.Rounded.Refresh, contentDescription = stringResource(R.string.action_refresh))
                        }
                        Spacer(Modifier.width(6.dp))
                        OutlinedButton(
                            onClick = onClearLogs,
                            shapes = ButtonDefaults.shapes(),
                            enabled = !isBusy,
                        ) {
                            Icon(Icons.Rounded.Delete, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(stringResource(R.string.action_clear))
                        }
                    }
                }
                if (filteredLogs.isEmpty()) {
                    item(key = "empty_logs") {
                        EmptyStateCard(
                            iconRes = R.drawable.ic_terminal,
                            title = stringResource(R.string.empty_logs),
                        )
                    }
                } else {
                    itemsIndexed(filteredLogs) { index, entry ->
                        LogEntryCard(
                            entry = entry,
                            shape = groupedItemShape(index, filteredLogs.size, outer = 20.dp, inner = 4.dp),
                        )
                    }
                }
            }
        }
    }

    inspectedApp?.let { app ->
        val pkg = app.packageName.orEmpty()
        val label = app.label.orEmpty().ifBlank { pkg }
        MountInfoDialog(
            packageName = pkg,
            appLabel = label,
            userId = app.userId,
            pids = app.pids ?: IntArray(0),
            loadMountView = loadMountView,
            onForceStop = { onForceStop(pkg, app.userId) },
            onAddHideRule = {
                inspectedApp = null
                onAddHideRule(
                    RuleDraft(
                        packageName = pkg,
                        userId = app.userId,
                        mode = "hide",
                    ),
                )
            },
            onDismiss = { inspectedApp = null },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AppRowCard(
    app: AppEntry,
    shape: Shape,
    onClick: () -> Unit,
) {
    val pkg = app.packageName.orEmpty()
    val label = app.label.orEmpty().ifBlank { pkg }
    val pids = app.pids ?: IntArray(0)
    val hasBadges = app.isSystem || app.userId != 0 || pids.isNotEmpty()

    Surface(
        onClick = onClick,
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceBright,
        modifier = Modifier.fillMaxWidth(),
    ) {
        ListItem(
            leadingContent = {
                AppIconBadge(packageName = pkg, label = label)
            },
            headlineContent = {
                Text(
                    text = label,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            supportingContent = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = pkg,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (hasBadges) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            if (app.isSystem) {
                                StatusPill(text = stringResource(R.string.label_system_app))
                            }
                            if (app.userId != 0) {
                                StatusPill(text = stringResource(R.string.label_user_profile, app.userId))
                            }
                            pids.take(4).forEach { pid ->
                                StatusPill(
                                    text = stringResource(R.string.mountinfo_pid_label, pid),
                                    containerColor = StatusPalette.healthyContainer(),
                                    contentColor = StatusPalette.healthyContent(),
                                )
                            }
                            if (pids.size > 4) {
                                StatusPill(
                                    text = "+${pids.size - 4}",
                                    containerColor = StatusPalette.healthyContainer(),
                                    contentColor = StatusPalette.healthyContent(),
                                )
                            }
                        }
                    }
                }
            },
            trailingContent = if (app.ruleCount > 0) {
                {
                    StatusPill(
                        text = stringResource(R.string.label_rules_count, app.ruleCount),
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
            } else {
                null
            },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        )
    }
}

@Composable
private fun LogEntryCard(
    entry: MountLogEntry,
    shape: Shape,
) {
    val level = entry.level.orEmpty().uppercase(Locale.US).ifBlank { "I" }
    val (bg, fg) = when {
        level.startsWith("E") -> StatusPalette.dangerContainer() to StatusPalette.dangerContent()
        level.startsWith("W") -> StatusPalette.warningContainer() to StatusPalette.warningContent()
        level.startsWith("I") -> StatusPalette.healthyContainer() to StatusPalette.healthyContent()
        else -> StatusPalette.neutralContainer() to StatusPalette.neutralContent()
    }

    Surface(
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceBright,
        modifier = Modifier.fillMaxWidth(),
    ) {
        ListItem(
            overlineContent = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    StatusPill(text = level, containerColor = bg, contentColor = fg)
                    Text(
                        text = entry.tag.orEmpty(),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = FormatUtils.formatTimestamp(entry.timestampMillis),
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            headlineContent = {
                Text(
                    text = entry.message.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                )
            },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        )
    }
}
