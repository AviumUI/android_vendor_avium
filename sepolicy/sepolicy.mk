#
# Global Avium SELinux policy
# Delegates LineageOS common/qcom policy to device/lineage/sepolicy to avoid duplicate definitions.
# On GSI builds (BUILDING_GSI=true), skip device/lineage/sepolicy so system_ext_sepolicy.cil does
# not re-declare types (e.g. xtra_control_prop, vendor_persist_nfc_prop, udf, iso9660) that stock
# OEM/QCOM vendor_sepolicy.cil already defines, which would abort secilc during second-stage init.
#
ifndef AVIUM_SEPOLICY_INCLUDED
AVIUM_SEPOLICY_INCLUDED := true

ifneq ($(BUILDING_GSI),true)
ifneq ($(wildcard device/lineage/sepolicy/common/sepolicy.mk),)
ifeq (,$(filter device/lineage/sepolicy/common/public,$(SYSTEM_EXT_PUBLIC_SEPOLICY_DIRS)))
include device/lineage/sepolicy/common/sepolicy.mk
endif
endif

SYSTEM_EXT_PRIVATE_SEPOLICY_DIRS += \
    vendor/avium/sepolicy/lineage/private

ifeq ($(BOARD_USES_QCOM_HARDWARE),true)
ifneq ($(wildcard device/lineage/sepolicy/qcom/sepolicy.mk),)
ifeq (,$(filter device/lineage/sepolicy/qcom/private,$(SYSTEM_EXT_PRIVATE_SEPOLICY_DIRS)))
include device/lineage/sepolicy/qcom/sepolicy.mk
endif
endif
endif
endif

SYSTEM_EXT_PUBLIC_SEPOLICY_DIRS += \
    vendor/avium/sepolicy/common/public

SYSTEM_EXT_PRIVATE_SEPOLICY_DIRS += \
    vendor/avium/sepolicy/common/private

endif
