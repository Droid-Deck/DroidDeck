// Built with a fake <sys/system_properties.h> from test_system_frc.py.
#include <assert.h>
#include <stdio.h>
#include <string.h>
#include <sys/system_properties.h>

#include "system_frc.h"

struct prop_info { char value[16]; uint32_t serial; };
static struct prop_info g_fake;
static int g_exists, g_finds, g_reads, g_gpp_gets;
static const char *g_gpp = "1";

int __system_property_get(const char *name, char *value) {
    g_gpp_gets++;
    assert(!strcmp(name, "vendor.gpp.create_frc_extension"));
    if (!g_gpp) { value[0] = 0; return 0; }
    snprintf(value, PROP_VALUE_MAX, "%s", g_gpp);
    return (int)strlen(value);
}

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

    assert(system_frc_probe(10 * s) == 0);
    system_frc_set_probe(1, 10 * s);
    assert(system_frc_probe(10 * s) == 1);
    assert(system_frc_probe(10 * s + 3 * half - 1) == 1);
    assert(system_frc_probe(10 * s + 3 * half) == 0);
    assert(system_frc_probe(19 * s + half) == 0);
    assert(system_frc_probe(20 * s) == 1);
    assert(system_frc_probe(60 * s) == 1);
    assert(system_frc_probe(70 * s) == 0);
    system_frc_set_probe(1, 75 * s);
    assert(system_frc_probe(75 * s) == 1);
    assert(system_frc_probe(20 * s) == 0);
    assert(g_gpp_gets == 1);
    system_frc_set_probe(0, 80 * s);
    assert(system_frc_probe(20 * s) == 0);
    puts("PASS: system frame interpolation probe");
    return 0;
}
