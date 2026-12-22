// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0
#pragma once

#include <org/avium/blockd/AvbVerityInfo.h>

#include <cstdint>
#include <string>

namespace avium::blockd::utils {

struct ParsedAvbHashtree {
    org::avium::blockd::AvbVerityInfo info;
    uint32_t dmVerityVersion = 1;
    uint32_t flags = 0;
    uint64_t deviceSize = 0;
};

// Inspects an AVB2 footer, vbmeta header, and hashtree descriptor on a safe
// block device (/dev/block/dm-* or /dev/block/loop*) or managed image file.
// Returns false only on unreadable/invalid path or I/O failure.
bool ParseAvbHashtree(const std::string& path, ParsedAvbHashtree* out);

}  // namespace avium::blockd::utils
