// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0
#include <android-base/logging.h>
#include <android-base/unique_fd.h>
#include <dirent.h>
#include <fcntl.h>
#include <sys/mount.h>
#include <sys/stat.h>
#include <sys/statvfs.h>
#include <unistd.h>

#include <cerrno>
#include <cstring>
#include <map>
#include <string>
#include <vector>

#include "mountns_utils.h"

namespace avium::mountns {
namespace {
using android::base::unique_fd;

struct HideNode {
    bool hidden = false;
    std::map<std::string, HideNode> children;
};

std::string FdPath(int fd) { return "/proc/self/fd/" + std::to_string(fd); }

unsigned long BindRemountFlags(const struct statvfs& fs, bool force_ro) {
    unsigned long flags = MS_BIND | MS_REMOUNT | MS_NOSUID | MS_NODEV;
    if (force_ro || (fs.f_flag & ST_RDONLY)) flags |= MS_RDONLY;
    if (fs.f_flag & ST_NOEXEC) flags |= MS_NOEXEC;
    if (fs.f_flag & ST_NOATIME) flags |= MS_NOATIME;
    if (fs.f_flag & ST_NODIRATIME) flags |= MS_NODIRATIME;
    if (fs.f_flag & ST_RELATIME) flags |= MS_RELATIME;
    return flags;
}

bool ApplyDirMetadata(const std::string& path, const struct stat& info) {
    // chown before chmod because chown can clear SUID/SGID mode bits.
    if (chown(path.c_str(), info.st_uid, info.st_gid)) return false;
    if (chmod(path.c_str(), info.st_mode & 07777)) return false;
    return true;
}

bool CopySymlink(int parent, const std::string& name, const struct stat& info,
                 const std::string& path) {
    char link[4096];
    ssize_t size = readlinkat(parent, name.c_str(), link, sizeof(link));
    if (size < 0) return false;
    if (static_cast<size_t>(size) == sizeof(link)) {
        errno = ENAMETOOLONG;
        return false;
    }
    if (symlink(std::string(link, static_cast<size_t>(size)).c_str(), path.c_str()) ||
        lchown(path.c_str(), info.st_uid, info.st_gid)) {
        return false;
    }
    return true;
}

bool BindMountNormal(int parent, const std::string& name, const struct stat& info,
                     const std::string& path, bool force_ro) {
    unique_fd source(openat(parent, name.c_str(), O_PATH | O_NOFOLLOW | O_CLOEXEC));
    if (!source.ok()) return false;
    if (S_ISDIR(info.st_mode)) {
        if (mkdir(path.c_str(), 0755)) return false;
    } else {
        unique_fd file(open(path.c_str(), O_CREAT | O_EXCL | O_WRONLY | O_CLOEXEC, 0600));
        if (!file.ok()) return false;
    }
    if (mount(FdPath(source.get()).c_str(), path.c_str(), nullptr,
              MS_BIND | (S_ISDIR(info.st_mode) ? MS_REC : 0), nullptr)) {
        return false;
    }
    struct statvfs fs{};
    if (statvfs(path.c_str(), &fs)) return false;
    const bool already_safe =
        !force_ro && (fs.f_flag & ST_NOSUID) && (fs.f_flag & ST_NODEV);
    if (!already_safe) {
        if (mount(nullptr, path.c_str(), nullptr, BindRemountFlags(fs, force_ro), nullptr)) {
            return false;
        }
    }
    return true;
}

void BindMountSpecialOrSkip(int parent, const std::string& name, const std::string& path,
                            bool force_ro) {
    unique_fd source(openat(parent, name.c_str(), O_PATH | O_NOFOLLOW | O_CLOEXEC));
    if (!source.ok()) {
        LOG(WARNING) << "Skipping special entry " << path << ": openat failed: " << strerror(errno);
        return;
    }
    unique_fd file(open(path.c_str(), O_CREAT | O_EXCL | O_WRONLY | O_CLOEXEC, 0600));
    if (!file.ok()) {
        LOG(WARNING) << "Skipping special entry " << path
                     << ": placeholder failed: " << strerror(errno);
        return;
    }
    file.reset();
    if (mount(FdPath(source.get()).c_str(), path.c_str(), nullptr, MS_BIND, nullptr)) {
        LOG(WARNING) << "Skipping special entry " << path << ": bind failed: " << strerror(errno);
        unlink(path.c_str());
        return;
    }
    struct statvfs fs{};
    if (statvfs(path.c_str(), &fs) == 0) {
        const bool already_safe =
            !force_ro && (fs.f_flag & ST_NOSUID) && (fs.f_flag & ST_NODEV);
        if (!already_safe &&
            mount(nullptr, path.c_str(), nullptr, BindRemountFlags(fs, force_ro), nullptr)) {
            LOG(WARNING) << "Skipping special entry " << path
                         << ": remount failed: " << strerror(errno);
            umount2(path.c_str(), MNT_DETACH);
            unlink(path.c_str());
        }
    }
}

bool Names(int fd, std::map<std::string, bool>* names, bool overlay) {
    if (fd < 0) return true;
    int copy = openat(fd, ".", O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    DIR* dir = copy < 0 ? nullptr : fdopendir(copy);
    if (!dir) {
        if (copy >= 0) close(copy);
        return false;
    }
    errno = 0;
    while (auto* entry = readdir(dir)) {
        std::string name(entry->d_name);
        if (name != "." && name != "..") (*names)[name] = overlay;
        if (names->size() > 20000) {
            closedir(dir);
            errno = E2BIG;
            return false;
        }
        errno = 0;
    }
    int saved = errno;
    closedir(dir);
    errno = saved;
    return saved == 0;
}

bool Populate(int base, int overlay, const std::string& target, int depth, size_t* count) {
    if (depth > 64) {
        errno = ELOOP;
        return false;
    }
    std::map<std::string, bool> names;
    if (!Names(base, &names, false) || !Names(overlay, &names, true)) return false;
    for (const auto& [name, replacement] : names) {
        if (++*count > 20000) {
            errno = E2BIG;
            return false;
        }
        int parent = replacement ? overlay : base;
        struct stat info{};
        if (fstatat(parent, name.c_str(), &info, AT_SYMLINK_NOFOLLOW)) return false;
        std::string path = target + "/" + name;
        if (S_ISLNK(info.st_mode)) {
            if (!CopySymlink(parent, name, info, path)) return false;
            continue;
        }
        if (S_ISDIR(info.st_mode) && replacement) {
            if (mkdir(path.c_str(), 0755)) return false;
            unique_fd source(openat(parent, name.c_str(), O_PATH | O_NOFOLLOW | O_CLOEXEC));
            if (!source.ok()) return false;
            unique_fd original(base < 0
                                   ? -1
                                   : openat(base, name.c_str(),
                                            O_PATH | O_NOFOLLOW | O_DIRECTORY | O_CLOEXEC));
            if (!Populate(original.get(), source.get(), path, depth + 1, count)) return false;
            struct stat metadata = info;
            if (original.ok() && fstat(original.get(), &metadata)) return false;
            if (!ApplyDirMetadata(path, metadata)) return false;
            continue;
        }
        if (S_ISREG(info.st_mode) || S_ISDIR(info.st_mode)) {
            if (!BindMountNormal(parent, name, info, path, /*force_ro=*/true)) return false;
            continue;
        }
        // Special file (FIFO/socket/char/block): bind-mount or skip gracefully.
        BindMountSpecialOrSkip(parent, name, path, /*force_ro=*/true);
    }
    return true;
}

bool PopulateHide(int base, const HideNode& node, const std::string& target, int depth,
                  size_t* count) {
    if (depth > 64) {
        errno = ELOOP;
        return false;
    }
    std::map<std::string, bool> names;
    if (!Names(base, &names, false)) return false;
    for (const auto& [name, unused_overlay] : names) {
        (void)unused_overlay;
        auto it = node.children.find(name);
        if (it != node.children.end() && it->second.hidden) {
            // Direct child in hidden set -> omit completely so it vanishes from readdir/stat.
            continue;
        }
        if (++*count > 20000) {
            errno = E2BIG;
            return false;
        }
        struct stat info{};
        if (fstatat(base, name.c_str(), &info, AT_SYMLINK_NOFOLLOW)) return false;
        std::string path = target + "/" + name;
        if (S_ISLNK(info.st_mode)) {
            if (!CopySymlink(base, name, info, path)) return false;
            continue;
        }
        if (S_ISDIR(info.st_mode) && it != node.children.end() && !it->second.children.empty()) {
            // Ancestor directory of hidden descendant(s) -> recurse into a fresh tmpfs subdir.
            if (mkdir(path.c_str(), 0755)) return false;
            unique_fd orig_sub(
                openat(base, name.c_str(), O_PATH | O_NOFOLLOW | O_DIRECTORY | O_CLOEXEC));
            if (!orig_sub.ok()) return false;
            if (!PopulateHide(orig_sub.get(), it->second, path, depth + 1, count)) return false;
            if (!ApplyDirMetadata(path, info)) return false;
            continue;
        }
        if (S_ISREG(info.st_mode) || S_ISDIR(info.st_mode)) {
            if (!BindMountNormal(base, name, info, path, /*force_ro=*/false)) return false;
            continue;
        }
        // Special file (FIFO/socket/char/block): bind-mount or skip gracefully.
        BindMountSpecialOrSkip(base, name, path, /*force_ro=*/false);
    }
    return true;
}
}  // namespace

bool MagicMount(int source_fd, const std::string& target, std::string* error) {
    struct stat overlay{}, original{};
    if (fstat(source_fd, &overlay) || stat(target.c_str(), &original) ||
        !S_ISDIR(overlay.st_mode) || !S_ISDIR(original.st_mode)) {
        *error = "magic mount requires source and target directories\n";
        return false;
    }
    struct statvfs orig_fs{};
    const bool has_orig_fs = statvfs(target.c_str(), &orig_fs) == 0;
    unique_fd base(open(target.c_str(), O_PATH | O_DIRECTORY | O_CLOEXEC));
    if (!base.ok() ||
        mount("avium_magic", target.c_str(), "tmpfs", MS_NOSUID | MS_NODEV,
              "size=16777216,mode=0755,context=u:object_r:avium_mountns_magic_file:s0")) {
        *error = std::string("magic mount tmpfs: ") + strerror(errno) + "\n";
        return false;
    }
    size_t count = 0;
    unsigned long remount_flags = MS_REMOUNT | MS_RDONLY | MS_NOSUID | MS_NODEV;
    if (has_orig_fs && (orig_fs.f_flag & ST_NOEXEC)) remount_flags |= MS_NOEXEC;
    if (!Populate(base.get(), source_fd, target, 0, &count) ||
        !ApplyDirMetadata(target, original) ||
        mount(nullptr, target.c_str(), nullptr, remount_flags, nullptr)) {
        int saved = errno;
        bool restored = umount2(target.c_str(), MNT_DETACH) == 0;
        *error = std::string("magic merge: ") + strerror(saved) +
                 (restored ? "; restored original view\n" : "; rollback failed, inspect mounts\n");
        return false;
    }
    *error = "OK\n";
    return true;
}

bool HidePaths(const std::string& target, const std::vector<std::string>& hidden_relative_paths,
               std::string* error) {
    if (hidden_relative_paths.empty() || hidden_relative_paths.size() > 256) {
        *error = "hidePaths requires 1..256 relative paths\n";
        return false;
    }
    HideNode root;
    for (const auto& raw : hidden_relative_paths) {
        std::string rel;
        if (!ValidateRelativeHidePath(raw, &rel)) {
            *error = "invalid hidden relative path: " + raw + "\n";
            return false;
        }
        HideNode* cur = &root;
        size_t pos = 0;
        while (pos < rel.size()) {
            size_t next = rel.find('/', pos);
            std::string seg =
                (next == std::string::npos) ? rel.substr(pos) : rel.substr(pos, next - pos);
            cur = &cur->children[seg];
            if (next == std::string::npos) break;
            pos = next + 1;
        }
        cur->hidden = true;
    }
    struct stat original{};
    if (stat(target.c_str(), &original) || !S_ISDIR(original.st_mode)) {
        *error = "hidePaths requires an existing target directory\n";
        return false;
    }
    struct statvfs orig_fs{};
    const bool has_orig_fs = statvfs(target.c_str(), &orig_fs) == 0;
    unique_fd base(open(target.c_str(), O_PATH | O_DIRECTORY | O_CLOEXEC));
    if (!base.ok() ||
        mount("avium_magic", target.c_str(), "tmpfs", MS_NOSUID | MS_NODEV,
              "size=16777216,mode=0755,context=u:object_r:avium_mountns_magic_file:s0")) {
        *error = std::string("hidePaths tmpfs: ") + strerror(errno) + "\n";
        return false;
    }
    size_t count = 0;
    unsigned long remount_flags = MS_REMOUNT | MS_RDONLY | MS_NOSUID | MS_NODEV;
    if (has_orig_fs && (orig_fs.f_flag & ST_NOEXEC)) remount_flags |= MS_NOEXEC;
    if (!PopulateHide(base.get(), root, target, 0, &count) ||
        !ApplyDirMetadata(target, original) ||
        mount(nullptr, target.c_str(), nullptr, remount_flags, nullptr)) {
        int saved = errno;
        bool restored = umount2(target.c_str(), MNT_DETACH) == 0;
        *error = std::string("hidePaths whiteout: ") + strerror(saved) +
                 (restored ? "; restored original view\n" : "; rollback failed, inspect mounts\n");
        return false;
    }
    *error = "OK\n";
    return true;
}
}  // namespace avium::mountns
