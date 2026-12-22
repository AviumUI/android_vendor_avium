// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0
package org.avium.blockd;

import org.avium.blockd.DsuPartitionInfo;

parcelable DsuSlotInfo {
    @utf8InCpp String slot;
    boolean active;
    boolean running;
    boolean enabled;
    DsuPartitionInfo[] partitions;
    boolean userdataExternalMounted;
    @utf8InCpp String userdataExternalVolId;
    @utf8InCpp String userdataExternalUuid;
    @utf8InCpp String userdataExternalPath;
}
