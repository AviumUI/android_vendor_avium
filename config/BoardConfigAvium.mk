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

ifndef AVIUM_BOARD_CONFIG_INCLUDED
AVIUM_BOARD_CONFIG_INCLUDED := true

# Recovery
BOARD_USES_FULL_RECOVERY_IMAGE ?= true

include vendor/avium/config/BoardConfigKernel.mk
include vendor/avium/config/BoardConfigReservedSize.mk

ifeq ($(BOARD_USES_QCOM_HARDWARE),true)
    -include hardware/qcom-caf/common/BoardConfigQcom.mk
    include vendor/avium/build/core/qcom_target.mk
endif

include vendor/avium/config/BoardConfigSoong.mk

endif
