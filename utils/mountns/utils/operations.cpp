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

bool HasPrefix(const std::string& path, const char* prefix) {
    const size_t len = strlen(prefix);
    return path == prefix ||
           (path.size() > len && path.compare(0, len, prefix) == 0 && path[len] == '/');
}

bool IsForbiddenPath(const std::string& path) {
    if (path.empty() || path[0] != '/' || path == "/" || path == "/data") return true;
    for (const char* forbidden : {"/proc", "/sys", "/dev", "/acct", "/config", "/metadata",
                                  "/data/data", "/data/user", "/data/user_de", "/data/system"}) {
        if (HasPrefix(path, forbidden)) return true;
    }
    return false;
}

bool IsAllowedStoragePath(const std::string& path, bool allow_user_root) {
    constexpr char kPrefix[] = "/storage/emulated/";
    constexpr size_t kPrefixLen = sizeof(kPrefix) - 1;
    if (path.size() <= kPrefixLen || path.compare(0, kPrefixLen, kPrefix) != 0) return false;
    const size_t slash = path.find('/', kPrefixLen);
    const std::string uid_str = (slash == std::string::npos)
                                    ? path.substr(kPrefixLen)
                                    : path.substr(kPrefixLen, slash - kPrefixLen);
    if (uid_str.empty() || uid_str.size() > 10 ||
        uid_str.find_first_not_of("0123456789") != std::string::npos) {
        return false;
    }
    if (slash == std::string::npos) return allow_user_root;
    size_t pos = slash + 1;
    if (pos >= path.size()) return false;
    bool has_component = false;
    while (pos < path.size()) {
        if (path[pos] == '/') return false;
        size_t next = path.find('/', pos);
        size_t len = (next == std::string::npos) ? (path.size() - pos) : (next - pos);
        if (len == 0) return false;
        if ((len == 1 && path[pos] == '.') ||
            (len == 2 && path[pos] == '.' && path[pos + 1] == '.')) {
            return false;
        }
        has_component = true;
        if (next == std::string::npos) break;
        pos = next + 1;
    }
    return has_component;
}

std::string SelinuxDomain(const std::string& context) {
    size_t first = context.find(':');
    if (first == std::string::npos) return {};
    size_t second = context.find(':', first + 1);
    if (second == std::string::npos) return {};
    size_t third = context.find(':', second + 1);
    if (third == std::string::npos) return context.substr(second + 1);
    return context.substr(second + 1, third - second - 1);
}

bool IsForbiddenProcess(const Process& p) {
    if (p.pid == 1) return true;
    static constexpr const char* kForbiddenNames[] = {
        "init",
        "zygote",
        "zygote64",
        "webview_zygote",
        "webview_zygote32",
        "webview_zygote64",
        "app_zygote",
        "usap32",
        "usap64",
        "system_server",
    };
    for (const char* name : kForbiddenNames) {
        if (p.name == name) return true;
    }
    const std::string domain = SelinuxDomain(p.context);
    static constexpr const char* kForbiddenDomains[] = {
        "init",
        "zygote",
        "webview_zygote",
        "app_zygote",
        "system_server",
    };
    for (const char* d : kForbiddenDomains) {
        if (domain == d) return true;
    }
    return false;
}

bool Error(std::string* out, const std::string& what) {
    *out = what + ": " + strerror(errno) + "\n";
    return false;
}

bool ValidateProcessAndNamespace(pid_t pid, uint64_t start, int proc_fd, const Process& p,
                                 Fd* ns_out, Fd* root_out, std::string* out) {
    if (p.start_time != start) {
        *out = "target exited or PID was reused\n";
        return false;
    }
    if (IsForbiddenProcess(p)) {
        *out = "refusing to modify a protected process mount namespace\n";
        return false;
    }
    Fd ns(openat(proc_fd, "ns/mnt", O_RDONLY | O_CLOEXEC));
    Fd root(openat(proc_fd, "root", O_RDONLY | O_DIRECTORY | O_CLOEXEC));
    Fd self(open("/proc/self/ns/mnt", O_RDONLY | O_CLOEXEC));
    Fd init(open("/proc/1/ns/mnt", O_RDONLY | O_CLOEXEC));
    if (ns.get() < 0 || root.get() < 0 || self.get() < 0 || init.get() < 0)
        return Error(out, "open namespace/root");
    if (SameNs(ns.get(), self.get()) || SameNs(ns.get(), init.get())) {
        *out = "refusing to modify the daemon or init mount namespace\n";
        return false;
    }
    // Walk the ancestor chain directly via /proc/<ppid> instead of scanning all of /proc.
    pid_t ancestor = p.ppid;
    for (int hop = 0; hop < 16 && ancestor > 1 && ancestor != pid; ++hop) {
        Fd anc_proc(open(("/proc/" + std::to_string(ancestor)).c_str(),
                         O_RDONLY | O_DIRECTORY | O_CLOEXEC));
        if (anc_proc.get() < 0) break;
        Process anc{};
        if (!ReadProcess(anc_proc.get(), ancestor, &anc)) break;
        if (IsForbiddenProcess(anc)) {
            Fd anc_ns(openat(anc_proc.get(), "ns/mnt", O_RDONLY | O_CLOEXEC));
            if (SameNs(ns.get(), anc_ns.get())) {
                *out = "refusing to modify a protected process mount namespace\n";
                return false;
            }
        }
        if (anc.ppid == ancestor) break;
        ancestor = anc.ppid;
    }
    *ns_out = std::move(ns);
    *root_out = std::move(root);
    return true;
}
}  // namespace

bool HasUnsafePathComponents(const std::string& path) {
    if (path.empty() || path.find('\0') != std::string::npos) return true;
    size_t i = 0;
    while (i < path.size()) {
        while (i < path.size() && path[i] == '/') ++i;
        size_t start = i;
        while (i < path.size() && path[i] != '/') ++i;
        if (i > start) {
            const size_t len = i - start;
            if (len == 2 && path[start] == '.' && path[start + 1] == '.') return true;
        }
    }
    return false;
}

bool IsAllowedTargetPath(const std::string& path) {
    if (HasUnsafePathComponents(path) || IsForbiddenPath(path)) return false;
    for (const char* root : {"/system", "/vendor", "/product", "/system_ext", "/odm", "/apex",
                             "/data/local/tmp", "/data/adb"}) {
        if (HasPrefix(path, root)) return true;
    }
    return IsAllowedStoragePath(path, /*allow_user_root=*/false);
}

bool IsAllowedListPath(const std::string& path) {
    if (IsAllowedTargetPath(path)) return true;
    if (HasUnsafePathComponents(path) || IsForbiddenPath(path)) return false;
    return IsAllowedStoragePath(path, /*allow_user_root=*/true);
}

bool ValidateRelativeHidePath(const std::string& raw, std::string* normalized) {
    if (raw.empty() || raw.size() > 4096 || raw[0] == '/' ||
        raw.find('\0') != std::string::npos || raw.find('\n') != std::string::npos) {
        return false;
    }
    std::string cleaned = raw;
    if (cleaned.size() > 1 && cleaned.back() == '/') cleaned.pop_back();
    if (cleaned.empty() || cleaned.back() == '/') return false;
    int depth = 0;
    size_t pos = 0;
    while (pos < cleaned.size()) {
        size_t next = cleaned.find('/', pos);
        size_t len = (next == std::string::npos) ? (cleaned.size() - pos) : (next - pos);
        if (len == 0 || len > 255) return false;
        if ((len == 1 && cleaned[pos] == '.') ||
            (len == 2 && cleaned[pos] == '.' && cleaned[pos + 1] == '.')) {
            return false;
        }
        if (++depth > 64) return false;
        if (next == std::string::npos) break;
        pos = next + 1;
    }
    if (normalized) *normalized = std::move(cleaned);
    return true;
}

bool Execute(const std::vector<std::string>& args, std::string* out) {
    const bool magic = !args.empty() && args[0] == "magic";
    const bool hide_paths = !args.empty() && args[0] == "hide-paths";
    const bool mask_dir = !args.empty() && args[0] == "mask-dir";
    const bool bind = !args.empty() && (args[0] == "bind" || args[0] == "bind-fd");
    const bool tmpfs = !args.empty() && args[0] == "tmpfs";
    const bool unmount_magic = !args.empty() && args[0] == "unmount-magic";
    const bool unmount = !args.empty() && args[0] == "unmount";
    const bool mount_id = !args.empty() && args[0] == "mount-id";
    const bool mounts = !args.empty() && args[0] == "mounts";

    bool valid_arity = false;
    if (mounts) {
        valid_arity = args.size() == 2U;
    } else if (tmpfs || mask_dir || unmount || mount_id || unmount_magic) {
        valid_arity = args.size() == 3U;
    } else if (bind || magic) {
        valid_arity = args.size() == 4U;
    } else if (hide_paths) {
        valid_arity = args.size() >= 5U && ((args.size() - 3U) % 2U == 0U);
    }

    if (!valid_arity) {
        *out =
            "usage: mounts PID:START_TICKS | bind PID:START_TICKS SOURCE TARGET | "
            "tmpfs PID:START_TICKS TARGET | mask-dir PID:START_TICKS TARGET | "
            "hide-paths PID:START_TICKS TARGET --hide REL [...] | "
            "unmount PID:START_TICKS TARGET\n";
        return false;
    }

    std::vector<std::string> hidden_rel_paths;
    if (hide_paths) {
        for (size_t i = 3; i < args.size(); i += 2) {
            if (args[i] != "--hide") {
                *out = "hide-paths expects --hide REL pairs\n";
                return false;
            }
            std::string normalized;
            if (!ValidateRelativeHidePath(args[i + 1], &normalized)) {
                *out = "invalid hidden relative path\n";
                return false;
            }
            hidden_rel_paths.push_back(std::move(normalized));
            if (hidden_rel_paths.size() > 256) {
                *out = "too many hidden relative paths (max 256)\n";
                return false;
            }
        }
    }

    size_t colon = args[1].find(':');
    uint64_t pid = 0;
    uint64_t start = 0;
    if (colon == std::string::npos || !Number(args[1].substr(0, colon), &pid) ||
        !Number(args[1].substr(colon + 1), &start) || pid < 1 || pid > INT_MAX) {
        *out = "use the PID:START_TICKS token returned by list\n";
        return false;
    }
    const pid_t target_pid = static_cast<pid_t>(pid);
    Fd proc(open(("/proc/" + std::to_string(pid)).c_str(), O_RDONLY | O_DIRECTORY | O_CLOEXEC));
    if (proc.get() < 0) return Error(out, "open target process");
    Process p{};
    if (!ReadProcess(proc.get(), target_pid, &p) || p.start_time != start) {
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
            out->append(buffer, static_cast<size_t>(n));
            if (out->size() > 256 * 1024) {
                *out = "mountinfo too large\n";
                return false;
            }
        }
        return true;
    }

    Fd ns;
    Fd root;
    if (!ValidateProcessAndNamespace(target_pid, start, proc.get(), p, &ns, &root, out)) {
        return false;
    }

    // Resolve source in the daemon's namespace and hold it across setns/chroot.
    const bool fromFd = args[0] == "bind-fd" || magic;
    Fd source(bind || magic ? (fromFd ? fcntl(3, F_DUPFD_CLOEXEC, 10)
                                      : open(args[2].c_str(), O_PATH | O_CLOEXEC))
                            : -1);
    if ((bind || magic) &&
        ((!fromFd && (args[2].empty() || args[2][0] != '/')) || source.get() < 0))
        return Error(out, "open bind source");

    Process current{};
    if (!ReadProcess(proc.get(), target_pid, &current) || current.start_time != start ||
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

    const std::string& target_arg = (bind || magic) ? args[3] : args[2];
    std::string requested = target_arg;
    if (requested.empty() || requested[0] != '/' || HasUnsafePathComponents(requested)) {
        *out = "target must be an absolute path without '..'\n";
        return false;
    }
    while (requested.size() > 1 && requested.back() == '/') requested.pop_back();
    struct stat lst{};
    if (lstat(requested.c_str(), &lst)) return Error(out, "lstat target");
    if (S_ISLNK(lst.st_mode)) {
        *out = "target mount point must not be a symlink\n";
        return false;
    }
    char resolved[PATH_MAX];
    if (!realpath(requested.c_str(), resolved)) return Error(out, "resolve absolute target");
    std::string target(resolved);
    if (!IsAllowedTargetPath(target)) {
        *out =
            "target must resolve beneath /system, /vendor, /product, /system_ext, /odm, /apex, "
            "/data/local/tmp, /data/adb, or /storage/emulated/<uid>/<subdir>\n";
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
                auto pos = line.find_first_not_of(" \t", 7);
                if (pos != std::string::npos) {
                    *out = line.substr(pos);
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
    if (hide_paths) return HidePaths(target, hidden_rel_paths, out);
    if (mask_dir) {
        struct stat dst{};
        if (stat(target.c_str(), &dst) || !S_ISDIR(dst.st_mode)) {
            *out = "mask directory target must be an existing directory\n";
            return false;
        }
        if (mount("avium_mask", target.c_str(), "tmpfs",
                  MS_RDONLY | MS_NOSUID | MS_NODEV | MS_NOEXEC,
                  "size=4k,mode=0555,context=u:object_r:avium_mountns_magic_file:s0")) {
            return Error(out, "mask directory");
        }
    } else if (bind) {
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
        if (statvfs(target.c_str(), &fs) == 0) {
            if (fs.f_flag & ST_NOEXEC) flags |= MS_NOEXEC;
            if (fs.f_flag & ST_NOATIME) flags |= MS_NOATIME;
            if (fs.f_flag & ST_NODIRATIME) flags |= MS_NODIRATIME;
            if (fs.f_flag & ST_RELATIME) flags |= MS_RELATIME;
        }
        if (mount(nullptr, target.c_str(), nullptr, flags, nullptr)) {
            int saved = errno;
            umount2(target.c_str(), MNT_DETACH);
            errno = saved;
            return Error(out, "make bind mount read-only (rollback attempted)");
        }
    } else if (tmpfs) {
        struct stat dst{};
        if (stat(target.c_str(), &dst) || !S_ISDIR(dst.st_mode)) {
            *out = "tmpfs target must be an existing directory\n";
            return false;
        }
        if (mount("avium_mountns", target.c_str(), "tmpfs", MS_NOSUID | MS_NODEV | MS_NOEXEC,
                  "size=16777216,mode=0755,context=u:object_r:avium_mountns_magic_file:s0"))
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
