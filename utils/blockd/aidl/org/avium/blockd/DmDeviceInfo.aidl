// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0
package org.avium.blockd;

import org.avium.blockd.DmTargetInfo;

parcelable DmDeviceInfo {
    @utf8InCpp String name;
    @utf8InCpp String devPath;
    @utf8InCpp String uuid;
    long sizeBytes;
    boolean readOnly;
    boolean suspended;
    boolean managed;
    @utf8InCpp String verityState;
    DmTargetInfo[] targets;
}
