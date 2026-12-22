// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0
package org.avium.mountns;
import org.avium.mountns.ProcessInfo;
import android.os.ParcelFileDescriptor;

/** Privileged platform interface. All methods require root or system UID and
 * SELinux access to avium_mountns_service. Mount changes affect all processes
 * sharing the target namespace and last only for that namespace's lifetime. */
interface IMountNamespaceService {
    /** PID-ordered live snapshot page. Use startAfterPid=0 initially, then the
     * last returned PID. maxCount must be 1..64. Empty page ends enumeration.
     * Processes can exit/start between pages; this is not an atomic snapshot. */
    ProcessInfo[] listProcesses(int startAfterPid, int maxCount);
    /** Visible mount ID from a target O_PATH FD; handles stacked mounts. */
    long getMountId(int pid, long startTimeTicks, @utf8InCpp String target);
    @utf8InCpp String getMountInfo(int pid, long startTimeTicks);
    /** Source is resolved in the daemon namespace. The bind mount is read-only. */
    void bindMount(int pid, long startTimeTicks, @utf8InCpp String source,
                   @utf8InCpp String target);
    /** Bind an already-open source from a caller's private mount namespace. */
    void bindMountFromFd(int pid, long startTimeTicks, in ParcelFileDescriptor source,
                         @utf8InCpp String target);
    /** Merge a replacement directory tree into an existing system directory.
     * Unmentioned children remain visible; additions are backed by tmpfs. */
    void magicMount(int pid, long startTimeTicks, in ParcelFileDescriptor source,
                    @utf8InCpp String target);
    void mountTmpfs(int pid, long startTimeTicks, @utf8InCpp String target);
    /** Detach a whole merged magic tree, after verifying its dedicated label. */
    void unmountMagic(int pid, long startTimeTicks, @utf8InCpp String target);
    void unmount(int pid, long startTimeTicks, @utf8InCpp String target);

    /** Hide specific child paths under targetDir for a process mount namespace.
     * Uses tmpfs whiteout magic-mount so hidden files/dirs vanish from readdir()
     * and return ENOENT on stat()/open(). hiddenRelativePaths are relative to
     * targetDir (e.g. "bin/su" or "priv-app/Foo"), no leading slash, no "..". */
    void hidePaths(int pid, long startTimeTicks, @utf8InCpp String targetDir,
                   in @utf8InCpp String[] hiddenRelativePaths);

    /** Mask an existing directory with an empty read-only tmpfs labeled with
     * avium_mountns_magic_file so unmountMagic detaches it cleanly. */
    void maskDirectory(int pid, long startTimeTicks, @utf8InCpp String targetDir);

    /** List direct child entries of an allowed directory (dirs end with "/", sorted
     * dirs first then files, max 512 entries). */
    @utf8InCpp String[] listDirectory(@utf8InCpp String path);
}
