// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0
package org.avium.blockd;
/** A service-owned resource. Never contains dm-crypt table parameters or keys. */
parcelable ResourceInfo {
    @utf8InCpp String id;
    @utf8InCpp String kind;
    @utf8InCpp String path;
    @utf8InCpp String[] dependencies;
    long sizeBytes;
    boolean readOnly;
    @utf8InCpp String mountPath;
    @utf8InCpp String status;
}
