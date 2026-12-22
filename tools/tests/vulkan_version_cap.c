#include <dlfcn.h>
#include <signal.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

typedef void (*function)(void);
typedef function (*get_proc)(void *, const char *);
typedef void (*get_properties)(void *, uint32_t *);

struct module_info
{
	uint32_t type;
	const void *next;
	uint32_t flags;
	size_t size;
	const uint32_t *code;
};

typedef int32_t (*create_module)(void *, const struct module_info *, const void *, uint64_t *);
typedef int32_t (*create_pipelines)(void *, uint64_t, uint32_t, const void *, const void *, uint64_t *);

static get_proc device_proc;
static create_module module;
static create_pipelines compute;
static get_properties properties, properties2, features2;

static function driver(const char *name)
{
	static void *library;
	if (!library)
		library = dlopen(getenv("CAP_DRIVER"), RTLD_NOW);
	return (function)dlsym(library, name);
}

static void fill_stderr(void)
{
	char line[192];
	ssize_t written = 1;
	for (int number = 0; number < 100000 && written > 0; number++)
	{
		memset(line, 'z', sizeof(line));
		for (int digit = 0, id = getpid() * 6 + number % 6; digit < 12; digit++, id /= 10)
			line[digit] = (char)('k' + id % 10);
		line[sizeof(line) - 1] = '\n';
		written = write(STDERR_FILENO, line, sizeof(line));
	}
}

static void cap(uint32_t *version)
{
	const uint32_t limit = (1u << 22) | ((uint32_t)atoi(getenv("CAP_MINOR")) << 12) | 0xfff;
	if (getenv("CAP_SIGNAL") && getenv("CAP_FILL_STDERR"))
		fill_stderr();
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

static void capped_features2(void *device, uint32_t *out)
{
	const int shader_float64 = 4 + 39;
	features2(device, out);
	if (getenv("CAP_NO_FLOAT64"))
		out[shader_float64] = 0;
}

static void record(const char *call, uint32_t value)
{
	const char *path = getenv("CAP_CALLS");
	FILE *file = path ? fopen(path, "a") : NULL;
	if (!file)
		return;
	fprintf(file, "%s %08x\n", call, value);
	fclose(file);
}

static int32_t recorded_module(void *device, const struct module_info *info, const void *allocator, uint64_t *out)
{
	uint32_t hash = 0;
	for (size_t i = 0; i < info->size / 4; i++)
		hash = hash * 31 + info->code[i];
	record("module", hash);
	return module(device, info, allocator, out);
}

static int32_t recorded_compute(void *device, uint64_t cache, uint32_t count, const void *infos, const void *allocator,
                                uint64_t *out)
{
	record("pipelines", count);
	return compute(device, cache, count, infos, allocator, out);
}

static function wrapped_device_proc(void *device, const char *name)
{
	function found = device_proc(device, name);
	if (found && !strcmp(name, "vkCreateShaderModule"))
	{
		module = (create_module)found;
		return (function)recorded_module;
	}
	if (found && !strcmp(name, "vkCreateComputePipelines"))
	{
		compute = (create_pipelines)found;
		return (function)recorded_compute;
	}
	return found;
}

static function wrap(const char *name, function found)
{
	if (found && !strcmp(name, "vkGetDeviceProcAddr"))
	{
		device_proc = (get_proc)found;
		return (function)wrapped_device_proc;
	}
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
	if (found && (!strcmp(name, "vkGetPhysicalDeviceFeatures2") || !strcmp(name, "vkGetPhysicalDeviceFeatures2KHR")))
	{
		features2 = (get_properties)found;
		return (function)capped_features2;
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
