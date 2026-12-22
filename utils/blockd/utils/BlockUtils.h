// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0
#pragma once

#include <android/gsi/IGsiService.h>
#include <binder/Status.h>
#include <org/avium/blockd/ResourceInfo.h>
#include <org/avium/mountns/IMountNamespaceService.h>
#include <sys/types.h>

#include <cstdint>
#include <map>
#include <string>
#include <vector>

namespace avium::blockd::utils {
inline constexpr char kImages[] = "/data/avium/blockd/images/";
inline constexpr char kState[] = "/data/avium/blockd/state.json";
inline constexpr char kMounts[] = "/mnt/avium_blockd/";
android::binder::Status Fail(int code, const char* message);
android::binder::Status Invalid();
android::binder::Status Caller();
bool Size(int64_t bytes);
std::string Image(const std::string& name);
std::string DmName(const std::string& id);
std::string MountPath(const std::string& id);
std::string Identity(const org::avium::blockd::ResourceInfo& resource);
android::sp<org::avium::mountns::IMountNamespaceService> MountService();
android::sp<android::gsi::IGsiService> GsiService();

// Safety & sysfs/block inspection helpers.
bool IsSafeOpenableBlockPath(const std::string& path);
bool IsValidBlockName(const std::string& name);
bool IsValidDsuToken(const std::string& name);
std::string SanitizeResourceName(const std::string& raw);
std::string ResolveSymlinkChain(const std::string& path);
std::string ReadTrimmedSysfs(const std::string& path);
std::vector<std::string> ListDirNames(const std::string& dirPath);
std::map<std::string, std::string> BuildBlockAliasMap();
std::string DetectFsType(const std::string& path);
bool ReadSysfsBlockReadOnly(const std::string& blockName, const std::string& devPath, bool* outRo);
int64_t ReadSysfsBlockSizeBytes(const std::string& blockName, const std::string& devPath);
}  // namespace avium::blockd::utils
