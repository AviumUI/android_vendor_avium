// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0
package org.avium.blockd;
import android.os.ParcelFileDescriptor;
import org.avium.blockd.ResourceInfo;
import org.avium.blockd.VerityConfig;
import org.avium.blockd.CryptConfig;

/** root/system UID plus SELinux permission required. IDs: image:NAME, loop:NAME,
 * dm:NAME. Names are 1..64 ASCII letters/digits/underscore/hyphen. */
@SensitiveData
interface IBlockService {
    /** Sorted ID pagination. Start with ""; reuse the last ID; maxCount 1..64. */
    ResourceInfo[] listResources(@utf8InCpp String afterId, int maxCount);
    void createImage(@utf8InCpp String name, long sizeBytes, boolean preallocate);
    /** Only detached images can be resized, renamed, deleted or written. */
    void resizeImage(@utf8InCpp String name, long sizeBytes);
    void renameImage(@utf8InCpp String name, @utf8InCpp String newName);
    void deleteImage(@utf8InCpp String name);
    /** Copy into an existing image at offset; input must be seekable. Does not
     * resize the image. Allows importing filesystem and verity hash-tree data. */
    void writeImage(@utf8InCpp String name, in ParcelFileDescriptor input,
                    long inputOffset, long imageOffset, long length);
    @utf8InCpp String attachLoop(@utf8InCpp String name, @utf8InCpp String imageName,
                                long offsetBytes, long sizeLimitBytes, boolean readOnly);
    void detachLoop(@utf8InCpp String id);
    @utf8InCpp String createLinear(@utf8InCpp String name, @utf8InCpp String device,
                                  long offsetSectors, long sectors, boolean readOnly);
    /** Origin must be read-only; COW must be writable and not otherwise in use.
     * No merge into the origin is performed. */
    @utf8InCpp String createSnapshot(@utf8InCpp String name, @utf8InCpp String origin,
                                    @utf8InCpp String cow, long sectors,
                                    int chunkSectors, boolean persistent);
    @utf8InCpp String createVerity(@utf8InCpp String name, in VerityConfig config);
    @utf8InCpp String createCrypt(@utf8InCpp String name, in CryptConfig config);
    /** Remove stale metadata only when the corresponding kernel resource is
     * absent; never detaches devices or removes files. Useful after reboot. */
    void forgetMissingResource(@utf8InCpp String id);
    void removeMapping(@utf8InCpp String id);
    void setMappingSuspended(@utf8InCpp String id, boolean suspended);
    /** ext4/f2fs; refuses read-only, mounted, or depended-on devices. */
    void formatFilesystem(@utf8InCpp String id, @utf8InCpp String type);
    /** Non-repairing e2fsck/fsck.f2fs. Returns the utility's exit status. */
    int checkFilesystem(@utf8InCpp String id, @utf8InCpp String type);
    /** ext4/f2fs/erofs; returns a private staging mount path in daemon namespace. */
    @utf8InCpp String mountFilesystem(@utf8InCpp String id, @utf8InCpp String type,
                                     boolean readOnly);
    void unmountFilesystem(@utf8InCpp String id);
    /** Calls avium.mountns over Binder. Does not call setns in blockd. */
    void bindMountToProcess(@utf8InCpp String id, @utf8InCpp String relativePath,
                            int pid, long startTimeTicks, @utf8InCpp String target);
    /** Calls avium.mountns.unmount over Binder. */
    void unmountFromProcess(int pid, long startTimeTicks, @utf8InCpp String target);
}
