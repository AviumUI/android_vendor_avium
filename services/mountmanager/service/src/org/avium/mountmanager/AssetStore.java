// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0
package org.avium.mountmanager;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.system.Os;
import android.util.AtomicFile;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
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
        for (java.util.Iterator<String> iterator = entries.keys(); iterator.hasNext(); ) {
            String id = iterator.next();
            JSONObject asset = entries.getJSONObject(id);
            if (asset.getString("status").equals("IMPORTING"))
                asset.put("status", "ERROR: import interrupted");
        }
        persist();
    }

    synchronized String reserve(boolean image, int user) throws Exception {
        String id = UUID.randomUUID().toString().replace("-", "");
        entries.put(
                id,
                new JSONObject().put("image", image).put("user", user).put("status", "IMPORTING"));
        persist();
        return id;
    }

    synchronized String status(String id) {
        return entries.optJSONObject(id) == null
                ? "UNKNOWN"
                : entries.optJSONObject(id).optString("status");
    }

    synchronized void enforceOwner(String id, int user) throws Exception {
        if (entries.getJSONObject(id).getInt("user") != user)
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

    File path(String id) {
        if (id == null || !id.matches("[0-9a-f]{32}"))
            throw new IllegalArgumentException("asset ID");
        return new File(root, id);
    }

    void copy(String id, Uri uri) {
        try {
            if (isImage(id)) {
                copyFile(uri, path(id), new long[] {0}, 8L * 1024 * 1024 * 1024);
                long size = path(id).length();
                if (size < 4096 || size % 512 != 0)
                    throw new IllegalArgumentException(
                            "image must be >=4096 bytes and sector aligned");
            } else {
                Uri document =
                        DocumentsContract.buildDocumentUriUsingTree(
                                uri, DocumentsContract.getTreeDocumentId(uri));
                copyDirectory(
                        uri,
                        DocumentsContract.getDocumentId(document),
                        path(id),
                        new long[] {0, 0},
                        0);
            }
            setStatus(id, "READY");
        } catch (Exception e) {
            try {
                setStatus(id, "ERROR: " + e.getMessage());
            } catch (Exception ignored) {
            }
        }
    }

    private synchronized void setStatus(String id, String status) throws Exception {
        entries.getJSONObject(id).put("status", status);
        persist();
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
