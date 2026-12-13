#
# Global Avium SELinux policy (with LineageOS device-tree compatibility macros & QCOM M4 defs)
#
ifndef AVIUM_SEPOLICY_INCLUDED
AVIUM_SEPOLICY_INCLUDED := true

SYSTEM_EXT_PUBLIC_SEPOLICY_DIRS += \
    vendor/avium/sepolicy/common/public

SYSTEM_EXT_PRIVATE_SEPOLICY_DIRS += \
    vendor/avium/sepolicy/common/private

ifeq ($(BOARD_USES_QCOM_HARDWARE),true)
include vendor/avium/sepolicy/qcom/sepolicy.mk
endif

endif
