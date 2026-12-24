/* libmemunreachable is not part of the vendor side: the audio HAL only uses it in its debug dump */
#pragma once
#include <string>
namespace android {
inline std::string GetUnreachableMemoryString(bool contents = false, size_t limit = 100) { (void)contents; (void)limit; return std::string(); }
}
