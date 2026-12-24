/*
 * The subset of <android-base/logging.h> that the sensors@1.0 implementation uses, on liblog alone (build.py, API 30).
 * android::base::LogMessage is not the same symbol on every Android 11 libbase: with AOSP's header the impl imported a
 * constructor the firmware's libbase did not export (MIUI 12.5), dlopen failed, ISensors was never registered and
 * system_server's main thread waited for the sensor service until the Watchdog killed it.
 */
#pragma once

#include <android/log.h>
#include <stdlib.h>
#include <string.h>

namespace aemu {
struct Log {
    int priority;
    char text[256];
    explicit Log(int p) : priority(p) { text[0] = 0; }
    Log& operator<<(const char* s) {
        strlcat(text, s ? s : "(null)", sizeof(text));
        return *this;
    }
    ~Log() {
        __android_log_write(priority, LOG_TAG, text);
        if (priority == ANDROID_LOG_FATAL) abort();
    }
};
}  // namespace aemu

#define LOG(severity) ::aemu::Log(ANDROID_LOG_##severity)
#define CHECK(x) \
    do { if (!(x)) ::aemu::Log(ANDROID_LOG_FATAL) << "Check failed: " #x; } while (0)
#define CHECK_EQ(a, b) CHECK((a) == (b))
#define CHECK_GE(a, b) CHECK((a) >= (b))
