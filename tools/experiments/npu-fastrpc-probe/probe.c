#include <android/native_activity.h>
#include <android/log.h>
#include <android/binder_ibinder.h>
#include <android/binder_parcel.h>
#include <android/binder_status.h>
#include <dlfcn.h>
#include <stdio.h>
#include <stdint.h>
#include <errno.h>
#include <unistd.h>
#include <fcntl.h>
#include <sys/ioctl.h>
#include <string.h>
#include <dlfcn.h>
#include <stdlib.h>
#include <sys/stat.h>
#define L(...) do { char b[600]; snprintf(b, sizeof b, __VA_ARGS__); __android_log_write(ANDROID_LOG_INFO, "NPUPROBE", b); } while (0)
static void *oc(void *a){return a;} static void od(void *a){} static binder_status_t ot(AIBinder *b, transaction_code_t c, const AParcel *i, AParcel *o){return STATUS_UNKNOWN_TRANSACTION;}


typedef uint32_t remote_handle;
/* Route A: what BananaNative does: dlopen the vendor libcdsprpc from the app namespace. */
static void route_dlopen(void) {
    void *h = dlopen("libcdsprpc.so", RTLD_NOW | RTLD_LOCAL);
    L("A dlopen(libcdsprpc.so) = %s", h ? "ok" : dlerror());
    if (!h) return;
    int (*ctl)(int, void *, uint32_t) = dlsym(h, "remote_handle_control");
    int (*cap)(int, uint32_t, uint32_t *) = dlsym(h, "fastrpc_get_cap");
    int (*opn)(int, const char *, remote_handle *) = dlsym(h, "remote_handle_open_domain");
    L("A syms control=%p get_cap=%p open_domain=%p", ctl, cap, opn);
    if (ctl) { struct { uint32_t domain, enable; } req = {3, 1}; L("A unsigned-pd control r=%d", ctl(4, &req, sizeof req)); }
    if (cap) for (uint32_t i = 0; i < 3; i++) { uint32_t v = 0xdead; int r = cap(3, i, &v); L("A get_cap(cdsp,%u) r=0x%x v=%u", i, r, v); }
    if (opn) { remote_handle rh = 0; errno = 0; int r = opn(3, "file:///libhalide_hexagon_remote_skel.so?halide_hexagon_initialize_kernels&_modver=1.0", &rh); L("A open_domain r=0x%x errno=%d", r, errno); }
}
static void dump_dev(AParcel *r) {
    int32_t v[16]; int n = 0;
    int32_t pos = AParcel_getDataPosition(r), size = AParcel_getDataSize(r);
    L("reply pos=%d size=%d", pos, size);
    for (int i = 0; i < 12 && AParcel_getDataPosition(r) < size; i++) { int32_t x; if (AParcel_readInt32(r, &x) != STATUS_OK) break; v[n++] = x; L("  int[%d]=%d (0x%x)", i, x, x); }
}

void ANativeActivity_onCreate(ANativeActivity *a, void *s, size_t n) {
    L("uid=%d", getuid());
    route_dlopen();
    {   const char *nodes[] = {"/dev/fastrpc-cdsp", "/dev/adsprpc-smd"};
        for (int i = 0; i < 2; i++) { int f = open(nodes[i], O_RDWR | O_CLOEXEC); L("direct open(%s) fd=%d errno=%d", nodes[i], f, errno); if (f >= 0) close(f); } }
    const char *name = "vendor.qti.hardware.dsp.IDspService/default";
    AIBinder *(*chk)(const char *) = dlsym(RTLD_DEFAULT, "AServiceManager_checkService");
    L("dlsym checkService=%p", chk);
    if (!chk) return;
    AIBinder *svc = chk(name);
    L("checkService(%s)=%p", name, svc);
    if (!svc) { L("no service (denied or absent)"); return; }
    AIBinder_Class *cs = AIBinder_Class_define("vendor.qti.hardware.dsp.IDspService", oc, od, ot);
    AIBinder_associateClass(svc, cs);
    AIBinder_Class *cm = AIBinder_Class_define("vendor.qti.hardware.dsp.IDspManager", oc, od, ot);
    AParcel *in = NULL, *out = NULL;
    AIBinder_prepareTransaction(svc, &in);
    AParcel_writeInt32(in, 3);
    binder_status_t st = AIBinder_transact(svc, 1, &in, &out, 0);
    AStatus *as = NULL; AIBinder *mgr = NULL;
    if (st == STATUS_OK) { AParcel_readStatusHeader(out, &as); AParcel_readStrongBinder(out, &mgr); }
    L("getNewDSPSession: st=%d mgr=%p", st, mgr);
    if (!mgr) return;
    AIBinder_associateClass(mgr, cm);
    int doms[] = {3, 0};
    for (int di = 0; di < 2; di++) {
        AParcel *i2 = NULL, *o2 = NULL;
        AIBinder_prepareTransaction(mgr, &i2);
        AParcel_writeInt32(i2, 1);               /* non-null */
        int32_t start = AParcel_getDataPosition(i2);
        AParcel_writeInt32(i2, 0); AParcel_writeInt32(i2, doms[di]);
        int32_t end = AParcel_getDataPosition(i2);
        AParcel_setDataPosition(i2, start); AParcel_writeInt32(i2, end - start); AParcel_setDataPosition(i2, end);
        st = AIBinder_transact(mgr, 2, &i2, &o2, 0);
        L("openSession(domain %d): st=%d", doms[di], st);
        if (st != STATUS_OK) continue;
        AStatus *s2 = NULL; AParcel_readStatusHeader(o2, &s2);
        L(" ex=%d", s2 ? AStatus_getExceptionCode(s2) : -1);
        int32_t nn, sz, a1, b1, hsz, nf, ni;
        AParcel_readInt32(o2, &nn); AParcel_readInt32(o2, &sz); AParcel_readInt32(o2, &a1); AParcel_readInt32(o2, &b1);
        AParcel_readInt32(o2, &hsz); AParcel_readInt32(o2, &nf);
        L(" nonnull=%d size=%d a=%d b=%d handleSize=%d nfds=%d", nn, sz, a1, b1, hsz, nf);
        for (int k = 0; k < nf && k < 4; k++) {
            int fd = -1; binder_status_t rs = AParcel_readParcelFileDescriptor(o2, &fd);
            char path[256] = "?"; char lp[64]; snprintf(lp, sizeof lp, "/proc/self/fd/%d", fd); ssize_t r = readlink(lp, path, sizeof path - 1); if (r > 0) path[r] = 0;
            L("  fd[%d]=%d (rs=%d) -> %s", k, fd, rs, path);
            if (fd >= 0) {
                struct { uint32_t domain, attr, cap, rsv[4]; } cap;
                for (uint32_t at = 0; at < 4; at++) { cap.domain = 3; cap.attr = at; cap.cap = 0xdead; memset(cap.rsv, 0, sizeof cap.rsv); errno = 0;
                    int ir = ioctl(fd, _IOWR('R', 13, cap), &cap); L("  GET_DSP_INFO attr=%u r=%d errno=%d cap=%u", at, ir, errno, cap.cap); }
                errno = 0; int ar = ioctl(fd, _IO('R', 4)); L("  INIT_ATTACH r=%d errno=%d", ar, errno);
                uint32_t info = 3; errno = 0; int gr = ioctl(fd, _IOWR('R', 8, uint32_t), &info); L("  GETINFO(R,8) r=%d errno=%d info=%u", gr, errno, info);
            }
        }
        AParcel_readInt32(o2, &ni);
        L(" nints=%d", ni);
    }
    L("done");
}
