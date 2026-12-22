// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0
package org.avium.blockd;

parcelable BlockDeviceInfo {
    @utf8InCpp String name;
    @utf8InCpp String devPath;
    @utf8InCpp String kind;
    @utf8InCpp String dmName;
    @utf8InCpp String dmUuid;
    @utf8InCpp String byNameAlias;
    @utf8InCpp String backingFile;
    @utf8InCpp String fsType;
    long sizeBytes;
    boolean readOnly;
    boolean isManaged;
    boolean isDsu;
    @utf8InCpp String[] slaves;
    @utf8InCpp String[] holders;
}
