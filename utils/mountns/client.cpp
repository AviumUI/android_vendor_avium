// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0
#include <android-base/parseint.h>
#include <binder/IServiceManager.h>
#include <org/avium/mountns/IMountNamespaceService.h>

#include <cstdio>
#include <string>
#include <vector>

#include "MountNamespaceConstants.h"

int main(int argc, char** argv) {
    auto usage = [] {
        fprintf(stderr,
                "avium_mountnsctl list\n"
                "avium_mountnsctl ls PATH\n"
                "avium_mountnsctl mounts PID:START_TICKS\n"
                "avium_mountnsctl bind PID:START_TICKS SOURCE TARGET\n"
                "avium_mountnsctl tmpfs PID:START_TICKS TARGET\n"
                "avium_mountnsctl mask-dir PID:START_TICKS TARGET\n"
                "avium_mountnsctl hide-paths PID:START_TICKS TARGET REL_PATH [REL_PATH...]\n"
                "avium_mountnsctl unmount-magic PID:START_TICKS TARGET\n"
                "avium_mountnsctl unmount PID:START_TICKS TARGET\n");
        return 1;
    };
    if (argc < 2) return usage();
    std::string command(argv[1]);
    int32_t pid = 0;
    int64_t start = 0;
    if (command != "list" && command != "ls") {
        if (argc < 3) return usage();
        std::string token(argv[2]);
        size_t colon = token.find(':');
        if (colon == std::string::npos ||
            !android::base::ParseInt(token.substr(0, colon), &pid, 1) ||
            !android::base::ParseInt(token.substr(colon + 1), &start, int64_t{0}))
            return usage();
    }
    auto binder = android::defaultServiceManager()->checkService(
        android::String16(avium::mountns::kServiceName));
    auto service = android::interface_cast<org::avium::mountns::IMountNamespaceService>(binder);
    if (!service) {
        fprintf(stderr, "avium.mountns is unavailable\n");
        return 1;
    }
    android::binder::Status status;
    if (command == "list" && argc == 2) {
        int32_t after = 0;
        puts("PID:START_TICKS\tUID\tUSER\tPROCESS\tUID_PACKAGES\tCONTEXT");
        do {
            std::vector<org::avium::mountns::ProcessInfo> processes;
            status = service->listProcesses(after, 64, &processes);
            if (!status.isOk() || processes.empty()) break;
            for (const auto& process : processes) {
                std::string packages;
                for (const auto& name : process.uidPackages) {
                    if (!packages.empty()) packages += ',';
                    packages += name;
                }
                printf("%d:%lld\t%d\t%d\t%s\t%s\t%s\n", process.pid,
                       static_cast<long long>(process.startTimeTicks), process.uid, process.userId,
                       process.processName.c_str(), packages.c_str(),
                       process.selinuxContext.c_str());
                after = process.pid;
            }
        } while (true);
    } else if (command == "ls" && argc == 3) {
        std::vector<std::string> entries;
        status = service->listDirectory(argv[2], &entries);
        if (status.isOk()) {
            for (const auto& entry : entries) puts(entry.c_str());
        }
    } else if (command == "mounts" && argc == 3) {
        std::string mounts;
        status = service->getMountInfo(pid, start, &mounts);
        if (status.isOk()) fputs(mounts.c_str(), stdout);
    } else if (command == "bind" && argc == 5) {
        status = service->bindMount(pid, start, argv[3], argv[4]);
    } else if (command == "tmpfs" && argc == 4) {
        status = service->mountTmpfs(pid, start, argv[3]);
    } else if (command == "mask-dir" && argc == 4) {
        status = service->maskDirectory(pid, start, argv[3]);
    } else if (command == "hide-paths" && argc >= 5) {
        std::vector<std::string> rels(argv + 4, argv + argc);
        status = service->hidePaths(pid, start, argv[3], rels);
    } else if (command == "unmount-magic" && argc == 4) {
        status = service->unmountMagic(pid, start, argv[3]);
    } else if (command == "unmount" && argc == 4) {
        status = service->unmount(pid, start, argv[3]);
    } else
        return usage();
    if (!status.isOk()) {
        fprintf(stderr, "%s\n", status.toString8().c_str());
        return 1;
    }
    return 0;
}
