// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0
package org.avium.blockd;

parcelable AvbVerityInfo {
    boolean hasAvbFooter;
    boolean hasHashtree;
    @utf8InCpp String devicePath;
    long imageSize;
    long treeOffset;
    long treeSize;
    int dataBlockSize;
    int hashBlockSize;
    @utf8InCpp String hashAlgorithm;
    @utf8InCpp String rootDigest;
    @utf8InCpp String salt;
    long fecOffset;
    long fecSize;
    int fecNumRoots;
    @utf8InCpp String message;
}
