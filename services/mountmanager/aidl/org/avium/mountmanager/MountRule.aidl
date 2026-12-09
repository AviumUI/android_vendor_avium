// SPDX-License-Identifier: Apache-2.0
package org.avium.mountmanager;
parcelable MountRule {
    String id;
    String packageName;
    int userId;
    // "magic" merges an imported document tree; "block" binds an image subtree.
    String mode;
    String assetId;
    String target;
    String relativePath;
    String filesystem;
    boolean enabled;
    String status;
}
