#
# Global Avium SELinux policy
# Delegates LineageOS common/qcom policy to device/lineage/sepolicy to avoid duplicate definitions.
#
ifndef AVIUM_SEPOLICY_INCLUDED
AVIUM_SEPOLICY_INCLUDED := true

ifneq ($(wildcard device/lineage/sepolicy/common/sepolicy.mk),)
ifeq (,$(filter device/lineage/sepolicy/common/public,$(SYSTEM_EXT_PUBLIC_SEPOLICY_DIRS)))
include device/lineage/sepolicy/common/sepolicy.mk
endif
endif

ifeq ($(BOARD_USES_QCOM_HARDWARE),true)
ifneq ($(wildcard device/lineage/sepolicy/qcom/sepolicy.mk),)
ifeq (,$(filter device/lineage/sepolicy/qcom/private,$(SYSTEM_EXT_PRIVATE_SEPOLICY_DIRS)))
include device/lineage/sepolicy/qcom/sepolicy.mk
endif
endif
endif

SYSTEM_EXT_PUBLIC_SEPOLICY_DIRS += \
    vendor/avium/sepolicy/common/public

SYSTEM_EXT_PRIVATE_SEPOLICY_DIRS += \
    vendor/avium/sepolicy/common/private

endif
