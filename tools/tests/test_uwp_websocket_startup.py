"""Execute the shipping connect worker with mocked WinHTTP and thread creation.

This is a host-side fault-injection test, not a WinHTTP or Windows threading test.
"""
import re
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

SOURCE = Path(__file__).resolve().parents[2] / "tools/xbox/uwp-host/uwp-services.c"


def worker_source():
    text = SOURCE.read_text(encoding="utf-8")
    match = re.search(r"static DWORD WINAPI msg_ws_connect_thread\(LPVOID param\)\s*\{", text)
    if not match:
        raise AssertionError("connect worker not found")
    depth = 0
    for i in range(match.end() - 1, len(text)):
        if text[i] == '{':
            depth += 1
        elif text[i] == '}':
            depth -= 1
            if not depth:
                return text[match.start():i + 1]
    raise AssertionError("unbalanced connect worker")


PREAMBLE = r'''
#include <assert.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <wchar.h>
#include <wctype.h>
typedef int32_t HRESULT;
typedef unsigned long DWORD;
typedef unsigned short WORD;
typedef unsigned int UINT32;
typedef wchar_t WCHAR;
typedef void *LPVOID, *HANDLE, *ws_hinternet;
#define WINAPI
#define E_FAIL ((HRESULT)0x80004005)
#define E_ABORT ((HRESULT)0x80004004)
#define S_OK 0
#define HRESULT_FROM_WIN32(e) ((HRESULT)(0x80070000u | (e)))
#define CP_UTF8 65001
#define _wcsnicmp wcsncasecmp
#define _wtoi(p) ((int)wcstol((p), NULL, 10))
typedef struct { int refs; } base_t;
typedef struct { unsigned count; int lock; WCHAR **items; } protos_t;
typedef struct { protos_t *protos; } ctrl_t;
typedef struct { WCHAR *name, *val; } header_t;
typedef struct { base_t base; int lock, closed; ctrl_t *ctrl; unsigned header_count; header_t headers[8]; void *h_session, *h_connect, *h_ws; WCHAR negotiated_proto[256]; } msg_ws_object;
typedef struct { msg_ws_object *obj; void *action; WCHAR *uri_w; } msg_ws_connect_ctx;
typedef struct { int refs; HRESULT error; int status, finishes; } action_t;
typedef action_t svc_object;
static int locked, fail_thread, error_code, closed[5], close_thread, refs_released, race_close;
static msg_ws_object *current;
static void EnterCriticalSection(int *p) { (void)p; assert(!locked); locked=1; }
static void LeaveCriticalSection(int *p) { (void)p; assert(locked); locked=0; }
static void svc_AddRef(base_t *p) { p->refs++; }
static void msg_ws_Release(base_t *p) { p->refs--; refs_released++; }
static void svc_Release(svc_object *p) { p->refs--; }
static void svc_action_finish(void *a, HRESULT hr) { action_t *p=a; assert(!locked); p->error=hr; p->status=hr<0 ? 3:1; p->finishes++; }
static void svc_tracef(const char *fmt, ...) { (void)fmt; }
static int WideCharToMultiByte(int a,int b,const WCHAR *s,int n,char *out,int cap,void *x,void *y) { (void)a;(void)b;(void)n;(void)x;(void)y; if(cap) { out[0]=(char)*s; if(cap>1)out[1]=0; } return 1; }
static DWORD GetLastError(void) { return error_code; }
static DWORD msg_ws_recv_thread(LPVOID p) { (void)p; return 0; }
static HANDLE CreateThread(void *a,int b,DWORD (*fn)(LPVOID),void *p,int d,void *e) { (void)a;(void)b;(void)fn;(void)p;(void)d;(void)e; assert(locked); return fail_thread ? NULL : (void*)9; }
static int CloseHandle(HANDLE h) { assert(h==(void*)9); close_thread++; return 1; }
static void *open_(const WCHAR *a,int b,void*c,void*d,int e) { (void)a;(void)b;(void)c;(void)d;(void)e; return (void*)1; }
static void *connect_(void*a,const WCHAR*b,WORD c,int d) { (void)a;(void)b;(void)c;(void)d; return (void*)2; }
static void *req_(void*a,const WCHAR*b,const WCHAR*c,void*d,void*e,void*f,int g) { (void)a;(void)b;(void)c;(void)d;(void)e;(void)f;(void)g; return (void*)3; }
static int opt_(void*a,int b,void*c,int d) { (void)a;(void)b;(void)c;(void)d; return 1; }
static int send_(void*a,void*b,int c,void*d,int e,int f,int g) { (void)a;(void)b;(void)c;(void)d;(void)e;(void)f;(void)g; return 1; }
static int recv_(void*a,void*b) { (void)a;(void)b; return 1; }
static int query_(void*a,unsigned b,const WCHAR*c,void*d,DWORD*e,void*f) { (void)a;(void)e;(void)f; if (b== (19u|0x20000000u)) { *(DWORD*)d=101; return 1; } (void)c; return 0; }
static void *upgrade_(void*a,int b) { (void)a;(void)b; if(race_close) current->closed=1; return (void*)4; }
static int close_(void *p) { uintptr_t i=(uintptr_t)p; assert(i>=1 && i<=4); assert(!locked); closed[i]++; return 1; }
static struct { int ready; void *(*open)(const WCHAR*,int,void*,void*,int); void *(*connect)(void*,const WCHAR*,WORD,int); void *(*open_req)(void*,const WCHAR*,const WCHAR*,void*,void*,void*,int); int (*set_opt)(void*,int,void*,int); int (*add_hdrs)(void*,const WCHAR*,DWORD,unsigned); int (*send_req)(void*,void*,int,void*,int,int,int); int (*recv_resp)(void*,void*); int (*query_hdrs)(void*,unsigned,const WCHAR*,void*,DWORD*,void*); void *(*ws_upgrade)(void*,int); int (*close_handle)(void*); } ws_http = {1,open_,connect_,req_,opt_,NULL,send_,recv_,query_,upgrade_,close_};
static int ws_http_ensure(void) { return 1; }
'''

DRIVER = r'''
static void run(int fail, int err, int closing) {
    msg_ws_object obj={0}; action_t action={0}; msg_ws_connect_ctx *ctx=calloc(1,sizeof(*ctx));
    memset(closed,0,sizeof(closed)); locked=close_thread=refs_released=0;
    fail_thread=fail; error_code=err; race_close=closing; current=&obj;
    obj.base.refs=2; action.refs=2; ctx->obj=&obj; ctx->action=&action;
    ctx->uri_w=malloc(64*sizeof(WCHAR)); wcscpy(ctx->uri_w,L"ws://example.test/path");
    msg_ws_connect_thread(ctx);
    assert(!locked && action.finishes==1 && action.refs==1);
    assert(closed[3]==1);
    if (closing || fail) {
        assert(action.status==3 && action.error==(closing ? E_ABORT : (err ? HRESULT_FROM_WIN32(err) : E_FAIL)));
        assert(!obj.h_session && !obj.h_connect && !obj.h_ws);
        assert(closed[1]==1 && closed[2]==1 && closed[4]==1);
        assert(obj.base.refs==1 && close_thread==0);
    } else {
        assert(action.status==1 && action.error==S_OK);
        assert(obj.h_session==(void*)1 && obj.h_connect==(void*)2 && obj.h_ws==(void*)4);
        assert(!closed[1] && !closed[2] && !closed[4]);
        assert(obj.base.refs==2 && close_thread==1);
    }
}
int main(void) { run(1,8,0); run(1,0,0); run(0,0,0); run(0,0,1); return 0; }
'''


class WebSocketStartupTest(unittest.TestCase):
    def test_connect_worker(self):
        cc = shutil.which("cc") or shutil.which("gcc")
        if not cc:
            self.skipTest("host C compiler unavailable")
        with tempfile.TemporaryDirectory() as tmp:
            src, exe = Path(tmp) / "test.c", Path(tmp) / "test"
            src.write_text(PREAMBLE + worker_source() + DRIVER)
            subprocess.run([cc, "-D_GNU_SOURCE", "-std=c11", "-Wall", "-Wextra", "-Werror", str(src), "-o", str(exe)], check=True)
            subprocess.run([str(exe)], check=True)


if __name__ == "__main__":
    unittest.main()
