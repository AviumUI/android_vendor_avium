// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0
#pragma once
#include <sys/types.h>

#include <cstdint>
#include <string>
#include <vector>

namespace avium::mountns {
struct Process {
    pid_t pid;
    uid_t uid;
    uint64_t start_time;
    std::string name, packages, context, mount_namespace;
};
bool ReadProcess(int proc_fd, pid_t pid, Process* out);
std::vector<Process> GetProcesses();
// Called in a disposable worker only. Never setns() in the listening daemon.
bool MagicMount(int source_fd, const std::string& target, std::string* error);
bool Execute(const std::vector<std::string>& args, std::string* result);
}  // namespace avium::mountns
