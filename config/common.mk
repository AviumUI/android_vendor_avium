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

# Allow vendor/extra to override any property by setting it first
$(call inherit-product-if-exists, vendor/extra/product.mk)

# Exclude repos from bp scanning
PRODUCT_SOURCE_ROOT_DIRS += -kernel/platform
PRODUCT_SOURCE_ROOT_DIRS += -prebuilts/misc/protobuf_vendorcompat

# Allow vendor prebuilt repos to exclude themselves from bp scanning
-include $(sort $(wildcard vendor/*/*/exclude-bp.mk))

PRODUCT_BRAND ?= AviumUI
AVIUM_BUILD := $(patsubst lineage_%,%,$(patsubst avium_%,%,$(or $(AVIUM_BUILD),$(LINEAGE_BUILD),$(TARGET_PRODUCT))))
LINEAGE_BUILD := $(patsubst lineage_%,%,$(patsubst avium_%,%,$(or $(LINEAGE_BUILD),$(AVIUM_BUILD))))

ifeq ($(PRODUCT_GMS_CLIENTID_BASE),)
PRODUCT_PRODUCT_PROPERTIES += \
    ro.com.google.clientidbase=android-google
else
PRODUCT_PRODUCT_PROPERTIES += \
    ro.com.google.clientidbase=$(PRODUCT_GMS_CLIENTID_BASE)
endif

ifeq ($(TARGET_BUILD_VARIANT),eng)
# Disable ADB authentication
PRODUCT_SYSTEM_EXT_PROPERTIES += ro.adb.secure=0
else
ifdef WITH_ADB_INSECURE
PRODUCT_SYSTEM_EXT_PROPERTIES += ro.adb.secure=0
else
PRODUCT_SYSTEM_EXT_PROPERTIES += ro.adb.secure=1
PRODUCT_NOT_DEBUGGABLE_IN_USERDEBUG := true
endif
# Disable extra StrictMode features on all non-engineering builds
PRODUCT_PRODUCT_PROPERTIES += persist.sys.strictmode.disable=true
endif

# Enable SIP+VoIP on all targets
PRODUCT_COPY_FILES += \
    frameworks/native/data/etc/android.software.sip.voip.xml:$(TARGET_COPY_OUT_PRODUCT)/etc/permissions/android.software.sip.voip.xml

# Enable wireless Xbox 360 controller support
PRODUCT_COPY_FILES += \
    frameworks/base/data/keyboards/Vendor_045e_Product_028e.kl:$(TARGET_COPY_OUT_PRODUCT)/usr/keylayout/Vendor_045e_Product_0719.kl

# Enforce privapp-permissions whitelist (relaxed on GSI builds)
ifneq ($(BUILDING_GSI),true)
PRODUCT_PRODUCT_PROPERTIES += \
    ro.control_privapp_permissions=enforce
endif

# Do not include art debug targets
PRODUCT_ART_TARGET_INCLUDE_DEBUG_BUILD := false
PRODUCT_MINIMIZE_JAVA_DEBUG_INFO := true
WITH_DEXPREOPT_DEBUG_INFO ?= false

# Optional fast local dev build mode (opt-in: AVIUM_FAST_DEV_BUILD=true)
# Keep SYSTEMUI_OPTIMIZE_JAVA enabled (default true): Android 17 PlatformComposeCore
# declares required_downstream_optimization for SystemUI. To skip SystemUI R8 locally,
# pass DISABLE_JAVA_OPTIMIZE_REQUIREMENTS=true SYSTEMUI_OPTIMIZE_JAVA=false.
ifeq ($(AVIUM_FAST_DEV_BUILD),true)
WITH_DEXPREOPT_BOOT_IMG_AND_SYSTEM_SERVER_ONLY ?= true
SYSTEM_OPTIMIZE_JAVA := false
endif

# Whole-program R8 Java optimizations
SYSTEM_OPTIMIZE_JAVA ?= true
SYSTEMUI_OPTIMIZE_JAVA ?= true

# Disable vendor restrictions for Lineage device trees
PRODUCT_RESTRICT_VENDOR_FILES := false

# Bootanimation
TARGET_SCREEN_WIDTH ?= 1080
TARGET_SCREEN_HEIGHT ?= 1920
PRODUCT_PACKAGES += \
    bootanimation.zip \
    bootanimation-dark.zip

# Storage manager
PRODUCT_PRODUCT_PROPERTIES += \
    ro.storage_manager.enabled=true

# SystemUI dexpreopt
PRODUCT_DEXPREOPT_SPEED_APPS += \
    SystemUI \
    AviumSystemUI

PRODUCT_PRODUCT_PROPERTIES += \
    dalvik.vm.systemuicompilerfilter=speed

# SetupWizard theme on Vanilla and Built-in GMS APEX builds (disabled in legacy GMS)
ifneq ($(strip $(WITH_GMS_LEGACY)),true)
PRODUCT_PRODUCT_PROPERTIES += \
    setupwizard.theme=glif_expressive \
    setupwizard.feature.day_night_mode_enabled=true
endif

ifneq ($(TARGET_BUILD_VARIANT),user)
PRODUCT_PRODUCT_PROPERTIES += \
    ro.ota.allow_downgrade=true
endif

# Extra CLI tools commonly expected
PRODUCT_PACKAGES += \
    curl \
    getcap \
    setcap

PRODUCT_ARTIFACT_PATH_REQUIREMENT_ALLOWED_LIST += \
    system/bin/curl \
    system/bin/getcap \
    system/bin/setcap

# Include AviumUI configuration
$(call inherit-product, vendor/avium/config/avium.mk)

# GMS APEX (stubs by default on Vanilla; built-in full APEX when WITH_GMS=true)
$(call inherit-product, vendor/avium/config/gms_apex.mk)
