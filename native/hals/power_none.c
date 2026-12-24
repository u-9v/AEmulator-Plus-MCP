/*
 * power.default for a guest with no power HAL: power hints are accepted and ignored (there is no governor to tell).
 * A legacy hw_module_t (hardware/power.h) with no functions but init / setInteractive / powerHint.
 */
#include <hardware/hardware.h>
#include <hardware/power.h>

static void p_init(struct power_module *m) { (void)m; }
static void p_interactive(struct power_module *m, int on) { (void)m; (void)on; }
static void p_hint(struct power_module *m, power_hint_t h, void *d) { (void)m; (void)h; (void)d; }
static struct hw_module_methods_t p_methods = { 0 };

__attribute__((visibility("default"))) struct power_module HAL_MODULE_INFO_SYM = {
    .common = { .tag = HARDWARE_MODULE_TAG, .module_api_version = POWER_MODULE_API_VERSION_0_2,
                .hal_api_version = HARDWARE_HAL_API_VERSION, .id = POWER_HARDWARE_MODULE_ID,
                .name = "AEmulator power (none)", .author = "AEmulator", .methods = &p_methods },
    .init = p_init, .setInteractive = p_interactive, .powerHint = p_hint,
};
