// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0
package org.avium.blockd;

parcelable DmTargetInfo {
    long startSector;
    long numSectors;
    @utf8InCpp String targetType;
    @utf8InCpp String summary;
}
