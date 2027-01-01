#
# Copyright (C) 2026 The AviumUI Project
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

# AviumUI GMS APEX Configuration
#
# 1. Vanilla (WITH_GMS=false, default):
#    Installs v1 GMS APEX stubs (org.avium.gms.core + org.avium.gms.apps) by
#    default (set AVIUM_GMS_APEX_STUBS=false to disable):
#      a) If AVIUM_GMS_APEX_KEYS_DIR has org.avium.gms.avbpubkey + Android.bp,
#         builds v1 stubs from source signed with official release keys.
#      b) Else if AVIUM_GMS_APEX_PREBUILT_DIR has official pre-signed v1 stubs
#         (org.avium.gms.{core,apps}-stub.apex + Android.bp + org.avium.gms.avbpubkey,
#         downloaded via 'avium get_gms_apex --stubs'), installs those pre-signed stubs.
#      c) Else falls back to building v1 stubs with dev/test keys in
#         vendor/avium/apex/gms/dev_keys.
#
# 2. Built-in GMS APEX (WITH_GMS=true, WITH_GMS_LEGACY=false):
#    Installs full presigned org.avium.gms.core.apex + org.avium.gms.apps.apex from
#    AVIUM_GMS_APEX_PREBUILT_DIR (default: vendor/pixel/gms_apex or
#    vendor/avium/apex/gms/prebuilt). Run 'avium get_gms_apex' to download them.
#
# 3. Traditional legacy GMS (WITH_GMS_LEGACY=true):
#    Skips both GMS APEX stubs and prebuilt GMS APEXes (handled by gms.mk).

AVIUM_GMS_APEX_STUBS ?= true
AVIUM_GMS_APEX_KEYS_DIR ?= $(firstword $(wildcard vendor/avium-priv/keys/gms_apex))
AVIUM_GMS_APEX_PREBUILT_DIR ?= $(firstword $(wildcard vendor/pixel/gms_apex vendor/avium/apex/gms/prebuilt))

ifneq ($(strip $(WITH_GMS_LEGACY)),true)

ifeq ($(strip $(WITH_GMS)),true)
# Mode 2: Built-in full GMS APEX (default when WITH_GMS=true)
AVIUM_GMS_APEX_MISSING :=
ifeq ($(wildcard $(AVIUM_GMS_APEX_PREBUILT_DIR)/org.avium.gms.core.apex),)
AVIUM_GMS_APEX_MISSING += org.avium.gms.core.apex
endif
ifeq ($(wildcard $(AVIUM_GMS_APEX_PREBUILT_DIR)/org.avium.gms.apps.apex),)
AVIUM_GMS_APEX_MISSING += org.avium.gms.apps.apex
endif
ifeq ($(wildcard $(AVIUM_GMS_APEX_PREBUILT_DIR)/Android.bp),)
AVIUM_GMS_APEX_MISSING += Android.bp
endif

AVIUM_GMS_APEX_PUBKEY := $(firstword $(wildcard \
    $(AVIUM_GMS_APEX_KEYS_DIR)/org.avium.gms.avbpubkey \
    $(AVIUM_GMS_APEX_PREBUILT_DIR)/org.avium.gms.avbpubkey))
ifeq ($(strip $(AVIUM_GMS_APEX_PUBKEY)),)
AVIUM_GMS_APEX_MISSING += org.avium.gms.avbpubkey
endif

ifneq ($(strip $(AVIUM_GMS_APEX_MISSING)),)
$(warning Missing prebuilt GMS APEX files in '$(or $(AVIUM_GMS_APEX_PREBUILT_DIR),vendor/pixel/gms_apex)': $(AVIUM_GMS_APEX_MISSING))
$(warning Run 'avium get_gms_apex' to download prebuilt GMS APEX packages (or set AVIUM_GMS_APEX_PREBUILT_DIR).)
$(warning For traditional legacy GMS packages instead, build with WITH_GMS=true WITH_GMS_LEGACY=true.)
$(error Aborting due to missing prebuilt GMS APEX files)
endif

$(call soong_config_set_bool,avium_gms_apex,prebuilt,true)

PRODUCT_PACKAGES += \
    org.avium.gms.core.prebuilt \
    org.avium.gms.apps.prebuilt

PRODUCT_COPY_FILES += \
    $(AVIUM_GMS_APEX_PUBKEY):$(TARGET_COPY_OUT_PRODUCT)/etc/brand_new_apex/org.avium.gms.avbpubkey

PRODUCT_SYSTEM_PROPERTIES += \
    apexd.config.brand_new_apex=true

PRODUCT_ARTIFACT_PATH_REQUIREMENT_SYSPROP_ALLOWED_LIST += \
    apexd.config.brand_new_apex

PRODUCT_PRODUCT_PROPERTIES += \
    ro.opa.eligible_device=true

else
# Mode 1: Vanilla + GMS APEX stubs (enabled by default)
ifneq ($(strip $(AVIUM_GMS_APEX_STUBS)),false)

ifneq ($(and $(wildcard $(AVIUM_GMS_APEX_KEYS_DIR)/org.avium.gms.avbpubkey),$(wildcard $(AVIUM_GMS_APEX_KEYS_DIR)/Android.bp)),)
# 1a. Build v1 stubs from source using out-of-tree official signing keys
$(call soong_config_set_bool,avium_gms_apex,enabled,true)
$(call soong_config_set_bool,avium_gms_apex,use_priv_keys,true)
AVIUM_GMS_APEX_PUBKEY := $(AVIUM_GMS_APEX_KEYS_DIR)/org.avium.gms.avbpubkey

PRODUCT_PACKAGES += \
    org.avium.gms.core \
    org.avium.gms.apps

else ifneq ($(and $(wildcard $(AVIUM_GMS_APEX_PREBUILT_DIR)/org.avium.gms.core-stub.apex),$(wildcard $(AVIUM_GMS_APEX_PREBUILT_DIR)/org.avium.gms.apps-stub.apex),$(wildcard $(AVIUM_GMS_APEX_PREBUILT_DIR)/Android.bp),$(wildcard $(AVIUM_GMS_APEX_PREBUILT_DIR)/org.avium.gms.avbpubkey)),)
# 1b. Use official pre-signed v1 stubs (avium get_gms_apex --stubs)
$(info [Avium GMS APEX] Using official pre-signed v1 stubs from $(AVIUM_GMS_APEX_PREBUILT_DIR).)
$(call soong_config_set_bool,avium_gms_apex,prebuilt_stubs,true)
AVIUM_GMS_APEX_PUBKEY := $(AVIUM_GMS_APEX_PREBUILT_DIR)/org.avium.gms.avbpubkey

PRODUCT_PACKAGES += \
    org.avium.gms.core.stub_prebuilt \
    org.avium.gms.apps.stub_prebuilt

else
# 1c. Fallback to dev/test signing keys
$(info [Avium GMS APEX] AVIUM_GMS_APEX_KEYS_DIR and pre-signed stubs not found; using dev/test signing keys for GMS APEX stubs (run 'avium get_gms_apex --stubs' for official-key stubs).)
$(call soong_config_set_bool,avium_gms_apex,enabled,true)
AVIUM_GMS_APEX_PUBKEY := vendor/avium/apex/gms/dev_keys/org.avium.gms.dev.avbpubkey

PRODUCT_PACKAGES += \
    org.avium.gms.core \
    org.avium.gms.apps
endif

PRODUCT_COPY_FILES += \
    $(AVIUM_GMS_APEX_PUBKEY):$(TARGET_COPY_OUT_PRODUCT)/etc/brand_new_apex/org.avium.gms.avbpubkey

PRODUCT_SYSTEM_PROPERTIES += \
    apexd.config.brand_new_apex=true

PRODUCT_ARTIFACT_PATH_REQUIREMENT_SYSPROP_ALLOWED_LIST += \
    apexd.config.brand_new_apex
endif
endif # WITH_GMS

endif # WITH_GMS_LEGACY
