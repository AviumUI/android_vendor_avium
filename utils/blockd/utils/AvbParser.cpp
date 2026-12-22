// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0
#include "AvbParser.h"

#include <android-base/file.h>
#include <android-base/unique_fd.h>
#include <fcntl.h>
#include <linux/fs.h>
#include <sys/ioctl.h>
#include <sys/stat.h>
#include <unistd.h>

#include <cerrno>
#include <cstring>
#include <climits>
#include <vector>

#include "BlockUtils.h"

namespace avium::blockd::utils {
namespace {

constexpr size_t kAvbFooterSize = 64;
constexpr size_t kAvbVbmetaHeaderSize = 256;
constexpr size_t kAvbDescriptorHeaderSize = 16;
constexpr size_t kAvbHashtreeDescriptorSize = 180;
constexpr uint64_t kAvbDescriptorTagHashtree = 1;
constexpr uint64_t kMaxVbmetaSize = 16ULL * 1024ULL * 1024ULL;

uint32_t ReadBe32(const uint8_t* p) {
    return (uint32_t(p[0]) << 24) | (uint32_t(p[1]) << 16) | (uint32_t(p[2]) << 8) | uint32_t(p[3]);
}

uint64_t ReadBe64(const uint8_t* p) {
    return (uint64_t(ReadBe32(p)) << 32) | uint64_t(ReadBe32(p + 4));
}

bool PreadFully(int fd, uint8_t* buf, size_t len, uint64_t offset) {
    if (offset > static_cast<uint64_t>(INT64_MAX) ||
        len > static_cast<uint64_t>(INT64_MAX) - offset) {
        errno = EOVERFLOW;
        return false;
    }
    return android::base::ReadFullyAtOffset(fd, buf, len, static_cast<off64_t>(offset));
}

std::string BytesToHex(const uint8_t* data, size_t len) {
    static constexpr char kHex[] = "0123456789abcdef";
    std::string out;
    out.reserve(len * 2);
    for (size_t i = 0; i < len; ++i) {
        out.push_back(kHex[data[i] >> 4]);
        out.push_back(kHex[data[i] & 0x0F]);
    }
    return out;
}

}  // namespace

bool ParseAvbHashtree(const std::string& path, ParsedAvbHashtree* out) {
    *out = {};
    out->info.devicePath = path;
    out->info.hasAvbFooter = false;
    out->info.hasHashtree = false;

    const bool isManagedImage = path.compare(0, std::strlen(kImages), kImages) == 0;
    if (!IsSafeOpenableBlockPath(path) && !isManagedImage) {
        out->info.message = "refusing to open raw block device";
        errno = EACCES;
        return false;
    }

    android::base::unique_fd fd(open(path.c_str(), O_RDONLY | O_CLOEXEC | O_NOFOLLOW));
    if (!fd.ok()) {
        out->info.message = std::string("open failed: ") + std::strerror(errno);
        return false;
    }

    struct stat st {};
    if (fstat(fd.get(), &st) != 0) {
        out->info.message = std::string("fstat failed: ") + std::strerror(errno);
        return false;
    }

    uint64_t size = 0;
    if (S_ISREG(st.st_mode)) {
        if (st.st_size < 0) {
            out->info.message = "invalid regular file size";
            errno = EINVAL;
            return false;
        }
        size = static_cast<uint64_t>(st.st_size);
    } else if (S_ISBLK(st.st_mode)) {
        if (!IsSafeOpenableBlockPath(path)) {
            out->info.message = "refusing to inspect raw block device";
            errno = EACCES;
            return false;
        }
        if (ioctl(fd.get(), BLKGETSIZE64, &size) != 0) {
            out->info.message = std::string("BLKGETSIZE64 failed: ") + std::strerror(errno);
            return false;
        }
    } else {
        out->info.message = "unsupported file type";
        errno = EINVAL;
        return false;
    }

    out->deviceSize = size;
    if (size < kAvbFooterSize) {
        out->info.message = "device smaller than AVB footer";
        return true;
    }

    uint8_t footer[kAvbFooterSize];
    if (!PreadFully(fd.get(), footer, sizeof(footer), size - kAvbFooterSize)) {
        out->info.message = std::string("read AVB footer failed: ") + std::strerror(errno);
        return false;
    }

    if (std::memcmp(footer, "AVBf", 4) != 0) {
        out->info.message = "no AVB footer found";
        return true;
    }

    const uint32_t footerMajor = ReadBe32(footer + 4);
    const uint64_t origImageSize = ReadBe64(footer + 12);
    const uint64_t vbmetaOffset = ReadBe64(footer + 20);
    const uint64_t vbmetaSize = ReadBe64(footer + 28);

    out->info.hasAvbFooter = true;
    out->info.imageSize = static_cast<int64_t>(origImageSize);

    if (footerMajor != 1) {
        out->info.message = "unsupported AVB footer major version";
        return true;
    }
    if (vbmetaSize < kAvbVbmetaHeaderSize || vbmetaSize > kMaxVbmetaSize ||
        vbmetaOffset > size || vbmetaSize > size - vbmetaOffset) {
        out->info.message = "invalid AVB vbmeta range in footer";
        return true;
    }

    std::vector<uint8_t> vbmeta(static_cast<size_t>(vbmetaSize));
    if (!PreadFully(fd.get(), vbmeta.data(), vbmeta.size(), vbmetaOffset)) {
        out->info.message = std::string("read vbmeta failed: ") + std::strerror(errno);
        return false;
    }

    if (std::memcmp(vbmeta.data(), "AVB0", 4) != 0) {
        out->info.message = "invalid AVB0 vbmeta header magic";
        return true;
    }

    const uint64_t authSize = ReadBe64(vbmeta.data() + 12);
    const uint64_t auxSize = ReadBe64(vbmeta.data() + 20);
    const uint64_t descOffset = ReadBe64(vbmeta.data() + 96);
    const uint64_t descSize = ReadBe64(vbmeta.data() + 104);

    if ((authSize % 64) != 0 || (auxSize % 64) != 0 ||
        authSize > vbmetaSize - kAvbVbmetaHeaderSize ||
        auxSize > vbmetaSize - kAvbVbmetaHeaderSize - authSize ||
        descOffset > auxSize || descSize > auxSize - descOffset) {
        out->info.message = "invalid AVB vbmeta header layout";
        return true;
    }

    const size_t descStart = static_cast<size_t>(kAvbVbmetaHeaderSize + authSize + descOffset);
    const size_t descEnd = descStart + static_cast<size_t>(descSize);
    size_t pos = descStart;

    while (pos + kAvbDescriptorHeaderSize <= descEnd) {
        const uint64_t tag = ReadBe64(vbmeta.data() + pos);
        const uint64_t following = ReadBe64(vbmeta.data() + pos + 8);
        if ((following % 8) != 0 || following > descEnd - (pos + kAvbDescriptorHeaderSize)) {
            out->info.message = "malformed AVB descriptor length";
            return true;
        }

        if (tag == kAvbDescriptorTagHashtree) {
            constexpr uint64_t kMinFollowing = kAvbHashtreeDescriptorSize - kAvbDescriptorHeaderSize;
            if (following < kMinFollowing) {
                out->info.message = "truncated AVB hashtree descriptor";
                return true;
            }
            const uint8_t* d = vbmeta.data() + pos;
            const uint32_t dmVerityVersion = ReadBe32(d + 16);
            const uint64_t imageSize = ReadBe64(d + 20);
            const uint64_t treeOffset = ReadBe64(d + 28);
            const uint64_t treeSize = ReadBe64(d + 36);
            const uint32_t dataBlockSize = ReadBe32(d + 44);
            const uint32_t hashBlockSize = ReadBe32(d + 48);
            const uint32_t fecNumRoots = ReadBe32(d + 52);
            const uint64_t fecOffset = ReadBe64(d + 56);
            const uint64_t fecSize = ReadBe64(d + 64);
            const char* rawAlgo = reinterpret_cast<const char*>(d + 72);
            const size_t algoLen = strnlen(rawAlgo, 32);
            const uint32_t partNameLen = ReadBe32(d + 104);
            const uint32_t saltLen = ReadBe32(d + 108);
            const uint32_t rootDigestLen = ReadBe32(d + 112);
            const uint32_t flags = ReadBe32(d + 116);

            const uint64_t payloadAvail = following - kMinFollowing;
            if (uint64_t(partNameLen) + uint64_t(saltLen) + uint64_t(rootDigestLen) >
                payloadAvail) {
                out->info.message = "AVB hashtree payload exceeds descriptor size";
                return true;
            }

            const uint8_t* saltPtr = d + kAvbHashtreeDescriptorSize + partNameLen;
            const uint8_t* digestPtr = saltPtr + saltLen;

            if (imageSize > static_cast<uint64_t>(INT64_MAX) ||
                treeOffset > static_cast<uint64_t>(INT64_MAX) ||
                treeSize > static_cast<uint64_t>(INT64_MAX) ||
                fecOffset > static_cast<uint64_t>(INT64_MAX) ||
                fecSize > static_cast<uint64_t>(INT64_MAX) ||
                dataBlockSize > static_cast<uint32_t>(INT32_MAX) ||
                hashBlockSize > static_cast<uint32_t>(INT32_MAX) ||
                fecNumRoots > static_cast<uint32_t>(INT32_MAX)) {
                out->info.message = "AVB hashtree field exceeds signed range";
                return true;
            }
            out->dmVerityVersion = dmVerityVersion;
            out->flags = flags;
            out->info.hasHashtree = true;
            out->info.imageSize = static_cast<int64_t>(imageSize);
            out->info.treeOffset = static_cast<int64_t>(treeOffset);
            out->info.treeSize = static_cast<int64_t>(treeSize);
            out->info.dataBlockSize = static_cast<int32_t>(dataBlockSize);
            out->info.hashBlockSize = static_cast<int32_t>(hashBlockSize);
            out->info.hashAlgorithm.assign(rawAlgo, algoLen);
            out->info.salt = BytesToHex(saltPtr, saltLen);
            out->info.rootDigest = BytesToHex(digestPtr, rootDigestLen);
            out->info.fecOffset = static_cast<int64_t>(fecOffset);
            out->info.fecSize = static_cast<int64_t>(fecSize);
            out->info.fecNumRoots = static_cast<int32_t>(fecNumRoots);
            out->info.message = "ok";
            return true;
        }

        pos += kAvbDescriptorHeaderSize + static_cast<size_t>(following);
    }

    out->info.message = "AVB footer present without hashtree descriptor";
    return true;
}

}  // namespace avium::blockd::utils
