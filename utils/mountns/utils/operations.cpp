// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0
#include <android-base/file.h>
#include <android-base/unique_fd.h>
#include <fcntl.h>
#include <sched.h>
#include <selinux/selinux.h>
#include <sys/mount.h>
#include <sys/stat.h>
#include <sys/statvfs.h>
#include <unistd.h>

#include <cerrno>
#include <climits>
#include <cstdlib>
#include <cstring>
#include <sstream>

#include "mountns_utils.h"

namespace avium::mountns {
namespace {
using Fd = android::base::unique_fd;
bool Number(const std::string& s, uint64_t* value) {
    if (s.empty() || s.find_first_not_of("0123456789") != std::string::npos) return false;
    errno = 0;
    char* end;
    *value = strtoull(s.c_str(), &end, 10);
    return !errno && !*end;
}
bool SameNs(int a, int b) {
    struct stat x{}, y{};
    // Fail closed on an unreadable reference namespace.
    return fstat(a, &x) || fstat(b, &y) || (x.st_dev == y.st_dev && x.st_ino == y.st_ino);
}
bool SystemPath(const std::string& path) {
    for (const char* root : {"/system", "/vendor", "/product", "/system_ext", "/odm"}) {
        std::string prefix(root);
        if (path == prefix || path.compare(0, prefix.size() + 1, prefix + "/") == 0) return true;
    }
    return false;
}
bool Error(std::string* out, const std::string& what) {
    *out = what + ": " + strerror(errno) + "\n";
    return false;
}
}  // namespace
bool Execute(const std::vector<std::string>& args, std::string* out) {
    const bool magic = !args.empty() && args[0] == "magic";
    const bool bind = !args.empty() && (args[0] == "bind" || args[0] == "bind-fd");
    const bool tmpfs = !args.empty() && args[0] == "tmpfs";
    const bool unmount_magic = !args.empty() && args[0] == "unmount-magic";
    const bool unmount = !args.empty() && args[0] == "unmount";
    const bool mount_id = !args.empty() && args[0] == "mount-id";
    const bool mounts = !args.empty() && args[0] == "mounts";
    if ((!magic && !bind && !tmpfs && !unmount && !mounts && !mount_id && !unmount_magic) ||
        args.size() !=
            (bind || magic ? 4U : (tmpfs || unmount || mount_id || unmount_magic ? 3U : 2U))) {
        *out =
            "usage: mounts PID:START_TICKS | bind PID:START_TICKS SOURCE TARGET | "
            "tmpfs PID:START_TICKS TARGET | unmount PID:START_TICKS TARGET\n";
        return false;
    }
    size_t colon = args[1].find(':');
    uint64_t pid, start;
    if (colon == std::string::npos || !Number(args[1].substr(0, colon), &pid) ||
        !Number(args[1].substr(colon + 1), &start) || pid < 1 || pid > INT_MAX) {
        *out = "use the PID:START_TICKS token returned by list\n";
        return false;
    }
    Fd proc(open(("/proc/" + std::to_string(pid)).c_str(), O_RDONLY | O_DIRECTORY | O_CLOEXEC));
    if (proc.get() < 0) return Error(out, "open target process");
    Process p;
    if (!ReadProcess(proc.get(), pid, &p) || p.start_time != start) {
        *out = "target exited or PID was reused\n";
        return false;
    }
    if (mounts) {
        Fd fd(openat(proc.get(), "mountinfo", O_RDONLY | O_CLOEXEC));
        if (fd.get() < 0) return Error(out, "open mountinfo");
        char buffer[8192];
        ssize_t n;
        out->clear();
        while ((n = read(fd.get(), buffer, sizeof(buffer))) != 0) {
            if (n < 0) {
                if (errno == EINTR) continue;
                return Error(out, "read mountinfo");
            }
            out->append(buffer, n);
            if (out->size() > 256 * 1024) {
                *out = "mountinfo too large\n";
                return false;
            }
        }
        return true;
    }
    Fd ns(openat(proc.get(), "ns/mnt", O_RDONLY | O_CLOEXEC));
    Fd root(openat(proc.get(), "root", O_RDONLY | O_DIRECTORY | O_CLOEXEC));
    Fd self(open("/proc/self/ns/mnt", O_RDONLY | O_CLOEXEC));
    Fd init(open("/proc/1/ns/mnt", O_RDONLY | O_CLOEXEC));
    if (ns.get() < 0 || root.get() < 0 || self.get() < 0 || init.get() < 0)
        return Error(out, "open namespace/root");
    if (SameNs(ns.get(), self.get()) || SameNs(ns.get(), init.get())) {
        *out = "refusing to modify the daemon or init mount namespace\n";
        return false;
    }
    for (const auto& process : GetProcesses()) {
        if (process.name != "zygote" && process.name != "zygote64" &&
            process.name != "webview_zygote" && process.name != "webview_zygote32" &&
            process.name != "webview_zygote64")
            continue;
        Fd zygote(open(("/proc/" + std::to_string(process.pid) + "/ns/mnt").c_str(),
                       O_RDONLY | O_CLOEXEC));
        if (SameNs(ns.get(), zygote.get())) {
            *out = "refusing to modify a zygote mount namespace\n";
            return false;
        }
    }
    // Resolve source in the daemon's namespace and hold it across setns/chroot.
    const bool fromFd = args[0] == "bind-fd" || magic;
    Fd source(bind || magic ? (fromFd ? fcntl(3, F_DUPFD_CLOEXEC, 10)
                                      : open(args[2].c_str(), O_PATH | O_CLOEXEC))
                            : -1);
    if ((bind || magic) &&
        ((!fromFd && (args[2].empty() || args[2][0] != '/')) || source.get() < 0))
        return Error(out, "open bind source");
    Process current;
    if (!ReadProcess(proc.get(), pid, &current) || current.start_time != start ||
        current.uid != p.uid) {
        *out = "target changed while opening namespace\n";
        return false;
    }
    Fd current_ns(openat(proc.get(), "ns/mnt", O_RDONLY | O_CLOEXEC));
    if (current_ns.get() < 0 || !SameNs(ns.get(), current_ns.get())) {
        *out = "target changed its mount namespace; enumerate again\n";
        return false;
    }
    if (setns(ns.get(), CLONE_NEWNS) || fchdir(root.get()) || chroot(".") || chdir("/"))
        return Error(out, "enter target namespace/root");
    char resolved[PATH_MAX];
    const std::string& requested = args.back();
    if (requested.empty() || requested[0] != '/' || !realpath(requested.c_str(), resolved))
        return Error(out, "resolve absolute target");
    std::string target(resolved);
    if (!SystemPath(target)) {
        *out =
            "target must resolve beneath /system, /vendor, /product, "
            "/system_ext or /odm\n";
        return false;
    }
    if (mount_id) {
        Fd visible(open(target.c_str(), O_PATH | O_CLOEXEC));
        std::string info;
        if (!visible.ok() || !android::base::ReadFileToString(
                                 "/proc/self/fdinfo/" + std::to_string(visible.get()), &info))
            return Error(out, "read visible mount ID");
        std::istringstream lines(info);
        std::string line;
        while (std::getline(lines, line)) {
            if (line.compare(0, 7, "mnt_id:") == 0) {
                auto start = line.find_first_not_of(" \t", 7);
                if (start != std::string::npos) {
                    *out = line.substr(start);
                    return true;
                }
            }
        }
        *out = "kernel did not provide mount ID";
        return false;
    }
    // Stop propagation to the host or peer namespaces. Do not unshare: that would
    // modify only this worker's copy, leaving the requested app unchanged.
    if (mount(nullptr, "/", nullptr, MS_REC | MS_SLAVE, nullptr))
        return Error(out, "isolate mount propagation");
    if (magic) return MagicMount(source.get(), target, out);
    if (bind) {
        struct stat src{}, dst{};
        if (fstat(source.get(), &src) || stat(target.c_str(), &dst))
            return Error(out, "stat bind paths");
        if ((!S_ISREG(src.st_mode) && !S_ISDIR(src.st_mode)) ||
            (S_ISDIR(src.st_mode) != S_ISDIR(dst.st_mode))) {
            *out = "bind source must be a regular file or matching directory\n";
            return false;
        }
        const std::string source_path = "/proc/self/fd/" + std::to_string(source.get());
        if (mount(source_path.c_str(), target.c_str(), nullptr, MS_BIND, nullptr))
            return Error(out, "bind mount");
        struct statvfs fs{};
        unsigned long flags = MS_BIND | MS_REMOUNT | MS_RDONLY | MS_NOSUID | MS_NODEV;
        if (statvfs(target.c_str(), &fs) == 0 && (fs.f_flag & ST_NOEXEC)) flags |= MS_NOEXEC;
        if (mount(nullptr, target.c_str(), nullptr, flags, nullptr)) {
            int saved = errno;
            umount2(target.c_str(), MNT_DETACH);
            errno = saved;
            return Error(out, "make bind mount read-only (rollback attempted)");
        }
    } else if (tmpfs) {
        if (mount("avium_mountns", target.c_str(), "tmpfs", MS_NOSUID | MS_NODEV | MS_NOEXEC,
                  "size=16777216,mode=0755"))
            return Error(out, "mount tmpfs");
    } else if (unmount_magic) {
        char* context = nullptr;
        int length = getfilecon(target.c_str(), &context);
        bool owned = length > 0 && std::string(context) == "u:object_r:avium_mountns_magic_file:s0";
        if (context) freecon(context);
        if (!owned) {
            *out = "target is not an Avium magic tree";
            return false;
        }
        if (umount2(target.c_str(), MNT_DETACH)) return Error(out, "detach magic tree");
    } else if (umount2(target.c_str(), 0)) {
        return Error(out, "unmount (busy mounts are not force-detached)");
    }
    *out = "OK\n";
    return true;
}
}  // namespace avium::mountns
