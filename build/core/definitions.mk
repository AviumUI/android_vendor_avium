#
# Avium / Lineage-compatible build macros
#
define uniq
$(if $1,$(firstword $1) $(call uniq,$(filter-out $(firstword $1),$1)))
endef

# Include board/platform macros (is-board-platform, is-board-platform-in-list, etc.)
include vendor/avium/build/core/utils.mk
