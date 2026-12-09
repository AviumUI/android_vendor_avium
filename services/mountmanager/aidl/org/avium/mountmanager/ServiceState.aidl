// SPDX-License-Identifier: Apache-2.0
package org.avium.mountmanager;
parcelable ServiceState {
    boolean mountnsAvailable;
    boolean blockdAvailable;
    boolean ready;
    String message;
    long lastScanMillis;
}
