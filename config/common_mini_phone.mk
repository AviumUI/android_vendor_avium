# Inherit mobile mini common Avium stuff
$(call inherit-product, vendor/avium/config/common_mobile_mini.mk)

PRODUCT_PRODUCT_PROPERTIES += \
    ro.support_one_handed_mode?=true

$(call inherit-product, vendor/avium/config/telephony.mk)
