/*
 * Copyright (C) 2026 The AviumUI Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

#include "vbmeta_utils.h"

#include <errno.h>
#include <fcntl.h>
#include <linux/fs.h>
#include <sys/ioctl.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

#include <algorithm>
#include <array>
#include <cstdint>
#include <cstring>
#include <limits>
#include <string>
#include <unordered_set>
#include <vector>

#include <android-base/logging.h>
#include <android-base/unique_fd.h>

namespace avium {
namespace utils {
namespace {

constexpr size_t kSha256DigestBytes = 32;
constexpr size_t kVbmetaDigestHexLen = 64;

constexpr size_t kAvbMagicLen = 4;
constexpr char kAvbHeaderMagic[kAvbMagicLen] = {'A', 'V', 'B', '0'};
constexpr char kAvbFooterMagic[kAvbMagicLen] = {'A', 'V', 'B', 'f'};

constexpr uint64_t kAvbHeaderSize = 256;
constexpr uint64_t kAvbFooterSize = 64;
constexpr uint32_t kAvbFooterVersionMajor = 1;
constexpr uint64_t kMaxVbmetaStructSize = 2ULL * 1024ULL * 1024ULL;

constexpr uint64_t kAvbDescriptorHeaderSize = 16;
constexpr uint64_t kAvbDescriptorTagChainPartition = 4;
// AvbChainPartitionDescriptor is 92 bytes total: 16-byte AvbDescriptor header + 76-byte fixed body.
constexpr uint64_t kAvbChainPartitionFixedBodySize = 76;
constexpr uint32_t kAvbChainPartitionFlagDoNotUseAb = 1u << 0;

constexpr size_t kMaxVisitedPartitions = 32;
constexpr size_t kMaxPartitionNameLen = 64;
constexpr size_t kMaxSlotSuffixLen = 16;

// Self-contained FIPS 180-4 SHA-256 implementation (no extra runtime library dependencies).
class Sha256 {
  public:
    Sha256() { Reset(); }

    void Reset() {
        state_ = {
                0x6a09e667u, 0xbb67ae85u, 0x3c6ef372u, 0xa54ff53au,
                0x510e527fu, 0x9b05688cu, 0x1f83d9abu, 0x5be0cd19u,
        };
        total_bytes_ = 0;
        buf_len_ = 0;
    }

    void Update(const uint8_t* data, size_t len) {
        if (data == nullptr || len == 0) {
            return;
        }
        total_bytes_ += len;
        size_t offset = 0;
        if (buf_len_ > 0) {
            size_t to_copy = std::min(len, sizeof(buf_) - buf_len_);
            std::memcpy(buf_ + buf_len_, data, to_copy);
            buf_len_ += to_copy;
            offset += to_copy;
            if (buf_len_ == sizeof(buf_)) {
                Compress(buf_);
                buf_len_ = 0;
            }
        }
        while (offset + sizeof(buf_) <= len) {
            Compress(data + offset);
            offset += sizeof(buf_);
        }
        if (offset < len) {
            buf_len_ = len - offset;
            std::memcpy(buf_, data + offset, buf_len_);
        }
    }

    void Final(uint8_t out[kSha256DigestBytes]) {
        uint64_t total_bits = total_bytes_ * 8ULL;
        uint8_t pad_one = 0x80u;
        Update(&pad_one, 1);

        uint8_t zero = 0x00u;
        while (buf_len_ != 56) {
            Update(&zero, 1);
        }

        uint8_t len_be[8];
        for (int i = 7; i >= 0; --i) {
            len_be[i] = static_cast<uint8_t>(total_bits & 0xffu);
            total_bits >>= 8;
        }
        Update(len_be, sizeof(len_be));

        for (size_t i = 0; i < 8; ++i) {
            out[i * 4 + 0] = static_cast<uint8_t>((state_[i] >> 24) & 0xffu);
            out[i * 4 + 1] = static_cast<uint8_t>((state_[i] >> 16) & 0xffu);
            out[i * 4 + 2] = static_cast<uint8_t>((state_[i] >> 8) & 0xffu);
            out[i * 4 + 3] = static_cast<uint8_t>(state_[i] & 0xffu);
        }
    }

  private:
    static inline uint32_t Rotr(uint32_t x, uint32_t n) { return (x >> n) | (x << (32u - n)); }

    void Compress(const uint8_t block[64]) {
        static constexpr uint32_t kK[64] = {
                0x428a2f98u, 0x71374491u, 0xb5c0fbcfu, 0xe9b5dba5u, 0x3956c25bu, 0x59f111f1u,
                0x923f82a4u, 0xab1c5ed5u, 0xd807aa98u, 0x12835b01u, 0x243185beu, 0x550c7dc3u,
                0x72be5d74u, 0x80deb1feu, 0x9bdc06a7u, 0xc19bf174u, 0xe49b69c1u, 0xefbe4786u,
                0x0fc19dc6u, 0x240ca1ccu, 0x2de92c6fu, 0x4a7484aau, 0x5cb0a9dcu, 0x76f988dau,
                0x983e5152u, 0xa831c66du, 0xb00327c8u, 0xbf597fc7u, 0xc6e00bf3u, 0xd5a79147u,
                0x06ca6351u, 0x14292967u, 0x27b70a85u, 0x2e1b2138u, 0x4d2c6dfcu, 0x53380d13u,
                0x650a7354u, 0x766a0abbu, 0x81c2c92eu, 0x92722c85u, 0xa2bfe8a1u, 0xa81a664bu,
                0xc24b8b70u, 0xc76c51a3u, 0xd192e819u, 0xd6990624u, 0xf40e3585u, 0x106aa070u,
                0x19a4c116u, 0x1e376c08u, 0x2748774cu, 0x34b0bcb5u, 0x391c0cb3u, 0x4ed8aa4au,
                0x5b9cca4fu, 0x682e6ff3u, 0x748f82eeu, 0x78a5636fu, 0x84c87814u, 0x8cc70208u,
                0x90befffa,  0xa4506cebu, 0xbef9a3f7u, 0xc67178f2u,
        };

        uint32_t w[64];
        for (size_t i = 0; i < 16; ++i) {
            w[i] = (static_cast<uint32_t>(block[i * 4 + 0]) << 24) |
                   (static_cast<uint32_t>(block[i * 4 + 1]) << 16) |
                   (static_cast<uint32_t>(block[i * 4 + 2]) << 8) |
                   static_cast<uint32_t>(block[i * 4 + 3]);
        }
        for (size_t i = 16; i < 64; ++i) {
            uint32_t s0 = Rotr(w[i - 15], 7) ^ Rotr(w[i - 15], 18) ^ (w[i - 15] >> 3);
            uint32_t s1 = Rotr(w[i - 2], 17) ^ Rotr(w[i - 2], 19) ^ (w[i - 2] >> 10);
            w[i] = w[i - 16] + s0 + w[i - 7] + s1;
        }

        uint32_t a = state_[0];
        uint32_t b = state_[1];
        uint32_t c = state_[2];
        uint32_t d = state_[3];
        uint32_t e = state_[4];
        uint32_t f = state_[5];
        uint32_t g = state_[6];
        uint32_t h = state_[7];

        for (size_t i = 0; i < 64; ++i) {
            uint32_t s1 = Rotr(e, 6) ^ Rotr(e, 11) ^ Rotr(e, 25);
            uint32_t ch = (e & f) ^ ((~e) & g);
            uint32_t temp1 = h + s1 + ch + kK[i] + w[i];
            uint32_t s0 = Rotr(a, 2) ^ Rotr(a, 13) ^ Rotr(a, 22);
            uint32_t maj = (a & b) ^ (a & c) ^ (b & c);
            uint32_t temp2 = s0 + maj;

            h = g;
            g = f;
            f = e;
            e = d + temp1;
            d = c;
            c = b;
            b = a;
            a = temp1 + temp2;
        }

        state_[0] += a;
        state_[1] += b;
        state_[2] += c;
        state_[3] += d;
        state_[4] += e;
        state_[5] += f;
        state_[6] += g;
        state_[7] += h;
    }

    std::array<uint32_t, 8> state_{};
    uint64_t total_bytes_ = 0;
    uint8_t buf_[64]{};
    size_t buf_len_ = 0;
};

uint32_t ReadBe32(const uint8_t* p) {
    return (static_cast<uint32_t>(p[0]) << 24) | (static_cast<uint32_t>(p[1]) << 16) |
           (static_cast<uint32_t>(p[2]) << 8) | static_cast<uint32_t>(p[3]);
}

uint64_t ReadBe64(const uint8_t* p) {
    return (static_cast<uint64_t>(ReadBe32(p)) << 32) | static_cast<uint64_t>(ReadBe32(p + 4));
}

std::string BytesToLowerHex(const uint8_t* data, size_t len) {
    static constexpr char kHex[] = "0123456789abcdef";
    std::string out;
    out.resize(len * 2);
    for (size_t i = 0; i < len; ++i) {
        out[i * 2 + 0] = kHex[(data[i] >> 4) & 0x0fu];
        out[i * 2 + 1] = kHex[data[i] & 0x0fu];
    }
    return out;
}

bool IsSafeIdentifier(const std::string& s, size_t min_len, size_t max_len) {
    if (s.size() < min_len || s.size() > max_len) {
        return false;
    }
    for (unsigned char c : s) {
        bool ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') ||
                  c == '_' || c == '-';
        if (!ok) {
            return false;
        }
    }
    return true;
}

bool PreadExact(int fd, uint8_t* buf, size_t len, uint64_t offset) {
    if (fd < 0 || (len > 0 && buf == nullptr)) {
        return false;
    }
    constexpr uint64_t kMaxOff = static_cast<uint64_t>(std::numeric_limits<off_t>::max());
    if (offset > kMaxOff || len > kMaxOff - offset) {
        return false;
    }
    size_t total = 0;
    while (total < len) {
        ssize_t n = TEMP_FAILURE_RETRY(
                pread(fd, buf + total, len - total, static_cast<off_t>(offset + total)));
        if (n <= 0) {
            return false;
        }
        total += static_cast<size_t>(n);
    }
    return true;
}

bool GetFdSize(int fd, uint64_t* out_size) {
    if (fd < 0 || out_size == nullptr) {
        return false;
    }
    struct stat st{};
    if (fstat(fd, &st) != 0) {
        return false;
    }
    if (S_ISBLK(st.st_mode)) {
        uint64_t blksz = 0;
        if (ioctl(fd, BLKGETSIZE64, &blksz) == 0 && blksz > 0) {
            *out_size = blksz;
            return true;
        }
        return false;
    }
    if (S_ISREG(st.st_mode) && st.st_size > 0) {
        *out_size = static_cast<uint64_t>(st.st_size);
        return true;
    }
    return false;
}

android::base::unique_fd OpenPartition(const std::string& block_dir,
                                       const std::string& partition_name,
                                       const std::string& slot_suffix,
                                       bool use_ab) {
    if (block_dir.empty() || !IsSafeIdentifier(partition_name, 1, kMaxPartitionNameLen) ||
        !IsSafeIdentifier(slot_suffix, 0, kMaxSlotSuffixLen)) {
        return android::base::unique_fd(-1);
    }

    std::string base = block_dir;
    if (base.back() != '/') {
        base.push_back('/');
    }
    base += partition_name;

    if (use_ab && !slot_suffix.empty()) {
        std::string slotted = base + slot_suffix;
        android::base::unique_fd fd(TEMP_FAILURE_RETRY(open(slotted.c_str(), O_RDONLY | O_CLOEXEC)));
        if (fd.get() >= 0) {
            return fd;
        }
    }

    return android::base::unique_fd(TEMP_FAILURE_RETRY(open(base.c_str(), O_RDONLY | O_CLOEXEC)));
}

struct ParsedVbmeta {
    std::vector<uint8_t> blob;
    uint32_t version_major = 0;
    uint32_t version_minor = 0;
    uint64_t aux_offset = 0;
    uint64_t desc_offset = 0;
    uint64_t desc_size = 0;
};

bool LoadVbmetaFromFd(int fd, ParsedVbmeta* out) {
    if (fd < 0 || out == nullptr) {
        return false;
    }

    uint64_t partition_size = 0;
    if (!GetFdSize(fd, &partition_size) || partition_size < kAvbHeaderSize) {
        return false;
    }

    uint64_t vbmeta_offset = 0;
    uint8_t footer[kAvbFooterSize];
    if (PreadExact(fd, footer, kAvbFooterSize, partition_size - kAvbFooterSize) &&
        std::memcmp(footer, kAvbFooterMagic, kAvbMagicLen) == 0) {
        uint32_t footer_major = ReadBe32(footer + 4);
        uint64_t footer_vbmeta_offset = ReadBe64(footer + 20);
        uint64_t footer_vbmeta_size = ReadBe64(footer + 28);
        if (footer_major != kAvbFooterVersionMajor || footer_vbmeta_size < kAvbHeaderSize ||
            footer_vbmeta_size > kMaxVbmetaStructSize || footer_vbmeta_offset > partition_size ||
            footer_vbmeta_size > partition_size - footer_vbmeta_offset) {
            return false;
        }
        vbmeta_offset = footer_vbmeta_offset;
    }

    if (vbmeta_offset > partition_size - kAvbHeaderSize) {
        return false;
    }

    uint8_t header[kAvbHeaderSize];
    if (!PreadExact(fd, header, kAvbHeaderSize, vbmeta_offset)) {
        return false;
    }
    if (std::memcmp(header, kAvbHeaderMagic, kAvbMagicLen) != 0) {
        return false;
    }

    uint32_t version_major = ReadBe32(header + 4);
    uint32_t version_minor = ReadBe32(header + 8);
    uint64_t auth_size = ReadBe64(header + 12);
    uint64_t aux_size = ReadBe64(header + 20);
    uint64_t desc_offset = ReadBe64(header + 96);
    uint64_t desc_size = ReadBe64(header + 104);

    if (auth_size > kMaxVbmetaStructSize - kAvbHeaderSize ||
        aux_size > kMaxVbmetaStructSize - kAvbHeaderSize - auth_size) {
        return false;
    }

    uint64_t total_size = kAvbHeaderSize + auth_size + aux_size;
    if (total_size > partition_size - vbmeta_offset) {
        return false;
    }
    if (desc_offset > aux_size || desc_size > aux_size - desc_offset) {
        return false;
    }

    out->blob.assign(static_cast<size_t>(total_size), 0);
    if (!PreadExact(fd, out->blob.data(), out->blob.size(), vbmeta_offset)) {
        return false;
    }
    if (std::memcmp(out->blob.data(), header, kAvbHeaderSize) != 0) {
        return false;
    }

    out->version_major = version_major;
    out->version_minor = version_minor;
    out->aux_offset = kAvbHeaderSize + auth_size;
    out->desc_offset = desc_offset;
    out->desc_size = desc_size;
    return true;
}

struct ChainTarget {
    std::string partition_name;
    bool use_ab = true;
};

bool ParseChainPartitionDescriptors(const uint8_t* desc_data,
                                    uint64_t desc_size,
                                    std::vector<ChainTarget>* out_chains) {
    if (out_chains == nullptr) {
        return false;
    }
    if (desc_size > 0 && desc_data == nullptr) {
        return false;
    }

    uint64_t offset = 0;
    while (offset < desc_size) {
        if (desc_size - offset < kAvbDescriptorHeaderSize) {
            return false;
        }
        uint64_t tag = ReadBe64(desc_data + offset);
        uint64_t num_bytes_following = ReadBe64(desc_data + offset + 8);
        if ((num_bytes_following & 7ULL) != 0) {
            return false;
        }
        if (num_bytes_following > desc_size - offset - kAvbDescriptorHeaderSize) {
            return false;
        }

        if (tag == kAvbDescriptorTagChainPartition) {
            if (num_bytes_following < kAvbChainPartitionFixedBodySize) {
                return false;
            }
            const uint8_t* body = desc_data + offset + kAvbDescriptorHeaderSize;
            uint32_t partition_name_len = ReadBe32(body + 4);
            uint32_t public_key_len = ReadBe32(body + 8);
            uint32_t flags = ReadBe32(body + 12);
            uint64_t payload_avail = num_bytes_following - kAvbChainPartitionFixedBodySize;
            if (partition_name_len > payload_avail ||
                public_key_len > payload_avail - partition_name_len) {
                return false;
            }

            const char* name_ptr =
                    reinterpret_cast<const char*>(body + kAvbChainPartitionFixedBodySize);
            std::string partition_name(name_ptr, partition_name_len);
            if (!IsSafeIdentifier(partition_name, 1, kMaxPartitionNameLen)) {
                return false;
            }

            ChainTarget target;
            target.partition_name = std::move(partition_name);
            target.use_ab = (flags & kAvbChainPartitionFlagDoNotUseAb) == 0;
            out_chains->push_back(std::move(target));
        }

        offset += kAvbDescriptorHeaderSize + num_bytes_following;
    }
    return true;
}

}  // namespace

bool IsValidVbmetaDigest(const std::string& digest) {
    if (digest.size() != kVbmetaDigestHexLen) {
        return false;
    }
    bool all_zero = true;
    for (unsigned char c : digest) {
        bool is_hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
        if (!is_hex) {
            return false;
        }
        if (c != '0') {
            all_zero = false;
        }
    }
    return !all_zero;
}

bool ComputeAvbVbmetaDigest(const std::string& block_dir,
                            const std::string& slot_suffix,
                            std::string* out_digest,
                            std::string* out_avb_version) {
    if (out_digest == nullptr || block_dir.empty() ||
        !IsSafeIdentifier(slot_suffix, 0, kMaxSlotSuffixLen)) {
        return false;
    }

    std::unordered_set<std::string> visited;
    std::vector<ChainTarget> stack;
    stack.push_back(ChainTarget{"vbmeta", true});

    Sha256 hasher;
    bool is_root = true;
    std::string root_avb_version;

    while (!stack.empty()) {
        ChainTarget current = std::move(stack.back());
        stack.pop_back();

        if (visited.count(current.partition_name) != 0) {
            LOG(WARNING) << "Cycle or duplicate chain detected for AVB partition '"
                         << current.partition_name << "'";
            return false;
        }
        if (visited.size() >= kMaxVisitedPartitions) {
            LOG(WARNING) << "Exceeded maximum AVB chained partition limit ("
                         << kMaxVisitedPartitions << ")";
            return false;
        }
        visited.insert(current.partition_name);

        android::base::unique_fd fd =
                OpenPartition(block_dir, current.partition_name, slot_suffix, current.use_ab);
        if (fd.get() < 0) {
            LOG(WARNING) << "Failed to open AVB partition '" << current.partition_name
                         << "' in " << block_dir;
            return false;
        }

        ParsedVbmeta parsed;
        if (!LoadVbmetaFromFd(fd.get(), &parsed)) {
            LOG(WARNING) << "Failed to parse AVB vbmeta struct from '" << current.partition_name
                         << "'";
            return false;
        }

        hasher.Update(parsed.blob.data(), parsed.blob.size());

        if (is_root) {
            root_avb_version =
                    std::to_string(parsed.version_major) + "." + std::to_string(parsed.version_minor);
            is_root = false;
        }

        std::vector<ChainTarget> children;
        const uint8_t* desc_ptr = parsed.blob.data() + parsed.aux_offset + parsed.desc_offset;
        if (!ParseChainPartitionDescriptors(desc_ptr, parsed.desc_size, &children)) {
            LOG(WARNING) << "Failed to parse AVB descriptors from '" << current.partition_name
                         << "'";
            return false;
        }

        // Push in reverse order so pre-order DFS visits chained partitions in descriptor order.
        for (auto it = children.rbegin(); it != children.rend(); ++it) {
            stack.push_back(std::move(*it));
        }
    }

    uint8_t digest_bytes[kSha256DigestBytes];
    hasher.Final(digest_bytes);
    std::string hex = BytesToLowerHex(digest_bytes, sizeof(digest_bytes));
    if (!IsValidVbmetaDigest(hex)) {
        return false;
    }

    *out_digest = std::move(hex);
    if (out_avb_version != nullptr && !root_avb_version.empty()) {
        *out_avb_version = std::move(root_avb_version);
    }
    return true;
}

uint64_t GetVbmetaPartitionSize(const std::string& block_dir, const std::string& slot_suffix) {
    android::base::unique_fd fd = OpenPartition(block_dir, "vbmeta", slot_suffix, true);
    if (fd.get() < 0) {
        return 0;
    }
    uint64_t size = 0;
    if (!GetFdSize(fd.get(), &size)) {
        return 0;
    }
    return size;
}

std::string GenerateFallbackVbmetaDigest() {
    uint8_t bytes[kSha256DigestBytes]{};
    bool got_random = false;

    android::base::unique_fd fd(TEMP_FAILURE_RETRY(open("/dev/urandom", O_RDONLY | O_CLOEXEC)));
    if (fd.get() >= 0) {
        size_t total = 0;
        while (total < sizeof(bytes)) {
            ssize_t n = TEMP_FAILURE_RETRY(read(fd.get(), bytes + total, sizeof(bytes) - total));
            if (n <= 0) {
                break;
            }
            total += static_cast<size_t>(n);
        }
        got_random = (total == sizeof(bytes));
    }

    if (!got_random) {
        Sha256 hasher;
        static constexpr char kFallbackDomain[] = "avium-vbmeta-fallback-v1";
        hasher.Update(reinterpret_cast<const uint8_t*>(kFallbackDomain),
                      sizeof(kFallbackDomain) - 1);
        pid_t pid = getpid();
        hasher.Update(reinterpret_cast<const uint8_t*>(&pid), sizeof(pid));
        struct timespec ts{};
        if (clock_gettime(CLOCK_MONOTONIC, &ts) == 0) {
            hasher.Update(reinterpret_cast<const uint8_t*>(&ts), sizeof(ts));
        }
        hasher.Final(bytes);
    }

    bool all_zero = true;
    for (uint8_t b : bytes) {
        if (b != 0) {
            all_zero = false;
            break;
        }
    }
    if (all_zero) {
        bytes[0] = 0x01u;
    }

    return BytesToLowerHex(bytes, sizeof(bytes));
}

VbmetaBootProps ResolveVbmetaBootProps(const std::string& current_digest,
                                       const std::string& persisted_digest,
                                       const std::string& slot_suffix,
                                       const std::string& block_dir) {
    VbmetaBootProps props;
    props.avb_version = "1.0";
    props.hash_alg = "sha256";
    props.invalidate_on_error = "yes";

    uint64_t part_size = GetVbmetaPartitionSize(block_dir, slot_suffix);
    if (part_size > 0) {
        props.size = std::to_string(part_size);
    }

    if (IsValidVbmetaDigest(current_digest)) {
        props.digest = current_digest;
        props.persist_digest = false;
        return props;
    }

    std::string computed_digest;
    std::string parsed_avb_version;
    if (ComputeAvbVbmetaDigest(block_dir, slot_suffix, &computed_digest, &parsed_avb_version)) {
        props.digest = std::move(computed_digest);
        if (!parsed_avb_version.empty()) {
            props.avb_version = std::move(parsed_avb_version);
        }
        props.persist_digest = (props.digest != persisted_digest);
        return props;
    }

    if (IsValidVbmetaDigest(persisted_digest)) {
        props.digest = persisted_digest;
        props.persist_digest = false;
        return props;
    }

    props.digest = GenerateFallbackVbmetaDigest();
    props.persist_digest = true;
    return props;
}

}  // namespace utils
}  // namespace avium
