// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0
#include "MountNamespaceService.h"

#include <android-base/parseint.h>
#include <android-base/unique_fd.h>
#include <binder/IPCThreadState.h>
#include <dirent.h>
#include <fcntl.h>
#include <poll.h>
#include <private/android_filesystem_config.h>
#include <signal.h>
#include <spawn.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <unistd.h>

#include <algorithm>
#include <cerrno>
#include <chrono>
#include <climits>
#include <cstdlib>
#include <cstring>
#include <sstream>

#include "utils/mountns_utils.h"

extern char** environ;
namespace avium::mountns {
using android::base::unique_fd;
using android::binder::Status;
namespace {
Status CheckCaller() {
    uid_t uid = android::IPCThreadState::self()->getCallingUid();
    if (uid != AID_ROOT && uid != AID_SYSTEM)
        return Status::fromExceptionCode(Status::EX_SECURITY, "root or system UID required");
    return Status::ok();
}
std::string Token(int32_t pid, int64_t start) {
    return std::to_string(pid) + ":" + std::to_string(start);
}
}  // namespace
Status MountNamespaceService::listProcesses(int32_t startAfterPid, int32_t maxCount,
                                            std::vector<org::avium::mountns::ProcessInfo>* result) {
    auto status = CheckCaller();
    if (!status.isOk()) return status;
    if (startAfterPid < 0 || maxCount < 1 || maxCount > 64)
        return Status::fromExceptionCode(Status::EX_ILLEGAL_ARGUMENT, "invalid page range");
    result->clear();
    for (const auto& p : GetProcesses()) {
        if (p.pid <= startAfterPid) continue;
        if (result->size() == static_cast<size_t>(maxCount)) break;
        org::avium::mountns::ProcessInfo process;
        process.mountNamespaceId = p.mount_namespace;
        process.pid = p.pid;
        process.uid = p.uid;
        process.userId = p.uid / AID_USER_OFFSET;
        process.startTimeTicks = p.start_time;
        process.processName = p.name;
        process.selinuxContext = p.context;
        std::istringstream names(p.packages);
        std::string name;
        while (std::getline(names, name, ',')) process.uidPackages.push_back(name);
        result->push_back(std::move(process));
    }
    return Status::ok();
}
Status MountNamespaceService::getMountId(int32_t pid, int64_t start, const std::string& target,
                                         int64_t* result) {
    std::string text;
    auto status = Run({"mount-id", Token(pid, start), target}, &text);
    if (!status.isOk()) return status;
    if (!android::base::ParseInt(text, result, int64_t{1}))
        return Status::fromServiceSpecificError(EIO, "invalid mount ID from worker");
    return Status::ok();
}
Status MountNamespaceService::getMountInfo(int32_t pid, int64_t start, std::string* result) {
    return Run({"mounts", Token(pid, start)}, result);
}
Status MountNamespaceService::bindMount(int32_t pid, int64_t start, const std::string& source,
                                        const std::string& target) {
    std::string result;
    return Run({"bind", Token(pid, start), source, target}, &result);
}
Status MountNamespaceService::bindMountFromFd(int32_t pid, int64_t start,
                                              const android::os::ParcelFileDescriptor& source,
                                              const std::string& target) {
    std::string result;
    if (source.get() < 0)
        return Status::fromExceptionCode(Status::EX_ILLEGAL_ARGUMENT, "invalid source fd");
    return Run({"bind-fd", Token(pid, start), "3", target}, &result, source.get());
}
Status MountNamespaceService::magicMount(int32_t pid, int64_t start,
                                         const android::os::ParcelFileDescriptor& source,
                                         const std::string& target) {
    std::string result;
    if (source.get() < 0)
        return Status::fromExceptionCode(Status::EX_ILLEGAL_ARGUMENT, "invalid source fd");
    return Run({"magic", Token(pid, start), "3", target}, &result, source.get());
}
Status MountNamespaceService::mountTmpfs(int32_t pid, int64_t start, const std::string& target) {
    std::string result;
    return Run({"tmpfs", Token(pid, start), target}, &result);
}
Status MountNamespaceService::unmountMagic(int32_t pid, int64_t start, const std::string& target) {
    std::string result;
    return Run({"unmount-magic", Token(pid, start), target}, &result);
}
Status MountNamespaceService::unmount(int32_t pid, int64_t start, const std::string& target) {
    std::string result;
    return Run({"unmount", Token(pid, start), target}, &result);
}
Status MountNamespaceService::hidePaths(int32_t pid, int64_t startTimeTicks,
                                        const std::string& targetDir,
                                        const std::vector<std::string>& hiddenRelativePaths) {
    auto status = CheckCaller();
    if (!status.isOk()) return status;
    if (hiddenRelativePaths.empty() || hiddenRelativePaths.size() > 256) {
        return Status::fromExceptionCode(Status::EX_ILLEGAL_ARGUMENT,
                                         "hiddenRelativePaths must contain 1..256 entries");
    }
    std::vector<std::string> args{"hide-paths", Token(pid, startTimeTicks), targetDir};
    size_t total_bytes = targetDir.size();
    for (const auto& raw : hiddenRelativePaths) {
        std::string normalized;
        if (!ValidateRelativeHidePath(raw, &normalized)) {
            return Status::fromExceptionCode(Status::EX_ILLEGAL_ARGUMENT,
                                             "invalid hidden relative path");
        }
        total_bytes += normalized.size() + 8;
        if (total_bytes > 64 * 1024) {
            return Status::fromExceptionCode(Status::EX_ILLEGAL_ARGUMENT,
                                             "hiddenRelativePaths total size too large");
        }
        args.push_back("--hide");
        args.push_back(std::move(normalized));
    }
    std::string result;
    return Run(args, &result);
}
Status MountNamespaceService::maskDirectory(int32_t pid, int64_t startTimeTicks,
                                            const std::string& targetDir) {
    std::string result;
    return Run({"mask-dir", Token(pid, startTimeTicks), targetDir}, &result);
}
Status MountNamespaceService::listDirectory(const std::string& path,
                                            std::vector<std::string>* result) {
    auto status = CheckCaller();
    if (!status.isOk()) return status;
    result->clear();
    if (path.empty() || path.size() > 4096 || path[0] != '/' || HasUnsafePathComponents(path)) {
        return Status::fromExceptionCode(Status::EX_ILLEGAL_ARGUMENT,
                                         "path must be an absolute path without '..'");
    }
    char resolved[PATH_MAX];
    if (!realpath(path.c_str(), resolved)) {
        return Status::fromServiceSpecificError(errno, strerror(errno));
    }
    std::string canonical(resolved);
    if (!IsAllowedListPath(canonical)) {
        return Status::fromExceptionCode(Status::EX_ILLEGAL_ARGUMENT, "directory is not allowed");
    }
    unique_fd dir_fd(open(canonical.c_str(), O_RDONLY | O_DIRECTORY | O_CLOEXEC));
    if (!dir_fd.ok()) {
        return Status::fromServiceSpecificError(errno, strerror(errno));
    }
    DIR* dir = fdopendir(dir_fd.get());
    if (!dir) {
        return Status::fromServiceSpecificError(errno, strerror(errno));
    }
    (void)dir_fd.release();
    std::vector<std::string> dirs;
    std::vector<std::string> files;
    constexpr size_t kMaxScanEntries = 20000;
    constexpr size_t kMaxReturnEntries = 512;
    size_t scanned = 0;
    errno = 0;
    while (dirent* entry = readdir(dir)) {
        std::string name(entry->d_name);
        if (name == "." || name == "..") {
            errno = 0;
            continue;
        }
        if (++scanned > kMaxScanEntries) break;
        bool is_dir = false;
        if (entry->d_type == DT_DIR) {
            is_dir = true;
        } else if (entry->d_type == DT_UNKNOWN) {
            struct stat st{};
            if (fstatat(dirfd(dir), name.c_str(), &st, AT_SYMLINK_NOFOLLOW) == 0 &&
                S_ISDIR(st.st_mode)) {
                is_dir = true;
            }
        }
        if (is_dir) {
            dirs.push_back(std::move(name));
        } else {
            files.push_back(std::move(name));
        }
        errno = 0;
    }
    int saved = errno;
    closedir(dir);
    if (saved != 0) {
        return Status::fromServiceSpecificError(saved, strerror(saved));
    }
    std::sort(dirs.begin(), dirs.end());
    std::sort(files.begin(), files.end());
    result->reserve(std::min(dirs.size() + files.size(), kMaxReturnEntries));
    for (const auto& d : dirs) {
        if (result->size() >= kMaxReturnEntries) break;
        result->push_back(d + "/");
    }
    for (auto& f : files) {
        if (result->size() >= kMaxReturnEntries) break;
        result->push_back(std::move(f));
    }
    return Status::ok();
}
Status MountNamespaceService::Run(const std::vector<std::string>& args, std::string* result,
                                  int sourceFd) {
    auto status = CheckCaller();
    if (!status.isOk()) return status;
    for (const auto& arg : args) {
        if (arg.size() > 4096 || arg.find('\0') != std::string::npos)
            return Status::fromExceptionCode(Status::EX_ILLEGAL_ARGUMENT, "invalid argument");
    }
    std::lock_guard<std::mutex> lock(operation_mutex_);
    int fds[2];
    if (pipe2(fds, O_CLOEXEC)) return Status::fromServiceSpecificError(errno, "pipe2");
    unique_fd reader(fds[0]), writer(fds[1]);
    // exec a fresh worker: no allocator locks or Binder state inherited after
    // fork.
    std::vector<std::string> storage{"/system_ext/bin/avium_mountns", "--worker"};
    storage.insert(storage.end(), args.begin(), args.end());
    std::vector<char*> argv;
    for (auto& arg : storage) argv.push_back(arg.data());
    argv.push_back(nullptr);
    posix_spawn_file_actions_t actions;
    int error = posix_spawn_file_actions_init(&actions);
    if (error) return Status::fromServiceSpecificError(error, "spawn actions");
    error = posix_spawn_file_actions_adddup2(&actions, writer.get(), STDOUT_FILENO);
    // Duplicate the caller FD away from fd 3 first, so dup2 also clears CLOEXEC
    // when Binder happened to deliver its descriptor as fd 3.
    unique_fd inherited(sourceFd >= 0 ? fcntl(sourceFd, F_DUPFD_CLOEXEC, 10) : -1);
    if (!error && sourceFd >= 0) {
        if (!inherited.ok())
            error = errno;
        else
            error = posix_spawn_file_actions_adddup2(&actions, inherited.get(), 3);
    }
    pid_t child = -1;
    if (!error)
        error = posix_spawn(&child, storage[0].c_str(), &actions, nullptr, argv.data(), environ);
    posix_spawn_file_actions_destroy(&actions);
    if (error) return Status::fromServiceSpecificError(error, "spawn worker");
    writer.reset();
    result->clear();
    auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(20);
    bool failed = false;
    for (;;) {
        auto remaining = std::chrono::duration_cast<std::chrono::milliseconds>(
                             deadline - std::chrono::steady_clock::now())
                             .count();
        if (remaining <= 0) {
            failed = true;
            break;
        }
        pollfd poll_fd{reader.get(), POLLIN, 0};
        int ready = poll(&poll_fd, 1, static_cast<int>(remaining));
        if (ready < 0 && errno == EINTR) continue;
        if (ready <= 0) {
            failed = true;
            break;
        }
        char buffer[8192];
        ssize_t n = read(reader.get(), buffer, sizeof(buffer));
        if (n < 0 && errno == EINTR) continue;
        if (n < 0) {
            failed = true;
            break;
        }
        if (!n) break;
        result->append(buffer, static_cast<size_t>(n));
        // Leave room for other transactions in Binder's shared buffer.
        if (result->size() > 256 * 1024) {
            failed = true;
            break;
        }
    }
    if (failed) kill(child, SIGKILL);
    int child_status = 0;
    pid_t waited;
    do {
        waited = waitpid(child, &child_status, 0);
    } while (waited < 0 && errno == EINTR);
    if (failed || waited < 0 || !WIFEXITED(child_status))
        return Status::fromServiceSpecificError(
            EIO, "worker failed/timed out; inspect mounts before retrying");
    if (WEXITSTATUS(child_status)) return Status::fromServiceSpecificError(EIO, result->c_str());
    return Status::ok();
}
}  // namespace avium::mountns
