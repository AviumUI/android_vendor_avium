# Inherit common mobile Avium stuff
$(call inherit-product, vendor/avium/config/common_mobile.mk)

PRODUCT_SIZE := full

# Include GoogleSansFlex font if present
$(call inherit-product-if-exists, external/google-fonts/google-sans-flex/fonts.mk)
$(call inherit-product-if-exists, vendor/pixel/gsans/products/gsans.mk)
