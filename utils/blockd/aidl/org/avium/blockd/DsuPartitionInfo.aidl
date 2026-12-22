// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0
package org.avium.blockd;

parcelable DsuPartitionInfo {
    @utf8InCpp String slot;
    @utf8InCpp String name;
    boolean mapped;
    @utf8InCpp String blockDevice;
    @utf8InCpp String verityDevice;
    @utf8InCpp String mountPath;
    @utf8InCpp String fsType;
    long sizeBytes;
    boolean readOnly;
    boolean hasAvbHashtree;
    boolean inUseByRunningDsu;
}
