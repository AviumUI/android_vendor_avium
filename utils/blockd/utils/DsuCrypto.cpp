// Copyright (C) 2026 The AviumUI Project
// SPDX-License-Identifier: Apache-2.0
#include "utils/DsuCrypto.h"

#include <aidl/android/hardware/security/keymint/BlockMode.h>
#include <aidl/android/hardware/security/keymint/KeyParameter.h>
#include <aidl/android/hardware/security/keymint/KeyParameterValue.h>
#include <aidl/android/hardware/security/keymint/KeyPurpose.h>
#include <aidl/android/hardware/security/keymint/PaddingMode.h>
#include <aidl/android/hardware/security/keymint/SecurityLevel.h>
#include <aidl/android/hardware/security/keymint/Tag.h>
#include <aidl/android/system/keystore2/CreateOperationResponse.h>
#include <aidl/android/system/keystore2/Domain.h>
#include <aidl/android/system/keystore2/EphemeralStorageKeyResponse.h>
#include <aidl/android/system/keystore2/IKeystoreOperation.h>
#include <aidl/android/system/keystore2/IKeystoreSecurityLevel.h>
#include <aidl/android/system/keystore2/IKeystoreService.h>
#include <aidl/android/system/keystore2/KeyDescriptor.h>
#include <aidl/android/system/keystore2/KeyEntryResponse.h>
#include <android-base/file.h>
#include <android-base/logging.h>
#include <android-base/properties.h>
#include <android-base/strings.h>
#include <android-base/unique_fd.h>
#include <android/binder_manager.h>
#include <avium_utils.h>
#include <dirent.h>
#include <fcntl.h>
#include <libdm/dm.h>
#include <libdm/dm_table.h>
#include <libdm/dm_target.h>
#include <openssl/evp.h>
#include <openssl/hmac.h>
#include <openssl/sha.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/stat.h>
#include <unistd.h>

#include <algorithm>
#include <cctype>
#include <cerrno>
#include <chrono>
#include <cstdio>
#include <cstring>
#include <memory>
#include <optional>
#include <sstream>

#include "utils/BlockUtils.h"

namespace avium::blockd::utils {
namespace {

namespace ks2 = ::aidl::android::system::keystore2;
namespace km = ::aidl::android::hardware::security::keymint;

using android::base::unique_fd;
using android::dm::DeviceMapper;
using android::dm::DmDeviceState;
using android::dm::DmTable;
using android::dm::DmTargetDefaultKey;
using namespace std::chrono_literals;

constexpr char kKeystore2ServiceName[] = "android.system.keystore2.IKeystoreService/default";
constexpr int64_t kVoldNamespace = 100;
constexpr int64_t kLockSettingsNamespace = 103;
constexpr size_t kUpdateInputMaxSize = 32 * 1024;

constexpr size_t kAesKeyBytes = 32;
constexpr size_t kGcmNonceBytes = 12;
constexpr size_t kGcmMacBytes = 16;
constexpr size_t kStretchedLskfBytes = 32;

constexpr char kKeyVersionV1[] = "1";
constexpr char kHashPrefixSecdiscardable[] = "Android secdiscardable SHA512";
constexpr char kHashPrefixKeygen[] = "Android key wrapping key generation SHA512";

constexpr char kSpDefaultPassword[] = "default-password";
constexpr char kSpPersonalizationSecdis[] = "secdiscardable-transform";
constexpr char kSpPersonalizationAppId[] = "application-id";
constexpr char kSpPersonalizationFbeKey[] = "fbe-key";
constexpr char kSpPersonalizationContext[] = "android-synthetic-password-personalization-context";
constexpr char kSpProtectorKeyPrefix[] = "synthetic_password_";

constexpr char kDsuMetadataPrefix[] = "/metadata/gsi/dsu/";
constexpr char kDsuMetadataKeyDirPrefix[] = "/metadata/vold/metadata_encryption/dsu/";

// Automatically wipes sensitive byte storage on destruction/reset.
class SecureBytes {
  public:
    SecureBytes() = default;
    explicit SecureBytes(size_t n) : data_(n, 0) {}
    SecureBytes(const uint8_t* ptr, size_t n) : data_(ptr, ptr + n) {}
    SecureBytes(const char* ptr, size_t n)
        : data_(reinterpret_cast<const uint8_t*>(ptr), reinterpret_cast<const uint8_t*>(ptr) + n) {}

    SecureBytes(const SecureBytes&) = default;
    SecureBytes& operator=(const SecureBytes& other) {
        if (this != &other) {
            Wipe();
            data_ = other.data_;
        }
        return *this;
    }

    SecureBytes(SecureBytes&& other) noexcept : data_(std::move(other.data_)) {}
    SecureBytes& operator=(SecureBytes&& other) noexcept {
        if (this != &other) {
            Wipe();
            data_ = std::move(other.data_);
        }
        return *this;
    }

    ~SecureBytes() { Wipe(); }

    void Wipe() {
        if (!data_.empty()) {
            memset_explicit(data_.data(), 0, data_.size());
            data_.clear();
        }
    }

    void resize(size_t n) {
        if (n < data_.size()) {
            memset_explicit(data_.data() + n, 0, data_.size() - n);
        }
        data_.resize(n, 0);
    }

    void assign(const uint8_t* ptr, size_t n) {
        Wipe();
        data_.assign(ptr, ptr + n);
    }

    void append(const uint8_t* ptr, size_t n) { data_.insert(data_.end(), ptr, ptr + n); }

    uint8_t* data() { return data_.data(); }
    const uint8_t* data() const { return data_.data(); }
    size_t size() const { return data_.size(); }
    bool empty() const { return data_.empty(); }

  private:
    std::vector<uint8_t> data_;
};

void WipeVector(std::vector<uint8_t>* v) {
    if (v && !v->empty()) {
        memset_explicit(v->data(), 0, v->size());
        v->clear();
    }
}

void WipeString(std::string* s) {
    if (s && !s->empty()) {
        memset_explicit(s->data(), 0, s->size());
        s->clear();
    }
}

bool PathExists(const std::string& path) {
    struct stat st {};
    return lstat(path.c_str(), &st) == 0;
}

bool IsRegularFile(const std::string& path) {
    struct stat st {};
    return lstat(path.c_str(), &st) == 0 && S_ISREG(st.st_mode);
}

bool IsDirectory(const std::string& path) {
    struct stat st {};
    return lstat(path.c_str(), &st) == 0 && S_ISDIR(st.st_mode);
}

void HashWithPrefix(const char* prefix, size_t prefixLen, const uint8_t* data, size_t len,
                    SecureBytes* out) {
    uint8_t prefixBlock[SHA512_CBLOCK];
    memset(prefixBlock, 0, sizeof(prefixBlock));
    const size_t copyLen = std::min(prefixLen, sizeof(prefixBlock));
    if (copyLen > 0) {
        memcpy(prefixBlock, prefix, copyLen);
    }
    SHA512_CTX ctx;
    SHA512_Init(&ctx);
    SHA512_Update(&ctx, prefixBlock, sizeof(prefixBlock));
    if (len > 0) {
        SHA512_Update(&ctx, data, len);
    }
    out->resize(SHA512_DIGEST_LENGTH);
    SHA512_Final(out->data(), &ctx);
    memset_explicit(&ctx, 0, sizeof(ctx));
    memset_explicit(prefixBlock, 0, sizeof(prefixBlock));
}

bool Aes256GcmDecrypt(const uint8_t key[kAesKeyBytes], const uint8_t* ciphertext,
                      size_t ciphertextLen, SecureBytes* outPlaintext) {
    outPlaintext->Wipe();
    if (ciphertextLen < kGcmNonceBytes + kGcmMacBytes) {
        return false;
    }
    const uint8_t* nonce = ciphertext;
    const uint8_t* body = ciphertext + kGcmNonceBytes;
    const size_t bodyLen = ciphertextLen - kGcmNonceBytes - kGcmMacBytes;
    const uint8_t* tag = body + bodyLen;

    auto ctx = std::unique_ptr<EVP_CIPHER_CTX, decltype(&::EVP_CIPHER_CTX_free)>(
        EVP_CIPHER_CTX_new(), EVP_CIPHER_CTX_free);
    if (!ctx) return false;

    if (EVP_DecryptInit_ex(ctx.get(), EVP_aes_256_gcm(), nullptr, key, nonce) != 1) {
        return false;
    }

    outPlaintext->resize(bodyLen);
    int outLen = 0;
    if (bodyLen > 0) {
        if (EVP_DecryptUpdate(ctx.get(), outPlaintext->data(), &outLen, body,
                              static_cast<int>(bodyLen)) != 1 ||
            outLen != static_cast<int>(bodyLen)) {
            outPlaintext->Wipe();
            return false;
        }
    }

    if (EVP_CIPHER_CTX_ctrl(ctx.get(), EVP_CTRL_GCM_SET_TAG, static_cast<int>(kGcmMacBytes),
                            const_cast<uint8_t*>(tag)) != 1) {
        outPlaintext->Wipe();
        return false;
    }

    uint8_t finalBuf[16];
    int finalLen = 0;
    if (EVP_DecryptFinal_ex(ctx.get(), finalBuf, &finalLen) != 1 || finalLen != 0) {
        memset_explicit(finalBuf, 0, sizeof(finalBuf));
        outPlaintext->Wipe();
        return false;
    }
    memset_explicit(finalBuf, 0, sizeof(finalBuf));
    return true;
}

bool DecryptWithoutKeystore(const SecureBytes& preKey, const std::string& ciphertext,
                            SecureBytes* outPlaintext) {
    SecureBytes keyHash;
    HashWithPrefix(kHashPrefixKeygen, std::strlen(kHashPrefixKeygen), preKey.data(), preKey.size(),
                   &keyHash);
    if (keyHash.size() < kAesKeyBytes) return false;
    return Aes256GcmDecrypt(keyHash.data(), reinterpret_cast<const uint8_t*>(ciphertext.data()),
                            ciphertext.size(), outPlaintext);
}

bool DecryptSpSoftwareLayer(const SecureBytes& keyBytes, const char* personalization,
                            const uint8_t* ciphertext, size_t ciphertextLen,
                            SecureBytes* outPlaintext) {
    SecureBytes keyHash;
    HashWithPrefix(personalization, std::strlen(personalization), keyBytes.data(), keyBytes.size(),
                   &keyHash);
    if (keyHash.size() < kAesKeyBytes) return false;
    return Aes256GcmDecrypt(keyHash.data(), ciphertext, ciphertextLen, outPlaintext);
}

void AppendBe32(std::vector<uint8_t>* buf, uint32_t v) {
    buf->push_back(static_cast<uint8_t>((v >> 24) & 0xFF));
    buf->push_back(static_cast<uint8_t>((v >> 16) & 0xFF));
    buf->push_back(static_cast<uint8_t>((v >> 8) & 0xFF));
    buf->push_back(static_cast<uint8_t>(v & 0xFF));
}

bool Sp800DeriveWithContext(const SecureBytes& keyBytes, const char* label, const char* context,
                            SecureBytes* out) {
    constexpr uint32_t kOutputBytes = 32;
    const size_t labelLen = std::strlen(label);
    const size_t contextLen = std::strlen(context);

    std::vector<uint8_t> msg;
    msg.reserve(4 + labelLen + 1 + contextLen + 4 + 4);
    AppendBe32(&msg, 1u);
    msg.insert(msg.end(), reinterpret_cast<const uint8_t*>(label),
               reinterpret_cast<const uint8_t*>(label) + labelLen);
    msg.push_back(0u);
    msg.insert(msg.end(), reinterpret_cast<const uint8_t*>(context),
               reinterpret_cast<const uint8_t*>(context) + contextLen);
    AppendBe32(&msg, static_cast<uint32_t>(contextLen * 8u));
    AppendBe32(&msg, kOutputBytes * 8u);

    out->resize(kOutputBytes);
    unsigned int macLen = 0;
    uint8_t* res = HMAC(EVP_sha256(), keyBytes.data(), keyBytes.size(),
                        msg.data(), msg.size(), out->data(), &macLen);
    WipeVector(&msg);
    if (!res || macLen != kOutputBytes) {
        out->Wipe();
        return false;
    }
    return true;
}

bool TryDecodeHex(const std::string& hex, SecureBytes* out) {
    out->Wipe();
    if (hex.empty() || (hex.size() % 2) != 0) return false;
    SecureBytes decoded(hex.size() / 2);
    for (size_t i = 0; i < decoded.size(); ++i) {
        auto nibble = [](char c) -> int {
            if (c >= '0' && c <= '9') return c - '0';
            if (c >= 'a' && c <= 'f') return 10 + (c - 'a');
            if (c >= 'A' && c <= 'F') return 10 + (c - 'A');
            return -1;
        };
        int hi = nibble(hex[2 * i]);
        int lo = nibble(hex[2 * i + 1]);
        if (hi < 0 || lo < 0) return false;
        decoded.data()[i] = static_cast<uint8_t>((hi << 4) | lo);
    }
    *out = std::move(decoded);
    return true;
}

std::string BytesToLowerHex(const uint8_t* data, size_t len) {
    static constexpr char kHex[] = "0123456789abcdef";
    std::string out(len * 2, '\0');
    for (size_t i = 0; i < len; ++i) {
        out[2 * i] = kHex[(data[i] >> 4) & 0xF];
        out[2 * i + 1] = kHex[data[i] & 0xF];
    }
    return out;
}

class Keystore2Client {
  public:
    Keystore2Client() {
        ::ndk::SpAIBinder binder(AServiceManager_checkService(kKeystore2ServiceName));
        if (!binder.get()) {
            LOG(ERROR) << "Keystore2 service unavailable";
            return;
        }
        service_ = ks2::IKeystoreService::fromBinder(binder);
        if (!service_) {
            LOG(ERROR) << "Failed to bind IKeystoreService";
            return;
        }
        auto status = service_->getSecurityLevel(km::SecurityLevel::TRUSTED_ENVIRONMENT,
                                                 &teeSecurityLevel_);
        if (!status.isOk() || !teeSecurityLevel_) {
            LOG(ERROR) << "Keystore2 getSecurityLevel(TEE) failed: " << status.getDescription();
            teeSecurityLevel_.reset();
        }
    }

    explicit operator bool() const { return service_ != nullptr && teeSecurityLevel_ != nullptr; }

    bool DecryptVoldBlob(const std::string& keyBlob, const SecureBytes& appId,
                         const std::string& ciphertext, SecureBytes* outPlaintext) {
        outPlaintext->Wipe();
        if (!teeSecurityLevel_) return false;
        if (ciphertext.size() < kGcmNonceBytes + kGcmMacBytes) return false;

        std::vector<km::KeyParameter> params = BuildGcmDecryptParams(
            reinterpret_cast<const uint8_t*>(ciphertext.data()), kGcmNonceBytes, &appId);

        ks2::KeyDescriptor keyDesc;
        keyDesc.domain = ks2::Domain::BLOB;
        keyDesc.nspace = kVoldNamespace;
        keyDesc.alias = std::nullopt;
        keyDesc.blob = std::vector<uint8_t>(keyBlob.begin(), keyBlob.end());

        ks2::CreateOperationResponse cor;
        auto status = teeSecurityLevel_->createOperation(keyDesc, params, /*forced=*/false, &cor);
        WipeKeyParams(&params);
        if (keyDesc.blob) WipeVector(&(*keyDesc.blob));

        if (!status.isOk() || !cor.iOperation) {
            LOG(ERROR) << "Keystore2 createOperation(VOLD blob) failed: "
                       << status.getDescription();
            return false;
        }

        return RunDecryptOperation(cor.iOperation,
                                   reinterpret_cast<const uint8_t*>(ciphertext.data()) +
                                       kGcmNonceBytes,
                                   ciphertext.size() - kGcmNonceBytes, outPlaintext);
    }

    bool ExportWrappedStorageKey(const SecureBytes& ksKey, SecureBytes* outEphemeralKey) {
        outEphemeralKey->Wipe();
        if (!teeSecurityLevel_) return false;

        ks2::KeyDescriptor storageKey;
        storageKey.domain = ks2::Domain::BLOB;
        storageKey.nspace = kVoldNamespace;
        storageKey.alias = std::nullopt;
        storageKey.blob = std::vector<uint8_t>(ksKey.data(), ksKey.data() + ksKey.size());

        ks2::EphemeralStorageKeyResponse resp;
        auto status = teeSecurityLevel_->convertStorageKeyToEphemeral(storageKey, &resp);
        if (storageKey.blob) WipeVector(&(*storageKey.blob));

        if (!status.isOk() || resp.ephemeralKey.empty()) {
            WipeVector(&resp.ephemeralKey);
            if (resp.upgradedBlob) WipeVector(&(*resp.upgradedBlob));
            LOG(ERROR) << "Keystore2 convertStorageKeyToEphemeral failed: "
                       << status.getDescription();
            return false;
        }

        outEphemeralKey->assign(resp.ephemeralKey.data(), resp.ephemeralKey.size());
        WipeVector(&resp.ephemeralKey);
        if (resp.upgradedBlob) WipeVector(&(*resp.upgradedBlob));
        return true;
    }

    bool DecryptLocksettingsKey(const std::string& alias, const uint8_t* ciphertext,
                                size_t ciphertextLen, SecureBytes* outPlaintext) {
        outPlaintext->Wipe();
        if (!service_) return false;
        if (ciphertextLen < kGcmNonceBytes + kGcmMacBytes) return false;

        ks2::KeyDescriptor desc;
        desc.domain = ks2::Domain::SELINUX;
        desc.nspace = kLockSettingsNamespace;
        desc.alias = alias;
        desc.blob = std::nullopt;

        ks2::KeyEntryResponse entry;
        auto entryStatus = service_->getKeyEntry(desc, &entry);
        if (!entryStatus.isOk() || !entry.iSecurityLevel) {
            return false;
        }

        std::vector<km::KeyParameter> params =
            BuildGcmDecryptParams(ciphertext, kGcmNonceBytes, nullptr);
        ks2::CreateOperationResponse cor;
        auto opStatus = entry.iSecurityLevel->createOperation(entry.metadata.key, params,
                                                              /*forced=*/false, &cor);
        WipeKeyParams(&params);
        if (!opStatus.isOk() || !cor.iOperation) {
            return false;
        }

        return RunDecryptOperation(cor.iOperation, ciphertext + kGcmNonceBytes,
                                   ciphertextLen - kGcmNonceBytes, outPlaintext);
    }

  private:
    static std::vector<km::KeyParameter> BuildGcmDecryptParams(const uint8_t* nonce,
                                                               size_t nonceLen,
                                                               const SecureBytes* appId) {
        std::vector<km::KeyParameter> params;
        params.reserve(appId ? 6 : 5);

        km::KeyParameter blockMode;
        blockMode.tag = km::Tag::BLOCK_MODE;
        blockMode.value =
            km::KeyParameterValue::make<km::KeyParameterValue::blockMode>(km::BlockMode::GCM);
        params.push_back(std::move(blockMode));

        km::KeyParameter padding;
        padding.tag = km::Tag::PADDING;
        padding.value =
            km::KeyParameterValue::make<km::KeyParameterValue::paddingMode>(km::PaddingMode::NONE);
        params.push_back(std::move(padding));

        km::KeyParameter macLen;
        macLen.tag = km::Tag::MAC_LENGTH;
        macLen.value = km::KeyParameterValue::make<km::KeyParameterValue::integer>(
            static_cast<int32_t>(kGcmMacBytes * 8));
        params.push_back(std::move(macLen));

        if (appId) {
            km::KeyParameter appParam;
            appParam.tag = km::Tag::APPLICATION_ID;
            appParam.value = km::KeyParameterValue::make<km::KeyParameterValue::blob>(
                std::vector<uint8_t>(appId->data(), appId->data() + appId->size()));
            params.push_back(std::move(appParam));
        }

        km::KeyParameter nonceParam;
        nonceParam.tag = km::Tag::NONCE;
        nonceParam.value = km::KeyParameterValue::make<km::KeyParameterValue::blob>(
            std::vector<uint8_t>(nonce, nonce + nonceLen));
        params.push_back(std::move(nonceParam));

        km::KeyParameter purpose;
        purpose.tag = km::Tag::PURPOSE;
        purpose.value =
            km::KeyParameterValue::make<km::KeyParameterValue::keyPurpose>(km::KeyPurpose::DECRYPT);
        params.push_back(std::move(purpose));

        return params;
    }

    static void WipeKeyParams(std::vector<km::KeyParameter>* params) {
        if (!params) return;
        for (auto& p : *params) {
            if (p.value.getTag() == km::KeyParameterValue::blob) {
                auto& b = p.value.get<km::KeyParameterValue::blob>();
                WipeVector(&b);
            }
        }
        params->clear();
    }

    static bool RunDecryptOperation(std::shared_ptr<ks2::IKeystoreOperation> op,
                                    const uint8_t* input, size_t inputLen,
                                    SecureBytes* outPlaintext) {
        outPlaintext->Wipe();
        struct OpGuard {
            std::shared_ptr<ks2::IKeystoreOperation> op;
            ~OpGuard() {
                if (op) op->abort();
            }
        } guard{std::move(op)};

        while (inputLen > 0) {
            const size_t chunkLen = std::min(inputLen, kUpdateInputMaxSize);
            std::vector<uint8_t> chunk(input, input + chunkLen);
            input += chunkLen;
            inputLen -= chunkLen;

            std::optional<std::vector<uint8_t>> outChunk;
            auto st = guard.op->update(chunk, &outChunk);
            WipeVector(&chunk);
            if (!st.isOk()) {
                if (outChunk) WipeVector(&(*outChunk));
                guard.op.reset();
                outPlaintext->Wipe();
                return false;
            }
            if (outChunk && !outChunk->empty()) {
                outPlaintext->append(outChunk->data(), outChunk->size());
                WipeVector(&(*outChunk));
            }
        }

        std::optional<std::vector<uint8_t>> finalOut;
        auto finishSt = guard.op->finish(std::nullopt, std::nullopt, &finalOut);
        guard.op.reset();
        if (!finishSt.isOk()) {
            if (finalOut) WipeVector(&(*finalOut));
            outPlaintext->Wipe();
            return false;
        }
        if (finalOut && !finalOut->empty()) {
            outPlaintext->append(finalOut->data(), finalOut->size());
            WipeVector(&(*finalOut));
        }
        return true;
    }

    std::shared_ptr<ks2::IKeystoreService> service_;
    std::shared_ptr<ks2::IKeystoreSecurityLevel> teeSecurityLevel_;
};

bool RetrieveVoldKey(const std::string& dir, const SecureBytes& authSecret, SecureBytes* outKey) {
    outKey->Wipe();

    std::string version;
    if (!android::base::ReadFileToString(dir + "/version", &version)) {
        return false;
    }
    if (version != kKeyVersionV1) {
        LOG(ERROR) << "Unsupported vold key version in " << dir;
        return false;
    }

    SecureBytes secdiscardableHash;
    const std::string secdiscardablePath = dir + "/secdiscardable";
    if (PathExists(secdiscardablePath)) {
        std::string secdiscardable;
        if (!android::base::ReadFileToString(secdiscardablePath, &secdiscardable)) {
            return false;
        }
        HashWithPrefix(kHashPrefixSecdiscardable, std::strlen(kHashPrefixSecdiscardable),
                       reinterpret_cast<const uint8_t*>(secdiscardable.data()),
                       secdiscardable.size(), &secdiscardableHash);
        WipeString(&secdiscardable);
    }

    SecureBytes appId;
    appId.append(secdiscardableHash.data(), secdiscardableHash.size());
    appId.append(authSecret.data(), authSecret.size());

    std::string encryptedMessage;
    if (!android::base::ReadFileToString(dir + "/encrypted_key", &encryptedMessage)) {
        return false;
    }

    bool ok = false;
    if (authSecret.empty()) {
        std::string keyBlob;
        const std::string blobPath = dir + "/keymaster_key_blob";
        const std::string upgradedBlobPath = dir + "/keymaster_key_blob_upgraded";
        if (!android::base::ReadFileToString(blobPath, &keyBlob) &&
            !android::base::ReadFileToString(upgradedBlobPath, &keyBlob)) {
            WipeString(&encryptedMessage);
            return false;
        }
        Keystore2Client keystore;
        if (keystore) {
            ok = keystore.DecryptVoldBlob(keyBlob, appId, encryptedMessage, outKey);
        }
        WipeString(&keyBlob);
    } else {
        ok = DecryptWithoutKeystore(appId, encryptedMessage, outKey);
    }

    WipeString(&encryptedMessage);
    return ok;
}

struct MetadataCryptoOptions {
    std::string cipher = "aes-xts-plain64";
    bool useLegacyOptionsFormat = false;
    bool setDun = true;
    bool useHwWrappedKey = false;
};

std::string MapMetadataConfigCipherToKernel(const std::string& configCipher) {
    if (configCipher.empty() || configCipher == "aes-256-xts") return "aes-xts-plain64";
    if (configCipher == "adiantum") return "xchacha12,aes-adiantum-plain64";
    return configCipher;
}

MetadataCryptoOptions DetectMetadataCryptoOptions() {
    MetadataCryptoOptions opts;

    std::vector<DeviceMapper::TargetInfo> targets;
    if (DeviceMapper::Instance().GetTableInfo("userdata", &targets)) {
        for (const auto& target : targets) {
            if (std::strncmp(target.spec.target_type, "default-key",
                             sizeof(target.spec.target_type)) != 0) {
                continue;
            }
            std::istringstream iss(target.data);
            std::vector<std::string> tokens;
            std::string tok;
            while (iss >> tok) tokens.push_back(std::move(tok));
            if (tokens.size() < 4) break;

            opts.cipher = tokens[0];
            bool hasSetDun = false;
            bool hasWrappedKey = false;
            bool hasV2Marker = false;
            for (size_t i = 2; i < tokens.size(); ++i) {
                if (tokens[i] == "wrappedkey_v0") hasWrappedKey = true;
                if (tokens[i] == "set_dun") hasSetDun = true;
                if (tokens[i] == "iv_large_sectors" ||
                    android::base::StartsWith(tokens[i], "sector_size:")) {
                    hasV2Marker = true;
                }
            }

            if (hasV2Marker) {
                opts.useLegacyOptionsFormat = false;
                opts.setDun = true;
            } else if (opts.cipher == "AES-256-XTS" || tokens[2].find(':') != std::string::npos) {
                opts.useLegacyOptionsFormat = true;
                opts.setDun = hasSetDun;
            } else {
                opts.useLegacyOptionsFormat = false;
                opts.setDun = true;
            }
            opts.useHwWrappedKey = hasWrappedKey;
            LOG(INFO) << "Auto-detected host metadata crypto options: cipher=" << opts.cipher
                      << " legacy=" << opts.useLegacyOptionsFormat << " set_dun=" << opts.setDun
                      << " wrappedkey_v0=" << opts.useHwWrappedKey;
            return opts;
        }
    }

    // Safe fallback using Android crypto properties.
    const unsigned int fmtVersion = android::base::GetUintProperty<unsigned int>(
        "ro.crypto.dm_default_key.options_format.version", 2u);
    if (fmtVersion == 1u) {
        opts.cipher = "AES-256-XTS";
        opts.useLegacyOptionsFormat = true;
        opts.setDun = android::base::GetBoolProperty("ro.crypto.set_dun", false);
        opts.useHwWrappedKey = false;
    } else {
        opts.useLegacyOptionsFormat = false;
        opts.setDun = true;
        const std::string prop =
            android::base::GetProperty("ro.crypto.volume.metadata.encryption", "");
        if (!prop.empty()) {
            auto parts = android::base::Split(prop, ":");
            opts.cipher = MapMetadataConfigCipherToKernel(parts[0]);
            if (parts.size() >= 2 && parts[1] == "wrappedkey_v0") {
                opts.useHwWrappedKey = true;
            }
        }
    }
    LOG(INFO) << "Fallback metadata crypto options: cipher=" << opts.cipher
              << " legacy=" << opts.useLegacyOptionsFormat << " set_dun=" << opts.setDun
              << " wrappedkey_v0=" << opts.useHwWrappedKey;
    return opts;
}

std::string ResolveDsuMetadataKeyDir(const std::string& slot) {
    const std::string dirFile = std::string(kDsuMetadataPrefix) + slot + "/metadata_encryption_dir";
    std::string content;
    if (android::base::ReadFileToString(dirFile, &content)) {
        content = android::base::Trim(content);
        if (android::base::StartsWith(content, kDsuMetadataKeyDirPrefix) &&
            content.find("..") == std::string::npos) {
            return content;
        }
    }
    return std::string(kDsuMetadataKeyDirPrefix) + slot;
}

struct FbeMountOptions {
    int version = 2;
    bool useHwWrappedKey = false;
};

FbeMountOptions DetectFbeOptions(const std::string& mountPoint, bool defaultHwWrappedKey) {
    FbeMountOptions opts;
    opts.version = 2;
    opts.useHwWrappedKey = defaultHwWrappedKey;

    std::string mode;
    if (android::base::ReadFileToString(mountPoint + "/unencrypted/mode", &mode)) {
        mode = android::base::Trim(mode);
        auto parts = android::base::Split(mode, ":");
        if (parts.size() >= 3) {
            auto flags = android::base::Split(parts[2], "+");
            opts.useHwWrappedKey = false;
            for (const auto& f : flags) {
                if (f == "v1") opts.version = 1;
                if (f == "v2") opts.version = 2;
                if (f == "wrappedkey_v0") opts.useHwWrappedKey = true;
            }
        }
    }
    return opts;
}

void ComputeV1KeyDescriptor(const uint8_t* key, size_t len,
                            uint8_t outDesc[FSCRYPT_KEY_DESCRIPTOR_SIZE]) {
    uint8_t digest1[SHA512_DIGEST_LENGTH];
    uint8_t digest2[SHA512_DIGEST_LENGTH];
    SHA512(key, len, digest1);
    SHA512(digest1, sizeof(digest1), digest2);
    memcpy(outDesc, digest2, FSCRYPT_KEY_DESCRIPTOR_SIZE);
    memset_explicit(digest1, 0, sizeof(digest1));
    memset_explicit(digest2, 0, sizeof(digest2));
}

bool InstallSingleFscryptKey(const std::string& mountPoint, const FbeMountOptions& fbeOpts,
                             const SecureBytes& retrievedKey, InstalledFscryptKey* outInstalled) {
    const bool useHwWrapped = fbeOpts.useHwWrappedKey;
    SecureBytes keyToInstall;
    if (useHwWrapped) {
        Keystore2Client keystore;
        if (!keystore || !keystore.ExportWrappedStorageKey(retrievedKey, &keyToInstall)) {
            LOG(ERROR) << "Failed to export wrapped fscrypt storage key";
            return false;
        }
    } else {
        keyToInstall = retrievedKey;
    }

    auto tryIoctl = [&](bool useModernFlagsField) -> bool {
        SecureBytes argBuf(sizeof(struct fscrypt_add_key_arg) + keyToInstall.size());
        auto* arg = reinterpret_cast<struct fscrypt_add_key_arg*>(argBuf.data());
        if (fbeOpts.version == 1) {
            arg->key_spec.type = FSCRYPT_KEY_SPEC_TYPE_DESCRIPTOR;
            const size_t hashLen = useHwWrapped ? (keyToInstall.size() / 2) : keyToInstall.size();
            ComputeV1KeyDescriptor(keyToInstall.data(), hashLen, arg->key_spec.u.descriptor);
        } else {
            arg->key_spec.type = FSCRYPT_KEY_SPEC_TYPE_IDENTIFIER;
        }
        if (useHwWrapped) {
            if (useModernFlagsField) {
                arg->flags |= FSCRYPT_ADD_KEY_FLAG_HW_WRAPPED;
            } else {
                arg->__flags |= __FSCRYPT_ADD_KEY_FLAG_HW_WRAPPED;
            }
        }
        arg->raw_size = static_cast<__u32>(keyToInstall.size());
        memcpy(arg->raw, keyToInstall.data(), keyToInstall.size());

        unique_fd fd(open(mountPoint.c_str(), O_RDONLY | O_DIRECTORY | O_CLOEXEC));
        if (!fd.ok()) {
            PLOG(ERROR) << "Failed to open " << mountPoint << " to install fscrypt key";
            return false;
        }
        if (ioctl(fd.get(), FS_IOC_ADD_ENCRYPTION_KEY, arg) != 0) {
            return false;
        }
        outInstalled->spec = arg->key_spec;
        return true;
    };

    if (tryIoctl(/*useModernFlagsField=*/false)) {
        return true;
    }
    if (useHwWrapped && errno == EINVAL && tryIoctl(/*useModernFlagsField=*/true)) {
        return true;
    }
    PLOG(ERROR) << "FS_IOC_ADD_ENCRYPTION_KEY failed on " << mountPoint;
    return false;
}

std::vector<std::string> GetCeKeyPathsNewestFirst(const std::string& ceDir) {
    std::vector<std::string> paths;
    for (const auto& name : ListDirNames(ceDir)) {
        if (name.empty() || name[0] != 'c') continue;
        std::string full = ceDir + "/" + name;
        if (IsDirectory(full)) {
            paths.push_back(std::move(full));
        }
    }
    std::sort(paths.begin(), paths.end());
    std::reverse(paths.begin(), paths.end());
    return paths;
}

bool TryRetrieveCeKeyFromPaths(const std::vector<std::string>& cePaths,
                               const SecureBytes& authSecret, SecureBytes* outKey) {
    for (const auto& path : cePaths) {
        if (RetrieveVoldKey(path, authSecret, outKey)) {
            return true;
        }
    }
    return false;
}

struct ParsedPasswordData {
    int32_t credentialType = 0;
    uint8_t scryptLogN = 0;
    uint8_t scryptLogR = 0;
    uint8_t scryptLogP = 0;
    std::vector<uint8_t> salt;
};

bool ReadBe32(const uint8_t* data, size_t len, size_t* off, uint32_t* out) {
    if (*off + 4 > len) return false;
    *out = (static_cast<uint32_t>(data[*off]) << 24) |
           (static_cast<uint32_t>(data[*off + 1]) << 16) |
           (static_cast<uint32_t>(data[*off + 2]) << 8) |
           static_cast<uint32_t>(data[*off + 3]);
    *off += 4;
    return true;
}

bool ParsePasswordData(const std::string& bytes, ParsedPasswordData* out) {
    const auto* data = reinterpret_cast<const uint8_t*>(bytes.data());
    const size_t len = bytes.size();
    size_t off = 0;
    uint32_t rawCredType = 0;
    if (!ReadBe32(data, len, &off, &rawCredType)) return false;
    out->credentialType = static_cast<int16_t>(rawCredType & 0xFFFFu);
    if (off + 3 > len) return false;
    out->scryptLogN = data[off++];
    out->scryptLogR = data[off++];
    out->scryptLogP = data[off++];
    uint32_t saltLen = 0;
    if (!ReadBe32(data, len, &off, &saltLen)) return false;
    if (saltLen > 1024 || off + saltLen > len) return false;
    out->salt.assign(data + off, data + off + saltLen);
    return true;
}

bool ParseHexUint64(const std::string& hex, uint64_t* out) {
    if (hex.empty() || hex.size() > 16) return false;
    uint64_t val = 0;
    for (char c : hex) {
        val <<= 4;
        if (c >= '0' && c <= '9') {
            val |= static_cast<uint64_t>(c - '0');
        } else if (c >= 'a' && c <= 'f') {
            val |= static_cast<uint64_t>(10 + (c - 'a'));
        } else if (c >= 'A' && c <= 'F') {
            val |= static_cast<uint64_t>(10 + (c - 'A'));
        } else {
            return false;
        }
    }
    *out = val;
    return true;
}

// Attempts to derive the user's FBE CE auth secret from <mountPoint>/system_de/<userId>/spblob/
// using the given lockscreen password/PIN (or default empty credential when secret is empty).
bool TryUnlockCeViaSyntheticPassword(const std::string& mountPoint, int32_t userId,
                                     const std::string& secret,
                                     const std::vector<std::string>& cePaths,
                                     SecureBytes* outCeKey, bool* outSawWeaver) {
    *outSawWeaver = false;
    const std::string spDir = mountPoint + "/system_de/" + std::to_string(userId) + "/spblob";
    if (!IsDirectory(spDir)) return false;

    std::vector<std::string> protectorPrefixes;
    for (const auto& name : ListDirNames(spDir)) {
        if (!android::base::EndsWith(name, ".spblob")) continue;
        std::string prefix = name.substr(0, name.size() - 7);
        uint64_t protectorId = 0;
        if (!ParseHexUint64(prefix, &protectorId) || protectorId == 0) continue;
        protectorPrefixes.push_back(std::move(prefix));
    }

    for (const auto& prefix : protectorPrefixes) {
        if (PathExists(spDir + "/" + prefix + ".weaver")) {
            *outSawWeaver = true;
            continue;
        }

        const std::string secdisPath = spDir + "/" + prefix + ".secdis";
        const std::string pwdPath = spDir + "/" + prefix + ".pwd";
        const std::string spblobPath = spDir + "/" + prefix + ".spblob";

        std::string secdisBytes;
        std::string spblobBytes;
        if (!android::base::ReadFileToString(secdisPath, &secdisBytes) ||
            !android::base::ReadFileToString(spblobPath, &spblobBytes)) {
            WipeString(&secdisBytes);
            WipeString(&spblobBytes);
            continue;
        }
        if (spblobBytes.size() <= 2 + kGcmNonceBytes + kGcmMacBytes) {
            WipeString(&secdisBytes);
            WipeString(&spblobBytes);
            continue;
        }

        const uint8_t version = static_cast<uint8_t>(spblobBytes[0]);
        const uint8_t protectorType = static_cast<uint8_t>(spblobBytes[1]);
        if (protectorType != 0 || (version != 1 && version != 2 && version != 3)) {
            WipeString(&secdisBytes);
            WipeString(&spblobBytes);
            continue;
        }

        SecureBytes stretchedLskf(kStretchedLskfBytes);
        bool haveStretched = false;
        if (PathExists(pwdPath)) {
            std::string pwdBytes;
            ParsedPasswordData pwd;
            if (android::base::ReadFileToString(pwdPath, &pwdBytes) &&
                ParsePasswordData(pwdBytes, &pwd)) {
                if (pwd.scryptLogN <= 20 && pwd.scryptLogR <= 8 && pwd.scryptLogP <= 8) {
                    const uint64_t n = uint64_t{1} << pwd.scryptLogN;
                    const uint64_t r = uint64_t{1} << pwd.scryptLogR;
                    const uint64_t p = uint64_t{1} << pwd.scryptLogP;
                    const char* pwPtr = secret.empty() ? kSpDefaultPassword : secret.data();
                    const size_t pwLen =
                        secret.empty() ? std::strlen(kSpDefaultPassword) : secret.size();
                    if (EVP_PBE_scrypt(pwPtr, pwLen, pwd.salt.data(), pwd.salt.size(), n, r, p,
                                       /*max_mem=*/128u * 1024u * 1024u, stretchedLskf.data(),
                                       stretchedLskf.size()) == 1) {
                        haveStretched = true;
                    }
                }
            }
            WipeString(&pwdBytes);
        } else if (secret.empty()) {
            const size_t copyLen = std::min(std::strlen(kSpDefaultPassword), kStretchedLskfBytes);
            memcpy(stretchedLskf.data(), kSpDefaultPassword, copyLen);
            haveStretched = true;
        }

        if (!haveStretched) {
            WipeString(&secdisBytes);
            WipeString(&spblobBytes);
            continue;
        }

        SecureBytes secdisHash;
        HashWithPrefix(kSpPersonalizationSecdis, std::strlen(kSpPersonalizationSecdis),
                       reinterpret_cast<const uint8_t*>(secdisBytes.data()), secdisBytes.size(),
                       &secdisHash);
        WipeString(&secdisBytes);

        SecureBytes protectorSecret;
        protectorSecret.append(stretchedLskf.data(), stretchedLskf.size());
        protectorSecret.append(secdisHash.data(), secdisHash.size());

        const auto* content = reinterpret_cast<const uint8_t*>(spblobBytes.data() + 2);
        const size_t contentLen = spblobBytes.size() - 2;

        uint64_t protectorId = 0;
        ParseHexUint64(prefix, &protectorId);
        char aliasBuf[64];
        std::snprintf(aliasBuf, sizeof(aliasBuf), "%s%llx", kSpProtectorKeyPrefix,
                      static_cast<unsigned long long>(protectorId));
        const std::string alias(aliasBuf);

        auto tryDerivedFromSp = [&](const SecureBytes& spSecret) -> bool {
            if (spSecret.empty()) return false;
            SecureBytes fbeSecret;
            if (version == 3) {
                if (!Sp800DeriveWithContext(spSecret, kSpPersonalizationFbeKey,
                                            kSpPersonalizationContext, &fbeSecret)) {
                    return false;
                }
            } else {
                HashWithPrefix(kSpPersonalizationFbeKey, std::strlen(kSpPersonalizationFbeKey),
                               spSecret.data(), spSecret.size(), &fbeSecret);
            }
            return TryRetrieveCeKeyFromPaths(cePaths, fbeSecret, outCeKey);
        };

        bool unlocked = false;
        Keystore2Client keystore;
        if (version == 1) {
            SecureBytes intermediate;
            if (DecryptSpSoftwareLayer(protectorSecret, kSpPersonalizationAppId, content,
                                       contentLen, &intermediate)) {
                if (tryDerivedFromSp(intermediate)) {
                    unlocked = true;
                } else if (keystore) {
                    SecureBytes spSecret;
                    if (keystore.DecryptLocksettingsKey(alias, intermediate.data(),
                                                        intermediate.size(), &spSecret) &&
                        tryDerivedFromSp(spSecret)) {
                        unlocked = true;
                    }
                }
            }
        } else {
            // Standard v2/v3: outer Keystore2 layer, inner software AES-256-GCM layer.
            if (keystore) {
                SecureBytes intermediate;
                if (keystore.DecryptLocksettingsKey(alias, content, contentLen, &intermediate)) {
                    SecureBytes spSecret;
                    if (DecryptSpSoftwareLayer(protectorSecret, kSpPersonalizationAppId,
                                               intermediate.data(), intermediate.size(),
                                               &spSecret) &&
                        tryDerivedFromSp(spSecret)) {
                        unlocked = true;
                    }
                }
            }
            // Fallback: direct software-only SP blob without Keystore2 outer layer.
            if (!unlocked) {
                SecureBytes spSecret;
                if (DecryptSpSoftwareLayer(protectorSecret, kSpPersonalizationAppId, content,
                                           contentLen, &spSecret) &&
                    tryDerivedFromSp(spSecret)) {
                    unlocked = true;
                }
            }
        }

        WipeString(&spblobBytes);
        if (unlocked) return true;
    }

    return false;
}

// Verifies that <mountPoint>/media/<userId> exists, is readable, and if it has an fscrypt policy,
// that its encryption key is currently present in the kernel keyring for mountPoint.
bool VerifyMediaDirUnlocked(const std::string& mountPoint, int32_t userId, bool* outKeyMissing,
                            std::string* outError) {
    *outKeyMissing = false;
    const std::string mediaPath = mountPoint + "/media/" + std::to_string(userId);
    struct stat st {};
    if (lstat(mediaPath.c_str(), &st) != 0) {
        if (errno == ENOKEY) {
            *outKeyMissing = true;
        }
        *outError = "DSU media directory unavailable: " + std::string(strerror(errno));
        return false;
    }
    if (!S_ISDIR(st.st_mode)) {
        *outError = "DSU media path is not a directory";
        return false;
    }

    unique_fd mediaFd(open(mediaPath.c_str(), O_RDONLY | O_DIRECTORY | O_CLOEXEC));
    if (!mediaFd.ok()) {
        if (errno == ENOKEY) *outKeyMissing = true;
        *outError = "cannot open DSU media directory: " + std::string(strerror(errno));
        return false;
    }

    struct fscrypt_get_policy_ex_arg polArg {};
    polArg.policy_size = sizeof(polArg.policy);
    if (ioctl(mediaFd.get(), FS_IOC_GET_ENCRYPTION_POLICY_EX, &polArg) == 0) {
        struct fscrypt_get_key_status_arg statusArg {};
        if (polArg.policy.version == FSCRYPT_POLICY_V2) {
            statusArg.key_spec.type = FSCRYPT_KEY_SPEC_TYPE_IDENTIFIER;
            memcpy(statusArg.key_spec.u.identifier, polArg.policy.v2.master_key_identifier,
                   FSCRYPT_KEY_IDENTIFIER_SIZE);
        } else if (polArg.policy.version == FSCRYPT_POLICY_V1) {
            statusArg.key_spec.type = FSCRYPT_KEY_SPEC_TYPE_DESCRIPTOR;
            memcpy(statusArg.key_spec.u.descriptor, polArg.policy.v1.master_key_descriptor,
                   FSCRYPT_KEY_DESCRIPTOR_SIZE);
        }

        if (statusArg.key_spec.type != 0) {
            unique_fd mntFd(open(mountPoint.c_str(), O_RDONLY | O_DIRECTORY | O_CLOEXEC));
            if (!mntFd.ok() ||
                ioctl(mntFd.get(), FS_IOC_GET_ENCRYPTION_KEY_STATUS, &statusArg) != 0 ||
                statusArg.status != FSCRYPT_KEY_STATUS_PRESENT) {
                *outKeyMissing = true;
                *outError = "DSU media directory encryption key is not unlocked";
                return false;
            }
        }
    } else if (errno != ENODATA && errno != ENOTTY && errno != EOPNOTSUPP) {
        if (errno == ENOKEY) *outKeyMissing = true;
        *outError =
            "failed to inspect DSU media encryption policy: " + std::string(strerror(errno));
        return false;
    }

    DIR* dir = opendir(mediaPath.c_str());
    if (!dir) {
        if (errno == ENOKEY) *outKeyMissing = true;
        *outError = "failed to read DSU media directory: " + std::string(strerror(errno));
        return false;
    }
    errno = 0;
    while (readdir(dir) != nullptr) {
        // Verify directory listing succeeds without ENOKEY/EIO.
    }
    const int readErr = errno;
    closedir(dir);
    if (readErr != 0) {
        if (readErr == ENOKEY) *outKeyMissing = true;
        *outError =
            "failed while enumerating DSU media directory: " + std::string(strerror(readErr));
        return false;
    }
    return true;
}

}  // namespace

bool SetupDsuMetadataCrypt(const std::string& slot, const std::string& rawBlkDev,
                           DsuMetadataCryptResult* out, std::string* outError) {
    *out = {};
    const std::string metadataKeyDir = ResolveDsuMetadataKeyDir(slot);
    const std::string keyDir = metadataKeyDir + "/key";
    if (!IsRegularFile(keyDir + "/encrypted_key")) {
        out->encrypted = false;
        out->cryptoBlkDev = rawBlkDev;
        return true;
    }

    const MetadataCryptoOptions opts = DetectMetadataCryptoOptions();
    SecureBytes emptyAuth;
    SecureBytes retrievedKey;
    if (!RetrieveVoldKey(keyDir, emptyAuth, &retrievedKey)) {
        *outError = "failed to unwrap DSU metadata encryption key via Keystore2";
        return false;
    }

    const bool useHwWrapped = opts.useHwWrappedKey;
    SecureBytes moduleKey;
    if (useHwWrapped) {
        Keystore2Client keystore;
        if (!keystore || !keystore.ExportWrappedStorageKey(retrievedKey, &moduleKey)) {
            *outError = "failed to export ephemeral wrapped metadata key via Keystore2";
            return false;
        }
    } else {
        moduleKey = retrievedKey;
    }

    const uint64_t bytes = avium::utils::GetBlockDeviceSize(rawBlkDev);
    const uint64_t nrSectors = (bytes / 512u) & ~uint64_t{7};
    if (nrSectors == 0) {
        *outError = "unable to determine DSU userdata_gsi block device size";
        return false;
    }

    std::string hexKey = BytesToLowerHex(moduleKey.data(), moduleKey.size());
    auto target = std::make_unique<DmTargetDefaultKey>(0, nrSectors, opts.cipher, hexKey,
                                                       rawBlkDev, 0);
    WipeString(&hexKey);
    if (opts.useLegacyOptionsFormat) target->SetUseLegacyOptionsFormat();
    if (opts.setDun) target->SetSetDun();
    if (useHwWrapped) target->SetWrappedKeyV0();

    DmTable table;
    if (!table.AddTarget(std::move(target))) {
        *outError = "invalid dm-default-key target configuration";
        return false;
    }

    const std::string dmName =
        "avium-blockd-" + SanitizeResourceName("dsu-" + slot + "-userdata-crypt");
    auto& dm = DeviceMapper::Instance();
    if (dm.GetState(dmName) != DmDeviceState::INVALID) {
        dm.DeleteDeviceIfExists(dmName, 2s);
    }

    std::string cryptoBlkDev;
    if (!dm.CreateDevice(dmName, table, &cryptoBlkDev, 5s)) {
        *outError = "failed to create dm-default-key device " + dmName;
        return false;
    }

    out->encrypted = true;
    out->dmName = dmName;
    out->cryptoBlkDev = cryptoBlkDev;
    out->useHwWrappedKey = useHwWrapped;
    return true;
}

void TeardownDsuMetadataCrypt(const std::string& dmName) {
    if (dmName.empty()) return;
    auto& dm = DeviceMapper::Instance();
    if (!dm.DeleteDeviceIfExists(dmName, 5s)) {
        LOG(WARNING) << "Synchronous delete of " << dmName << " failed; scheduling deferred delete";
        dm.DeleteDeviceIfExistsDeferred(dmName);
    }
}

bool HostDataUsesInlineCrypt() {
    std::string mounts;
    if (!android::base::ReadFileToString("/proc/mounts", &mounts)) return false;
    for (const auto& line : android::base::Split(mounts, "\n")) {
        std::istringstream iss(line);
        std::string dev, target, fsType, opts;
        if (!(iss >> dev >> target >> fsType >> opts)) continue;
        if (target != "/data") continue;
        for (const auto& opt : android::base::Split(opts, ",")) {
            if (opt == "inlinecrypt") return true;
        }
    }
    return false;
}

DsuFbeUnlockResult UnlockDsuFbeKeys(const std::string& mountPoint, int32_t userId,
                                    const std::string& secret, bool defaultHwWrappedKey) {
    DsuFbeUnlockResult result;

    const std::string sysDeKeyDir = mountPoint + "/unencrypted/key";
    const std::string userKeysDir = mountPoint + "/misc/vold/user_keys";
    const bool hasFbe = IsRegularFile(sysDeKeyDir + "/encrypted_key") || IsDirectory(userKeysDir);
    if (!hasFbe) {
        bool keyMissing = false;
        std::string verifyErr;
        if (!VerifyMediaDirUnlocked(mountPoint, userId, &keyMissing, &verifyErr)) {
            result.ceLocked = keyMissing;
            result.errorMessage = keyMissing ? "FBE_CE_LOCKED: " + verifyErr : verifyErr;
            return result;
        }
        result.unlocked = true;
        return result;
    }

    const FbeMountOptions fbeOpts = DetectFbeOptions(mountPoint, defaultHwWrappedKey);
    SecureBytes emptyAuth;

    // 1. Install system DE key (<mnt>/unencrypted/key) if present.
    if (IsRegularFile(sysDeKeyDir + "/encrypted_key")) {
        SecureBytes sysDeKey;
        if (RetrieveVoldKey(sysDeKeyDir, emptyAuth, &sysDeKey)) {
            InstalledFscryptKey installed;
            if (InstallSingleFscryptKey(mountPoint, fbeOpts, sysDeKey, &installed)) {
                result.installedKeys.push_back(installed);
            } else {
                LOG(WARNING) << "Failed to install DSU system DE fscrypt key";
            }
        } else {
            LOG(WARNING) << "Failed to unwrap DSU system DE key";
        }
    }

    // 2. Install user DE key (<mnt>/misc/vold/user_keys/de/<userId>) if present.
    // This decrypts <mnt>/system_de/<userId>/spblob/ for Synthetic Password derivation.
    const std::string userDeKeyDir = userKeysDir + "/de/" + std::to_string(userId);
    if (IsRegularFile(userDeKeyDir + "/encrypted_key")) {
        SecureBytes userDeKey;
        if (RetrieveVoldKey(userDeKeyDir, emptyAuth, &userDeKey)) {
            InstalledFscryptKey installed;
            if (InstallSingleFscryptKey(mountPoint, fbeOpts, userDeKey, &installed)) {
                result.installedKeys.push_back(installed);
            } else {
                LOG(WARNING) << "Failed to install DSU user DE fscrypt key for user " << userId;
            }
        } else {
            LOG(WARNING) << "Failed to unwrap DSU user DE key for user " << userId;
        }
    }

    // 3. Unlock & install user CE key (<mnt>/misc/vold/user_keys/ce/<userId>/current|cx*).
    const std::string ceRootDir = userKeysDir + "/ce/" + std::to_string(userId);
    const std::vector<std::string> cePaths =
        IsDirectory(ceRootDir) ? GetCeKeyPathsNewestFirst(ceRootDir) : std::vector<std::string>{};

    bool ceRetrieved = false;
    SecureBytes ceKey;

    if (!cePaths.empty()) {
        if (secret.empty()) {
            // Passwordless DSU path 1: Keystore2 emptyAuth (Domain::BLOB).
            if (TryRetrieveCeKeyFromPaths(cePaths, emptyAuth, &ceKey)) {
                ceRetrieved = true;
            }
            // Passwordless DSU path 2: Synthetic Password with default-password.
            if (!ceRetrieved) {
                ceRetrieved = TryUnlockCeViaSyntheticPassword(mountPoint, userId, "", cePaths,
                                                              &ceKey, &result.usesWeaver);
            }
        } else {
            // Non-empty secret path 1: Hex-decoded 32/64-byte synthetic/CE secret.
            if (secret.size() == 64 || secret.size() == 128) {
                SecureBytes hexDecoded;
                if (TryDecodeHex(secret, &hexDecoded) &&
                    TryRetrieveCeKeyFromPaths(cePaths, hexDecoded, &ceKey)) {
                    ceRetrieved = true;
                }
            }
            // Non-empty secret path 2: Raw secret bytes directly.
            if (!ceRetrieved) {
                SecureBytes rawSecret(secret.data(), secret.size());
                if (TryRetrieveCeKeyFromPaths(cePaths, rawSecret, &ceKey)) {
                    ceRetrieved = true;
                }
            }
            // Non-empty secret path 3: Synthetic Password derivation from lockscreen PIN/password.
            if (!ceRetrieved) {
                ceRetrieved = TryUnlockCeViaSyntheticPassword(mountPoint, userId, secret, cePaths,
                                                              &ceKey, &result.usesWeaver);
            }
            // Final fallback: in case user passed a secret for a passwordless DSU.
            if (!ceRetrieved && TryRetrieveCeKeyFromPaths(cePaths, emptyAuth, &ceKey)) {
                ceRetrieved = true;
            }
        }

        if (ceRetrieved) {
            InstalledFscryptKey installed;
            if (!InstallSingleFscryptKey(mountPoint, fbeOpts, ceKey, &installed)) {
                EvictDsuFbeKeys(mountPoint, result.installedKeys);
                result.installedKeys.clear();
                result.ceLocked = true;
                result.errorMessage = "FBE_CE_LOCKED: failed to install DSU CE fscrypt key";
                return result;
            }
            result.installedKeys.push_back(installed);
        }
    }

    // 4. Verify <mnt>/media/<userId> exists and its encryption key is unlocked.
    bool keyMissing = false;
    std::string verifyErr;
    if (!VerifyMediaDirUnlocked(mountPoint, userId, &keyMissing, &verifyErr)) {
        EvictDsuFbeKeys(mountPoint, result.installedKeys);
        result.installedKeys.clear();
        if (keyMissing || !ceRetrieved) {
            result.ceLocked = true;
            if (result.usesWeaver) {
                result.errorMessage =
                    "FBE_CE_LOCKED: DSU lockscreen uses hardware Weaver slot; please unlock or "
                    "provide synthetic secret";
            } else if (secret.empty()) {
                result.errorMessage =
                    "FBE_CE_LOCKED: DSU userdata CE key requires lockscreen password/PIN";
            } else {
                result.errorMessage =
                    "FBE_CE_LOCKED: invalid password/secret or Weaver-protected slot";
            }
        } else {
            result.errorMessage = verifyErr;
        }
        return result;
    }

    result.unlocked = true;
    return result;
}

void EvictDsuFbeKeys(const std::string& mountPoint,
                     const std::vector<InstalledFscryptKey>& keys) {
    if (mountPoint.empty() || keys.empty()) return;
    unique_fd fd(open(mountPoint.c_str(), O_RDONLY | O_DIRECTORY | O_CLOEXEC));
    if (!fd.ok()) return;
    for (const auto& k : keys) {
        struct fscrypt_remove_key_arg arg {};
        arg.key_spec = k.spec;
        if (ioctl(fd.get(), FS_IOC_REMOVE_ENCRYPTION_KEY, &arg) != 0 && errno != ENOKEY) {
            PLOG(WARNING) << "FS_IOC_REMOVE_ENCRYPTION_KEY failed on " << mountPoint;
        }
    }
}

std::string ComputeDsuExternalUuid(const std::string& slot, int32_t userId) {
    const std::string input = slot + ":" + std::to_string(userId);
    uint8_t digest[SHA256_DIGEST_LENGTH];
    SHA256(reinterpret_cast<const uint8_t*>(input.data()), input.size(), digest);
    char buf[16];
    std::snprintf(buf, sizeof(buf), "D500-%02X%02X", static_cast<unsigned>(digest[0]),
                  static_cast<unsigned>(digest[1]));
    return std::string(buf);
}

}  // namespace avium::blockd::utils
