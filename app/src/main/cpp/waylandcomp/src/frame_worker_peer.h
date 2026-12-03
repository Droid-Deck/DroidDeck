#ifndef DD_WORKER_PEER_H
#define DD_WORKER_PEER_H
#include <stdbool.h>
#include <stdint.h>
#include <inttypes.h>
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
