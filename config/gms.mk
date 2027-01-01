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

# AviumUI GMS Configuration
#
# - WITH_GMS=false (default):
#     Vanilla build; GMS APEX stubs are enabled by default in gms_apex.mk
#     (set AVIUM_GMS_APEX_STUBS=false to disable).
# - WITH_GMS=true, WITH_GMS_LEGACY=false (default GMS mode):
#     Built-in full GMS APEX packages (org.avium.gms.core + org.avium.gms.apps)
#     configured in gms_apex.mk.
# - WITH_GMS=true, WITH_GMS_LEGACY=true (or WITH_GMS_LEGACY=true):
#     Traditional legacy Pixel GMS packages from vendor/pixel/gms.

ifeq ($(strip $(WITH_GMS_LEGACY)),true)
# Legacy Pixel GMS bundles LatinIMEGooglePrebuilt directly
TARGET_INCLUDE_GOOGLEIME := false
TARGET_GOOGLEIME_OVERRIDE_IME := false

# Check if legacy GMS repositories exist
MISSING_DIRS :=
ifeq ($(wildcard vendor/pixel/gms),)
MISSING_DIRS += vendor/pixel/gms
endif
ifeq ($(wildcard vendor/pixel/clocks),)
MISSING_DIRS += vendor/pixel/clocks
endif
ifeq ($(wildcard vendor/pixel/sounds),)
MISSING_DIRS += vendor/pixel/sounds
endif

ifneq ($(strip $(MISSING_DIRS)),)
$(warning Missing required legacy GMS directories: $(MISSING_DIRS))
$(warning Run 'avium get_gms' to sync them, or unset WITH_GMS_LEGACY to use Built-in GMS APEX.)
$(error Aborting due to missing required legacy GMS repositories)
endif

# Traditional Pixel GMS
$(call inherit-product, vendor/pixel/gms/products/gms.mk)
endif # WITH_GMS_LEGACY

# Pixel Clocks / Sounds / GSans (loaded automatically when synced)
$(call inherit-product-if-exists, vendor/pixel/clocks/products/clocks.mk)
$(call inherit-product-if-exists, vendor/pixel/sounds/products/sounds.mk)
$(call inherit-product-if-exists, vendor/pixel/gsans/products/gsans.mk)
