// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0
package org.avium.mountns;

/** A snapshot of one running Linux process (native or Android app). Shared UID packages are candidates,
 * not an assertion that every package owns this particular process. */
parcelable ProcessInfo {
    /** Mount namespace identity, empty when inaccessible. */
    @utf8InCpp String mountNamespaceId;
    int pid;
    int uid;
    int userId;
    /** /proc/PID/stat starttime, in clock ticks since boot; prevents PID reuse. */
    long startTimeTicks;
    @utf8InCpp String processName;
    @utf8InCpp String[] uidPackages;
    @utf8InCpp String selinuxContext;
}
