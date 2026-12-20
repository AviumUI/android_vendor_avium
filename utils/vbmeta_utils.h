/*
 * Copyright (C) 2026 The AviumUI Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

#pragma once

#include <cstdint>
#include <string>

namespace avium {
namespace utils {

struct VbmetaBootProps {
    std::string digest;               // 64 lowercase hex chars (empty only if disabled)
    std::string size;                 // full partition BLKGETSIZE64 in bytes (or empty if unavailable)
    std::string avb_version;          // e.g. "1.0" or parsed "<major>.<minor>"
    std::string hash_alg;             // "sha256"
    std::string invalidate_on_error;  // "yes"
    bool persist_digest = false;      // true if digest should be persisted to persist.sys.vbmeta.digest
};

bool IsValidVbmetaDigest(const std::string& digest);

bool ComputeAvbVbmetaDigest(const std::string& block_dir,
                            const std::string& slot_suffix,
                            std::string* out_digest,
                            std::string* out_avb_version = nullptr);

uint64_t GetVbmetaPartitionSize(const std::string& block_dir,
                                const std::string& slot_suffix);

std::string GenerateFallbackVbmetaDigest();

VbmetaBootProps ResolveVbmetaBootProps(const std::string& current_digest,
                                       const std::string& persisted_digest,
                                       const std::string& slot_suffix,
                                       const std::string& block_dir = "/dev/block/by-name");

}  // namespace utils
}  // namespace avium
