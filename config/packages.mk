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

# AviumUI extra packages configuration

# LatinIMEGoogle (Vanilla and Built-in GMS APEX; legacy GMS bundles Gboard)
ifneq ($(strip $(WITH_GMS_LEGACY)),true)
ifeq ($(TARGET_INCLUDE_GOOGLEIME), true)
    ifeq ($(TARGET_GOOGLEIME_OVERRIDE_IME), true)
        PRODUCT_PACKAGES += \
            LatinIMEGooglePrebuilt_Override
    else
        PRODUCT_PACKAGES += \
            LatinIMEGooglePrebuiltAvium
    endif
endif # TARGET_INCLUDE_GOOGLEIME
endif # WITH_GMS_LEGACY

# Standalone Avium SystemUI (overrides AOSP SystemUI)
PRODUCT_PACKAGES += \
    AviumSystemUI

# AviumUI Apps
PRODUCT_PACKAGES += \
    FeatureSettings \
    AviumSystemUITools \
    AviumUseful \
    MoonWidget \
    Via \
    AviumSetup \
    AviumLockscreenEdit \
    AviumSystemUIEX \
    AviumPermission \
    BtHelper \
    Note \
    AviumLyricBarCore \
    ColumbusService

ifneq ($(wildcard packages/apps/CatShare),)
PRODUCT_PACKAGES += CatShareForAvium
endif

ifneq ($(wildcard packages/apps/DepthWallpaperHelper),)
PRODUCT_PACKAGES += DepthWallpaperHelper
endif

ifneq ($(wildcard packages/apps/Starmoment),)
PRODUCT_PACKAGES += Starmoment
endif

ifneq ($(wildcard packages/apps/ScreenshotEdit),)
PRODUCT_PACKAGES += ScreenshotEdit
endif

# AviumUI MD3E Core Apps (native Compose MD3E apps overriding legacy AOSP apps)
PRODUCT_PACKAGES += \
    AviumCamera \
    AviumCalculator \
    AviumCalendar \
    AviumDialer \
    AviumMessaging \
    AviumContacts \
    AviumGallery \
    AviumClock \
    AviumRecorder \
    AviumMusic

# Avium Pop-Up View APEX
PRODUCT_PACKAGES += \
    com.avium.popupview

PRODUCT_APEX_SYSTEM_SERVER_JARS += \
    com.avium.popupview:service-avium-popupview

# Updater
ifeq ($(AVIUM_IS_OFFICIAL),true)
PRODUCT_PACKAGES += \
    Updater

PRODUCT_COPY_FILES += \
     vendor/avium/prebuilt/common/etc/init/init.avium-updater.rc:$(TARGET_COPY_OUT_SYSTEM_EXT)/etc/init/init.avium-updater.rc
endif

# App Clone Support
PRODUCT_COPY_FILES += \
    vendor/avium/prebuilt/common/etc/sysconfig/preinstalled-packages-platform-avium-product.xml:$(TARGET_COPY_OUT_PRODUCT)/etc/sysconfig/preinstalled-packages-platform-avium-product.xml

# DepthWallpaperHelper
PRODUCT_COPY_FILES += \
    vendor/avium/prebuilt/media/wallpaper/mask:$(TARGET_COPY_OUT_SYSTEM_EXT)/media/wallpaper/mask \
    vendor/avium/prebuilt/media/wallpaper/wallpaper:$(TARGET_COPY_OUT_SYSTEM_EXT)/media/wallpaper/wallpaper

PRODUCT_SYSTEM_EXT_PROPERTIES += persist.avium.depthwallpaper=0

# ParanoidSense
TARGET_FACE_UNLOCK_SUPPORTED ?= $(TARGET_SUPPORTS_64_BIT_APPS)

ifeq ($(TARGET_FACE_UNLOCK_SUPPORTED),true)
PRODUCT_PACKAGES += \
    ParanoidSense

PRODUCT_SYSTEM_EXT_PROPERTIES += \
    ro.face.sense_service=true

PRODUCT_COPY_FILES += \
    frameworks/native/data/etc/android.hardware.biometrics.face.xml:$(TARGET_COPY_OUT_SYSTEM_EXT)/etc/permissions/android.hardware.biometrics.face.xml
endif


# Avium LOS HAL Shim APEX
$(call inherit-product-if-exists, packages/modules/LosHalShim/loshalshim.mk)

# Standalone Avium Setup Wizard (Vanilla and Built-in GMS APEX builds)
ifneq ($(strip $(WITH_GMS_LEGACY)),true)
PRODUCT_PACKAGES += \
    AviumSetupWizard
endif
