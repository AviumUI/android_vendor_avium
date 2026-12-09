// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0
package org.avium.blockd;
parcelable VerityConfig {
    @utf8InCpp String dataDevice;
    @utf8InCpp String hashDevice;
    int version = 1;
    int dataBlockSize = 4096;
    int hashBlockSize = 4096;
    long dataBlocks;
    long hashStartBlock;
    @utf8InCpp String algorithm = "sha256";
    @utf8InCpp String rootDigest;
    /** Hex salt; empty means no salt. The caller supplies a prebuilt hash tree. */
    @utf8InCpp String salt;
}
