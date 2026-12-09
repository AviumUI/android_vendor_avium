// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0
#include "BlockUtils.h"

#include <android-base/unique_fd.h>
#include <avium_utils.h>
#include <binder/IPCThreadState.h>
#include <binder/IServiceManager.h>
#include <fcntl.h>
#include <libdm/dm.h>
#include <linux/loop.h>
#include <private/android_filesystem_config.h>
#include <sys/ioctl.h>
#include <sys/stat.h>

#include <algorithm>

using android::base::unique_fd;
using android::dm::DeviceMapper;
using Status = android::binder::Status;

namespace avium::blockd::utils {
Status Fail(int code, const char* message) {
    return Status::fromServiceSpecificError(code, message);
}
Status Invalid() {
    return Status::fromExceptionCode(Status::EX_ILLEGAL_ARGUMENT, "invalid parameter or resource");
}
Status Caller() {
    auto uid = android::IPCThreadState::self()->getCallingUid();
    return uid == AID_ROOT || uid == AID_SYSTEM
               ? Status::ok()
               : Status::fromExceptionCode(Status::EX_SECURITY, "root/system UID required");
}
bool Size(int64_t n) { return n >= 4096 && n % 512 == 0; }
std::string Image(const std::string& name) { return std::string(kImages) + name + ".img"; }
std::string DmName(const std::string& id) { return "avium-blockd-" + id.substr(3); }
std::string MountPath(const std::string& id) {
    std::string name = id;
    std::replace(name.begin(), name.end(), ':', '-');
    return std::string(kMounts) + name;
}
android::sp<org::avium::mountns::IMountNamespaceService> MountService() {
    return android::interface_cast<org::avium::mountns::IMountNamespaceService>(
        android::defaultServiceManager()->checkService(android::String16("avium.mountns")));
}
std::string Identity(const org::avium::blockd::ResourceInfo& r) {
    if (r.id.compare(0, 3, "dm:") == 0) {
        std::string uuid;
        if (!DeviceMapper::Instance().GetDmDeviceUuidByName(DmName(r.id), &uuid)) return {};
        return uuid;
    }
    struct stat st{};
    if (lstat(r.path.c_str(), &st)) return {};
    if (r.kind == "image") {
        if (!S_ISREG(st.st_mode)) return {};
        return std::to_string(st.st_dev) + ":" + std::to_string(st.st_ino);
    }
    unique_fd fd(open(r.path.c_str(), O_RDONLY | O_CLOEXEC | O_NOFOLLOW));
    loop_info64 info{};
    if (!fd.ok() || ioctl(fd, LOOP_GET_STATUS64, &info)) return {};
    return std::to_string(st.st_rdev) + ":" + std::to_string(info.lo_device) + ":" +
           std::to_string(info.lo_inode) + ":" + std::to_string(info.lo_offset) + ":" +
           std::to_string(info.lo_sizelimit);
}
}  // namespace avium::blockd::utils
