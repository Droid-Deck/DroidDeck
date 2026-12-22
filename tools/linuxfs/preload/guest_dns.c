#define _GNU_SOURCE
#include "guest_dns.h"
#include <dlfcn.h>
#include <nss.h>
#include <stdlib.h>
#include <sys/stat.h>

#define MODULE_NAME "droiddeck_proot"
#define MODULE_FILE "libnss_" MODULE_NAME ".so.2"

static enum nss_status failure(int status, int *err, int *herr) {
    *err = status == DNS_RETRY ? EAGAIN : ENOENT;
    *herr = status == DNS_RETRY ? TRY_AGAIN : HOST_NOT_FOUND;
    return status == DNS_RETRY ? NSS_STATUS_TRYAGAIN : NSS_STATUS_NOTFOUND;
}

static enum nss_status small_buffer(int *err, int *herr) {
    *err = ERANGE;
    *herr = NETDB_INTERNAL;
    return NSS_STATUS_TRYAGAIN;
}

enum nss_status _nss_droiddeck_proot_gethostbyname4_r(const char *name, struct gaih_addrtuple **out,
        char *buffer, size_t capacity, int *err, int *herr, int32_t *ttl) {
    *out = NULL;
    struct guest_dns_address addresses[GUEST_DNS_MAX_ADDRS];
    int count;
    int status = dd_guest_dns_lookup("", name, addresses, &count, connect);
    if (status != DNS_HIT) return failure(status, err, herr);

    size_t pad = (-(uintptr_t)buffer) & (_Alignof(struct gaih_addrtuple) - 1);
    size_t tuple_bytes = (size_t)count * sizeof(struct gaih_addrtuple);
    size_t name_bytes = strlen(name) + 1;
    if (pad > capacity || tuple_bytes > capacity - pad || name_bytes > capacity - pad - tuple_bytes)
        return small_buffer(err, herr);

    struct gaih_addrtuple *tuples = (void *)(buffer + pad);
    char *canon = buffer + pad + tuple_bytes;
    memcpy(canon, name, name_bytes);
    memset(tuples, 0, tuple_bytes);
    for (int i = 0; i < count; ++i) {
        tuples[i].next = i + 1 < count ? &tuples[i + 1] : NULL;
        tuples[i].name = canon;
        tuples[i].family = addresses[i].family;
        memcpy(tuples[i].addr, addresses[i].bytes, addresses[i].family == AF_INET ? 4 : 16);
    }
    *out = tuples;
    *err = 0;
    *herr = NETDB_SUCCESS;
    if (ttl) *ttl = 0;
    return NSS_STATUS_SUCCESS;
}

enum nss_status _nss_droiddeck_proot_gethostbyname3_r(const char *name, int family, struct hostent *out,
        char *buffer, size_t capacity, int *err, int *herr, int32_t *ttl, char **canon) {
    if (family != AF_INET && family != AF_INET6) {
        *err = EAFNOSUPPORT;
        *herr = NO_RECOVERY;
        return NSS_STATUS_UNAVAIL;
    }
    struct guest_dns_address addresses[GUEST_DNS_MAX_ADDRS];
    int count;
    int status = dd_guest_dns_lookup("", name, addresses, &count, connect);
    if (status != DNS_HIT) return failure(status, err, herr);

    size_t hits = 0;
    for (int i = 0; i < count; ++i) hits += addresses[i].family == family;
    if (!hits) {
        *err = ENOENT;
        *herr = NO_DATA;
        return NSS_STATUS_NOTFOUND;
    }

    size_t width = family == AF_INET ? 4 : 16;
    size_t pad = (-(uintptr_t)buffer) & (_Alignof(char *) - 1);
    size_t pointer_bytes = (hits + 2) * sizeof(char *);
    size_t address_bytes = hits * width;
    size_t name_bytes = strlen(name) + 1;
    if (pad > capacity || pointer_bytes > capacity - pad || address_bytes > capacity - pad - pointer_bytes ||
        name_bytes > capacity - pad - pointer_bytes - address_bytes)
        return small_buffer(err, herr);

    char **pointers = (void *)(buffer + pad);
    char *values = buffer + pad + pointer_bytes;
    char *hostname = values + address_bytes;
    memcpy(hostname, name, name_bytes);
    pointers[0] = NULL;
    size_t j = 0;
    for (int i = 0; i < count; ++i) {
        if (addresses[i].family != family) continue;
        memcpy(values + j * width, addresses[i].bytes, width);
        pointers[j + 1] = values + j * width;
        ++j;
    }
    pointers[j + 1] = NULL;
    *out = (struct hostent) {
        .h_name = hostname, .h_aliases = pointers, .h_addrtype = family,
        .h_length = (int)width, .h_addr_list = pointers + 1,
    };
    *err = 0;
    *herr = NETDB_SUCCESS;
    if (ttl) *ttl = 0;
    if (canon) *canon = hostname;
    return NSS_STATUS_SUCCESS;
}

enum nss_status _nss_droiddeck_proot_gethostbyname2_r(const char *name, int family, struct hostent *out,
        char *buffer, size_t capacity, int *err, int *herr) {
    return _nss_droiddeck_proot_gethostbyname3_r(name, family, out, buffer, capacity, err, herr, NULL, NULL);
}

enum nss_status _nss_droiddeck_proot_gethostbyname_r(const char *name, struct hostent *out,
        char *buffer, size_t capacity, int *err, int *herr) {
    return _nss_droiddeck_proot_gethostbyname2_r(name, AF_INET, out, buffer, capacity, err, herr);
}

// With a stock nscd client, a transient negative reply looks like NXDOMAIN.
// FEX inherits DDNATV_ROOT from its ARM host, but the x86 program uses its own glibc.
__attribute__((constructor)) static void configure_guest_dns(void) {
#if defined(__aarch64__)
    if (getenv("DDNATV_ROOT")) return;
#endif
    struct stat st;
    if (stat(DD_GUEST_DNS_MARKER, &st) != 0 || !S_ISREG(st.st_mode)) return;

    int (*configure)(const char *, const char *) = dlsym(RTLD_DEFAULT, "__nss_configure_lookup");
    if (!configure) return;
    void *module = dlopen(MODULE_FILE, RTLD_LAZY | RTLD_LOCAL);
    if (!module) return;
    if (dlsym(module, "_nss_droiddeck_proot_gethostbyname4_r"))
        configure("hosts", "files " MODULE_NAME);
    dlclose(module);
}
