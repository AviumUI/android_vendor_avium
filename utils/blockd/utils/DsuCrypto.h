// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0
#pragma once

#include <linux/fscrypt.h>

#include <cstdint>
#include <string>
#include <vector>

namespace avium::blockd::utils {

struct InstalledFscryptKey {
    struct fscrypt_key_specifier spec {};
};

struct DsuMetadataCryptResult {
    bool encrypted = false;
    std::string dmName;
    std::string cryptoBlkDev;
    bool useHwWrappedKey = false;
};

struct DsuFbeUnlockResult {
    bool unlocked = false;
    bool ceLocked = false;
    bool usesWeaver = false;
    std::string errorMessage;
    std::vector<InstalledFscryptKey> installedKeys;
};

// Detects whether the DSU slot's userdata_gsi is metadata-encrypted (dm-default-key).
// If encrypted, unwraps the metadata key via Keystore2 (VOLD_NAMESPACE=100),
// auto-detects cipher/options from the live host "userdata" dm-default-key table,
// and creates dm-default-key device "avium-blockd-dsu-<slot>-userdata-crypt".
// If not encrypted, sets out->encrypted = false and out->cryptoBlkDev = rawBlkDev.
bool SetupDsuMetadataCrypt(const std::string& slot, const std::string& rawBlkDev,
                           DsuMetadataCryptResult* out, std::string* outError);

// Removes a dm-default-key device created by SetupDsuMetadataCrypt.
void TeardownDsuMetadataCrypt(const std::string& dmName);

// Returns true if host /data in /proc/mounts has the "inlinecrypt" mount option.
bool HostDataUsesInlineCrypt();

// Unlocks DSU userdata_gsi FBE keys (DE system, DE user, CE user) on mountPoint
// and verifies that <mountPoint>/media/<userId> is readable and unlocked.
// Never logs secret or key material; zeroes all sensitive buffers before returning.
DsuFbeUnlockResult UnlockDsuFbeKeys(const std::string& mountPoint, int32_t userId,
                                    const std::string& secret, bool defaultHwWrappedKey);

// Best-effort eviction of previously installed fscrypt keys from mountPoint.
void EvictDsuFbeKeys(const std::string& mountPoint,
                     const std::vector<InstalledFscryptKey>& keys);

// Computes a deterministic valid hex UUID ("D500-XXXX") for a DSU slot + userId.
std::string ComputeDsuExternalUuid(const std::string& slot, int32_t userId);

}  // namespace avium::blockd::utils
