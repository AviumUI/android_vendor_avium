// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0
#include "BlockUtils.h"

#include <android-base/file.h>
#include <android-base/strings.h>
#include <android-base/unique_fd.h>
#include <avium_utils.h>
#include <binder/IPCThreadState.h>
#include <binder/IServiceManager.h>
#include <dirent.h>
#include <fcntl.h>
#include <libdm/dm.h>
#include <linux/fs.h>
#include <linux/loop.h>
#include <private/android_filesystem_config.h>
#include <sys/ioctl.h>
#include <sys/stat.h>
#include <unistd.h>

#include <algorithm>
#include <cctype>
#include <cerrno>
#include <climits>
#include <cstring>
#include <iomanip>
#include <sstream>

using android::base::unique_fd;
using android::dm::DeviceMapper;
using Status = android::binder::Status;

namespace avium::blockd::utils {
namespace {

bool IsAllDigits(const std::string& s, size_t start) {
    if (start >= s.size()) return false;
    for (size_t i = start; i < s.size(); ++i) {
        if (!std::isdigit(static_cast<unsigned char>(s[i]))) return false;
    }
    return true;
}

std::string NormalizePath(const std::string& path) {
    if (path.empty()) return {};
    bool absolute = path[0] == '/';
    std::vector<std::string> parts;
    for (const auto& part : android::base::Split(path, "/")) {
        if (part.empty() || part == ".") continue;
        if (part == "..") {
            if (!parts.empty() && parts.back() != "..") {
                parts.pop_back();
            } else if (!absolute) {
                parts.push_back(part);
            }
        } else {
            parts.push_back(part);
        }
    }
    std::string result = absolute ? "/" : "";
    for (size_t i = 0; i < parts.size(); ++i) {
        if (i > 0) result += '/';
        result += parts[i];
    }
    return result;
}

uint16_t ReadLe16(const uint8_t* p) { return uint16_t(p[0]) | (uint16_t(p[1]) << 8); }

uint32_t ReadLe32(const uint8_t* p) {
    return uint32_t(p[0]) | (uint32_t(p[1]) << 8) | (uint32_t(p[2]) << 16) | (uint32_t(p[3]) << 24);
}

}  // namespace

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
android::sp<android::gsi::IGsiService> GsiService() {
    auto binder = android::defaultServiceManager()->checkService(android::String16("gsiservice"));
    if (!binder) return nullptr;
    return android::interface_cast<android::gsi::IGsiService>(binder);
}
std::string Identity(const org::avium::blockd::ResourceInfo& r) {
    if (r.id.compare(0, 3, "dm:") == 0) {
        std::string uuid;
        if (!DeviceMapper::Instance().GetDmDeviceUuidByName(DmName(r.id), &uuid)) return {};
        return uuid;
    }
    struct stat st {};
    if (lstat(r.path.c_str(), &st)) return {};
    if (r.kind == "image") {
        if (!S_ISREG(st.st_mode)) return {};
        return std::to_string(st.st_dev) + ":" + std::to_string(st.st_ino);
    }
    unique_fd fd(open(r.path.c_str(), O_RDONLY | O_CLOEXEC | O_NOFOLLOW));
    loop_info64 info {};
    if (!fd.ok() || ioctl(fd, LOOP_GET_STATUS64, &info)) return {};
    return std::to_string(st.st_rdev) + ":" + std::to_string(info.lo_device) + ":" +
           std::to_string(info.lo_inode) + ":" + std::to_string(info.lo_offset) + ":" +
           std::to_string(info.lo_sizelimit);
}

bool IsSafeOpenableBlockPath(const std::string& path) {
    static constexpr char kDmPrefix[] = "/dev/block/dm-";
    static constexpr char kLoopPrefix[] = "/dev/block/loop";
    if (path.compare(0, sizeof(kDmPrefix) - 1, kDmPrefix) == 0) {
        return IsAllDigits(path, sizeof(kDmPrefix) - 1);
    }
    if (path.compare(0, sizeof(kLoopPrefix) - 1, kLoopPrefix) == 0) {
        return IsAllDigits(path, sizeof(kLoopPrefix) - 1);
    }
    return false;
}

bool IsValidBlockName(const std::string& name) {
    if (name.empty() || name.size() > 128 || name == "." || name == "..") return false;
    for (unsigned char c : name) {
        if (!(std::isalnum(c) || c == '_' || c == '-' || c == '.' || c == ':')) return false;
    }
    return true;
}

bool IsValidDsuToken(const std::string& name) {
    if (name.empty() || name.size() > 64 || name == "." || name == "..") return false;
    if (name.find("..") != std::string::npos) return false;
    for (unsigned char c : name) {
        if (!(std::isalnum(c) || c == '_' || c == '-' || c == '.')) return false;
    }
    return true;
}

std::string SanitizeResourceName(const std::string& raw) {
    std::string out;
    out.reserve(raw.size());
    for (unsigned char c : raw) {
        if (std::isalnum(c) || c == '_' || c == '-') {
            out.push_back(static_cast<char>(c));
        } else {
            out.push_back('_');
        }
    }
    if (out.empty()) out = "res";
    if (out.size() <= 64) return out;
    // FNV-1a 32-bit suffix to avoid collisions when truncating long names.
    uint32_t hash = 2166136261u;
    for (unsigned char c : raw) {
        hash ^= c;
        hash *= 16777619u;
    }
    std::ostringstream oss;
    oss << out.substr(0, 55) << "-" << std::hex << std::setw(8) << std::setfill('0') << hash;
    return oss.str();
}

std::string ResolveSymlinkChain(const std::string& path) {
    if (path.empty()) return {};
    std::string current = NormalizePath(path);
    char target[PATH_MAX];
    for (int hop = 0; hop < 8; ++hop) {
        ssize_t n = readlink(current.c_str(), target, sizeof(target) - 1);
        if (n < 0) {
            return current;
        }
        target[n] = '\0';
        std::string next(target, static_cast<size_t>(n));
        if (!next.empty() && next[0] == '/') {
            current = NormalizePath(next);
        } else {
            auto slash = current.rfind('/');
            std::string parent = (slash == std::string::npos) ? "" : current.substr(0, slash);
            current = NormalizePath(parent + "/" + next);
        }
    }
    return current;
}

std::string ReadTrimmedSysfs(const std::string& path) {
    std::string content;
    if (!android::base::ReadFileToString(path, &content)) return {};
    return android::base::Trim(content);
}

std::vector<std::string> ListDirNames(const std::string& dirPath) {
    std::vector<std::string> result;
    DIR* dir = opendir(dirPath.c_str());
    if (!dir) return result;
    while (auto* entry = readdir(dir)) {
        std::string name(entry->d_name);
        if (name == "." || name == "..") continue;
        result.push_back(std::move(name));
    }
    closedir(dir);
    std::sort(result.begin(), result.end());
    return result;
}

std::map<std::string, std::string> BuildBlockAliasMap() {
    std::map<std::string, std::string> aliases;
    auto scanDir = [&](const std::string& dir, bool overwrite) {
        for (const auto& entry : ListDirNames(dir)) {
            std::string full = dir + "/" + entry;
            std::string resolved = ResolveSymlinkChain(full);
            auto slash = resolved.rfind('/');
            std::string base = (slash == std::string::npos) ? resolved : resolved.substr(slash + 1);
            if (!IsValidBlockName(base)) continue;
            if (overwrite || aliases.find(base) == aliases.end()) {
                aliases[base] = entry;
            }
        }
    };
    scanDir("/dev/block/mapper", false);
    scanDir("/dev/block/by-name", true);
    return aliases;
}

std::string DetectFsType(const std::string& path) {
    const bool isManagedImage = path.compare(0, std::strlen(kImages), kImages) == 0;
    if (!IsSafeOpenableBlockPath(path) && !isManagedImage) return {};
    unique_fd fd(open(path.c_str(), O_RDONLY | O_CLOEXEC | O_NOFOLLOW));
    if (!fd.ok()) return {};

    uint8_t buf[4096];
    size_t done = 0;
    while (done < sizeof(buf)) {
        ssize_t n = pread(fd.get(), buf + done, sizeof(buf) - done, static_cast<off_t>(done));
        if (n < 0) {
            if (errno == EINTR) continue;
            return {};
        }
        if (n == 0) break;
        done += static_cast<size_t>(n);
    }

    if (done >= 4 && std::memcmp(buf, "hsqs", 4) == 0) return "squashfs";
    if (done >= 0x404) {
        const uint32_t magic400 = ReadLe32(buf + 0x400);
        if (magic400 == 0xE0F5E1E2u) return "erofs";
        if (magic400 == 0xF2F52010u) return "f2fs";
    }
    if (done >= 0x43A) {
        const uint16_t magic438 = ReadLe16(buf + 0x438);
        if (magic438 == 0xEF53u) return "ext4";
    }
    if (done >= 11) {
        if (std::memcmp(buf + 3, "EXFAT   ", 8) == 0) return "exfat";
        if (std::memcmp(buf + 3, "NTFS    ", 8) == 0) return "ntfs";
    }
    if (done >= 512 && buf[510] == 0x55 && buf[511] == 0xAA) {
        if (std::memcmp(buf + 82, "FAT32   ", 8) == 0 ||
            std::memcmp(buf + 54, "FAT16   ", 8) == 0 ||
            std::memcmp(buf + 54, "FAT12   ", 8) == 0) {
            return "vfat";
        }
    }
    return {};
}

bool ReadSysfsBlockReadOnly(const std::string& blockName, const std::string& devPath, bool* outRo) {
    if (IsValidBlockName(blockName)) {
        std::string roStr = ReadTrimmedSysfs("/sys/class/block/" + blockName + "/ro");
        if (roStr == "1") {
            *outRo = true;
            return true;
        }
        if (roStr == "0") {
            *outRo = false;
            return true;
        }
    }
    if (IsSafeOpenableBlockPath(devPath)) {
        unique_fd fd(open(devPath.c_str(), O_RDONLY | O_CLOEXEC | O_NOFOLLOW));
        int ro = 0;
        if (fd.ok() && ioctl(fd.get(), BLKROGET, &ro) == 0) {
            *outRo = (ro != 0);
            return true;
        }
    }
    return false;
}

int64_t ReadSysfsBlockSizeBytes(const std::string& blockName, const std::string& devPath) {
    if (IsValidBlockName(blockName)) {
        std::string sizeStr = ReadTrimmedSysfs("/sys/class/block/" + blockName + "/size");
        if (!sizeStr.empty()) {
            char* end = nullptr;
            errno = 0;
            unsigned long long sectors = std::strtoull(sizeStr.c_str(), &end, 10);
            if (errno == 0 && end && *end == '\0' &&
                sectors <= static_cast<unsigned long long>(INT64_MAX / 512)) {
                return static_cast<int64_t>(sectors) * 512;
            }
        }
    }
    if (IsSafeOpenableBlockPath(devPath)) {
        uint64_t bytes = avium::utils::GetBlockDeviceSize(devPath);
        if (bytes <= static_cast<uint64_t>(INT64_MAX)) {
            return static_cast<int64_t>(bytes);
        }
    }
    return 0;
}

}  // namespace avium::blockd::utils
