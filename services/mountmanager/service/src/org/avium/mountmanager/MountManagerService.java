// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0
package org.avium.mountmanager;

import android.app.ActivityManager;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Binder;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.ServiceManager;
import android.os.UserHandle;
import android.provider.Settings;
import android.util.AtomicFile;
import android.util.Log;

import org.avium.blockd.IBlockService;
import org.avium.blockd.ResourceInfo;
import org.avium.mountns.IMountNamespaceService;
import org.avium.mountns.ProcessInfo;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** All orchestration runs serially outside Binder and UI threads. */
public final class MountManagerService extends Service {
    private static final String PERMISSION = "org.avium.permission.MANAGE_MOUNT_VIEWS";
    private final java.util.concurrent.ExecutorService imports =
            Executors.newSingleThreadExecutor();
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor();
    private ArrayList<MountRule> rules = new ArrayList<>();
    private RuleStore store;
    private AssetStore assets;
    private AtomicFile journal;
    private JSONObject applied;
    private volatile boolean ready;
    private volatile String message = "初始化";
    private volatile long lastScan;
    private IBlockService block;
    private IMountNamespaceService mountns;

    @Override
    public void onCreate() {
        super.onCreate();
        worker.execute(
                () -> {
                    try {
                        assets = new AssetStore(createDeviceProtectedStorageContext());
                        store = new RuleStore(getFilesDir());
                        rules = store.load();
                        journal = new AtomicFile(new File(getFilesDir(), "applied.json"));
                        JSONObject saved =
                                journal.getBaseFile().exists()
                                        ? new JSONObject(
                                                new String(
                                                        journal.readFully(),
                                                        StandardCharsets.UTF_8))
                                        : new JSONObject();
                        int boot =
                                Settings.Global.getInt(
                                        getContentResolver(), Settings.Global.BOOT_COUNT, -1);
                        applied =
                                saved.optInt("boot", -2) == boot
                                        ? saved
                                        : new JSONObject().put("boot", boot);
                        ready = true;
                        message = "服务就绪";
                    } catch (Exception e) {
                        message = "配置加载失败，停止自动应用: " + e;
                        Log.e("AviumMount", message, e);
                    }
                });
        worker.scheduleWithFixedDelay(this::scan, 1, 2, TimeUnit.SECONDS);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int id) {
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        worker.shutdownNow();
        imports.shutdownNow();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return api;
    }

    private void enforce() {
        enforceCallingPermission(PERMISSION, "Mount manager permission required");
        int user = UserHandle.getUserId(Binder.getCallingUid());
        long identity = Binder.clearCallingIdentity();
        try {
            if (user != ActivityManager.getCurrentUser())
                throw new SecurityException("foreground user required");
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    private <T> T run(Callable<T> task) {
        try {
            return worker.submit(task).get(30, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException("服务操作失败或仍在执行，请刷新状态: " + e.getMessage(), e);
        }
    }

    private void requireReady() {
        if (!ready) throw new IllegalStateException(message);
    }

    private final IMountManager.Stub api =
            new IMountManager.Stub() {
                @Override
                public ServiceState getState() {
                    enforce();
                    ServiceState state = new ServiceState();
                    long token = Binder.clearCallingIdentity();
                    try {
                        state.mountnsAvailable =
                                ServiceManager.checkService("avium.mountns") != null;
                        state.blockdAvailable = ServiceManager.checkService("avium.blockd") != null;
                    } finally {
                        Binder.restoreCallingIdentity(token);
                    }
                    state.ready = ready;
                    state.message = message;
                    state.lastScanMillis = lastScan;
                    return state;
                }

                @Override
                public AppEntry[] listApps(boolean running, String after, int max) {
                    enforce();
                    if (after == null || max < 1 || max > 64)
                        throw new IllegalArgumentException("page");
                    int user = UserHandle.getUserId(Binder.getCallingUid());
                    return run(() -> applications(user, running, after, max));
                }

                @Override
                public MountRule[] listRules() {
                    enforce();
                    int user = UserHandle.getUserId(Binder.getCallingUid());
                    return run(
                            () -> {
                                requireReady();
                                return rules.stream()
                                        .filter(r -> r.userId == user)
                                        .toArray(MountRule[]::new);
                            });
                }

                @Override
                public String getMountView(String packageName, int pid) {
                    enforce();
                    int user = UserHandle.getUserId(Binder.getCallingUid());
                    return run(
                            () -> {
                                requireReady();
                                ApplicationInfo app =
                                        getPackageManager()
                                                .getApplicationInfoAsUser(packageName, 0, user);
                                ArrayList<ProcessInfo> all = processes();
                                Map<Integer, HashSet<String>> running = runningPackages();
                                for (ProcessInfo process : all) {
                                    if ((pid == 0 || pid == process.pid)
                                            && matches(app, process, running))
                                        return "PID "
                                                + process.pid
                                                + " · namespace "
                                                + process.mountNamespaceId
                                                + "\n"
                                                + mountns.getMountInfo(
                                                        process.pid, process.startTimeTicks);
                                }
                                return "该应用尚未运行，可以先保存挂载规则。";
                            });
                }

                @Override
                public String importAsset(Uri uri, boolean image) {
                    enforce();
                    if (uri == null || !"content".equals(uri.getScheme()))
                        throw new IllegalArgumentException("content URI required");
                    if (checkUriPermission(
                                    uri,
                                    Binder.getCallingPid(),
                                    Binder.getCallingUid(),
                                    Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            != PackageManager.PERMISSION_GRANTED)
                        throw new SecurityException("caller must hold the selected document grant");
                    // MANAGE_DOCUMENTS is held by this backend; grants are checked against the UI
                    // UID above.
                    int user = UserHandle.getUserId(Binder.getCallingUid());
                    return run(
                            () -> {
                                requireReady();
                                String id = assets.reserve(image, user);
                                imports.execute(() -> assets.copy(id, uri));
                                return id;
                            });
                }

                @Override
                public String getAssetStatus(String id) {
                    enforce();
                    int user = UserHandle.getUserId(Binder.getCallingUid());
                    requireReady();
                    try {
                        assets.enforceOwner(id, user);
                        return assets.status(id);
                    } catch (Exception e) {
                        throw new IllegalArgumentException("asset", e);
                    }
                }

                @Override
                public void saveRule(MountRule rule) {
                    enforce();
                    int user = UserHandle.getUserId(Binder.getCallingUid());
                    run(
                            () -> {
                                requireReady();
                                validate(rule, user);
                                MountRule replacing = null;
                                if (rule.id != null && !rule.id.isEmpty()) {
                                    for (MountRule old : rules)
                                        if (old.id.equals(rule.id) && old.userId == user)
                                            replacing = old;
                                    if (replacing == null)
                                        throw new IllegalArgumentException("rule not found");
                                }
                                for (MountRule old : rules) {
                                    if (old == replacing) continue;
                                    if (old.userId == user
                                            && old.packageName.equals(rule.packageName)
                                            && overlaps(old.target, rule.target))
                                        throw new IllegalArgumentException("同一应用的挂载目标不能重叠");
                                    if (old.assetId.equals(rule.assetId)
                                            && "block".equals(rule.mode)
                                            && !old.filesystem.equals(rule.filesystem))
                                        throw new IllegalArgumentException("同一映像必须使用相同文件系统类型");
                                }
                                if (replacing == null && rules.size() >= 64)
                                    throw new IllegalArgumentException("最多 64 条规则");
                                if (replacing != null) {
                                    replacing.enabled = false;
                                    persistRules();
                                    scan();
                                    requireReady();
                                    for (String key : keys(applied)) {
                                        if (!key.equals("boot")
                                                && applied.getJSONObject(key)
                                                        .getString("rule")
                                                        .equals(replacing.id))
                                            throw new IllegalStateException(
                                                    "旧挂载尚未撤销，旧规则已停用；请核实状态后重试");
                                    }
                                    rules.remove(replacing);
                                }
                                rule.id = UUID.randomUUID().toString();
                                rule.status = "等待应用";
                                rules.add(rule);
                                try {
                                    persistRules();
                                } catch (Exception e) {
                                    rules.remove(rule);
                                    if (replacing != null) rules.add(replacing);
                                    ready = false;
                                    message = "规则保存失败，停止自动操作";
                                    throw e;
                                }
                                worker.execute(MountManagerService.this::scan);
                                return null;
                            });
                }

                @Override
                public void deleteRule(String id) {
                    enforce();
                    int user = UserHandle.getUserId(Binder.getCallingUid());
                    run(
                            () -> {
                                requireReady();
                                MountRule rule =
                                        rules.stream()
                                                .filter(r -> r.id.equals(id) && r.userId == user)
                                                .findFirst()
                                                .orElseThrow(
                                                        () ->
                                                                new IllegalArgumentException(
                                                                        "rule not found"));
                                rule.enabled = false;
                                persistRules();
                                scan(); // Reconcile mounts before deleting metadata.
                                requireReady();
                                for (String key : keys(applied))
                                    if (!key.equals("boot")
                                            && applied.getJSONObject(key)
                                                    .getString("rule")
                                                    .equals(id))
                                        throw new IllegalStateException("卸载尚未完成，请查看状态并重试删除");
                                if ("block".equals(rule.mode)
                                        && rules.stream()
                                                .noneMatch(
                                                        r ->
                                                                r != rule
                                                                        && r.assetId.equals(
                                                                                rule.assetId)))
                                    releaseBlock(rule.assetId);
                                rules.remove(rule);
                                persistRules();
                                return null;
                            });
                }

                @Override
                public void applyNow() {
                    enforce();
                    worker.execute(MountManagerService.this::scan);
                }
            };

    private static boolean overlaps(String a, String b) {
        return a.equals(b) || a.startsWith(b + "/") || b.startsWith(a + "/");
    }

    private void validate(MountRule r, int user) throws Exception {
        if (r == null
                || r.packageName == null
                || r.target == null
                || r.target.length() > 1024
                || !r.target.matches("/(system|vendor|product|system_ext|odm)(/[A-Za-z0-9_.+@-]+)*")
                || Arrays.asList(r.target.split("/")).contains("..")
                || Arrays.asList(r.target.split("/")).contains("."))
            throw new IllegalArgumentException("invalid system target");
        getPackageManager().getApplicationInfoAsUser(r.packageName, 0, user);
        r.userId = user;
        assets.enforceOwner(r.assetId, user);
        if (!"READY".equals(assets.status(r.assetId)))
            throw new IllegalArgumentException("asset is not ready");
        if (!"magic".equals(r.mode) && !"block".equals(r.mode))
            throw new IllegalArgumentException("mode");
        if (assets.isImage(r.assetId) != "block".equals(r.mode))
            throw new IllegalArgumentException("asset type mismatch");
        if (r.relativePath == null) r.relativePath = "";
        if (r.relativePath.length() > 1024
                || r.relativePath.startsWith("/")
                || Arrays.asList(r.relativePath.split("/")).contains(".."))
            throw new IllegalArgumentException("relative path");
        if (!"ext4".equals(r.filesystem)
                && !"f2fs".equals(r.filesystem)
                && !"erofs".equals(r.filesystem)) throw new IllegalArgumentException("filesystem");
    }

    private ArrayList<ProcessInfo> processes() throws Exception {
        mountns =
                IMountNamespaceService.Stub.asInterface(
                        ServiceManager.checkService("avium.mountns"));
        if (mountns == null) throw new IllegalStateException("avium.mountns unavailable");
        ArrayList<ProcessInfo> result = new ArrayList<>();
        int after = 0;
        while (true) {
            ProcessInfo[] page = mountns.listProcesses(after, 64);
            if (page.length == 0) return result;
            result.addAll(Arrays.asList(page));
            after = page[page.length - 1].pid;
        }
    }

    private Map<Integer, HashSet<String>> runningPackages() {
        Map<Integer, HashSet<String>> result = new HashMap<>();
        java.util.List<ActivityManager.RunningAppProcessInfo> running =
                getSystemService(ActivityManager.class).getRunningAppProcesses();
        if (running != null)
            for (ActivityManager.RunningAppProcessInfo p : running)
                if (p.pkgList != null) result.put(p.pid, new HashSet<>(Arrays.asList(p.pkgList)));
        return result;
    }

    private static boolean matches(
            ApplicationInfo app, ProcessInfo p, Map<Integer, HashSet<String>> running) {
        if (UserHandle.getUserId(p.uid) != UserHandle.getUserId(app.uid)) return false;
        if (running.containsKey(p.pid) && running.get(p.pid).contains(app.packageName)) return true;
        return p.uid == app.uid
                && (p.processName.equals(app.processName)
                        || p.processName.equals(app.packageName)
                        || p.processName.startsWith(app.packageName + ":"));
    }

    private AppEntry[] applications(int user, boolean runningOnly, String after, int max)
            throws Exception {
        requireReady();
        ArrayList<ProcessInfo> processes = processes();
        Map<Integer, HashSet<String>> running = runningPackages();
        ArrayList<ApplicationInfo> installed =
                new ArrayList<>(getPackageManager().getInstalledApplicationsAsUser(0, user));
        installed.sort(Comparator.comparing(a -> a.packageName));
        ArrayList<AppEntry> result = new ArrayList<>();
        for (ApplicationInfo app : installed) {
            if (app.packageName.compareTo(after) <= 0) continue;
            int[] pids =
                    processes.stream()
                            .filter(p -> matches(app, p, running))
                            .mapToInt(p -> p.pid)
                            .toArray();
            if (runningOnly && pids.length == 0) continue;
            AppEntry item = new AppEntry();
            item.packageName = app.packageName;
            item.label = app.loadLabel(getPackageManager()).toString();
            if (item.label.length() > 512) item.label = item.label.substring(0, 512);
            item.uid = app.uid;
            item.pids = pids;
            result.add(item);
            if (result.size() == max) break;
        }
        return result.toArray(new AppEntry[0]);
    }

    private static String[] keys(JSONObject object) {
        ArrayList<String> result = new ArrayList<>();
        object.keys().forEachRemaining(result::add);
        return result.toArray(new String[0]);
    }

    private long mountId(ProcessInfo process, String target) throws Exception {
        return mountns.getMountId(process.pid, process.startTimeTicks, target);
    }

    private void persistRules() throws Exception {
        try {
            store.save(rules);
        } catch (Exception e) {
            ready = false;
            message = "规则保存失败，已停止自动操作";
            throw e;
        }
    }

    private void persistJournal() throws Exception {
        FileOutputStream output = null;
        try {
            output = journal.startWrite();
            output.write(applied.toString().getBytes(StandardCharsets.UTF_8));
            journal.finishWrite(output);
        } catch (Exception e) {
            if (output != null) journal.failWrite(output);
            ready = false;
            message = "挂载日志保存失败，已停止自动操作";
            throw e;
        }
    }

    private void scan() {
        if (!ready) return;
        try {
            ArrayList<ProcessInfo> processes = processes();
            Map<Integer, HashSet<String>> running = runningPackages();
            Map<String, ProcessInfo> namespaces = new HashMap<>();
            for (ProcessInfo p : processes)
                if (p.mountNamespaceId != null && !p.mountNamespaceId.isEmpty())
                    namespaces.put(p.mountNamespaceId, p);
            // Remove mounts only if their recorded mount ID still matches; never pop a foreign
            // mount.
            for (String key : keys(applied)) {
                if (key.equals("boot")) continue;
                JSONObject entry = applied.getJSONObject(key);
                ProcessInfo p = namespaces.get(entry.getString("ns"));
                MountRule rule =
                        rules.stream()
                                .filter(r -> r.id.equals(entry.optString("rule")))
                                .findFirst()
                                .orElse(null);
                if (p == null) {
                    applied.remove(key);
                    continue;
                }
                if (rule == null || !rule.enabled) {
                    long actual = mountId(p, entry.getString("target"));
                    if (entry.getLong("mount") < 0 && actual != entry.optLong("baseline", -1))
                        throw new IllegalStateException(
                                "上次挂载结果不确定，需要先核实目标 " + entry.getString("target"));
                    if (entry.getLong("mount") >= 0 && actual == entry.getLong("mount"))
                        if ("magic".equals(entry.optString("mode")))
                            mountns.unmountMagic(
                                    p.pid, p.startTimeTicks, entry.getString("target"));
                        else mountns.unmount(p.pid, p.startTimeTicks, entry.getString("target"));
                    applied.remove(key);
                }
            }
            persistJournal();
            for (MountRule rule : rules) {
                if (!rule.enabled) {
                    rule.status = "已停用";
                    continue;
                }
                int ok = 0, failed = 0;
                String error = "";
                ApplicationInfo app;
                try {
                    app =
                            getPackageManager()
                                    .getApplicationInfoAsUser(rule.packageName, 0, rule.userId);
                } catch (PackageManager.NameNotFoundException e) {
                    rule.status = "应用未安装";
                    continue;
                }
                HashSet<String> seen = new HashSet<>();
                for (ProcessInfo p : processes) {
                    if (!matches(app, p, running)
                            || p.mountNamespaceId == null
                            || p.mountNamespaceId.isEmpty()
                            || !seen.add(p.mountNamespaceId)) continue;
                    String key = p.mountNamespaceId + "|" + rule.target;
                    try {
                        for (String otherKey : keys(applied)) {
                            if (otherKey.equals("boot") || otherKey.equals(key)) continue;
                            JSONObject other = applied.getJSONObject(otherKey);
                            if (other.getString("ns").equals(p.mountNamespaceId)
                                    && overlaps(other.getString("target"), rule.target))
                                throw new IllegalStateException("共享 namespace 中已有重叠目标");
                        }
                        JSONObject previous = applied.optJSONObject(key);
                        if (previous != null) {
                            if (!previous.getString("rule").equals(rule.id))
                                throw new IllegalStateException("共享 namespace 的规则目标冲突");
                            if (previous.getLong("mount") < 0)
                                throw new IllegalStateException("上次挂载未确认，需核实后删除规则再重试");
                            if (mountId(p, rule.target) == previous.getLong("mount")) {
                                ok++;
                                continue;
                            }
                            throw new IllegalStateException("挂载已被外部修改；请删除规则后重新应用");
                        }
                        long baseline = mountId(p, rule.target);
                        for (String otherKey : keys(applied)) {
                            if (otherKey.equals("boot")) continue;
                            JSONObject other = applied.getJSONObject(otherKey);
                            if (other.getString("ns").equals(p.mountNamespaceId)
                                    && other.optLong("mount", -1) == baseline)
                                throw new IllegalStateException("目标通过别名指向已有规则挂载");
                        }
                        applied.put(
                                key,
                                new JSONObject()
                                        .put("rule", rule.id)
                                        .put("mode", rule.mode)
                                        .put("ns", p.mountNamespaceId)
                                        .put("target", rule.target)
                                        .put("mount", -1)
                                        .put("baseline", baseline));
                        persistJournal(); // Intent is durable before the native operation; never
                        // blindly retry.
                        if ("magic".equals(rule.mode)) {
                            try (ParcelFileDescriptor source =
                                    ParcelFileDescriptor.open(
                                            assets.path(rule.assetId),
                                            ParcelFileDescriptor.MODE_READ_ONLY)) {
                                mountns.magicMount(p.pid, p.startTimeTicks, source, rule.target);
                            }
                        } else {
                            String dm = prepareBlock(rule.assetId, rule.filesystem);
                            block.bindMountToProcess(
                                    dm, rule.relativePath, p.pid, p.startTimeTicks, rule.target);
                        }
                        long id = mountId(p, rule.target);
                        if (id < 0) throw new IllegalStateException("无法确认目标挂载；停止自动操作");
                        applied.put(
                                key,
                                new JSONObject()
                                        .put("rule", rule.id)
                                        .put("mode", rule.mode)
                                        .put("ns", p.mountNamespaceId)
                                        .put("target", rule.target)
                                        .put("mount", id));
                        persistJournal();
                        ok++;
                    } catch (Exception e) {
                        JSONObject pending = applied.optJSONObject(key);
                        if (pending != null && pending.optInt("mount", -1) < 0) {
                            try {
                                if (mountId(p, rule.target) == pending.optLong("baseline", -1)) {
                                    applied.remove(key);
                                    persistJournal();
                                }
                            } catch (Exception inspect) {
                                Log.w("AviumMount", "Cannot reconcile operation", inspect);
                            }
                        }
                        if (!ready) return;
                        failed++;
                        error = e.toString();
                        if (error.length() > 1024) error = error.substring(0, 1024);
                    }
                }
                rule.status =
                        "已应用 "
                                + ok
                                + " 个 namespace"
                                + (failed > 0
                                        ? "，失败 " + failed + ": " + error
                                        : ok == 0 ? "，等待应用启动" : "");
            }
            String cleanup = cleanupUnusedBlockResources();
            lastScan = System.currentTimeMillis();
            message = "自动跟踪中（2 秒扫描）" + cleanup;
        } catch (Exception e) {
            message = (ready ? "扫描失败: " : "自动操作已停止: ") + e;
            Log.w("AviumMount", message);
        }
    }

    private Map<String, ResourceInfo> resources() throws Exception {
        Map<String, ResourceInfo> result = new HashMap<>();
        String after = "";
        while (true) {
            ResourceInfo[] page = block.listResources(after, 64);
            if (page.length == 0) return result;
            for (ResourceInfo resource : page) result.put(resource.id, resource);
            after = page[page.length - 1].id;
        }
    }

    private String prepareBlock(String asset, String filesystem) throws Exception {
        block = IBlockService.Stub.asInterface(ServiceManager.checkService("avium.blockd"));
        if (block == null) throw new IllegalStateException("avium.blockd unavailable");
        String name = "mm_" + asset;
        Map<String, ResourceInfo> current = resources();
        for (String id : new String[] {"dm:" + name, "loop:" + name}) {
            ResourceInfo r = current.get(id);
            if (r != null && r.status.startsWith("missing-or-changed")) {
                block.forgetMissingResource(id);
                current.remove(id);
            }
        }
        if (current.containsKey("image:" + name) && !assets.blockReady(asset)) {
            if (current.containsKey("dm:" + name) || current.containsKey("loop:" + name))
                throw new IllegalStateException("映像导入状态不完整但已被映射，请手动核实资源");
            block.deleteImage(name);
            current.remove("image:" + name);
        }
        if (!current.containsKey("image:" + name)) {
            File image = assets.path(asset);
            block.createImage(name, image.length(), false);
            try (ParcelFileDescriptor fd =
                    ParcelFileDescriptor.open(image, ParcelFileDescriptor.MODE_READ_ONLY)) {
                block.writeImage(name, fd, 0, 0, image.length());
                assets.markBlockReady(asset);
            } catch (Exception e) {
                block.deleteImage(name);
                throw e;
            }
        }
        String loop = "loop:" + name;
        if (!current.containsKey(loop)) loop = block.attachLoop(name, name, 0, 0, true);
        String dm = "dm:" + name;
        if (!current.containsKey(dm))
            dm = block.createLinear(name, loop, 0, assets.path(asset).length() / 512, true);
        ResourceInfo mounted = current.get(dm);
        if (mounted == null || mounted.mountPath == null || mounted.mountPath.isEmpty())
            block.mountFilesystem(dm, filesystem, true);
        return dm;
    }

    private String cleanupUnusedBlockResources() {
        try {
            block = IBlockService.Stub.asInterface(ServiceManager.checkService("avium.blockd"));
            if (block == null) return "";
            HashSet<String> unused = new HashSet<>();
            for (String id : resources().keySet()) {
                if (!id.startsWith("dm:mm_") && !id.startsWith("loop:mm_")) continue;
                String asset = id.substring(id.indexOf("mm_") + 3);
                if (asset.matches("[0-9a-f]{32}")
                        && "READY".equals(assets.status(asset))
                        && rules.stream().noneMatch(r -> r.assetId.equals(asset)))
                    unused.add(asset);
            }
            for (String asset : unused) releaseBlock(asset);
            return "";
        } catch (Exception e) {
            return "；旧 block 资源等待清理: " + e.getMessage();
        }
    }

    private void releaseBlock(String asset) throws Exception {
        block = IBlockService.Stub.asInterface(ServiceManager.checkService("avium.blockd"));
        if (block == null) throw new IllegalStateException("规则已删除，但 blockd 不可用，映像资源保留");
        Map<String, ResourceInfo> current = resources();
        String name = "mm_" + asset;
        ResourceInfo dm = current.get("dm:" + name);
        if (dm != null) {
            if (dm.status.startsWith("missing-or-changed")) block.forgetMissingResource(dm.id);
            else {
                if (dm.mountPath != null && !dm.mountPath.isEmpty()) block.unmountFilesystem(dm.id);
                block.removeMapping(dm.id);
            }
        }
        ResourceInfo loop = current.get("loop:" + name);
        if (loop != null) {
            if (loop.status.startsWith("missing-or-changed")) block.forgetMissingResource(loop.id);
            else block.detachLoop(loop.id);
        }
        // Keep the imported image for reuse; UI deletion does not destroy asset data.
    }
}
