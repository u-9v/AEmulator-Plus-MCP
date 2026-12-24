/* android::statusToString: in the libutils of Android 15+, which aosp-mirror-neo's system_core branches no longer carry */
#pragma once
#ifdef __cplusplus
#include <string>
#include <utils/Errors.h>
namespace android { inline std::string statusToString(status_t s) { return std::to_string(s); } }
#endif
