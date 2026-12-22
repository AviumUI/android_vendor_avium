// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0
package org.avium.mountmanager;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.util.AtomicFile;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.UUID;

/** Service-owned imports; UI never resolves a native path or handles block resources. */
final class AssetStore {
    private final Context context;
    private final File root;
    private final AtomicFile metadata;
    private JSONObject entries;

    AssetStore(Context context) throws Exception {
        this.context = context;
        root = new File("/data/avium/mountmanager/assets");
        if (!root.isDirectory() && !root.mkdirs())
            throw new IllegalStateException("asset directory");
        metadata = new AtomicFile(new File(context.getFilesDir(), "assets.json"));
        entries =
                metadata.getBaseFile().exists()
                        ? new JSONObject(new String(metadata.readFully(), StandardCharsets.UTF_8))
                        : new JSONObject();
        for (Iterator<String> iterator = entries.keys(); iterator.hasNext(); ) {
            String id = iterator.next();
            JSONObject asset = entries.getJSONObject(id);
            if ("IMPORTING".equals(asset.optString("status")))
                asset.put("status", "ERROR: import interrupted");
        }
        persist();
    }

    synchronized String reserve(boolean image, int user, Uri uri) throws Exception {
        String id = UUID.randomUUID().toString().replace("-", "");
        String name = resolveDisplayName(uri, id);
        long now = System.currentTimeMillis();
        entries.put(
                id,
                new JSONObject()
                        .put("image", image)
                        .put("user", user)
                        .put("name", name)
                        .put("sizeBytes", 0L)
                        .put("createdMillis", now)
                        .put("status", "IMPORTING"));
        persist();
        return id;
    }

    synchronized String status(String id) {
        JSONObject obj = entries.optJSONObject(id);
        return obj == null ? "UNKNOWN" : obj.optString("status", "UNKNOWN");
    }

    synchronized void enforceOwner(String id, int user) throws Exception {
        JSONObject obj = entries.optJSONObject(id);
        if (obj == null) throw new IllegalArgumentException("asset not found");
        if (obj.getInt("user") != user)
            throw new SecurityException("asset user mismatch");
    }

    synchronized void enforceOwner(String id, int[] users) throws Exception {
        JSONObject obj = entries.optJSONObject(id);
        if (obj == null) throw new IllegalArgumentException("asset not found");
        int owner = obj.getInt("user");
        for (int u : users) {
            if (u == owner) return;
        }
        throw new SecurityException("asset user mismatch");
    }

    synchronized boolean blockReady(String id) throws Exception {
        return entries.getJSONObject(id).optBoolean("blockReady", false);
    }

    synchronized void markBlockReady(String id) throws Exception {
        entries.getJSONObject(id).put("blockReady", true);
        persist();
    }

    synchronized boolean isImage(String id) throws Exception {
        return entries.getJSONObject(id).getBoolean("image");
    }

    boolean isDirectory(String id) {
        return path(id).isDirectory();
    }

    boolean isRegularFile(String id) {
        return path(id).isFile();
    }

    synchronized AssetInfo[] list(int[] users) {
        ArrayList<AssetInfo> result = new ArrayList<>();
        for (Iterator<String> it = entries.keys(); it.hasNext(); ) {
            String id = it.next();
            JSONObject obj = entries.optJSONObject(id);
            if (obj == null) continue;
            int owner = obj.optInt("user", -1);
            boolean visible = false;
            for (int u : users) {
                if (u == owner) {
                    visible = true;
                    break;
                }
            }
            if (!visible) continue;
            AssetInfo info = new AssetInfo();
            info.id = id;
            info.name = obj.optString("name", "asset-" + id.substring(0, Math.min(8, id.length())));
            info.isImage = obj.optBoolean("image", false);
            long recordedSize = obj.optLong("sizeBytes", -1L);
            if (recordedSize < 0) {
                try {
                    recordedSize = computeSize(path(id));
                } catch (Exception ignored) {
                    recordedSize = 0L;
                }
            }
            info.sizeBytes = recordedSize;
            info.status = obj.optString("status", "UNKNOWN");
            info.createdMillis = obj.optLong("createdMillis", 0L);
            result.add(info);
        }
        result.sort(Comparator.comparingLong((AssetInfo a) -> a.createdMillis).reversed());
        return result.toArray(new AssetInfo[0]);
    }

    synchronized void delete(String id, int[] users) throws Exception {
        enforceOwner(id, users);
        JSONObject obj = entries.getJSONObject(id);
        if ("IMPORTING".equals(obj.optString("status")))
            throw new IllegalStateException("asset is currently importing");
        File target = path(id);
        if (target.exists()) {
            deleteRecursive(target);
        }
        entries.remove(id);
        persist();
    }

    File path(String id) {
        if (id == null || !id.matches("[0-9a-f]{32}"))
            throw new IllegalArgumentException("asset ID");
        return new File(root, id);
    }

    void copy(String id, Uri uri) {
        try {
            long totalSize;
            if (isImage(id)) {
                long[] budget = new long[] {0};
                copyFile(uri, path(id), budget, 8L * 1024 * 1024 * 1024);
                long size = path(id).length();
                if (size < 4096 || size % 512 != 0)
                    throw new IllegalArgumentException(
                            "image must be >=4096 bytes and sector aligned");
                totalSize = size;
            } else if (DocumentsContract.isTreeUri(uri)) {
                Uri document =
                        DocumentsContract.buildDocumentUriUsingTree(
                                uri, DocumentsContract.getTreeDocumentId(uri));
                long[] budget = new long[] {0, 0};
                copyDirectory(
                        uri,
                        DocumentsContract.getDocumentId(document),
                        path(id),
                        budget,
                        0);
                totalSize = budget[0];
            } else {
                // Single file asset (used by bind_file mode).
                long[] budget = new long[] {0};
                copyFile(uri, path(id), budget, 256L * 1024 * 1024);
                totalSize = budget[0];
            }
            finishImport(id, totalSize, "READY");
        } catch (Exception e) {
            try {
                File partial = path(id);
                if (partial.exists()) deleteRecursive(partial);
            } catch (Exception ignored) {
            }
            try {
                finishImport(id, 0L, "ERROR: " + e.getMessage());
            } catch (Exception ignored) {
            }
        }
    }

    private synchronized void finishImport(String id, long sizeBytes, String status)
            throws Exception {
        JSONObject obj = entries.optJSONObject(id);
        if (obj == null) return;
        obj.put("sizeBytes", sizeBytes);
        obj.put("status", status);
        persist();
    }

    private String resolveDisplayName(Uri uri, String id) {
        String fallback = "asset-" + id.substring(0, Math.min(8, id.length()));
        if (uri == null) return fallback;
        try {
            Uri queryUri =
                    DocumentsContract.isTreeUri(uri)
                            ? DocumentsContract.buildDocumentUriUsingTree(
                                    uri, DocumentsContract.getTreeDocumentId(uri))
                            : uri;
            String column =
                    DocumentsContract.isTreeUri(uri)
                            ? DocumentsContract.Document.COLUMN_DISPLAY_NAME
                            : OpenableColumns.DISPLAY_NAME;
            try (Cursor cursor =
                    context.getContentResolver()
                            .query(queryUri, new String[] {column}, null, null, null)) {
                if (cursor != null && cursor.moveToFirst()) {
                    String name = cursor.getString(0);
                    if (name != null && !name.trim().isEmpty()) {
                        return name.length() > 128 ? name.substring(0, 128) : name;
                    }
                }
            }
        } catch (Exception ignored) {
        }
        String last = uri.getLastPathSegment();
        if (last != null && !last.isEmpty()) {
            int colon = last.lastIndexOf(':');
            if (colon >= 0 && colon + 1 < last.length()) last = last.substring(colon + 1);
            int slash = last.lastIndexOf('/');
            if (slash >= 0 && slash + 1 < last.length()) last = last.substring(slash + 1);
            if (!last.isEmpty()) return last.length() > 128 ? last.substring(0, 128) : last;
        }
        return fallback;
    }

    private static long computeSize(File file) {
        if (file == null || !file.exists()) return 0L;
        try {
            StructStat st = Os.lstat(file.getPath());
            if (OsConstants.S_ISLNK(st.st_mode)) return 0L;
            if (!OsConstants.S_ISDIR(st.st_mode)) return st.st_size;
        } catch (Exception e) {
            return 0L;
        }
        long sum = 0L;
        File[] children = file.listFiles();
        if (children != null) {
            for (File c : children) sum += computeSize(c);
        }
        return sum;
    }

    private static void deleteRecursive(File file) throws Exception {
        if (file == null) return;
        StructStat st;
        try {
            st = Os.lstat(file.getPath());
        } catch (Exception e) {
            return;
        }
        if (OsConstants.S_ISDIR(st.st_mode)) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File c : children) deleteRecursive(c);
            }
        }
        if (!file.delete() && file.exists()) {
            throw new IllegalStateException("failed to delete " + file.getName());
        }
    }

    private void copyDirectory(Uri tree, String document, File dest, long[] budget, int depth)
            throws Exception {
        if (depth > 32 || ++budget[1] > 5000) throw new IllegalArgumentException("tree too large");
        if (!dest.mkdir()) throw new IllegalStateException("create tree directory");
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, document);
        try (Cursor cursor =
                context.getContentResolver()
                        .query(
                                children,
                                new String[] {
                                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                                    DocumentsContract.Document.COLUMN_MIME_TYPE
                                },
                                null,
                                null,
                                null)) {
            if (cursor == null) throw new IllegalStateException("provider returned no directory");
            while (cursor.moveToNext()) {
                String name = cursor.getString(1);
                if (name == null
                        || name.equals(".")
                        || name.equals("..")
                        || name.contains("/")
                        || name.contains("\\")
                        || name.contains("\0"))
                    throw new IllegalArgumentException("unsafe document name");
                File child = new File(dest, name);
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(cursor.getString(2))) {
                    copyDirectory(tree, cursor.getString(0), child, budget, depth + 1);
                } else {
                    if (++budget[1] > 5000) throw new IllegalArgumentException("too many files");
                    copyFile(
                            DocumentsContract.buildDocumentUriUsingTree(tree, cursor.getString(0)),
                            child,
                            budget,
                            256L * 1024 * 1024);
                }
            }
        }
        Os.chmod(dest.getPath(), 0755);
    }

    private void copyFile(Uri uri, File dest, long[] budget, long maximum) throws Exception {
        if (!dest.createNewFile()) throw new IllegalStateException("asset already exists");
        try (InputStream input = context.getContentResolver().openInputStream(uri);
                FileOutputStream output = new FileOutputStream(dest)) {
            if (input == null) throw new IllegalStateException("cannot open document");
            byte[] buffer = new byte[65536];
            int n;
            while ((n = input.read(buffer)) != -1) {
                if (Thread.currentThread().isInterrupted())
                    throw new java.io.InterruptedIOException("service stopped");
                budget[0] += n;
                if (budget[0] > maximum)
                    throw new IllegalArgumentException("asset exceeds size limit");
                output.write(buffer, 0, n);
            }
            output.getFD().sync();
        }
        Os.chmod(dest.getPath(), 0644);
    }

    private void persist() throws Exception {
        FileOutputStream stream = metadata.startWrite();
        try {
            stream.write(entries.toString().getBytes(StandardCharsets.UTF_8));
            metadata.finishWrite(stream);
        } catch (Exception e) {
            metadata.failWrite(stream);
            throw e;
        }
    }
}
