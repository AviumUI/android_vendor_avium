// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0
#include <android-base/logging.h>
#include <binder/IPCThreadState.h>
#include <binder/IServiceManager.h>
#include <binder/ProcessState.h>

#include "BlockService.h"

int main(int, char** argv) {
    android::base::InitLogging(argv, android::base::LogdLogger(android::base::SYSTEM));
    auto service = android::sp<avium::blockd::BlockService>::make();
    if (!service->Init()) {
        LOG(ERROR) << "avium_blockd initialization failed; leaving existing resources untouched";
        return 1;
    }
    auto status =
        android::defaultServiceManager()->addService(android::String16("avium.blockd"), service);
    if (status != android::OK) {
        LOG(ERROR) << "Cannot register avium.blockd: " << status;
        return 1;
    }
    android::ProcessState::self()->startThreadPool();
    android::IPCThreadState::self()->joinThreadPool();
    return 1;
}
