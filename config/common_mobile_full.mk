# Inherit common mobile Avium stuff
$(call inherit-product, vendor/avium/config/common_mobile.mk)

PRODUCT_SIZE := full

# Include GoogleSansFlex font if present (skip when vendor/pixel/gsans already ships it)
ifeq ($(wildcard vendor/pixel/gsans/products/gsans.mk),)
$(call inherit-product-if-exists, external/google-fonts/google-sans-flex/fonts.mk)
endif
