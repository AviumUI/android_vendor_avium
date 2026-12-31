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

$(call inherit-product, device/generic/common/gsi_arm64.mk)

$(call inherit-product, $(SRC_TARGET_DIR)/product/full_base_telephony.mk)

ifneq ($(TARGET_BUILD_VARIANT),user)
WITH_ADB_INSECURE := true
# Place ADB and debuggable overrides in /product/etc/build.prop, which init loads
# AFTER /vendor/build.prop and /odm/etc/build.prop, so stock user vendor props
# cannot silence ADB on first boot.
PRODUCT_PRODUCT_PROPERTIES += \
    ro.adb.secure=0 \
    ro.debuggable=1 \
    persist.sys.usb.config=adb
endif

include vendor/avium/build/target/product/avium_generic_target.mk

# Explicitly include extra VNDK APEX snapshots in PRODUCT_PACKAGES so Soong
# partial analysis builds and installs com.android.vndk.v31..v34.apex even
# when USE_SOONG_DEFINED_SYSTEM_IMAGE := false (Kati-built system.img).
PRODUCT_PACKAGES += \
    com.android.vndk.v31 \
    com.android.vndk.v32 \
    com.android.vndk.v33 \
    com.android.vndk.v34

# Relax privapp-permissions enforcement to log on GSI so stock vendor overlays
# or cross-device mismatches do not crash-loop system_server before boot.
PRODUCT_PRODUCT_PROPERTIES += \
    ro.control_privapp_permissions=log

PRODUCT_USE_DYNAMIC_PARTITION_SIZE := true

TARGET_NO_KERNEL_OVERRIDE := true

PRODUCT_NAME := avium_gsi_arm64
PRODUCT_DEVICE := generic_arm64

PRODUCT_ENFORCE_ARTIFACT_PATH_REQUIREMENTS :=
