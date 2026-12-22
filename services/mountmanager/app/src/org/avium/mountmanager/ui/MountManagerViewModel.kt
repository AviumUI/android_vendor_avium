// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0
package org.avium.mountmanager.ui

import android.app.Application
import android.net.Uri
import androidx.annotation.StringRes
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.avium.mountmanager.AppEntry
import org.avium.mountmanager.AssetInfo
import org.avium.mountmanager.AvbInfoEntry
import org.avium.mountmanager.BlockDeviceEntry
import org.avium.mountmanager.DmDeviceEntry
import org.avium.mountmanager.DsuSlotEntry
import org.avium.mountmanager.ManagedResourceEntry
import org.avium.mountmanager.MountLogEntry
import org.avium.mountmanager.MountRule
import org.avium.mountmanager.ServiceState

enum class NavTab {
    RULES,
    BLOCK_DM,
    DSU,
    APPS_LOGS,
}

data class RuleDraft(
    val id: String = "",
    val packageName: String = "",
    val userId: Int = 0,
    val mode: String = "hide",
    val assetId: String = "",
    val target: String = "",
    val relativePath: String = "",
    val filesystem: String = "ext4",
    val extra: String = "",
    val enabled: Boolean = true,
) {
    fun toMountRule(): MountRule = MountRule().apply {
        id = this@RuleDraft.id
        packageName = this@RuleDraft.packageName
        userId = this@RuleDraft.userId
        mode = this@RuleDraft.mode
        assetId = this@RuleDraft.assetId
        target = this@RuleDraft.target.trim()
        relativePath = this@RuleDraft.relativePath.trim()
        filesystem = this@RuleDraft.filesystem
        extra = this@RuleDraft.extra.trim()
        enabled = this@RuleDraft.enabled
        status = ""
        appliedPidCount = 0
    }

    companion object {
        fun fromRule(rule: MountRule): RuleDraft = RuleDraft(
            id = rule.id.orEmpty(),
            packageName = rule.packageName.orEmpty(),
            userId = rule.userId,
            mode = rule.mode.orEmpty().ifEmpty { "hide" },
            assetId = rule.assetId.orEmpty(),
            target = rule.target.orEmpty(),
            relativePath = rule.relativePath.orEmpty(),
            filesystem = rule.filesystem.orEmpty().ifEmpty { "ext4" },
            extra = rule.extra.orEmpty(),
            enabled = rule.enabled,
        )
    }
}

data class UiMessage(
    @StringRes val resId: Int,
    val args: List<Any> = emptyList(),
)

data class DsuFbePasswordPrompt(
    val slot: String,
    val userId: Int = 0,
    val readOnly: Boolean = true,
    val errorDetail: String? = null,
    val isRetry: Boolean = false,
)

data class MountManagerUiState(
    val connectionState: ConnectionState = ConnectionState.CONNECTING,
    val selectedTab: NavTab = NavTab.RULES,
    val isRefreshing: Boolean = false,
    val isBusy: Boolean = false,
    val serviceState: ServiceState? = null,
    val rules: List<MountRule> = emptyList(),
    val apps: List<AppEntry> = emptyList(),
    val assets: List<AssetInfo> = emptyList(),
    val blockDevices: List<BlockDeviceEntry> = emptyList(),
    val dmDevices: List<DmDeviceEntry> = emptyList(),
    val managedResources: List<ManagedResourceEntry> = emptyList(),
    val dsuSlots: List<DsuSlotEntry> = emptyList(),
    val logs: List<MountLogEntry> = emptyList(),
    val pendingRuleDraft: RuleDraft? = null,
    val dsuFbePasswordPrompt: DsuFbePasswordPrompt? = null,
)

class MountManagerViewModel(application: Application) : AndroidViewModel(application) {

    private val client = MountManagerClient(application)

    private val _uiState = MutableStateFlow(MountManagerUiState())
    val uiState: StateFlow<MountManagerUiState> = _uiState.asStateFlow()

    private val _messages = MutableSharedFlow<UiMessage>(extraBufferCapacity = 8)
    val messages: SharedFlow<UiMessage> = _messages.asSharedFlow()

    init {
        viewModelScope.launch {
            client.connectionState.collect { conn ->
                _uiState.update { it.copy(connectionState = conn) }
                if (conn == ConnectionState.CONNECTED) {
                    refreshAll()
                }
            }
        }
        client.bind()
    }

    override fun onCleared() {
        client.unbind()
        super.onCleared()
    }

    fun reconnect() {
        client.unbind()
        client.bind()
    }

    fun selectTab(tab: NavTab) {
        _uiState.update { it.copy(selectedTab = tab) }
    }

    fun openNewRuleWithDraft(draft: RuleDraft) {
        _uiState.update {
            it.copy(
                selectedTab = NavTab.RULES,
                pendingRuleDraft = draft,
            )
        }
    }

    fun consumePendingRuleDraft() {
        _uiState.update { it.copy(pendingRuleDraft = null) }
    }

    fun refreshAll() {
        if (client.connectionState.value != ConnectionState.CONNECTED) return
        viewModelScope.launch {
            _uiState.update { it.copy(isRefreshing = true) }
            try {
                coroutineScope {
                    val stateDef = async { runCatching { client.getState() }.getOrNull() }
                    val rulesDef = async { runCatching { client.listRules() }.getOrDefault(emptyList()) }
                    val appsDef = async { runCatching { client.listAllApps(false) }.getOrDefault(emptyList()) }
                    val assetsDef = async { runCatching { client.listAssets() }.getOrDefault(emptyList()) }
                    val blocksDef = async { runCatching { client.listBlockDevices() }.getOrDefault(emptyList()) }
                    val dmDef = async { runCatching { client.listDmDevices() }.getOrDefault(emptyList()) }
                    val managedDef = async { runCatching { client.listManagedResources() }.getOrDefault(emptyList()) }
                    val dsuDef = async { runCatching { client.listDsuSlots() }.getOrDefault(emptyList()) }
                    val logsDef = async { runCatching { client.getLogs(250) }.getOrDefault(emptyList()) }

                    _uiState.update {
                        it.copy(
                            isRefreshing = false,
                            serviceState = stateDef.await(),
                            rules = rulesDef.await(),
                            apps = appsDef.await(),
                            assets = assetsDef.await(),
                            blockDevices = blocksDef.await(),
                            dmDevices = dmDef.await(),
                            managedResources = managedDef.await(),
                            dsuSlots = dsuDef.await(),
                            logs = logsDef.await(),
                        )
                    }
                }
            } catch (e: Exception) {
                _uiState.update { it.copy(isRefreshing = false) }
                emitFailure(e)
            }
        }
    }

    private fun runAction(
        @StringRes successRes: Int = R.string.msg_operation_succeeded,
        successArgs: List<Any> = emptyList(),
        action: suspend () -> Unit,
    ) {
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true) }
            try {
                action()
                _messages.tryEmit(UiMessage(successRes, successArgs))
                refreshAll()
            } catch (e: Exception) {
                emitFailure(e)
            } finally {
                _uiState.update { it.copy(isBusy = false) }
            }
        }
    }

    private fun emitFailure(e: Throwable) {
        val msg = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
        _messages.tryEmit(UiMessage(R.string.msg_operation_failed, listOf(msg)))
    }

    fun emitMessage(@StringRes resId: Int, vararg args: Any) {
        _messages.tryEmit(UiMessage(resId, args.toList()))
    }

    // ---- Rules & Apps ----

    fun saveRule(draft: RuleDraft) = runAction(R.string.msg_rule_saved) {
        client.saveRule(draft.toMountRule())
    }

    fun deleteRule(ruleId: String) = runAction(R.string.msg_rule_deleted) {
        client.deleteRule(ruleId)
    }

    fun setRuleEnabled(ruleId: String, enabled: Boolean) = runAction(R.string.msg_rule_toggled) {
        client.setRuleEnabled(ruleId, enabled)
    }

    fun applyNow() = runAction(R.string.msg_applied) {
        client.applyNow()
    }

    fun forceStopPackage(packageName: String, userId: Int) =
        runAction(R.string.msg_force_stopped, listOf(packageName)) {
            client.forceStopPackage(packageName, userId)
        }

    suspend fun loadMountView(packageName: String, pid: Int): Result<String> =
        runCatching { client.getMountView(packageName, pid) }

    suspend fun listDirectory(path: String): Result<List<String>> =
        runCatching { client.listDirectory(path) }

    fun importAsset(uri: Uri, isImage: Boolean, onImported: (String) -> Unit = {}) {
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true) }
            try {
                val id = client.importAsset(uri, isImage)
                _messages.tryEmit(UiMessage(R.string.msg_asset_imported, listOf(id)))
                onImported(id)
                refreshAll()
            } catch (e: Exception) {
                emitFailure(e)
            } finally {
                _uiState.update { it.copy(isBusy = false) }
            }
        }
    }

    fun deleteAsset(assetId: String) = runAction(R.string.msg_asset_deleted) {
        client.deleteAsset(assetId)
    }

    fun clearLogs() = runAction(R.string.msg_logs_cleared) {
        client.clearLogs()
    }

    // ---- Block & DM ----

    suspend fun inspectAvbHashtree(deviceOrId: String): Result<AvbInfoEntry> =
        runCatching { client.inspectAvbHashtree(deviceOrId) }

    fun attachLoop(
        name: String,
        imageName: String,
        offsetBytes: Long,
        sizeLimitBytes: Long,
        readOnly: Boolean,
    ) = runAction {
        client.attachLoop(name, imageName, offsetBytes, sizeLimitBytes, readOnly)
    }

    fun detachLoop(id: String) = runAction {
        client.detachLoop(id)
    }

    fun createLinear(
        name: String,
        device: String,
        offsetSectors: Long,
        sectors: Long,
        readOnly: Boolean,
    ) = runAction {
        client.createLinear(name, device, offsetSectors, sectors, readOnly)
    }

    fun createVerityFromAvb(
        name: String,
        deviceOrId: String,
        verityMode: String,
    ) = runAction {
        client.createVerityFromAvb(name, deviceOrId, verityMode)
    }

    fun createVerityManual(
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
    ) = runAction {
        client.createVerityManual(
            name,
            dataDevice,
            hashDevice,
            dataBlockSize,
            hashBlockSize,
            dataBlocks,
            hashStartBlock,
            algorithm,
            rootDigest,
            salt,
        )
    }

    fun createCrypt(
        name: String,
        device: String,
        cipher: String,
        key: ByteArray,
        sectors: Long,
        offsetSectors: Long,
        ivOffsetSectors: Long,
        readOnly: Boolean,
    ) = runAction {
        client.createCrypt(name, device, cipher, key, sectors, offsetSectors, ivOffsetSectors, readOnly)
    }

    fun removeMapping(id: String) = runAction {
        client.removeMapping(id)
    }

    fun setMappingSuspended(id: String, suspended: Boolean) = runAction {
        client.setMappingSuspended(id, suspended)
    }

    fun forgetMissingResource(id: String) = runAction {
        client.forgetMissingResource(id)
    }

    fun mountManagedDevice(id: String, fsType: String, readOnly: Boolean) = runAction {
        client.mountManagedDevice(id, fsType, readOnly)
    }

    fun unmountManagedDevice(id: String) = runAction {
        client.unmountManagedDevice(id)
    }

    fun formatManagedDevice(id: String, fsType: String) =
        runAction(R.string.msg_fs_formatted, listOf(id, fsType)) {
            client.formatManagedDevice(id, fsType)
        }

    fun checkManagedDevice(id: String, fsType: String = "") {
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true) }
            try {
                val exitCode = client.checkManagedDevice(id, fsType)
                if (exitCode == 0) {
                    _messages.tryEmit(UiMessage(R.string.msg_fsck_clean, listOf(id)))
                } else {
                    _messages.tryEmit(UiMessage(R.string.msg_fsck_issues, listOf(id, exitCode)))
                }
                refreshAll()
            } catch (e: Exception) {
                emitFailure(e)
            } finally {
                _uiState.update { it.copy(isBusy = false) }
            }
        }
    }

    // ---- DSU ----

    fun mapDsuPartition(
        slot: String,
        partitionName: String,
        enableVerity: Boolean,
        readOnly: Boolean,
    ) = runAction {
        client.mapDsuPartition(slot, partitionName, enableVerity, readOnly)
    }

    fun unmapDsuPartition(slot: String, partitionName: String) = runAction {
        client.unmapDsuPartition(slot, partitionName)
    }

    fun mountDsuPartition(
        slot: String,
        partitionName: String,
        fsType: String,
        readOnly: Boolean,
    ) = runAction {
        client.mountDsuPartition(slot, partitionName, fsType, readOnly)
    }

    fun unmountDsuPartition(slot: String, partitionName: String) = runAction {
        client.unmountDsuPartition(slot, partitionName)
    }

    fun dismissDsuFbePasswordPrompt() {
        _uiState.update { it.copy(dsuFbePasswordPrompt = null) }
    }

    fun mountDsuUserdataAsExternal(
        slot: String,
        userId: Int = 0,
        secret: String = "",
        readOnly: Boolean = true,
        fromPasswordDialog: Boolean = false,
    ) {
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true) }
            try {
                val path = client.mountDsuUserdataAsExternal(slot, userId, secret, readOnly)
                _uiState.update { it.copy(dsuFbePasswordPrompt = null) }
                if (path.isNotBlank()) {
                    _messages.tryEmit(UiMessage(R.string.msg_dsu_userdata_mounted, listOf(path)))
                } else {
                    _messages.tryEmit(UiMessage(R.string.msg_operation_succeeded))
                }
                refreshAll()
            } catch (e: Exception) {
                val rawMsg = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                if (rawMsg.contains("FBE_CE_LOCKED", ignoreCase = true)) {
                    val isRetry = fromPasswordDialog || secret.isNotEmpty()
                    _uiState.update {
                        it.copy(
                            dsuFbePasswordPrompt = DsuFbePasswordPrompt(
                                slot = slot,
                                userId = userId,
                                readOnly = readOnly,
                                errorDetail = if (isRetry) rawMsg else null,
                                isRetry = isRetry,
                            ),
                        )
                    }
                } else {
                    emitFailure(e)
                }
            } finally {
                _uiState.update { it.copy(isBusy = false) }
            }
        }
    }

    fun unmountDsuUserdataExternal(slot: String) =
        runAction(R.string.msg_dsu_userdata_unmounted, listOf(slot)) {
            client.unmountDsuUserdataExternal(slot)
        }
}
