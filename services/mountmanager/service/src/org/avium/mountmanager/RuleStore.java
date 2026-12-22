// SPDX-License-Identifier: Apache-2.0
package org.avium.mountmanager;

import android.util.AtomicFile;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;

final class RuleStore {
    private final AtomicFile file;

    RuleStore(File directory) {
        file = new AtomicFile(new File(directory, "rules.json"));
    }

    ArrayList<MountRule> load() throws Exception {
        ArrayList<MountRule> result = new ArrayList<>();
        if (!file.getBaseFile().exists()) return result;
        JSONArray array = new JSONArray(new String(file.readFully(), StandardCharsets.UTF_8));
        for (int i = 0; i < array.length(); i++) {
            JSONObject o = array.getJSONObject(i);
            MountRule r = new MountRule();
            r.id = o.getString("id");
            r.packageName = o.getString("package");
            r.userId = o.getInt("user");
            r.mode = o.getString("mode");
            r.assetId = o.optString("asset", "");
            r.target = o.getString("target");
            r.relativePath = o.optString("relative", "");
            r.filesystem = o.optString("filesystem", "ext4");
            r.extra = o.optString("extra", "");
            r.enabled = o.optBoolean("enabled", true);
            r.status = r.enabled ? "等待扫描" : "已停用";
            r.appliedPidCount = 0;
            result.add(r);
        }
        return result;
    }

    void save(ArrayList<MountRule> rules) throws Exception {
        JSONArray array = new JSONArray();
        for (MountRule r : rules)
            array.put(
                    new JSONObject()
                            .put("id", r.id == null ? "" : r.id)
                            .put("package", r.packageName == null ? "" : r.packageName)
                            .put("user", r.userId)
                            .put("mode", r.mode == null ? "" : r.mode)
                            .put("asset", r.assetId == null ? "" : r.assetId)
                            .put("target", r.target == null ? "" : r.target)
                            .put("relative", r.relativePath == null ? "" : r.relativePath)
                            .put("filesystem", r.filesystem == null ? "" : r.filesystem)
                            .put("extra", r.extra == null ? "" : r.extra)
                            .put("enabled", r.enabled));
        FileOutputStream stream = file.startWrite();
        try {
            stream.write(array.toString().getBytes(StandardCharsets.UTF_8));
            file.finishWrite(stream);
        } catch (Exception e) {
            file.failWrite(stream);
            throw e;
        }
    }
}
