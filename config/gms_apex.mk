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

# Installable GMS APEX stub infrastructure for non-GMS builds.
# Requires out-of-tree rotated signing keys in AVIUM_GMS_APEX_KEYS_DIR
# (default: vendor/avium-priv/keys/gms_apex containing org.avium.gms.{pem,avbpubkey,pk8,x509.pem}
# and an Android.bp defining org.avium.gms.key + org.avium.gms.certificate).
AVIUM_GMS_APEX_STUBS ?= true
AVIUM_GMS_APEX_KEYS_DIR ?= $(firstword $(wildcard vendor/avium-priv/keys/gms_apex))

ifneq ($(strip $(WITH_GMS)),true)
ifneq ($(strip $(AVIUM_GMS_APEX_STUBS)),false)
ifneq ($(strip $(AVIUM_GMS_APEX_KEYS_DIR)),)
ifneq ($(wildcard $(AVIUM_GMS_APEX_KEYS_DIR)/org.avium.gms.avbpubkey),)
$(call soong_config_set_bool,avium_gms_apex,enabled,true)

PRODUCT_PACKAGES +=     org.avium.gms.core     org.avium.gms.apps

PRODUCT_COPY_FILES +=     $(AVIUM_GMS_APEX_KEYS_DIR)/org.avium.gms.avbpubkey:$(TARGET_COPY_OUT_PRODUCT)/etc/brand_new_apex/org.avium.gms.avbpubkey

PRODUCT_SYSTEM_PROPERTIES +=     apexd.config.brand_new_apex=true

PRODUCT_ARTIFACT_PATH_REQUIREMENT_SYSPROP_ALLOWED_LIST +=     apexd.config.brand_new_apex
endif
endif
endif
endif
