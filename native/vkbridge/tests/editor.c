/* What the app's "Vulkan driver editor" configures, checked through the driver: the version and the extensions listed.
 *   editor <driver.so> <want api minor> <want device extensions, ","-joined names that must be there> <names that must not be there> */
#include <dlfcn.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <vulkan/vulkan.h>
static int bad;
static int has(const VkExtensionProperties *p, uint32_t n, const char *name) { for (uint32_t i = 0; i < n; i++) if (!strcmp(p[i].extensionName, name)) return 1; return 0; }
int main(int argc, char **argv) {
    if (argc < 5) return 2;
    void *so = dlopen(argv[1], RTLD_NOW);
    if (!so) { printf("%s\n", dlerror()); return 1; }
    PFN_vkGetInstanceProcAddr gipa = (PFN_vkGetInstanceProcAddr)dlsym(so, "aemu_vkGetInstanceProcAddr");
    if (!gipa) { printf("no aemu_vkGetInstanceProcAddr\n"); return 1; }
#define F(n) PFN_##n n = (PFN_##n)gipa(inst, #n)
    VkInstance inst = 0;
    F(vkCreateInstance); F(vkEnumerateInstanceVersion); F(vkEnumerateInstanceExtensionProperties);
    VkApplicationInfo app = { VK_STRUCTURE_TYPE_APPLICATION_INFO }; app.apiVersion = VK_API_VERSION_1_3;
    VkInstanceCreateInfo ci = { VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO }; ci.pApplicationInfo = &app;
    if (vkCreateInstance(&ci, 0, &inst) != VK_SUCCESS) { printf("no instance\n"); return 1; }
    uint32_t v = 0; vkEnumerateInstanceVersion(&v);
    if ((int)VK_VERSION_MINOR(v) != atoi(argv[2])) { printf("instance version 1.%u, want 1.%s\n", VK_VERSION_MINOR(v), argv[2]); bad = 1; }
    PFN_vkEnumeratePhysicalDevices enumerate = (PFN_vkEnumeratePhysicalDevices)gipa(inst, "vkEnumeratePhysicalDevices");
    PFN_vkEnumerateDeviceExtensionProperties devexts = (PFN_vkEnumerateDeviceExtensionProperties)gipa(inst, "vkEnumerateDeviceExtensionProperties");
    PFN_vkGetPhysicalDeviceProperties props = (PFN_vkGetPhysicalDeviceProperties)gipa(inst, "vkGetPhysicalDeviceProperties");
    PFN_vkGetPhysicalDeviceFeatures2 feats = (PFN_vkGetPhysicalDeviceFeatures2)gipa(inst, "vkGetPhysicalDeviceFeatures2");
    VkPhysicalDevice pd = 0; uint32_t n = 1;
    enumerate(inst, &n, &pd);
    if (!pd) { printf("no device\n"); return 1; }
    VkPhysicalDeviceProperties pr; props(pd, &pr);
    if ((int)VK_VERSION_MINOR(pr.apiVersion) != atoi(argv[2])) { printf("device version 1.%u, want 1.%s\n", VK_VERSION_MINOR(pr.apiVersion), argv[2]); bad = 1; }
    static VkExtensionProperties e[128], ie[32]; uint32_t ne = 128, ni = 32;
    devexts(pd, 0, &ne, e); vkEnumerateInstanceExtensionProperties(0, &ni, ie);
    for (char *t = strtok(argv[3], ","); t; t = strtok(0, ",")) if (strcmp(t, "-") && !has(e, ne, t) && !has(ie, ni, t)) { printf("missing %s\n", t); bad = 1; }
    for (char *t = strtok(argv[4], ","); t; t = strtok(0, ",")) if (strcmp(t, "-") && (has(e, ne, t) || has(ie, ni, t))) { printf("listed but switched off: %s\n", t); bad = 1; }
    VkPhysicalDeviceVulkan13Features f13 = { VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_3_FEATURES };
    VkPhysicalDeviceTimelineSemaphoreFeatures tl = { VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_TIMELINE_SEMAPHORE_FEATURES, &f13 };
    VkPhysicalDeviceFeatures2 f2 = { VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2, &tl };
    feats(pd, &f2);
    if (atoi(argv[2]) < 3 && (f13.dynamicRendering || f13.synchronization2)) { printf("1.3 features on a 1.%s device\n", argv[2]); bad = 1; }
    if (atoi(argv[2]) < 2 && strstr(getenv("VKB_TEST_DEVOFF") ? getenv("VKB_TEST_DEVOFF") : "", "8000") && tl.timelineSemaphore) { printf("timeline feature on although switched off\n"); bad = 1; }
    printf("1.%s: %u device / %u instance extensions: %s\n", argv[2], ne, ni, bad ? "FAIL" : "ok");
    return bad;
}
