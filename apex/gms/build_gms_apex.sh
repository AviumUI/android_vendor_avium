#!/usr/bin/env bash
#
# Copyright (C) 2026 The AviumUI Project
# SPDX-License-Identifier: Apache-2.0
#
# Host packager for installable Avium GMS APEX modules:
#   - org.avium.gms.core  (core GMS, Play Store, GSF, core configs & safe RROs)
#   - org.avium.gms.apps  (Google Dialer/Messages/Contacts/Photos/Calendar/Clock/Calculator + RROs)
#
# Packages prebuilt APKs, permissions/sysconfig/default-permissions XMLs, shared
# jars, and compiled RROs (flat overlay/<name>.apk layout) from vendor/pixel/gms
# into ext4 (default, universal) or EROFS APEX containers signed with out-of-tree
# keys from --key-dir / AVIUM_GMS_APEX_KEYS_DIR.
#
# Also supports --stub mode to generate official-key-signed empty v1 stub APEXes
# (org.avium.gms.core-stub.apex / org.avium.gms.apps-stub.apex) for third-party
# Vanilla ROM maintainers.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
DEFAULT_AOSP_TOP="${ANDROID_BUILD_TOP:-/data/aosp17}"

GMS_DIR="${DEFAULT_AOSP_TOP}/vendor/pixel/gms"
OUT_DIR="${PWD}/out_gms_apex"
VERSION_CODE=2
VERSION_CODE_SET=0
PACKAGE_TARGET="all"
TOOLS_DIR=""
ANDROID_JAR=""
FRAMEWORK_RES=""
FS_TYPE="ext4"
EROFS_COMPRESSOR="lz4hc,9"
STUB_MODE=0
DRY_RUN=0

KEY_DIR="${AVIUM_GMS_APEX_KEYS_DIR:-}"
KEY_PEM=""
KEY_PUB=""
CERT_PK8=""
CERT_X509=""
FILE_CONTEXTS="${SCRIPT_DIR}/file_contexts"
if [[ ! -f "${FILE_CONTEXTS}" && -f "${SCRIPT_DIR}/../apex/file_contexts" ]]; then
    FILE_CONTEXTS="$(cd "${SCRIPT_DIR}/../apex" && pwd)/file_contexts"
fi

usage() {
    cat <<USAGE
Usage: $(basename "$0") [OPTIONS]

Build installable GMS APEX packages (org.avium.gms.core / org.avium.gms.apps, default ext4 for universal kernel support).

Options:
  --gms-dir PATH           Path to vendor/pixel/gms (default: ${GMS_DIR})
  --out-dir PATH           Output directory for .apex and .sha256sum (default: ${OUT_DIR})
  --version-code N         APEX versionCode (default: 2 for full, 1 for --stub; full must be > 1 to update stub)
  --package TARGET         Which APEX to build: core | apps | all (default: ${PACKAGE_TARGET})
  --stub                   Build empty official-key-signed v1 stub APEXes (org.avium.gms.{core,apps}-stub.apex)
  --key-dir PATH           Out-of-tree dir containing org.avium.gms.{pem,avbpubkey,pk8,x509.pem}
                           (default: \$AVIUM_GMS_APEX_KEYS_DIR or <top>/vendor/avium-priv/keys/gms_apex)
  --key-pem PATH           Explicit path to AVB private key (.pem)
  --key-pub PATH           Explicit path to AVB public key (.avbpubkey)
  --cert-pk8 PATH          Explicit path to APK signing key (.pk8)
  --cert-x509 PATH         Explicit path to APK signing cert (.x509.pem)
  --file-contexts PATH     Path to APEX file_contexts (default: ${FILE_CONTEXTS})
  --tools-dir PATH         Host tool bin dir containing apexer/avbtool/mke2fs/e2fsdroid/aapt2
  --android-jar PATH       Path to public android.jar for apexer
  --framework-res PATH     Path to framework-res package-export.apk for RRO compilation
  --fs-type TYPE           APEX payload filesystem: ext4 (default, universal) | erofs
  --erofs-compressor SPEC  mkfs.erofs compressor spec when --fs-type erofs (default: ${EROFS_COMPRESSOR})
  --dry-run                Verify all inputs, keys, and tools without building .apex outputs
  --verify-inputs          Alias for --dry-run
  -h, --help               Show this help message
USAGE
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --gms-dir)
            GMS_DIR="$2"; shift 2 ;;
        --out-dir)
            OUT_DIR="$2"; shift 2 ;;
        --version-code)
            VERSION_CODE="$2"; VERSION_CODE_SET=1; shift 2 ;;
        --package)
            PACKAGE_TARGET="$2"; shift 2 ;;
        --stub)
            STUB_MODE=1; shift ;;
        --key-dir)
            KEY_DIR="$2"; shift 2 ;;
        --key-pem)
            KEY_PEM="$2"; shift 2 ;;
        --key-pub)
            KEY_PUB="$2"; shift 2 ;;
        --cert-pk8)
            CERT_PK8="$2"; shift 2 ;;
        --cert-x509)
            CERT_X509="$2"; shift 2 ;;
        --file-contexts)
            FILE_CONTEXTS="$2"; shift 2 ;;
        --tools-dir)
            TOOLS_DIR="$2"; shift 2 ;;
        --android-jar)
            ANDROID_JAR="$2"; shift 2 ;;
        --framework-res)
            FRAMEWORK_RES="$2"; shift 2 ;;
        --fs-type)
            FS_TYPE="$2"; shift 2 ;;
        --erofs-compressor)
            EROFS_COMPRESSOR="$2"; shift 2 ;;
        --dry-run|--verify-inputs)
            DRY_RUN=1; shift ;;
        -h|--help)
            usage; exit 0 ;;
        *)
            echo "ERROR: Unknown argument: $1" >&2
            usage >&2
            exit 1 ;;
    esac
done

if (( STUB_MODE == 1 && VERSION_CODE_SET == 0 )); then
    VERSION_CODE=1
fi

if ! [[ "${VERSION_CODE}" =~ ^[0-9]+$ ]] || (( VERSION_CODE < 1 )); then
    echo "ERROR: --version-code must be a positive integer (got: ${VERSION_CODE})" >&2
    exit 1
fi

die() {
    echo "ERROR: $*" >&2
    exit 1
}

case "${PACKAGE_TARGET}" in
    core|apps|all) ;;
    *)
        die "--package must be one of core, apps, all (got: ${PACKAGE_TARGET})" ;;
esac

case "${FS_TYPE}" in
    ext4|erofs) ;;
    *)
        die "Invalid --fs-type '${FS_TYPE}' (expected ext4 or erofs)" ;;
esac

# Infer AOSP top from --gms-dir when possible (e.g., <top>/vendor/pixel/gms)
AOSP_TOP="${DEFAULT_AOSP_TOP}"
if [[ -d "${GMS_DIR}/../../.." && -d "${GMS_DIR}/../../../prebuilts/sdk" ]]; then
    AOSP_TOP="$(cd "${GMS_DIR}/../../.." && pwd)"
fi

if [[ -z "${KEY_DIR}" ]]; then
    if [[ -d "${AOSP_TOP}/vendor/avium-priv/keys/gms_apex" ]]; then
        KEY_DIR="${AOSP_TOP}/vendor/avium-priv/keys/gms_apex"
    elif [[ -d "${SCRIPT_DIR}/../apex/keys" ]]; then
        KEY_DIR="$(cd "${SCRIPT_DIR}/../apex/keys" && pwd)"
    else
        KEY_DIR="${AOSP_TOP}/vendor/avium-priv/keys/gms_apex"
    fi
fi
: "${KEY_PEM:=${KEY_DIR}/org.avium.gms.pem}"
: "${KEY_PUB:=${KEY_DIR}/org.avium.gms.avbpubkey}"
: "${CERT_PK8:=${KEY_DIR}/org.avium.gms.pk8}"
: "${CERT_X509:=${KEY_DIR}/org.avium.gms.x509.pem}"
if [[ ! -f "${KEY_PUB}" && -f "${SCRIPT_DIR}/../apex/keys/org.avium.gms.avbpubkey" ]]; then
    KEY_PUB="$(cd "${SCRIPT_DIR}/../apex/keys" && pwd)/org.avium.gms.avbpubkey"
fi
if [[ ! -f "${CERT_X509}" && -f "${SCRIPT_DIR}/../apex/keys/org.avium.gms.x509.pem" ]]; then
    CERT_X509="$(cd "${SCRIPT_DIR}/../apex/keys" && pwd)/org.avium.gms.x509.pem"
fi

if [[ -z "${TOOLS_DIR}" ]]; then
    if [[ -n "${ANDROID_HOST_OUT:-}" && -d "${ANDROID_HOST_OUT}/bin" ]]; then
        TOOLS_DIR="${ANDROID_HOST_OUT}/bin"
    else
        TOOLS_DIR="${AOSP_TOP}/out/host/linux-x86/bin"
    fi
fi

if [[ -z "${ANDROID_JAR}" ]]; then
    for cand in \
        "${AOSP_TOP}/prebuilts/sdk/current/public/android.jar" \
        "${AOSP_TOP}/prebuilts/sdk/35/public/android.jar"; do
        if [[ -f "${cand}" ]]; then
            ANDROID_JAR="${cand}"
            break
        fi
    done
fi

if [[ -z "${FRAMEWORK_RES}" ]]; then
    for cand in \
        "${AOSP_TOP}/out/target/common/obj/APPS/framework-res_intermediates/package-export.apk" \
        "${ANDROID_JAR}"; do
        if [[ -n "${cand}" && -f "${cand}" ]]; then
            FRAMEWORK_RES="${cand}"
            break
        fi
    done
fi

FAILURES=0
TMP_WORK_DIRS=()

cleanup_work_dirs() {
    local d
    for d in "${TMP_WORK_DIRS[@]:-}"; do
        if [[ -n "${d}" && -d "${d}" ]]; then
            rm -rf "${d}"
        fi
    done
}
trap cleanup_work_dirs EXIT

log() {
    echo "[build_gms_apex] $*"
}

fail_check() {
    echo "ERROR: $*" >&2
    FAILURES=$((FAILURES + 1))
}

require_file() {
    local path="$1"
    local label="$2"
    if [[ ! -f "${path}" ]]; then
        fail_check "Missing ${label}: ${path}"
        return 1
    fi
    return 0
}

require_dir() {
    local path="$1"
    local label="$2"
    if [[ ! -d "${path}" ]]; then
        fail_check "Missing ${label}: ${path}"
        return 1
    fi
    return 0
}

merge_split_gms_parts() {
    local root="$1"
    [[ -d "${root}" ]] || return 0
    local p0 target part
    while IFS= read -r -d '' p0; do
        target="${p0%.00.part}"
        local needs_merge=0
        if [[ ! -f "${target}" ]]; then
            needs_merge=1
        else
            for part in "${target}".*.part; do
                [[ -e "${part}" ]] || continue
                if [[ "${part}" -nt "${target}" ]]; then
                    needs_merge=1
                    break
                fi
            done
        fi
        if (( needs_merge == 1 )); then
            log "Merging split file: ${target}"
            local tmp="${target}.merge.$$"
            : > "${tmp}"
            for part in "${target}".*.part; do
                [[ -e "${part}" ]] || continue
                cat "${part}" >> "${tmp}"
            done
            mv -f "${tmp}" "${target}"
        fi
    done < <(find "${root}" -type f -name '*.00.part' -print0)
}

# Resolve a relative path or glob pattern under GMS_DIR into exactly one file.
# Writes result to caller variable via nameref ($2) so fail_check() runs in the
# main shell instead of losing FAILURES increments inside a $(...) subshell.
resolve_gms_file() {
    local pattern="$1"
    local -n _out_var="$2"
    _out_var=""
    local matches=()
    while IFS= read -r -d '' m; do
        matches+=("$m")
    done < <(compgen -G "${GMS_DIR}/${pattern}" | tr '\n' '\0' || true)

    if (( ${#matches[@]} == 0 )); then
        fail_check "Missing GMS file matching: ${GMS_DIR}/${pattern}"
        return 1
    elif (( ${#matches[@]} > 1 )); then
        fail_check "Ambiguous GMS file pattern (${#matches[@]} matches): ${GMS_DIR}/${pattern}"
        return 1
    fi
    _out_var="${matches[0]}"
    return 0
}

resolve_gms_rro_dir() {
    local rel="$1"
    local -n _out_var="$2"
    _out_var=""
    local full="${GMS_DIR}/${rel}"
    if [[ ! -d "${full}" ]]; then
        fail_check "Missing RRO directory: ${full}"
        return 1
    fi
    if [[ ! -f "${full}/AndroidManifest.xml" ]]; then
        fail_check "Missing AndroidManifest.xml in RRO: ${full}"
        return 1
    fi
    if [[ ! -d "${full}/res" ]]; then
        fail_check "Missing res/ directory in RRO: ${full}"
        return 1
    fi
    _out_var="${full}"
    return 0
}

check_keys_and_tools() {
    log "Checking signing keys, file_contexts, and host tools..."
    require_file "${KEY_PEM}" "AVB private key" || true
    require_file "${KEY_PUB}" "AVB public key" || true
    require_file "${CERT_PK8}" "APK signing PK8 key" || true
    require_file "${CERT_X509}" "APK signing X509 cert" || true
    require_file "${FILE_CONTEXTS}" "APEX file_contexts" || true
    if (( STUB_MODE == 0 )); then
        require_dir "${GMS_DIR}" "vendor/pixel/gms directory" || true
    fi

    local required_tools=(apexer avbtool conv_apex_manifest aapt2 sefcontext_compile)
    if [[ "${FS_TYPE}" == "erofs" ]]; then
        required_tools+=(mkfs.erofs)
    elif [[ "${FS_TYPE}" == "ext4" ]]; then
        required_tools+=(mke2fs e2fsdroid resize2fs)
    else
        die "Invalid --fs-type '${FS_TYPE}' (expected ext4 or erofs)"
    fi
    for t in "${required_tools[@]}"; do
        if [[ ! -x "${TOOLS_DIR}/${t}" ]]; then
            fail_check "Missing executable host tool: ${TOOLS_DIR}/${t}"
        fi
    done

    SIGNAPK_JAR=""
    for cand in         "${AOSP_TOP}/out/host/linux-x86/framework/signapk.jar"         "$(dirname "${TOOLS_DIR}")/framework/signapk.jar"; do
        if [[ -f "${cand}" ]]; then
            SIGNAPK_JAR="${cand}"
            break
        fi
    done

    JAVA_BIN="$(command -v java || true)"
    for cand in         "${AOSP_TOP}/prebuilts/jdk/jdk21/linux-x86/bin/java"         "${AOSP_TOP}/prebuilts/jdk/jdk25/linux-x86/bin/java"         "${AOSP_TOP}/prebuilts/jdk/jdk17/linux-x86/bin/java"; do
        if [[ -x "${cand}" ]]; then
            JAVA_BIN="${cand}"
            break
        fi
    done

    if [[ -z "${SIGNAPK_JAR}" && ! -x "${TOOLS_DIR}/apksigner" && ! -x "${TOOLS_DIR}/signapk" ]]; then
        fail_check "Missing signapk.jar, signapk, or apksigner in ${TOOLS_DIR}"
    fi

    if [[ -z "${ANDROID_JAR}" || ! -f "${ANDROID_JAR}" ]]; then
        fail_check "Missing android.jar (searched under ${AOSP_TOP}/prebuilts/sdk)"
    fi
    if (( STUB_MODE == 0 )) && [[ -z "${FRAMEWORK_RES}" || ! -f "${FRAMEWORK_RES}" ]]; then
        fail_check "Missing framework-res / android.jar for RRO compilation"
    fi
}

sign_apk_or_apex() {
    local input_file="$1"
    local output_file="$2"
    if [[ -x "${TOOLS_DIR}/apksigner" ]]; then
        "${TOOLS_DIR}/apksigner" sign \
            --key "${CERT_PK8}" \
            --cert "${CERT_X509}" \
            --v1-signing-enabled true \
            --v2-signing-enabled true \
            --v3-signing-enabled true \
            --v4-signing-enabled false \
            --out "${output_file}" \
            "${input_file}"
    else
        "${TOOLS_DIR}/signapk" "${CERT_X509}" "${CERT_PK8}" "${input_file}" "${output_file}"
    fi
}

# Sign outer APEX container matching AOSP Soong apex/builder.go:
# apex_payload.img MUST be stored uncompressed and 16384-byte aligned (divisible
# by both 4K UFS/F2FS inlinecrypt sectors and 16K page-size kernels), and the
# container file size must be 4096-byte aligned for LO_FLAGS_DIRECT_IO.
sign_apex_container() {
    local input_file="$1"
    local output_file="$2"
    local work_dir="$3"
    local host_lib64
    host_lib64="$(dirname "${TOOLS_DIR}")/lib64"

    if [[ -n "${SIGNAPK_JAR:-}" && -n "${JAVA_BIN:-}" ]]; then
        "${JAVA_BIN}" -Djava.library.path="${host_lib64}" -jar "${SIGNAPK_JAR}" \
            --disable-v1 --align-file-size \
            "${CERT_X509}" "${CERT_PK8}" "${input_file}" "${output_file}"
    elif [[ -x "${TOOLS_DIR}/signapk" ]]; then
        "${TOOLS_DIR}/signapk" --disable-v1 --align-file-size \
            "${CERT_X509}" "${CERT_PK8}" "${input_file}" "${output_file}"
    elif [[ -x "${TOOLS_DIR}/apksigner" && -x "${TOOLS_DIR}/zipalign" ]]; then
        local aligned_apex="${work_dir}/aligned.apex"
        "${TOOLS_DIR}/zipalign" -f 16384 "${input_file}" "${aligned_apex}"
        "${TOOLS_DIR}/apksigner" sign \
            --key "${CERT_PK8}" \
            --cert "${CERT_X509}" \
            --alignment-preserved \
            --v1-signing-enabled false \
            --v2-signing-enabled true \
            --v3-signing-enabled true \
            --v4-signing-enabled false \
            --out "${output_file}" \
            "${aligned_apex}"
    else
        die "Cannot produce 16K-aligned signed APEX: need signapk.jar, signapk, or zipalign+apksigner"
    fi
}

verify_apex_alignment() {
    local apex_file="$1"
    python3 - "${apex_file}" <<'PYEOF'
import os, struct, sys, zipfile

apex_path = sys.argv[1]
size = os.path.getsize(apex_path)
with zipfile.ZipFile(apex_path, "r") as zf:
    info = zf.getinfo("apex_payload.img")
    with open(apex_path, "rb") as f:
        f.seek(info.header_offset)
        header = f.read(30)
        sig, ver, flags, comp, mt, md, crc, csz, usz, nlen, elen = struct.unpack(
            "<IHHHHHIIIHH", header
        )
        assert sig == 0x04034B50, f"Invalid ZIP LFH signature: {sig:#x}"
        data_offset = info.header_offset + 30 + nlen + elen

if comp != 0:
    raise SystemExit(f"ERROR: {apex_path}: apex_payload.img must be STORED (comp=0), got {comp}")
if data_offset % 16384 != 0:
    raise SystemExit(
        f"ERROR: {apex_path}: apex_payload.img offset={data_offset} is not 16384-byte aligned "
        f"(mod 4096={data_offset % 4096}, mod 16384={data_offset % 16384})"
    )
print(
    f"  [OK] alignment verified: apex_payload.img offset={data_offset} "
    f"(mod4096=0, mod16384=0), file_size={size} (mod4096={size % 4096})"
)
PYEOF
}

verify_multiarch_apk_abis() {
    local apk="$1"
    local xmltree
    xmltree="$("${TOOLS_DIR}/aapt2" dump xmltree "${apk}" --file AndroidManifest.xml 2>/dev/null || true)"
    if grep -q 'multiArch.*=true' <<< "${xmltree}"; then
        local abis
        abis="$(unzip -l "${apk}" | grep -oE 'lib/[^/]+/' | sort -u || true)"
        if ! grep -qx 'lib/arm64-v8a/' <<< "${abis}" || ! grep -qx 'lib/armeabi-v7a/' <<< "${abis}"; then
            die "multiArch APK ${apk} is missing dual-ABI native libs (found: $(echo "${abis}" | tr '\n' ' ')); Android 15+/17 rejects 64-bit-only multiArch APKs on 64+32 devices."
        fi
    fi
}

compile_rro_apk() {
    local rro_src_dir="$1"
    local rro_name="$2"
    local out_apk="$3"
    local work_dir="$4"

    local rro_tmp="${work_dir}/rro_${rro_name}"
    mkdir -p "${rro_tmp}"

    local manifest_in="${rro_src_dir}/AndroidManifest.xml"
    local manifest_staged="${rro_tmp}/AndroidManifest.xml"
    # Match Soong's manifest_fixer for runtime_resource_overlay: ensure <application
    # android:hasCode="false" /> is present so Android 17 PackageParser accepts the RRO.
    python3 - "${manifest_in}" "${manifest_staged}" <<'PYEOF'
import re, sys
src, dst = sys.argv[1], sys.argv[2]
with open(src, "r", encoding="utf-8") as f:
    text = f.read()
if not re.search(r"<application\b", text):
    idx = text.rfind("</manifest>")
    if idx < 0:
        raise SystemExit(f"Invalid RRO manifest (missing </manifest>): {src}")
    text = text[:idx] + '    <application android:hasCode="false" />\n' + text[idx:]
with open(dst, "w", encoding="utf-8") as f:
    f.write(text)
PYEOF

    "${TOOLS_DIR}/aapt2" compile \
        --dir "${rro_src_dir}/res" \
        -o "${rro_tmp}/res.zip"

    "${TOOLS_DIR}/aapt2" link \
        --manifest "${manifest_staged}" \
        -I "${FRAMEWORK_RES}" \
        -o "${rro_tmp}/${rro_name}.unsigned.apk" \
        "${rro_tmp}/res.zip" \
        --min-sdk-version 35 \
        --target-sdk-version 35 \
        --auto-add-overlay \
        --warn-manifest-validation

    local rro_xmltree
    rro_xmltree="$("${TOOLS_DIR}/aapt2" dump xmltree "${rro_tmp}/${rro_name}.unsigned.apk" --file AndroidManifest.xml)"
    if ! grep -q 'E: application' <<< "${rro_xmltree}"; then
        die "Compiled RRO ${rro_name} is missing <application> element in AndroidManifest.xml"
    fi

    mkdir -p "$(dirname "${out_apk}")"
    sign_apk_or_apex "${rro_tmp}/${rro_name}.unsigned.apk" "${out_apk}"
}

generate_canned_fs_config() {
    local staging_dir="$1"
    local cfg_out="$2"

    {
        echo "/ 1000 1000 0755"
        echo "/apex_manifest.pb 1000 1000 0644"
        (
            cd "${staging_dir}"
            find . -mindepth 1 -type d | LC_ALL=C sort | while IFS= read -r d; do
                printf '/%s 0 2000 0755\n' "${d#./}"
            done
            find . -mindepth 1 -type f | LC_ALL=C sort | while IFS= read -r f; do
                printf '/%s 1000 1000 0644\n' "${f#./}"
            done
        )
    } > "${cfg_out}"
}

# ==============================================================================
# Package definitions (verified against vendor/pixel/gms)
# Format for APK arrays:  "<staged_app_dir>|<relative_pattern_under_GMS_DIR>"
# ==============================================================================

CORE_PRIV_APPS=(
    "PrebuiltGmsCoreVic|common/proprietary/product/priv-app/PrebuiltGmsCoreVic/PrebuiltGmsCoreVic.apk"
    "Phonesky|common/proprietary/product/priv-app/Phonesky/Phonesky.apk"
    "GoogleServicesFramework|common/proprietary/system_ext/priv-app/GoogleServicesFramework/GoogleServicesFramework.apk"
    "GoogleExtServices|common/proprietary/system/priv-app/GoogleExtServices/GoogleExtServices.apk"
    "ConfigUpdater|common/proprietary/product/priv-app/ConfigUpdater/ConfigUpdater.apk"
    "PartnerSetupPrebuilt|common/proprietary/product/priv-app/PartnerSetupPrebuilt/PartnerSetupPrebuilt.apk"
    "GoogleRestorePrebuilt|common/proprietary/product/priv-app/GoogleRestorePrebuilt*/GoogleRestorePrebuilt*.apk"
    "AndroidPlatformServices|common/proprietary/product/priv-app/PrebuiltGmsCore/m/independent/AndroidPlatformServices/AndroidPlatformServices.apk"
    "TurboPrebuilt|common/proprietary/product/priv-app/TurboPrebuilt/TurboPrebuilt.apk"
    "TurboAdapter|common/proprietary/system_ext/priv-app/TurboAdapter/TurboAdapter.apk"
    "WellbeingPrebuilt|common/proprietary/product/priv-app/WellbeingPrebuilt/WellbeingPrebuilt.apk"
    "SettingsIntelligenceGooglePrebuilt|common/proprietary/product/priv-app/SettingsIntelligenceGooglePrebuilt/SettingsIntelligenceGooglePrebuilt.apk"
    "DocumentsUIGoogle|common/proprietary/system/priv-app/DocumentsUIGoogle/DocumentsUIGoogle.apk"
)

CORE_APPS=(
    "GoogleExtShared|common/proprietary/system/app/GoogleExtShared/GoogleExtShared.apk"
    "ModuleMetadataGoogle|common/proprietary/product/app/ModuleMetadataGoogle/ModuleMetadataGoogle.apk"
    "Flipendo|common/proprietary/system_ext/app/Flipendo/Flipendo.apk"
)

CORE_PERMISSIONS=(
    "common/proprietary/product/etc/permissions/privapp-permissions-google-p.xml"
    "common/proprietary/product/etc/permissions/privapp_allowlist_com.google.android.gmssystem.xml"
    "common/proprietary/product/etc/permissions/split-permissions-google.xml"
    "common/proprietary/system/etc/permissions/privapp-permissions-google.xml"
    "common/proprietary/system/etc/permissions/privapp_allowlist_com.google.android.ext.services.xml"
    "common/proprietary/system_ext/etc/permissions/privapp-permissions-google-se.xml"
)

CORE_SYSCONFIG=(
    "common/proprietary/product/etc/sysconfig/google.xml"
    "common/proprietary/product/etc/sysconfig/google_build.xml"
    "common/proprietary/product/etc/sysconfig/google-hiddenapi-package-whitelist.xml"
    "common/proprietary/product/etc/sysconfig/google-initial-package-stopped-states.xml"
    "common/proprietary/product/etc/sysconfig/google-install-constraints-package-allowlist.xml"
    "common/proprietary/product/etc/sysconfig/google-staged-installer-whitelist.xml"
    "common/proprietary/product/etc/sysconfig/nexus.xml"
    "common/proprietary/product/etc/sysconfig/preinstalled_packages_com.google.android.gmssystem.xml"
    "common/proprietary/product/etc/sysconfig/preinstalled-packages-merged-product.xml"
    "common/proprietary/product/etc/sysconfig/game_service.xml"
)

CORE_DEFAULT_PERMS=(
    "common/proprietary/product/etc/default-permissions/default-permissions.xml"
)

# Non-conflicting core RROs (explicitly excluding GoogleConfigOverlay_GMS,
# TelecomOverlay_GMS, and TeleServiceOverlay_GMS which override default
# dialer/SMS/contacts components and belong in org.avium.gms.apps).
CORE_RROS=(
    "ContactsProviderOverlay_GMS|common/proprietary/product/overlay/ContactsProviderOverlay_GMS"
    "framework-resOverlay_GMS|common/proprietary/product/overlay/framework-resOverlay_GMS"
    "PixelConfigOverlayCommon_GMS|common/proprietary/product/overlay/PixelConfigOverlayCommon_GMS"
    "PixelDocumentsUIGoogleOverlay_GMS|common/proprietary/product/overlay/PixelDocumentsUIGoogleOverlay_GMS"
    "SettingsOverlay_GMS|common/proprietary/product/overlay/SettingsOverlay_GMS"
    "SettingsProviderOverlay_GMS|common/proprietary/product/overlay/SettingsProviderOverlay_GMS"
    "GoogleSettingsOverlay|rro_overlay/GoogleSettingsOverlay"
)

APPS_PRIV_APPS=(
    "GoogleDialer|common/proprietary/product/priv-app/GoogleDialer/GoogleDialer.apk"
    "PrebuiltBugle|common/proprietary/product/priv-app/PrebuiltBugle/PrebuiltBugle.apk"
    "PrebuiltDeskClockGoogle|common/proprietary/product/priv-app/PrebuiltDeskClockGoogle*/PrebuiltDeskClockGoogle*.apk"
)

APPS_APPS=(
    "GoogleContacts|common/proprietary/product/app/GoogleContacts/GoogleContacts.apk"
    "Photos|common/proprietary/product/app/Photos/Photos.apk"
    "CalendarGooglePrebuilt|common/proprietary/product/app/CalendarGooglePrebuilt/CalendarGooglePrebuilt.apk"
    "CalculatorGooglePrebuilt|common/proprietary/product/app/CalculatorGooglePrebuilt*/CalculatorGooglePrebuilt*.apk"
)

APPS_FRAMEWORK=(
    "common/proprietary/product/framework/com.google.android.dialer.support.jar"
)

APPS_PERMISSIONS=(
    "common/proprietary/product/etc/permissions/com.google.android.dialer.support.xml"
)

APPS_RROS=(
    "GoogleConfigOverlay_GMS|common/proprietary/product/overlay/GoogleConfigOverlay_GMS"
    "TelecomOverlay_GMS|common/proprietary/product/overlay/TelecomOverlay_GMS"
    "TeleServiceOverlay_GMS|common/proprietary/product/overlay/TeleServiceOverlay_GMS"
)

pack_and_sign_apex() {
    local apex_name="$1"
    local out_filename="$2"
    local staging_dir="$3"
    local work_dir="$4"

    # Create manifest json + protobuf
    local manifest_json="${work_dir}/apex_manifest.json"
    local manifest_pb="${work_dir}/apex_manifest.pb"
    cat > "${manifest_json}" <<MANIFEST
{
    "name": "${apex_name}",
    "version": ${VERSION_CODE}
}
MANIFEST
    "${TOOLS_DIR}/conv_apex_manifest" proto "${manifest_json}" -o "${manifest_pb}"

    # Create canned_fs_config
    local canned_cfg="${work_dir}/canned_fs_config"
    generate_canned_fs_config "${staging_dir}" "${canned_cfg}"

    # Build unsigned APEX with apexer (ext4 default for universal kernel support)
    local unsigned_apex="${work_dir}/${out_filename}.unsigned"
    local fs_args=(--payload_fs_type "${FS_TYPE}")
    if [[ "${FS_TYPE}" == "erofs" ]]; then
        fs_args+=(--erofs_compressor "${EROFS_COMPRESSOR}")
        log "Running apexer (erofs ${EROFS_COMPRESSOR}) for ${out_filename}..."
    else
        log "Running apexer (ext4) for ${out_filename}..."
    fi
    APEXER_TOOL_PATH="${TOOLS_DIR}" "${TOOLS_DIR}/apexer" \
        --force \
        --manifest "${manifest_pb}" \
        --file_contexts "${FILE_CONTEXTS}" \
        --canned_fs_config "${canned_cfg}" \
        --payload_type image \
        "${fs_args[@]}" \
        --key "${KEY_PEM}" \
        --pubkey "${KEY_PUB}" \
        --android_jar_path "${ANDROID_JAR}" \
        --min_sdk_version 35 \
        --target_sdk_version 35 \
        --apexer_tool_path "${TOOLS_DIR}" \
        "${staging_dir}" \
        "${unsigned_apex}"

    # Align (16K payload boundary) and sign outer APEX container
    mkdir -p "${OUT_DIR}"
    local final_apex="${OUT_DIR}/${out_filename}"
    log "Signing and aligning ${final_apex}..."
    sign_apex_container "${unsigned_apex}" "${final_apex}" "${work_dir}"
    verify_apex_alignment "${final_apex}"

    (
        cd "${OUT_DIR}"
        sha256sum "${out_filename}" > "${out_filename}.sha256sum"
    )
    local out_size
    out_size="$(stat -c '%s' "${final_apex}")"
    log "Built ${final_apex} (${out_size} bytes)"
    log "SHA-256: $(cat "${OUT_DIR}/${out_filename}.sha256sum")"
}

build_stub_apex() {
    local pkg_key="$1" # core or apps
    local apex_name="org.avium.gms.${pkg_key}"
    local out_filename="${apex_name}-stub.apex"

    log "=== ${apex_name} STUB (versionCode=${VERSION_CODE}) ==="

    if (( DRY_RUN == 1 )); then
        printf '  [OK] stub %s (name=%s, version=%d, fs=%s)\n' \
            "${out_filename}" "${apex_name}" "${VERSION_CODE}" "${FS_TYPE}"
        return 0
    fi
    if (( FAILURES > 0 )); then
        return 1
    fi

    local work_dir
    work_dir="$(mktemp -d "${TMPDIR:-/tmp}/gms_apex_stub_${pkg_key}.XXXXXX")"
    TMP_WORK_DIRS+=("${work_dir}")
    local staging_dir="${work_dir}/payload"
    mkdir -p "${staging_dir}"

    pack_and_sign_apex "${apex_name}" "${out_filename}" "${staging_dir}" "${work_dir}"
    rm -rf "${work_dir}"
}

build_or_verify_apex() {
    local pkg_key="$1" # core or apps
    local apex_name="org.avium.gms.${pkg_key}"

    local -n priv_apps_ref
    local -n apps_ref
    local -n perms_ref
    local -n rros_ref
    local -a sysconfig_arr=()
    local -a defperms_arr=()
    local -a framework_arr=()

    if [[ "${pkg_key}" == "core" ]]; then
        priv_apps_ref=CORE_PRIV_APPS
        apps_ref=CORE_APPS
        perms_ref=CORE_PERMISSIONS
        rros_ref=CORE_RROS
        sysconfig_arr=("${CORE_SYSCONFIG[@]}")
        defperms_arr=("${CORE_DEFAULT_PERMS[@]}")
    else
        priv_apps_ref=APPS_PRIV_APPS
        apps_ref=APPS_APPS
        perms_ref=APPS_PERMISSIONS
        rros_ref=APPS_RROS
        framework_arr=("${APPS_FRAMEWORK[@]}")
    fi

    log "=== ${apex_name} (versionCode=${VERSION_CODE}) ==="

    local work_dir=""
    local staging_dir=""
    if (( DRY_RUN == 0 )); then
        work_dir="$(mktemp -d "${TMPDIR:-/tmp}/gms_apex_${pkg_key}.XXXXXX")"
        TMP_WORK_DIRS+=("${work_dir}")
        staging_dir="${work_dir}/payload"
        mkdir -p "${staging_dir}"
    fi

    local total_bytes=0
    local apk_count=0
    local xml_count=0
    local rro_count=0
    local jar_count=0

    # Stage priv-app APKs
    for entry in "${priv_apps_ref[@]}"; do
        local name="${entry%%|*}"
        local pattern="${entry#*|}"
        local src
        if resolve_gms_file "${pattern}" src; then
            local sz
            sz="$(stat -c '%s' "${src}")"
            total_bytes=$((total_bytes + sz))
            apk_count=$((apk_count + 1))
            verify_multiarch_apk_abis "${src}"
            if (( DRY_RUN == 1 )); then
                printf '  [OK] priv-app/%s/%s.apk <- %s (%d bytes)\n' "${name}" "${name}" "${src}" "${sz}"
            else
                mkdir -p "${staging_dir}/priv-app/${name}"
                cp -f "${src}" "${staging_dir}/priv-app/${name}/${name}.apk"
            fi
        fi
    done

    # Stage app APKs
    for entry in "${apps_ref[@]}"; do
        local name="${entry%%|*}"
        local pattern="${entry#*|}"
        local src
        if resolve_gms_file "${pattern}" src; then
            local sz
            sz="$(stat -c '%s' "${src}")"
            total_bytes=$((total_bytes + sz))
            apk_count=$((apk_count + 1))
            verify_multiarch_apk_abis "${src}"
            if (( DRY_RUN == 1 )); then
                printf '  [OK] app/%s/%s.apk <- %s (%d bytes)\n' "${name}" "${name}" "${src}" "${sz}"
            else
                mkdir -p "${staging_dir}/app/${name}"
                cp -f "${src}" "${staging_dir}/app/${name}/${name}.apk"
            fi
        fi
    done

    # Stage framework jars
    for rel in "${framework_arr[@]}"; do
        local src
        if resolve_gms_file "${rel}" src; then
            local bn
            bn="$(basename "${src}")"
            local sz
            sz="$(stat -c '%s' "${src}")"
            total_bytes=$((total_bytes + sz))
            jar_count=$((jar_count + 1))
            if (( DRY_RUN == 1 )); then
                printf '  [OK] framework/%s <- %s (%d bytes)\n' "${bn}" "${src}" "${sz}"
            else
                mkdir -p "${staging_dir}/framework"
                cp -f "${src}" "${staging_dir}/framework/${bn}"
            fi
        fi
    done

    # Stage etc/permissions XMLs
    for rel in "${perms_ref[@]}"; do
        local src
        if resolve_gms_file "${rel}" src; then
            local bn
            bn="$(basename "${src}")"
            xml_count=$((xml_count + 1))
            if (( DRY_RUN == 1 )); then
                printf '  [OK] etc/permissions/%s <- %s\n' "${bn}" "${src}"
            else
                mkdir -p "${staging_dir}/etc/permissions"
                if [[ "${bn}" == "com.google.android.dialer.support.xml" ]]; then
                    sed "s|/product/framework/com.google.android.dialer.support.jar|/apex/${apex_name}/framework/com.google.android.dialer.support.jar|g" \
                        "${src}" > "${staging_dir}/etc/permissions/${bn}"
                else
                    cp -f "${src}" "${staging_dir}/etc/permissions/${bn}"
                fi
            fi
        fi
    done

    # Stage etc/sysconfig XMLs
    for rel in "${sysconfig_arr[@]}"; do
        local src
        if resolve_gms_file "${rel}" src; then
            local bn
            bn="$(basename "${src}")"
            xml_count=$((xml_count + 1))
            if (( DRY_RUN == 1 )); then
                printf '  [OK] etc/sysconfig/%s <- %s\n' "${bn}" "${src}"
            else
                mkdir -p "${staging_dir}/etc/sysconfig"
                cp -f "${src}" "${staging_dir}/etc/sysconfig/${bn}"
            fi
        fi
    done

    # Stage etc/default-permissions XMLs
    for rel in "${defperms_arr[@]}"; do
        local src
        if resolve_gms_file "${rel}" src; then
            local bn
            bn="$(basename "${src}")"
            xml_count=$((xml_count + 1))
            if (( DRY_RUN == 1 )); then
                printf '  [OK] etc/default-permissions/%s <- %s\n' "${bn}" "${src}"
            else
                mkdir -p "${staging_dir}/etc/default-permissions"
                cp -f "${src}" "${staging_dir}/etc/default-permissions/${bn}"
            fi
        fi
    done

    # Stage / compile RROs using flat overlay/<name>.apk layout
    # (AOSP fd_utils.cpp requires overlay APKs to have /overlay as direct parent dir)
    for entry in "${rros_ref[@]}"; do
        local rro_name="${entry%%|*}"
        local rel="${entry#*|}"
        local src_dir
        if resolve_gms_rro_dir "${rel}" src_dir; then
            rro_count=$((rro_count + 1))
            if (( DRY_RUN == 1 )); then
                printf '  [OK] overlay/%s.apk <- RRO source %s\n' "${rro_name}" "${src_dir}"
            else
                log "Compiling RRO ${rro_name}..."
                mkdir -p "${staging_dir}/overlay"
                compile_rro_apk "${src_dir}" "${rro_name}" \
                    "${staging_dir}/overlay/${rro_name}.apk" \
                    "${work_dir}"
            fi
        fi
    done

    local total_mb
    total_mb="$(awk -v b="${total_bytes}" 'BEGIN { printf "%.2f", b / 1048576.0 }')"
    log "Summary for ${apex_name}: ${apk_count} APKs, ${jar_count} JARs, ${xml_count} XMLs, ${rro_count} RROs (raw APK/JAR payload ~${total_mb} MiB)"

    if (( DRY_RUN == 1 )); then
        return 0
    fi
    if (( FAILURES > 0 )); then
        return 1
    fi

    # Post-staging validation: assert NO nested overlay/*/*.apk exists
    if [[ -d "${staging_dir}/overlay" ]]; then
        local nested_rro
        nested_rro="$(find "${staging_dir}/overlay" -mindepth 2 -type f -name '*.apk' -print -quit)"
        if [[ -n "${nested_rro}" ]]; then
            die "Post-staging validation failed: nested RRO APK found (${nested_rro}); all RROs must be flat under overlay/*.apk"
        fi
        local flat_rro_count
        flat_rro_count="$(find "${staging_dir}/overlay" -mindepth 1 -maxdepth 1 -type f -name '*.apk' | wc -l)"
        if (( flat_rro_count != rro_count )); then
            die "Post-staging validation failed: expected ${rro_count} flat RRO APK(s) under overlay/, found ${flat_rro_count}"
        fi
    fi

    pack_and_sign_apex "${apex_name}" "${apex_name}.apex" "${staging_dir}" "${work_dir}"
    rm -rf "${work_dir}"
}

main() {
    if (( STUB_MODE == 0 )); then
        merge_split_gms_parts "${GMS_DIR}"
    fi
    check_keys_and_tools

    if (( STUB_MODE == 1 )); then
        if [[ "${PACKAGE_TARGET}" == "core" || "${PACKAGE_TARGET}" == "all" ]]; then
            build_stub_apex "core"
        fi
        if [[ "${PACKAGE_TARGET}" == "apps" || "${PACKAGE_TARGET}" == "all" ]]; then
            build_stub_apex "apps"
        fi
    else
        if [[ "${PACKAGE_TARGET}" == "core" || "${PACKAGE_TARGET}" == "all" ]]; then
            build_or_verify_apex "core"
        fi
        if [[ "${PACKAGE_TARGET}" == "apps" || "${PACKAGE_TARGET}" == "all" ]]; then
            build_or_verify_apex "apps"
        fi
    fi

    if (( FAILURES > 0 )); then
        echo "ERROR: ${FAILURES} verification failure(s) encountered." >&2
        exit 1
    fi

    if (( DRY_RUN == 1 )); then
        log "DRY-RUN PASSED: All inputs, keys, and host tools verified cleanly!"
    else
        log "DONE: All requested APEX packages built under ${OUT_DIR}"
    fi
}

main "$@"
