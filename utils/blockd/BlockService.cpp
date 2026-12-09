// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0
#include "BlockService.h"

#include <android-base/file.h>
#include <android-base/strings.h>
#include <android-base/unique_fd.h>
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
#include <sstream>

#include "utils/BlockUtils.h"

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

bool BlockService::Init() {
    // Staging mounts are private to blockd and inherited by helpers only.
    if (unshare(CLONE_NEWNS) || mount(nullptr, "/", nullptr, MS_REC | MS_SLAVE, nullptr))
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
            r.sizeBytes <= 0 || r.dependencies.size() > 2)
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
    for (const auto& [id, r] : resources_) {
        Json::Value item;
        item["id"] = id;
        item["kind"] = r.kind;
        item["path"] = r.path;
        item["size"] = Json::Int64(r.sizeBytes);
        item["ro"] = r.readOnly;
        if (identities_[id].empty()) identities_[id] = Identity(r);
        if (identities_[id].empty()) {
            healthy_ = false;
            return false;
        }
        item["identity"] = identities_[id];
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
    unique_fd directory(open("/data/avium/blockd", O_RDONLY | O_DIRECTORY | O_CLOEXEC));
    ok = ok && directory.ok() && fsync(directory.get()) == 0;
    unique_fd images(open(kImages, O_RDONLY | O_DIRECTORY | O_CLOEXEC));
    ok = ok && images.ok() && fsync(images) == 0;
    healthy_ = ok;
    return ok;
}
BlockService::Resource* BlockService::Device(const std::string& id) {
    auto it = resources_.find(id);
    if (it == resources_.end() || (it->second.kind != "loop" && id.compare(0, 3, "dm:") != 0))
        return nullptr;
    auto& r = it->second;
    if (identities_.count(id) && identities_[id] != Identity(r)) return nullptr;
    struct stat st{};
    if (stat(r.path.c_str(), &st) || !S_ISBLK(st.st_mode) ||
        avium::utils::GetBlockDeviceSize(r.path) != uint64_t(r.sizeBytes))
        return nullptr;
    if (r.kind == "loop") {
        unique_fd fd(open(r.path.c_str(), O_RDONLY | O_CLOEXEC | O_NOFOLLOW));
        loop_info64 info{};
        struct stat backing{};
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
    auto pending = pending_binds_.find(id);
    if (pending != pending_binds_.end() && pending->second) return true;
    if (!it->second.mountPath.empty()) return true;
    for (const auto& [_, r] : resources_) {
        if (std::find(r.dependencies.begin(), r.dependencies.end(), id) != r.dependencies.end())
            return true;
    }
    if (it->second.kind == "image") {
        // Include kernel loop references that survived a crash before state save.
        struct stat image{};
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
            loop_info64 info{};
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
    struct stat st{};
    if (stat(it->second.path.c_str(), &st)) return true;
    return avium::utils::HasBlockDeviceHolders(it->second.path) ||
           avium::utils::IsBlockDeviceMounted(st.st_rdev);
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
        if (r.kind == "image")
            r.status = Identity(r) == identities_[r.id] ? "ready" : "missing-or-changed";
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
    return Save() ? Status::ok() : Fail(EIO, "save image state");
}
Status BlockService::resizeImage(const std::string& name, int64_t bytes) {
    LOCK_CALL();
    auto it = resources_.find("image:" + name);
    if (!avium::utils::IsValidResourceName(name) || !Size(bytes) || it == resources_.end())
        return Invalid();
    if (Identity(it->second) != identities_[it->first])
        return Fail(ESTALE, "image identity changed");
    if (Busy(it->first)) return Fail(EBUSY, "image attached");
    // No silent truncation of a filesystem. Shrink requires explicit recreation/import.
    if (bytes < it->second.sizeBytes) return Invalid();
    unique_fd fd(open(it->second.path.c_str(), O_RDWR | O_CLOEXEC | O_NOFOLLOW));
    if (!fd.ok() || ftruncate(fd, bytes) || fsync(fd)) return Fail(errno, "grow image");
    it->second.sizeBytes = bytes;
    return Save() ? Status::ok() : Fail(EIO, "save resize state");
}
Status BlockService::renameImage(const std::string& name, const std::string& next) {
    LOCK_CALL();
    auto it = resources_.find("image:" + name);
    if (!avium::utils::IsValidResourceName(name) || !avium::utils::IsValidResourceName(next) ||
        it == resources_.end() || resources_.count("image:" + next))
        return Invalid();
    if (Identity(it->second) != identities_[it->first])
        return Fail(ESTALE, "image identity changed");
    if (Busy(it->first)) return Fail(EBUSY, "image attached");
    // link/unlink prevents replacement of an unmanaged existing image.
    if (link(it->second.path.c_str(), Image(next).c_str())) return Fail(errno, "rename image");
    if (unlink(it->second.path.c_str())) {
        unlink(Image(next).c_str());
        return Fail(errno, "unlink old image");
    }
    Resource r = it->second;
    identities_.erase(it->first);
    resources_.erase(it);
    r.id = "image:" + next;
    r.path = Image(next);
    resources_[r.id] = r;
    return Save() ? Status::ok() : Fail(EIO, "save rename state");
}
Status BlockService::deleteImage(const std::string& name) {
    LOCK_CALL();
    auto it = resources_.find("image:" + name);
    if (!avium::utils::IsValidResourceName(name) || it == resources_.end()) return Invalid();
    if (Identity(it->second) != identities_[it->first])
        return Fail(ESTALE, "image identity changed");
    if (Busy(it->first)) return Fail(EBUSY, "image attached");
    if (unlink(it->second.path.c_str())) return Fail(errno, "delete image");
    identities_.erase(it->first);
    resources_.erase(it);
    return Save() ? Status::ok() : Fail(EIO, "save deletion state");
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
    if (Identity(it->second) != identities_[it->first])
        return Fail(ESTALE, "image identity changed");
    if (Busy(it->first)) return Fail(EBUSY, "image attached");
    struct stat inputStat{};
    if (fstat(input.get(), &inputStat) || !S_ISREG(inputStat.st_mode) ||
        !avium::utils::IsRangeWithin(from, length, inputStat.st_size))
        return Invalid();
    unique_fd output(open(it->second.path.c_str(), O_WRONLY | O_CLOEXEC | O_NOFOLLOW));
    if (!output.ok()) return Fail(errno, "open image");
    struct stat outputStat{};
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
    if (Identity(it->second) != identities_[it->first])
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
    loop_info64 info{};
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
    *out = r.id;
    return Save() ? Status::ok() : Fail(EIO, "save loop state; resource may exist");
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
    loop_info64 info{};
    if (ioctl(fd, LOOP_GET_STATUS64, &info) == 0 || errno != ENXIO)
        return Fail(EBUSY, "loop detach pending; keep image until released");
    resources_.erase(id);
    identities_.erase(id);
    return Save() ? Status::ok() : Fail(EIO, "save detach state");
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
    r.sizeBytes = table.num_sectors() * 512;
    r.readOnly = table.readonly();
    resources_[id] = r;
    *out = id;
    return Save() ? Status::ok() : Fail(EIO, "save dm state; mapping may exist");
}
Status BlockService::createLinear(const std::string& name, const std::string& device,
                                  int64_t offset, int64_t sectors, bool ro, std::string* out) {
    LOCK_CALL();
    auto* r = Device(device);
    if (!r || !avium::utils::IsRangeWithin(offset, sectors, r->sizeBytes / 512) ||
        (!ro && r->readOnly))
        return Invalid();
    if (Busy(device)) return Fail(EBUSY, "source busy");
    DmTable table;
    table.set_readonly(ro);
    table.Emplace<android::dm::DmTargetLinear>(0, sectors, r->path, offset);
    return CreateMapping(name, "linear", {device}, std::move(table), out);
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
    auto blockSize = [](int size) { return size >= 512 && size <= 65536 && !(size & (size - 1)); };
    if (!data || !hash || !data->readOnly || !hash->readOnly || c.version < 0 || c.version > 1 ||
        !blockSize(c.dataBlockSize) || !blockSize(c.hashBlockSize) || c.dataBlocks < 1 ||
        c.dataBlocks > UINT32_MAX || c.hashStartBlock < 0 || c.hashStartBlock > UINT32_MAX ||
        (c.algorithm != "sha256" && c.algorithm != "sha512") ||
        !avium::utils::IsHexString(c.rootDigest) ||
        c.rootDigest.size() != (c.algorithm == "sha256" ? 64U : 128U) ||
        !avium::utils::IsHexString(c.salt) || c.salt.size() > 512 ||
        c.dataBlocks > data->sizeBytes / c.dataBlockSize)
        return Invalid();
    if (Busy(c.dataDevice) || (c.hashDevice != c.dataDevice && Busy(c.hashDevice)))
        return Fail(EBUSY, "verity sources busy");
    // Compute every hash level; supplied tree starts at hashStartBlock. No FEC.
    uint64_t blocks = c.dataBlocks, tree = 0;
    uint64_t perBlock = c.hashBlockSize / (c.algorithm == "sha256" ? 32 : 64);
    if (perBlock < 2) return Invalid();
    while (blocks > 1) {
        blocks = (blocks + perBlock - 1) / perBlock;
        tree += blocks;
    }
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
    *out = id;
    return Save() ? Status::ok() : Fail(EIO, "save crypt state; mapping may exist");
}
Status BlockService::forgetMissingResource(const std::string& id) {
    LOCK_CALL();
    auto it = resources_.find(id);
    if (it == resources_.end() || !it->second.mountPath.empty() || pending_binds_[id])
        return Invalid();
    for (const auto& [_, r] : resources_) {
        if (std::find(r.dependencies.begin(), r.dependencies.end(), id) != r.dependencies.end())
            return Fail(EBUSY, "forget missing dependents first");
    }
    if (id.compare(0, 3, "dm:") == 0) {
        if (DeviceMapper::Instance().GetState(DmName(id)) != android::dm::DmDeviceState::INVALID)
            return Fail(EBUSY, "kernel mapping still exists");
    } else if (it->second.kind == "loop") {
        unique_fd fd(open(it->second.path.c_str(), O_RDONLY | O_CLOEXEC | O_NOFOLLOW));
        loop_info64 info{};
        if (fd.ok()) {
            if (ioctl(fd, LOOP_GET_STATUS64, &info) == 0 || errno != ENXIO)
                return Fail(EBUSY, "loop node still in use or unreadable");
        } else if (errno != ENOENT && errno != ENODEV)
            return Fail(errno, "inspect loop");
    } else {
        struct stat st{};
        if (lstat(it->second.path.c_str(), &st) == 0 || errno != ENOENT)
            return Fail(EBUSY, "image file still exists or unreadable");
    }
    resources_.erase(it);
    identities_.erase(id);
    return Save() ? Status::ok() : Fail(EIO, "save forgotten resource state");
}
Status BlockService::removeMapping(const std::string& id) {
    LOCK_CALL();
    if (id.compare(0, 3, "dm:") != 0 || !Device(id)) return Invalid();
    if (Busy(id)) return Fail(EBUSY, "mapping has mounts/dependents");
    if (!DeviceMapper::Instance().DeleteDevice(DmName(id))) return Fail(EBUSY, "remove mapping");
    resources_.erase(id);
    identities_.erase(id);
    return Save() ? Status::ok() : Fail(EIO, "save mapping removal");
}
Status BlockService::setMappingSuspended(const std::string& id, bool suspended) {
    LOCK_CALL();
    if (id.compare(0, 3, "dm:") != 0 || !Device(id)) return Invalid();
    if (Busy(id)) return Fail(EBUSY, "mapping has mounts/dependents");
    return DeviceMapper::Instance().ChangeState(DmName(id),
                                                suspended ? android::dm::DmDeviceState::SUSPENDED
                                                          : android::dm::DmDeviceState::ACTIVE)
               ? Status::ok()
               : Fail(EIO, "change mapping state");
}
Status BlockService::Tool(const std::string& id, const std::string& type, bool format,
                          int32_t* result) {
    auto* r = Device(id);
    if (!r || (type != "ext4" && type != "f2fs")) return Invalid();
    if (Busy(id) || (format && r->readOnly)) return Fail(EBUSY, "device in use or read-only");
    std::vector<std::string> args;
    if (format)
        args = type == "ext4"
                   ? std::vector<std::string>{"/system/bin/mke2fs", "-t", "ext4", "-F", r->path}
                   : std::vector<std::string>{"/system/bin/make_f2fs", "-f", r->path};
    else
        args = {type == "ext4" ? "/system/bin/e2fsck" : "/system/bin/fsck.f2fs",
                type == "ext4" ? "-n" : "--dry-run", r->path};
    std::vector<char*> argv;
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
    auto deadline = std::chrono::steady_clock::now() + 120s;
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
            return Fail(ETIMEDOUT, "filesystem utility timed out; formatting may be incomplete");
        }
        usleep(100000);
    }
    if (!WIFEXITED(status)) return Fail(EIO, "filesystem utility terminated");
    *result = WEXITSTATUS(status);
    return format && *result ? Fail(EIO, "filesystem creation failed") : Status::ok();
}
Status BlockService::formatFilesystem(const std::string& id, const std::string& type) {
    LOCK_CALL();
    int32_t result;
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
    if (!r || (type != "ext4" && type != "f2fs" && type != "erofs") ||
        (!ro && (r->readOnly || type == "erofs")))
        return Invalid();
    // A read-only mapping can still be mounted in app namespaces after blockd
    // restarts. Recreate its staging mount without detaching those live binds.
    if (ro && r->readOnly) {
        if (!r->mountPath.empty() || pending_binds_[id] ||
            avium::utils::HasBlockDeviceHolders(r->path))
            return Fail(EBUSY, "read-only device has a staging mount or holders");
        for (const auto& [_, resource] : resources_) {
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
    struct stat st{};
    if (lstat(path.c_str(), &st) || !S_ISDIR(st.st_mode))
        return Fail(EINVAL, "invalid staging directory");
    unsigned long flags = MS_NOSUID | MS_NODEV | MS_NOEXEC | (ro ? MS_RDONLY : 0);
    std::string options = "context=u:object_r:avium_blockd_content_file:s0";
    // Read-only checks/mounts must not replay a journal onto protected origins.
    if (ro && type == "ext4") options += ",noload";
    if (ro && type == "f2fs") options += ",norecovery";
    if (mount(r->path.c_str(), path.c_str(), type.c_str(), flags, options.c_str()))
        return Fail(errno, "mount filesystem");
    r->mountPath = path;
    *out = path;
    return Status::ok();
}
Status BlockService::unmountFilesystem(const std::string& id) {
    LOCK_CALL();
    auto it = resources_.find(id);
    if (it == resources_.end() || it->second.mountPath.empty()) return Invalid();
    if (pending_binds_[id]) return Fail(EBUSY, "bind operation in progress");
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
        if (--pending_binds_[id] == 0) pending_binds_.erase(id);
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
}  // namespace avium::blockd
