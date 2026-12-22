// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0
#pragma once
#include <org/avium/mountns/BnMountNamespaceService.h>

#include <mutex>
#include <string>
#include <vector>

namespace avium::mountns {
class MountNamespaceService final : public org::avium::mountns::BnMountNamespaceService {
  public:
    android::binder::Status listProcesses(
        int32_t startAfterPid, int32_t maxCount,
        std::vector<org::avium::mountns::ProcessInfo>* result) override;
    android::binder::Status getMountId(int32_t pid, int64_t start, const std::string& target,
                                       int64_t* result) override;
    android::binder::Status getMountInfo(int32_t pid, int64_t start, std::string* result) override;
    android::binder::Status bindMount(int32_t pid, int64_t start, const std::string& source,
                                      const std::string& target) override;
    android::binder::Status bindMountFromFd(int32_t pid, int64_t start,
                                            const android::os::ParcelFileDescriptor& source,
                                            const std::string& target) override;
    android::binder::Status magicMount(int32_t pid, int64_t start,
                                       const android::os::ParcelFileDescriptor& source,
                                       const std::string& target) override;
    android::binder::Status mountTmpfs(int32_t pid, int64_t start,
                                       const std::string& target) override;
    android::binder::Status unmountMagic(int32_t pid, int64_t start,
                                         const std::string& target) override;
    android::binder::Status unmount(int32_t pid, int64_t start, const std::string& target) override;
    android::binder::Status hidePaths(
        int32_t pid, int64_t startTimeTicks, const std::string& targetDir,
        const std::vector<std::string>& hiddenRelativePaths) override;
    android::binder::Status maskDirectory(int32_t pid, int64_t startTimeTicks,
                                          const std::string& targetDir) override;
    android::binder::Status listDirectory(const std::string& path,
                                          std::vector<std::string>* result) override;

  private:
    android::binder::Status Run(const std::vector<std::string>& args, std::string* result,
                                int sourceFd = -1);
    std::mutex operation_mutex_;
};
}  // namespace avium::mountns
