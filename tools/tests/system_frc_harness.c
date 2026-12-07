// Built with a fake <sys/system_properties.h> from test_system_frc.py.
#include <assert.h>
#include <stdio.h>
#include <string.h>
#include <sys/system_properties.h>

#include "system_frc.h"

struct prop_info { char value[16]; uint32_t serial; };
static struct prop_info g_fake;
static int g_exists, g_finds, g_reads;

const prop_info *__system_property_find(const char *name) {
    g_finds++;
    assert(!strcmp(name, "vendor.gpp.gfrc.interp.rate"));
    return g_exists ? &g_fake : NULL;
}

uint32_t __system_property_serial(const prop_info *pi) { return pi->serial; }

void __system_property_read_callback(const prop_info *pi,
                                     void (*cb)(void *, const char *, const char *, uint32_t), void *cookie) {
    g_reads++;
    cb(cookie, "vendor.gpp.gfrc.interp.rate", pi->value, pi->serial);
}

static void set_value(const char *v) {
    snprintf(g_fake.value, sizeof g_fake.value, "%s", v);
    g_fake.serial += 2;
}

int main(void) {
    const long long s = 1000000000LL, half = 500000000LL;
    assert(system_frc_active(1 * s) == 0);
    assert(g_finds == 1);

    g_exists = 1;
    set_value("1");
    assert(system_frc_active(1 * s + half - 1) == 0);
    assert(g_finds == 1);
    assert(system_frc_active(1 * s + half) == 1);
    assert(g_reads == 1);

    assert(system_frc_active(2 * s + half) == 1);
    assert(g_reads == 1);
    assert(g_finds == 2);

    set_value("0");
    assert(system_frc_active(3 * s) == 0);
    assert(g_reads == 2);

    set_value("2");
    assert(system_frc_active(3 * s + half) == 1);
    assert(g_reads == 3);

    set_value("");
    assert(system_frc_active(4 * s) == 0);
    puts("PASS: system frame interpolation property");
    return 0;
}
