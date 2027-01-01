# Legacy GMS comms suite
ifeq ($(strip $(WITH_GMS_LEGACY)),true)
WITH_GMS_COMMS_SUITE := true
endif

# Telephony packages
PRODUCT_PACKAGES += \
    Stk

ifeq ($(if $(filter true,$(WITH_GMS) $(WITH_GMS_LEGACY)),$(wildcard vendor/pixel/sounds)),)
# Default ringtone
PRODUCT_PRODUCT_PROPERTIES += \
    ro.config.ringtone=Orion.ogg
endif

# Tethering - allow without requiring a provisioning app
PRODUCT_PRODUCT_PROPERTIES += \
    net.tethering.noprovisioning=true

# Disable mobile data by default
PRODUCT_PRODUCT_PROPERTIES += \
    ro.com.android.mobiledata=false
