// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0
package org.avium.blockd;
parcelable CryptConfig {
    @utf8InCpp String device;
    @utf8InCpp String cipher = "aes-xts-plain64";
    /** Raw key, not hex text; not persisted by the service. */
    byte[] key;
    long sectors;
    long offsetSectors;
    long ivOffsetSectors;
    boolean readOnly;
}
