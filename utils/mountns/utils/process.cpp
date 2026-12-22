// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0
#include <dirent.h>
#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>

#include <algorithm>
#include <cerrno>
#include <cstdlib>
#include <fstream>
#include <map>
#include <sstream>

#include "mountns_utils.h"

namespace avium::mountns {
static std::string ReadAt(int dir, const char* path) {
    int fd = openat(dir, path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return {};
    std::string data;
    char buffer[4096];
    ssize_t n;
    while ((n = read(fd, buffer, sizeof(buffer))) != 0) {
        if (n < 0) {
            if (errno == EINTR) continue;
            data.clear();
            break;
        }
        data.append(buffer, static_cast<size_t>(n));
        if (data.size() > 1024 * 1024) {
            data.clear();
            break;
        }
    }
    close(fd);
    return data;
}
static std::map<unsigned, std::string> Packages() {
    std::ifstream file("/data/system/packages.list");
    std::map<unsigned, std::string> packages;
    std::string line, name;
    unsigned uid;
    while (std::getline(file, line)) {
        std::istringstream in(line);
        if (!(in >> name >> uid)) continue;
        auto& names = packages[uid % 100000];
        if (!names.empty()) names += ',';
        names += name;
    }
    return packages;
}
bool ReadProcess(int proc_fd, pid_t pid, Process* out) {
    Process p{};
    p.pid = pid;
    p.ppid = 0;
    struct stat ns{};
    if (fstatat(proc_fd, "ns/mnt", &ns, 0) == 0)
        p.mount_namespace = std::to_string(ns.st_dev) + ":" + std::to_string(ns.st_ino);
    std::string stat = ReadAt(proc_fd, "stat");
    auto end = stat.rfind(')');
    if (end == std::string::npos) return false;
    std::istringstream fields(stat.substr(end + 1));
    std::string value;
    for (int field = 3; field <= 22; ++field) {
        if (!(fields >> value)) return false;
    }
    char* tail;
    errno = 0;
    p.start_time = strtoull(value.c_str(), &tail, 10);
    if (errno || *tail) return false;
    std::istringstream status(ReadAt(proc_fd, "status"));
    bool found_uid = false;
    bool found_ppid = false;
    while (std::getline(status, value)) {
        if (value.compare(0, 4, "Uid:") == 0) {
            std::istringstream uid(value.substr(4));
            found_uid = static_cast<bool>(uid >> p.uid);
        } else if (value.compare(0, 5, "PPid:") == 0) {
            std::istringstream ppid(value.substr(5));
            found_ppid = static_cast<bool>(ppid >> p.ppid);
        }
        if (found_uid && found_ppid) break;
    }
    if (!found_uid) return false;
    p.name = ReadAt(proc_fd, "cmdline");
    p.name.resize(p.name.find('\0') == std::string::npos ? p.name.size() : p.name.find('\0'));
    p.context = ReadAt(proc_fd, "attr/current");
    while (!p.context.empty() && (p.context.back() == '\n' || p.context.back() == '\0'))
        p.context.pop_back();
    if (p.name.empty()) {
        p.name = ReadAt(proc_fd, "comm");
        if (!p.name.empty() && p.name.back() == '\n') p.name.pop_back();
    }
    if (p.name.empty()) return false;
    // Bound individual Parcelable size, including processes with unusual argv[0].
    p.name.resize(std::min(p.name.size(), size_t{4096}));
    p.context.resize(std::min(p.context.size(), size_t{512}));
    *out = std::move(p);
    return true;
}
std::vector<Process> GetProcesses() {
    auto packages = Packages();
    DIR* dir = opendir("/proc");
    if (!dir) return {};
    std::vector<Process> processes;
    while (dirent* entry = readdir(dir)) {
        char* end;
        long pid = strtol(entry->d_name, &end, 10);
        if (*end || pid <= 0 || pid > INT32_MAX) continue;
        int fd = openat(dirfd(dir), entry->d_name, O_DIRECTORY | O_RDONLY | O_CLOEXEC);
        if (fd < 0) continue;
        Process p;
        if (ReadProcess(fd, static_cast<pid_t>(pid), &p)) {
            p.packages = packages[p.uid % 100000];
            processes.push_back(std::move(p));
        }
        close(fd);
    }
    closedir(dir);
    std::sort(processes.begin(), processes.end(),
              [](const auto& a, const auto& b) { return a.pid < b.pid; });
    return processes;
}
}  // namespace avium::mountns
