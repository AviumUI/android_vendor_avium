// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0
#pragma once
#include <libdm/dm_table.h>
#include <org/avium/blockd/AvbVerityInfo.h>
#include <org/avium/blockd/BlockDeviceInfo.h>
#include <org/avium/blockd/BnBlockService.h>
#include <org/avium/blockd/DmDeviceInfo.h>
#include <org/avium/blockd/DsuPartitionInfo.h>
#include <org/avium/blockd/DsuSlotInfo.h>
#include <org/avium/blockd/LinearExtent.h>

#include <map>
#include <mutex>
#include <set>
#include <string>
#include <utility>
#include <vector>

#include "utils/DsuCrypto.h"

namespace avium::blockd {
class BlockService final : public org::avium::blockd::BnBlockService {
  public:
    using Status = android::binder::Status;
    using Resource = org::avium::blockd::ResourceInfo;
    using BlockDeviceInfo = org::avium::blockd::BlockDeviceInfo;
    using DmDeviceInfo = org::avium::blockd::DmDeviceInfo;
    using AvbVerityInfo = org::avium::blockd::AvbVerityInfo;
    using LinearExtent = org::avium::blockd::LinearExtent;
    using DsuPartitionInfo = org::avium::blockd::DsuPartitionInfo;
    using DsuSlotInfo = org::avium::blockd::DsuSlotInfo;

    bool Init();
    Status listResources(const std::string&, int32_t, std::vector<Resource>*) override;
    Status createImage(const std::string&, int64_t, bool) override;
    Status resizeImage(const std::string&, int64_t) override;
    Status renameImage(const std::string&, const std::string&) override;
    Status deleteImage(const std::string&) override;
    Status writeImage(const std::string&, const android::os::ParcelFileDescriptor&, int64_t,
                      int64_t, int64_t) override;
    Status attachLoop(const std::string&, const std::string&, int64_t, int64_t, bool,
                      std::string*) override;
    Status detachLoop(const std::string&) override;
    Status createLinear(const std::string&, const std::string&, int64_t, int64_t, bool,
                        std::string*) override;
    Status createSnapshot(const std::string&, const std::string&, const std::string&, int64_t,
                          int32_t, bool, std::string*) override;
    Status createVerity(const std::string&, const org::avium::blockd::VerityConfig&,
                        std::string*) override;
    Status createCrypt(const std::string&, const org::avium::blockd::CryptConfig&,
                       std::string*) override;
    Status forgetMissingResource(const std::string&) override;
    Status removeMapping(const std::string&) override;
    Status setMappingSuspended(const std::string&, bool) override;
    Status formatFilesystem(const std::string&, const std::string&) override;
    Status checkFilesystem(const std::string&, const std::string&, int32_t*) override;
    Status mountFilesystem(const std::string&, const std::string&, bool, std::string*) override;
    Status unmountFilesystem(const std::string&) override;
    Status bindMountToProcess(const std::string&, const std::string&, int32_t, int64_t,
                              const std::string&) override;
    Status unmountFromProcess(int32_t, int64_t, const std::string&) override;

    Status listBlockDevices(std::vector<BlockDeviceInfo>*) override;
    Status inspectBlockDevice(const std::string&, BlockDeviceInfo*) override;
    Status listDmDevices(std::vector<DmDeviceInfo>*) override;
    Status inspectDmDevice(const std::string&, DmDeviceInfo*) override;
    Status createLinearMulti(const std::string&, const std::vector<LinearExtent>&, bool,
                             std::string*) override;
    Status inspectAvbHashtree(const std::string&, AvbVerityInfo*) override;
    Status createVerityFromAvb(const std::string&, const std::string&, const std::string&,
                               std::string*) override;
    Status isDsuServiceAvailable(bool*) override;
    Status listDsuSlots(std::vector<DsuSlotInfo>*) override;
    Status mapDsuPartition(const std::string&, const std::string&, bool, bool,
                           DsuPartitionInfo*) override;
    Status unmapDsuPartition(const std::string&, const std::string&) override;
    Status mountDsuPartition(const std::string&, const std::string&, const std::string&, bool,
                             std::string*) override;
    Status unmountDsuPartition(const std::string&, const std::string&) override;
    Status bindDsuToProcess(const std::string&, const std::string&, const std::string&, int32_t,
                            int64_t, const std::string&) override;
    Status mountDsuUserdataAsExternal(const std::string&, int32_t, const std::string&, bool,
                                      std::string*) override;
    Status unmountDsuUserdataExternal(const std::string&) override;

  private:
    struct DsuState {
        std::string blockDevice;
        std::string verityId;
        std::string verityDevice;
        std::string mountPath;
        std::string fsType;
        bool readOnly = true;
        bool mappedByUs = false;
    };
    using DsuKey = std::pair<std::string, std::string>;

    struct DsuExternalState {
        int32_t userId = 0;
        bool readOnly = true;
        bool mappedByUs = false;
        std::string gsiBlockDevice;
        std::string dmCryptName;
        std::string dmCryptDevice;
        std::string fsType;
        std::string stagingMountPath;
        std::vector<utils::InstalledFscryptKey> installedKeys;
        std::string uuid;
        std::string volId;
        std::string externalPath;
        std::vector<std::string> bindMounts;
    };

    Status CreateMapping(const std::string&, const std::string&, const std::vector<std::string>&,
                         android::dm::DmTable&&, std::string*);
    Status CreateVerityFromAvbLocked(const std::string& name, const std::string& devPath,
                                     const std::string& managedId, const std::string& verityMode,
                                     std::string* outId);
    Status ResolveInspectablePathLocked(const std::string& deviceOrId, bool allowImage,
                                        std::string* outPath, std::string* outManagedId);
    void PopulateBlockDeviceInfoLocked(const std::string& blockName,
                                       const std::map<std::string, std::string>& aliases,
                                       BlockDeviceInfo* out) const;
    Status PopulateDmDeviceInfo(const std::string& dmName, DmDeviceInfo* out) const;
    Resource* Device(const std::string&);
    bool HasPendingBinds(const std::string& id) const;
    bool Busy(const std::string&) const;
    bool IsBusyForLinear(const std::string& id, bool requestReadOnly) const;
    bool Save();
    Status Tool(const std::string&, const std::string&, bool, int32_t*);

    std::map<std::string, size_t> pending_binds_;
    std::map<std::string, std::string> identities_;
    std::map<std::string, Resource> resources_;
    std::map<DsuKey, DsuState> dsu_states_;
    std::map<std::string, DsuExternalState> dsu_external_states_;
    std::set<std::string> dsu_external_busy_;
    std::mutex mutex_;
    bool healthy_ = true;
};
}  // namespace avium::blockd
