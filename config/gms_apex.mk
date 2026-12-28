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
# Preinstalls lightweight v1 stubs and the brand-new APEX AVB public key so
# users can install or update org.avium.gms.core and org.avium.gms.apps APEX
# packages without reflashing the ROM.
AVIUM_GMS_APEX_STUBS ?= true

ifneq ($(strip $(WITH_GMS)),true)
ifneq ($(strip $(AVIUM_GMS_APEX_STUBS)),false)
PRODUCT_PACKAGES += \
    org.avium.gms.core \
    org.avium.gms.apps \
    org.avium.gms.brand_new_apex_pubkey

PRODUCT_SYSTEM_PROPERTIES += \
    apexd.config.brand_new_apex=true

PRODUCT_ARTIFACT_PATH_REQUIREMENT_SYSPROP_ALLOWED_LIST += \
    apexd.config.brand_new_apex
endif
endif
