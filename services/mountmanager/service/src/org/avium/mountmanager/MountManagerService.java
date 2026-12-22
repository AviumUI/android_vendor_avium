// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0
package org.avium.mountmanager;

import android.app.ActivityManager;
import android.app.IProcessObserver;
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
import android.os.UserManager;
import android.provider.Settings;
import android.util.AtomicFile;
import android.util.Log;

import org.avium.blockd.AvbVerityInfo;
import org.avium.blockd.BlockDeviceInfo;
import org.avium.blockd.CryptConfig;
import org.avium.blockd.DmDeviceInfo;
import org.avium.blockd.DmTargetInfo;
import org.avium.blockd.DsuPartitionInfo;
import org.avium.blockd.DsuSlotInfo;
import org.avium.blockd.IBlockService;
import org.avium.blockd.ResourceInfo;
import org.avium.blockd.VerityConfig;
import org.avium.mountns.IMountNamespaceService;
import org.avium.mountns.ProcessInfo;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** All rule orchestration runs serially outside Binder and UI threads. */
public final class MountManagerService extends Service {
    private static final String TAG = "AviumMount";
    private static final String PERMISSION = "org.avium.permission.MANAGE_MOUNT_VIEWS";
    private static final int MAX_LOGS = 200;

    private final ExecutorService imports = Executors.newSingleThreadExecutor();
    private final ExecutorService ioExecutor = Executors.newFixedThreadPool(2);
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor();
    private final AtomicBoolean scanScheduled = new AtomicBoolean(false);

    private final Object logsLock = new Object();
    private final ArrayDeque<MountLogEntry> logs = new ArrayDeque<>(MAX_LOGS);

    private ArrayList<MountRule> rules = new ArrayList<>();
    private volatile List<MountRule> rulesSnapshot = Collections.emptyList();
    private volatile Set<String> activePackages = Collections.emptySet();
    private volatile int activeRuleCount = 0;
    private volatile int appliedProcessCount = 0;
    private volatile boolean hasAppliedMounts = false;

    private RuleStore store;
    private AssetStore assets;
    private AtomicFile journal;
    private JSONObject applied;
    private volatile boolean ready;
    private volatile String message = "初始化";
    private volatile long lastScan;
    private volatile boolean dsuAvailableCache;
    private volatile long lastDsuCheckMillis;
    private volatile boolean processObserverRegistered;

    private IBlockService block;
    private IMountNamespaceService mountns;

    private final IProcessObserver.Stub processObserver =
            new IProcessObserver.Stub() {
                @Override
                public void onProcessStarted(
                        int pid,
                        int processUid,
                        int packageUid,
                        String packageName,
                        String processName) {
                    if (!ready) return;
                    if (packageName != null && activePackages.contains(packageName)) {
                        scheduleDebouncedScan(50);
                    }
                }

                @Override
                public void onForegroundActivitiesChanged(
                        int pid, int uid, boolean foregroundActivities) {}

                @Override
                public void onForegroundServicesChanged(int pid, int uid, int serviceTypes) {}

                @Override
                public void onProcessDied(int pid, int uid) {
                    if (!ready || !hasAppliedMounts) return;
                    scheduleDebouncedScan(250);
                }
            };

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
                        refreshRuleIndexes();
                        ready = true;
                        message = activeRuleCount > 0 ? "服务就绪" : "空闲待命（无启用规则）";
                        log("INFO", "Service", "挂载服务启动完成，共加载 " + rules.size() + " 条规则");
                        registerProcessObserverSafe();
                    } catch (Exception e) {
                        message = "配置加载失败，停止自动应用: " + e;
                        log("ERROR", "Service", message);
                    }
                });
        worker.scheduleWithFixedDelay(this::periodicScan, 1, 2, TimeUnit.SECONDS);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int id) {
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        if (processObserverRegistered) {
            try {
                ActivityManager.getService().unregisterProcessObserver(processObserver);
            } catch (Throwable ignored) {
            }
            processObserverRegistered = false;
        }
        worker.shutdownNow();
        ioExecutor.shutdownNow();
        imports.shutdownNow();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return api;
    }

    private void registerProcessObserverSafe() {
        try {
            ActivityManager.getService().registerProcessObserver(processObserver);
            processObserverRegistered = true;
            log("INFO", "Observer", "已注册事件驱动进程监听");
        } catch (Throwable t) {
            processObserverRegistered = false;
            log("WARN", "Observer", "进程监听注册失败，回退为定时扫描: " + t.getMessage());
        }
    }

    private void scheduleDebouncedScan(long delayMs) {
        if (scanScheduled.compareAndSet(false, true)) {
            worker.schedule(
                    () -> {
                        scanScheduled.set(false);
                        scan();
                    },
                    delayMs,
                    TimeUnit.MILLISECONDS);
        }
    }

    private void periodicScan() {
        if (!ready) return;
        if (activeRuleCount == 0 && !hasAppliedMounts) {
            message = "空闲待命（无启用规则）";
            return;
        }
        scan();
    }

    private void log(String level, String tag, String msg) {
        String safeMsg = msg == null ? "" : msg;
        if (safeMsg.length() > 1024) safeMsg = safeMsg.substring(0, 1024);
        MountLogEntry entry = new MountLogEntry();
        entry.timestampMillis = System.currentTimeMillis();
        entry.level = level == null ? "INFO" : level;
        entry.tag = tag == null ? "Service" : tag;
        entry.message = safeMsg;
        synchronized (logsLock) {
            if (logs.size() >= MAX_LOGS) logs.removeFirst();
            logs.addLast(entry);
        }
        if ("ERROR".equals(entry.level)) Log.e(TAG, "[" + entry.tag + "] " + safeMsg);
        else if ("WARN".equals(entry.level)) Log.w(TAG, "[" + entry.tag + "] " + safeMsg);
        else Log.i(TAG, "[" + entry.tag + "] " + safeMsg);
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

    private int[] visibleUserIds(int currentUser) {
        long token = Binder.clearCallingIdentity();
        try {
            UserManager um = getSystemService(UserManager.class);
            if (um != null) {
                int[] profiles = um.getProfileIdsWithDisabled(currentUser);
                if (profiles != null && profiles.length > 0) return profiles;
            }
        } catch (Throwable t) {
            Log.w(TAG, "getProfileIdsWithDisabled fallback to currentUser", t);
        } finally {
            Binder.restoreCallingIdentity(token);
        }
        return new int[] {currentUser};
    }

    private static boolean containsUser(int[] users, int targetUser) {
        for (int u : users) {
            if (u == targetUser) return true;
        }
        return false;
    }

    private <T> T run(Callable<T> task) {
        try {
            return worker.submit(task).get(30, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw unwrapError("服务操作失败或仍在执行，请刷新状态", e);
        }
    }

    private <T> T runIo(Callable<T> task) {
        return runIo(task, 60);
    }

    private <T> T runIo(Callable<T> task, long timeoutSeconds) {
        try {
            return ioExecutor.submit(task).get(timeoutSeconds, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw unwrapError("I/O 操作失败", e);
        }
    }

    private static RuntimeException unwrapError(String prefix, Exception e) {
        Throwable cause =
                e instanceof java.util.concurrent.ExecutionException && e.getCause() != null
                        ? e.getCause()
                        : e;
        if (cause instanceof IllegalArgumentException) return (IllegalArgumentException) cause;
        if (cause instanceof SecurityException) return (SecurityException) cause;
        if (cause instanceof IllegalStateException) return (IllegalStateException) cause;
        String detail = cause.getMessage();
        return new IllegalStateException(
                prefix + (detail != null && !detail.isEmpty() ? ": " + detail : ""), cause);
    }

    private void requireReady() {
        if (!ready) throw new IllegalStateException(message);
    }

    private static MountRule copyRule(MountRule src) {
        MountRule copy = new MountRule();
        copy.id = nonNull(src.id);
        copy.packageName = nonNull(src.packageName);
        copy.userId = src.userId;
        copy.mode = nonNull(src.mode);
        copy.assetId = nonNull(src.assetId);
        copy.target = nonNull(src.target);
        copy.relativePath = nonNull(src.relativePath);
        copy.filesystem = nonNull(src.filesystem);
        copy.extra = nonNull(src.extra);
        copy.enabled = src.enabled;
        copy.status = nonNull(src.status);
        copy.appliedPidCount = src.appliedPidCount;
        return copy;
    }

    private void refreshRuleIndexes() {
        ArrayList<MountRule> snap = new ArrayList<>(rules.size());
        HashSet<String> pkgs = new HashSet<>();
        int enabledCount = 0;
        for (MountRule r : rules) {
            snap.add(copyRule(r));
            if (r.enabled) {
                enabledCount++;
                if (r.packageName != null && !r.packageName.isEmpty()) pkgs.add(r.packageName);
            }
        }
        rulesSnapshot = Collections.unmodifiableList(snap);
        activePackages = Collections.unmodifiableSet(pkgs);
        activeRuleCount = enabledCount;
        boolean anyApplied = false;
        if (applied != null) {
            for (String key : keys(applied)) {
                if (!"boot".equals(key)) {
                    anyApplied = true;
                    break;
                }
            }
        }
        hasAppliedMounts = anyApplied;
    }

    private IMountNamespaceService requireMountns() {
        IMountNamespaceService svc =
                IMountNamespaceService.Stub.asInterface(
                        ServiceManager.checkService("avium.mountns"));
        if (svc == null) throw new IllegalStateException("avium.mountns unavailable");
        mountns = svc;
        return svc;
    }

    private IBlockService requireBlockService() {
        IBlockService svc =
                IBlockService.Stub.asInterface(ServiceManager.checkService("avium.blockd"));
        if (svc == null) throw new IllegalStateException("avium.blockd unavailable");
        block = svc;
        return svc;
    }

    private static String nonNull(String s) {
        return s == null ? "" : s;
    }

    private static String[] nonNullArray(String[] arr) {
        return arr == null ? new String[0] : arr;
    }

    private static BlockDeviceEntry toBlockDeviceEntry(BlockDeviceInfo src) {
        BlockDeviceEntry e = new BlockDeviceEntry();
        e.name = nonNull(src.name);
        e.devPath = nonNull(src.devPath);
        e.kind = nonNull(src.kind);
        e.dmName = nonNull(src.dmName);
        e.dmUuid = nonNull(src.dmUuid);
        e.byNameAlias = nonNull(src.byNameAlias);
        e.backingFile = nonNull(src.backingFile);
        e.fsType = nonNull(src.fsType);
        e.sizeBytes = src.sizeBytes;
        e.readOnly = src.readOnly;
        e.isManaged = src.isManaged;
        e.isDsu = src.isDsu;
        e.slaves = nonNullArray(src.slaves);
        e.holders = nonNullArray(src.holders);
        return e;
    }

    private static DmDeviceEntry toDmDeviceEntry(DmDeviceInfo src) {
        DmDeviceEntry e = new DmDeviceEntry();
        e.name = nonNull(src.name);
        e.devPath = nonNull(src.devPath);
        e.uuid = nonNull(src.uuid);
        e.sizeBytes = src.sizeBytes;
        e.readOnly = src.readOnly;
        e.suspended = src.suspended;
        e.managed = src.managed;
        e.verityState = nonNull(src.verityState);
        if (src.targets != null && src.targets.length > 0) {
            e.targetSummaries = new String[src.targets.length];
            for (int i = 0; i < src.targets.length; i++) {
                DmTargetInfo t = src.targets[i];
                if (t == null) {
                    e.targetSummaries[i] = "";
                } else {
                    String type = nonNull(t.targetType);
                    String sum = nonNull(t.summary);
                    if (!type.isEmpty() && !sum.startsWith(type)) {
                        e.targetSummaries[i] =
                                t.startSector
                                        + " "
                                        + t.numSectors
                                        + " "
                                        + type
                                        + (sum.isEmpty() ? "" : " " + sum);
                    } else {
                        e.targetSummaries[i] =
                                sum.isEmpty() ? (t.startSector + " " + t.numSectors) : sum;
                    }
                }
            }
        } else {
            e.targetSummaries = new String[0];
        }
        return e;
    }

    private static ManagedResourceEntry toManagedResourceEntry(ResourceInfo src) {
        ManagedResourceEntry e = new ManagedResourceEntry();
        e.id = nonNull(src.id);
        e.kind = nonNull(src.kind);
        e.path = nonNull(src.path);
        e.dependencies = nonNullArray(src.dependencies);
        e.sizeBytes = src.sizeBytes;
        e.readOnly = src.readOnly;
        e.mountPath = nonNull(src.mountPath);
        e.status = nonNull(src.status);
        return e;
    }

    private static AvbInfoEntry toAvbInfoEntry(AvbVerityInfo src) {
        AvbInfoEntry e = new AvbInfoEntry();
        if (src == null) {
            e.message = "empty AVB response";
            return e;
        }
        e.hasAvbFooter = src.hasAvbFooter;
        e.hasHashtree = src.hasHashtree;
        e.devicePath = nonNull(src.devicePath);
        e.imageSize = src.imageSize;
        e.treeOffset = src.treeOffset;
        e.treeSize = src.treeSize;
        e.dataBlockSize = src.dataBlockSize;
        e.hashBlockSize = src.hashBlockSize;
        e.hashAlgorithm = nonNull(src.hashAlgorithm);
        e.rootDigest = nonNull(src.rootDigest);
        e.salt = nonNull(src.salt);
        e.fecOffset = src.fecOffset;
        e.fecSize = src.fecSize;
        e.fecNumRoots = src.fecNumRoots;
        e.message = nonNull(src.message);
        return e;
    }

    private static DsuPartitionEntry toDsuPartitionEntry(DsuPartitionInfo src) {
        DsuPartitionEntry e = new DsuPartitionEntry();
        if (src == null) return e;
        e.slot = nonNull(src.slot);
        e.name = nonNull(src.name);
        e.mapped = src.mapped;
        e.blockDevice = nonNull(src.blockDevice);
        e.verityDevice = nonNull(src.verityDevice);
        e.mountPath = nonNull(src.mountPath);
        e.fsType = nonNull(src.fsType);
        e.sizeBytes = src.sizeBytes;
        e.readOnly = src.readOnly;
        e.hasAvbHashtree = src.hasAvbHashtree;
        e.inUseByRunningDsu = src.inUseByRunningDsu;
        return e;
    }

    private static DsuSlotEntry toDsuSlotEntry(DsuSlotInfo src) {
        DsuSlotEntry e = new DsuSlotEntry();
        if (src == null) {
            e.partitions = new DsuPartitionEntry[0];
            e.userdataExternalVolId = "";
            e.userdataExternalUuid = "";
            e.userdataExternalPath = "";
            return e;
        }
        e.slot = nonNull(src.slot);
        e.active = src.active;
        e.running = src.running;
        e.enabled = src.enabled;
        if (src.partitions != null && src.partitions.length > 0) {
            e.partitions = new DsuPartitionEntry[src.partitions.length];
            for (int i = 0; i < src.partitions.length; i++) {
                e.partitions[i] = toDsuPartitionEntry(src.partitions[i]);
            }
        } else {
            e.partitions = new DsuPartitionEntry[0];
        }
        e.userdataExternalMounted = src.userdataExternalMounted;
        e.userdataExternalVolId = nonNull(src.userdataExternalVolId);
        e.userdataExternalUuid = nonNull(src.userdataExternalUuid);
        e.userdataExternalPath = nonNull(src.userdataExternalPath);
        return e;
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
                        IBinder blockBinder = ServiceManager.checkService("avium.blockd");
                        state.blockdAvailable = blockBinder != null;
                        if (blockBinder != null) {
                            long now = System.currentTimeMillis();
                            if (now - lastDsuCheckMillis > 3000) {
                                try {
                                    IBlockService b = IBlockService.Stub.asInterface(blockBinder);
                                    dsuAvailableCache = b != null && b.isDsuServiceAvailable();
                                    lastDsuCheckMillis = now;
                                } catch (Throwable ignored) {
                                    dsuAvailableCache = false;
                                }
                            }
                            state.dsuAvailable = dsuAvailableCache;
                        } else {
                            dsuAvailableCache = false;
                            state.dsuAvailable = false;
                        }
                    } finally {
                        Binder.restoreCallingIdentity(token);
                    }
                    state.ready = ready;
                    state.message = message;
                    state.lastScanMillis = lastScan;
                    state.activeRuleCount = activeRuleCount;
                    state.appliedProcessCount = appliedProcessCount;
                    return state;
                }

                @Override
                public AppEntry[] listApps(boolean runningOnly, String afterPackage, int maxCount) {
                    enforce();
                    if (afterPackage == null || maxCount < 1 || maxCount > 64)
                        throw new IllegalArgumentException("page");
                    int callerUser = UserHandle.getUserId(Binder.getCallingUid());
                    int[] users = visibleUserIds(callerUser);
                    return runIo(() -> applications(users, runningOnly, afterPackage, maxCount));
                }

                @Override
                public MountRule[] listRules() {
                    enforce();
                    requireReady();
                    int callerUser = UserHandle.getUserId(Binder.getCallingUid());
                    int[] users = visibleUserIds(callerUser);
                    ArrayList<MountRule> visible = new ArrayList<>();
                    for (MountRule r : rulesSnapshot) {
                        if (containsUser(users, r.userId)) visible.add(copyRule(r));
                    }
                    return visible.toArray(new MountRule[0]);
                }

                @Override
                public String getMountView(String packageName, int pid) {
                    enforce();
                    int callerUser = UserHandle.getUserId(Binder.getCallingUid());
                    int[] users = visibleUserIds(callerUser);
                    return runIo(
                            () -> {
                                requireReady();
                                IMountNamespaceService mns = requireMountns();
                                ArrayList<ProcessInfo> all = processes(mns);
                                Map<Integer, HashSet<String>> running = runningPackages();
                                for (int u : users) {
                                    ApplicationInfo app;
                                    try {
                                        app =
                                                getPackageManager()
                                                        .getApplicationInfoAsUser(
                                                                packageName, 0, u);
                                    } catch (PackageManager.NameNotFoundException ignored) {
                                        continue;
                                    }
                                    for (ProcessInfo process : all) {
                                        if ((pid == 0 || pid == process.pid)
                                                && matches(app, process, running)) {
                                            return "PID "
                                                    + process.pid
                                                    + " · user "
                                                    + u
                                                    + " · namespace "
                                                    + process.mountNamespaceId
                                                    + "\n"
                                                    + mns.getMountInfo(
                                                            process.pid, process.startTimeTicks);
                                        }
                                    }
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
                    int user = UserHandle.getUserId(Binder.getCallingUid());
                    requireReady();
                    try {
                        String id = assets.reserve(image, user, uri);
                        log("INFO", "Asset", "开始导入资源: " + id + (image ? " (映像)" : " (文件/目录)"));
                        imports.execute(
                                () -> {
                                    assets.copy(id, uri);
                                    String st = assets.status(id);
                                    log(
                                            "READY".equals(st) ? "INFO" : "ERROR",
                                            "Asset",
                                            "资源导入结束: " + id + " -> " + st);
                                });
                        return id;
                    } catch (Exception e) {
                        throw new IllegalStateException("资源导入初始化失败: " + e.getMessage(), e);
                    }
                }

                @Override
                public String getAssetStatus(String assetId) {
                    enforce();
                    int user = UserHandle.getUserId(Binder.getCallingUid());
                    int[] users = visibleUserIds(user);
                    requireReady();
                    try {
                        assets.enforceOwner(assetId, users);
                        return assets.status(assetId);
                    } catch (Exception e) {
                        throw new IllegalArgumentException("asset", e);
                    }
                }

                @Override
                public void saveRule(MountRule rule) {
                    enforce();
                    int callerUser = UserHandle.getUserId(Binder.getCallingUid());
                    int[] users = visibleUserIds(callerUser);
                    run(
                            () -> {
                                requireReady();
                                validate(rule, callerUser, users);
                                MountRule replacing = null;
                                if (rule.id != null && !rule.id.isEmpty()) {
                                    for (MountRule old : rules) {
                                        if (old.id.equals(rule.id)
                                                && containsUser(users, old.userId))
                                            replacing = old;
                                    }
                                    if (replacing == null)
                                        throw new IllegalArgumentException("rule not found");
                                }
                                for (MountRule old : rules) {
                                    if (old == replacing) continue;
                                    if (old.userId == rule.userId
                                            && old.packageName.equals(rule.packageName)
                                            && rulesConflict(old, rule))
                                        throw new IllegalArgumentException("同一应用的挂载目标存在冲突");
                                    if ("block".equals(rule.mode)
                                            && "block".equals(old.mode)
                                            && !rule.assetId.isEmpty()
                                            && old.assetId.equals(rule.assetId)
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
                                    if (isRuleAppliedInJournal(replacing.id))
                                        throw new IllegalStateException(
                                                "旧挂载尚未撤销，旧规则已停用；请核实状态后重试");
                                    rules.remove(replacing);
                                }
                                rule.id = UUID.randomUUID().toString();
                                rule.status = rule.enabled ? "等待应用" : "已停用";
                                rule.appliedPidCount = 0;
                                rules.add(rule);
                                try {
                                    persistRules();
                                } catch (Exception e) {
                                    rules.remove(rule);
                                    if (replacing != null) rules.add(replacing);
                                    refreshRuleIndexes();
                                    ready = false;
                                    message = "规则保存失败，停止自动操作";
                                    throw e;
                                }
                                log(
                                        "INFO",
                                        "Rule",
                                        "保存规则: "
                                                + rule.packageName
                                                + " ["
                                                + rule.mode
                                                + "] "
                                                + rule.target);
                                worker.execute(MountManagerService.this::scan);
                                return null;
                            });
                }

                @Override
                public void deleteRule(String ruleId) {
                    enforce();
                    int callerUser = UserHandle.getUserId(Binder.getCallingUid());
                    int[] users = visibleUserIds(callerUser);
                    run(
                            () -> {
                                requireReady();
                                MountRule rule =
                                        rules.stream()
                                                .filter(
                                                        r ->
                                                                r.id.equals(ruleId)
                                                                        && containsUser(
                                                                                users, r.userId))
                                                .findFirst()
                                                .orElseThrow(
                                                        () ->
                                                                new IllegalArgumentException(
                                                                        "rule not found"));
                                rule.enabled = false;
                                persistRules();
                                scan(); // Reconcile mounts before deleting metadata.
                                requireReady();
                                if (isRuleAppliedInJournal(ruleId))
                                    throw new IllegalStateException("卸载尚未完成，请查看状态并重试删除");
                                if ("block".equals(rule.mode)
                                        && isAssetHexId(rule.assetId)
                                        && rules.stream()
                                                .noneMatch(
                                                        r ->
                                                                r != rule
                                                                        && r.assetId.equals(
                                                                                rule.assetId)))
                                    releaseBlock(rule.assetId);
                                rules.remove(rule);
                                persistRules();
                                log(
                                        "INFO",
                                        "Rule",
                                        "删除规则: "
                                                + rule.packageName
                                                + " ["
                                                + rule.mode
                                                + "] "
                                                + rule.target);
                                return null;
                            });
                }

                @Override
                public void applyNow() {
                    enforce();
                    worker.execute(MountManagerService.this::scan);
                }

                @Override
                public void setRuleEnabled(String ruleId, boolean enabled) {
                    enforce();
                    int callerUser = UserHandle.getUserId(Binder.getCallingUid());
                    int[] users = visibleUserIds(callerUser);
                    run(
                            () -> {
                                requireReady();
                                MountRule rule =
                                        rules.stream()
                                                .filter(
                                                        r ->
                                                                r.id.equals(ruleId)
                                                                        && containsUser(
                                                                                users, r.userId))
                                                .findFirst()
                                                .orElseThrow(
                                                        () ->
                                                                new IllegalArgumentException(
                                                                        "rule not found"));
                                if (rule.enabled == enabled) return null;
                                rule.enabled = enabled;
                                rule.status = enabled ? "等待应用" : "已停用";
                                persistRules();
                                log(
                                        "INFO",
                                        "Rule",
                                        (enabled ? "启用规则: " : "停用规则: ")
                                                + rule.packageName
                                                + " ["
                                                + rule.mode
                                                + "] "
                                                + rule.target);
                                scan();
                                return null;
                            });
                }

                @Override
                public void forceStopPackage(String packageName, int userId) {
                    enforce();
                    if (packageName == null || packageName.isEmpty())
                        throw new IllegalArgumentException("packageName required");
                    int callerUser = UserHandle.getUserId(Binder.getCallingUid());
                    int[] users = visibleUserIds(callerUser);
                    int targetUser =
                            containsUser(users, userId)
                                    ? userId
                                    : (userId == 0 ? callerUser : -1);
                    if (targetUser < 0)
                        throw new SecurityException("target user outside caller profile group");
                    long token = Binder.clearCallingIdentity();
                    try {
                        ActivityManager.getService().forceStopPackage(packageName, targetUser);
                        log(
                                "INFO",
                                "Process",
                                "已强制停止应用: " + packageName + " (user " + targetUser + ")");
                    } catch (Exception e) {
                        log(
                                "ERROR",
                                "Process",
                                "强制停止失败: " + packageName + " -> " + e.getMessage());
                        throw new IllegalStateException("强制停止应用失败: " + e.getMessage(), e);
                    } finally {
                        Binder.restoreCallingIdentity(token);
                    }
                    scheduleDebouncedScan(200);
                }

                @Override
                public AssetInfo[] listAssets() {
                    enforce();
                    requireReady();
                    int callerUser = UserHandle.getUserId(Binder.getCallingUid());
                    int[] users = visibleUserIds(callerUser);
                    return assets.list(users);
                }

                @Override
                public void deleteAsset(String assetId) {
                    enforce();
                    int callerUser = UserHandle.getUserId(Binder.getCallingUid());
                    int[] users = visibleUserIds(callerUser);
                    run(
                            () -> {
                                requireReady();
                                for (MountRule r : rules) {
                                    if (assetId != null && assetId.equals(r.assetId))
                                        throw new IllegalStateException(
                                                "仍有规则引用此资源，请先删除相关规则");
                                }
                                assets.enforceOwner(assetId, users);
                                boolean wasImage = assets.isImage(assetId);
                                boolean wasBlockReady = assets.blockReady(assetId);
                                if (wasImage && wasBlockReady) {
                                    try {
                                        releaseBlock(assetId);
                                        IBlockService b =
                                                IBlockService.Stub.asInterface(
                                                        ServiceManager.checkService(
                                                                "avium.blockd"));
                                        if (b != null) b.deleteImage("mm_" + assetId);
                                    } catch (Exception e) {
                                        log(
                                                "WARN",
                                                "Asset",
                                                "清理 blockd 映像副本失败（继续删除本地资源）: "
                                                        + e.getMessage());
                                    }
                                }
                                assets.delete(assetId, users);
                                log("INFO", "Asset", "已删除资源: " + assetId);
                                return null;
                            });
                }

                @Override
                public String[] listDirectory(String path) {
                    enforce();
                    if (path == null
                            || !path.startsWith("/")
                            || path.length() > 1024
                            || path.contains("\0"))
                        throw new IllegalArgumentException("invalid directory path");
                    return runIo(
                            () -> {
                                String[] entries = requireMountns().listDirectory(path);
                                return entries == null ? new String[0] : entries;
                            });
                }

                @Override
                public MountLogEntry[] getLogs(int maxCount) {
                    enforce();
                    int limit = maxCount <= 0 ? MAX_LOGS : Math.min(maxCount, MAX_LOGS);
                    synchronized (logsLock) {
                        int count = Math.min(limit, logs.size());
                        MountLogEntry[] result = new MountLogEntry[count];
                        int idx = 0;
                        java.util.Iterator<MountLogEntry> it = logs.descendingIterator();
                        while (it.hasNext() && idx < count) {
                            MountLogEntry src = it.next();
                            MountLogEntry copy = new MountLogEntry();
                            copy.timestampMillis = src.timestampMillis;
                            copy.level = src.level;
                            copy.tag = src.tag;
                            copy.message = src.message;
                            result[idx++] = copy;
                        }
                        return result;
                    }
                }

                @Override
                public void clearLogs() {
                    enforce();
                    synchronized (logsLock) {
                        logs.clear();
                    }
                }

                @Override
                public BlockDeviceEntry[] listBlockDevices() {
                    enforce();
                    return runIo(
                            () -> {
                                BlockDeviceInfo[] raw = requireBlockService().listBlockDevices();
                                if (raw == null) return new BlockDeviceEntry[0];
                                BlockDeviceEntry[] out = new BlockDeviceEntry[raw.length];
                                for (int i = 0; i < raw.length; i++)
                                    out[i] = toBlockDeviceEntry(raw[i]);
                                return out;
                            });
                }

                @Override
                public DmDeviceEntry[] listDmDevices() {
                    enforce();
                    return runIo(
                            () -> {
                                DmDeviceInfo[] raw = requireBlockService().listDmDevices();
                                if (raw == null) return new DmDeviceEntry[0];
                                DmDeviceEntry[] out = new DmDeviceEntry[raw.length];
                                for (int i = 0; i < raw.length; i++)
                                    out[i] = toDmDeviceEntry(raw[i]);
                                return out;
                            });
                }

                @Override
                public ManagedResourceEntry[] listManagedResources() {
                    enforce();
                    return runIo(
                            () -> {
                                IBlockService b = requireBlockService();
                                ArrayList<ManagedResourceEntry> out = new ArrayList<>();
                                String after = "";
                                while (true) {
                                    ResourceInfo[] page = b.listResources(after, 64);
                                    if (page == null || page.length == 0) break;
                                    for (ResourceInfo r : page)
                                        out.add(toManagedResourceEntry(r));
                                    after = page[page.length - 1].id;
                                }
                                return out.toArray(new ManagedResourceEntry[0]);
                            });
                }

                @Override
                public AvbInfoEntry inspectAvbHashtree(String deviceOrId) {
                    enforce();
                    if (deviceOrId == null || deviceOrId.isEmpty())
                        throw new IllegalArgumentException("deviceOrId required");
                    return runIo(
                            () ->
                                    toAvbInfoEntry(
                                            requireBlockService().inspectAvbHashtree(deviceOrId)));
                }

                @Override
                public String attachLoop(
                        String name,
                        String imageName,
                        long offsetBytes,
                        long sizeLimitBytes,
                        boolean readOnly) {
                    enforce();
                    return runIo(
                            () -> {
                                String id =
                                        requireBlockService()
                                                .attachLoop(
                                                        name,
                                                        imageName,
                                                        offsetBytes,
                                                        sizeLimitBytes,
                                                        readOnly);
                                log("INFO", "Block", "挂载 loop: " + id + " (" + imageName + ")");
                                return id;
                            });
                }

                @Override
                public void detachLoop(String id) {
                    enforce();
                    runIo(
                            () -> {
                                requireBlockService().detachLoop(id);
                                log("INFO", "Block", "卸载 loop: " + id);
                                return null;
                            });
                }

                @Override
                public String createLinear(
                        String name,
                        String device,
                        long offsetSectors,
                        long sectors,
                        boolean readOnly) {
                    enforce();
                    return runIo(
                            () -> {
                                String id =
                                        requireBlockService()
                                                .createLinear(
                                                        name,
                                                        device,
                                                        offsetSectors,
                                                        sectors,
                                                        readOnly);
                                log("INFO", "DM", "创建 dm-linear: " + id + " -> " + device);
                                return id;
                            });
                }

                @Override
                public String createVerityFromAvb(
                        String name, String deviceOrId, String verityMode) {
                    enforce();
                    return runIo(
                            () -> {
                                String mode = verityMode == null ? "" : verityMode;
                                String id =
                                        requireBlockService()
                                                .createVerityFromAvb(name, deviceOrId, mode);
                                log(
                                        "INFO",
                                        "Verity",
                                        "基于 AVB 创建 dm-verity: " + id + " (" + deviceOrId + ")");
                                return id;
                            });
                }

                @Override
                public String createVerityManual(
                        String name,
                        String dataDevice,
                        String hashDevice,
                        int dataBlockSize,
                        int hashBlockSize,
                        long dataBlocks,
                        long hashStartBlock,
                        String algorithm,
                        String rootDigest,
                        String salt) {
                    enforce();
                    return runIo(
                            () -> {
                                VerityConfig cfg = new VerityConfig();
                                cfg.dataDevice = nonNull(dataDevice);
                                cfg.hashDevice = nonNull(hashDevice);
                                cfg.version = 1;
                                cfg.dataBlockSize = dataBlockSize > 0 ? dataBlockSize : 4096;
                                cfg.hashBlockSize = hashBlockSize > 0 ? hashBlockSize : 4096;
                                cfg.dataBlocks = dataBlocks;
                                cfg.hashStartBlock = hashStartBlock;
                                cfg.algorithm =
                                        (algorithm == null || algorithm.isEmpty())
                                                ? "sha256"
                                                : algorithm;
                                cfg.rootDigest = nonNull(rootDigest);
                                cfg.salt = nonNull(salt);
                                String id = requireBlockService().createVerity(name, cfg);
                                log(
                                        "INFO",
                                        "Verity",
                                        "手动创建 dm-verity: " + id + " (" + dataDevice + ")");
                                return id;
                            });
                }

                @Override
                public String createCrypt(
                        String name,
                        String device,
                        String cipher,
                        byte[] key,
                        long sectors,
                        long offsetSectors,
                        long ivOffsetSectors,
                        boolean readOnly) {
                    try {
                        enforce();
                        if (key == null || key.length == 0)
                            throw new IllegalArgumentException("crypt key required");
                        final String resolvedCipher =
                                (cipher == null || cipher.isEmpty())
                                        ? "aes-xts-plain64"
                                        : cipher;
                        return runIo(
                                () -> {
                                    CryptConfig cfg = new CryptConfig();
                                    cfg.device = nonNull(device);
                                    cfg.cipher = resolvedCipher;
                                    cfg.key = key;
                                    cfg.sectors = sectors;
                                    cfg.offsetSectors = offsetSectors;
                                    cfg.ivOffsetSectors = ivOffsetSectors;
                                    cfg.readOnly = readOnly;
                                    try {
                                        String id = requireBlockService().createCrypt(name, cfg);
                                        // Never log dm-crypt key material.
                                        log(
                                                "INFO",
                                                "Crypt",
                                                "创建 dm-crypt: "
                                                        + id
                                                        + " -> "
                                                        + device
                                                        + " ("
                                                        + resolvedCipher
                                                        + ")");
                                        return id;
                                    } finally {
                                        Arrays.fill(key, (byte) 0);
                                        if (cfg.key != null) Arrays.fill(cfg.key, (byte) 0);
                                    }
                                });
                    } finally {
                        if (key != null) Arrays.fill(key, (byte) 0);
                    }
                }

                @Override
                public void removeMapping(String id) {
                    enforce();
                    runIo(
                            () -> {
                                requireBlockService().removeMapping(id);
                                log("INFO", "DM", "移除 DM 映射: " + id);
                                return null;
                            });
                }

                @Override
                public void setMappingSuspended(String id, boolean suspended) {
                    enforce();
                    runIo(
                            () -> {
                                requireBlockService().setMappingSuspended(id, suspended);
                                log(
                                        "INFO",
                                        "DM",
                                        (suspended ? "挂起 DM 映射: " : "恢复 DM 映射: ") + id);
                                return null;
                            });
                }

                @Override
                public void forgetMissingResource(String id) {
                    enforce();
                    runIo(
                            () -> {
                                requireBlockService().forgetMissingResource(id);
                                log("INFO", "Block", "清理缺失资源记录: " + id);
                                return null;
                            });
                }

                @Override
                public String mountManagedDevice(String id, String fsType, boolean readOnly) {
                    enforce();
                    return runIo(
                            () -> {
                                String path =
                                        requireBlockService()
                                                .mountFilesystem(id, nonNull(fsType), readOnly);
                                log("INFO", "Block", "挂载托管设备: " + id + " -> " + path);
                                return nonNull(path);
                            });
                }

                @Override
                public void unmountManagedDevice(String id) {
                    enforce();
                    runIo(
                            () -> {
                                requireBlockService().unmountFilesystem(id);
                                log("INFO", "Block", "卸载托管设备: " + id);
                                return null;
                            });
                }

                @Override
                public void formatManagedDevice(String id, String fsType) {
                    enforce();
                    final String safeId = nonNull(id);
                    final String safeFs = nonNull(fsType);
                    runIo(
                            () -> {
                                try {
                                    requireBlockService().formatFilesystem(safeId, safeFs);
                                    log("INFO", "Block", "格式化托管设备: " + safeId + " (" + safeFs + ")");
                                } catch (Exception e) {
                                    log(
                                            "ERROR",
                                            "Block",
                                            "格式化托管设备失败: "
                                                    + safeId
                                                    + " ("
                                                    + safeFs
                                                    + ") -> "
                                                    + e.getMessage());
                                    throw e;
                                }
                                return null;
                            },
                            125);
                }

                @Override
                public int checkManagedDevice(String id, String fsType) {
                    enforce();
                    final String safeId = nonNull(id);
                    final String safeFs = nonNull(fsType);
                    return runIo(
                            () -> {
                                try {
                                    int exitCode =
                                            requireBlockService().checkFilesystem(safeId, safeFs);
                                    String fsLabel = safeFs.isEmpty() ? "auto" : safeFs;
                                    log(
                                            exitCode == 0 ? "INFO" : "WARN",
                                            "Block",
                                            "检查文件系统: "
                                                    + safeId
                                                    + " ("
                                                    + fsLabel
                                                    + ") -> exit="
                                                    + exitCode);
                                    return exitCode;
                                } catch (Exception e) {
                                    log(
                                            "ERROR",
                                            "Block",
                                            "检查文件系统失败: "
                                                    + safeId
                                                    + " -> "
                                                    + e.getMessage());
                                    throw e;
                                }
                            },
                            125);
                }

                @Override
                public DsuSlotEntry[] listDsuSlots() {
                    enforce();
                    return runIo(
                            () -> {
                                DsuSlotInfo[] raw = requireBlockService().listDsuSlots();
                                if (raw == null) return new DsuSlotEntry[0];
                                DsuSlotEntry[] out = new DsuSlotEntry[raw.length];
                                for (int i = 0; i < raw.length; i++)
                                    out[i] = toDsuSlotEntry(raw[i]);
                                return out;
                            });
                }

                @Override
                public DsuPartitionEntry mapDsuPartition(
                        String slot, String partitionName, boolean enableVerity, boolean readOnly) {
                    enforce();
                    return runIo(
                            () -> {
                                DsuPartitionInfo info =
                                        requireBlockService()
                                                .mapDsuPartition(
                                                        slot,
                                                        partitionName,
                                                        enableVerity,
                                                        readOnly);
                                log(
                                        "INFO",
                                        "DSU",
                                        "映射 DSU 分区: "
                                                + slot
                                                + "/"
                                                + partitionName
                                                + (enableVerity ? " (verity)" : ""));
                                return toDsuPartitionEntry(info);
                            });
                }

                @Override
                public void unmapDsuPartition(String slot, String partitionName) {
                    enforce();
                    runIo(
                            () -> {
                                requireBlockService().unmapDsuPartition(slot, partitionName);
                                log("INFO", "DSU", "取消映射 DSU 分区: " + slot + "/" + partitionName);
                                return null;
                            });
                }

                @Override
                public String mountDsuPartition(
                        String slot, String partitionName, String fsType, boolean readOnly) {
                    enforce();
                    return runIo(
                            () -> {
                                String path =
                                        requireBlockService()
                                                .mountDsuPartition(
                                                        slot,
                                                        partitionName,
                                                        nonNull(fsType),
                                                        readOnly);
                                log(
                                        "INFO",
                                        "DSU",
                                        "挂载 DSU 分区: "
                                                + slot
                                                + "/"
                                                + partitionName
                                                + " -> "
                                                + path);
                                return nonNull(path);
                            });
                }

                @Override
                public void unmountDsuPartition(String slot, String partitionName) {
                    enforce();
                    runIo(
                            () -> {
                                requireBlockService().unmountDsuPartition(slot, partitionName);
                                log("INFO", "DSU", "卸载 DSU 分区: " + slot + "/" + partitionName);
                                return null;
                            });
                }

                @Override
                public String mountDsuUserdataAsExternal(
                        String slot, int userId, String secret, boolean readOnly) {
                    enforce();
                    if (slot == null || slot.isEmpty())
                        throw new IllegalArgumentException("slot required");
                    if (userId < 0)
                        throw new IllegalArgumentException("invalid userId");
                    final String safeSecret = secret == null ? "" : secret;
                    return runIo(
                            () -> {
                                String path =
                                        requireBlockService()
                                                .mountDsuUserdataAsExternal(
                                                        slot, userId, safeSecret, readOnly);
                                // Never log DSU userdata secret/credential.
                                log(
                                        "INFO",
                                        "DSU",
                                        "挂载 DSU Userdata 外置存储: slot="
                                                + slot
                                                + ", userId="
                                                + userId
                                                + ", readOnly="
                                                + readOnly
                                                + " -> "
                                                + nonNull(path));
                                return nonNull(path);
                            });
                }

                @Override
                public void unmountDsuUserdataExternal(String slot) {
                    enforce();
                    if (slot == null || slot.isEmpty())
                        throw new IllegalArgumentException("slot required");
                    runIo(
                            () -> {
                                requireBlockService().unmountDsuUserdataExternal(slot);
                                log("INFO", "DSU", "卸载 DSU Userdata 外置存储: slot=" + slot);
                                return null;
                            });
                }
            };

    private static boolean overlaps(String a, String b) {
        return a.equals(b) || a.startsWith(b + "/") || b.startsWith(a + "/");
    }

    private static boolean rulesConflict(MountRule a, MountRule b) {
        boolean aHide = "hide".equals(a.mode);
        boolean bHide = "hide".equals(b.mode);
        if (aHide && bHide) {
            // Multiple hide rules in the same parent directory are grouped together;
            // they conflict only if one target equals or is an ancestor of the other.
            return overlaps(a.target, b.target);
        }
        String aMount = aHide ? parentDir(a.target) : a.target;
        String bMount = bHide ? parentDir(b.target) : b.target;
        return overlaps(aMount, bMount);
    }

    private static String parentDir(String path) {
        int slash = path.lastIndexOf('/');
        if (slash <= 0) return "/";
        return path.substring(0, slash);
    }

    private static String leafName(String path) {
        int slash = path.lastIndexOf('/');
        return slash < 0 ? path : path.substring(slash + 1);
    }

    private static boolean isSystemPath(String target) {
        if (target == null || target.length() > 1024) return false;
        if (!target.matches("/(system|vendor|product|system_ext|odm)(/[A-Za-z0-9_.+@-]+)*"))
            return false;
        List<String> parts = Arrays.asList(target.split("/"));
        return !parts.contains("..") && !parts.contains(".");
    }

    private static boolean isUserStoragePath(String target, int userId) {
        if (target == null || target.length() > 1024) return false;
        String prefix = "/storage/emulated/" + userId + "/";
        if (!target.startsWith(prefix) || target.endsWith("/")) return false;
        if (target.contains("\0") || target.contains("\n") || target.contains("\r")) return false;
        String rest = target.substring(prefix.length());
        if (rest.isEmpty()) return false;
        for (String seg : rest.split("/", -1)) {
            if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg)) return false;
        }
        return true;
    }

    private static boolean isDataToolPath(String target, boolean requireChild) {
        if (target == null || target.length() > 1024 || target.endsWith("/")) return false;
        if (target.contains("\0") || target.contains("\n") || target.contains("\r")) return false;
        String matchedPrefix = null;
        for (String prefix : new String[] {"/data/local/tmp", "/data/adb"}) {
            if (target.equals(prefix)) {
                return !requireChild;
            }
            if (target.startsWith(prefix + "/")) {
                matchedPrefix = prefix;
                break;
            }
        }
        if (matchedPrefix == null) return false;
        String rest = target.substring(matchedPrefix.length() + 1);
        if (rest.isEmpty()) return false;
        for (String seg : rest.split("/", -1)) {
            if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg)) return false;
        }
        return true;
    }

    private static boolean isAssetHexId(String id) {
        return id != null && id.matches("[0-9a-f]{32}");
    }

    private static boolean isManagedBlockId(String id) {
        return id != null && id.matches("(dm|loop):[A-Za-z0-9_-]{1,64}");
    }

    private static final class DsuSpec {
        final String slot;
        final String partition;
        final boolean verity;

        DsuSpec(String slot, String partition, boolean verity) {
            this.slot = slot;
            this.partition = partition;
            this.verity = verity;
        }
    }

    private static DsuSpec parseDsuExtra(String extra) {
        if (extra == null || extra.isEmpty())
            throw new IllegalArgumentException("DSU extra (<slot>/<partition>[:verity]) required");
        boolean verity = extra.endsWith(":verity");
        String body = verity ? extra.substring(0, extra.length() - ":verity".length()) : extra;
        String[] parts = body.split("/", -1);
        if (parts.length != 2)
            throw new IllegalArgumentException("DSU extra must be <slot>/<partition>[:verity]");
        String slot = parts[0];
        String partition = parts[1];
        if (!slot.matches("[A-Za-z0-9_.-]{1,64}")
                || !partition.matches("[A-Za-z0-9_.-]{1,64}")
                || ".".equals(slot)
                || "..".equals(slot)
                || ".".equals(partition)
                || "..".equals(partition)) {
            throw new IllegalArgumentException("invalid DSU slot or partition name");
        }
        return new DsuSpec(slot, partition, verity);
    }

    private void validate(MountRule r, int callerUser, int[] visibleUsers) throws Exception {
        if (r == null || r.packageName == null || r.target == null || r.mode == null)
            throw new IllegalArgumentException("invalid rule");
        int targetUser =
                containsUser(visibleUsers, r.userId)
                        ? r.userId
                        : (r.userId == 0 ? callerUser : -1);
        if (targetUser < 0) throw new SecurityException("rule user outside caller profile group");
        getPackageManager().getApplicationInfoAsUser(r.packageName, 0, targetUser);
        r.userId = targetUser;
        if (r.assetId == null) r.assetId = "";
        if (r.relativePath == null) r.relativePath = "";
        if (r.filesystem == null) r.filesystem = "";
        if (r.extra == null) r.extra = "";

        if (r.relativePath.length() > 1024
                || r.relativePath.startsWith("/")
                || Arrays.asList(r.relativePath.split("/")).contains(".."))
            throw new IllegalArgumentException("relative path");

        switch (r.mode) {
            case "hide": {
                boolean validSys = isSystemPath(r.target) && r.target.split("/").length >= 3;
                boolean validStorage = isUserStoragePath(r.target, targetUser);
                boolean validData = isDataToolPath(r.target, true);
                if (!validSys && !validStorage && !validData)
                    throw new IllegalArgumentException("invalid hide target");
                r.assetId = "";
                r.relativePath = "";
                r.filesystem = "";
                r.extra = "";
                break;
            }
            case "hide_contents": {
                if (!isSystemPath(r.target)
                        && !isUserStoragePath(r.target, targetUser)
                        && !isDataToolPath(r.target, false))
                    throw new IllegalArgumentException("invalid hide_contents target");
                r.assetId = "";
                r.relativePath = "";
                r.filesystem = "";
                r.extra = "";
                break;
            }
            case "magic": {
                if (!isSystemPath(r.target))
                    throw new IllegalArgumentException("invalid system target");
                assets.enforceOwner(r.assetId, callerUser);
                if (!"READY".equals(assets.status(r.assetId)))
                    throw new IllegalArgumentException("asset is not ready");
                if (assets.isImage(r.assetId) || !assets.isDirectory(r.assetId))
                    throw new IllegalArgumentException("magic mode requires a directory asset");
                r.filesystem = r.filesystem.isEmpty() ? "ext4" : r.filesystem;
                r.extra = "";
                break;
            }
            case "bind_file": {
                if (!isSystemPath(r.target))
                    throw new IllegalArgumentException("invalid system target");
                assets.enforceOwner(r.assetId, callerUser);
                if (!"READY".equals(assets.status(r.assetId)))
                    throw new IllegalArgumentException("asset is not ready");
                if (!assets.isRegularFile(r.assetId))
                    throw new IllegalArgumentException("bind_file requires a single file asset");
                r.filesystem = r.filesystem.isEmpty() ? "ext4" : r.filesystem;
                r.extra = "";
                break;
            }
            case "block": {
                if (!isSystemPath(r.target))
                    throw new IllegalArgumentException("invalid system target");
                if (!isManagedBlockId(r.assetId)) {
                    assets.enforceOwner(r.assetId, callerUser);
                    if (!"READY".equals(assets.status(r.assetId)))
                        throw new IllegalArgumentException("asset is not ready");
                    if (!assets.isImage(r.assetId))
                        throw new IllegalArgumentException("asset type mismatch");
                }
                if (!"ext4".equals(r.filesystem)
                        && !"f2fs".equals(r.filesystem)
                        && !"erofs".equals(r.filesystem))
                    throw new IllegalArgumentException("filesystem");
                r.extra = "";
                break;
            }
            case "dsu": {
                if (!isSystemPath(r.target))
                    throw new IllegalArgumentException("invalid system target");
                parseDsuExtra(r.extra);
                if (!r.filesystem.isEmpty()
                        && !"ext4".equals(r.filesystem)
                        && !"f2fs".equals(r.filesystem)
                        && !"erofs".equals(r.filesystem))
                    throw new IllegalArgumentException("filesystem");
                r.assetId = "";
                break;
            }
            default:
                throw new IllegalArgumentException("unsupported mode: " + r.mode);
        }
    }

    private ArrayList<ProcessInfo> processes() throws Exception {
        return processes(requireMountns());
    }

    private ArrayList<ProcessInfo> processes(IMountNamespaceService mns) throws Exception {
        ArrayList<ProcessInfo> result = new ArrayList<>();
        int after = 0;
        while (true) {
            ProcessInfo[] page = mns.listProcesses(after, 64);
            if (page == null || page.length == 0) return result;
            result.addAll(Arrays.asList(page));
            after = page[page.length - 1].pid;
        }
    }

    private Map<Integer, HashSet<String>> runningPackages() {
        Map<Integer, HashSet<String>> result = new HashMap<>();
        List<ActivityManager.RunningAppProcessInfo> running =
                getSystemService(ActivityManager.class).getRunningAppProcesses();
        if (running != null) {
            for (ActivityManager.RunningAppProcessInfo p : running) {
                if (p.pkgList != null)
                    result.put(p.pid, new HashSet<>(Arrays.asList(p.pkgList)));
            }
        }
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

    private static final class UserApp {
        final ApplicationInfo app;
        final int userId;

        UserApp(ApplicationInfo app, int userId) {
            this.app = app;
            this.userId = userId;
        }
    }

    private AppEntry[] applications(int[] users, boolean runningOnly, String after, int max)
            throws Exception {
        requireReady();
        IMountNamespaceService mns = requireMountns();
        ArrayList<ProcessInfo> procs = processes(mns);
        Map<Integer, HashSet<String>> running = runningPackages();

        Map<String, Integer> ruleCounts = new HashMap<>();
        for (MountRule r : rulesSnapshot) {
            String k = r.packageName + "\0" + r.userId;
            ruleCounts.put(k, ruleCounts.getOrDefault(k, 0) + 1);
        }

        ArrayList<UserApp> installed = new ArrayList<>();
        PackageManager pm = getPackageManager();
        for (int u : users) {
            try {
                List<ApplicationInfo> apps = pm.getInstalledApplicationsAsUser(0, u);
                if (apps != null) {
                    for (ApplicationInfo app : apps) installed.add(new UserApp(app, u));
                }
            } catch (Exception e) {
                Log.w(TAG, "Cannot query installed apps for user " + u, e);
            }
        }
        installed.sort(
                Comparator.comparing((UserApp ua) -> ua.app.packageName)
                        .thenComparingInt(ua -> ua.userId));

        ArrayList<AppEntry> result = new ArrayList<>();
        for (UserApp ua : installed) {
            ApplicationInfo app = ua.app;
            if (!after.isEmpty() && app.packageName.compareTo(after) <= 0) continue;
            int[] pids =
                    procs.stream()
                            .filter(p -> matches(app, p, running))
                            .mapToInt(p -> p.pid)
                            .toArray();
            if (runningOnly && pids.length == 0) continue;
            AppEntry item = new AppEntry();
            item.packageName = app.packageName;
            item.label = app.loadLabel(pm).toString();
            if (item.label.length() > 512) item.label = item.label.substring(0, 512);
            item.uid = app.uid;
            item.userId = ua.userId;
            item.isSystem =
                    (app.flags
                                    & (ApplicationInfo.FLAG_SYSTEM
                                            | ApplicationInfo.FLAG_UPDATED_SYSTEM_APP))
                            != 0;
            item.pids = pids;
            item.ruleCount = ruleCounts.getOrDefault(app.packageName + "\0" + ua.userId, 0);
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

    private boolean isRuleAppliedInJournal(String ruleId) {
        if (applied == null) return false;
        for (String key : keys(applied)) {
            if ("boot".equals(key)) continue;
            JSONObject entry = applied.optJSONObject(key);
            if (entry == null) continue;
            if (ruleId.equals(entry.optString("rule"))) return true;
            JSONArray arr = entry.optJSONArray("rules");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    if (ruleId.equals(arr.optString(i))) return true;
                }
            }
        }
        return false;
    }

    private long mountId(ProcessInfo process, String target) throws Exception {
        return mountns.getMountId(process.pid, process.startTimeTicks, target);
    }

    private void persistRules() throws Exception {
        try {
            store.save(rules);
            refreshRuleIndexes();
        } catch (Exception e) {
            ready = false;
            message = "规则保存失败，已停止自动操作";
            log("ERROR", "Store", message + ": " + e.getMessage());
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
            log("ERROR", "Journal", message + ": " + e.getMessage());
            throw e;
        }
    }

    private static final class HideGroup {
        final String ns;
        final ProcessInfo representative;
        final String parentDir;
        final TreeSet<String> hiddenLeaves = new TreeSet<>();
        final ArrayList<MountRule> members = new ArrayList<>();
        final HashMap<String, HashSet<Integer>> rulePids = new HashMap<>();

        HideGroup(String ns, ProcessInfo representative, String parentDir) {
            this.ns = ns;
            this.representative = representative;
            this.parentDir = parentDir;
        }

        String[] sortedLeaves() {
            return hiddenLeaves.toArray(new String[0]);
        }

        JSONArray leavesJson() {
            JSONArray arr = new JSONArray();
            for (String leaf : hiddenLeaves) arr.put(leaf);
            return arr;
        }

        JSONArray ruleIdsJson() {
            JSONArray arr = new JSONArray();
            for (MountRule r : members) arr.put(r.id);
            return arr;
        }
    }

    private static boolean jsonStringArrayEquals(JSONArray a, String[] b) {
        if (a == null || a.length() != b.length) return false;
        for (int i = 0; i < b.length; i++) {
            if (!b[i].equals(a.optString(i))) return false;
        }
        return true;
    }

    private void unmountByMode(ProcessInfo p, String mode, String target) throws Exception {
        if ("magic".equals(mode) || "hide".equals(mode)) {
            mountns.unmountMagic(p.pid, p.startTimeTicks, target);
        } else if ("hide_contents".equals(mode)) {
            try {
                mountns.unmountMagic(p.pid, p.startTimeTicks, target);
            } catch (Exception e) {
                mountns.unmount(p.pid, p.startTimeTicks, target);
            }
        } else {
            mountns.unmount(p.pid, p.startTimeTicks, target);
        }
    }

    private void scan() {
        if (!ready) return;
        try {
            ArrayList<ProcessInfo> processes = processes();
            Map<Integer, HashSet<String>> running = runningPackages();
            Map<String, ProcessInfo> namespaces = new HashMap<>();
            for (ProcessInfo p : processes) {
                if (p.mountNamespaceId != null && !p.mountNamespaceId.isEmpty())
                    namespaces.put(p.mountNamespaceId, p);
            }

            // Pre-resolve ApplicationInfo and matching live processes per enabled rule.
            Map<String, ApplicationInfo> appCache = new HashMap<>();
            Map<String, Boolean> appMissing = new HashMap<>();
            Map<String, HideGroup> desiredHideGroups = new LinkedHashMap<>();

            for (MountRule rule : rules) {
                if (!rule.enabled) continue;
                String appKey = rule.packageName + "\0" + rule.userId;
                if (!appCache.containsKey(appKey) && !appMissing.containsKey(appKey)) {
                    try {
                        appCache.put(
                                appKey,
                                getPackageManager()
                                        .getApplicationInfoAsUser(
                                                rule.packageName, 0, rule.userId));
                    } catch (PackageManager.NameNotFoundException e) {
                        appMissing.put(appKey, Boolean.TRUE);
                    }
                }
                if (!"hide".equals(rule.mode)) continue;
                ApplicationInfo app = appCache.get(appKey);
                if (app == null) continue;
                String parent = parentDir(rule.target);
                String leaf = leafName(rule.target);
                for (ProcessInfo p : processes) {
                    if (!matches(app, p, running)
                            || p.mountNamespaceId == null
                            || p.mountNamespaceId.isEmpty()) continue;
                    String groupKey = p.mountNamespaceId + "|" + parent;
                    HideGroup group = desiredHideGroups.get(groupKey);
                    if (group == null) {
                        group = new HideGroup(p.mountNamespaceId, p, parent);
                        desiredHideGroups.put(groupKey, group);
                    }
                    group.hiddenLeaves.add(leaf);
                    if (!group.members.contains(rule)) group.members.add(rule);
                    group.rulePids
                            .computeIfAbsent(rule.id, k -> new HashSet<>())
                            .add(p.pid);
                }
            }

            // Phase 1: Remove mounts only if their recorded mount ID still matches;
            // never pop a foreign mount. For grouped hide mounts, also detach when
            // the desired hidden set for (ns, parentDir) changed so Phase 2 can re-apply.
            for (String key : keys(applied)) {
                if ("boot".equals(key)) continue;
                JSONObject entry = applied.getJSONObject(key);
                ProcessInfo p = namespaces.get(entry.getString("ns"));
                if (p == null) {
                    applied.remove(key);
                    continue;
                }
                String entryMode = entry.optString("mode");
                String entryTarget = entry.getString("target");
                boolean shouldDetach;
                if ("hide".equals(entryMode)) {
                    HideGroup desired = desiredHideGroups.get(key);
                    shouldDetach =
                            desired == null
                                    || !jsonStringArrayEquals(
                                            entry.optJSONArray("hidden"), desired.sortedLeaves());
                } else {
                    MountRule rule =
                            rules.stream()
                                    .filter(r -> r.id.equals(entry.optString("rule")))
                                    .findFirst()
                                    .orElse(null);
                    shouldDetach = (rule == null || !rule.enabled);
                }
                if (shouldDetach) {
                    long actual = mountId(p, entryTarget);
                    if (entry.getLong("mount") < 0 && actual != entry.optLong("baseline", -1))
                        throw new IllegalStateException(
                                "上次挂载结果不确定，需要先核实目标 " + entryTarget);
                    if (entry.getLong("mount") >= 0 && actual == entry.getLong("mount")) {
                        unmountByMode(p, entryMode, entryTarget);
                        log("INFO", "Unmount", "已撤销挂载 [" + entryMode + "] " + entryTarget);
                    }
                    applied.remove(key);
                }
            }
            persistJournal();

            // Track per-rule stats across both regular rules and grouped hide rules.
            Map<String, int[]> hideStats = new HashMap<>();
            Map<String, String> hideErrors = new HashMap<>();
            Map<String, HashSet<Integer>> hideAppliedPids = new HashMap<>();
            HashSet<Integer> allAppliedPids = new HashSet<>();

            // Phase 2A: Apply non-"hide" rules (magic, hide_contents, bind_file, block, dsu).
            for (MountRule rule : rules) {
                if (!rule.enabled) {
                    rule.status = "已停用";
                    rule.appliedPidCount = 0;
                    continue;
                }
                if ("hide".equals(rule.mode)) continue;

                String appKey = rule.packageName + "\0" + rule.userId;
                ApplicationInfo app = appCache.get(appKey);
                if (app == null) {
                    rule.status = "应用未安装";
                    rule.appliedPidCount = 0;
                    continue;
                }

                Map<String, ProcessInfo> nsRep = new LinkedHashMap<>();
                Map<String, HashSet<Integer>> nsPids = new HashMap<>();
                for (ProcessInfo p : processes) {
                    if (!matches(app, p, running)
                            || p.mountNamespaceId == null
                            || p.mountNamespaceId.isEmpty()) continue;
                    nsRep.putIfAbsent(p.mountNamespaceId, p);
                    nsPids.computeIfAbsent(p.mountNamespaceId, k -> new HashSet<>()).add(p.pid);
                }

                int ok = 0, failed = 0;
                String error = "";
                HashSet<Integer> rulePids = new HashSet<>();
                for (Map.Entry<String, ProcessInfo> nsEntry : nsRep.entrySet()) {
                    String nsId = nsEntry.getKey();
                    ProcessInfo p = nsEntry.getValue();
                    String key = nsId + "|" + rule.target;
                    try {
                        for (String otherKey : keys(applied)) {
                            if ("boot".equals(otherKey) || otherKey.equals(key)) continue;
                            JSONObject other = applied.getJSONObject(otherKey);
                            if (other.getString("ns").equals(nsId)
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
                                rulePids.addAll(nsPids.get(nsId));
                                continue;
                            }
                            throw new IllegalStateException("挂载已被外部修改；请删除规则后重新应用");
                        }
                        long baseline = mountId(p, rule.target);
                        for (String otherKey : keys(applied)) {
                            if ("boot".equals(otherKey)) continue;
                            JSONObject other = applied.getJSONObject(otherKey);
                            if (other.getString("ns").equals(nsId)
                                    && other.optLong("mount", -1) == baseline)
                                throw new IllegalStateException("目标通过别名指向已有规则挂载");
                        }
                        applied.put(
                                key,
                                new JSONObject()
                                        .put("rule", rule.id)
                                        .put("mode", rule.mode)
                                        .put("ns", nsId)
                                        .put("target", rule.target)
                                        .put("mount", -1)
                                        .put("baseline", baseline));
                        persistJournal(); // Intent is durable before the native operation.
                        if ("magic".equals(rule.mode)) {
                            try (ParcelFileDescriptor source =
                                    ParcelFileDescriptor.open(
                                            assets.path(rule.assetId),
                                            ParcelFileDescriptor.MODE_READ_ONLY)) {
                                mountns.magicMount(p.pid, p.startTimeTicks, source, rule.target);
                            }
                        } else if ("hide_contents".equals(rule.mode)) {
                            mountns.maskDirectory(p.pid, p.startTimeTicks, rule.target);
                        } else if ("bind_file".equals(rule.mode)) {
                            mountns.bindMount(
                                    p.pid,
                                    p.startTimeTicks,
                                    assets.path(rule.assetId).getPath(),
                                    rule.target);
                        } else if ("dsu".equals(rule.mode)) {
                            DsuSpec spec = parseDsuExtra(rule.extra);
                            prepareDsuPartition(
                                    spec.slot, spec.partition, spec.verity, rule.filesystem);
                            block.bindDsuToProcess(
                                    spec.slot,
                                    spec.partition,
                                    rule.relativePath,
                                    p.pid,
                                    p.startTimeTicks,
                                    rule.target);
                        } else {
                            String dm =
                                    isManagedBlockId(rule.assetId)
                                            ? prepareManagedBlock(rule.assetId, rule.filesystem)
                                            : prepareBlock(rule.assetId, rule.filesystem);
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
                                        .put("ns", nsId)
                                        .put("target", rule.target)
                                        .put("mount", id));
                        persistJournal();
                        ok++;
                        rulePids.addAll(nsPids.get(nsId));
                        log(
                                "INFO",
                                "Apply",
                                "已应用 ["
                                        + rule.mode
                                        + "] "
                                        + rule.packageName
                                        + " -> "
                                        + rule.target
                                        + " (PID "
                                        + p.pid
                                        + ")");
                    } catch (Exception e) {
                        JSONObject pending = applied.optJSONObject(key);
                        if (pending != null && pending.optLong("mount", -1) < 0) {
                            try {
                                if (mountId(p, rule.target) == pending.optLong("baseline", -1)) {
                                    applied.remove(key);
                                    persistJournal();
                                }
                            } catch (Exception inspect) {
                                Log.w(TAG, "Cannot reconcile operation", inspect);
                            }
                        }
                        if (!ready) return;
                        failed++;
                        error = e.toString();
                        if (error.length() > 1024) error = error.substring(0, 1024);
                        log(
                                "ERROR",
                                "Apply",
                                "应用失败 ["
                                        + rule.mode
                                        + "] "
                                        + rule.packageName
                                        + " -> "
                                        + rule.target
                                        + ": "
                                        + e.getMessage());
                    }
                }
                rule.appliedPidCount = rulePids.size();
                allAppliedPids.addAll(rulePids);
                rule.status =
                        "已应用 "
                                + ok
                                + " 个 namespace"
                                + (failed > 0
                                        ? "，失败 " + failed + ": " + error
                                        : ok == 0 ? "，等待应用启动" : "");
            }

            // Phase 2B: Apply grouped "hide" rules (one hidePaths call per ns + parentDir).
            for (Map.Entry<String, HideGroup> entry : desiredHideGroups.entrySet()) {
                String key = entry.getKey();
                HideGroup group = entry.getValue();
                ProcessInfo p = group.representative;
                String[] leaves = group.sortedLeaves();
                try {
                    for (String otherKey : keys(applied)) {
                        if ("boot".equals(otherKey) || otherKey.equals(key)) continue;
                        JSONObject other = applied.getJSONObject(otherKey);
                        if (other.getString("ns").equals(group.ns)
                                && overlaps(other.getString("target"), group.parentDir))
                            throw new IllegalStateException("共享 namespace 中已有重叠目标");
                    }
                    JSONObject previous = applied.optJSONObject(key);
                    if (previous != null) {
                        if (!"hide".equals(previous.optString("mode")))
                            throw new IllegalStateException("共享 namespace 的规则目标冲突");
                        if (previous.getLong("mount") < 0)
                            throw new IllegalStateException("上次隐藏未确认，需核实后删除规则再重试");
                        if (jsonStringArrayEquals(previous.optJSONArray("hidden"), leaves)
                                && mountId(p, group.parentDir) == previous.getLong("mount")) {
                            for (MountRule member : group.members) {
                                hideStats.computeIfAbsent(member.id, k -> new int[2])[0]++;
                                HashSet<Integer> pids = group.rulePids.get(member.id);
                                if (pids != null) {
                                    hideAppliedPids
                                            .computeIfAbsent(member.id, k -> new HashSet<>())
                                            .addAll(pids);
                                }
                            }
                            continue;
                        }
                        throw new IllegalStateException("隐藏挂载已被外部修改；请删除规则后重新应用");
                    }
                    long baseline = mountId(p, group.parentDir);
                    for (String otherKey : keys(applied)) {
                        if ("boot".equals(otherKey)) continue;
                        JSONObject other = applied.getJSONObject(otherKey);
                        if (other.getString("ns").equals(group.ns)
                                && other.optLong("mount", -1) == baseline)
                            throw new IllegalStateException("目标通过别名指向已有规则挂载");
                    }
                    applied.put(
                            key,
                            new JSONObject()
                                    .put("rule", group.members.get(0).id)
                                    .put("rules", group.ruleIdsJson())
                                    .put("hidden", group.leavesJson())
                                    .put("mode", "hide")
                                    .put("ns", group.ns)
                                    .put("target", group.parentDir)
                                    .put("mount", -1)
                                    .put("baseline", baseline));
                    persistJournal();
                    mountns.hidePaths(p.pid, p.startTimeTicks, group.parentDir, leaves);
                    long id = mountId(p, group.parentDir);
                    if (id < 0) throw new IllegalStateException("无法确认隐藏挂载；停止自动操作");
                    applied.put(
                            key,
                            new JSONObject()
                                    .put("rule", group.members.get(0).id)
                                    .put("rules", group.ruleIdsJson())
                                    .put("hidden", group.leavesJson())
                                    .put("mode", "hide")
                                    .put("ns", group.ns)
                                    .put("target", group.parentDir)
                                    .put("mount", id));
                    persistJournal();
                    for (MountRule member : group.members) {
                        hideStats.computeIfAbsent(member.id, k -> new int[2])[0]++;
                        HashSet<Integer> pids = group.rulePids.get(member.id);
                        if (pids != null) {
                            hideAppliedPids
                                    .computeIfAbsent(member.id, k -> new HashSet<>())
                                    .addAll(pids);
                        }
                    }
                    log(
                            "INFO",
                            "Hide",
                            "已隐藏 "
                                    + group.parentDir
                                    + " 下 "
                                    + Arrays.toString(leaves)
                                    + " (PID "
                                    + p.pid
                                    + ")");
                } catch (Exception e) {
                    JSONObject pending = applied.optJSONObject(key);
                    if (pending != null && pending.optLong("mount", -1) < 0) {
                        try {
                            if (mountId(p, group.parentDir) == pending.optLong("baseline", -1)) {
                                applied.remove(key);
                                persistJournal();
                            }
                        } catch (Exception inspect) {
                            Log.w(TAG, "Cannot reconcile hide operation", inspect);
                        }
                    }
                    if (!ready) return;
                    String err = e.toString();
                    if (err.length() > 1024) err = err.substring(0, 1024);
                    for (MountRule member : group.members) {
                        hideStats.computeIfAbsent(member.id, k -> new int[2])[1]++;
                        hideErrors.put(member.id, err);
                    }
                    log("ERROR", "Hide", "隐藏失败 " + group.parentDir + ": " + e.getMessage());
                }
            }

            // Finalize status for "hide" rules.
            for (MountRule rule : rules) {
                if (!rule.enabled || !"hide".equals(rule.mode)) continue;
                String appKey = rule.packageName + "\0" + rule.userId;
                if (appMissing.containsKey(appKey)) {
                    rule.status = "应用未安装";
                    rule.appliedPidCount = 0;
                    continue;
                }
                int[] st = hideStats.get(rule.id);
                int ok = st == null ? 0 : st[0];
                int failed = st == null ? 0 : st[1];
                HashSet<Integer> pids = hideAppliedPids.get(rule.id);
                rule.appliedPidCount = pids == null ? 0 : pids.size();
                if (pids != null) allAppliedPids.addAll(pids);
                rule.status =
                        "已应用 "
                                + ok
                                + " 个 namespace"
                                + (failed > 0
                                        ? "，失败 "
                                                + failed
                                                + ": "
                                                + nonNull(hideErrors.get(rule.id))
                                        : ok == 0 ? "，等待应用启动" : "");
            }

            appliedProcessCount = allAppliedPids.size();
            refreshRuleIndexes();

            String cleanup = cleanupUnusedBlockResources();
            lastScan = System.currentTimeMillis();
            if (activeRuleCount == 0 && !hasAppliedMounts) {
                message = "空闲待命（无启用规则）" + cleanup;
            } else {
                message =
                        (processObserverRegistered ? "事件驱动跟踪中" : "自动跟踪中（2 秒扫描）")
                                + cleanup;
            }
        } catch (Exception e) {
            message = (ready ? "扫描失败: " : "自动操作已停止: ") + e;
            log("WARN", "Scan", message);
        }
    }

    private Map<String, ResourceInfo> resources() throws Exception {
        Map<String, ResourceInfo> result = new HashMap<>();
        String after = "";
        while (true) {
            ResourceInfo[] page = block.listResources(after, 64);
            if (page == null || page.length == 0) return result;
            for (ResourceInfo resource : page) result.put(resource.id, resource);
            after = page[page.length - 1].id;
        }
    }

    private String prepareManagedBlock(String id, String filesystem) throws Exception {
        requireBlockService();
        Map<String, ResourceInfo> current = resources();
        ResourceInfo info = current.get(id);
        if (info == null) throw new IllegalStateException("托管块设备不存在: " + id);
        if (info.mountPath == null || info.mountPath.isEmpty()) {
            block.mountFilesystem(id, filesystem, true);
            log("INFO", "Block", "为规则自动挂载托管设备: " + id + " (" + filesystem + ")");
        }
        return id;
    }

    private void prepareDsuPartition(
            String slot, String partition, boolean enableVerity, String filesystem)
            throws Exception {
        requireBlockService();
        DsuSlotInfo[] slots = block.listDsuSlots();
        DsuPartitionInfo target = null;
        if (slots != null) {
            for (DsuSlotInfo s : slots) {
                if (s != null && slot.equals(s.slot) && s.partitions != null) {
                    for (DsuPartitionInfo p : s.partitions) {
                        if (p != null && partition.equals(p.name)) {
                            target = p;
                            break;
                        }
                    }
                }
            }
        }
        if (target == null || !target.mapped) {
            target = block.mapDsuPartition(slot, partition, enableVerity, true);
            log(
                    "INFO",
                    "DSU",
                    "为规则自动映射 DSU 分区: "
                            + slot
                            + "/"
                            + partition
                            + (enableVerity ? " (verity)" : ""));
        }
        if (target == null || target.mountPath == null || target.mountPath.isEmpty()) {
            String fs = (filesystem == null || filesystem.isEmpty()) ? "" : filesystem;
            block.mountDsuPartition(slot, partition, fs, true);
            log("INFO", "DSU", "为规则自动挂载 DSU 分区: " + slot + "/" + partition);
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
                        && rules.stream().noneMatch(r -> asset.equals(r.assetId)))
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
