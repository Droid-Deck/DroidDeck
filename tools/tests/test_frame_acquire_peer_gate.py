"""Build the production compositor's designated-peer checks with test doubles.

Linux checks a real socket's SO_PEERCRED; the property source and Wayland
global/resource hooks are doubles. Android NDK builds exercise the real APIs.
"""
from pathlib import Path
import os
import subprocess
import tempfile
import unittest

from test_vk_pending_completion import function

SOURCE = Path(__file__).resolve().parents[2] / 'app/src/main/cpp/waylandcomp/src/compositor.c'
HEAD = r'''
#define _GNU_SOURCE
#include <assert.h>
#include <limits.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <sys/socket.h>
#define PROP_VALUE_MAX 92

static const char *property;
struct wl_client { pid_t pid; uid_t uid; int rejected; };
struct wl_global { const void *interface; };
struct wl_resource { int unused; };
static int droiddeck_frame_acquire_v1_interface, frame_acquire_impl, bound, installed;
static struct wl_resource resource;

static int __system_property_get(const char *name, char *value) {
    assert(!strcmp(name,"debug.droiddeck.frame_acquire_pid"));
    if (!property) return 0;
    size_t len = strlen(property);
    if (len < PROP_VALUE_MAX) memcpy(value,property,len+1);
    return (int)len;
}
static void wl_client_get_credentials(const struct wl_client *c,pid_t *pid,uid_t *uid,gid_t *gid) {
    assert(!gid); *pid=c->pid; *uid=c->uid;
}
static const void *wl_global_get_interface(const struct wl_global *g) { return g->interface; }
static void wl_client_post_implementation_error(struct wl_client *c,const char *why) {
    assert(why && *why); c->rejected++;
}
static struct wl_resource *wl_resource_create(struct wl_client *c,const void *i,int version,uint32_t id) {
    assert(c && i==&droiddeck_frame_acquire_v1_interface && version==1 && id==9);
    bound++; return &resource;
}
static void wl_client_post_no_memory(struct wl_client *c) { (void)c; abort(); }
static void wl_resource_set_implementation(struct wl_resource *r,const void *i,void *data,void *destroy) {
    assert(r==&resource && i==&frame_acquire_impl && !data && !destroy); installed++;
}
'''
TAIL = r'''
int main(void) {
    char pid[32], wrong[32];
    struct wl_client permitted={.pid=getpid(),.uid=getuid()};
#ifdef __linux__
    int sock[2]; assert(socketpair(AF_UNIX,SOCK_STREAM,0,sock)==0);
    struct ucred cred; socklen_t len=sizeof(cred);
    assert(getsockopt(sock[0],SOL_SOCKET,SO_PEERCRED,&cred,&len)==0);
    assert(cred.pid==getpid() && cred.uid==getuid());
    permitted.pid=cred.pid; permitted.uid=cred.uid;
    close(sock[0]); close(sock[1]);
#endif
    snprintf(pid,sizeof(pid),"%ld",(long)permitted.pid);
    snprintf(wrong,sizeof(wrong),"%ld",(long)permitted.pid+1);
    const char *bad[] = {NULL, "", "0","1","-2","+25"," 12","12 ","12x","012","2147483648",
                         "99999999999999999999999999999999999", wrong};
    struct wl_global probe={&droiddeck_frame_acquire_v1_interface}, ordinary={NULL};
    for (size_t n=0; n<sizeof(bad)/sizeof(*bad); n++) {
        property=bad[n];
        assert(frame_acquire_global_filter(&permitted,&ordinary,NULL));
        assert(!frame_acquire_global_filter(&permitted,&probe,NULL));
        bind_frame_acquire(&permitted,NULL,1,9);
        assert(!bound && !installed);
    }
    assert(permitted.rejected==(int)(sizeof(bad)/sizeof(*bad)));
    property=pid;
    struct wl_client other_uid=permitted, other_pid=permitted;
    other_uid.uid++; other_pid.pid++;
    assert(!frame_acquire_peer_allowed(&other_uid));
    assert(!frame_acquire_peer_allowed(&other_pid));
    assert(frame_acquire_global_filter(&permitted,&probe,NULL));
    bind_frame_acquire(&permitted,NULL,1,9);
    assert(bound==1&&installed==1);
    property=NULL; // removal also revokes ability to use an existing binding
    assert(!frame_acquire_peer_allowed(&permitted));
    return 0;
}
'''


class FrameAcquirePeerGateTest(unittest.TestCase):
    def test_only_designated_uid_pid_can_see_or_bind_the_probe(self):
        source = SOURCE.read_text()
        actual = '\n'.join(function(source, name) for name in (
            'frame_acquire_peer_allowed', 'frame_acquire_global_filter', 'bind_frame_acquire'))
        with tempfile.TemporaryDirectory(prefix='droiddeck-frame-peer-') as tmp:
            tmp = Path(tmp)
            probe = tmp / 'probe.c'
            binary = tmp / 'probe'
            probe.write_text('#include <stdio.h>\n' + HEAD + actual + TAIL)
            subprocess.run([os.environ.get('CC', 'cc'), '-std=gnu11', '-Werror', '-Wall', '-Wextra',
                            '-Wno-unused-parameter', str(probe), '-o', str(binary)], check=True)
            subprocess.run([str(binary)], check=True, timeout=10)
