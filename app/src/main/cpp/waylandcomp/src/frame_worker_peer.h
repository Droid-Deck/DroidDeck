#ifndef DD_WORKER_PEER_H
#define DD_WORKER_PEER_H
#include <stdbool.h>
#include <stdint.h>
#include <inttypes.h>
#include <errno.h>
#include <stdlib.h>
#include <stdio.h>
#include <string.h>

/* Model of one app-issued, session-bound authorization record. No callers,
 * property access, proc traversal, or authorization is installed by this file. */
struct dd_worker_grant {
    uint32_t owner, uid, pid, dev_major, dev_minor;
    uint64_t start_ticks, ino, expires;
    const char *canonical_file;
    bool app_launch_verified, final_go;
};

enum dd_worker_stat_result {
    DD_WORKER_STAT_OK, DD_WORKER_STAT_DENIED, DD_WORKER_STAT_HIDDEN, DD_WORKER_STAT_OPEN,
    DD_WORKER_STAT_READ, DD_WORKER_STAT_PARSE, DD_WORKER_STAT_ZERO,
};

static inline enum dd_worker_stat_result dd_worker_parse_start(const char *line, uint64_t *out) {
    const char *p = strrchr(line, ')');
    if (!p || p[1] != ' ' || !p[2] || p[3] != ' ') return DD_WORKER_STAT_PARSE;
    p += 2;
    // State is field 3. The starttime (22) is always followed by vsize (23).
    for (int field = 3; field < 22; ++field) {
        p = strchr(p, ' ');
        if (!p) return DD_WORKER_STAT_PARSE;
        while (*p == ' ') ++p;
    }
    char *end;
    if (*p < '0' || *p > '9') return DD_WORKER_STAT_PARSE;
    errno = 0;
    uint64_t value = strtoull(p, &end, 10);
    if (errno || end == p || *end != ' ') return DD_WORKER_STAT_PARSE;
    if (!value) return DD_WORKER_STAT_ZERO;
    *out = value;
    return DD_WORKER_STAT_OK;
}

static inline enum dd_worker_stat_result dd_worker_open_failure(int error) {
    if (error == EACCES || error == EPERM) return DD_WORKER_STAT_DENIED;
    if (error == ENOENT || error == ESRCH) return DD_WORKER_STAT_HIDDEN;
    return DD_WORKER_STAT_OPEN;
}

static inline bool dd_worker_receipt_allows_reserve(enum dd_worker_stat_result stat,
                                                      uint64_t raw, uint64_t receipt) {
    if (!receipt) return false;
    if (stat == DD_WORKER_STAT_OK) return raw == receipt;
    // Only a visibility denial can defer the broker-side stat check, not any
    // bad read, malformed record, mismatched timestamp, or other open error.
    return stat == DD_WORKER_STAT_DENIED || stat == DD_WORKER_STAT_HIDDEN;
}

static inline bool dd_worker_map_matches(const struct dd_worker_grant *g, const char *line) {
    unsigned major, minor;
    uint64_t lo, hi, off, ino;
    int prefix = 0;
    char mode[5];
    if (!g->canonical_file || !*g->canonical_file ||
        sscanf(line, "%" SCNx64 "-%" SCNx64 " %4s %" SCNx64 " %x:%x %" SCNu64 " %n",
               &lo,&hi,mode,&off,&major,&minor,&ino,&prefix)!=7 ||
        prefix <= 0 || hi <= lo || strlen(mode)!=4 || mode[2]!='x' ||
        major!=g->dev_major || minor!=g->dev_minor || !ino || ino!=g->ino)
        return false;
    size_t path_len=strcspn(line+prefix,"\r\n");
    return strlen(g->canonical_file)==path_len && !memcmp(line+prefix,g->canonical_file,path_len);
}

static inline bool dd_worker_grant_matches(const struct dd_worker_grant *g, uint32_t owner,
        uint32_t uid, uint32_t pid, uint64_t start, uint64_t now, const char *executable_map) {
    return g && g->app_launch_verified && g->final_go && owner && owner==g->owner &&
           uid==g->uid && pid>1 && pid==g->pid && start && start==g->start_ticks &&
           now<g->expires && executable_map && dd_worker_map_matches(g,executable_map);
}
#endif
