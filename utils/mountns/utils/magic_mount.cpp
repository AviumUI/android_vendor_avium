// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0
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

#include "mountns_utils.h"

namespace avium::mountns {
namespace {
using android::base::unique_fd;
std::string FdPath(int fd) { return "/proc/self/fd/" + std::to_string(fd); }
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
            char link[4096];
            ssize_t size = readlinkat(parent, name.c_str(), link, sizeof(link));
            if (size < 0) return false;
            if (static_cast<size_t>(size) == sizeof(link)) {
                errno = ENAMETOOLONG;
                return false;
            }
            if (symlink(std::string(link, size).c_str(), path.c_str()) ||
                lchown(path.c_str(), info.st_uid, info.st_gid))
                return false;
            continue;
        }
        if (!S_ISREG(info.st_mode) && !S_ISDIR(info.st_mode)) {
            errno = EINVAL;
            return false;
        }
        unique_fd source(openat(parent, name.c_str(), O_PATH | O_NOFOLLOW | O_CLOEXEC));
        if (!source.ok()) return false;
        if (S_ISDIR(info.st_mode)) {
            if (mkdir(path.c_str(), 0755)) return false;
            if (replacement) {
                unique_fd original(base < 0
                                       ? -1
                                       : openat(base, name.c_str(),
                                                O_PATH | O_NOFOLLOW | O_DIRECTORY | O_CLOEXEC));
                if (!Populate(original.get(), source.get(), path, depth + 1, count)) return false;
                struct stat metadata = info;
                if (original.ok() && fstat(original.get(), &metadata)) return false;
                if (chmod(path.c_str(), metadata.st_mode & 0777) ||
                    chown(path.c_str(), metadata.st_uid, metadata.st_gid))
                    return false;
                continue;
            }
        } else {
            unique_fd file(open(path.c_str(), O_CREAT | O_EXCL | O_WRONLY | O_CLOEXEC, 0600));
            if (!file.ok()) return false;
        }
        if (mount(FdPath(source.get()).c_str(), path.c_str(), nullptr,
                  MS_BIND | (S_ISDIR(info.st_mode) ? MS_REC : 0), nullptr))
            return false;
        struct statvfs fs{};
        if (statvfs(path.c_str(), &fs)) return false;
        unsigned long flags = MS_BIND | MS_REMOUNT | MS_RDONLY | MS_NOSUID | MS_NODEV;
        if (fs.f_flag & ST_NOEXEC) flags |= MS_NOEXEC;
        if (mount(nullptr, path.c_str(), nullptr, flags, nullptr)) return false;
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
    unique_fd base(open(target.c_str(), O_PATH | O_DIRECTORY | O_CLOEXEC));
    if (!base.ok() ||
        mount("avium_magic", target.c_str(), "tmpfs", MS_NOSUID | MS_NODEV,
              "size=16777216,mode=0755,context=u:object_r:avium_mountns_magic_file:s0")) {
        *error = std::string("magic mount tmpfs: ") + strerror(errno);
        return false;
    }
    size_t count = 0;
    if (!Populate(base.get(), source_fd, target, 0, &count) ||
        chmod(target.c_str(), original.st_mode & 0777) ||
        chown(target.c_str(), original.st_uid, original.st_gid) ||
        mount(nullptr, target.c_str(), nullptr, MS_REMOUNT | MS_RDONLY | MS_NOSUID | MS_NODEV,
              nullptr)) {
        int saved = errno;
        bool restored = umount2(target.c_str(), MNT_DETACH) == 0;
        *error = std::string("magic merge: ") + strerror(saved) +
                 (restored ? "; restored original view\n" : "; rollback failed, inspect mounts\n");
        return false;
    }
    *error = "OK\n";
    return true;
}
}  // namespace avium::mountns
