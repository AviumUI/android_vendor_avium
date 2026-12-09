// SPDX-License-Identifier: Apache-2.0
package org.avium.mountmanager;
import org.avium.mountmanager.AppEntry;
import org.avium.mountmanager.MountRule;
import org.avium.mountmanager.ServiceState;
import android.net.Uri;
interface IMountManager {
    ServiceState getState();
    // Current foreground user's installed apps, optionally restricted to running apps.
    AppEntry[] listApps(boolean runningOnly, String afterPackage, int maxCount);
    MountRule[] listRules();
    // pid=0 chooses a running process of the selected foreground-user package.
    String getMountView(String packageName, int pid);
    // Async import; returns asset ID. Query asset status before saving a rule.
    String importAsset(in Uri uri, boolean image);
    String getAssetStatus(String assetId);
    void saveRule(in MountRule rule);
    void deleteRule(String ruleId);
    void applyNow();
}
