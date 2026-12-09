// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0
package org.avium.mountmanager.ui;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.ContentProvider;
import android.content.Intent;
import android.content.ServiceConnection;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.UserHandle;
import android.text.Editable;
import android.text.TextWatcher;
import android.widget.*;

import org.avium.mountmanager.AppEntry;
import org.avium.mountmanager.IMountManager;
import org.avium.mountmanager.MountRule;
import org.avium.mountmanager.ServiceState;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Presentation only. Privileged operations live in the separate Java service. */
public final class MainActivity extends Activity {
    private static final String SERVICE_PACKAGE = "org.avium.mountmanager";
    private static final int PICK_TREE = 1, PICK_IMAGE = 2;
    private final Handler handler = new Handler();
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private volatile IMountManager service;
    private TextView state;
    private EditText search;
    private Switch running;
    private LinearLayout applications, rules;
    private boolean bound, active, loading;
    private AppEntry selected;
    private String editingRule = "";
    private volatile String assetId = "",
            mode = "magic",
            draftTarget = "/system/etc",
            draftRelative = "",
            filesystem = "ext4";
    private AlertDialog editor;
    private TextView importState;
    private final ArrayList<AppEntry> appCache = new ArrayList<>();
    private final ServiceConnection connection =
            new ServiceConnection() {
                @Override
                public void onServiceConnected(ComponentName name, IBinder binder) {
                    service = IMountManager.Stub.asInterface(binder);
                    refresh();
                }

                @Override
                public void onServiceDisconnected(ComponentName name) {
                    service = null;
                    state.setText("Java 服务连接中断");
                }

                @Override
                public void onBindingDied(ComponentName name) {
                    service = null;
                    if (bound) {
                        unbindService(this);
                        bound = false;
                    }
                    bind();
                }
            };
    private final Runnable tick =
            new Runnable() {
                @Override
                public void run() {
                    if (active) {
                        refresh();
                        handler.postDelayed(this, 3000);
                    }
                }
            };

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private TextView text(String value, int size) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setPadding(0, dp(8), 0, dp(8));
        return view;
    }

    private Button button(String title, LinearLayout parent, Runnable action) {
        Button button = new Button(this);
        button.setText(title);
        parent.addView(button);
        button.setOnClickListener(v -> action.run());
        return button;
    }

    @Override
    public void onCreate(Bundle saved) {
        super.onCreate(saved);
        if (saved != null) {
            editingRule = saved.getString("editingRule", "");
            assetId = saved.getString("asset", "");
            mode = saved.getString("mode", "magic");
            draftTarget = saved.getString("target", "/system/etc");
            draftRelative = saved.getString("relative", "");
            filesystem = saved.getString("filesystem", "ext4");
            String pkg = saved.getString("package");
            if (pkg != null) {
                selected = new AppEntry();
                selected.packageName = pkg;
                selected.label = saved.getString("label", pkg);
            }
        }
        ScrollView scroll = new ScrollView(this);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(20), dp(36), dp(20), dp(24));
        scroll.addView(body);
        setContentView(scroll);
        body.addView(text("挂载视图", 28));
        state = text("连接 Java 服务…", 14);
        body.addView(state);
        button(
                "刷新状态 / 立即应用规则",
                body,
                () ->
                        async(
                                s -> {
                                    s.applyNow();
                                    return "已请求扫描";
                                }));
        body.addView(text("当前用户的应用", 20));
        running = new Switch(this);
        running.setText("仅显示运行中的应用");
        body.addView(running);
        running.setOnCheckedChangeListener((v, checked) -> refresh());
        search = new EditText(this);
        search.setSingleLine(true);
        search.setHint("搜索应用名称或包名");
        body.addView(search);
        search.addTextChangedListener(
                new TextWatcher() {
                    public void beforeTextChanged(CharSequence s, int a, int c, int f) {}

                    public void onTextChanged(CharSequence s, int start, int before, int count) {
                        renderApps();
                    }

                    public void afterTextChanged(Editable e) {}
                });
        applications = new LinearLayout(this);
        applications.setOrientation(LinearLayout.VERTICAL);
        body.addView(applications);
        body.addView(text("已保存的挂载规则", 20));
        rules = new LinearLayout(this);
        rules.setOrientation(LinearLayout.VERTICAL);
        body.addView(rules);
        bind();
    }

    private void bind() {
        Intent intent =
                new Intent()
                        .setComponent(
                                new ComponentName(
                                        SERVICE_PACKAGE, SERVICE_PACKAGE + ".MountManagerService"));
        bound = bindService(intent, connection, BIND_AUTO_CREATE);
        if (!bound) state.setText("Java 服务未安装或未启用");
    }

    @Override
    protected void onResume() {
        super.onResume();
        active = true;
        handler.post(tick);
    }

    @Override
    protected void onPause() {
        active = false;
        handler.removeCallbacks(tick);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        if (bound) unbindService(connection);
        io.shutdownNow();
        super.onDestroy();
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putString("editingRule", editingRule);
        out.putString("asset", assetId);
        out.putString("mode", mode);
        out.putString("target", draftTarget);
        out.putString("relative", draftRelative);
        out.putString("filesystem", filesystem);
        if (selected != null) {
            out.putString("package", selected.packageName);
            out.putString("label", selected.label);
        }
    }

    interface Call {
        String run(IMountManager service) throws Exception;
    }

    private void async(Call call) {
        IMountManager remote = service;
        if (remote == null) {
            Toast.makeText(this, "服务未连接", Toast.LENGTH_SHORT).show();
            return;
        }
        io.execute(
                () -> {
                    String message;
                    try {
                        message = call.run(remote);
                    } catch (Exception e) {
                        message = "操作失败: " + e.getMessage();
                    }
                    String result = message;
                    handler.post(
                            () -> {
                                if (!isDestroyed()) {
                                    Toast.makeText(this, result, Toast.LENGTH_LONG).show();
                                    refresh();
                                }
                            });
                });
    }

    private void refresh() {
        IMountManager remote = service;
        if (remote == null || loading || isDestroyed()) return;
        loading = true;
        boolean onlyRunning = running.isChecked();
        io.execute(
                () -> {
                    try {
                        ServiceState snapshot = remote.getState();
                        String asset = assetId;
                        String assetStatus =
                                asset.isEmpty() ? "未选择内容" : remote.getAssetStatus(asset);
                        handler.post(
                                () -> {
                                    if (isDestroyed()) return;
                                    state.setText(
                                            "Java: "
                                                    + (snapshot.ready ? "就绪" : "未就绪")
                                                    + "  mountns: "
                                                    + snapshot.mountnsAvailable
                                                    + "  blockd: "
                                                    + snapshot.blockdAvailable
                                                    + "\n"
                                                    + snapshot.message);
                                    if (importState != null && asset.equals(assetId))
                                        importState.setText(mode + " · " + assetStatus);
                                    if (editor != null
                                            && editor.isShowing()
                                            && asset.equals(assetId))
                                        editor.getButton(AlertDialog.BUTTON_POSITIVE)
                                                .setEnabled(assetStatus.equals("READY"));
                                });
                        ArrayList<AppEntry> all = new ArrayList<>();
                        String after = "";
                        while (true) {
                            AppEntry[] page = remote.listApps(onlyRunning, after, 64);
                            if (page.length == 0) break;
                            all.addAll(Arrays.asList(page));
                            after = page[page.length - 1].packageName;
                        }
                        MountRule[] saved = remote.listRules();
                        String imported =
                                assetId.isEmpty() ? "未选择内容" : remote.getAssetStatus(assetId);
                        handler.post(
                                () -> {
                                    loading = false;
                                    if (isDestroyed()) return;
                                    state.setText(
                                            "Java: "
                                                    + (snapshot.ready ? "就绪" : "未就绪")
                                                    + "  mountns: "
                                                    + snapshot.mountnsAvailable
                                                    + "  blockd: "
                                                    + snapshot.blockdAvailable
                                                    + "\n"
                                                    + snapshot.message);
                                    appCache.clear();
                                    appCache.addAll(all);
                                    renderApps();
                                    renderRules(saved);
                                    if (importState != null) importState.setText(imported);
                                    if (editor != null && editor.isShowing())
                                        editor.getButton(AlertDialog.BUTTON_POSITIVE)
                                                .setEnabled(imported.equals("READY"));
                                });
                    } catch (Exception e) {
                        handler.post(
                                () -> {
                                    loading = false;
                                    if (!isDestroyed()) state.setText("服务错误: " + e.getMessage());
                                });
                    }
                });
    }

    private void renderApps() {
        if (applications == null) return;
        applications.removeAllViews();
        String query = search.getText().toString().toLowerCase(Locale.ROOT);
        int shown = 0;
        for (AppEntry app : appCache) {
            if (!(app.label + " " + app.packageName).toLowerCase(Locale.ROOT).contains(query))
                continue;
            button(
                    app.label + "\n" + app.packageName + "\nPID: " + Arrays.toString(app.pids),
                    applications,
                    () -> {
                        selected = app;
                        editingRule = "";
                        assetId = "";
                        draftTarget = "/system/etc";
                        draftRelative = "";
                        openEditor();
                    });
            shown++;
        }
        if (shown == 0) applications.addView(text("没有符合条件的应用", 14));
    }

    private void renderRules(MountRule[] saved) {
        rules.removeAllViews();
        for (MountRule rule : saved) {
            rules.addView(
                    text(
                            rule.packageName
                                    + " · "
                                    + rule.mode
                                    + "\n"
                                    + rule.target
                                    + "\n"
                                    + rule.status,
                            14));
            button(
                    "编辑此规则",
                    rules,
                    () -> {
                        selected = new AppEntry();
                        selected.packageName = rule.packageName;
                        selected.label = rule.packageName;
                        editingRule = rule.id;
                        assetId = rule.assetId;
                        mode = rule.mode;
                        draftTarget = rule.target;
                        draftRelative = rule.relativePath;
                        filesystem = rule.filesystem;
                        openEditor();
                    });
            button(
                    "删除并撤销此规则",
                    rules,
                    () ->
                            new AlertDialog.Builder(this)
                                    .setMessage("撤销当前存活 namespace 的挂载并删除规则？")
                                    .setNegativeButton("取消", null)
                                    .setPositiveButton(
                                            "删除",
                                            (d, w) ->
                                                    async(
                                                            s -> {
                                                                s.deleteRule(rule.id);
                                                                return "规则已删除";
                                                            }))
                                    .show());
        }
    }

    private void viewMounts(IMountManager remote, String packageName, int pid) {
        io.execute(
                () -> {
                    String view;
                    try {
                        view = remote.getMountView(packageName, pid);
                    } catch (Exception e) {
                        view = "读取失败: " + e.getMessage();
                    }
                    String result = view;
                    handler.post(
                            () -> {
                                if (isDestroyed()) return;
                                TextView content = text(result, 12);
                                content.setTextIsSelectable(true);
                                content.setTypeface(android.graphics.Typeface.MONOSPACE);
                                ScrollView scroll = new ScrollView(this);
                                scroll.addView(content);
                                new AlertDialog.Builder(this)
                                        .setTitle("当前挂载视图")
                                        .setView(scroll)
                                        .setPositiveButton("关闭", null)
                                        .show();
                            });
                });
    }

    private void openEditor() {
        if (selected == null || isDestroyed() || isFinishing()) return;
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(20), dp(8), dp(20), dp(8));
        form.addView(text("选择内容后，由服务自动跟踪应用新进程并应用规则。", 14));
        button(
                "查看当前挂载视图",
                form,
                () -> {
                    IMountManager remote = service;
                    if (remote == null) return;
                    String packageName = selected.packageName;
                    int[] pids = selected.pids;
                    if (pids == null || pids.length == 0) viewMounts(remote, packageName, 0);
                    else {
                        String[] choices = new String[pids.length];
                        for (int i = 0; i < pids.length; i++) choices[i] = "PID " + pids[i];
                        new AlertDialog.Builder(this)
                                .setTitle("选择进程")
                                .setItems(
                                        choices,
                                        (dialog, which) ->
                                                viewMounts(remote, packageName, pids[which]))
                                .show();
                    }
                });
        EditText target = new EditText(this);
        target.setSingleLine();
        target.setHint("目标路径");
        target.setText(draftTarget);
        form.addView(target);
        EditText relative = new EditText(this);
        relative.setSingleLine();
        relative.setHint("block: 映像内相对路径，留空为根");
        relative.setText(draftRelative);
        form.addView(relative);
        Spinner fs = new Spinner(this);
        String[] types = {"ext4", "f2fs", "erofs"};
        fs.setAdapter(
                new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, types));
        fs.setSelection(Arrays.asList(types).indexOf(filesystem));
        form.addView(fs);
        Runnable remember =
                () -> {
                    draftTarget = target.getText().toString();
                    draftRelative = relative.getText().toString();
                    filesystem = (String) fs.getSelectedItem();
                };
        button(
                "Magic mount：选择替换目录",
                form,
                () -> {
                    remember.run();
                    mode = "magic";
                    editor.dismiss();
                    startActivityForResult(
                            new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
                            PICK_TREE);
                });
        button(
                "Block：选择文件系统映像（loop → dm）",
                form,
                () -> {
                    remember.run();
                    mode = "block";
                    editor.dismiss();
                    startActivityForResult(
                            new Intent(Intent.ACTION_OPEN_DOCUMENT)
                                    .setType("*/*")
                                    .addCategory(Intent.CATEGORY_OPENABLE)
                                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
                            PICK_IMAGE);
                });
        importState = text(assetId.isEmpty() ? "尚未导入内容" : mode + " · " + assetId, 14);
        form.addView(importState);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(form);
        editor =
                new AlertDialog.Builder(this)
                        .setTitle(selected.label + " · 挂载视图")
                        .setView(scroll)
                        .setNegativeButton("取消", null)
                        .setPositiveButton("保存并自动应用", null)
                        .create();
        editor.setOnShowListener(
                d -> {
                    editor.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(false);
                    editor.getButton(AlertDialog.BUTTON_POSITIVE)
                            .setOnClickListener(
                                    v -> {
                                        remember.run();
                                        MountRule rule = new MountRule();
                                        rule.id = editingRule;
                                        rule.packageName = selected.packageName;
                                        rule.mode = mode;
                                        rule.assetId = assetId;
                                        rule.target = draftTarget;
                                        rule.relativePath = draftRelative;
                                        rule.filesystem = filesystem;
                                        rule.enabled = true;
                                        async(
                                                s -> {
                                                    s.saveRule(rule);
                                                    return "规则已保存";
                                                });
                                        editor.dismiss();
                                    });
                });
        editor.show();
        refresh();
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (result != RESULT_OK || data == null || data.getData() == null) {
            openEditor();
            return;
        }
        Uri uri = ContentProvider.maybeAddUserId(data.getData(), UserHandle.myUserId());
        IMountManager remote = service;
        if (remote == null) {
            Toast.makeText(this, "服务未连接", Toast.LENGTH_LONG).show();
            return;
        }
        io.execute(
                () -> {
                    try {
                        String id = remote.importAsset(uri, request == PICK_IMAGE);
                        handler.post(
                                () -> {
                                    assetId = id;
                                    openEditor();
                                });
                    } catch (Exception e) {
                        handler.post(
                                () ->
                                        Toast.makeText(
                                                        this,
                                                        "导入失败: " + e.getMessage(),
                                                        Toast.LENGTH_LONG)
                                                .show());
                    }
                });
    }
}
