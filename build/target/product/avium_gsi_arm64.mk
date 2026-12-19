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
PRODUCT_SYSTEM_EXT_PROPERTIES += \
    persist.sys.usb.config=adb
endif

include vendor/avium/build/target/product/avium_generic_target.mk

PRODUCT_USE_DYNAMIC_PARTITION_SIZE := true

TARGET_NO_KERNEL_OVERRIDE := true

PRODUCT_NAME := avium_gsi_arm64
PRODUCT_DEVICE := generic_arm64

PRODUCT_ENFORCE_ARTIFACT_PATH_REQUIREMENTS :=
PRODUCT_INSTALL_DEBUG_POLICY_TO_SYSTEM_EXT :=
