// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0
#include <android-base/file.h>
#include <android-base/logging.h>
#include <binder/IPCThreadState.h>
#include <binder/IServiceManager.h>
#include <binder/ProcessState.h>
#include <signal.h>
#include <unistd.h>

#include <cstring>

#include "MountNamespaceService.h"
#include "MountNamespaceConstants.h"
#include "utils/mountns_utils.h"

int main(int argc, char** argv) {
    android::base::InitLogging(argv, android::base::LogdLogger(android::base::SYSTEM));
    if (argc > 2 && !strcmp(argv[1], "--worker")) {
        if (getuid() != 0) return 1;
        alarm(20);
        std::string result;
        bool ok = avium::mountns::Execute(std::vector<std::string>(argv + 2, argv + argc), &result);
        if (!android::base::WriteStringToFd(result, STDOUT_FILENO)) return 1;
        return ok ? 0 : 1;
    }
    if (argc != 1) return 1;
    auto service = android::sp<avium::mountns::MountNamespaceService>::make();
    auto status = android::defaultServiceManager()->addService(
        android::String16(avium::mountns::kServiceName), service);
    if (status != android::OK) {
        LOG(ERROR) << "Cannot register mount namespace service: " << status;
        return 1;
    }
    android::ProcessState::self()->startThreadPool();
    android::IPCThreadState::self()->joinThreadPool();
    return 1;
}
