#include "system_frc.h"

#include <stdlib.h>
#include <string.h>
#include <sys/system_properties.h>

#define SYSTEM_FRC_PROP "vendor.gpp.gfrc.interp.rate"
#define SYSTEM_FRC_CHECK_NS 500000000LL
#define SYSTEM_FRC_GPP_PROP "vendor.gpp.create_frc_extension"
#define SYSTEM_FRC_PROBE_PERIOD_NS 10000000000LL
#define SYSTEM_FRC_PROBE_NS 1500000000LL

struct rate_read {
    int active;
    uint32_t serial;
};

static const prop_info *g_prop;
static uint32_t g_serial;
static int64_t g_checked_ns;
static int g_active;

static void read_rate(void *cookie, const char *name, const char *value, uint32_t serial) {
    (void)name;
    struct rate_read *r = cookie;
    r->active = strtol(value, NULL, 0) > 0;
    r->serial = serial;
}

int system_frc_active(int64_t now_ns) {
    if (g_checked_ns && now_ns - g_checked_ns < SYSTEM_FRC_CHECK_NS) return g_active;
    g_checked_ns = now_ns;
    if (!g_prop) {
        // The property only appears once the assistant has switched interpolation on for the first time since boot.
        g_prop = __system_property_find(SYSTEM_FRC_PROP);
        if (!g_prop) return g_active;
    } else if (__system_property_serial(g_prop) == g_serial) {
        return g_active;
    }
    struct rate_read r = {0, 0};
    __system_property_read_callback(g_prop, read_rate, &r);
    g_serial = r.serial;
    return g_active = r.active;
}

int system_frc_probe(int64_t now_ns) {
    static int gpp = -1;
    if (gpp < 0) {
        char v[PROP_VALUE_MAX] = {0};
        gpp = __system_property_get(SYSTEM_FRC_GPP_PROP, v) > 0 && strcmp(v, "1") == 0;
    }
    return gpp && now_ns % SYSTEM_FRC_PROBE_PERIOD_NS < SYSTEM_FRC_PROBE_NS;
}
