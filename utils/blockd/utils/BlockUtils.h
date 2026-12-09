// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0
#pragma once

#include <binder/Status.h>
#include <org/avium/blockd/ResourceInfo.h>
#include <org/avium/mountns/IMountNamespaceService.h>
#include <sys/types.h>

#include <cstdint>
#include <string>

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
}  // namespace avium::blockd::utils
