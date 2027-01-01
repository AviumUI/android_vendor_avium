# 
# Copyright (C) 2025-2026 The AviumUI Project
# 
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
# 
#      http://www.apache.org/licenses/LICENSE-2.0
# 
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
#

TOP=$(gettop)

if [ -n "$ANDROID_BUILD_TOP" ] && [ -x "${ANDROID_BUILD_TOP}/vendor/avium/tools/get_clang_version.py" ]; then
    CLANG_VERSION=$("${ANDROID_BUILD_TOP}/vendor/avium/tools/get_clang_version.py")
    export LLVM_AOSP_PREBUILTS_VERSION="${CLANG_VERSION}"
fi

if [ -n "$ANDROID_BUILD_TOP" ] && [ -f "${ANDROID_BUILD_TOP}/build/soong/rust/config/global.go" ]; then
    RUST_VERSION=$(grep 'RustDefaultVersion =' "${ANDROID_BUILD_TOP}/build/soong/rust/config/global.go" | awk '{print $3}' | awk -F '"' '{print $2}')
    export RUST_AOSP_PREBUILTS_VERSION="${RUST_VERSION}"
fi

# Full-build performance defaults (zero missing-dependency risk, preserves ABI checks)
export SOONG_NINJA="${SOONG_NINJA:-n2}"
export SOONG_SISO_RACING="${SOONG_SISO_RACING:-false}"
export SOONG_CIPD_AUTH_CONFIG="${SOONG_CIPD_AUTH_CONFIG:-disable}"
export SOONG_INCREMENTAL_ANALYSIS="${SOONG_INCREMENTAL_ANALYSIS:-false}"
export DISABLE_STUB_VALIDATION="${DISABLE_STUB_VALIDATION:-true}"
export USE_DEX2OAT_DEBUG="${USE_DEX2OAT_DEBUG:-false}"
export USE_THINLTO_CACHE="${USE_THINLTO_CACHE:-true}"
export THINLTO_USE_MLGO="${THINLTO_USE_MLGO:-false}"
export SOONG_RUSTC_PARALLEL_CODEGEN="${SOONG_RUSTC_PARALLEL_CODEGEN:-true}"
export SOONG_AUTO_PARTIAL_ANALYSIS="${SOONG_AUTO_PARTIAL_ANALYSIS:-true}"

# Colors
RED="\033[0;31m"
GREEN="\033[0;32m"
YELLOW="\033[0;33m"
BLUE="\033[0;34m"
RESET="\033[0m"

function get_gms() {
    if [ -z "$TOP" ]; then
        echo "Couldn't locate the top of the tree.  Try setting TOP."
        return 1
    fi

    local cli_mode=0
    local cli_update_local_manifests=0
    local cli_run_sync=0
    local arg=""

    for arg in "$@"; do
        if [ "$arg" = "--cli" ]; then
            cli_mode=1
            break
        fi
    done

    if [ "$cli_mode" -eq 1 ]; then
        for arg in "$@"; do
            case "$arg" in
                --cli)
                    ;;
                --update-local-manifests)
                    cli_update_local_manifests=1
                    ;;
                --run-sync)
                    cli_run_sync=1
                    ;;
                *)
                    echo -e "${RED}error:${RESET} unknown get_gms argument: $arg"
                    echo "Usage: avium get_gms [--cli [--update-local-manifests] [--run-sync]]"
                    return 1
                    ;;
            esac
        done
    fi

    local SRC_XML="$TOP/vendor/avium/manifest_snippets/pixel.xml"
    local DST_DIR="$TOP/.repo/local_manifests"
    local DST_XML="$DST_DIR/pixel.xml"

    if [ ! -f "$SRC_XML" ]; then
        echo -e "${RED}error:${RESET} source manifest not found:"
        echo "  $SRC_XML"
        return 1
    fi

    mkdir -p "$DST_DIR"

    local force_sync=0

    if [ -f "$DST_XML" ]; then
        if diff -q "$SRC_XML" "$DST_XML" >/dev/null; then
            echo -e "${GREEN}pixel.xml already up to date.${RESET}"
        else
            echo -e "${YELLOW}Local manifest differs from source:${RESET}"
            echo "  $DST_XML"
            echo
            force_sync=1

            if [ "$cli_mode" -eq 1 ]; then
                if [ "$cli_update_local_manifests" -eq 1 ]; then
                    answer="y"
                else
                    answer="n"
                fi
            elif [ -t 0 ]; then
                echo -ne "${YELLOW}Overwrite with new pixel.xml? [y/N] ${RESET}"
                IFS= read -r answer
            else
                answer="n"
            fi

            case "$answer" in
                y|Y)
                    cp "$SRC_XML" "$DST_XML"
                    echo -e "${GREEN}pixel.xml updated.${RESET}"
                    ;;
                *)
                    echo -e "${BLUE}Keeping existing pixel.xml.${RESET}"
                    ;;
            esac
        fi
    else
        cp "$SRC_XML" "$DST_XML"
        echo -e "${GREEN}pixel.xml installed into local_manifests.${RESET}"
    fi

    echo

    if [ "$cli_mode" -eq 1 ]; then
        if [ "$cli_run_sync" -eq 1 ]; then
            sync_answer="y"
        else
            sync_answer="n"
        fi
    elif [ -t 0 ]; then
        echo -ne "${YELLOW}Sync GMS repositories now? [y/N] ${RESET}"
        IFS= read -r sync_answer
    else
        sync_answer="n"
    fi

    case "$sync_answer" in
        y|Y)
            echo
            echo -e "${BLUE}Executing repo sync command...${RESET}"
            echo

            repo sync \
                vendor/pixel/clocks \
                vendor/pixel/sounds \
                vendor/pixel/gms \
                -c -j5 \
                $( [ "$force_sync" -eq 1 ] && echo "--force-sync" )

            local sync_ret=$?

            echo
            if [ $sync_ret -eq 0 ]; then
                echo -e "${GREEN}repo sync finished.${RESET}"
		echo -e "${BLUE}Merging file parts...${RESET}"
		merge_files
            else
                echo -e "${RED}repo sync failed (exit code $sync_ret).${RESET}"
                return $sync_ret
            fi
            ;;
        *)
            echo -e "${BLUE}repo sync skipped.${RESET}"
            echo -e "${BLUE}You can run 'avium get_gms' to download GMS.${RESET}"
            ;;
    esac
}


function get_gms_apex() {
    local T="$(gettop)"
    if [ -z "$T" ]; then
        echo "Couldn't locate the top of the tree. Try setting TOP."
        return 1
    fi

    local out_dir="$T/vendor/pixel/gms_apex"
    local manifest_url="https://github.com/AviumUI/avium_gms_apex/releases/latest/download/manifest.json"
    local pubkey_url="https://raw.githubusercontent.com/AviumUI/avium_gms_apex/main/apex/keys/org.avium.gms.avbpubkey"
    local pubkey_url_explicit=0
    local mode="full"

    while [ $# -gt 0 ]; do
        case "$1" in
            --stubs)
                mode="stubs"; shift ;;
            --all)
                mode="all"; shift ;;
            --out-dir)
                out_dir="$2"; shift 2 ;;
            --manifest-url)
                manifest_url="$2"; shift 2 ;;
            --pubkey-url)
                pubkey_url="$2"; pubkey_url_explicit=1; shift 2 ;;
            -h|--help)
                echo "Usage: avium get_gms_apex [--stubs|--all] [--out-dir DIR] [--manifest-url URL] [--pubkey-url URL]"
                echo "  (default)  Downloads prebuilt full org.avium.gms.{core,apps}.apex (for WITH_GMS=true)."
                echo "  --stubs    Downloads official pre-signed v1 stubs org.avium.gms.{core,apps}-stub.apex (for Vanilla builds)."
                echo "  --all      Downloads both full GMS APEXes and official pre-signed v1 stubs."
                echo "Verifies SHA-256 checksums, fetches org.avium.gms.avbpubkey, and generates Android.bp."
                return 0 ;;
            *)
                echo -e "${RED}error:${RESET} unknown get_gms_apex argument: $1"
                return 1 ;;
        esac
    done

    mkdir -p "$out_dir"
    echo -e "${BLUE}Fetching GMS APEX manifest from ${manifest_url}...${RESET}"
    curl -fL --retry 3 "$manifest_url" -o "$out_dir/manifest.json" || return 1

    python3 - "$out_dir" "$mode" "$pubkey_url" "$pubkey_url_explicit" << 'PY_DL' || return 1
import hashlib, json, os, subprocess, sys, zipfile

out_dir, mode, pubkey_url, pubkey_url_explicit = sys.argv[1], sys.argv[2], sys.argv[3], sys.argv[4] == "1"
with open(os.path.join(out_dir, "manifest.json"), "r", encoding="utf-8") as f:
    m = json.load(f)

modules = m.get("modules", {})
for pkg in ("org.avium.gms.core", "org.avium.gms.apps"):
    if pkg not in modules:
        raise SystemExit(f"Missing module {pkg} in manifest.json")

release_base = modules["org.avium.gms.core"]["url"].rsplit("/", 1)[0]

def sha256_file(path):
    h = hashlib.sha256()
    with open(path, "rb") as fp:
        for chunk in iter(lambda: fp.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest().lower()

def fetch_verified(fname, url, expected_sha):
    dst = os.path.join(out_dir, fname)
    expected = expected_sha.lower()
    if os.path.isfile(dst) and sha256_file(dst) == expected:
        print(f"[OK] {fname} already up to date (sha256 verified)")
        return
    print(f"Downloading {fname} ({url})...")
    subprocess.check_call(["curl", "-fL", "--retry", "3", url, "-o", dst + ".tmp"])
    got = sha256_file(dst + ".tmp")
    if got != expected:
        os.remove(dst + ".tmp")
        raise SystemExit(f"SHA-256 mismatch for {fname}: expected {expected}, got {got}")
    os.replace(dst + ".tmp", dst)
    print(f"[OK] Verified {fname} ({got[:16]}...)")

if mode in ("full", "all"):
    for pkg in ("org.avium.gms.core", "org.avium.gms.apps"):
        info = modules[pkg]
        fetch_verified(info["fileName"], info["url"], info["sha256"])

if mode in ("stubs", "all"):
    for pkg in ("org.avium.gms.core", "org.avium.gms.apps"):
        fname = f"{pkg}-stub.apex"
        sha_url = f"{release_base}/{fname}.sha256sum"
        sha_txt = subprocess.check_output(["curl", "-fLsS", "--retry", "3", sha_url], text=True).strip()
        expected = sha_txt.split()[0]
        if len(expected) != 64:
            raise SystemExit(f"Invalid sha256sum content from {sha_url}: {sha_txt!r}")
        fetch_verified(fname, f"{release_base}/{fname}", expected)

pubkey_path = os.path.join(out_dir, "org.avium.gms.avbpubkey")
if not os.path.isfile(pubkey_path):
    cand_urls = [pubkey_url] if pubkey_url_explicit else [f"{release_base}/org.avium.gms.avbpubkey", pubkey_url]
    downloaded = False
    for u in cand_urls:
        print(f"Fetching org.avium.gms.avbpubkey ({u})...")
        if subprocess.call(["curl", "-fL", "--retry", "3", u, "-o", pubkey_path + ".tmp"]) == 0:
            os.replace(pubkey_path + ".tmp", pubkey_path)
            downloaded = True
            break
    if not downloaded:
        raise SystemExit("Failed to download org.avium.gms.avbpubkey")

pub_sha = sha256_file(pubkey_path)
check_files = []
if mode in ("full", "all"):
    check_files += ["org.avium.gms.core.apex", "org.avium.gms.apps.apex"]
if mode in ("stubs", "all"):
    check_files += ["org.avium.gms.core-stub.apex", "org.avium.gms.apps-stub.apex"]
for fname in check_files:
    with zipfile.ZipFile(os.path.join(out_dir, fname), "r") as zf:
        apex_pub_sha = hashlib.sha256(zf.read("apex_pubkey")).hexdigest().lower()
    if apex_pub_sha != pub_sha:
        raise SystemExit(
            f"AVB pubkey mismatch between org.avium.gms.avbpubkey ({pub_sha[:16]}...) "
            f"and {fname} ({apex_pub_sha[:16]}...)"
        )
print(f"[OK] Verified org.avium.gms.avbpubkey ({pub_sha[:16]}...) matches downloaded APEXes")

has_full = all(os.path.isfile(os.path.join(out_dir, f)) for f in ("org.avium.gms.core.apex", "org.avium.gms.apps.apex"))
has_stubs = all(os.path.isfile(os.path.join(out_dir, f)) for f in ("org.avium.gms.core-stub.apex", "org.avium.gms.apps-stub.apex"))

bp_lines = [
    "// Copyright (C) 2026 The AviumUI Project",
    "// SPDX-License-Identifier: Apache-2.0",
    "//",
    "// Prebuilt GMS APEX modules:",
    "//   - Full GMS APEX (prebuilt=true): WITH_GMS=true, WITH_GMS_LEGACY=false",
    "//   - Official pre-signed v1 stubs (prebuilt_stubs=true): Vanilla builds without private keys",
    "",
    "soong_config_module_type {",
    '    name: "avium_gms_prebuilt_apex",',
    '    module_type: "prebuilt_apex",',
    '    config_namespace: "avium_gms_apex",',
    "    bool_variables: [",
    '        "prebuilt",',
    '        "prebuilt_stubs",',
    "    ],",
    '    properties: ["enabled"],',
    "}",
]

if has_full:
    bp_lines += [
        "",
        "avium_gms_prebuilt_apex {",
        '    name: "org.avium.gms.core.prebuilt",',
        "    enabled: false,",
        "    soong_config_variables: {",
        "        prebuilt: {",
        "            enabled: true,",
        "        },",
        "    },",
        '    src: "org.avium.gms.core.apex",',
        '    filename: "org.avium.gms.core.apex",',
        "    product_specific: true,",
        "    installable: true,",
        "    skip_apk_validation: true,",
        "}",
        "",
        "avium_gms_prebuilt_apex {",
        '    name: "org.avium.gms.apps.prebuilt",',
        "    enabled: false,",
        "    soong_config_variables: {",
        "        prebuilt: {",
        "            enabled: true,",
        "        },",
        "    },",
        '    src: "org.avium.gms.apps.apex",',
        '    filename: "org.avium.gms.apps.apex",',
        "    product_specific: true,",
        "    installable: true,",
        "    skip_apk_validation: true,",
        "}",
    ]

if has_stubs:
    bp_lines += [
        "",
        "avium_gms_prebuilt_apex {",
        '    name: "org.avium.gms.core.stub_prebuilt",',
        "    enabled: false,",
        "    soong_config_variables: {",
        "        prebuilt_stubs: {",
        "            enabled: true,",
        "        },",
        "    },",
        '    src: "org.avium.gms.core-stub.apex",',
        '    filename: "org.avium.gms.core.apex",',
        "    product_specific: true,",
        "    installable: true,",
        "    skip_apk_validation: true,",
        "}",
        "",
        "avium_gms_prebuilt_apex {",
        '    name: "org.avium.gms.apps.stub_prebuilt",',
        "    enabled: false,",
        "    soong_config_variables: {",
        "        prebuilt_stubs: {",
        "            enabled: true,",
        "        },",
        "    },",
        '    src: "org.avium.gms.apps-stub.apex",',
        '    filename: "org.avium.gms.apps.apex",',
        "    product_specific: true,",
        "    installable: true,",
        "    skip_apk_validation: true,",
        "}",
    ]

with open(os.path.join(out_dir, "Android.bp"), "w", encoding="utf-8") as bp:
    bp.write("\n".join(bp_lines) + "\n")
PY_DL

    echo -e "${GREEN}Prebuilt GMS APEX ready under ${out_dir}.${RESET}"
    if [ "$mode" = "stubs" ]; then
        echo -e "${GREEN}Build Vanilla (WITH_GMS=false) to bundle official pre-signed v1 GMS APEX stubs.${RESET}"
    elif [ "$mode" = "all" ]; then
        echo -e "${GREEN}Both full GMS APEX (WITH_GMS=true) and official v1 stubs (WITH_GMS=false) are ready.${RESET}"
    else
        echo -e "${GREEN}Build with WITH_GMS=true to bundle built-in GMS APEX.${RESET}"
    fi
}

function remove_gms() {
    if ! [ -n "$TOP" ];then
        echo "Couldn't locate the top of the tree.  Try setting TOP."
        return 1
        exit 1
    fi
    # Due to some historical reasons, some builders still remain old
    # method to download the gms.
    # TODO: Remove this when capable.
    rm -rf "$TOP/.repo/local_manifests/pixel.xml"
    rm -rf "$TOP/vendor/gms"
    echo "GMS files removed. You can run 'avium get_gms' to download them again."
}

function merge_file_parts() {
    local target_file="$1"
    local part_prefix="$target_file"
    local found_part=0
    local needs_merge=0
    local part=""

    if [ -z "$target_file" ]; then
        echo -e "merge_file_parts(): ${RED}ERROR: merge_file_parts() requires a target file path.${RESET}" >&2
        return 1
    fi

    for part in "${part_prefix}".*.part; do
        [ -e "$part" ] || continue
        found_part=1
        if [ ! -f "$target_file" ] || [ "$part" -nt "$target_file" ]; then
            needs_merge=1
        fi
    done

    [ "$found_part" -eq 0 ] && return 0
    [ "$needs_merge" -eq 0 ] && return 0

    local tmp_file="${target_file}.tmp.$$"
    : > "$tmp_file"
    for part in "${part_prefix}".*.part; do
        [ -e "$part" ] || continue
        cat "$part" >> "$tmp_file"
    done
    mv -f "$tmp_file" "$target_file"

    if [ -s "$target_file" ]; then
        echo -e "merge_file_parts(): ${GREEN}Merged: $target_file${RESET}"
    fi
}

function avium_build() {
    local avium_device="$1"
    local avium_variant="$2"
    local -a avium_targets=("${@:3}")

    if [ -z "$avium_device" ]; then
        echo -e "Usage: avium build <device> <variant> <target>"
        echo -e "       device  - Device codename (e.g., thyme)"
        echo -e "       variant - Build variant (user, userdebug, eng)"
        echo -e "       target  - Build target (default: bacon)"
        echo -e
        echo -e "<target> options:"
        echo -e "  bacon            - Build the ROM (default)"
        echo -e "  fastbootpackage  - Build the Fastboot package(Use fastboot update <file> to flash)"
        echo -e "  recoveryimage    - Build only recovery image(if available)"
        echo -e "  bootimage        - Build only boot image"
        return 1
        exit 1
    fi
    if [ ${#avium_targets[@]} -eq 0 ]; then
        echo "No build target specified. Defaulting to 'bacon'."
        avium_targets=(bacon)
    fi
    if [ -z "$avium_variant" ]; then
        echo "No build variant specified. Defaulting to 'userdebug'."
        avium_variant="userdebug"
    fi
    if ! [ -n "$TOP" ];then
        echo "Couldn't locate the top of the tree.  Try setting TOP."
        return 1
        exit 1
    fi
    source "${ANDROID_BUILD_TOP}/vendor/avium/vars/aosp_target_release"
    if ! lunch "avium_${avium_device}-${aosp_target_release}-${avium_variant}" 2>/dev/null; then
        lunch "lineage_${avium_device}-${aosp_target_release}-${avium_variant}"
    fi
    if ! [ $? -eq 0 ]; then
        echo "ERROR: Unable to locate device configuration for $avium_device"
        echo "       Please ensure the device codename is correct and the device tree is present."
        return 1
    fi
    mka "${avium_targets[@]}" -j$(nproc --all)
}
function avium_gerrit() {
    local subcommand="$1"
    shift

    case "$subcommand" in
        init)
            avium_gerrit_init
            ;;
        push_for_review)
            avium_gerrit_push_for_review
            ;;
        *)
            echo "Usage: avium gerrit [init|push_for_review]"
            echo "       init - Initialize git user info and Avium Gerrit config"
            echo "       push_for_review - Push changes to Avium Gerrit for review"
            ;;
    esac
}

function avium_gerrit_init() {
    if ! [ -n "$TOP" ]; then
        echo "Couldn't locate the top of the tree.  Try setting TOP."
        return 1
    fi

    if ! command -v git >/dev/null 2>&1; then
        echo "git is not installed or not on PATH."
        return 1
    fi

    echo "AviumUI Gerrit URL is https://review.aviumui.org"
    git config --global avium.gerrit.host "review.aviumui.org:29418"

    echo "Configure global git user information and Avium Gerrit username."
    echo "This information is used for commits and Gerrit interactions."
    echo "You can leave any field empty to keep the current value or use the default."
    echo "Press Ctrl+C to skip configuration or if you want to set these manually later."
    echo "Note: The Avium Gerrit username need you to register on the Avium Gerrit web interface first before using it here."
    echo "So if you haven't registered yet, you can just press Enter to use the default value and update it later after registration."
    echo
    sleep 3s
  
    local prompts=(
        "Git user name"
        "Git user email"
        "AviumUI Gerrit username"
    )
    local defaults=(
        "${AVIUM_GERRIT_NAME:-Avium Gerrit User}"
        "${AVIUM_GERRIT_EMAIL:-avium@example.com}"
        "${AVIUM_GERRIT_USERNAME:-avium}"
    )
    local keys=(
        "user.name"
        "user.email"
        "avium.gerrit.username"
    )

    for i in "${!keys[@]}"; do
        echo "${prompts[$i]} (current: $(git config --global --get "${keys[$i]}" 2>/dev/null || "not set"))"
    done

    local key current value answer

    for i in "${!keys[@]}"; do
        key="${keys[$i]}"
        current=$(git config --global --get "$key" 2>/dev/null || true)

        if [ -n "$current" ]; then
            echo "$key already configured as '$current'."
            echo -n "Keep this value? [Y/n] "
            IFS= read -r answer
            if [ -z "$answer" ] || [[ "$answer" =~ ^[Yy]$ ]]; then
                echo "Keeping $key='$current'"
                continue
            fi
            echo -n "Enter new ${prompts[$i]} (leave empty to keep current): "
            IFS= read -r value
            if [ -z "$value" ]; then
                echo "Keeping $key='$current'"
                continue
            fi
        else
            local default="${defaults[$i]}"
            echo -n "Enter ${prompts[$i]} [${default}]: "
            IFS= read -r value
            if [ -z "$value" ]; then
                value="$default"
            fi
        fi

        git config --global "$key" "$value"
        echo "Configured $key = '$value'"
    done

    echo "Git and Avium Gerrit configuration complete."
}

function avium_gerrit_push_for_review() {
    if ! [ -n "$TOP" ]; then
        echo "Couldn't locate the top of the tree.  Try setting TOP."
        return 1
    fi

    if ! command -v git >/dev/null 2>&1; then
        echo "git is not installed or not on PATH."
        return 1
    fi

    local gerrit_host=$(git config --global --get avium.gerrit.host)
    if [ -z "$gerrit_host" ]; then
        echo "Avium Gerrit host is not configured. Please run 'avium gerrit init' first."
        return 1
    fi

    local gerrit_user=$(git config --global --get avium.gerrit.username)
    if [ -z "$gerrit_user" ] || [ "$gerrit_user" = "avium" ]; then
        echo "Avium Gerrit username is not configured. Please run 'avium gerrit init' first."
        return 1
    fi

    # Try to get repository name from multiple sources
    local repo_name=""
    
    # Method 1: Try from git remote origin URL
    local remote_url=$(git config --get remote.avium.url 2>/dev/null || true)
    if [ -n "$remote_url" ]; then
        repo_name=$(basename "$remote_url" | sed 's/\.git$//')
    fi
    
    
    # Method 2: Prompt user if unable to determine
    if [ -z "$repo_name" ] || [ "$repo_name" = "unknown" ]; then
        echo "Could not automatically determine repository name."
        echo "Please enter the repository name (e.g., 'android_manifests'):"
        read -r repo_name
        if [ -z "$repo_name" ]; then
            echo "No repository name provided. Aborting."
            return 1
        fi
    fi
    
    local gerrit_remote_url="ssh://$gerrit_user@$gerrit_host/$repo_name"
    local current_branch=$(git rev-parse --abbrev-ref HEAD 2>/dev/null || true)
    if [ -z "$current_branch" ]; then
        echo "Unable to determine current git branch."
        echo "Please input the branch you want to push for review:"
        read -r current_branch
        if [ -z "$current_branch" ]; then
            echo "No branch specified. Aborting."
            return 1
        fi
    fi
    local push_ref="HEAD:refs/for/$current_branch"
    
    echo "Repository name: $repo_name"
    echo "Gerrit URL: $gerrit_remote_url"
    echo "Pushing current branch '$current_branch' to Avium Gerrit for review..."
    git push "$gerrit_remote_url" "$push_ref"
}



function gen_keys() {
    if ! [ -n "$TOP" ];then
        echo "Couldn't locate the top of the tree.  Try setting TOP."
        return 1
        exit 1
    fi
    local subject='/C=US/ST=California/L=Mountain View/O=Android/OU=Android/CN=Android/emailAddress=android@android.com'
    mkdir ~/.avium-certs
    for cert in bluetooth cyngn-app media networkstack nfc platform releasekey sdk_sandbox shared testcert testkey verity; do
    ./development/tools/make_key ~/.avium-certs/$cert "$subject"; \
    done
    cp ./development/tools/make_key ~/.avium-certs/
    sed -i 's|2048|4096|g' ~/.avium-certs/make_key
    for apex in com.android.adbd com.android.adservices com.android.adservices.api com.android.appsearch com.android.appsearch.apk com.android.art com.android.bluetooth com.android.btservices com.android.cellbroadcast com.android.compos com.android.configinfrastructure com.android.connectivity.resources com.android.conscrypt com.android.devicelock com.android.extservices com.android.graphics.pdf com.android.hardware.authsecret com.android.hardware.biometrics.face.virtual com.android.hardware.biometrics.fingerprint.virtual com.android.hardware.boot com.android.hardware.cas com.android.hardware.neuralnetworks com.android.hardware.rebootescrow com.android.hardware.wifi com.android.healthfitness com.android.hotspot2.osulogin com.android.i18n com.android.ipsec com.android.media com.android.media.swcodec com.android.mediaprovider com.android.nearby.halfsheet com.android.networkstack.tethering com.android.neuralnetworks com.android.nfcservices com.android.ondevicepersonalization com.android.os.statsd com.android.permission com.android.profiling com.android.resolv com.android.rkpd com.android.runtime com.android.safetycenter.resources com.android.scheduling com.android.sdkext com.android.support.apexer com.android.telephony com.android.telephonymodules com.android.tethering com.android.tzdata com.android.uwb com.android.uwb.resources com.android.virt com.android.vndk.current com.android.vndk.current.on_vendor com.android.wifi com.android.wifi.dialog com.android.wifi.resources com.google.pixel.camera.hal com.google.pixel.vibrator.hal com.qorvo.uwb; do \
    subject='/C=US/ST=California/L=Mountain View/O=Android/OU=Android/CN='$apex'/emailAddress=android@android.com'
    ~/.avium-certs/make_key ~/.avium-certs/$apex "$subject"
    openssl pkcs8 -in ~/.avium-certs/$apex.pk8 -inform DER -nocrypt -out ~/.avium-certs/$apex.pem
    done
}

function avium() {
    local T=$(gettop)
    if [ -z "$T" ]; then
        echo "Couldn't locate the top of the tree.  Try setting TOP."
        return 1
        exit 1
    fi
    case "$1" in
        get_gms)
            shift
            get_gms "$@"
            ;;
        get_gms_apex)
            shift
            get_gms_apex "$@"
            ;;
        remove_gms)
            remove_gms
            ;;
        build)
            shift
            avium_build "$@"
            ;;
        gerrit)
            avium_gerrit "$2" "$3" "$4" "$5" "$6" "$7" "$8"
            ;;
        adapt_dt)
            shift
            avium_adapt_dt "$@"
            ;;
        *)
            echo "Usage: avium [build|adapt_dt|get_gms_apex|get_gms|remove_gms|gerrit] [options]"
            echo "       build       - Build Avium for a specific device and variant"
            echo "       adapt_dt    - Adapt a LineageOS device tree dir to vendor/avium"
            echo "       get_gms_apex - Download prebuilt GMS APEX modules (full for WITH_GMS=true, or --stubs for Vanilla)"
            echo "       get_gms     - Download legacy Pixel GMS repos (for WITH_GMS_LEGACY=true)"
            echo "                     CLI mode: avium get_gms --cli [--update-local-manifests] [--run-sync]"
            echo "       remove_gms  - Remove GMS files"
            echo "       gerrit      - Gerrit utilities for AviumUI development"
            ;;
    esac
}

function mka() {
    m "$@"
}

function breakfast() {
    local target="$1"
    local variant="${2:-userdebug}"
    if [ -z "$target" ]; then
        echo "Usage: breakfast <device> [variant]"
        return 1
    fi
    source "${ANDROID_BUILD_TOP}/vendor/avium/vars/aosp_target_release"
    if ! lunch "avium_${target}-${aosp_target_release}-${variant}" 2>/dev/null; then
        lunch "lineage_${target}-${aosp_target_release}-${variant}"
    fi
}


function mfast() {
    if [ $# -eq 0 ]; then
        echo "Usage: mfast <soong_module> [soong_module ...]"
        return 1
    fi
    SOONG_ONLY=true SOONG_ATTEMPT_PARTIAL_ANALYSIS=true m "$@"
}

function mfull() {
    local product="${TARGET_PRODUCT:-}"
    if [ -z "$product" ]; then
        echo "Error: TARGET_PRODUCT is not set. Run lunch/breakfast first." >&2
        return 1
    fi
    local dev_module="${product}_generated_device"
    local targets=("$@")
    if [ ${#targets[@]} -eq 0 ]; then
        targets=("otapackage")
    fi

    # Kernels built by kernel.mk need Kati's kernel, DTB/DTBO, depmod and
    # packaging rules. Preserve the original goals, including bacon.
    local platform kernel_config ext_config no_kernel override
    no_kernel="$(_get_build_var_cached TARGET_NO_KERNEL)" || return $?
    override="$(_get_build_var_cached TARGET_NO_KERNEL_OVERRIDE)" || return $?
    if [ "$no_kernel" != true ] && [ "$override" != true ]; then
        platform="$(_get_build_var_cached TARGET_KERNEL_PLATFORM_TARGET)" || return $?
        kernel_config="$(_get_build_var_cached TARGET_KERNEL_CONFIG)" || return $?
        ext_config="$(_get_build_var_cached TARGET_KERNEL_CONFIG_EXT)" || return $?
        if [ -n "$platform" ] || [ -n "$kernel_config$ext_config" ]; then
            SOONG_ONLY=false SOONG_PARTIAL_ANALYSIS= SOONG_ATTEMPT_PARTIAL_ANALYSIS=true \
                m "${targets[@]}"
            return $?
        fi
    fi

    local do_bacon=0
    local build_targets=()
    local t
    for t in "${targets[@]}"; do
        if [ "$t" = "bacon" ]; then
            do_bacon=1
            build_targets+=("otapackage")
        else
            build_targets+=("$t")
        fi
    done

    SOONG_ONLY=true SOONG_PARTIAL_ANALYSIS="droid" m "${build_targets[@]}" || return $?

    if [ "$do_bacon" -eq 1 ]; then
        local out_dir="${OUT:-$(_get_build_var_cached PRODUCT_OUT)}"
        local pkg_name
        pkg_name="$(_get_build_var_cached AVIUM_PACKAGE_NAME)" || return 1
        [[ -n "$out_dir" && -n "$pkg_name" ]] || return 1
        local ota_zip
        local top_dir="$(gettop)"; local soong_out="${OUT_DIR:-out}/soong"; [[ "$soong_out" = /* ]] || soong_out="${top_dir}/${soong_out}"; ota_zip="$(ls -t "${soong_out}/.intermediates/build/soong/fsgen/${dev_module}"/*/ota.zip 2>/dev/null | head -n 1)"
        if [ -z "$ota_zip" ] || [ ! -f "$ota_zip" ]; then
            echo "Error: Could not find generated ota.zip for ${dev_module}" >&2
            return 1
        fi
        local target_pkg="${out_dir}/${pkg_name}.zip"
        ln -f -- "$ota_zip" "$target_pkg" || return 1
        (
            cd "$out_dir" || exit 1
            local checksum
            checksum="$(mktemp "./.${pkg_name}.zip.sha256sum.XXXXXXXX")" || exit 1
            trap 'rm -f -- "$checksum"' EXIT
            sha256sum -- "${pkg_name}.zip" > "$checksum" || exit 1
            mv -f -- "$checksum" "${pkg_name}.zip.sha256sum" || exit 1
        ) || return 1
        echo "Package Complete: ${target_pkg}"
    fi
}

function mbacon() {
    mfull bacon "$@"
}

function brunch() {
    breakfast "$@" && mka bacon
}

function repopick() {
    local T
    T=$(gettop)
    if [ -z "$T" ]; then
        echo "Couldn't locate the top of the tree. Try setting TOP."
        return 1
    fi
    "$T/vendor/avium/tools/repopick.py" "$@"
}

alias bib=breakfast

function _avium_match_device() {
    local expected="${AVIUM_BUILD:-$LINEAGE_BUILD}"
    expected="${expected#avium_}"
    expected="${expected#lineage_}"
    if [ -z "$expected" ]; then
        return 1
    fi
    local dev
    dev=$(adb shell getprop ro.avium.device 2>/dev/null | tr -d '\r')
    if [ -z "$dev" ]; then
        dev=$(adb shell getprop ro.lineage.device 2>/dev/null | tr -d '\r')
    fi
    echo "$dev" | grep -q "$expected"
}

function eat() {
    if [ "$OUT" ]; then
        local ZIPPATH
        ZIPPATH=$(ls -tr "$OUT"/AviumUI-*.zip "$OUT"/lineage-*.zip 2>/dev/null | tail -1)
        if [ -z "$ZIPPATH" ] || [ ! -f "$ZIPPATH" ]; then
            echo "Nothing to eat"
            return 1
        fi
        echo "Waiting for device..."
        adb wait-for-device-recovery
        echo "Found device"
        if _avium_match_device; then
            echo "Rebooting to sideload for install"
            adb reboot sideload-auto-reboot
            adb wait-for-sideload
            adb sideload "$ZIPPATH"
        else
            echo "The connected device does not appear to be ${AVIUM_BUILD:-$LINEAGE_BUILD}, run away!"
            return 1
        fi
        return $?
    else
        echo "Nothing to eat"
        return 1
    fi
}

function omnom() {
    brunch "$@"
    eat
}

function cout() {
    if [ "$OUT" ]; then
        cd "$OUT"
    else
        echo "Couldn't locate out directory. Try setting OUT."
    fi
}

function cmka() {
    if [ -n "$1" ]; then
        for i in "$@"; do
            case $i in
                bacon|otapackage|systemimage)
                    mka installclean
                    mka "$i"
                    ;;
                *)
                    mka "clean-$i"
                    mka "$i"
                    ;;
            esac
        done
    else
        mka clean
        mka
    fi
}

function repolastsync() {
    local RLSPATH="$ANDROID_BUILD_TOP/.repo/.repo_fetchtimes.json"
    local RLSLOCAL RLSUTC
    RLSLOCAL=$(date -d "$(stat -c %z "$RLSPATH")" +"%e %b %Y, %T %Z")
    RLSUTC=$(date -d "$(stat -c %z "$RLSPATH")" -u +"%e %b %Y, %T %Z")
    echo "Last repo sync: $RLSLOCAL / $RLSUTC"
}

function reposync() {
    repo sync -j 4 "$@"
}

function repodiff() {
    if [ -z "$*" ]; then
        echo "Usage: repodiff <ref-from> [[ref-to] [--numstat]]"
        return
    fi
    diffopts=$* repo forall -c \
        'echo "$REPO_PATH ($REPO_REMOTE)"; git diff ${diffopts} 2>/dev/null ;'
}

function sort-blobs-list() {
    local T
    T=$(gettop)
    "$T/tools/extract-utils/sort-blobs-list.py" "$@"
}

function aospremote() {
    local T
    T=$(git rev-parse --show-toplevel 2>/dev/null)
    if [ -z "$T" ]; then
        echo "Git repository not found. Please run this from the directory of the Android repository you wish to set up."
        return 1
    fi
    git remote rm aosp 2>/dev/null

    if [ -f "$T/.gitupstream" ]; then
        local REMOTE
        REMOTE=$(cut -d ' ' -f 1 "$T/.gitupstream")
        git remote add aosp "${REMOTE}"
    else
        local PROJECT PFX=""
        PROJECT=$(pwd -P | sed -e "s#$ANDROID_BUILD_TOP/##; s#-caf.*##; s#/default##")
        if [ "$PROJECT" = "build/make" ]; then
            PROJECT="build"
        fi
        if echo "$PROJECT" | grep -qv "^device"; then
            PFX="platform/"
        fi
        git remote add aosp "https://android.googlesource.com/$PFX$PROJECT"
    fi
    echo "Remote 'aosp' created"
}

function cloremote() {
    local T
    T=$(git rev-parse --show-toplevel 2>/dev/null)
    if [ -z "$T" ]; then
        echo "Git repository not found. Please run this from the directory of the Android repository you wish to set up."
        return 1
    fi
    git remote rm clo 2>/dev/null

    if [ -f "$T/.gitupstream" ]; then
        local REMOTE
        REMOTE=$(cut -d ' ' -f 1 "$T/.gitupstream")
        git remote add clo "${REMOTE}"
    else
        local PROJECT PFX=""
        PROJECT=$(pwd -P | sed -e "s#$ANDROID_BUILD_TOP/##; s#-caf.*##; s#/default##")
        if [ "$PROJECT" = "build/make" ]; then
            PROJECT="build_repo"
        fi
        if [[ "$PROJECT" =~ "qcom/opensource" ]]; then
            PROJECT=$(echo "$PROJECT" | sed -e "s#qcom/opensource#qcom-opensource#")
        fi
        if echo "$PROJECT" | grep -qv "^device"; then
            PFX="platform/"
        fi
        git remote add clo "https://git.codelinaro.org/clo/la/$PFX$PROJECT"
    fi
    echo "Remote 'clo' created"
}

function githubremote() {
    if ! git rev-parse --git-dir &>/dev/null; then
        echo ".git directory not found. Please run this from the root directory of the Android repository you wish to set up."
        return 1
    fi
    git remote rm github 2>/dev/null
    local REMOTE
    REMOTE=$(git config --get remote.aosp.projectname)
    if [ -z "$REMOTE" ]; then
        REMOTE=$(git config --get remote.clo.projectname)
    fi
    local PROJECT
    PROJECT=$(echo "$REMOTE" | sed -e "s#platform/#android/#g; s#/#_#g")
    git remote add github "https://github.com/LineageOS/$PROJECT"
    echo "Remote 'github' created"
}

function aviumremote() {
    if ! git rev-parse --git-dir &>/dev/null; then
        echo ".git directory not found. Please run this from the root directory of the Android repository you wish to set up."
        return 1
    fi
    git remote rm avium 2>/dev/null
    local PROJECT
    PROJECT=$(pwd -P | sed -e "s#$ANDROID_BUILD_TOP/##; s#/#_#g")
    if [ "$PROJECT" = "build_make" ]; then
        PROJECT="build"
    fi
    git remote add avium "https://github.com/AviumUI/android_$PROJECT"
    echo "Remote 'avium' created"
}

function privateremote() {
    if ! git rev-parse --git-dir &>/dev/null; then
        echo ".git directory not found. Please run this from the root directory of the Android repository you wish to set up."
        return 1
    fi
    git remote rm private 2>/dev/null
    local PROJECT
    PROJECT=$(git config --get remote.github.projectname)
    git remote add private "git@github.com:$PROJECT.git"
    echo "Remote 'private' created"
}

function installboot() {
    if [ ! -e "$OUT/recovery/root/system/etc/recovery.fstab" ]; then
        echo "No recovery.fstab found. Build recovery first."
        return 1
    fi
    if [ ! -e "$OUT/boot.img" ]; then
        echo "No boot.img found. Run make bootimage first."
        return 1
    fi
    local PARTITION
    PARTITION=$(grep "^/boot" "$OUT/recovery/root/system/etc/recovery.fstab" | awk '{print $3}')
    if [ -z "$PARTITION" ]; then
        PARTITION=$(grep "[[:space:]]/boot[[:space:]]" "$OUT/recovery/root/system/etc/recovery.fstab" | awk '{print $1}')
        if [ -z "$PARTITION" ]; then
            echo "Unable to determine boot partition."
            return 1
        fi
    fi
    adb wait-for-device-recovery
    adb root
    adb wait-for-device-recovery
    if _avium_match_device; then
        adb push "$OUT/boot.img" /cache/
        adb shell dd if=/cache/boot.img of="$PARTITION"
        adb shell rm -rf /cache/boot.img
        echo "Installation complete."
    else
        echo "The connected device does not appear to be ${AVIUM_BUILD:-$LINEAGE_BUILD}, run away!"
        return 1
    fi
}

function installrecovery() {
    if [ ! -e "$OUT/recovery/root/system/etc/recovery.fstab" ]; then
        echo "No recovery.fstab found. Build recovery first."
        return 1
    fi
    if [ ! -e "$OUT/recovery.img" ]; then
        echo "No recovery.img found. Run make recoveryimage first."
        return 1
    fi
    local PARTITION
    PARTITION=$(grep "^/recovery" "$OUT/recovery/root/system/etc/recovery.fstab" | awk '{print $3}')
    if [ -z "$PARTITION" ]; then
        PARTITION=$(grep "[[:space:]]/recovery[[:space:]]" "$OUT/recovery/root/system/etc/recovery.fstab" | awk '{print $1}')
        if [ -z "$PARTITION" ]; then
            echo "Unable to determine recovery partition."
            return 1
        fi
    fi
    adb wait-for-device-recovery
    adb root
    adb wait-for-device-recovery
    if _avium_match_device; then
        adb push "$OUT/recovery.img" /cache/
        adb shell dd if=/cache/recovery.img of="$PARTITION"
        adb shell rm -rf /cache/recovery.img
        echo "Installation complete."
    else
        echo "The connected device does not appear to be ${AVIUM_BUILD:-$LINEAGE_BUILD}, run away!"
        return 1
    fi
}

function _adb_connected() {
    {
        if [[ "$(adb get-state)" == device ]]; then
            return 0
        fi
    } 2>/dev/null
    return 1
}

function dopush() {
    local func=$1
    shift

    adb start-server
    if ! _adb_connected; then
        echo "No device is online. Waiting for one..."
        echo "Please connect USB and/or enable USB debugging"
        until _adb_connected; do
            sleep 1
        done
        echo "Device Found."
    fi

    if _avium_match_device || [ "$FORCE_PUSH" = "true" ]; then
        local TCPIPPORT
        TCPIPPORT=$(adb devices \
            | grep -E '^(([a-zA-Z0-9]|[a-zA-Z0-9][a-zA-Z0-9-]*[a-zA-Z0-9])\.)*([A-Za-z0-9]|[A-Za-z0-9][A-Za-z0-9-]*[A-Za-z0-9]):[0-9]+[^0-9]+' \
            | head -1 | awk '{print $1}')
        adb root &>/dev/null
        sleep 0.3
        if [ -n "$TCPIPPORT" ]; then
            adb connect "$TCPIPPORT"
        fi
        adb wait-for-device &>/dev/null
        adb remount &>/dev/null

        mkdir -p "$OUT"
        ($func "$@" | tee "$OUT/.log"; return "${PIPESTATUS[0]}")
        local ret=$?
        if [ $ret -ne 0 ]; then
            rm -f "$OUT/.log"
            return $ret
        fi

        local is_gnu_sed LOC
        is_gnu_sed=$(sed --version 2>/dev/null | head -1 | grep -c GNU)

        if [ "$is_gnu_sed" -gt 0 ]; then
            LOC="$(sed -r -e 's/\x1B\[([0-9]{1,2}(;[0-9]{1,2})?)?[m|K]//g' -e 's/^\[ {0,2}[0-9]{1,3}% [0-9]{1,6}\/[0-9]{1,6}( [0-9]{0,2}?h?[0-9]{0,2}?m?[0-9]{0,2}s remaining)?\] +//' "$OUT/.log" \
                | grep '^Install: ' | cut -d ':' -f 2)"
            LOC="$LOC $(sed -r -e 's/\x1B\[([0-9]{1,2}(;[0-9]{1,2})?)?[m|K]//g' -e 's/^\[ {0,2}[0-9]{1,3}% [0-9]{1,6}\/[0-9]{1,6}( [0-9]{0,2}?h?[0-9]{0,2}?m?[0-9]{0,2}s remaining)?\] +//' "$OUT/.log" \
                | grep '^Copy: ' | cut -d ':' -f 2)"
        else
            LOC="$(sed -E "s/"$'\E'"\[([0-9]{1,3}((;[0-9]{1,3})*)?)?[m|K]//g" -E "s/^\[ {0,2}[0-9]{1,3}% [0-9]{1,6}\/[0-9]{1,6}( [0-9]{0,2}?h?[0-9]{0,2}?m?[0-9]{0,2}s remaining)?\] +//" "$OUT/.log" \
                | grep '^Install: ' | cut -d ':' -f 2)"
            LOC="$LOC $(sed -E "s/"$'\E'"\[([0-9]{1,3}((;[0-9]{1,3})*)?)?[m|K]//g" -E "s/^\[ {0,2}[0-9]{1,3}% [0-9]{1,6}\/[0-9]{1,6}( [0-9]{0,2}?h?[0-9]{0,2}?m?[0-9]{0,2}s remaining)?\] +//" "$OUT/.log" \
                | grep '^Copy: ' | cut -d ':' -f 2)"
        fi

        local CHKPERM=""
        if [ -n "$(echo "$LOC" | grep -E '(^|\s)/data')" ]; then
            CHKPERM="/data/local/tmp/chkfileperm.sh"
            cat <<'EOF' > "$OUT/.chkfileperm.sh"
#!/system/bin/sh
FILE=$@
if [ -e $FILE ]; then
    ls -l $FILE | awk '{k=0;for(i=0;i<=8;i++)k+=((substr($1,i+2,1)~/[rwx]/)*2^(8-i));if(k)printf("%0o ",k);print}' | cut -d ' ' -f1
fi
EOF
            echo "Pushing file permissions checker to device"
            adb push "$OUT/.chkfileperm.sh" "$CHKPERM"
            adb shell chmod 755 "$CHKPERM"
            rm -f "$OUT/.chkfileperm.sh"
        fi

        local RELOUT stop_n_start=false TARGET FILE OLDPERM OLDOWN OLDGRP
        RELOUT=$(echo "$OUT" | sed "s#^${ANDROID_BUILD_TOP}/##")

        for TARGET in $(echo "$LOC" | tr " " "\n" | sed "s#.*${RELOUT}##" | sort -u); do
            case $TARGET in
                /system/*|/system_ext/*|/data/*|/odm/*|/oem/*|/product/*|/product_services/*|/vendor/*)
                    FILE=$OUT$TARGET
                    ;;
                *) continue ;;
            esac

            case $TARGET in
                /data/*)
                    if [ -n "$CHKPERM" ]; then
                        OLDPERM=$(adb shell "$CHKPERM" "$TARGET" | tr -d '\r\n')
                        OLDOWN=$(adb shell ls -al "$TARGET" | awk '{print $2}')
                        OLDGRP=$(adb shell ls -al "$TARGET" | awk '{print $3}')
                    fi
                    echo "Pushing: $TARGET"
                    adb push "$FILE" "$TARGET"
                    if [ -n "$OLDPERM" ]; then
                        echo "Setting file permissions: $OLDPERM, $OLDOWN:$OLDGRP"
                        adb shell chown "$OLDOWN:$OLDGRP" "$TARGET"
                        adb shell chmod "$OLDPERM" "$TARGET"
                    else
                        echo "$TARGET did not exist previously, you should set file permissions manually"
                    fi
                    adb shell restorecon "$TARGET"
                    ;;
                */SystemUI.apk|*/framework/*)
                    if ! $stop_n_start; then
                        adb shell stop
                        stop_n_start=true
                    fi
                    echo "Pushing: $TARGET"
                    adb push "$FILE" "$TARGET"
                    ;;
                *)
                    echo "Pushing: $TARGET"
                    adb push "$FILE" "$TARGET"
                    ;;
            esac
        done
        if [ -n "$CHKPERM" ]; then
            adb shell rm "$CHKPERM"
        fi
        if $stop_n_start; then
            adb shell start
        fi
        rm -f "$OUT/.log"
        return 0
    else
        echo "The connected device does not appear to be ${AVIUM_BUILD:-$LINEAGE_BUILD}, run away!"
        return 1
    fi
}

alias mmp='dopush mm'
alias mmmp='dopush mmm'
alias mmap='dopush mma'
alias mmmap='dopush mmma'
alias mkap='dopush mka'
alias cmkap='dopush cmka'

function dddclient() {
    local OUT_ROOT OUT_SYMBOLS OUT_SO_SYMBOLS OUT_VENDOR_SO_SYMBOLS OUT_EXE_SYMBOLS PREBUILTS ARCH GDB GDB64
    OUT_ROOT=$(get_abs_build_var PRODUCT_OUT)
    OUT_SYMBOLS=$(get_abs_build_var TARGET_OUT_UNSTRIPPED)
    OUT_SO_SYMBOLS=$(get_abs_build_var TARGET_OUT_SHARED_LIBRARIES_UNSTRIPPED)
    OUT_VENDOR_SO_SYMBOLS=$(get_abs_build_var TARGET_OUT_VENDOR_SHARED_LIBRARIES_UNSTRIPPED)
    OUT_EXE_SYMBOLS=$(get_symbols_directory)
    PREBUILTS=$(get_abs_build_var ANDROID_PREBUILTS)
    ARCH=$(_get_build_var_cached TARGET_ARCH)
    case "$ARCH" in
        arm) GDB=arm-linux-androideabi-gdb;;
        arm64) GDB=arm-linux-androideabi-gdb; GDB64=aarch64-linux-android-gdb;;
        mips|mips64) GDB=mips64el-linux-android-gdb;;
        x86) GDB=x86_64-linux-android-gdb;;
        x86_64) GDB=x86_64-linux-android-gdb;;
        *) echo "Unknown arch $ARCH"; return 1;;
    esac

    if [ -n "$OUT_ROOT" ] && [ -n "$PREBUILTS" ]; then
        local EXE="${1:-app_process}"
        if [[ $EXE =~ ^[^/].* ]]; then
            EXE="system/bin/$EXE"
        fi
        local PORT="${2:-:5039}"
        local PID="$3"
        local USE64BIT=""
        if [ -n "$PID" ]; then
            if [[ ! "$PID" =~ ^[0-9]+$ ]]; then
                PID=$(pid "$3")
                if [[ ! "$PID" =~ ^[0-9]+$ ]]; then
                    PID=$(adb shell ps | \grep "$3" | \grep -v ":" | awk '{print $2}')
                    if [[ ! "$PID" =~ ^[0-9]+$ ]]; then
                        echo "Couldn't resolve '$3' to single PID"
                        return 1
                    fi
                fi
            fi
            adb forward "tcp$PORT" "tcp$PORT"
            USE64BIT="$(is64bit "$PID")"
            adb shell "gdbserver$USE64BIT" "$PORT" --attach "$PID" &
            sleep 2
        else
            echo "If you haven't done so already, run on device:"
            echo "    gdbserver $PORT /system/bin/$EXE  or  gdbserver $PORT --attach <PID>"
        fi

        OUT_SO_SYMBOLS=$OUT_SO_SYMBOLS$USE64BIT
        OUT_VENDOR_SO_SYMBOLS=$OUT_VENDOR_SO_SYMBOLS$USE64BIT

        {
            echo "set solib-absolute-prefix $OUT_SYMBOLS"
            echo "set solib-search-path $OUT_SO_SYMBOLS:$OUT_SO_SYMBOLS/hw:$OUT_SO_SYMBOLS/ssl/engines:$OUT_SO_SYMBOLS/drm:$OUT_SO_SYMBOLS/egl:$OUT_SO_SYMBOLS/soundfx:$OUT_VENDOR_SO_SYMBOLS:$OUT_VENDOR_SO_SYMBOLS/hw:$OUT_VENDOR_SO_SYMBOLS/egl"
            echo "source $ANDROID_BUILD_TOP/development/scripts/gdb/dalvik.gdb"
            echo "target remote $PORT"
            if [[ $EXE =~ (^|/)(app_process|dalvikvm)(|32|64)$ ]]; then
                echo "art-on"
            fi
            echo ""
        } >| "$OUT_ROOT/gdbclient.cmds"

        local WHICH_GDB
        if [ -n "$USE64BIT" ]; then
            WHICH_GDB=$ANDROID_TOOLCHAIN/$GDB64
        elif [ -z "$(_get_build_var_cached TARGET_2ND_ARCH)" ]; then
            WHICH_GDB=$ANDROID_TOOLCHAIN/$GDB
        else
            WHICH_GDB=$ANDROID_TOOLCHAIN_2ND_ARCH/$GDB
        fi
        ddd --debugger "$WHICH_GDB" -x "$OUT_ROOT/gdbclient.cmds" "$OUT_EXE_SYMBOLS/$EXE"
    else
        echo "Unable to determine build system output dir."
    fi
}

function fixup_common_out_dir() {
    local common_out_dir target_device common_target_out
    common_out_dir=$(_get_build_var_cached OUT_DIR)/target/common
    target_device=$(_get_build_var_cached TARGET_DEVICE)
    common_target_out=common-${target_device}
    if [ -n "$LINEAGE_FIXUP_COMMON_OUT" ] || [ -n "$AVIUM_FIXUP_COMMON_OUT" ]; then
        if [ -d "${common_out_dir}" ] && [ ! -L "${common_out_dir}" ]; then
            mv "${common_out_dir}" "${common_out_dir}-${target_device}"
            ln -s "${common_target_out}" "${common_out_dir}"
        else
            [ -L "${common_out_dir}" ] && rm "${common_out_dir}"
            mkdir -p "${common_out_dir}-${target_device}"
            ln -s "${common_target_out}" "${common_out_dir}"
        fi
    else
        [ -L "${common_out_dir}" ] && rm "${common_out_dir}"
        mkdir -p "${common_out_dir}"
    fi
}

function build_kernel() {
    if [[ "${SKIP_KERNEL_BUILD}" == "true" || "${SKIP_KERNEL_BUILD}" == "1" ]]; then
        echo "Skipping kernel build"
        return
    fi
    local lineage_version="${TARGET_KERNEL_MANIFEST_BRANCH}"
    if [ -z "${lineage_version}" ]; then
        lineage_version="$(_get_build_var_cached TARGET_KERNEL_MANIFEST_BRANCH)"
    fi
    if [ -z "${lineage_version}" ]; then
        local prod_major prod_minor avium_major avium_minor
        prod_major="$(_get_build_var_cached PRODUCT_VERSION_MAJOR)"
        if [ -n "${prod_major}" ]; then
            prod_minor="$(_get_build_var_cached PRODUCT_VERSION_MINOR)"
            lineage_version="lineage-${prod_major}.${prod_minor:-0}"
        else
            avium_major="$(_get_build_var_cached AVIUM_MAJOR_VERSION)"
            avium_minor="$(_get_build_var_cached AVIUM_MINOR_VERSION)"
            if [[ "${avium_major}" =~ ^[0-9]+$ ]]; then
                lineage_version="lineage-$((avium_major + 7)).${avium_minor:-0}"
            else
                lineage_version="lineage-24.2"
            fi
        fi
    fi
    local target_kernel_device target_kernel_dir target_kernel_source KERNEL_BUILD_TOP
    local top kernel_subdir static_lists
    [[ -n "$ANDROID_BUILD_TOP" ]] || return 1
    top="$(realpath -e -- "$ANDROID_BUILD_TOP")" || return 1
    [[ "$top" != / ]] || return 1
    target_kernel_device="$(_get_build_var_cached TARGET_KERNEL_DEVICE)" || return 1
    kernel_subdir="$(_get_build_var_cached TARGET_KERNEL_DIR)" || return 1
    target_kernel_source="$(_get_build_var_cached TARGET_KERNEL_PLATFORM_SOURCE)" || return 1
    static_lists="$(_get_build_var_cached TARGET_PROVIDES_STATIC_MODULE_LISTS)" || return 1
    if [[ ! "$target_kernel_device" =~ ^[[:alnum:]_][[:alnum:]_.+-]*$ ||
          -z "$kernel_subdir" || "$kernel_subdir" == /* ||
          -z "$target_kernel_source" || "$target_kernel_source" == /* ]]; then
        echo "Invalid kernel build configuration" >&2
        return 1
    fi
    target_kernel_dir="$(realpath -m -- "$top/$kernel_subdir")" || return 1
    KERNEL_BUILD_TOP="$(realpath -m -- "$top/out-kernel/$target_kernel_source")" || return 1
    local kernel_root
    kernel_root="$(realpath -m -- "$top/out-kernel")" || return 1
    if [[ "$target_kernel_dir" != "$top/"* || "$KERNEL_BUILD_TOP" != "$kernel_root/"* ||
          "$kernel_root" == / || "$kernel_root" == "$top" ||
          "$KERNEL_BUILD_TOP/" == "$target_kernel_dir/"* || "$target_kernel_dir/" == "$KERNEL_BUILD_TOP/"* ]]; then
        echo "Unsafe kernel build paths" >&2
        return 1
    fi

    if [ ! -d "${KERNEL_BUILD_TOP}/.repo" ]; then
        echo "Kernel source ${KERNEL_BUILD_TOP} is missing, preparing folder structure"
        mkdir -p "${KERNEL_BUILD_TOP}/.repo"
        cp -R "${ANDROID_BUILD_TOP}/.repo/repo" "${KERNEL_BUILD_TOP}/.repo/repo"
        if [ -n "${KERNEL_REPO_PROJECT_OBJECTS_DIR}" ]; then
            mkdir -p "${KERNEL_REPO_PROJECT_OBJECTS_DIR}"
            ln -sf "${KERNEL_REPO_PROJECT_OBJECTS_DIR}" "${KERNEL_BUILD_TOP}/.repo/project-objects"
        fi
        if [ -n "${KERNEL_REPO_PROJECTS_DIR}" ]; then
            mkdir -p "${KERNEL_REPO_PROJECTS_DIR}"
            ln -sf "${KERNEL_REPO_PROJECTS_DIR}" "${KERNEL_BUILD_TOP}/.repo/projects"
        fi
        touch "${KERNEL_BUILD_TOP}/.out-dir"
    fi

    pushd "${KERNEL_BUILD_TOP}" >/dev/null || return 1
    if [[ "${SKIP_KERNEL_SYNC}" != "true" && "${SKIP_KERNEL_SYNC}" != "1" ]]; then
        echo "Syncing ${KERNEL_BUILD_TOP} (branch: ${lineage_version})"
        local target_kernel_manifest
        target_kernel_manifest=$(echo "android_kernel_${target_kernel_source}_manifest" | tr / _)
        local repo_init_args=("-b" "${lineage_version}")
        if [ -n "${LINEAGE_MIRROR}" ]; then
            repo_init_args+=("--reference" "${LINEAGE_MIRROR}")
        fi
        if [ -n "${REPO_VERSION}" ]; then
            repo_init_args+=("--repo-rev" "${REPO_VERSION}")
        fi
        yes | repo init -u "https://github.com/LineageOS/${target_kernel_manifest}.git" "${repo_init_args[@]}" || [ $? -eq 141 ]
        if [ $? -ne 0 ]; then
            echo "Kernel source repo init failed"
            popd >/dev/null
            return 1
        fi
        if ! repo sync --detach --force-sync; then
            echo "Kernel source repo sync failed"
            popd >/dev/null
            return 1
        fi
    fi
    if [ -d "${KERNEL_BUILD_TOP}/out/${target_kernel_device}/dist" ]; then
        rm -rf "${KERNEL_BUILD_TOP}/out/${target_kernel_device}/dist"
    fi
    if ! ./build_"${target_kernel_device}".sh; then
        popd >/dev/null
        return 1
    fi
    popd >/dev/null

    local dist="$KERNEL_BUILD_TOP/out/$target_kernel_device/dist"
    local -a artifacts=()
    [[ -d "$dist" ]] || return 1
    local file name
    for file in "$dist/"*; do
        [[ -e "$file" || -L "$file" ]] || continue
        name="${file##*/}"
        if [[ "$static_lists" == true && -f "$target_kernel_dir/$name" &&
              ( "$name" == *.modules.load* || "$name" == *.modules.blocklist ) ]]; then
            continue
        fi
        artifacts+=("$file")
    done
    if [[ ${#artifacts[@]} -eq 0 ]]; then
        echo "No kernel outputs in $dist" >&2
        return 1
    fi

    mkdir -p -- "$target_kernel_dir" || return 1

    # Stage all new outputs in a same-filesystem temp directory so copy, chmod,
    # or validation failures never leave mixed old/new artifacts in target_kernel_dir.
    local stage_dir
    stage_dir="$(mktemp -d -- "${target_kernel_dir}/.kernel_stage.XXXXXXXX")" || return 1
    if ! cp -a -- "${artifacts[@]}" "$stage_dir/"; then
        rm -rf -- "$stage_dir"
        return 1
    fi
    if ! find "$stage_dir" -maxdepth 1 -type f -exec chmod -x {} +; then
        rm -rf -- "$stage_dir"
        return 1
    fi

    # Verify a board-configured or standard kernel image artifact exists before swap.
    local expected_image=""
    expected_image="$(_get_build_var_cached BOARD_KERNEL_IMAGE_NAME 2>/dev/null || true)"
    local has_image=0
    if [[ -n "$expected_image" ]]; then
        [[ -f "$stage_dir/$expected_image" ]] && has_image=1
    else
        for file in "$stage_dir/"*; do
            [[ -f "$file" && ! -L "$file" ]] || continue
            name="${file##*/}"
            case "$name" in
                Image|Image.*|Image-*|zImage|zImage-*|bzImage|uImage|vmlinux|boot.img|kernel)
                    has_image=1
                    break
                    ;;
            esac
        done
    fi
    if [[ "$has_image" -ne 1 ]]; then
        echo "Error: Missing kernel image artifact in $dist" >&2
        rm -rf -- "$stage_dir"
        return 1
    fi

    local -A staged_names=()
    local -a staged_entries=()
    for file in "$stage_dir/"*; do
        [[ -e "$file" || -L "$file" ]] || continue
        name="${file##*/}"
        staged_names["$name"]=1
        staged_entries+=("$name")
    done

    local -a managed_old=()
    for file in "$target_kernel_dir/"*; do
        [[ -e "$file" || -L "$file" ]] || continue
        name="${file##*/}"
        [[ "$name" != .* ]] || continue
        if [[ "$static_lists" == true && -f "$file" && ! -L "$file" &&
              ( "$name" == *.modules.load* || "$name" == *.modules.blocklist ) ]]; then
            continue
        fi
        # Preserve device-managed build/repo/insmod metadata unless replaced by dist.
        if [[ -z "${staged_names[$name]+x}" ]]; then
            case "$name" in
                Android.bp|Android.mk|OWNERS|README*|MODULE_LICENSE*|NOTICE*|init.insmod.*.cfg)
                    continue
                    ;;
            esac
        fi
        managed_old+=("$name")
    done

    local backup_dir
    backup_dir="$(mktemp -d -- "${target_kernel_dir}/.kernel_backup.XXXXXXXX")" || {
        rm -rf -- "$stage_dir"
        return 1
    }
    local -a moved_old=()
    local -a moved_new=()
    local swap_ok=1

    for name in "${managed_old[@]}"; do
        if mv -- "$target_kernel_dir/$name" "$backup_dir/$name"; then
            moved_old+=("$name")
        else
            swap_ok=0
            break
        fi
    done

    if [[ "$swap_ok" -eq 1 ]]; then
        for name in "${staged_entries[@]}"; do
            if mv -- "$stage_dir/$name" "$target_kernel_dir/$name"; then
                moved_new+=("$name")
            else
                swap_ok=0
                break
            fi
        done
    fi

    if [[ "$swap_ok" -ne 1 ]]; then
        for name in "${moved_new[@]}"; do
            rm -rf -- "$target_kernel_dir/$name"
        done
        for name in "${moved_old[@]}"; do
            mv -- "$backup_dir/$name" "$target_kernel_dir/$name" 2>/dev/null || true
        done
        rm -rf -- "$backup_dir" "$stage_dir"
        return 1
    fi

    rm -rf -- "$backup_dir" "$stage_dir"
    echo "Kernel build output copied to ${target_kernel_dir}/"
}

function avium_adapt_dt() {
    local dt="$1"
    if [ -z "$dt" ] || [ ! -d "$dt" ]; then
        echo "Usage: avium adapt_dt <device_tree_path>"
        return 1
    fi

    # 1. Rewrite vendor/lineage references to vendor/avium (and sepolicy to device/lineage/sepolicy)
    find "$dt" -path '*/.git' -prune -o -type f \( -name "*.mk" -o -name "Android.bp" \) -print0 | \
        xargs -0 -r sed -i \
            -e 's|vendor/lineage/config/BoardConfigLineage\.mk|vendor/avium/config/BoardConfigAvium.mk|g' \
            -e 's|vendor/lineage/config/|vendor/avium/config/|g' \
            -e 's|vendor/lineage/build/|vendor/avium/build/|g' \
            -e 's|vendor/lineage/sepolicy/|device/lineage/sepolicy/|g'

    # 2. Rename lineage_<device>.mk -> avium_<device>.mk and update product targets
    local mk_file mk_dir mk_base new_mk
    while IFS= read -r -d '' mk_file; do
        mk_dir="$(dirname "$mk_file")"
        mk_base="$(basename "$mk_file")"
        new_mk="${mk_dir}/avium_${mk_base#lineage_}"
        if [ ! -e "$new_mk" ]; then
            mv "$mk_file" "$new_mk"
            echo -e "${GREEN}Renamed ${mk_file} -> ${new_mk}${RESET}"
        fi
    done < <(find "$dt" -path '*/.git' -prune -o -type f -name "lineage_*.mk" -print0)

    # Update PRODUCT_NAME and lineage_*.mk references inside makefiles
    find "$dt" -path '*/.git' -prune -o -type f -name "*.mk" -print0 | \
        xargs -0 -r sed -i -E \
            -e 's#^([[:space:]]*PRODUCT_NAME[[:space:]]*[:?]?=[[:space:]]*)lineage_#\1avium_#g' \
            -e 's#(^|[[:space:]/,])lineage_([A-Za-z0-9_.$()-]+\.mk)#\1avium_\2#g'

    # Update COMMON_LUNCH_CHOICES in AndroidProducts.mk
    find "$dt" -path '*/.git' -prune -o -type f -name "AndroidProducts.mk" -print0 | \
        xargs -0 -r sed -i -E \
            -e 's#(^|[[:space:]])lineage_([A-Za-z0-9_]+-)#\1avium_\2#g'

    # 3. Retarget LineageOS platform RRO overlays to Avium LosHalShim resource package
    find "$dt" -path '*/.git' -prune -o -type f -name "AndroidManifest.xml" -print0 | \
        xargs -0 -r sed -i \
            -e 's|android:targetPackage="lineageos\.platform"|android:targetPackage="org.avium.loshalshim.res"|g'

    echo -e "${GREEN}Adapted Lineage device tree in $dt to AviumUI (vendor/avium + avium_<device>).${RESET}"

    local excluded_matches
    excluded_matches=$({ grep -rlE --exclude-dir=.git \
        'org\.lineageos\.aperture|org\.lineageos\.lineageparts|lineage-sdk' \
        "$dt" 2>/dev/null || true; } | sort)
    if [ -n "$excluded_matches" ]; then
        echo -e "${YELLOW}Warning: Found references to excluded LineageOS targets in $dt (org.lineageos.aperture, org.lineageos.lineageparts, lineage-sdk):${RESET}"
        local match_file
        while IFS= read -r match_file; do
            echo -e "${YELLOW}  - ${match_file}${RESET}"
        done <<< "$excluded_matches"
        echo -e "${YELLOW}Please review and adapt or remove these references manually.${RESET}"
    fi
}

function merge_files() {
    merge_file_parts "packages/apps/DepthWallpaperHelper/DepthWallpaperHelper.apk"
    if [ -d "vendor/pixel/gms" ]; then
        local part0
        while IFS= read -r -d '' part0; do
            merge_file_parts "${part0%.00.part}"
        done < <(find "vendor/pixel/gms" -type f -name '*.00.part' -print0)
    fi
}

merge_files
