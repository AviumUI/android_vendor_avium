#----------------------------------------------------------------------
# Generate device tree image (dt.img)
#----------------------------------------------------------------------
ifeq ($(strip $(BOARD_CUSTOM_BOOTIMG_MK)),)
ifeq ($(strip $(BOARD_KERNEL_SEPARATED_DT)),true)
INSTALLED_DTIMAGE_TARGET := $(PRODUCT_OUT)/dt.img

ifeq ($(strip $(BOARD_KERNEL_PREBUILT_DT)),)

ifeq ($(strip $(TARGET_CUSTOM_DTBTOOL)),)
DTBTOOL_NAME := dtbToolLineage
else
DTBTOOL_NAME := $(TARGET_CUSTOM_DTBTOOL)
endif

DTBTOOL := $(HOST_OUT_EXECUTABLES)/$(DTBTOOL_NAME)$(HOST_EXECUTABLE_SUFFIX)

ifeq ($(strip $(TARGET_CUSTOM_DTBTOOL)),)
# dtbToolLineage will search subdirectories
possible_dtb_dirs = $(KERNEL_OUT)/arch/$(KERNEL_ARCH)/boot/
else
# Most specific paths must come first in possible_dtb_dirs
possible_dtb_dirs = $(KERNEL_OUT)/arch/$(KERNEL_ARCH)/boot/dts/ $(KERNEL_OUT)/arch/$(KERNEL_ARCH)/boot/
endif

define build-dtimage-target
    $(call pretty,"Target dt image: $@")
    $(hide) dtb_dir=""; \
    for dir in $(possible_dtb_dirs); do \
        if [ -d "$$dir" ]; then \
            dtb_dir="$$dir"; \
            break; \
        fi; \
    done; \
    [ -n "$$dtb_dir" ] || { echo "Error: No DTB directory found in $(possible_dtb_dirs)" >&2; exit 1; }; \
    $(DTBTOOL) $(BOARD_DTBTOOL_ARGS) -o $@ -s $(BOARD_KERNEL_PAGESIZE) -p $(KERNEL_OUT)/scripts/dtc/ "$$dtb_dir" && \
    { printf '%s:' "$@"; \
      find "$${dtb_dir%/}" -type f -name '*.dtb' | LC_ALL=C sort | sed -e 's/[\\ #]/\\&/g' -e 's/^/ /' | tr -d '\n'; \
      printf '\n'; \
    } > "$@.d" && \
    chmod a+r $@
endef

ifeq ($(strip $(BOARD_KERNEL_LZ4C_DT)),true)
DT_RAW_IMAGE := $(PRODUCT_OUT)/obj/PACKAGING/dtimage_intermediates/dt.img
LZ4_DT_IMAGE := $(PRODUCT_OUT)/dt-lz4.img
DT_LZ4_TOOL := prebuilts/kernel-build-tools/$(HOST_OS)-x86/bin/lz4

$(DT_RAW_IMAGE): .KATI_DEPFILE := $(DT_RAW_IMAGE).d
$(DT_RAW_IMAGE): $(DTBTOOL) $(INSTALLED_KERNEL_TARGET)
	$(hide) mkdir -p $(dir $@)
	$(build-dtimage-target)

$(LZ4_DT_IMAGE): $(DT_RAW_IMAGE) $(DT_LZ4_TOOL)
	$(hide) $(DT_LZ4_TOOL) -9 < $< > $@

$(INSTALLED_DTIMAGE_TARGET): $(LZ4_DT_IMAGE) | $(ACP)
	$(hide) $(ACP) $< $@
	@echo "Made DT image: $@"
else
$(INSTALLED_DTIMAGE_TARGET): .KATI_DEPFILE := $(INSTALLED_DTIMAGE_TARGET).d
$(INSTALLED_DTIMAGE_TARGET): $(DTBTOOL) $(INSTALLED_KERNEL_TARGET)
	$(build-dtimage-target)
	@echo "Made DT image: $@"
endif

else

$(INSTALLED_DTIMAGE_TARGET) : $(BOARD_KERNEL_PREBUILT_DT) | $(ACP)
	$(transform-prebuilt-to-target)

endif # BOARD_KERNEL_PREBUILT_DT

ALL_DEFAULT_INSTALLED_MODULES += $(INSTALLED_DTIMAGE_TARGET)
ALL_MODULES.$(LOCAL_MODULE).INSTALLED += $(INSTALLED_DTIMAGE_TARGET)

.PHONY: dtimage
dtimage: $(INSTALLED_DTIMAGE_TARGET)


endif
endif
