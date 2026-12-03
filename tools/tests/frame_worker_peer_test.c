#include "frame_worker_peer.h"
#include <assert.h>

static const char file[]="/app/private/linuxfs/opt/droiddeck-agent/bin/gamescope";
static const char good[]="1000-2000 r-xp 00001000 fe:15 5502 /app/private/linuxfs/opt/droiddeck-agent/bin/gamescope\n";
int main(void) {
    struct dd_worker_grant g={.owner=3,.uid=10197,.pid=650,.dev_major=254,.dev_minor=21,
       .start_ticks=251191,.ino=5502,.expires=1000,.canonical_file=file,.app_launch_verified=true,.final_go=true};
    assert(dd_worker_grant_matches(&g,3,10197,650,251191,999,good));
    assert(!dd_worker_grant_matches(&g,3,10197,650,251191,1000,good));
    assert(!dd_worker_grant_matches(&g,4,10197,650,251191,999,good));
    assert(!dd_worker_grant_matches(&g,3,10198,650,251191,999,good));
    assert(!dd_worker_grant_matches(&g,3,10197,651,251191,999,good));
    assert(!dd_worker_grant_matches(&g,3,10197,650,251192,999,good));
    assert(!dd_worker_grant_matches(&g,3,10197,650,251191,999,NULL));
    const char *invalid[]={
      "1000-2000 r--p 0 fe:15 5502 /app/private/linuxfs/opt/droiddeck-agent/bin/gamescope",
      "1000-2000 r-xp 0 fe:15 5503 /app/private/linuxfs/opt/droiddeck-agent/bin/gamescope",
      "1000-2000 r-xp 0 fe:16 5502 /app/private/linuxfs/opt/droiddeck-agent/bin/gamescope",
      "1000-2000 r-xp 0 fe:15 5502 /app/private/linuxfs/opt/droiddeck-agent/bin/gamescope (deleted)",
      "1000-2000 r-xp 0 fe:15 5502 /app/private/linuxfs/opt/droiddeck-agent/bin/gamescope.bak",
      "1000-2000 r-xp 0 fe:15 5502 /system/lib64/libddexec.so", "", NULL};
    for (int i=0;invalid[i];i++) assert(!dd_worker_map_matches(&g,invalid[i]));
    g.final_go=false;
    assert(!dd_worker_grant_matches(&g,3,10197,650,251191,999,good));
    g.final_go=true; g.app_launch_verified=false;
    assert(!dd_worker_grant_matches(&g,3,10197,650,251191,999,good));
}
