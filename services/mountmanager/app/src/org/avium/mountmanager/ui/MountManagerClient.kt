// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0
package org.avium.mountmanager.ui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.Uri
import android.os.IBinder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.avium.mountmanager.AppEntry
import org.avium.mountmanager.AssetInfo
import org.avium.mountmanager.AvbInfoEntry
import org.avium.mountmanager.BlockDeviceEntry
import org.avium.mountmanager.DmDeviceEntry
import org.avium.mountmanager.DsuSlotEntry
import org.avium.mountmanager.IMountManager
import org.avium.mountmanager.ManagedResourceEntry
import org.avium.mountmanager.MountLogEntry
import org.avium.mountmanager.MountRule
import org.avium.mountmanager.ServiceState

enum class ConnectionState {
    CONNECTING,
    CONNECTED,
    DISCONNECTED,
}

class MountManagerClient(private val context: Context) {

    @Volatile
    private var service: IMountManager? = null
    private var bound: Boolean = false

    private val _connectionState = MutableStateFlow(ConnectionState.DISCONNECTED)
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            service = IMountManager.Stub.asInterface(binder)
            _connectionState.value =
                if (service != null) ConnectionState.CONNECTED else ConnectionState.DISCONNECTED
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            _connectionState.value = ConnectionState.DISCONNECTED
        }

        override fun onBindingDied(name: ComponentName?) {
            service = null
            _connectionState.value = ConnectionState.DISCONNECTED
        }

        override fun onNullBinding(name: ComponentName?) {
            service = null
            _connectionState.value = ConnectionState.DISCONNECTED
        }
    }

    fun bind() {
        if (bound && service != null) return
        _connectionState.value = ConnectionState.CONNECTING
        val intent = Intent().setComponent(
            ComponentName(SERVICE_PACKAGE, SERVICE_CLASS),
        )
        val ok = runCatching {
            context.bindService(intent, connection, Context.BIND_AUTO_CREATE)
        }.getOrDefault(false)
        bound = ok
        if (!ok) {
            _connectionState.value = ConnectionState.DISCONNECTED
        }
    }

    fun unbind() {
        if (bound) {
            runCatching { context.unbindService(connection) }
            bound = false
        }
        service = null
        _connectionState.value = ConnectionState.DISCONNECTED
    }

    private suspend fun <T> call(block: (IMountManager) -> T): T = withContext(Dispatchers.IO) {
        val remote = service ?: throw IllegalStateException("MountManagerService not connected")
        block(remote)
    }

    suspend fun getState(): ServiceState = call { it.getState() }

    suspend fun listAllApps(runningOnly: Boolean = false): List<AppEntry> = call { remote ->
        val result = ArrayList<AppEntry>()
        var cursor = ""
        repeat(64) {
            val page = remote.listApps(runningOnly, cursor, 64)?.toList().orEmpty()
            if (page.isEmpty()) return@call result
            result.addAll(page)
            val next = page.lastOrNull()?.packageName.orEmpty()
            if (next.isEmpty() || next == cursor || page.size < 64) return@call result
            cursor = next
        }
        result
    }

    suspend fun listRules(): List<MountRule> = call { it.listRules()?.toList().orEmpty() }

    suspend fun getMountView(packageName: String, pid: Int = 0): String =
        call { it.getMountView(packageName, pid).orEmpty() }

    suspend fun importAsset(uri: Uri, isImage: Boolean): String =
        call { it.importAsset(uri, isImage).orEmpty() }

    suspend fun getAssetStatus(assetId: String): String =
        call { it.getAssetStatus(assetId).orEmpty() }

    suspend fun saveRule(rule: MountRule) = call { it.saveRule(rule) }

    suspend fun deleteRule(ruleId: String) = call { it.deleteRule(ruleId) }

    suspend fun applyNow() = call { it.applyNow() }

    suspend fun setRuleEnabled(ruleId: String, enabled: Boolean) =
        call { it.setRuleEnabled(ruleId, enabled) }

    suspend fun forceStopPackage(packageName: String, userId: Int) =
        call { it.forceStopPackage(packageName, userId) }

    suspend fun listAssets(): List<AssetInfo> = call { it.listAssets()?.toList().orEmpty() }

    suspend fun deleteAsset(assetId: String) = call { it.deleteAsset(assetId) }

    suspend fun listDirectory(path: String): List<String> =
        call { it.listDirectory(path)?.toList().orEmpty() }

    suspend fun getLogs(maxCount: Int = 200): List<MountLogEntry> =
        call { it.getLogs(maxCount)?.toList().orEmpty() }

    suspend fun clearLogs() = call { it.clearLogs() }

    suspend fun listBlockDevices(): List<BlockDeviceEntry> =
        call { it.listBlockDevices()?.toList().orEmpty() }

    suspend fun listDmDevices(): List<DmDeviceEntry> =
        call { it.listDmDevices()?.toList().orEmpty() }

    suspend fun listManagedResources(): List<ManagedResourceEntry> =
        call { it.listManagedResources()?.toList().orEmpty() }

    suspend fun inspectAvbHashtree(deviceOrId: String): AvbInfoEntry =
        call { it.inspectAvbHashtree(deviceOrId) }

    suspend fun attachLoop(
        name: String,
        imageName: String,
        offsetBytes: Long,
        sizeLimitBytes: Long,
        readOnly: Boolean,
    ) = call {
        it.attachLoop(name, imageName, offsetBytes, sizeLimitBytes, readOnly)
        Unit
    }

    suspend fun detachLoop(id: String) = call { it.detachLoop(id) }

    suspend fun createLinear(
        name: String,
        device: String,
        offsetSectors: Long,
        sectors: Long,
        readOnly: Boolean,
    ) = call {
        it.createLinear(name, device, offsetSectors, sectors, readOnly)
        Unit
    }

    suspend fun createVerityFromAvb(
        name: String,
        deviceOrId: String,
        verityMode: String,
    ) = call {
        it.createVerityFromAvb(name, deviceOrId, verityMode)
        Unit
    }

    suspend fun createVerityManual(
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
    ) = call {
        it.createVerityManual(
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
        Unit
    }

    suspend fun createCrypt(
        name: String,
        device: String,
        cipher: String,
        key: ByteArray,
        sectors: Long,
        offsetSectors: Long,
        ivOffsetSectors: Long,
        readOnly: Boolean,
    ) = call {
        it.createCrypt(name, device, cipher, key, sectors, offsetSectors, ivOffsetSectors, readOnly)
        Unit
    }

    suspend fun removeMapping(id: String) = call { it.removeMapping(id) }

    suspend fun setMappingSuspended(id: String, suspended: Boolean) =
        call { it.setMappingSuspended(id, suspended) }

    suspend fun forgetMissingResource(id: String) = call { it.forgetMissingResource(id) }

    suspend fun mountManagedDevice(id: String, fsType: String, readOnly: Boolean) = call {
        it.mountManagedDevice(id, fsType, readOnly)
        Unit
    }

    suspend fun unmountManagedDevice(id: String) = call { it.unmountManagedDevice(id) }

    suspend fun formatManagedDevice(id: String, fsType: String) =
        call { it.formatManagedDevice(id, fsType) }

    suspend fun checkManagedDevice(id: String, fsType: String): Int =
        call { it.checkManagedDevice(id, fsType) }

    suspend fun listDsuSlots(): List<DsuSlotEntry> =
        call { it.listDsuSlots()?.toList().orEmpty() }

    suspend fun mapDsuPartition(
        slot: String,
        partitionName: String,
        enableVerity: Boolean,
        readOnly: Boolean,
    ) = call {
        it.mapDsuPartition(slot, partitionName, enableVerity, readOnly)
        Unit
    }

    suspend fun unmapDsuPartition(slot: String, partitionName: String) =
        call { it.unmapDsuPartition(slot, partitionName) }

    suspend fun mountDsuPartition(
        slot: String,
        partitionName: String,
        fsType: String,
        readOnly: Boolean,
    ) = call {
        it.mountDsuPartition(slot, partitionName, fsType, readOnly)
        Unit
    }

    suspend fun unmountDsuPartition(slot: String, partitionName: String) =
        call { it.unmountDsuPartition(slot, partitionName) }

    suspend fun mountDsuUserdataAsExternal(
        slot: String,
        userId: Int,
        secret: String,
        readOnly: Boolean,
    ): String = call {
        it.mountDsuUserdataAsExternal(slot, userId, secret, readOnly).orEmpty()
    }

    suspend fun unmountDsuUserdataExternal(slot: String) =
        call { it.unmountDsuUserdataExternal(slot) }

    companion object {
        private const val SERVICE_PACKAGE = "org.avium.mountmanager"
        private const val SERVICE_CLASS = "org.avium.mountmanager.MountManagerService"
    }
}
