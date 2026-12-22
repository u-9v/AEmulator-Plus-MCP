// Debug-dump helpers only (used by `dumpsys`); built in so the HAL does not depend on libmemunreachable / libmediautils.
#include <string>
namespace android {
std::string GetUnreachableMemoryString(bool, unsigned int) { return "not available\n"; }
std::string dumpMemoryAddresses(unsigned int) { return "not available\n"; }
}
