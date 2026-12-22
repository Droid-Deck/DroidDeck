#include <dlfcn.h>
#include <signal.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

typedef void (*function)(void);
typedef function (*get_proc)(void *, const char *);
typedef void (*get_properties)(void *, uint32_t *);

static get_properties properties, properties2;

static function driver(const char *name)
{
	static void *library;
	if (!library)
		library = dlopen(getenv("CAP_DRIVER"), RTLD_NOW);
	return (function)dlsym(library, name);
}

static void cap(uint32_t *version)
{
	const uint32_t limit = (1u << 22) | ((uint32_t)atoi(getenv("CAP_MINOR")) << 12) | 0xfff;
	if (getenv("CAP_SIGNAL"))
		raise(atoi(getenv("CAP_SIGNAL")));
	if (*version > limit)
		*version = limit;
}

static void capped_properties(void *device, uint32_t *out)
{
	properties(device, out);
	cap(out);
}

static void capped_properties2(void *device, uint32_t *out)
{
	properties2(device, out);
	cap(out + 4);
}

static function wrap(const char *name, function found)
{
	if (found && !strcmp(name, "vkGetPhysicalDeviceProperties"))
	{
		properties = (get_properties)found;
		return (function)capped_properties;
	}
	if (found && (!strcmp(name, "vkGetPhysicalDeviceProperties2") || !strcmp(name, "vkGetPhysicalDeviceProperties2KHR")))
	{
		properties2 = (get_properties)found;
		return (function)capped_properties2;
	}
	return found;
}

int32_t vk_icdNegotiateLoaderICDInterfaceVersion(uint32_t *version)
{
	return ((int32_t (*)(uint32_t *))driver("vk_icdNegotiateLoaderICDInterfaceVersion"))(version);
}

function vk_icdGetInstanceProcAddr(void *instance, const char *name)
{
	return wrap(name, ((get_proc)driver("vk_icdGetInstanceProcAddr"))(instance, name));
}

function vk_icdGetPhysicalDeviceProcAddr(void *instance, const char *name)
{
	return wrap(name, ((get_proc)driver("vk_icdGetPhysicalDeviceProcAddr"))(instance, name));
}
