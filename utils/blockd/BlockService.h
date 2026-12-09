// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0
#pragma once
#include <libdm/dm_table.h>
#include <org/avium/blockd/BnBlockService.h>

#include <map>
#include <mutex>

namespace avium::blockd {
class BlockService final : public org::avium::blockd::BnBlockService {
  public:
    using Status = android::binder::Status;
    using Resource = org::avium::blockd::ResourceInfo;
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

  private:
    Status CreateMapping(const std::string&, const std::string&, const std::vector<std::string>&,
                         android::dm::DmTable&&, std::string*);
    Resource* Device(const std::string&);
    bool Busy(const std::string&) const;
    std::map<std::string, size_t> pending_binds_;
    bool Save();
    std::map<std::string, std::string> identities_;
    Status Tool(const std::string&, const std::string&, bool, int32_t*);
    std::map<std::string, Resource> resources_;
    std::mutex mutex_;
    bool healthy_ = true;
};
}  // namespace avium::blockd
