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
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.avium.mountmanager.AppEntry
import org.avium.mountmanager.MountRule
import org.avium.mountmanager.ServiceState
import org.avium.mountmanager.ui.R
import org.avium.mountmanager.ui.RuleDraft
import org.avium.mountmanager.ui.components.AppIconBadge
import org.avium.mountmanager.ui.components.ConfirmActionDialog
import org.avium.mountmanager.ui.components.EmptyStateCard
import org.avium.mountmanager.ui.components.FormatUtils
import org.avium.mountmanager.ui.components.MountInfoDialog
import org.avium.mountmanager.ui.components.StatusPill
import org.avium.mountmanager.ui.components.groupedItemShape
import org.avium.mountmanager.ui.theme.StatusPalette

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun RulesScreen(
    serviceState: ServiceState?,
    rules: List<MountRule>,
    apps: List<AppEntry>,
    isBusy: Boolean,
    onApplyNow: () -> Unit,
    onToggleRule: (String, Boolean) -> Unit,
    onEditRule: (MountRule) -> Unit,
    onDeleteRule: (String) -> Unit,
    onForceStop: (String, Int) -> Unit,
    onAddHideRuleForApp: (RuleDraft) -> Unit,
    loadMountView: suspend (String, Int) -> Result<String>,
) {
    var filterTab by remember { mutableIntStateOf(0) } // 0=All, 1=Hide, 2=Merge, 3=Block, 4=DSU
    var pendingDelete by remember { mutableStateOf<MountRule?>(null) }
    var inspectRule by remember { mutableStateOf<MountRule?>(null) }

    val appMap = remember(apps) {
        apps.associateBy { "${it.userId}:${it.packageName}" }
    }
    val appByPkg = remember(apps) {
        apps.associateBy { it.packageName.orEmpty() }
    }

    val filteredRules = remember(rules, filterTab) {
        rules.filter { rule ->
            when (filterTab) {
                1 -> rule.mode == "hide" || rule.mode == "hide_contents"
                2 -> rule.mode == "magic" || rule.mode == "bind_file"
                3 -> rule.mode == "block"
                4 -> rule.mode == "dsu"
                else -> true
            }
        }
    }

    LazyColumn(
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 96.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        item(key = "hero_summary") {
            ServiceSummaryCard(
                state = serviceState,
                isBusy = isBusy,
                onApplyNow = onApplyNow,
            )
        }

        item(key = "mode_filters") {
            val filters = listOf(
                0 to R.string.filter_all,
                1 to R.string.filter_hide,
                2 to R.string.filter_merge,
                3 to R.string.filter_block,
                4 to R.string.filter_dsu,
            )
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(top = 10.dp, bottom = 10.dp),
            ) {
                items(filters) { (id, res) ->
                    FilterChip(
                        selected = filterTab == id,
                        onClick = { filterTab = id },
                        label = { Text(stringResource(res)) },
                    )
                }
            }
        }

        if (filteredRules.isEmpty()) {
            item(key = "empty") {
                EmptyStateCard(
                    iconRes = R.drawable.ic_shield_lock,
                    title = stringResource(R.string.empty_rules_title),
                    subtitle = stringResource(R.string.empty_rules_subtitle),
                )
            }
        } else {
            itemsIndexed(
                filteredRules,
                key = { _, it -> it.id.orEmpty().ifBlank { "${it.packageName}:${it.target}" } },
            ) { index, rule ->
                val pkg = rule.packageName.orEmpty()
                val app = appMap["${rule.userId}:$pkg"] ?: appByPkg[pkg]
                val label = app?.label.orEmpty().ifBlank { pkg }
                RuleCard(
                    rule = rule,
                    appLabel = label,
                    shape = groupedItemShape(index, filteredRules.size, outer = 20.dp, inner = 4.dp),
                    onToggle = { enabled -> onToggleRule(rule.id.orEmpty(), enabled) },
                    onEdit = { onEditRule(rule) },
                    onForceStop = { onForceStop(pkg, rule.userId) },
                    onInspectMountinfo = { inspectRule = rule },
                    onDelete = { pendingDelete = rule },
                )
            }
        }
    }

    pendingDelete?.let { rule ->
        ConfirmActionDialog(
            title = stringResource(R.string.rule_delete_confirm_title),
            body = stringResource(
                R.string.rule_delete_confirm_body,
                rule.target.orEmpty(),
                rule.packageName.orEmpty(),
            ),
            confirmText = stringResource(R.string.action_delete),
            isDestructive = true,
            onDismiss = { pendingDelete = null },
            onConfirm = {
                onDeleteRule(rule.id.orEmpty())
                pendingDelete = null
            },
        )
    }

    inspectRule?.let { rule ->
        val pkg = rule.packageName.orEmpty()
        val app = appMap["${rule.userId}:$pkg"] ?: appByPkg[pkg]
        val label = app?.label.orEmpty().ifBlank { pkg }
        MountInfoDialog(
            packageName = pkg,
            appLabel = label,
            userId = rule.userId,
            pids = app?.pids ?: IntArray(0),
            loadMountView = loadMountView,
            onForceStop = { onForceStop(pkg, rule.userId) },
            onAddHideRule = {
                inspectRule = null
                onAddHideRuleForApp(
                    RuleDraft(
                        packageName = pkg,
                        userId = rule.userId,
                        mode = "hide",
                    ),
                )
            },
            onDismiss = { inspectRule = null },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ServiceSummaryCard(
    state: ServiceState?,
    isBusy: Boolean,
    onApplyNow: () -> Unit,
) {
    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceBright,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.padding(bottom = 16.dp),
        ) {
            ListItem(
                headlineContent = {
                    Text(
                        text = stringResource(
                            if (state?.ready == true) R.string.service_ready else R.string.service_degraded,
                        ),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                    )
                },
                supportingContent = state?.message?.takeIf { it.isNotBlank() }?.let { msg ->
                    {
                        Text(
                            text = msg,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                },
                trailingContent = {
                    FilledTonalButton(
                        onClick = onApplyNow,
                        shapes = ButtonDefaults.shapes(),
                        enabled = !isBusy,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.PlayArrow,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.action_apply_now))
                    }
                },
                colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            )

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.padding(horizontal = 16.dp),
            ) {
                DaemonStatusPill(
                    label = stringResource(R.string.pill_mountns),
                    available = state?.mountnsAvailable == true,
                )
                DaemonStatusPill(
                    label = stringResource(R.string.pill_blockd),
                    available = state?.blockdAvailable == true,
                )
                DaemonStatusPill(
                    label = stringResource(R.string.pill_dsu),
                    available = state?.dsuAvailable == true,
                )
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
            ) {
                SummaryMetricBox(
                    label = stringResource(R.string.metric_active_rules),
                    value = (state?.activeRuleCount ?: 0).toString(),
                    modifier = Modifier.weight(1f),
                )
                SummaryMetricBox(
                    label = stringResource(R.string.metric_applied_pids),
                    value = (state?.appliedProcessCount ?: 0).toString(),
                    modifier = Modifier.weight(1f),
                )
                SummaryMetricBox(
                    label = stringResource(R.string.metric_last_scan),
                    value = state?.lastScanMillis
                        ?.takeIf { it > 0L }
                        ?.let { FormatUtils.formatTimestamp(it) }
                        ?: stringResource(R.string.label_never),
                    modifier = Modifier.weight(1.3f),
                )
            }
        }
    }
}

@Composable
private fun DaemonStatusPill(label: String, available: Boolean) {
    StatusPill(
        text = label,
        containerColor = if (available) StatusPalette.healthyContainer() else StatusPalette.dangerContainer(),
        contentColor = if (available) StatusPalette.healthyContent() else StatusPalette.dangerContent(),
        iconRes = if (available) R.drawable.ic_verified_user else R.drawable.ic_shield_lock,
    )
}

@Composable
private fun SummaryMetricBox(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = modifier,
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(2.dp),
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
        ) {
            Text(
                text = value,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun RuleCard(
    rule: MountRule,
    appLabel: String,
    shape: Shape,
    onToggle: (Boolean) -> Unit,
    onEdit: () -> Unit,
    onForceStop: () -> Unit,
    onInspectMountinfo: () -> Unit,
    onDelete: () -> Unit,
) {
    val pkg = rule.packageName.orEmpty()
    Surface(
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceBright,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.padding(bottom = 10.dp),
        ) {
            ListItem(
                leadingContent = {
                    AppIconBadge(packageName = pkg, label = appLabel)
                },
                headlineContent = {
                    Text(
                        text = appLabel,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                supportingContent = {
                    Text(
                        text = pkg,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                trailingContent = {
                    Switch(
                        checked = rule.enabled,
                        onCheckedChange = onToggle,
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
                    StatusPill(
                        text = stringResource(FormatUtils.modeLabelRes(rule.mode)),
                        iconRes = FormatUtils.modeIconRes(rule.mode),
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                    if (rule.userId != 0) {
                        StatusPill(text = stringResource(R.string.label_user_profile, rule.userId))
                    }
                    if (!rule.extra.isNullOrBlank()) {
                        StatusPill(text = rule.extra.orEmpty())
                    }
                    if (!rule.filesystem.isNullOrBlank() && rule.mode == "block") {
                        StatusPill(text = rule.filesystem.orEmpty())
                    }
                }

                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    ) {
                        Text(
                            text = rule.target.orEmpty(),
                            style = MaterialTheme.typography.bodyMedium,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Medium,
                        )
                        val meta = buildList {
                            if (!rule.assetId.isNullOrBlank()) add(rule.assetId.orEmpty())
                            if (!rule.relativePath.isNullOrBlank()) add(rule.relativePath.orEmpty())
                        }.joinToString(" · ")
                        if (meta.isNotEmpty()) {
                            Text(
                                text = meta,
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                val statusText = rule.status.orEmpty().ifBlank {
                    if (rule.enabled) stringResource(R.string.label_running) else stringResource(R.string.label_stopped)
                }
                Text(
                    text = stringResource(R.string.rule_status_applied, rule.appliedPidCount, statusText),
                    style = MaterialTheme.typography.labelMedium,
                    color = if (rule.appliedPidCount > 0) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    TextButton(onClick = onEdit, shapes = ButtonDefaults.shapes()) {
                        Icon(Icons.Rounded.Edit, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.action_edit))
                    }
                    TextButton(onClick = onForceStop, shapes = ButtonDefaults.shapes()) {
                        Icon(
                            painter = painterResource(R.drawable.ic_stop_circle),
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.action_force_stop))
                    }
                    TextButton(onClick = onInspectMountinfo, shapes = ButtonDefaults.shapes()) {
                        Icon(
                            painter = painterResource(R.drawable.ic_terminal),
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.action_mountinfo))
                    }
                    TextButton(onClick = onDelete, shapes = ButtonDefaults.shapes()) {
                        Icon(
                            Icons.Rounded.Delete,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            stringResource(R.string.action_delete),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        }
    }
}
