/* 
 * Copyright (C) 2025 The AviumUI Project
 * 
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * 
 *      http://www.apache.org/licenses/LICENSE-2.0
 * 
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

#pragma once

#include <string>
#include <cstdint>
#include <sys/types.h>
#include <map>

namespace avium {
namespace utils {

// Resource names: 1..64 ASCII letters, digits, underscore or hyphen.
bool IsValidResourceName(const std::string& name);
// Even-length hex text; empty is valid (e.g. an absent salt).
bool IsHexString(const std::string& value);
// Positive length within [0, available), with overflow-safe bounds checks.
bool IsRangeWithin(int64_t offset, int64_t length, int64_t available);
// Returns zero if the block device cannot be opened or queried.
uint64_t GetBlockDeviceSize(const std::string& path);
// Scan process mount namespaces; unreadable mountinfo is treated as busy.
bool IsBlockDeviceMounted(dev_t device);
// Returns true for kernel holders or an inspection error.
bool HasBlockDeviceHolders(const std::string& path);


// replace the line starting with like "input=" in the given file with a new value
bool ReplaceInputLine(const std::string& input, 
                      const std::string& new_value,
                      const std::string& path);

// read config file and parse key-value pairs into a map
std::map<std::string, std::string> ParseConfigFile(const std::string& config_path);

// check if a given key is enabled in the config map
bool IsEnabled(const std::map<std::string, std::string>& config, 
               const std::string& key,
               bool default_value);

// get the value of a given key in the config map
std::string GetConfigValue(const std::map<std::string, std::string>& config,
                           const std::string& key,
                           const std::string& default_value);

// get SELinux status from boot parameters
std::string SELinuxStatusFromBoot();

// get SELinux status using SELinux API
std::string GetSELinuxStatusFromApi();

// get kernel log as a string
std::string GetKmsg();

}  // namespace utils
}  // namespace avium