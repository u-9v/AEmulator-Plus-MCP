// audio's Device::debug() calls libmediautils' dumpMemoryAddresses (a leak report in dumpsys). That library is not one a
// firmware is sure to have, and needs libmemunreachable: report nothing instead.
#include <string>
namespace android { std::string dumpMemoryAddresses(size_t) { return ""; } }
