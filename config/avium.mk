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

# AviumUI configuration file

# Build
# AVIUM_IS_OFFICIAL is a boolean flag to indicate
# whether the build is official or unofficial.
AVIUM_IS_OFFICIAL ?= false
# AVIUM_VERSION_APPEND_TIME_OF_DAY is a boolean flag to indicate
# whether to append time of day to the build date.
AVIUM_VERSION_APPEND_TIME_OF_DAY ?= false
# Maintainer
# AVIUM_MAINTAINER is a string that represents the maintainer of the build.
AVIUM_MAINTAINER ?= Unknown

# Settings
# Soc model name
AVIUM_SETTINGS_SOC_MODEL_NAME ?= Unknown
# Device code name
AVIUM_SETTINGS_DEVICE_CODENAME ?= Unknown

# GMS
# Three GMS build modes are supported:
#   1. Vanilla + GMS APEX stubs (default): WITH_GMS=false (AVIUM_GMS_APEX_STUBS=true by default)
#   2. Built-in GMS APEX (default GMS):    WITH_GMS=true (WITH_GMS_LEGACY=false)
#   3. Traditional legacy GMS packages:    WITH_GMS=true WITH_GMS_LEGACY=true (or WITH_GMS_LEGACY=true)
WITH_GMS ?= false
WITH_GMS_LEGACY ?= false
ifeq ($(strip $(WITH_GMS_LEGACY)),true)
    WITH_GMS := true
endif
ifeq ($(strip $(WITH_GMS_LEGACY)),true)
    AVIUM_GMS_MODE := legacy
else ifeq ($(strip $(WITH_GMS)),true)
    AVIUM_GMS_MODE := apex
else
    AVIUM_GMS_MODE := vanilla
endif

# LatinIMEGooglePrebuilt
# Works on Vanilla and Built-in GMS APEX builds (disabled in legacy GMS builds).
TARGET_INCLUDE_GOOGLEIME ?= false
TARGET_GOOGLEIME_OVERRIDE_IME ?= false

# Spoof Props
# Set to true to enable spoofing fake props.
# For letting apps think they are running on a locked device.
AVIUM_FORCE_SET_FAKE_PROP ?= false

# Blur Effect
# The blur usually enabled on Android 16 QPR2.
# If the blur not enabled, set to true to force enable blur for SystemUI.
TARGET_FORCE_ENABLE_BLUR ?= false

# Include configs
$(call inherit-product, vendor/avium/config/gms.mk)
$(call inherit-product, vendor/avium/config/packages.mk)
$(call inherit-product, vendor/avium/config/overlay.mk)
$(call inherit-product, vendor/avium/config/version.mk)
$(call inherit-product, vendor/avium/config/soong_namespace.mk)
$(call inherit-product, vendor/avium/config/prop.mk)

# AviumUI init
PRODUCT_COPY_FILES += \
     vendor/avium/prebuilt/common/etc/init/init.avium.rc:$(TARGET_COPY_OUT_SYSTEM_EXT)/etc/init/init.avium.rc
