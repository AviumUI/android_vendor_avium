// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0
#include "BlockService.h"

#include <android-base/file.h>
#include <android-base/logging.h>
#include <android-base/strings.h>
#include <android-base/unique_fd.h>
#include <android/gsi/IGsiService.h>
#include <android/gsi/IImageService.h>
#include <android/gsi/MappedImage.h>
#include <android/os/IVold.h>
#include <avium_utils.h>
#include <binder/IPCThreadState.h>
#include <binder/IServiceManager.h>
#include <dirent.h>
#include <fcntl.h>
#include <json/json.h>
#include <libdm/dm.h>
#include <libdm/dm_target.h>
#include <libdm/loop_control.h>
#include <linux/dm-ioctl.h>
#include <linux/fs.h>
#include <linux/loop.h>
#include <org/avium/mountns/IMountNamespaceService.h>
#include <private/android_filesystem_config.h>
#include <sched.h>
#include <signal.h>
#include <spawn.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mount.h>
#include <sys/stat.h>
#include <sys/sysmacros.h>
#include <sys/wait.h>
#include <unistd.h>

#include <algorithm>
#include <cctype>
#include <cerrno>
#include <chrono>
#include <climits>
#include <cstring>
#include <limits>
#include <memory>
#include <set>
#include <sstream>

#include "utils/AvbParser.h"
#include "utils/BlockUtils.h"
#include "utils/DsuCrypto.h"

extern char** environ;
namespace avium::blockd {
using android::base::unique_fd;
using android::dm::DeviceMapper;
using android::dm::DmTable;
using Status = android::binder::Status;
using namespace std::chrono_literals;
using namespace utils;

#define LOCK_CALL()                            \
    auto permission = Caller();                \
    if (!permission.isOk()) return permission; \
    std::lock_guard<std::mutex> lock(mutex_);  \
    if (!healthy_) return Fail(EIO, "state persistence failed; restart and reconcile")

namespace {

constexpr size_t kMaxLinearExtents = 64;
constexpr int32_t kGsiMapTimeoutMs = 10000;

std::string FirstToken(const std::string& text) {
    size_t start = 0;
    while (start < text.size() && std::isspace(static_cast<unsigned char>(text[start]))) ++start;
    size_t end = start;
    while (end < text.size() && !std::isspace(static_cast<unsigned char>(text[end]))) ++end;
    return text.substr(start, end - start);
}

void WipeString(std::string* s) {
    if (!s->empty()) {
        memset_explicit(s->data(), 0, s->size());
        s->clear();
    }
}

std::string DsuBindKey(const std::string& slot, const std::string& part) {
    return "dsu:" + slot + ":" + part;
}

std::string DsuVerityName(const std::string& slot, const std::string& part) {
    return SanitizeResourceName("dsu-" + slot + "-" + part + "-verity");
}

std::string DsuMountPath(const std::string& slot, const std::string& part) {
    return std::string(kMounts) + SanitizeResourceName("dsu-" + slot + "-" + part);
}

std::string BasenameOf(const std::string& path) {
    auto slash = path.rfind('/');
    return slash == std::string::npos ? path : path.substr(slash + 1);
}

bool IsValidHashAlgorithm(const std::string& algo) {
    if (algo.empty() || algo.size() > 31) return false;
    for (unsigned char c : algo) {
        if (!(std::isalnum(c) || c == '-' || c == '_')) return false;
    }
    return true;
}

bool IsPowerOfTwoBlockSize(int32_t size) {
    return size >= 512 && size <= 65536 && (size & (size - 1)) == 0;
}

android::sp<android::os::IVold> VoldService() {
    auto binder = android::defaultServiceManager()->checkService(android::String16("vold"));
    return binder ? android::interface_cast<android::os::IVold>(binder) : nullptr;
}

bool IsMountPoint(const std::string& target) {
    std::string mountinfo;
    if (!android::base::ReadFileToString("/proc/self/mountinfo", &mountinfo)) return false;
    for (const auto& line : android::base::Split(mountinfo, "\n")) {
        std::istringstream iss(line);
        std::string f0, f1, f2, f3, mountPoint;
        if (!(iss >> f0 >> f1 >> f2 >> f3 >> mountPoint)) continue;
        if (mountPoint == target) return true;
    }
    return false;
}

bool IsExistingDir(const std::string& path) {
    struct stat st {};
    return lstat(path.c_str(), &st) == 0 && S_ISDIR(st.st_mode);
}

std::string DsuExternalStagingPath(const std::string& slot) {
    return std::string(kMounts) + SanitizeResourceName("dsu-" + slot + "-userdata-ext");
}

}  // namespace

bool BlockService::Init() {
    // Isolate blockd's private staging directory with MS_PRIVATE (no unshare/setns)
    // so private staging mounts never leak out, while /mnt/media_rw, /mnt/pass_through,
    // and /mnt/user stay MS_SHARED with PID 1 so bind-mounts propagate to /storage/<UUID>.
    std::string mountRoot(kMounts);
    while (mountRoot.size() > 1 && mountRoot.back() == '/') mountRoot.pop_back();
    if (mkdir(mountRoot.c_str(), 0700) != 0 && errno != EEXIST) return false;
    if (!IsMountPoint(mountRoot)) {
        if (mount(mountRoot.c_str(), mountRoot.c_str(), nullptr, MS_BIND, nullptr) != 0)
            return false;
    }
    if (mount(nullptr, mountRoot.c_str(), nullptr, MS_REC | MS_PRIVATE, nullptr) != 0)
        return false;
    std::string data;
    if (!android::base::ReadFileToString(kState, &data)) return errno == ENOENT;
    Json::Value root;
    Json::CharReaderBuilder builder;
    std::string errors;
    std::istringstream input(data);
    if (!Json::parseFromStream(builder, input, &root, &errors) || !root.isArray()) return false;
    if (root.size() > 1024) return false;
    for (const auto& item : root) {
        if (!item.isObject() || !item["id"].isString() || !item["kind"].isString() ||
            !item["path"].isString() || !item["size"].isInt64() || !item["ro"].isBool() ||
            !item["deps"].isArray())
            return false;
        Resource r;
        r.id = item["id"].asString();
        r.kind = item["kind"].asString();
        r.path = item["path"].asString();
        r.sizeBytes = item["size"].asInt64();
        r.readOnly = item["ro"].asBool();
        for (const auto& dep : item["deps"]) {
            if (!dep.isString()) return false;
            r.dependencies.push_back(dep.asString());
        }
        auto colon = r.id.find(':');
        if (colon == std::string::npos ||
            !avium::utils::IsValidResourceName(r.id.substr(colon + 1)) || resources_.count(r.id) ||
            r.sizeBytes <= 0 || r.dependencies.size() > kMaxLinearExtents)
            return false;
        if (r.kind == "image") {
            if (r.id.compare(0, 6, "image:") || r.path != Image(r.id.substr(6)) ||
                !r.dependencies.empty())
                return false;
        } else if (r.kind == "loop") {
            const std::string prefix = "/dev/block/loop";
            if (r.id.compare(0, 5, "loop:") || r.path.compare(0, prefix.size(), prefix) ||
                r.path.size() == prefix.size() ||
                r.path.find_first_not_of("0123456789", prefix.size()) != std::string::npos ||
                r.dependencies.size() != 1)
                return false;
        } else {
            const std::string prefix = "/dev/block/dm-";
            if (r.id.compare(0, 3, "dm:") || r.path.compare(0, prefix.size(), prefix) ||
                r.path.size() == prefix.size() ||
                r.path.find_first_not_of("0123456789", prefix.size()) != std::string::npos ||
                (r.kind != "linear" && r.kind != "snapshot" && r.kind != "verity" &&
                 r.kind != "crypt"))
                return false;
            if (r.kind != "linear" && r.dependencies.size() > 2) return false;
        }
        identities_[r.id] = item["identity"].asString();
        if (identities_[r.id].empty()) return false;
        r.status = "recovered";
        // Namespace staging mounts do not survive a daemon restart. Cross-process
        // binds can survive; all destructive operations scan mountinfo again.
        resources_.emplace(r.id, std::move(r));
    }
    for (const auto& [id, resource] : resources_) {
        for (const auto& dep : resource.dependencies)
            if (dep == id || !resources_.count(dep)) return false;
    }
    return true;
}

bool BlockService::Save() {
    Json::Value root(Json::arrayValue);
    std::map<std::string, std::string> nextIdentities;
    for (const auto& [id, r] : resources_) {
        Json::Value item;
        item["id"] = id;
        item["kind"] = r.kind;
        item["path"] = r.path;
        item["size"] = Json::Int64(r.sizeBytes);
        item["ro"] = r.readOnly;
        std::string ident;
        auto existing = identities_.find(id);
        if (existing != identities_.end() && !existing->second.empty()) {
            ident = existing->second;
        } else {
            ident = Identity(r);
        }
        if (ident.empty()) return false;
        nextIdentities.emplace(id, ident);
        item["identity"] = ident;
        item["deps"] = Json::Value(Json::arrayValue);
        for (const auto& dep : r.dependencies) item["deps"].append(dep);
        root.append(item);
    }
    std::string temporary = std::string(kState) + ".tmp";
    unique_fd fd(
        open(temporary.c_str(), O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC | O_NOFOLLOW, 0600));
    bool ok =
        fd.ok() &&
        android::base::WriteStringToFd(Json::writeString(Json::StreamWriterBuilder(), root), fd) &&
        fsync(fd.get()) == 0 && rename(temporary.c_str(), kState) == 0;
    if (!ok) {
        unlink(temporary.c_str());
        return false;
    }
    unique_fd directory(open("/data/avium/blockd", O_RDONLY | O_DIRECTORY | O_CLOEXEC));
    ok = directory.ok() && fsync(directory.get()) == 0;
    unique_fd images(open(kImages, O_RDONLY | O_DIRECTORY | O_CLOEXEC));
    ok = ok && images.ok() && fsync(images) == 0;
    if (!ok) return false;
    identities_ = std::move(nextIdentities);
    return true;
}

bool BlockService::HasPendingBinds(const std::string& id) const {
    auto it = pending_binds_.find(id);
    return it != pending_binds_.end() && it->second > 0;
}

BlockService::Resource* BlockService::Device(const std::string& id) {
    auto it = resources_.find(id);
    if (it == resources_.end() || (it->second.kind != "loop" && id.compare(0, 3, "dm:") != 0))
        return nullptr;
    auto& r = it->second;
    auto identIt = identities_.find(id);
    if (identIt != identities_.end() && identIt->second != Identity(r)) return nullptr;
    struct stat st {};
    if (stat(r.path.c_str(), &st) || !S_ISBLK(st.st_mode) ||
        avium::utils::GetBlockDeviceSize(r.path) != uint64_t(r.sizeBytes))
        return nullptr;
    if (r.kind == "loop") {
        unique_fd fd(open(r.path.c_str(), O_RDONLY | O_CLOEXEC | O_NOFOLLOW));
        loop_info64 info {};
        struct stat backing {};
        if (!fd.ok() || ioctl(fd, LOOP_GET_STATUS64, &info) || r.dependencies.size() != 1)
            return nullptr;
        auto image = resources_.find(r.dependencies[0]);
        if (image == resources_.end() || stat(image->second.path.c_str(), &backing) ||
            info.lo_inode != backing.st_ino || info.lo_device != uint64_t(backing.st_dev))
            return nullptr;
    } else {
        std::string path;
        if (!DeviceMapper::Instance().GetDmDevicePathByName(DmName(id), &path) || path != r.path)
            return nullptr;
    }
    return &r;
}

bool BlockService::Busy(const std::string& id) const {
    auto it = resources_.find(id);
    if (it == resources_.end()) return true;
    if (HasPendingBinds(id)) return true;
    if (!it->second.mountPath.empty()) return true;
    for (const auto& entry : resources_) {
        const auto& r = entry.second;
        if (std::find(r.dependencies.begin(), r.dependencies.end(), id) != r.dependencies.end())
            return true;
    }
    if (it->second.kind == "image") {
        // Include kernel loop references that survived a crash before state save.
        struct stat image {};
        if (lstat(it->second.path.c_str(), &image) || !S_ISREG(image.st_mode)) return true;
        DIR* dir = opendir("/dev/block");
        if (!dir) return true;
        bool used = false;
        while (auto* entry = readdir(dir)) {
            std::string name(entry->d_name);
            if (name.compare(0, 4, "loop") || name.size() == 4 ||
                name.find_first_not_of("0123456789", 4) != std::string::npos)
                continue;
            unique_fd fd(open(("/dev/block/" + name).c_str(), O_RDONLY | O_CLOEXEC));
            loop_info64 info {};
            if (!fd.ok()) {
                used = true;
                break;
            }
            if (ioctl(fd, LOOP_GET_STATUS64, &info)) {
                if (errno == ENXIO || errno == ENODEV) continue;
                used = true;
                break;
            }
            if (info.lo_inode == image.st_ino && info.lo_device == uint64_t(image.st_dev)) {
                used = true;
                break;
            }
        }
        closedir(dir);
        return used;
    }
    struct stat st {};
    if (stat(it->second.path.c_str(), &st)) return true;
    return avium::utils::HasBlockDeviceHolders(it->second.path) ||
           avium::utils::IsBlockDeviceMounted(st.st_rdev);
}

bool BlockService::IsBusyForLinear(const std::string& id, bool requestReadOnly) const {
    if (!requestReadOnly) return Busy(id);
    auto it = resources_.find(id);
    if (it == resources_.end()) return true;
    // Writable backing devices still require exclusive ownership.
    if (!it->second.readOnly) return Busy(id);
    if (HasPendingBinds(id) || !it->second.mountPath.empty()) return true;
    for (const auto& entry : resources_) {
        const auto& dep = entry.second;
        if (std::find(dep.dependencies.begin(), dep.dependencies.end(), id) !=
            dep.dependencies.end()) {
            // Multiple read-only linear/verity consumers may share a read-only backing device,
            // but block if any dependent is writable.
            if (!dep.readOnly) return true;
        }
    }
    struct stat st {};
    if (stat(it->second.path.c_str(), &st)) return true;
    return avium::utils::IsBlockDeviceMounted(st.st_rdev);
}

Status BlockService::listResources(const std::string& after, int32_t count,
                                   std::vector<Resource>* out) {
    auto permission = Caller();
    if (!permission.isOk()) return permission;
    std::lock_guard<std::mutex> lock(mutex_);
    if (after.size() > 128 || count < 1 || count > 64) return Invalid();
    out->clear();
    for (auto it = resources_.upper_bound(after);
         it != resources_.end() && out->size() < size_t(count); ++it) {
        Resource r = it->second;
        auto identIt = identities_.find(r.id);
        std::string savedIdent = identIt != identities_.end() ? identIt->second : "";
        if (r.kind == "image")
            r.status = Identity(r) == savedIdent ? "ready" : "missing-or-changed";
        if (r.kind != "image") {
            r.status = Device(r.id) ? "active" : "missing-or-changed";
            if (r.id.compare(0, 3, "dm:") == 0 && r.status == "active") {
                std::vector<android::dm::DeviceMapper::TargetInfo> status;
                if (DeviceMapper::Instance().GetTableStatus(DmName(r.id), &status)) {
                    r.status.clear();
                    for (const auto& target : status) {
                        // Snapshot usage, verity corruption flag, or crypt status;
                        // never GetTableInfo(), which can expose a crypt key.
                        r.status += std::string(target.spec.target_type) + ":" + target.data + ";";
                    }
                }
            }
        }
        if (!healthy_) r.status += ";state-save-failed";
        out->push_back(std::move(r));
    }
    return Status::ok();
}

Status BlockService::createImage(const std::string& name, int64_t bytes, bool allocate) {
    LOCK_CALL();
    if (resources_.size() >= 1024 || !avium::utils::IsValidResourceName(name) || !Size(bytes) ||
        resources_.count("image:" + name))
        return Invalid();
    unique_fd fd(
        open(Image(name).c_str(), O_RDWR | O_CREAT | O_EXCL | O_CLOEXEC | O_NOFOLLOW, 0600));
    if (!fd.ok()) return Fail(errno, "create image");
    int error = allocate ? posix_fallocate(fd, 0, bytes) : (ftruncate(fd, bytes) ? errno : 0);
    if (error || fsync(fd)) {
        unlink(Image(name).c_str());
        return Fail(error ? error : errno, "allocate image");
    }
    Resource r;
    r.id = "image:" + name;
    r.kind = "image";
    r.path = Image(name);
    r.sizeBytes = bytes;
    resources_[r.id] = r;
    if (!Save()) {
        resources_.erase(r.id);
        identities_.erase(r.id);
        if (unlink(Image(name).c_str()) != 0 && errno != ENOENT) healthy_ = false;
        return Fail(EIO, "save image state");
    }
    return Status::ok();
}

Status BlockService::resizeImage(const std::string& name, int64_t bytes) {
    LOCK_CALL();
    auto it = resources_.find("image:" + name);
    if (!avium::utils::IsValidResourceName(name) || !Size(bytes) || it == resources_.end())
        return Invalid();
    auto identIt = identities_.find(it->first);
    if (identIt == identities_.end() || Identity(it->second) != identIt->second)
        return Fail(ESTALE, "image identity changed");
    if (Busy(it->first)) return Fail(EBUSY, "image attached");
    // No silent truncation of a filesystem. Shrink requires explicit recreation/import.
    if (bytes < it->second.sizeBytes) return Invalid();
    unique_fd fd(open(it->second.path.c_str(), O_RDWR | O_CLOEXEC | O_NOFOLLOW));
    if (!fd.ok() || ftruncate(fd, bytes) || fsync(fd)) return Fail(errno, "grow image");
    int64_t oldSize = it->second.sizeBytes;
    it->second.sizeBytes = bytes;
    if (!Save()) {
        it->second.sizeBytes = oldSize;
        if (ftruncate(fd, oldSize) != 0 || fsync(fd) != 0) healthy_ = false;
        return Fail(EIO, "save resize state");
    }
    return Status::ok();
}

Status BlockService::renameImage(const std::string& name, const std::string& next) {
    LOCK_CALL();
    auto it = resources_.find("image:" + name);
    if (!avium::utils::IsValidResourceName(name) || !avium::utils::IsValidResourceName(next) ||
        it == resources_.end() || resources_.count("image:" + next))
        return Invalid();
    auto identIt = identities_.find(it->first);
    if (identIt == identities_.end() || Identity(it->second) != identIt->second)
        return Fail(ESTALE, "image identity changed");
    if (Busy(it->first)) return Fail(EBUSY, "image attached");
    // link/unlink prevents replacement of an unmanaged existing image.
    const std::string oldPath = it->second.path;
    const std::string newPath = Image(next);
    if (link(oldPath.c_str(), newPath.c_str())) return Fail(errno, "rename image");
    if (unlink(oldPath.c_str())) {
        unlink(newPath.c_str());
        return Fail(errno, "unlink old image");
    }
    Resource oldRes = it->second;
    std::string oldIdent = identIt->second;
    Resource r = oldRes;
    identities_.erase(it->first);
    resources_.erase(it);
    r.id = "image:" + next;
    r.path = newPath;
    resources_[r.id] = r;
    if (!Save()) {
        resources_.erase(r.id);
        identities_.erase(r.id);
        if (link(newPath.c_str(), oldPath.c_str()) == 0 && unlink(newPath.c_str()) == 0) {
            resources_[oldRes.id] = oldRes;
            identities_[oldRes.id] = oldIdent;
        } else {
            healthy_ = false;
        }
        return Fail(EIO, "save rename state");
    }
    return Status::ok();
}

Status BlockService::deleteImage(const std::string& name) {
    LOCK_CALL();
    auto it = resources_.find("image:" + name);
    if (!avium::utils::IsValidResourceName(name) || it == resources_.end()) return Invalid();
    auto identIt = identities_.find(it->first);
    if (identIt == identities_.end() || Identity(it->second) != identIt->second)
        return Fail(ESTALE, "image identity changed");
    if (Busy(it->first)) return Fail(EBUSY, "image attached");
    if (unlink(it->second.path.c_str())) return Fail(errno, "delete image");
    identities_.erase(it->first);
    resources_.erase(it);
    if (!Save()) {
        healthy_ = false;
        return Fail(EIO, "save deletion state");
    }
    return Status::ok();
}

Status BlockService::writeImage(const std::string& name,
                                const android::os::ParcelFileDescriptor& input, int64_t from,
                                int64_t offset, int64_t length) {
    LOCK_CALL();
    auto it = resources_.find("image:" + name);
    if (!avium::utils::IsValidResourceName(name) || it == resources_.end() || from < 0 ||
        !avium::utils::IsRangeWithin(offset, length, it->second.sizeBytes) ||
        from > INT64_MAX - length)
        return Invalid();
    auto identIt = identities_.find(it->first);
    if (identIt == identities_.end() || Identity(it->second) != identIt->second)
        return Fail(ESTALE, "image identity changed");
    if (Busy(it->first)) return Fail(EBUSY, "image attached");
    struct stat inputStat {};
    if (fstat(input.get(), &inputStat) || !S_ISREG(inputStat.st_mode) ||
        !avium::utils::IsRangeWithin(from, length, inputStat.st_size))
        return Invalid();
    unique_fd output(open(it->second.path.c_str(), O_WRONLY | O_CLOEXEC | O_NOFOLLOW));
    if (!output.ok()) return Fail(errno, "open image");
    struct stat outputStat {};
    if (fstat(output, &outputStat) || !S_ISREG(outputStat.st_mode) ||
        (outputStat.st_dev == inputStat.st_dev && outputStat.st_ino == inputStat.st_ino))
        return Invalid();
    char buffer[65536];
    while (length) {
        ssize_t n = pread(input.get(), buffer, std::min<int64_t>(length, sizeof(buffer)), from);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0)
            return Fail(n ? errno : EIO, "image import incomplete; image may be partially written");
        if (!android::base::WriteFullyAtOffset(output, buffer, n, offset))
            return Fail(errno, "image write incomplete");
        from += n;
        offset += n;
        length -= n;
    }
    return fsync(output) ? Fail(errno, "sync image") : Status::ok();
}

Status BlockService::attachLoop(const std::string& name, const std::string& image, int64_t offset,
                                int64_t limit, bool ro, std::string* out) {
    LOCK_CALL();
    auto it = resources_.find("image:" + image);
    if (resources_.size() >= 1024 || !avium::utils::IsValidResourceName(name) ||
        !avium::utils::IsValidResourceName(image) || it == resources_.end() ||
        resources_.count("loop:" + name) || offset < 0 || offset % 512 || limit < 0 || limit % 512)
        return Invalid();
    auto identIt = identities_.find(it->first);
    if (identIt == identities_.end() || Identity(it->second) != identIt->second)
        return Fail(ESTALE, "image identity changed");
    if (Busy(it->first)) return Fail(EBUSY, "image already attached");
    int64_t length = limit ? limit : it->second.sizeBytes - offset;
    if (!avium::utils::IsRangeWithin(offset, length, it->second.sizeBytes)) return Invalid();
    unique_fd backing(
        open(it->second.path.c_str(), (ro ? O_RDONLY : O_RDWR) | O_CLOEXEC | O_NOFOLLOW));
    if (!backing.ok()) return Fail(errno, "open loop image");
    android::dm::LoopControl control;
    std::string path;
    if (!control.Attach(backing, 5s, &path)) return Fail(EIO, "attach loop");
    unique_fd fd(open(path.c_str(), O_RDONLY | O_CLOEXEC));
    loop_info64 info {};
    info.lo_offset = offset;
    info.lo_sizelimit = limit;
    info.lo_flags = ro ? LO_FLAGS_READ_ONLY : 0;
    std::string marker = "avium-blockd:" + name;
    strncpy(reinterpret_cast<char*>(info.lo_file_name), marker.c_str(), LO_NAME_SIZE - 1);
    if (!fd.ok() || ioctl(fd, LOOP_SET_STATUS64, &info)) {
        control.Detach(path);
        return Fail(EIO, "configure loop (detach attempted)");
    }
    Resource r;
    r.id = "loop:" + name;
    r.kind = "loop";
    r.path = path;
    r.dependencies = {it->first};
    r.sizeBytes = length;
    r.readOnly = ro;
    resources_[r.id] = r;
    if (!Save()) {
        resources_.erase(r.id);
        identities_.erase(r.id);
        if (!control.Detach(path)) healthy_ = false;
        return Fail(EIO, "save loop state (rollback attempted)");
    }
    *out = r.id;
    return Status::ok();
}

Status BlockService::detachLoop(const std::string& id) {
    LOCK_CALL();
    auto* r = Device(id);
    if (!r || r->kind != "loop") return Invalid();
    if (Busy(id)) return Fail(EBUSY, "loop has mounts/dependents");
    // LOOP_CLR_FD can defer detach when another namespace holds it open. Refuse
    // known holders before the ioctl and keep state unless truly detached.
    unique_fd fd(open(r->path.c_str(), O_RDONLY | O_CLOEXEC));
    if (!fd.ok() || ioctl(fd, LOOP_CLR_FD, 0)) return Fail(errno, "detach loop");
    loop_info64 info {};
    if (ioctl(fd, LOOP_GET_STATUS64, &info) == 0 || errno != ENXIO)
        return Fail(EBUSY, "loop detach pending; keep image until released");
    resources_.erase(id);
    identities_.erase(id);
    if (!Save()) {
        healthy_ = false;
        return Fail(EIO, "save detach state");
    }
    return Status::ok();
}

Status BlockService::CreateMapping(const std::string& name, const std::string& kind,
                                   const std::vector<std::string>& deps, DmTable&& table,
                                   std::string* out) {
    if (resources_.size() >= 1024 || !avium::utils::IsValidResourceName(name) ||
        resources_.count("dm:" + name) || !table.valid())
        return Invalid();
    std::string path, id = "dm:" + name;
    if (!DeviceMapper::Instance().CreateDevice(DmName(id), table, &path, 5s))
        return Fail(EIO, "create dm mapping; check kernel target availability");
    Resource r;
    r.id = id;
    r.kind = kind;
    r.path = path;
    r.dependencies = deps;
    r.sizeBytes = static_cast<int64_t>(table.num_sectors() * 512);
    r.readOnly = table.readonly();
    resources_[id] = r;
    if (!Save()) {
        resources_.erase(id);
        identities_.erase(id);
        if (!DeviceMapper::Instance().DeleteDevice(DmName(id))) healthy_ = false;
        return Fail(EIO, "save dm state (rollback attempted)");
    }
    *out = id;
    return Status::ok();
}

Status BlockService::createLinear(const std::string& name, const std::string& device,
                                  int64_t offset, int64_t sectors, bool ro, std::string* out) {
    LOCK_CALL();
    auto* r = Device(device);
    if (!r || !avium::utils::IsRangeWithin(offset, sectors, r->sizeBytes / 512) ||
        (!ro && r->readOnly))
        return Invalid();
    if (IsBusyForLinear(device, ro)) return Fail(EBUSY, "source busy");
    DmTable table;
    table.set_readonly(ro);
    table.Emplace<android::dm::DmTargetLinear>(0, sectors, r->path, offset);
    return CreateMapping(name, "linear", {device}, std::move(table), out);
}

Status BlockService::createLinearMulti(const std::string& name,
                                       const std::vector<LinearExtent>& extents, bool ro,
                                       std::string* out) {
    LOCK_CALL();
    if (extents.empty() || extents.size() > kMaxLinearExtents) return Invalid();

    std::vector<std::string> deps;
    std::set<std::string> seenDeps;
    std::map<std::string, std::vector<std::pair<int64_t, int64_t>>> rwRanges;
    uint64_t totalSectors = 0;

    for (const auto& ext : extents) {
        auto* r = Device(ext.device);
        if (!r || !avium::utils::IsRangeWithin(ext.offsetSectors, ext.sectors, r->sizeBytes / 512) ||
            (!ro && r->readOnly))
            return Invalid();
        if (static_cast<uint64_t>(ext.sectors) >
            static_cast<uint64_t>(INT64_MAX / 512) - totalSectors)
            return Invalid();
        totalSectors += static_cast<uint64_t>(ext.sectors);

        if (!ro) {
            int64_t start = ext.offsetSectors;
            int64_t end = ext.offsetSectors + ext.sectors;
            auto& ranges = rwRanges[ext.device];
            for (const auto& prev : ranges) {
                if (start < prev.second && prev.first < end) return Invalid();
            }
            ranges.emplace_back(start, end);
        }
        if (seenDeps.insert(ext.device).second) {
            deps.push_back(ext.device);
        }
    }

    for (const auto& depId : deps) {
        if (IsBusyForLinear(depId, ro)) return Fail(EBUSY, "source busy");
    }

    DmTable table;
    table.set_readonly(ro);
    uint64_t logicalSector = 0;
    for (const auto& ext : extents) {
        auto* r = Device(ext.device);
        if (!r || !table.Emplace<android::dm::DmTargetLinear>(
                      logicalSector, static_cast<uint64_t>(ext.sectors), r->path,
                      static_cast<uint64_t>(ext.offsetSectors))) {
            return Invalid();
        }
        logicalSector += static_cast<uint64_t>(ext.sectors);
    }
    return CreateMapping(name, "linear", deps, std::move(table), out);
}

Status BlockService::createSnapshot(const std::string& name, const std::string& origin,
                                    const std::string& cow, int64_t sectors, int32_t chunk,
                                    bool persistent, std::string* out) {
    LOCK_CALL();
    auto* base = Device(origin);
    auto* changes = Device(cow);
    if (!base || !changes || origin == cow || !base->readOnly || changes->readOnly ||
        !avium::utils::IsRangeWithin(0, sectors, base->sizeBytes / 512) || chunk < 8 ||
        chunk > 1024 || (chunk & (chunk - 1)) || changes->sizeBytes < int64_t(chunk) * 512 * 4)
        return Invalid();
    if (Busy(origin) || Busy(cow)) return Fail(EBUSY, "snapshot sources busy");
    DmTable table;
    table.Emplace<android::dm::DmTargetSnapshot>(0, sectors, base->path, changes->path,
                                                 persistent
                                                     ? android::dm::SnapshotStorageMode::Persistent
                                                     : android::dm::SnapshotStorageMode::Transient,
                                                 chunk);
    return CreateMapping(name, "snapshot", {origin, cow}, std::move(table), out);
}

Status BlockService::createVerity(const std::string& name,
                                  const org::avium::blockd::VerityConfig& c, std::string* out) {
    LOCK_CALL();
    auto* data = Device(c.dataDevice);
    auto* hash = Device(c.hashDevice);
    if (!data || !hash || !data->readOnly || !hash->readOnly || c.version < 0 || c.version > 1 ||
        !IsPowerOfTwoBlockSize(c.dataBlockSize) || !IsPowerOfTwoBlockSize(c.hashBlockSize) ||
        c.dataBlocks < 1 || c.dataBlocks > UINT32_MAX || c.hashStartBlock < 0 ||
        c.hashStartBlock > UINT32_MAX || (c.algorithm != "sha256" && c.algorithm != "sha512") ||
        !avium::utils::IsHexString(c.rootDigest) ||
        c.rootDigest.size() != (c.algorithm == "sha256" ? 64U : 128U) ||
        !avium::utils::IsHexString(c.salt) || c.salt.size() > 512 ||
        c.dataBlocks > data->sizeBytes / c.dataBlockSize)
        return Invalid();
    if (Busy(c.dataDevice) || (c.hashDevice != c.dataDevice && Busy(c.hashDevice)))
        return Fail(EBUSY, "verity sources busy");
    // Compute every hash level including dataBlocks == 1 (1 root hash block).
    uint64_t blocks = static_cast<uint64_t>(c.dataBlocks);
    uint64_t tree = 0;
    uint64_t perBlock = static_cast<uint64_t>(c.hashBlockSize) / (c.algorithm == "sha256" ? 32 : 64);
    if (perBlock < 2) return Invalid();
    do {
        blocks = (blocks + perBlock - 1) / perBlock;
        tree += blocks;
    } while (blocks > 1);
    if (uint64_t(c.hashStartBlock) + tree > uint64_t(hash->sizeBytes / c.hashBlockSize) ||
        (c.dataDevice == c.hashDevice &&
         c.hashStartBlock * int64_t(c.hashBlockSize) < c.dataBlocks * c.dataBlockSize))
        return Invalid();
    DmTable table;
    table.set_readonly(true);
    table.Emplace<android::dm::DmTargetVerity>(
        0, c.dataBlocks * (c.dataBlockSize / 512), c.version, data->path, hash->path,
        c.dataBlockSize, c.hashBlockSize, c.dataBlocks, c.hashStartBlock, c.algorithm, c.rootDigest,
        c.salt.empty() ? "-" : c.salt);
    std::vector<std::string> deps{c.dataDevice};
    if (c.hashDevice != c.dataDevice) deps.push_back(c.hashDevice);
    return CreateMapping(name, "verity", deps, std::move(table), out);
}

Status BlockService::createCrypt(const std::string& name, const org::avium::blockd::CryptConfig& c,
                                 std::string* out) {
    LOCK_CALL();
    auto* source = Device(c.device);
    if (resources_.size() >= 1024 || !avium::utils::IsValidResourceName(name) ||
        resources_.count("dm:" + name) || !source ||
        !avium::utils::IsRangeWithin(c.offsetSectors, c.sectors, source->sizeBytes / 512) ||
        c.ivOffsetSectors < 0 || c.ivOffsetSectors > INT64_MAX - c.sectors ||
        (!c.readOnly && source->readOnly) || c.cipher != "aes-xts-plain64" ||
        (c.key.size() != 32 && c.key.size() != 64))
        return Invalid();
    if (Busy(c.device)) return Fail(EBUSY, "crypt source busy");
    std::string id = "dm:" + name, dmName = DmName(id);
    // libdm's failed DM_TABLE_LOAD logs table.DebugString(), including a crypt
    // key. Load crypt tables directly, without table logging, and wipe buffers.
    auto& dm = DeviceMapper::Instance();
    if (!dm.CreateEmptyDevice(dmName)) return Fail(EIO, "create crypt device");
    std::string parameters = c.cipher + " ";
    // Reserve before adding key bytes so reallocations cannot retain key copies.
    parameters.reserve(c.cipher.size() + c.key.size() * 2 + source->path.size() + 100);
    const char hex[] = "0123456789abcdef";
    for (uint8_t byte : c.key) {
        parameters += hex[byte >> 4];
        parameters += hex[byte & 15];
    }
    parameters += " " + std::to_string(c.ivOffsetSectors) + " " + source->path + " " +
                  std::to_string(c.offsetSectors);
    size_t targetSize = (sizeof(dm_target_spec) + parameters.size() + 1 + 7) & ~size_t{7};
    std::vector<char> buffer(sizeof(dm_ioctl) + targetSize, 0);
    auto* io = reinterpret_cast<dm_ioctl*>(buffer.data());
    io->version[0] = DM_VERSION_MAJOR;
    io->version[1] = 0;
    io->version[2] = 0;
    io->data_size = buffer.size();
    io->data_start = sizeof(dm_ioctl);
    io->target_count = 1;
    io->flags = DM_SECURE_DATA_FLAG | (c.readOnly ? DM_READONLY_FLAG : 0);
    strncpy(io->name, dmName.c_str(), DM_NAME_LEN - 1);
    auto* spec = reinterpret_cast<dm_target_spec*>(buffer.data() + sizeof(dm_ioctl));
    spec->length = c.sectors;
    spec->next = targetSize;
    strcpy(spec->target_type, "crypt");
    memcpy(reinterpret_cast<char*>(spec + 1), parameters.c_str(), parameters.size() + 1);
    unique_fd control(open("/dev/device-mapper", O_RDWR | O_CLOEXEC));
    bool loaded = control.ok() && ioctl(control, DM_TABLE_LOAD, io) == 0;
    memset_explicit(parameters.data(), 0, parameters.size());
    memset_explicit(buffer.data(), 0, buffer.size());
    std::string path;
    if (!loaded || !dm.ChangeState(dmName, android::dm::DmDeviceState::ACTIVE) ||
        !dm.WaitForDevice(dmName, 5s, &path)) {
        dm.DeleteDevice(dmName);
        return Fail(EIO, "load crypt mapping (cleanup attempted)");
    }
    Resource r;
    r.id = id;
    r.kind = "crypt";
    r.path = path;
    r.dependencies = {c.device};
    r.sizeBytes = c.sectors * 512;
    r.readOnly = c.readOnly;
    resources_[id] = r;
    if (!Save()) {
        resources_.erase(id);
        identities_.erase(id);
        if (!dm.DeleteDevice(dmName)) healthy_ = false;
        return Fail(EIO, "save crypt state (rollback attempted)");
    }
    *out = id;
    return Status::ok();
}

Status BlockService::forgetMissingResource(const std::string& id) {
    LOCK_CALL();
    auto it = resources_.find(id);
    if (it == resources_.end() || !it->second.mountPath.empty() || HasPendingBinds(id))
        return Invalid();
    for (const auto& entry : resources_) {
        const auto& r = entry.second;
        if (std::find(r.dependencies.begin(), r.dependencies.end(), id) != r.dependencies.end())
            return Fail(EBUSY, "forget missing dependents first");
    }
    if (id.compare(0, 3, "dm:") == 0) {
        if (DeviceMapper::Instance().GetState(DmName(id)) != android::dm::DmDeviceState::INVALID)
            return Fail(EBUSY, "kernel mapping still exists");
    } else if (it->second.kind == "loop") {
        unique_fd fd(open(it->second.path.c_str(), O_RDONLY | O_CLOEXEC | O_NOFOLLOW));
        loop_info64 info {};
        if (fd.ok()) {
            if (ioctl(fd, LOOP_GET_STATUS64, &info) == 0 || errno != ENXIO)
                return Fail(EBUSY, "loop node still in use or unreadable");
        } else if (errno != ENOENT && errno != ENODEV)
            return Fail(errno, "inspect loop");
    } else {
        struct stat st {};
        if (lstat(it->second.path.c_str(), &st) == 0 || errno != ENOENT)
            return Fail(EBUSY, "image file still exists or unreadable");
    }
    resources_.erase(it);
    identities_.erase(id);
    if (!Save()) {
        healthy_ = false;
        return Fail(EIO, "save forgotten resource state");
    }
    return Status::ok();
}

Status BlockService::removeMapping(const std::string& id) {
    LOCK_CALL();
    if (id.compare(0, 3, "dm:") != 0) return Invalid();
    const std::string dmName = DmName(id);
    if (!android::base::StartsWith(dmName, "avium-blockd-") || !Device(id)) return Invalid();
    if (Busy(id)) return Fail(EBUSY, "mapping has mounts/dependents");
    if (!DeviceMapper::Instance().DeleteDevice(dmName)) return Fail(EBUSY, "remove mapping");
    resources_.erase(id);
    identities_.erase(id);
    if (!Save()) {
        healthy_ = false;
        return Fail(EIO, "save mapping removal");
    }
    return Status::ok();
}

Status BlockService::setMappingSuspended(const std::string& id, bool suspended) {
    LOCK_CALL();
    if (id.compare(0, 3, "dm:") != 0) return Invalid();
    const std::string dmName = DmName(id);
    if (!android::base::StartsWith(dmName, "avium-blockd-") || !Device(id)) return Invalid();
    if (Busy(id)) return Fail(EBUSY, "mapping has mounts/dependents");
    return DeviceMapper::Instance().ChangeState(dmName,
                                                suspended ? android::dm::DmDeviceState::SUSPENDED
                                                          : android::dm::DmDeviceState::ACTIVE)
               ? Status::ok()
               : Fail(EIO, "change mapping state");
}

namespace {

Status RunSpawnedUtility(std::vector<std::string> args, std::chrono::seconds timeout,
                         const char* timeoutMsg, int32_t* exitCode) {
    if (args.empty()) return Invalid();
    std::vector<char*> argv;
    argv.reserve(args.size() + 1);
    for (auto& arg : args) argv.push_back(arg.data());
    argv.push_back(nullptr);
    unique_fd null(open("/dev/null", O_RDWR | O_CLOEXEC));
    if (!null.ok()) return Fail(errno, "open null");
    posix_spawn_file_actions_t actions;
    int error = posix_spawn_file_actions_init(&actions);
    if (error) return Fail(error, "spawn actions");
    for (int fd = 0; fd < 3 && !error; ++fd)
        error = posix_spawn_file_actions_adddup2(&actions, null, fd);
    pid_t child = -1;
    if (!error)
        error = posix_spawn(&child, args[0].c_str(), &actions, nullptr, argv.data(), environ);
    posix_spawn_file_actions_destroy(&actions);
    if (error) return Fail(error, "spawn filesystem utility");
    auto deadline = std::chrono::steady_clock::now() + timeout;
    int status = 0;
    for (;;) {
        pid_t done = waitpid(child, &status, WNOHANG);
        if (done == child) break;
        if (done < 0 && errno == EINTR) continue;
        if (done < 0) return Fail(errno, "wait filesystem utility");
        if (std::chrono::steady_clock::now() >= deadline) {
            kill(child, SIGKILL);
            while (waitpid(child, &status, 0) < 0 && errno == EINTR) {
            }
            return Fail(ETIMEDOUT, timeoutMsg);
        }
        usleep(100000);
    }
    if (!WIFEXITED(status)) return Fail(EIO, "filesystem utility terminated");
    *exitCode = WEXITSTATUS(status);
    return Status::ok();
}

}  // namespace

Status BlockService::Tool(const std::string& id, const std::string& type, bool format,
                          int32_t* result) {
    auto* r = Device(id);
    if (!r) return Invalid();
    if (Busy(id) || (format && r->readOnly)) return Fail(EBUSY, "device in use or read-only");
    std::string resolvedType = type;
    if (!format && resolvedType.empty()) {
        resolvedType = DetectFsType(r->path);
        if (resolvedType.empty()) {
            return Fail(EINVAL, "unsupported or undetected filesystem type");
        }
    }
    std::vector<std::string> args;
    if (format) {
        if (resolvedType == "ext4") {
            args = {"/system/bin/mke2fs", "-t", "ext4", "-F", r->path};
        } else if (resolvedType == "f2fs") {
            args = {"/system/bin/make_f2fs", "-f", r->path};
        } else if (resolvedType == "exfat") {
            args = {"/system/bin/mkfs.exfat", r->path};
        } else if (resolvedType == "vfat") {
            args = {"/system/bin/newfs_msdos", "-F", "32", r->path};
        } else if (resolvedType == "ntfs") {
            args = {"/system/bin/mkfs.ntfs", "-Q", "-F", r->path};
        } else {
            return Invalid();
        }
    } else {
        if (resolvedType == "ext4") {
            args = {"/system/bin/e2fsck", "-n", "-f", r->path};
        } else if (resolvedType == "f2fs") {
            args = {"/system/bin/fsck.f2fs", "--dry-run", r->path};
        } else if (resolvedType == "exfat") {
            args = {"/system/bin/fsck.exfat", "-n", r->path};
        } else if (resolvedType == "vfat") {
            args = {"/system/bin/fsck_msdos", "-n", r->path};
        } else if (resolvedType == "ntfs") {
            args = {"/system/bin/fsck.ntfs", "-n", r->path};
        } else if (resolvedType == "erofs") {
            args = {"/system/bin/fsck.erofs", r->path};
        } else {
            return Invalid();
        }
    }
    auto status = RunSpawnedUtility(std::move(args), 120s,
                                    "filesystem utility timed out; formatting may be incomplete",
                                    result);
    if (!status.isOk()) return status;
    return format && *result ? Fail(EIO, "filesystem creation failed") : Status::ok();
}

Status BlockService::formatFilesystem(const std::string& id, const std::string& type) {
    LOCK_CALL();
    int32_t result = 0;
    return Tool(id, type, true, &result);
}

Status BlockService::checkFilesystem(const std::string& id, const std::string& type,
                                     int32_t* result) {
    LOCK_CALL();
    return Tool(id, type, false, result);
}

Status BlockService::mountFilesystem(const std::string& id, const std::string& type, bool ro,
                                     std::string* out) {
    LOCK_CALL();
    auto* r = Device(id);
    if (!r) return Invalid();
    std::string resolvedType = type.empty() ? DetectFsType(r->path) : type;
    if (resolvedType.empty()) {
        return Fail(EINVAL, "unsupported or undetected filesystem type");
    }
    const bool supported = resolvedType == "ext4" || resolvedType == "f2fs" ||
                           resolvedType == "erofs" || resolvedType == "exfat" ||
                           resolvedType == "vfat" || resolvedType == "ntfs";
    if (!supported || (!ro && (r->readOnly || resolvedType == "erofs"))) return Invalid();
    // A read-only mapping can still be mounted in app namespaces after blockd
    // restarts. Recreate its staging mount without detaching those live binds.
    if (ro && r->readOnly) {
        if (!r->mountPath.empty() || HasPendingBinds(id) ||
            avium::utils::HasBlockDeviceHolders(r->path))
            return Fail(EBUSY, "read-only device has a staging mount or holders");
        for (const auto& entry : resources_) {
            const auto& resource = entry.second;
            if (std::find(resource.dependencies.begin(), resource.dependencies.end(), id) !=
                resource.dependencies.end())
                return Fail(EBUSY, "read-only device has dependents");
        }
    } else if (Busy(id)) {
        return Fail(EBUSY, "device already in use");
    }
    std::string path = MountPath(id);
    if (mkdir(path.c_str(), 0700) && errno != EEXIST)
        return Fail(errno, "create staging directory");
    struct stat st {};
    if (lstat(path.c_str(), &st) || !S_ISDIR(st.st_mode))
        return Fail(EINVAL, "invalid staging directory");
    unsigned long flags = MS_NOSUID | MS_NODEV | MS_NOEXEC | (ro ? MS_RDONLY : 0);
    if (resolvedType == "ntfs") {
        std::string ntfsOpts = ro ? "context=u:object_r:avium_blockd_content_file:s0" : "";
        const void* ntfsData = ntfsOpts.empty() ? nullptr : ntfsOpts.c_str();
        if (mount(r->path.c_str(), path.c_str(), "ntfs3", flags, ntfsData) != 0) {
            std::vector<std::string> fuseArgs = {
                "/system/bin/mount.ntfs",
                "-o",
                ro ? "ro,nosuid,nodev,noexec" : "nosuid,nodev,noexec",
                r->path,
                path,
            };
            int32_t fuseExit = 0;
            auto fuseStatus = RunSpawnedUtility(std::move(fuseArgs), 30s,
                                                "mount.ntfs timed out", &fuseExit);
            if (!fuseStatus.isOk()) return fuseStatus;
            if (fuseExit != 0) return Fail(EIO, "mount ntfs filesystem via FUSE failed");
        }
    } else {
        std::string options;
        if (ro) {
            options = "context=u:object_r:avium_blockd_content_file:s0";
            // Read-only checks/mounts must not replay a journal onto protected origins.
            if (resolvedType == "ext4") options += ",noload";
            if (resolvedType == "f2fs") options += ",norecovery";
        }
        if (resolvedType == "vfat") {
            if (!options.empty()) options += ",";
            options += "utf8";
        }
        const void* mountData = options.empty() ? nullptr : options.c_str();
        if (mount(r->path.c_str(), path.c_str(), resolvedType.c_str(), flags, mountData))
            return Fail(errno, "mount filesystem");
    }
    r->mountPath = path;
    *out = path;
    return Status::ok();
}

Status BlockService::unmountFilesystem(const std::string& id) {
    LOCK_CALL();
    auto it = resources_.find(id);
    if (it == resources_.end() || it->second.mountPath.empty()) return Invalid();
    if (HasPendingBinds(id)) return Fail(EBUSY, "bind operation in progress");
    if (umount2(it->second.mountPath.c_str(), 0)) return Fail(errno, "unmount staging filesystem");
    rmdir(it->second.mountPath.c_str());
    it->second.mountPath.clear();
    return Status::ok();
}

Status BlockService::bindMountToProcess(const std::string& id, const std::string& relative,
                                        int32_t pid, int64_t start, const std::string& target) {
    // Do not hold the resource mutex across another service's synchronous call.
    unique_fd source;
    {
        LOCK_CALL();
        auto it = resources_.find(id);
        if (it == resources_.end() || it->second.mountPath.empty() || relative.size() > 4096 ||
            (!relative.empty() && relative[0] == '/'))
            return Invalid();
        for (const auto& part : android::base::Split(relative, "/"))
            if (part == "..") return Invalid();
        char resolved[PATH_MAX];
        std::string path = it->second.mountPath + "/" + relative;
        if (!realpath(path.c_str(), resolved)) return Fail(errno, "resolve staged source");
        std::string canonical(resolved);
        if (canonical != it->second.mountPath &&
            canonical.compare(0, it->second.mountPath.size() + 1, it->second.mountPath + "/") != 0)
            return Invalid();
        source.reset(open(canonical.c_str(), O_PATH | O_NOFOLLOW | O_CLOEXEC));
        if (!source.ok()) return Fail(errno, "open bind source");
        ++pending_binds_[id];
    }
    auto service = MountService();
    auto status =
        service ? service->bindMountFromFd(
                      pid, start, android::os::ParcelFileDescriptor(std::move(source)), target)
                : Fail(ENODEV, "avium.mountns unavailable");
    {
        std::lock_guard<std::mutex> lock(mutex_);
        auto it = pending_binds_.find(id);
        if (it != pending_binds_.end()) {
            if (--it->second == 0) pending_binds_.erase(it);
        }
    }
    return status;
}

Status BlockService::unmountFromProcess(int32_t pid, int64_t start, const std::string& target) {
    auto status = Caller();
    if (!status.isOk()) return status;
    auto service = MountService();
    if (!service) return Fail(ENODEV, "avium.mountns unavailable");
    return service->unmount(pid, start, target);
}

void BlockService::PopulateBlockDeviceInfoLocked(const std::string& blockName,
                                                 const std::map<std::string, std::string>& aliases,
                                                 BlockDeviceInfo* out) const {
    *out = {};
    out->name = blockName;
    out->devPath = "/dev/block/" + blockName;

    const std::string sysBase = "/sys/class/block/" + blockName;
    if (android::base::StartsWith(blockName, "dm-")) {
        out->kind = "dm";
        out->dmName = ReadTrimmedSysfs(sysBase + "/dm/name");
        out->dmUuid = ReadTrimmedSysfs(sysBase + "/dm/uuid");
        if (out->dmName.empty()) {
            if (auto dmName = DeviceMapper::Instance().GetDmDeviceNameByPath(out->devPath)) {
                out->dmName = *dmName;
            }
        }
    } else if (android::base::StartsWith(blockName, "loop")) {
        out->kind = "loop";
        out->backingFile = ReadTrimmedSysfs(sysBase + "/loop/backing_file");
    } else if (android::base::StartsWith(blockName, "zram")) {
        out->kind = "zram";
    } else if (android::base::StartsWith(blockName, "ram")) {
        out->kind = "ram";
    } else if (android::base::StartsWith(blockName, "ublkb")) {
        out->kind = "ublk";
    } else {
        struct stat partSt {};
        out->kind = (stat((sysBase + "/partition").c_str(), &partSt) == 0) ? "partition" : "disk";
    }

    auto aliasIt = aliases.find(blockName);
    if (aliasIt != aliases.end()) {
        out->byNameAlias = aliasIt->second;
    }

    out->sizeBytes = ReadSysfsBlockSizeBytes(blockName, out->devPath);
    bool ro = false;
    if (ReadSysfsBlockReadOnly(blockName, out->devPath, &ro)) {
        out->readOnly = ro;
    }
    out->slaves = ListDirNames(sysBase + "/slaves");
    out->holders = ListDirNames(sysBase + "/holders");

    // NEVER open raw block_device:blk_file; only probe superblock on dm-* / loop*.
    if (IsSafeOpenableBlockPath(out->devPath) && out->sizeBytes >= 4096) {
        out->fsType = DetectFsType(out->devPath);
    }

    out->isManaged = android::base::StartsWith(out->dmName, "avium-blockd-");
    if (!out->isManaged) {
        for (const auto& entry : resources_) {
            if (entry.second.path == out->devPath) {
                out->isManaged = true;
                break;
            }
        }
    }

    out->isDsu = android::base::EndsWith(out->dmName, "_gsi") ||
                 android::base::StartsWith(out->dmName, "dsu_") ||
                 android::base::StartsWith(out->dmName, "avium-blockd-dsu-") ||
                 out->dmUuid.find("dsu") != std::string::npos ||
                 out->dmUuid.find("gsi") != std::string::npos;
    if (!out->isDsu) {
        for (const auto& entry : dsu_states_) {
            if (entry.second.blockDevice == out->devPath ||
                entry.second.verityDevice == out->devPath) {
                out->isDsu = true;
                break;
            }
        }
    }
}

Status BlockService::listBlockDevices(std::vector<BlockDeviceInfo>* out) {
    auto permission = Caller();
    if (!permission.isOk()) return permission;
    std::lock_guard<std::mutex> lock(mutex_);
    out->clear();
    auto aliases = BuildBlockAliasMap();
    for (const auto& name : ListDirNames("/sys/class/block")) {
        if (!IsValidBlockName(name)) continue;
        BlockDeviceInfo info;
        PopulateBlockDeviceInfoLocked(name, aliases, &info);
        out->push_back(std::move(info));
    }
    return Status::ok();
}

Status BlockService::inspectBlockDevice(const std::string& nameOrPath, BlockDeviceInfo* out) {
    auto permission = Caller();
    if (!permission.isOk()) return permission;
    if (nameOrPath.empty() || nameOrPath.size() > PATH_MAX) return Invalid();
    std::lock_guard<std::mutex> lock(mutex_);

    std::string blockName;
    if (android::base::StartsWith(nameOrPath, "loop:") ||
        android::base::StartsWith(nameOrPath, "dm:")) {
        auto it = resources_.find(nameOrPath);
        if (it == resources_.end()) return Fail(ENOENT, "managed block resource not found");
        blockName = BasenameOf(it->second.path);
    } else if (nameOrPath[0] == '/') {
        std::string resolved = ResolveSymlinkChain(nameOrPath);
        blockName = BasenameOf(resolved);
    } else {
        if (IsValidBlockName(nameOrPath)) {
            struct stat st {};
            if (stat(("/sys/class/block/" + nameOrPath).c_str(), &st) == 0) {
                blockName = nameOrPath;
            }
        }
        if (blockName.empty()) {
            std::string dmPath;
            if (DeviceMapper::Instance().GetDmDevicePathByName(nameOrPath, &dmPath)) {
                blockName = BasenameOf(dmPath);
            }
        }
        if (blockName.empty() && IsValidBlockName(nameOrPath)) {
            std::string byName = "/dev/block/by-name/" + nameOrPath;
            std::string resolved = ResolveSymlinkChain(byName);
            if (resolved != byName) {
                blockName = BasenameOf(resolved);
            }
        }
    }

    if (!IsValidBlockName(blockName)) return Fail(ENOENT, "block device not found");
    struct stat sysSt {};
    if (stat(("/sys/class/block/" + blockName).c_str(), &sysSt) != 0) {
        return Fail(ENOENT, "block device not found");
    }

    auto aliases = BuildBlockAliasMap();
    PopulateBlockDeviceInfoLocked(blockName, aliases, out);
    return Status::ok();
}

Status BlockService::PopulateDmDeviceInfo(const std::string& dmName, DmDeviceInfo* out) const {
    auto& dm = DeviceMapper::Instance();
    if (dm.GetState(dmName) == android::dm::DmDeviceState::INVALID) {
        return Fail(ENOENT, "dm device not found");
    }

    *out = {};
    out->name = dmName;
    dm.GetDmDevicePathByName(dmName, &out->devPath);
    dm.GetDmDeviceUuidByName(dmName, &out->uuid);
    out->managed = android::base::StartsWith(dmName, "avium-blockd-");
    if (auto detailed = dm.GetDetailedInfo(dmName)) {
        out->readOnly = detailed->IsReadOnly();
        out->suspended = detailed->IsSuspended();
    }

    std::string blockName = BasenameOf(out->devPath);
    out->sizeBytes = ReadSysfsBlockSizeBytes(blockName, out->devPath);

    std::vector<DeviceMapper::TargetInfo> tableInfo;
    std::vector<DeviceMapper::TargetInfo> tableStatus;
    bool hasInfo = dm.GetTableInfo(dmName, &tableInfo);
    bool hasStatus = dm.GetTableStatus(dmName, &tableStatus);

    auto& source = hasInfo && !tableInfo.empty() ? tableInfo : tableStatus;
    uint64_t totalSectors = 0;

    for (size_t i = 0; i < source.size(); ++i) {
        auto& t = source[i];
        std::string type = DeviceMapper::GetTargetType(t.spec);
        org::avium::blockd::DmTargetInfo ti;
        ti.startSector = static_cast<int64_t>(t.spec.sector_start);
        ti.numSectors = static_cast<int64_t>(t.spec.length);
        ti.targetType = type;
        totalSectors += t.spec.length;

        if (type == "crypt" || type == "default-key") {
            std::string cipher = FirstToken(t.data);
            WipeString(&t.data);
            if (cipher.empty()) cipher = "unknown";
            ti.summary = type + " cipher=" + cipher + " (key redacted)";
        } else {
            if (type == "verity" && hasStatus) {
                for (const auto& st : tableStatus) {
                    if (st.spec.sector_start == t.spec.sector_start &&
                        DeviceMapper::GetTargetType(st.spec) == "verity") {
                        std::string vState = FirstToken(st.data);
                        if (!vState.empty()) out->verityState = vState;
                        break;
                    }
                }
            }
            ti.summary = t.data;
        }
        out->targets.push_back(std::move(ti));
    }

    // Defense-in-depth: wipe any crypt/default-key buffers in both vectors.
    for (auto& t : tableInfo) {
        std::string type = DeviceMapper::GetTargetType(t.spec);
        if (type == "crypt" || type == "default-key") WipeString(&t.data);
    }
    for (auto& t : tableStatus) {
        std::string type = DeviceMapper::GetTargetType(t.spec);
        if (type == "crypt" || type == "default-key") WipeString(&t.data);
    }

    if (out->sizeBytes == 0 && totalSectors <= static_cast<uint64_t>(INT64_MAX / 512)) {
        out->sizeBytes = static_cast<int64_t>(totalSectors * 512);
    }
    return Status::ok();
}

Status BlockService::listDmDevices(std::vector<DmDeviceInfo>* out) {
    auto permission = Caller();
    if (!permission.isOk()) return permission;
    std::lock_guard<std::mutex> lock(mutex_);
    out->clear();
    std::vector<DeviceMapper::DmBlockDevice> devices;
    if (!DeviceMapper::Instance().GetAvailableDevices(&devices)) {
        return Fail(EIO, "list device-mapper devices");
    }
    std::sort(devices.begin(), devices.end(),
              [](const DeviceMapper::DmBlockDevice& a, const DeviceMapper::DmBlockDevice& b) {
                  return a.name() < b.name();
              });
    for (const auto& dev : devices) {
        DmDeviceInfo info;
        if (PopulateDmDeviceInfo(dev.name(), &info).isOk()) {
            out->push_back(std::move(info));
        }
    }
    return Status::ok();
}

Status BlockService::inspectDmDevice(const std::string& dmName, DmDeviceInfo* out) {
    auto permission = Caller();
    if (!permission.isOk()) return permission;
    if (dmName.empty() || dmName.size() >= DM_NAME_LEN) return Invalid();
    std::lock_guard<std::mutex> lock(mutex_);
    return PopulateDmDeviceInfo(dmName, out);
}

Status BlockService::ResolveInspectablePathLocked(const std::string& deviceOrId, bool allowImage,
                                                  std::string* outPath, std::string* outManagedId) {
    outPath->clear();
    outManagedId->clear();
    if (deviceOrId.empty() || deviceOrId.size() > PATH_MAX) return Invalid();

    if (android::base::StartsWith(deviceOrId, "image:")) {
        if (!allowImage) return Invalid();
        auto it = resources_.find(deviceOrId);
        if (it == resources_.end()) return Fail(ENOENT, "image resource not found");
        auto identIt = identities_.find(deviceOrId);
        if (identIt == identities_.end() || Identity(it->second) != identIt->second)
            return Fail(ESTALE, "image identity changed");
        *outPath = it->second.path;
        *outManagedId = deviceOrId;
        return Status::ok();
    }

    if (android::base::StartsWith(deviceOrId, "loop:") ||
        android::base::StartsWith(deviceOrId, "dm:")) {
        auto* r = Device(deviceOrId);
        if (!r) return Fail(ENOENT, "block resource not found");
        *outPath = r->path;
        *outManagedId = deviceOrId;
        return Status::ok();
    }

    std::string resolved;
    if (deviceOrId[0] == '/') {
        resolved = ResolveSymlinkChain(deviceOrId);
    } else {
        std::string dmPath;
        if (DeviceMapper::Instance().GetDmDevicePathByName(deviceOrId, &dmPath)) {
            resolved = dmPath;
        } else if (IsValidBlockName(deviceOrId)) {
            resolved = "/dev/block/" + deviceOrId;
        }
    }

    if (!IsSafeOpenableBlockPath(resolved)) {
        return Fail(EACCES, "only dm/loop devices or managed images may be inspected");
    }

    *outPath = resolved;
    for (const auto& entry : resources_) {
        if (entry.second.path == resolved) {
            *outManagedId = entry.first;
            break;
        }
    }
    return Status::ok();
}

Status BlockService::inspectAvbHashtree(const std::string& deviceOrId, AvbVerityInfo* out) {
    auto permission = Caller();
    if (!permission.isOk()) return permission;
    std::lock_guard<std::mutex> lock(mutex_);

    std::string path;
    std::string managedId;
    auto resolveStatus = ResolveInspectablePathLocked(deviceOrId, true, &path, &managedId);
    if (!resolveStatus.isOk()) return resolveStatus;

    ParsedAvbHashtree parsed;
    if (!ParseAvbHashtree(path, &parsed)) {
        return Fail(errno ? errno : EIO,
                    parsed.info.message.empty() ? "AVB inspection failed"
                                                : parsed.info.message.c_str());
    }
    *out = std::move(parsed.info);
    return Status::ok();
}

Status BlockService::CreateVerityFromAvbLocked(const std::string& name, const std::string& devPath,
                                               const std::string& managedId,
                                               const std::string& verityMode, std::string* outId) {
    if (resources_.size() >= 1024 || !avium::utils::IsValidResourceName(name) ||
        resources_.count("dm:" + name))
        return Invalid();

    std::string dmMode;
    if (verityMode.empty() || verityMode == "eio") {
        dmMode.clear();
    } else if (verityMode == "ignore_corruption" || verityMode == "restart_on_corruption" ||
               verityMode == "panic_on_corruption") {
        dmMode = verityMode;
    } else {
        return Invalid();
    }

    if (!IsSafeOpenableBlockPath(devPath)) return Invalid();

    if (!managedId.empty()) {
        auto* r = Device(managedId);
        if (!r || !r->readOnly) return Invalid();
        if (IsBusyForLinear(managedId, true)) return Fail(EBUSY, "verity source busy");
    } else {
        struct stat st {};
        if (stat(devPath.c_str(), &st) != 0 || !S_ISBLK(st.st_mode))
            return Fail(ENOENT, "verity source device not found");
        if (avium::utils::IsBlockDeviceMounted(st.st_rdev))
            return Fail(EBUSY, "verity source device is mounted");
    }

    ParsedAvbHashtree parsed;
    if (!ParseAvbHashtree(devPath, &parsed)) {
        return Fail(errno ? errno : EIO,
                    parsed.info.message.empty() ? "read AVB metadata failed"
                                                : parsed.info.message.c_str());
    }
    const auto& avb = parsed.info;
    if (!avb.hasAvbFooter || !avb.hasHashtree) {
        return Fail(ENOENT, avb.message.empty() ? "no AVB hashtree found" : avb.message.c_str());
    }

    if (parsed.dmVerityVersion > 1 || !IsPowerOfTwoBlockSize(avb.dataBlockSize) ||
        !IsPowerOfTwoBlockSize(avb.hashBlockSize) || avb.imageSize <= 0 ||
        (avb.imageSize % avb.dataBlockSize) != 0 || (avb.imageSize % 512) != 0 ||
        avb.treeOffset < avb.imageSize || (avb.treeOffset % avb.hashBlockSize) != 0 ||
        avb.treeSize <= 0 ||
        static_cast<uint64_t>(avb.treeOffset) > parsed.deviceSize ||
        static_cast<uint64_t>(avb.treeSize) >
            parsed.deviceSize - static_cast<uint64_t>(avb.treeOffset) ||
        !IsValidHashAlgorithm(avb.hashAlgorithm) || avb.rootDigest.empty() ||
        !avium::utils::IsHexString(avb.rootDigest) || !avium::utils::IsHexString(avb.salt)) {
        return Fail(EINVAL, "invalid AVB hashtree parameters");
    }

    const uint64_t numDataBlocks = static_cast<uint64_t>(avb.imageSize / avb.dataBlockSize);
    const uint64_t hashStartBlock = static_cast<uint64_t>(avb.treeOffset / avb.hashBlockSize);
    if (numDataBlocks == 0 || numDataBlocks > UINT32_MAX || hashStartBlock > UINT32_MAX) {
        return Fail(EINVAL, "AVB block counts out of range");
    }

    auto target = std::make_unique<android::dm::DmTargetVerity>(
        0, static_cast<uint64_t>(avb.imageSize / 512), parsed.dmVerityVersion, devPath, devPath,
        static_cast<uint32_t>(avb.dataBlockSize), static_cast<uint32_t>(avb.hashBlockSize),
        static_cast<uint32_t>(numDataBlocks), static_cast<uint32_t>(hashStartBlock),
        avb.hashAlgorithm, avb.rootDigest, avb.salt.empty() ? "-" : avb.salt);

    if (avb.fecSize > 0 && avb.fecNumRoots > 0) {
        if (avb.fecOffset < avb.imageSize || (avb.fecOffset % avb.dataBlockSize) != 0 ||
            static_cast<uint64_t>(avb.fecOffset) > parsed.deviceSize ||
            static_cast<uint64_t>(avb.fecSize) >
                parsed.deviceSize - static_cast<uint64_t>(avb.fecOffset) ||
            avb.fecNumRoots < 2 || avb.fecNumRoots > 24) {
            return Fail(EINVAL, "invalid AVB FEC parameters");
        }
        const uint64_t fecBlocks = static_cast<uint64_t>(avb.fecOffset / avb.dataBlockSize);
        if (fecBlocks > UINT32_MAX) return Fail(EINVAL, "AVB FEC offset out of range");
        target->UseFec(devPath, static_cast<uint32_t>(avb.fecNumRoots),
                       static_cast<uint32_t>(fecBlocks), static_cast<uint32_t>(fecBlocks));
    }

    if (!dmMode.empty()) {
        target->SetVerityMode(dmMode);
    }
    target->IgnoreZeroBlocks();
    if (parsed.flags & 0x2u /* AVB_HASHTREE_DESCRIPTOR_FLAGS_CHECK_AT_MOST_ONCE */) {
        target->CheckAtMostOnce();
    }

    DmTable table;
    table.set_readonly(true);
    if (!target->Valid() || !table.AddTarget(std::move(target))) {
        return Invalid();
    }

    std::vector<std::string> deps;
    if (!managedId.empty()) deps.push_back(managedId);
    return CreateMapping(name, "verity", deps, std::move(table), outId);
}

Status BlockService::createVerityFromAvb(const std::string& name, const std::string& deviceOrId,
                                         const std::string& verityMode, std::string* out) {
    LOCK_CALL();
    std::string devPath;
    std::string managedId;
    auto resolveStatus = ResolveInspectablePathLocked(deviceOrId, false, &devPath, &managedId);
    if (!resolveStatus.isOk()) return resolveStatus;
    return CreateVerityFromAvbLocked(name, devPath, managedId, verityMode, out);
}

Status BlockService::isDsuServiceAvailable(bool* out) {
    auto permission = Caller();
    if (!permission.isOk()) return permission;
    *out = (GsiService() != nullptr);
    return Status::ok();
}

Status BlockService::listDsuSlots(std::vector<DsuSlotInfo>* out) {
    auto permission = Caller();
    if (!permission.isOk()) return permission;
    out->clear();

    auto gsi = GsiService();
    if (!gsi) return Fail(ENODEV, "gsiservice unavailable");

    bool installed = false;
    bool running = false;
    bool enabled = false;
    std::string activeSlot;
    std::vector<std::string> slots;

    if (!gsi->isGsiInstalled(&installed).isOk() || !gsi->isGsiRunning(&running).isOk() ||
        !gsi->isGsiEnabled(&enabled).isOk() || !gsi->getActiveDsuSlot(&activeSlot).isOk() ||
        !gsi->getInstalledDsuSlots(&slots).isOk()) {
        return Fail(EIO, "query gsiservice failed");
    }

    if (!installed && slots.empty()) return Status::ok();
    if (slots.empty() && !activeSlot.empty()) slots.push_back(activeSlot);

    for (const auto& slot : slots) {
        DsuSlotInfo slotInfo;
        slotInfo.slot = slot;
        slotInfo.active = (slot == activeSlot);
        slotInfo.running = (running && slot == activeSlot);
        slotInfo.enabled = (enabled && slot == activeSlot);
        slotInfo.userdataExternalMounted = false;
        {
            std::lock_guard<std::mutex> lock(mutex_);
            auto extIt = dsu_external_states_.find(slot);
            if (extIt != dsu_external_states_.end()) {
                slotInfo.userdataExternalMounted = true;
                slotInfo.userdataExternalVolId = extIt->second.volId;
                slotInfo.userdataExternalUuid = extIt->second.uuid;
                slotInfo.userdataExternalPath = extIt->second.externalPath;
            }
        }

        android::sp<android::gsi::IImageService> imageService;
        if (gsi->openImageService("dsu/" + slot, &imageService).isOk() && imageService) {
            std::vector<std::string> images;
            if (imageService->getAllBackingImages(&images).isOk()) {
                std::sort(images.begin(), images.end());
                for (const auto& partName : images) {
                    DsuPartitionInfo p;
                    p.slot = slot;
                    p.name = partName;
                    p.mapped = false;
                    p.sizeBytes = 0;
                    p.readOnly = true;
                    p.hasAvbHashtree = false;
                    p.inUseByRunningDsu = false;

                    bool mapped = false;
                    if (imageService->isImageMapped(partName, &mapped).isOk() && mapped) {
                        p.mapped = true;
                        std::string devPath;
                        if (imageService->getMappedImageDevice(partName, &devPath).isOk()) {
                            p.blockDevice = devPath;
                        }
                    }

                    DsuState tracked;
                    bool hasTracked = false;
                    {
                        std::lock_guard<std::mutex> lock(mutex_);
                        auto it = dsu_states_.find({slot, partName});
                        if (it != dsu_states_.end()) {
                            tracked = it->second;
                            hasTracked = true;
                            if (!tracked.verityId.empty() && Device(tracked.verityId)) {
                                p.verityDevice = tracked.verityDevice;
                            }
                            p.mountPath = tracked.mountPath;
                            p.fsType = tracked.fsType;
                            p.readOnly = tracked.readOnly;
                        }
                    }

                    if (p.mapped && IsSafeOpenableBlockPath(p.blockDevice)) {
                        std::string blockName = BasenameOf(p.blockDevice);
                        p.sizeBytes = ReadSysfsBlockSizeBytes(blockName, p.blockDevice);
                        bool ro = false;
                        if (ReadSysfsBlockReadOnly(blockName, p.blockDevice, &ro)) {
                            p.readOnly = ro;
                        }
                        ParsedAvbHashtree parsed;
                        if (ParseAvbHashtree(p.blockDevice, &parsed)) {
                            p.hasAvbHashtree = parsed.info.hasHashtree;
                        }
                        if (p.fsType.empty()) {
                            std::string probe =
                                !p.verityDevice.empty() ? p.verityDevice : p.blockDevice;
                            p.fsType = DetectFsType(probe);
                        }
                    }

                    p.inUseByRunningDsu =
                        slotInfo.running && p.mapped && (!hasTracked || !tracked.mappedByUs);
                    slotInfo.partitions.push_back(std::move(p));
                }
            }
        }
        out->push_back(std::move(slotInfo));
    }
    return Status::ok();
}

Status BlockService::mapDsuPartition(const std::string& slot, const std::string& partitionName,
                                     bool enableVerity, bool readOnly, DsuPartitionInfo* out) {
    auto permission = Caller();
    if (!permission.isOk()) return permission;
    if (!IsValidDsuToken(slot) || !IsValidDsuToken(partitionName)) return Invalid();
    if (enableVerity && !readOnly) return Invalid();

    auto gsi = GsiService();
    if (!gsi) return Fail(ENODEV, "gsiservice unavailable");

    bool running = false;
    std::string activeSlot;
    if (!gsi->isGsiRunning(&running).isOk() || !gsi->getActiveDsuSlot(&activeSlot).isOk()) {
        return Fail(EIO, "query gsiservice failed");
    }
    const bool slotRunning = running && (slot == activeSlot);
    if (slotRunning && !readOnly) {
        return Fail(EBUSY, "cannot map running DSU partition read-write");
    }

    android::sp<android::gsi::IImageService> imageService;
    if (!gsi->openImageService("dsu/" + slot, &imageService).isOk() || !imageService) {
        return Fail(ENOENT, "DSU slot unavailable");
    }

    bool exists = false;
    if (!imageService->backingImageExists(partitionName, &exists).isOk() || !exists) {
        return Fail(ENOENT, "DSU partition not found");
    }

    bool alreadyMapped = false;
    if (!imageService->isImageMapped(partitionName, &alreadyMapped).isOk()) {
        return Fail(EIO, "query DSU partition map state failed");
    }

    std::string blockDevice;
    bool newlyMapped = false;
    if (alreadyMapped) {
        if (!imageService->getMappedImageDevice(partitionName, &blockDevice).isOk() ||
            blockDevice.empty()) {
            return Fail(EIO, "resolve mapped DSU block device failed");
        }
    } else {
        android::gsi::MappedImage mapped;
        if (!imageService->mapImageDevice(partitionName, kGsiMapTimeoutMs, &mapped).isOk() ||
            mapped.path.empty()) {
            return Fail(EIO, "map DSU partition failed");
        }
        blockDevice = mapped.path;
        newlyMapped = true;
    }

    if (!IsSafeOpenableBlockPath(blockDevice)) {
        if (newlyMapped) imageService->unmapImageDevice(partitionName);
        return Fail(EIO, "unexpected DSU block device path");
    }

    bool devRo = readOnly;
    std::string blockName = BasenameOf(blockDevice);
    ReadSysfsBlockReadOnly(blockName, blockDevice, &devRo);
    if (!readOnly && devRo) {
        if (newlyMapped) imageService->unmapImageDevice(partitionName);
        return Fail(EROFS, "DSU partition backing device is read-only");
    }

    ParsedAvbHashtree parsed;
    bool hasAvbHashtree = ParseAvbHashtree(blockDevice, &parsed) && parsed.info.hasHashtree;

    std::string verityId;
    std::string verityDevice;
    if (enableVerity && hasAvbHashtree) {
        std::lock_guard<std::mutex> lock(mutex_);
        if (!healthy_) {
            if (newlyMapped) imageService->unmapImageDevice(partitionName);
            return Fail(EIO, "state persistence failed; restart and reconcile");
        }
        std::string verityName = DsuVerityName(slot, partitionName);
        std::string candidateId = "dm:" + verityName;
        if (auto* existing = Device(candidateId)) {
            verityId = candidateId;
            verityDevice = existing->path;
        } else {
            auto st = CreateVerityFromAvbLocked(verityName, blockDevice, "", "eio", &verityId);
            if (!st.isOk()) {
                if (newlyMapped) imageService->unmapImageDevice(partitionName);
                return st;
            }
            auto it = resources_.find(verityId);
            if (it != resources_.end()) verityDevice = it->second.path;
        }
    }

    std::string probeDev = !verityDevice.empty() ? verityDevice : blockDevice;
    std::string fsType = DetectFsType(probeDev);
    int64_t sizeBytes = ReadSysfsBlockSizeBytes(blockName, blockDevice);

    DsuState state;
    {
        std::lock_guard<std::mutex> lock(mutex_);
        auto& ref = dsu_states_[{slot, partitionName}];
        ref.blockDevice = blockDevice;
        if (!verityId.empty()) {
            ref.verityId = verityId;
            ref.verityDevice = verityDevice;
        }
        if (!fsType.empty()) ref.fsType = fsType;
        ref.readOnly = readOnly || devRo || !verityDevice.empty();
        if (newlyMapped) ref.mappedByUs = true;
        state = ref;
    }

    *out = {};
    out->slot = slot;
    out->name = partitionName;
    out->mapped = true;
    out->blockDevice = state.blockDevice;
    out->verityDevice = state.verityDevice;
    out->mountPath = state.mountPath;
    out->fsType = state.fsType;
    out->sizeBytes = sizeBytes;
    out->readOnly = state.readOnly;
    out->hasAvbHashtree = hasAvbHashtree;
    out->inUseByRunningDsu = slotRunning && !state.mappedByUs;
    return Status::ok();
}

Status BlockService::unmapDsuPartition(const std::string& slot, const std::string& partitionName) {
    auto permission = Caller();
    if (!permission.isOk()) return permission;
    if (!IsValidDsuToken(slot) || !IsValidDsuToken(partitionName)) return Invalid();

    auto gsi = GsiService();
    if (!gsi) return Fail(ENODEV, "gsiservice unavailable");

    bool running = false;
    std::string activeSlot;
    if (!gsi->isGsiRunning(&running).isOk() || !gsi->getActiveDsuSlot(&activeSlot).isOk()) {
        return Fail(EIO, "query gsiservice failed");
    }
    const bool slotRunning = running && (slot == activeSlot);

    android::sp<android::gsi::IImageService> imageService;
    if (!gsi->openImageService("dsu/" + slot, &imageService).isOk() || !imageService) {
        return Fail(ENOENT, "DSU slot unavailable");
    }

    bool mappedInGsi = false;
    if (!imageService->isImageMapped(partitionName, &mappedInGsi).isOk()) {
        return Fail(EIO, "query DSU partition map state failed");
    }

    {
        std::lock_guard<std::mutex> lock(mutex_);
        if (!healthy_) return Fail(EIO, "state persistence failed; restart and reconcile");
        if (HasPendingBinds(DsuBindKey(slot, partitionName))) {
            return Fail(EBUSY, "bind operation in progress");
        }
        if (partitionName == "userdata_gsi" &&
            (dsu_external_states_.count(slot) || dsu_external_busy_.count(slot))) {
            return Fail(EBUSY, "DSU userdata is mounted as external storage; unmount first");
        }
        auto it = dsu_states_.find({slot, partitionName});
        const bool mappedByUs = (it != dsu_states_.end() && it->second.mappedByUs);

        // NEVER unmap any partition belonging to the live running DSU!
        if (slotRunning && mappedInGsi && !mappedByUs) {
            return Fail(EBUSY, "cannot unmap partition in use by running DSU");
        }

        // Step 1: unmount staging mount if present.
        if (it != dsu_states_.end() && !it->second.mountPath.empty()) {
            if (umount2(it->second.mountPath.c_str(), 0) != 0) {
                return Fail(errno, "unmount DSU staging filesystem");
            }
            rmdir(it->second.mountPath.c_str());
            it->second.mountPath.clear();
        }

        // Step 2: tear down managed dm-verity wrapper if present.
        if (it != dsu_states_.end() && !it->second.verityId.empty()) {
            const std::string verityId = it->second.verityId;
            if (Device(verityId)) {
                if (Busy(verityId)) return Fail(EBUSY, "DSU verity wrapper still busy");
                if (!DeviceMapper::Instance().DeleteDevice(DmName(verityId))) {
                    return Fail(EBUSY, "remove DSU verity wrapper");
                }
                resources_.erase(verityId);
                identities_.erase(verityId);
                if (!Save()) {
                    healthy_ = false;
                    return Fail(EIO, "save DSU verity removal");
                }
            }
            it->second.verityId.clear();
            it->second.verityDevice.clear();
        }

        if (it != dsu_states_.end()) {
            dsu_states_.erase(it);
        }
    }

    // Step 3: unmap backing image via gsid (only if currently mapped).
    if (mappedInGsi) {
        if (!imageService->unmapImageDevice(partitionName).isOk()) {
            return Fail(EBUSY, "gsid failed to unmap DSU partition");
        }
    }
    return Status::ok();
}

Status BlockService::mountDsuPartition(const std::string& slot, const std::string& partitionName,
                                       const std::string& fsType, bool readOnly, std::string* out) {
    auto permission = Caller();
    if (!permission.isOk()) return permission;
    if (!IsValidDsuToken(slot) || !IsValidDsuToken(partitionName)) return Invalid();

    auto gsi = GsiService();
    if (!gsi) return Fail(ENODEV, "gsiservice unavailable");

    bool running = false;
    std::string activeSlot;
    if (!gsi->isGsiRunning(&running).isOk() || !gsi->getActiveDsuSlot(&activeSlot).isOk()) {
        return Fail(EIO, "query gsiservice failed");
    }
    const bool slotRunning = running && (slot == activeSlot);
    if (slotRunning && !readOnly) {
        return Fail(EBUSY, "refusing read-write mount of running DSU partition");
    }

    // Discover current mapped device from gsid if not already tracked in memory.
    std::string gsiDevPath;
    {
        android::sp<android::gsi::IImageService> imageService;
        if (gsi->openImageService("dsu/" + slot, &imageService).isOk() && imageService) {
            bool mapped = false;
            if (imageService->isImageMapped(partitionName, &mapped).isOk() && mapped) {
                imageService->getMappedImageDevice(partitionName, &gsiDevPath);
            }
        }
    }

    std::lock_guard<std::mutex> lock(mutex_);
    if (!healthy_) return Fail(EIO, "state persistence failed; restart and reconcile");

    if (partitionName == "userdata_gsi" &&
        (dsu_external_states_.count(slot) || dsu_external_busy_.count(slot))) {
        return Fail(EBUSY, "DSU userdata is mounted as external storage");
    }
    auto stateIt = dsu_states_.find({slot, partitionName});
    std::string verityDevice;
    std::string blockDevice = gsiDevPath;
    if (stateIt != dsu_states_.end()) {
        if (!stateIt->second.mountPath.empty()) {
            return Fail(EBUSY, "DSU partition already mounted");
        }
        if (blockDevice.empty()) blockDevice = stateIt->second.blockDevice;
        if (!stateIt->second.verityId.empty() && Device(stateIt->second.verityId)) {
            verityDevice = stateIt->second.verityDevice;
        }
    }

    std::string targetDev = !verityDevice.empty() ? verityDevice : blockDevice;
    if (targetDev.empty() || !IsSafeOpenableBlockPath(targetDev)) {
        return Fail(ENOENT, "DSU partition is not mapped");
    }

    bool devRo = false;
    ReadSysfsBlockReadOnly(BasenameOf(targetDev), targetDev, &devRo);
    if (!readOnly && (devRo || !verityDevice.empty())) {
        return Invalid();
    }

    std::string resolvedFs = fsType.empty() ? DetectFsType(targetDev) : fsType;
    if (resolvedFs != "ext4" && resolvedFs != "f2fs" && resolvedFs != "erofs") {
        return Fail(EINVAL, "unsupported or undetected DSU filesystem type");
    }
    if (!readOnly && resolvedFs == "erofs") return Invalid();

    std::string path = DsuMountPath(slot, partitionName);
    if (mkdir(path.c_str(), 0700) && errno != EEXIST)
        return Fail(errno, "create DSU staging directory");
    struct stat st {};
    if (lstat(path.c_str(), &st) || !S_ISDIR(st.st_mode))
        return Fail(EINVAL, "invalid DSU staging directory");

    unsigned long flags = MS_NOSUID | MS_NODEV | MS_NOEXEC | (readOnly ? MS_RDONLY : 0);
    std::string options;
    if (readOnly) {
        options = "context=u:object_r:avium_blockd_content_file:s0";
        if (resolvedFs == "ext4") options += ",noload";
        if (resolvedFs == "f2fs") options += ",norecovery";
    }
    const void* mountData = options.empty() ? nullptr : options.c_str();
    if (mount(targetDev.c_str(), path.c_str(), resolvedFs.c_str(), flags, mountData)) {
        return Fail(errno, "mount DSU filesystem");
    }

    auto& state = dsu_states_[{slot, partitionName}];
    state.blockDevice = blockDevice;
    state.mountPath = path;
    state.fsType = resolvedFs;
    state.readOnly = readOnly;
    *out = path;
    return Status::ok();
}

Status BlockService::unmountDsuPartition(const std::string& slot,
                                         const std::string& partitionName) {
    LOCK_CALL();
    if (!IsValidDsuToken(slot) || !IsValidDsuToken(partitionName)) return Invalid();
    auto it = dsu_states_.find({slot, partitionName});
    if (it == dsu_states_.end() || it->second.mountPath.empty()) return Invalid();
    if (HasPendingBinds(DsuBindKey(slot, partitionName)))
        return Fail(EBUSY, "bind operation in progress");
    if (umount2(it->second.mountPath.c_str(), 0))
        return Fail(errno, "unmount DSU staging filesystem");
    rmdir(it->second.mountPath.c_str());
    it->second.mountPath.clear();
    return Status::ok();
}

Status BlockService::bindDsuToProcess(const std::string& slot, const std::string& partitionName,
                                      const std::string& relative, int32_t pid, int64_t start,
                                      const std::string& target) {
    const std::string bindKey = DsuBindKey(slot, partitionName);
    unique_fd source;
    {
        LOCK_CALL();
        if (!IsValidDsuToken(slot) || !IsValidDsuToken(partitionName)) return Invalid();
        auto it = dsu_states_.find({slot, partitionName});
        if (it == dsu_states_.end() || it->second.mountPath.empty() || relative.size() > 4096 ||
            (!relative.empty() && relative[0] == '/'))
            return Invalid();
        for (const auto& part : android::base::Split(relative, "/"))
            if (part == "..") return Invalid();
        char resolved[PATH_MAX];
        std::string path = it->second.mountPath + "/" + relative;
        if (!realpath(path.c_str(), resolved)) return Fail(errno, "resolve staged DSU source");
        std::string canonical(resolved);
        if (canonical != it->second.mountPath &&
            canonical.compare(0, it->second.mountPath.size() + 1, it->second.mountPath + "/") != 0)
            return Invalid();
        source.reset(open(canonical.c_str(), O_PATH | O_NOFOLLOW | O_CLOEXEC));
        if (!source.ok()) return Fail(errno, "open DSU bind source");
        ++pending_binds_[bindKey];
    }
    auto service = MountService();
    auto status =
        service ? service->bindMountFromFd(
                      pid, start, android::os::ParcelFileDescriptor(std::move(source)), target)
                : Fail(ENODEV, "avium.mountns unavailable");
    {
        std::lock_guard<std::mutex> lock(mutex_);
        auto it = pending_binds_.find(bindKey);
        if (it != pending_binds_.end()) {
            if (--it->second == 0) pending_binds_.erase(it);
        }
    }
    return status;
}

Status BlockService::mountDsuUserdataAsExternal(const std::string& slot, int32_t userId,
                                                const std::string& secret, bool readOnly,
                                                std::string* out) {
    struct SecretWiper {
        std::string value;
        ~SecretWiper() { WipeString(&value); }
    } secretHolder{secret};

    auto permission = Caller();
    if (!permission.isOk()) return permission;
    if (!IsValidDsuToken(slot) || userId < 0) return Invalid();

    auto gsi = GsiService();
    if (!gsi) return Fail(ENODEV, "gsiservice unavailable");

    bool running = false;
    std::string activeSlot;
    if (!gsi->isGsiRunning(&running).isOk() || !gsi->getActiveDsuSlot(&activeSlot).isOk()) {
        return Fail(EIO, "query gsiservice failed");
    }
    if (running && slot == activeSlot) {
        return Fail(EBUSY, "refusing to mount userdata of currently running DSU");
    }

    {
        std::lock_guard<std::mutex> lock(mutex_);
        if (!healthy_) return Fail(EIO, "state persistence failed; restart and reconcile");
        if (dsu_external_states_.count(slot)) {
            return Fail(EBUSY, "DSU userdata is already mounted as external storage");
        }
        if (dsu_external_busy_.count(slot)) {
            return Fail(EBUSY, "DSU userdata external operation already in progress");
        }
        auto partIt = dsu_states_.find({slot, "userdata_gsi"});
        if (partIt != dsu_states_.end() && !partIt->second.mountPath.empty()) {
            return Fail(EBUSY, "DSU userdata_gsi already has a staging mount");
        }
        dsu_external_busy_.insert(slot);
    }

    struct BusyGuard {
        BlockService* self;
        std::string slot;
        ~BusyGuard() {
            std::lock_guard<std::mutex> lock(self->mutex_);
            self->dsu_external_busy_.erase(slot);
        }
    } busyGuard{this, slot};

    android::sp<android::gsi::IImageService> imageService;
    if (!gsi->openImageService("dsu/" + slot, &imageService).isOk() || !imageService) {
        return Fail(ENOENT, "DSU slot unavailable");
    }

    DsuExternalState state;
    state.userId = userId;
    state.readOnly = readOnly;

    bool alreadyMapped = false;
    if (!imageService->isImageMapped("userdata_gsi", &alreadyMapped).isOk()) {
        return Fail(EIO, "query DSU userdata_gsi map state failed");
    }
    if (alreadyMapped) {
        if (!imageService->getMappedImageDevice("userdata_gsi", &state.gsiBlockDevice).isOk() ||
            state.gsiBlockDevice.empty()) {
            return Fail(EIO, "query mapped DSU userdata_gsi device failed");
        }
        state.mappedByUs = false;
    } else {
        android::gsi::MappedImage mapped;
        if (!imageService->mapImageDevice("userdata_gsi", kGsiMapTimeoutMs, &mapped).isOk() ||
            mapped.path.empty()) {
            return Fail(EIO, "map DSU userdata_gsi failed");
        }
        state.gsiBlockDevice = mapped.path;
        state.mappedByUs = true;
    }

    auto rollback = [&]() {
        if (!state.volId.empty()) {
            if (auto vold = VoldService()) {
                vold->destroyStubVolume(state.volId);
            }
            state.volId.clear();
        }
        for (auto it = state.bindMounts.rbegin(); it != state.bindMounts.rend(); ++it) {
            umount2(it->c_str(), MNT_DETACH);
            rmdir(it->c_str());
        }
        state.bindMounts.clear();
        if (!state.stagingMountPath.empty()) {
            EvictDsuFbeKeys(state.stagingMountPath, state.installedKeys);
            state.installedKeys.clear();
            if (umount2(state.stagingMountPath.c_str(), 0) != 0) {
                umount2(state.stagingMountPath.c_str(), MNT_DETACH);
            }
            rmdir(state.stagingMountPath.c_str());
            state.stagingMountPath.clear();
        }
        if (!state.dmCryptName.empty()) {
            TeardownDsuMetadataCrypt(state.dmCryptName);
            state.dmCryptName.clear();
            state.dmCryptDevice.clear();
        }
        if (state.mappedByUs) {
            imageService->unmapImageDevice("userdata_gsi");
            state.mappedByUs = false;
        }
    };

    if (!IsSafeOpenableBlockPath(state.gsiBlockDevice)) {
        rollback();
        return Fail(EIO, "unexpected DSU userdata_gsi block device path");
    }

    bool devRo = false;
    ReadSysfsBlockReadOnly(BasenameOf(state.gsiBlockDevice), state.gsiBlockDevice, &devRo);
    if (!readOnly && devRo) {
        rollback();
        return Fail(EROFS, "DSU userdata_gsi backing device is read-only");
    }

    // 1. Metadata encryption (dm-default-key) setup if encrypted.
    DsuMetadataCryptResult metaCrypt;
    std::string metaErr;
    if (!SetupDsuMetadataCrypt(slot, state.gsiBlockDevice, &metaCrypt, &metaErr)) {
        rollback();
        return Fail(EIO, metaErr.c_str());
    }
    state.dmCryptName = metaCrypt.dmName;
    state.dmCryptDevice = metaCrypt.cryptoBlkDev;

    // 2. Auto-detect filesystem (f2fs or ext4) and mount onto private staging dir.
    const std::string fsType = DetectFsType(metaCrypt.cryptoBlkDev);
    if (fsType != "f2fs" && fsType != "ext4") {
        rollback();
        return Fail(EINVAL, "unsupported or undetected DSU userdata filesystem type");
    }
    state.fsType = fsType;

    const std::string stagingPath = DsuExternalStagingPath(slot);
    if (mkdir(stagingPath.c_str(), 0700) != 0 && errno != EEXIST) {
        const int err = errno;
        rollback();
        return Fail(err, "create DSU userdata staging directory");
    }
    if (!IsExistingDir(stagingPath)) {
        rollback();
        return Fail(EINVAL, "invalid DSU userdata staging directory");
    }

    std::vector<std::string> mountOpts;
    if (HostDataUsesInlineCrypt()) {
        mountOpts.emplace_back("inlinecrypt");
    }
    if (readOnly) {
        if (fsType == "ext4") mountOpts.emplace_back("noload");
        if (fsType == "f2fs") mountOpts.emplace_back("norecovery");
    }
    const std::string optStr = android::base::Join(mountOpts, ",");
    const unsigned long mountFlags = MS_NOSUID | MS_NODEV | (readOnly ? MS_RDONLY : 0);
    if (mount(metaCrypt.cryptoBlkDev.c_str(), stagingPath.c_str(), fsType.c_str(), mountFlags,
              optStr.empty() ? nullptr : optStr.c_str()) != 0) {
        const int err = errno;
        rmdir(stagingPath.c_str());
        rollback();
        return Fail(err, "mount DSU userdata filesystem");
    }
    state.stagingMountPath = stagingPath;

    // 3. Unlock FBE keys (DE system, DE user, CE user) and verify /media/<userId>.
    DsuFbeUnlockResult fbe =
        UnlockDsuFbeKeys(stagingPath, userId, secretHolder.value, metaCrypt.useHwWrappedKey);
    WipeString(&secretHolder.value);
    state.installedKeys = std::move(fbe.installedKeys);
    if (!fbe.unlocked) {
        rollback();
        return Fail(fbe.ceLocked ? EKEYREJECTED : EIO, fbe.errorMessage.c_str());
    }

    // 4. Bind-mount <staging>/media/<userId> into external storage paths.
    const std::string uuid = ComputeDsuExternalUuid(slot, userId);
    const std::string mediaSrc = stagingPath + "/media/" + std::to_string(userId);
    const std::string userIdStr = std::to_string(userId);

    std::vector<std::string> targets;
    targets.push_back("/mnt/media_rw/" + uuid);
    if (IsExistingDir("/mnt/pass_through/" + userIdStr)) {
        targets.push_back("/mnt/pass_through/" + userIdStr + "/" + uuid);
    }
    if (IsExistingDir("/mnt/user/" + userIdStr)) {
        targets.push_back("/mnt/user/" + userIdStr + "/" + uuid);
    }

    for (const auto& dst : targets) {
        if (mkdir(dst.c_str(), 0770) != 0 && errno != EEXIST) {
            const int err = errno;
            rollback();
            return Fail(err, "create DSU external storage mount point");
        }
        if (!IsExistingDir(dst)) {
            rollback();
            return Fail(EINVAL, "invalid DSU external storage mount point");
        }
        if (mount(mediaSrc.c_str(), dst.c_str(), nullptr, MS_BIND, nullptr) != 0) {
            const int err = errno;
            rmdir(dst.c_str());
            rollback();
            return Fail(err, "bind-mount DSU media directory");
        }
        state.bindMounts.push_back(dst);
        if (readOnly) {
            if (mount(nullptr, dst.c_str(), nullptr, MS_REMOUNT | MS_BIND | MS_RDONLY, nullptr) !=
                0) {
                const int err = errno;
                rollback();
                return Fail(err, "remount DSU external bind read-only");
            }
        }
    }

    // 5. Register StubVolume with vold (zero changes to vold or MediaProvider).
    auto vold = VoldService();
    if (!vold) {
        rollback();
        return Fail(ENODEV, "vold service unavailable");
    }

    constexpr int32_t kDiskFlagSd = 1 << 2;
    constexpr int32_t kDiskFlagStubVisible = 1 << 6;
    const std::string sourcePath = "/mnt/media_rw/" + uuid;
    const std::string mountPath = "/storage/" + uuid;
    std::string volId;
    auto voldStatus = vold->createStubVolume(sourcePath, mountPath, fsType, uuid, "DSU " + slot,
                                             kDiskFlagSd | kDiskFlagStubVisible, &volId);
    if (!voldStatus.isOk() || volId.empty()) {
        rollback();
        return Fail(EIO, "vold createStubVolume failed");
    }

    state.uuid = uuid;
    state.volId = volId;
    state.externalPath = mountPath;

    {
        std::lock_guard<std::mutex> lock(mutex_);
        dsu_external_states_[slot] = std::move(state);
    }

    *out = mountPath;
    return Status::ok();
}

Status BlockService::unmountDsuUserdataExternal(const std::string& slot) {
    auto permission = Caller();
    if (!permission.isOk()) return permission;
    if (!IsValidDsuToken(slot)) return Invalid();

    DsuExternalState state;
    {
        std::lock_guard<std::mutex> lock(mutex_);
        if (!healthy_) return Fail(EIO, "state persistence failed; restart and reconcile");
        if (dsu_external_busy_.count(slot)) {
            return Fail(EBUSY, "DSU userdata external operation already in progress");
        }
        auto it = dsu_external_states_.find(slot);
        if (it == dsu_external_states_.end()) {
            return Fail(ENOENT, "DSU userdata is not mounted as external storage");
        }
        state = it->second;
        dsu_external_busy_.insert(slot);
    }

    struct BusyGuard {
        BlockService* self;
        std::string slot;
        ~BusyGuard() {
            std::lock_guard<std::mutex> lock(self->mutex_);
            self->dsu_external_busy_.erase(slot);
        }
    } busyGuard{this, slot};

    // 1. Destroy vold stub volume (log warning if vold already dropped it).
    if (!state.volId.empty()) {
        if (auto vold = VoldService()) {
            auto st = vold->destroyStubVolume(state.volId);
            if (!st.isOk()) {
                LOG(WARNING) << "vold destroyStubVolume(" << state.volId
                             << ") failed: " << st.toString8().c_str();
            }
        } else {
            LOG(WARNING) << "vold unavailable during unmountDsuUserdataExternal(" << slot << ")";
        }
    }

    // 2. Lazily unmount and rmdir external bind mounts in reverse order.
    for (auto it = state.bindMounts.rbegin(); it != state.bindMounts.rend(); ++it) {
        if (umount2(it->c_str(), MNT_DETACH) != 0 && errno != EINVAL && errno != ENOENT) {
            PLOG(WARNING) << "Failed to unmount DSU external bind " << *it;
        }
        rmdir(it->c_str());
    }

    // 3. Best-effort evict installed fscrypt keys, then unmount staging dir.
    if (!state.stagingMountPath.empty()) {
        EvictDsuFbeKeys(state.stagingMountPath, state.installedKeys);
        if (umount2(state.stagingMountPath.c_str(), 0) != 0 &&
            umount2(state.stagingMountPath.c_str(), MNT_DETACH) != 0 && errno != EINVAL &&
            errno != ENOENT) {
            PLOG(WARNING) << "Failed to unmount DSU userdata staging " << state.stagingMountPath;
        }
        rmdir(state.stagingMountPath.c_str());
    }

    // 4. Remove dm-default-key device if created.
    if (!state.dmCryptName.empty()) {
        TeardownDsuMetadataCrypt(state.dmCryptName);
    }

    // 5. Unmap userdata_gsi via gsid if mapped by us.
    if (state.mappedByUs) {
        if (auto gsi = GsiService()) {
            android::sp<android::gsi::IImageService> imageService;
            if (gsi->openImageService("dsu/" + slot, &imageService).isOk() && imageService) {
                auto st = imageService->unmapImageDevice("userdata_gsi");
                if (!st.isOk()) {
                    LOG(WARNING) << "gsid unmapImageDevice(userdata_gsi) failed for slot " << slot;
                }
            }
        }
    }

    {
        std::lock_guard<std::mutex> lock(mutex_);
        dsu_external_states_.erase(slot);
    }
    return Status::ok();
}

}  // namespace avium::blockd
