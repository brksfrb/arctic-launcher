// Describes the device's Vulkan driver in the game log before a Zink start. Zink (Mesa's
// OpenGL on Vulkan) needs more of a Vulkan driver than Android requires of one, and when it
// refuses a driver the game only reports "no OpenGL context". With this, one log from a
// player's device says which GPU and driver it is and which of the features Zink uses for
// desktop OpenGL are there. It only reads; nothing here changes how the game starts.
#include "arctic_runtime.h"

#include <dlfcn.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <vulkan/vulkan.h>

// Device extensions Zink uses to provide desktop OpenGL 3.3. A missing one is not always
// fatal (Zink emulates some); the list is here so a failed start can be explained.
static const char *const WANTED[] = {
    "VK_KHR_maintenance1",          "VK_KHR_create_renderpass2",     "VK_KHR_imageless_framebuffer",
    "VK_KHR_timeline_semaphore",    "VK_KHR_dynamic_rendering",      "VK_EXT_custom_border_color",
    "VK_EXT_provoking_vertex",      "VK_EXT_line_rasterization",     "VK_EXT_transform_feedback",
    "VK_EXT_conditional_rendering", "VK_EXT_depth_clip_enable",      "VK_EXT_vertex_attribute_divisor",
    "VK_EXT_scalar_block_layout",   "VK_EXT_extended_dynamic_state", "VK_KHR_push_descriptor",
    "VK_EXT_4444_formats",          "VK_KHR_sampler_mirror_clamp_to_edge",
};

#define VK_FN(lib, name) PFN_##name name = (PFN_##name)dlsym(lib, #name)

void arctic_vk_probe(arctic_log_fn log) {
    void *lib = dlopen("libvulkan.so", RTLD_NOW | RTLD_LOCAL);
    if (!lib) {
        log("Vulkan: this device has no Vulkan loader (%s). Zink can't run without Vulkan.", dlerror());
        return;
    }
    VK_FN(lib, vkCreateInstance);
    VK_FN(lib, vkDestroyInstance);
    VK_FN(lib, vkEnumeratePhysicalDevices);
    VK_FN(lib, vkGetPhysicalDeviceProperties);
    VK_FN(lib, vkGetPhysicalDeviceFeatures);
    VK_FN(lib, vkEnumerateDeviceExtensionProperties);
    VK_FN(lib, vkEnumerateInstanceVersion);  // Vulkan 1.1 loaders only
    if (!vkCreateInstance || !vkDestroyInstance || !vkEnumeratePhysicalDevices || !vkGetPhysicalDeviceProperties ||
        !vkGetPhysicalDeviceFeatures || !vkEnumerateDeviceExtensionProperties) {
        log("Vulkan: libvulkan.so lacks the basic Vulkan functions");
        return;
    }
    uint32_t loader = VK_API_VERSION_1_0;
    if (vkEnumerateInstanceVersion) vkEnumerateInstanceVersion(&loader);

    VkApplicationInfo app = {.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO,
                             .pApplicationName = "Arctic Launcher",
                             .apiVersion = VK_API_VERSION_1_0};
    VkInstanceCreateInfo info = {.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO, .pApplicationInfo = &app};
    VkInstance instance = VK_NULL_HANDLE;
    VkResult r = vkCreateInstance(&info, NULL, &instance);
    if (r != VK_SUCCESS) {
        log("Vulkan: vkCreateInstance failed (%d)", (int)r);
        return;
    }
    VkPhysicalDevice devices[4];
    uint32_t count = 4;
    r = vkEnumeratePhysicalDevices(instance, &count, devices);
    if ((r != VK_SUCCESS && r != VK_INCOMPLETE) || count == 0) {
        log("Vulkan: no GPU reported by the Vulkan driver (%d)", (int)r);
        vkDestroyInstance(instance, NULL);
        return;
    }
    for (uint32_t d = 0; d < count; d++) {
        VkPhysicalDeviceProperties p;
        VkPhysicalDeviceFeatures f;
        vkGetPhysicalDeviceProperties(devices[d], &p);
        vkGetPhysicalDeviceFeatures(devices[d], &f);
        log("Vulkan GPU %u: %s, Vulkan %u.%u.%u (loader %u.%u), vendor 0x%04x, device 0x%04x, driver 0x%x", d,
            p.deviceName, VK_VERSION_MAJOR(p.apiVersion), VK_VERSION_MINOR(p.apiVersion),
            VK_VERSION_PATCH(p.apiVersion), VK_VERSION_MAJOR(loader), VK_VERSION_MINOR(loader), p.vendorID,
            p.deviceID, p.driverVersion);
        log("Vulkan features: geometryShader=%d tessellationShader=%d dualSrcBlend=%d logicOp=%d "
            "fillModeNonSolid=%d depthClamp=%d depthBiasClamp=%d independentBlend=%d shaderClipDistance=%d "
            "shaderCullDistance=%d samplerAnisotropy=%d multiDrawIndirect=%d drawIndirectFirstInstance=%d "
            "occlusionQueryPrecise=%d largePoints=%d wideLines=%d textureCompressionBC=%d imageCubeArray=%d "
            "sampleRateShading=%d",
            f.geometryShader, f.tessellationShader, f.dualSrcBlend, f.logicOp, f.fillModeNonSolid, f.depthClamp,
            f.depthBiasClamp, f.independentBlend, f.shaderClipDistance, f.shaderCullDistance, f.samplerAnisotropy,
            f.multiDrawIndirect, f.drawIndirectFirstInstance, f.occlusionQueryPrecise, f.largePoints, f.wideLines,
            f.textureCompressionBC, f.imageCubeArray, f.sampleRateShading);
        log("Vulkan limits: maxImageDimension2D=%u maxUniformBufferRange=%u maxBoundDescriptorSets=%u "
            "maxPerStageDescriptorSamplers=%u maxVertexInputAttributes=%u maxColorAttachments=%u",
            p.limits.maxImageDimension2D, p.limits.maxUniformBufferRange, p.limits.maxBoundDescriptorSets,
            p.limits.maxPerStageDescriptorSamplers, p.limits.maxVertexInputAttributes, p.limits.maxColorAttachments);

        uint32_t n = 0;
        vkEnumerateDeviceExtensionProperties(devices[d], NULL, &n, NULL);
        VkExtensionProperties *ext = n ? calloc(n, sizeof *ext) : NULL;
        if (ext && vkEnumerateDeviceExtensionProperties(devices[d], NULL, &n, ext) != VK_SUCCESS) n = 0;
        char missing[1024] = "";
        int have = 0;
        const int wanted = (int)(sizeof WANTED / sizeof *WANTED);
        for (int w = 0; w < wanted; w++) {
            int found = 0;
            for (uint32_t i = 0; ext && i < n && !found; i++) found = !strcmp(ext[i].extensionName, WANTED[w]);
            if (found) {
                have++;
            } else {
                size_t used = strlen(missing);
                snprintf(missing + used, sizeof missing - used, "%s%s", used ? " " : "", WANTED[w]);
            }
        }
        log("Vulkan extensions: %u in all; %d of the %d Zink uses for OpenGL 3.3%s%s", n, have, wanted,
            *missing ? "; not listed (some are part of newer Vulkan versions or emulated): " : "", missing);
        free(ext);
    }
    vkDestroyInstance(instance, NULL);
}
