/*
 * dd-directcontroller: an XInput DLL that reads the pad straight from DroidDeck's controller ring files.
 * Based on Bannerlator's direct XInput DLL (The412Banner/Bannerlator, GPL-3.0).
 *
 * WHY
 *   Wine's own xinput reads the HID reports winebus makes from the evdev events fakeinput_steam.cpp
 *   replays out of the ring, one report per change, through a queue per handle. A game that reads them
 *   slower than the pad reports gets old stick positions: the character keeps moving after the stick is
 *   let go. XInput is a "current state" API, so this DLL answers XInputGetState from the snapshot of the
 *   whole pad the app keeps in each ring file's header (dd_directcontroller_ring.h): no queue, nothing to fall
 *   behind.
 *
 * STATE
 *   On first use the DLL parses FAKE_EVDEV_MEMFD_PATHS ("<slot>=<unix path>;...", Wine imports it from
 *   the unix environment), turns each unix path into a DOS path (kernel32's wine_get_dos_file_name, then
 *   "\\?\unix\...", then "Z:\..."), opens it read-only with full sharing and maps a read-only view of the
 *   header. Wine maps read-only file views MAP_SHARED, so every app publish is visible at once.
 *   XInput user N = slot N (0..3; slot 4 is DroidDeck's mouse). A slot is connected while its ring file
 *   is a valid version-2 ring and fakeinput's node for it (FAKE_EVDEV_DIR/eventN, the pads Wine's own
 *   path sees) exists; both are rechecked at most once a second. Nothing on the read path blocks or
 *   allocates per call.
 *
 * RUMBLE
 *   XInputSetState records the speeds and returns at once. A worker thread hands each change to Wine's
 *   own xinput, a renamed copy of its builtin xinput1_4.dll that launch.sh puts in system32 / syswow64 as
 *   dd-directcontroller-wine-xinput.dll, so rumble takes DroidDeck's usual path (winebus force feedback,
 *   fakeinput, the app's vibration and its Game vibration switch). Wine's XInputSetState holds its lock
 *   across a synchronous output report; on the worker that never holds up a game thread.
 *
 * MODES
 *   Direct (the above) or pass-through: every call goes to Wine's xinput copy, as if this DLL were not
 *   there. launch.sh names a mode file in DD_DIRECTCONTROLLER_CONTROL (a unix path); its first byte, '1' direct
 *   or '0' pass-through, is read every 250 ms by a background thread, so the mode can change while the
 *   game runs. Without the file the DLL stays direct. The same thread does the once-a-second ring and pad
 *   node checks, so a game thread never waits on a file.
 *
 * ENVIRONMENT
 *   DD_DIRECTCONTROLLER_CONTROL       unix path of the mode file (launch.sh)
 *   DD_DIRECTCONTROLLER_LOG=0         no diagnostics (default: one line per load, attach and loss)
 *   DD_DIRECTCONTROLLER_LOGVIA        auto (default) | stderr | ods: where diagnostics go
 *   DD_DIRECTCONTROLLER_PATHMODE      auto (default) | wine | unix | z: which DOS path form to use
 */
#define WIN32_LEAN_AND_MEAN
#include <windows.h>

#include <stdarg.h>
#include <stdio.h>
#include <string.h>

#include "dd_directcontroller_ring.h"

#ifndef DDC_VERSION
#define DDC_VERSION "1.0"
#endif

#if defined(__arm64ec__) || defined(_M_ARM64EC)
#define DDC_ARCH "arm64ec"
#elif defined(__x86_64__)
#define DDC_ARCH "x86_64"
#elif defined(__i386__)
#define DDC_ARCH "i386"
#elif defined(__aarch64__)
#define DDC_ARCH "aarch64"
#else
#define DDC_ARCH "unknown"
#endif
#if defined(DDC_HYBRID) && DDC_HYBRID
#define DDC_BUILD DDC_ARCH " half of ARM64X"
#else
#define DDC_BUILD DDC_ARCH
#endif

/* The public XInput types, laid out as the API documents them. */
typedef struct {
    WORD wButtons;
    BYTE bLeftTrigger;
    BYTE bRightTrigger;
    SHORT sThumbLX;
    SHORT sThumbLY;
    SHORT sThumbRX;
    SHORT sThumbRY;
} DDC_GAMEPAD;

typedef struct {
    DWORD dwPacketNumber;
    DDC_GAMEPAD Gamepad;
} DDC_STATE;

typedef struct {
    WORD wLeftMotorSpeed;
    WORD wRightMotorSpeed;
} DDC_VIBRATION;

typedef struct {
    BYTE Type;
    BYTE SubType;
    WORD Flags;
    DDC_GAMEPAD Gamepad;
    DDC_VIBRATION Vibration;
} DDC_CAPABILITIES;

typedef struct {
    DDC_CAPABILITIES Capabilities;
    WORD VendorId;
    WORD ProductId;
    WORD VersionNumber;
    WORD unk1;
    DWORD unk2;
} DDC_CAPABILITIES_EX;

typedef struct {
    BYTE BatteryType;
    BYTE BatteryLevel;
} DDC_BATTERY_INFORMATION;

typedef struct {
    WORD VirtualKey;
    WCHAR Unicode;
    WORD Flags;
    BYTE UserIndex;
    BYTE HidCode;
} DDC_KEYSTROKE;

_Static_assert(sizeof(DDC_GAMEPAD) == 12, "XINPUT_GAMEPAD");
_Static_assert(sizeof(DDC_STATE) == 16, "XINPUT_STATE");
_Static_assert(sizeof(DDC_VIBRATION) == 4, "XINPUT_VIBRATION");
_Static_assert(sizeof(DDC_CAPABILITIES) == 20, "XINPUT_CAPABILITIES");
_Static_assert(sizeof(DDC_CAPABILITIES_EX) == 32, "XINPUT_CAPABILITIES_EX");
_Static_assert(sizeof(DDC_BATTERY_INFORMATION) == 2, "XINPUT_BATTERY_INFORMATION");
_Static_assert(sizeof(DDC_KEYSTROKE) == 8, "XINPUT_KEYSTROKE");

#define DDC_SLOTS 4u
#define DDC_USER_ANY 0xffu
#define DDC_FLAG_GAMEPAD 0x1u
#define DDC_DEVTYPE_GAMEPAD 0x01
#define DDC_DEVSUBTYPE_GAMEPAD 0x01
#define DDC_BATTERY_DEVTYPE_GAMEPAD 0x00
#define DDC_BATTERY_DEVTYPE_HEADSET 0x01
#define DDC_BATTERY_TYPE_DISCONNECTED 0x00
#define DDC_BATTERY_TYPE_WIRED 0x01
#define DDC_BATTERY_LEVEL_EMPTY 0x00
#define DDC_BATTERY_LEVEL_FULL 0x03
#define DDC_KEYSTROKE_KEYDOWN 0x0001
#define DDC_KEYSTROKE_KEYUP 0x0002
#define DDC_TRIGGER_THRESHOLD 30
#define DDC_THUMB_KEY_THRESHOLD 20000
/* What XInputGetCapabilitiesEx reports: the Xbox 360 wired pad the evdev side presents too
 * (FAKE_EVDEV_IDENTITY=xbox360). */
#define DDC_VID 0x045e
#define DDC_PID 0x028e
#define DDC_PVER 0x0114

#define DDC_RECHECK_MS 1000u
#define DDC_CTL_POLL_MS 250u
#define DDC_SNAP_ATTEMPTS 64u
#define DDC_WINE_COPY L"dd-directcontroller-wine-xinput.dll"

enum { PATH_AUTO, PATH_WINE, PATH_UNIX, PATH_Z };

typedef struct ddc_slot {
    SRWLOCK lock;            /* held (exclusive) for every read: the view is never unmapped under a reader */
    uint32_t index;
    int configured;
    char *ring_path;         /* UTF-8 unix path */
    char *node_path;         /* UTF-8 unix path of FAKE_EVDEV_DIR/eventN, or NULL (no node check) */
    const uint8_t *view;     /* read-only MAP_SHARED view of the ring header, or NULL */
    ULONGLONG next_check;    /* earliest next open / node check (GetTickCount64), 0 = now */
    int node_present;
    int missing_logged, absent_logged;
    ddc_snap last;
    int have_last;
    /* XInputGetState / GetStateEx */
    uint32_t seen_seq, seen_gen;
    int seen_valid;
    DWORD packet;
    /* XInputGetKeystroke */
    uint32_t ks_mask;
    WORD ks_ldir, ks_rdir;
    int ks_valid;
    volatile LONG guide_cancel;
} ddc_slot;

static ddc_slot g_slots[DDC_SLOTS];
static INIT_ONCE g_init = INIT_ONCE_STATIC_INIT;
static HMODULE g_module;
static volatile LONG g_enabled = 1;
static char g_dllname[64] = "xinput";
static int g_pathmode = PATH_AUTO;
static uint32_t g_mask;
typedef WCHAR *(CDECL *wine_dos_fn)(const char *);
static wine_dos_fn g_wine_dos;
enum { MODE_DIRECT = 1, MODE_FORWARD = 2 };
static volatile LONG g_mode = MODE_DIRECT;
static char *g_ctl_path;          /* UTF-8 unix path of the mode file, or NULL */
static volatile LONG g_watching;  /* the background thread runs the slot checks */

/* ---------------------------------------------------------------------------------------------- */
/* diagnostics */

enum { LOG_OFF, LOG_WINE, LOG_STDERR, LOG_ODS };
static const char *const LOG_NAMES[] = {"off", "wine_dbg", "stderr", "ods"};
static INIT_ONCE g_log_init = INIT_ONCE_STATIC_INIT;
static int g_logvia = LOG_OFF;
typedef int(CDECL *wine_dbg_output_fn)(const char *);
static wine_dbg_output_fn g_wine_dbg_output;

static int env_is(const WCHAR *name, const WCHAR *value);

/* Safe in DllMain: environment reads, GetModuleHandle and GetProcAddress of an already loaded DLL. */
static BOOL CALLBACK log_once(PINIT_ONCE once, PVOID param, PVOID *ctx) {
    (void)once; (void)param; (void)ctx;
    HMODULE nt = GetModuleHandleW(L"ntdll.dll");
    if (nt) g_wine_dbg_output = (wine_dbg_output_fn)(void (*)(void))GetProcAddress(nt, "__wine_dbg_output");
    if (env_is(L"DD_DIRECTCONTROLLER_LOG", L"0")) g_logvia = LOG_OFF;
    else if (env_is(L"DD_DIRECTCONTROLLER_LOGVIA", L"stderr")) g_logvia = LOG_STDERR;
    else if (env_is(L"DD_DIRECTCONTROLLER_LOGVIA", L"ods")) g_logvia = LOG_ODS;
    else if (g_wine_dbg_output) g_logvia = LOG_WINE;
    else g_logvia = LOG_STDERR;
    return TRUE;
}

static void ddc_log(const char *fmt, ...) {
    InitOnceExecuteOnce(&g_log_init, log_once, NULL, NULL);
    if (g_logvia == LOG_OFF) return;
    char buf[1400];
    int n = snprintf(buf, sizeof buf, "dd-directcontroller: ");
    va_list ap;
    va_start(ap, fmt);
    int m = vsnprintf(buf + n, sizeof buf - (size_t)n - 2, fmt, ap);
    va_end(ap);
    if (m < 0) return;
    n += m;
    if (n > (int)sizeof buf - 2) n = (int)sizeof buf - 2;
    buf[n++] = '\n';
    buf[n] = 0;
    switch (g_logvia) {
    case LOG_WINE:
        g_wine_dbg_output(buf);
        break;
    case LOG_ODS:
        OutputDebugStringA(buf);
        break;
    default: {
        HANDLE h = GetStdHandle(STD_ERROR_HANDLE);
        if (h && h != INVALID_HANDLE_VALUE) {
            DWORD w;
            WriteFile(h, buf, (DWORD)n, &w, NULL);
        }
    }
    }
}

/* The line every process that loads the DLL writes once (DllMain, PROCESS_ATTACH). */
static void log_attach(HMODULE self) {
    InitOnceExecuteOnce(&g_log_init, log_once, NULL, NULL);
    if (g_logvia == LOG_OFF) return;
    WCHAR w[MAX_PATH];
    char image[MAX_PATH * 3] = "?", dll[MAX_PATH] = "?";
    DWORD n = GetModuleFileNameW(NULL, w, MAX_PATH);
    if (n && n < MAX_PATH) WideCharToMultiByte(CP_UTF8, 0, w, -1, image, (int)sizeof image, NULL, NULL);
    n = GetModuleFileNameW(self, w, MAX_PATH);
    if (n && n < MAX_PATH) {
        const WCHAR *b = w + n;
        while (b > w && b[-1] != '\\' && b[-1] != '/') b--;
        WideCharToMultiByte(CP_UTF8, 0, b, -1, dll, (int)sizeof dll, NULL, NULL);
    }
    image[sizeof image - 1] = 0;
    dll[sizeof dll - 1] = 0;
    lstrcpynA(g_dllname, dll, (int)sizeof g_dllname);
    ddc_log("%s %s (%s) loaded into %s (pid %lu) [log via %s]", DDC_VERSION, dll, DDC_BUILD, image,
            (unsigned long)GetCurrentProcessId(), LOG_NAMES[g_logvia]);
}

/* ---------------------------------------------------------------------------------------------- */
/* configuration */

static WCHAR *env_dup(const WCHAR *name) {
    DWORD n = GetEnvironmentVariableW(name, NULL, 0);
    if (!n) return NULL;
    WCHAR *v = HeapAlloc(GetProcessHeap(), 0, (SIZE_T)(n + 1) * sizeof(WCHAR));
    if (!v) return NULL;
    DWORD got = GetEnvironmentVariableW(name, v, n + 1);
    if (!got || got > n) {
        HeapFree(GetProcessHeap(), 0, v);
        return NULL;
    }
    v[got] = 0;
    return v;
}

static int env_is(const WCHAR *name, const WCHAR *value) {
    WCHAR *v = env_dup(name);
    int r = v && lstrcmpiW(v, value) == 0;
    if (v) HeapFree(GetProcessHeap(), 0, v);
    return r;
}

static char *utf8_dup(const WCHAR *p, size_t len) {
    int n = WideCharToMultiByte(CP_UTF8, 0, p, (int)len, NULL, 0, NULL, NULL);
    if (n <= 0) return NULL;
    char *u = HeapAlloc(GetProcessHeap(), 0, (SIZE_T)n + 1);
    if (!u) return NULL;
    WideCharToMultiByte(CP_UTF8, 0, p, (int)len, u, n, NULL, NULL);
    u[n] = 0;
    return u;
}

DDC_DEFINE_PARSE_PATHS(ddc_parse_paths_w, WCHAR)

static void take_path(void *ctx, uint32_t slot, const WCHAR *p, size_t len) {
    (void)ctx;
    char *u = utf8_dup(p, len);
    if (!u) return;
    g_slots[slot].ring_path = u;
    g_slots[slot].configured = 1;
    g_mask |= 1u << slot;
}

static BOOL CALLBACK init_once(PINIT_ONCE once, PVOID param, PVOID *ctx) {
    (void)once; (void)param; (void)ctx;
    for (uint32_t i = 0; i < DDC_SLOTS; i++) g_slots[i].index = i;
    if (env_is(L"DD_DIRECTCONTROLLER_PATHMODE", L"wine")) g_pathmode = PATH_WINE;
    else if (env_is(L"DD_DIRECTCONTROLLER_PATHMODE", L"unix")) g_pathmode = PATH_UNIX;
    else if (env_is(L"DD_DIRECTCONTROLLER_PATHMODE", L"z")) g_pathmode = PATH_Z;
    HMODULE k32 = GetModuleHandleW(L"kernel32.dll");
    if (k32) g_wine_dos = (wine_dos_fn)(void (*)(void))GetProcAddress(k32, "wine_get_dos_file_name");
    WCHAR *paths = env_dup(L"FAKE_EVDEV_MEMFD_PATHS");
    if (paths) {
        ddc_parse_paths_w(paths, take_path, NULL, DDC_SLOTS);
        HeapFree(GetProcessHeap(), 0, paths);
    }
    WCHAR *ctl = env_dup(L"DD_DIRECTCONTROLLER_CONTROL");
    if (ctl) {
        g_ctl_path = utf8_dup(ctl, (size_t)lstrlenW(ctl));
        HeapFree(GetProcessHeap(), 0, ctl);
    }
    WCHAR *dir = env_dup(L"FAKE_EVDEV_DIR");
    char *udir = dir ? utf8_dup(dir, (size_t)lstrlenW(dir)) : NULL;
    if (dir) HeapFree(GetProcessHeap(), 0, dir);
    for (uint32_t i = 0; udir && i < DDC_SLOTS; i++) {
        if (!g_slots[i].configured) continue;
        size_t n = strlen(udir) + 16;
        char *node = HeapAlloc(GetProcessHeap(), 0, n);
        if (!node) continue;
        snprintf(node, n, "%s/event%u", udir, (unsigned)i);
        g_slots[i].node_path = node;
    }
    static const char *const modes[] = {"auto", "wine", "unix", "z"};
    ddc_log("%s %s (%s) slots 0x%x from FAKE_EVDEV_MEMFD_PATHS, pad nodes %s, mode file %s, paths %s%s", DDC_VERSION,
            g_dllname, DDC_BUILD, (unsigned)g_mask, udir ? udir : "(no FAKE_EVDEV_DIR: not checked)",
            g_ctl_path ? g_ctl_path : "(none: direct only)", modes[g_pathmode], g_wine_dos ? "" : " (no wine_get_dos_file_name)");
    if (udir) HeapFree(GetProcessHeap(), 0, udir);
    return TRUE;
}

static INIT_ONCE g_watch_init = INIT_ONCE_STATIC_INIT;
static BOOL CALLBACK watch_once(PINIT_ONCE once, PVOID param, PVOID *ctx);

static void ddc_init(void) {
    InitOnceExecuteOnce(&g_init, init_once, NULL, NULL);
    InitOnceExecuteOnce(&g_watch_init, watch_once, NULL, NULL);
}

/* ---------------------------------------------------------------------------------------------- */
/* ring files */

/* `prefix` + the unix path with '/' turned into '\'. */
static WCHAR *dos_prefixed(const char *u, const WCHAR *prefix) {
    int n = MultiByteToWideChar(CP_UTF8, 0, u, -1, NULL, 0);
    if (n <= 0) return NULL;
    size_t pl = (size_t)lstrlenW(prefix);
    WCHAR *r = HeapAlloc(GetProcessHeap(), 0, (pl + (size_t)n + 1) * sizeof(WCHAR));
    if (!r) return NULL;
    memcpy(r, prefix, pl * sizeof(WCHAR));
    MultiByteToWideChar(CP_UTF8, 0, u, -1, r + pl, n);
    for (WCHAR *c = r + pl; *c; c++)
        if (*c == '/') *c = '\\';
    return r;
}

static WCHAR *dos_path(const char *u, int mode) {
    switch (mode) {
    case PATH_WINE:
        return g_wine_dos ? g_wine_dos(u) : NULL; /* process-heap memory; freed by the caller */
    case PATH_UNIX:
        return dos_prefixed(u, L"\\\\?\\unix");
    case PATH_Z:
        return dos_prefixed(u, L"Z:");
    }
    return NULL;
}

static const int PATH_ORDER[] = {PATH_WINE, PATH_UNIX, PATH_Z};

/* Map `path` read-only: 1 = *view is a valid ring header, 0 = could not open/map it, -1 = there but not
 * a ring this DLL reads. */
static int map_path(const WCHAR *path, const uint8_t **view) {
    HANDLE f = CreateFileW(path, GENERIC_READ, FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE, NULL,
                           OPEN_EXISTING, FILE_ATTRIBUTE_NORMAL, NULL);
    if (f == INVALID_HANDLE_VALUE) return 0;
    LARGE_INTEGER size;
    if (!GetFileSizeEx(f, &size) || size.QuadPart < (LONGLONG)DDC_RING_HEADER_SIZE) {
        CloseHandle(f);
        return -1;
    }
    HANDLE m = CreateFileMappingW(f, NULL, PAGE_READONLY, 0, 0, NULL);
    CloseHandle(f);
    if (!m) return 0;
    const uint8_t *v = MapViewOfFile(m, FILE_MAP_READ, 0, 0, DDC_RING_HEADER_SIZE);
    CloseHandle(m); /* the view keeps the section alive */
    if (!v) return 0;
    if (!ddc_valid(v)) {
        UnmapViewOfFile(v);
        return -1;
    }
    *view = v;
    return 1;
}

/* A new read-only view of slot s's ring header, or NULL (logged once until it opens). */
static const uint8_t *slot_map(ddc_slot *s) {
    int last = 0;
    for (int i = 0; i < 3; i++) {
        int mode = PATH_ORDER[i];
        if (g_pathmode != PATH_AUTO && mode != g_pathmode) continue;
        WCHAR *p = dos_path(s->ring_path, mode);
        if (!p) continue;
        const uint8_t *v = NULL;
        last = map_path(p, &v);
        if (last == 1) {
            char shown[1024];
            WideCharToMultiByte(CP_UTF8, 0, p, -1, shown, (int)sizeof shown, NULL, NULL);
            shown[sizeof shown - 1] = 0;
            s->missing_logged = 0;
            ddc_log("slot %u attached: %s", s->index, shown);
            HeapFree(GetProcessHeap(), 0, p);
            return v;
        }
        HeapFree(GetProcessHeap(), 0, p);
        if (last < 0) break; /* there but not a ring: another path form names the same file */
    }
    if (!s->missing_logged) {
        ddc_log("slot %u: %s %s; not connected, retrying once a second", s->index, s->ring_path,
                last < 0 ? "is not a version-2 controller ring" : "cannot be opened yet");
        s->missing_logged = 1;
    }
    return NULL;
}

static void slot_close(ddc_slot *s) {
    if (s->view) UnmapViewOfFile(s->view);
    s->view = NULL;
    s->have_last = 0;
}

/* Whether fakeinput shows a pad on this slot (its node file exists); no node path = yes. */
static int node_exists(const ddc_slot *s) {
    if (!s->node_path) return 1;
    for (int i = 0; i < 3; i++) {
        int mode = PATH_ORDER[i];
        if (g_pathmode != PATH_AUTO && mode != g_pathmode) continue;
        WCHAR *p = dos_path(s->node_path, mode);
        if (!p) continue;
        DWORD a = GetFileAttributesW(p);
        HeapFree(GetProcessHeap(), 0, p);
        if (a != INVALID_FILE_ATTRIBUTES) return 1;
    }
    return 0;
}

/* Under s->lock: record whether a pad is on the slot, logging a change. */
static void set_node(ddc_slot *s, int present) {
    if (present != s->node_present || !s->absent_logged) {
        if (!present) ddc_log("slot %u: no pad on this slot (%s missing)", s->index, s->node_path);
        else if (s->absent_logged) ddc_log("slot %u: pad present", s->index);
        s->absent_logged = 1;
    }
    s->node_present = present;
}

/* The once-a-second checks of slot s: a view that no longer holds a ring goes, a missing one is opened,
 * the pad node is looked up. The file work happens outside s->lock, so a game thread never waits on it. */
static void slot_check(ddc_slot *s) {
    if (!s->configured) return;
    AcquireSRWLockExclusive(&s->lock);
    if (s->view && !ddc_valid(s->view)) {
        ddc_log("slot %u: its ring file no longer holds a controller ring, re-opening", s->index);
        slot_close(s);
    }
    int need = !s->view;
    ReleaseSRWLockExclusive(&s->lock);
    const uint8_t *v = need ? slot_map(s) : NULL;
    int present = node_exists(s);
    AcquireSRWLockExclusive(&s->lock);
    if (v && !s->view) {
        s->view = v;
        s->have_last = 0;
        v = NULL;
    }
    set_node(s, present);
    ReleaseSRWLockExclusive(&s->lock);
    if (v) UnmapViewOfFile(v);
}

/* Under s->lock. The current snapshot into *out; returns 1 if the slot is connected. */
static int slot_read(ddc_slot *s, ddc_snap *out) {
    if (!s->configured) return 0;
    if (!__atomic_load_n(&g_watching, __ATOMIC_ACQUIRE)) {
        /* no background thread: the checks run here, at most once a second */
        ULONGLONG now = GetTickCount64();
        if (!s->next_check || now >= s->next_check) {
            s->next_check = now + DDC_RECHECK_MS;
            if (s->view && !ddc_valid(s->view)) slot_close(s);
            if (!s->view) {
                s->view = slot_map(s);
                s->have_last = 0;
            }
            set_node(s, node_exists(s));
        }
    }
    if (!s->view || !s->node_present) return 0;
    if (ddc_snapshot(s->view, out, DDC_SNAP_ATTEMPTS)) {
        s->last = *out;
        s->have_last = 1;
    } else if (s->have_last) {
        *out = s->last; /* the writer kept lapping this read: last good state */
    } else {
        return 0;
    }
    return 1;
}

/* Connected or not, for the APIs that need nothing else (takes the slot lock itself). */
static int connected(DWORD idx) {
    ddc_init();
    ddc_slot *s = &g_slots[idx];
    ddc_snap snap;
    AcquireSRWLockExclusive(&s->lock);
    int c = slot_read(s, &snap);
    ReleaseSRWLockExclusive(&s->lock);
    return c;
}

/* ---------------------------------------------------------------------------------------------- */
/* Wine's own xinput: the pass-through mode and the rumble path */

typedef DWORD(WINAPI *fx_state_fn)(DWORD, DDC_STATE *);
typedef DWORD(WINAPI *fx_set_fn)(DWORD, DDC_VIBRATION *);
typedef DWORD(WINAPI *fx_caps_fn)(DWORD, DWORD, DDC_CAPABILITIES *);
typedef DWORD(WINAPI *fx_caps_ex_fn)(DWORD, DWORD, DWORD, DDC_CAPABILITIES_EX *);
typedef void(WINAPI *fx_enable_fn)(BOOL);
typedef DWORD(WINAPI *fx_battery_fn)(DWORD, BYTE, DDC_BATTERY_INFORMATION *);
typedef DWORD(WINAPI *fx_keystroke_fn)(DWORD, DWORD, DDC_KEYSTROKE *);
typedef DWORD(WINAPI *fx_power_off_fn)(DWORD);

static struct {
    INIT_ONCE once;
    volatile LONG ok;
    fx_state_fn get_state, get_state_ex;
    fx_set_fn set_state;
    fx_caps_fn caps;
    fx_caps_ex_fn caps_ex;
    fx_enable_fn enable;
    fx_battery_fn battery;
    fx_keystroke_fn keystroke;
    fx_power_off_fn power_off;
} g_fwd = {INIT_ONCE_STATIC_INIT, 0, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL};

/* 1 if the file at `path` is one of our own DLLs (it carries our marker). */
static int file_is_ours(const WCHAR *path) {
    HANDLE f = CreateFileW(path, GENERIC_READ, FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE, NULL, OPEN_EXISTING,
                           FILE_ATTRIBUTE_NORMAL, NULL);
    if (f == INVALID_HANDLE_VALUE) return 0;
    static const char marker[] = "dd-directcontroller: ";
    char *buf = HeapAlloc(GetProcessHeap(), 0, 65536 + sizeof marker);
    if (!buf) {
        CloseHandle(f);
        return 0;
    }
    size_t keep = 0;
    int found = 0;
    for (;;) {
        DWORD got = 0;
        if (!ReadFile(f, buf + keep, 65536, &got, NULL) || !got) break;
        size_t n = keep + got;
        for (size_t i = 0; i + sizeof marker - 1 <= n && !found; i++)
            if (buf[i] == 'd' && !memcmp(buf + i, marker, sizeof marker - 1)) found = 1;
        if (found) break;
        keep = sizeof marker - 1 < n ? sizeof marker - 1 : n;
        memmove(buf, buf + n - keep, keep);
    }
    HeapFree(GetProcessHeap(), 0, buf);
    CloseHandle(f);
    return found;
}

/* Never from DllMain: the first rumble or pass-through request loads the copy. */
static BOOL CALLBACK fwd_once(PINIT_ONCE once, PVOID param, PVOID *ctx) {
    (void)once; (void)param; (void)ctx;
    HMODULE h = LoadLibraryExW(DDC_WINE_COPY, NULL, LOAD_LIBRARY_SEARCH_SYSTEM32);
    if (!h) {
        ddc_log("%ls does not load from system32 (error %lu): no rumble, no pass-through", DDC_WINE_COPY,
                (unsigned long)GetLastError());
        return TRUE;
    }
    WCHAR path[MAX_PATH];
    char shown[MAX_PATH * 3] = "?";
    DWORD n = GetModuleFileNameW(h, path, MAX_PATH);
    if (n && n < MAX_PATH) WideCharToMultiByte(CP_UTF8, 0, path, -1, shown, (int)sizeof shown, NULL, NULL);
    shown[sizeof shown - 1] = 0;
    if (h == g_module || (n && n < MAX_PATH && file_is_ours(path))) {
        ddc_log("%s is one of our own DLLs, not Wine's xinput: no rumble, no pass-through", shown);
        FreeLibrary(h);
        return TRUE;
    }
    g_fwd.get_state = (fx_state_fn)(void (*)(void))GetProcAddress(h, "XInputGetState");
    g_fwd.set_state = (fx_set_fn)(void (*)(void))GetProcAddress(h, "XInputSetState");
    g_fwd.caps = (fx_caps_fn)(void (*)(void))GetProcAddress(h, "XInputGetCapabilities");
    g_fwd.enable = (fx_enable_fn)(void (*)(void))GetProcAddress(h, "XInputEnable");
    g_fwd.battery = (fx_battery_fn)(void (*)(void))GetProcAddress(h, "XInputGetBatteryInformation");
    g_fwd.keystroke = (fx_keystroke_fn)(void (*)(void))GetProcAddress(h, "XInputGetKeystroke");
    g_fwd.get_state_ex = (fx_state_fn)(void (*)(void))GetProcAddress(h, (LPCSTR)(ULONG_PTR)100);
    g_fwd.caps_ex = (fx_caps_ex_fn)(void (*)(void))GetProcAddress(h, (LPCSTR)(ULONG_PTR)108);
    g_fwd.power_off = (fx_power_off_fn)(void (*)(void))GetProcAddress(h, (LPCSTR)(ULONG_PTR)103);
    if (!g_fwd.get_state || !g_fwd.set_state || !g_fwd.caps || !g_fwd.enable || !g_fwd.get_state_ex) {
        ddc_log("%s lacks XInputGetState/SetState/GetCapabilities/Enable/#100: no rumble, no pass-through", shown);
        FreeLibrary(h);
        return TRUE;
    }
    __atomic_store_n(&g_fwd.ok, 1, __ATOMIC_RELEASE);
    ddc_log("Wine's xinput loaded from %s (#108 %s, battery %s, keystroke %s)", shown, g_fwd.caps_ex ? "yes" : "no",
            g_fwd.battery ? "yes" : "no", g_fwd.keystroke ? "yes" : "no");
    return TRUE;
}

static int fwd_ready(void) {
    InitOnceExecuteOnce(&g_fwd.once, fwd_once, NULL, NULL);
    return __atomic_load_n(&g_fwd.ok, __ATOMIC_ACQUIRE) != 0;
}

/* Our worker threads run this DLL's code until the process ends, so the DLL stays mapped from the first one on:
 * a game that loads XInput, calls it and frees it again must not leave a thread running unmapped code. */
static BOOL CALLBACK pin_once(PINIT_ONCE once, PVOID param, PVOID *ctx) {
    (void)once; (void)param; (void)ctx;
    HMODULE self = NULL;
    if (!GetModuleHandleExW(GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS | GET_MODULE_HANDLE_EX_FLAG_PIN,
                            (LPCWSTR)(void *)&pin_once, &self)) {
        ddc_log("cannot keep the DLL loaded (error %lu): no background threads", (unsigned long)GetLastError());
        return FALSE;
    }
    return TRUE;
}

static INIT_ONCE g_pin = INIT_ONCE_STATIC_INIT;
static int pinned(void) {
    return InitOnceExecuteOnce(&g_pin, pin_once, NULL, NULL) != 0;
}

/* Direct mode's rumble: XInputSetState records the speeds, a worker hands changes to Wine's xinput. */
static struct {
    INIT_ONCE once;
    SRWLOCK lock;
    HANDLE wake;              /* auto-reset; NULL = no worker (rumble off) */
    WORD game_l[DDC_SLOTS], game_r[DDC_SLOTS];
    WORD sent_l[DDC_SLOTS], sent_r[DDC_SLOTS];
    int sent_valid[DDC_SLOTS];
    int set_logged[DDC_SLOTS];
    int logged_on[DDC_SLOTS];
    DWORD log_tick[DDC_SLOTS];
} g_rumble = {INIT_ONCE_STATIC_INIT, SRWLOCK_INIT, NULL, {0}, {0}, {0}, {0}, {0}, {0}, {0}, {0}};

static DWORD WINAPI rumble_worker(LPVOID param) {
    (void)param;
    for (;;) {
        WaitForSingleObject(g_rumble.wake, INFINITE);
        if (__atomic_load_n(&g_mode, __ATOMIC_ACQUIRE) != MODE_DIRECT) continue; /* pass-through sets them itself */
        for (DWORD i = 0; i < DDC_SLOTS; i++) {
            int on = __atomic_load_n(&g_enabled, __ATOMIC_ACQUIRE) != 0;
            AcquireSRWLockExclusive(&g_rumble.lock);
            WORD l = on ? g_rumble.game_l[i] : 0, r = on ? g_rumble.game_r[i] : 0;
            int due = !g_rumble.sent_valid[i] ? (l || r) : (l != g_rumble.sent_l[i] || r != g_rumble.sent_r[i]);
            if (due) {
                g_rumble.sent_l[i] = l;
                g_rumble.sent_r[i] = r;
                g_rumble.sent_valid[i] = 1;
            }
            int note = 0;
            if (due && (l || r) != g_rumble.logged_on[i]) {
                DWORD t = GetTickCount();
                if (!g_rumble.log_tick[i] || t - g_rumble.log_tick[i] >= 500u) {
                    note = 1;
                    g_rumble.logged_on[i] = (l || r);
                    g_rumble.log_tick[i] = t ? t : 1;
                }
            }
            ReleaseSRWLockExclusive(&g_rumble.lock);
            if (!due) continue;
            DDC_VIBRATION v = {l, r};
            DWORD rc = g_fwd.set_state(i, &v);
            if (note) ddc_log("slot %u: motors %s (low %u, high %u) -> Wine's xinput returned %lu", (unsigned)i,
                              (l || r) ? "ON" : "off", (unsigned)l, (unsigned)r, (unsigned long)rc);
        }
    }
    return 0;
}

static BOOL CALLBACK rumble_once(PINIT_ONCE once, PVOID param, PVOID *ctx) {
    (void)once; (void)param; (void)ctx;
    if (!fwd_ready() || !pinned()) return TRUE;
    HANDLE wake = CreateEventW(NULL, FALSE, FALSE, NULL);
    HANDLE t = wake ? CreateThread(NULL, 0, rumble_worker, NULL, 0, NULL) : NULL;
    if (!t) {
        ddc_log("rumble off: no worker thread (error %lu)", (unsigned long)GetLastError());
        if (wake) CloseHandle(wake);
        return TRUE;
    }
    CloseHandle(t);
    __atomic_store_n(&g_rumble.wake, wake, __ATOMIC_RELEASE);
    ddc_log("rumble through Wine's xinput on a worker thread (%s, %s)", g_dllname, DDC_BUILD);
    return TRUE;
}

static void rumble_wake(void) {
    InitOnceExecuteOnce(&g_rumble.once, rumble_once, NULL, NULL);
    HANDLE w = __atomic_load_n(&g_rumble.wake, __ATOMIC_ACQUIRE);
    if (w) SetEvent(w);
}

/* ---------------------------------------------------------------------------------------------- */
/* mode file and the background thread */

/* The mode file's first byte: 1 = '1' (direct), 0 = '0' (pass-through), -1 = no file or another byte. */
static int read_mode_file(void) {
    for (int i = 0; i < 3; i++) {
        int mode = PATH_ORDER[i];
        if (g_pathmode != PATH_AUTO && mode != g_pathmode) continue;
        WCHAR *p = dos_path(g_ctl_path, mode);
        if (!p) continue;
        HANDLE f = CreateFileW(p, GENERIC_READ, FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE, NULL, OPEN_EXISTING,
                               FILE_ATTRIBUTE_NORMAL, NULL);
        HeapFree(GetProcessHeap(), 0, p);
        if (f == INVALID_HANDLE_VALUE) continue;
        char c = 0;
        DWORD got = 0;
        BOOL ok = ReadFile(f, &c, 1, &got, NULL);
        CloseHandle(f);
        if (ok && got == 1 && (c == '0' || c == '1')) return c == '1';
        return -1;
    }
    return -1;
}

static void apply_mode(int direct) {
    LONG want = direct ? MODE_DIRECT : MODE_FORWARD;
    if (__atomic_load_n(&g_mode, __ATOMIC_ACQUIRE) == want) return;
    if (want == MODE_FORWARD) {
        static int refused;
        if (!fwd_ready()) {
            if (!refused) ddc_log("pass-through asked for, but Wine's xinput is not available: staying direct");
            refused = 1;
            return;
        }
        g_fwd.enable(__atomic_load_n(&g_enabled, __ATOMIC_ACQUIRE) ? TRUE : FALSE);
        __atomic_store_n(&g_mode, MODE_FORWARD, __ATOMIC_RELEASE);
        ddc_log("mode: pass-through (every call goes to Wine's xinput)");
    } else {
        __atomic_store_n(&g_mode, MODE_DIRECT, __ATOMIC_RELEASE);
        /* the motors were last set through Wine's xinput: the game's speeds go out again from here */
        AcquireSRWLockExclusive(&g_rumble.lock);
        for (uint32_t i = 0; i < DDC_SLOTS; i++) g_rumble.sent_valid[i] = 0;
        ReleaseSRWLockExclusive(&g_rumble.lock);
        HANDLE w = __atomic_load_n(&g_rumble.wake, __ATOMIC_ACQUIRE);
        if (w) SetEvent(w);
        ddc_log("mode: direct (XInput from the pad state)");
    }
}

static DWORD WINAPI watch_thread(LPVOID param) {
    (void)param;
    ULONGLONG next_slots = GetTickCount64() + DDC_RECHECK_MS;
    for (;;) {
        Sleep(DDC_CTL_POLL_MS);
        if (g_ctl_path) {
            int m = read_mode_file();
            if (m >= 0) apply_mode(m);
        }
        ULONGLONG now = GetTickCount64();
        if (now >= next_slots) {
            next_slots = now + DDC_RECHECK_MS;
            for (uint32_t i = 0; i < DDC_SLOTS; i++) slot_check(&g_slots[i]);
        }
    }
    return 0;
}

/* After init_once, in the first call: the slots are checked and the mode read now, so that call already
 * sees the pad and the right mode; then the background thread takes over. */
static BOOL CALLBACK watch_once(PINIT_ONCE once, PVOID param, PVOID *ctx) {
    (void)once; (void)param; (void)ctx;
    for (uint32_t i = 0; i < DDC_SLOTS; i++) slot_check(&g_slots[i]);
    if (g_ctl_path) {
        int m = read_mode_file();
        if (m >= 0) apply_mode(m);
        ddc_log("start mode: %s", __atomic_load_n(&g_mode, __ATOMIC_ACQUIRE) == MODE_FORWARD ? "pass-through" : "direct");
    }
    HANDLE t = pinned() ? CreateThread(NULL, 0, watch_thread, NULL, 0, NULL) : NULL;
    if (t) {
        CloseHandle(t);
        __atomic_store_n(&g_watching, 1, __ATOMIC_RELEASE);
    } else {
        ddc_log("no background thread (error %lu): checks run in the calls, the mode stays as it started",
                (unsigned long)GetLastError());
    }
    return TRUE;
}

/* 1 if the calls go to Wine's xinput. */
static int forwarding(void) {
    ddc_init();
    return __atomic_load_n(&g_mode, __ATOMIC_ACQUIRE) == MODE_FORWARD;
}

/* ---------------------------------------------------------------------------------------------- */
/* exports */

static DWORD get_state(DWORD idx, DDC_STATE *st, int guide) {
    if (idx >= DDC_SLOTS || !st) return ERROR_BAD_ARGUMENTS;
    ddc_init();
    ddc_slot *s = &g_slots[idx];
    ddc_snap snap;
    DWORD ret;
    AcquireSRWLockExclusive(&s->lock);
    if (slot_read(s, &snap)) {
        /* A new packet number for every new publish and for a new ring generation. */
        if (!s->seen_valid || s->seen_seq != snap.seq || s->seen_gen != snap.generation) {
            s->packet++;
            s->seen_seq = snap.seq;
            s->seen_gen = snap.generation;
            s->seen_valid = 1;
        }
        ddc_pad p;
        ddc_map(&snap, guide, &p);
        if (!__atomic_load_n(&g_enabled, __ATOMIC_ACQUIRE)) memset(&p, 0, sizeof p);
        st->dwPacketNumber = s->packet;
        st->Gamepad.wButtons = p.buttons;
        st->Gamepad.bLeftTrigger = p.lt;
        st->Gamepad.bRightTrigger = p.rt;
        st->Gamepad.sThumbLX = p.lx;
        st->Gamepad.sThumbLY = p.ly;
        st->Gamepad.sThumbRX = p.rx;
        st->Gamepad.sThumbRY = p.ry;
        ret = ERROR_SUCCESS;
    } else {
        s->seen_valid = 0;
        ret = ERROR_DEVICE_NOT_CONNECTED;
    }
    ReleaseSRWLockExclusive(&s->lock);
    return ret;
}

DWORD WINAPI XInputGetState(DWORD dwUserIndex, DDC_STATE *pState) {
    if (dwUserIndex >= DDC_SLOTS || !pState) return ERROR_BAD_ARGUMENTS;
    if (forwarding()) return g_fwd.get_state(dwUserIndex, pState);
    return get_state(dwUserIndex, pState, 0);
}

DWORD WINAPI XInputGetStateEx(DWORD dwUserIndex, DDC_STATE *pState) {
    if (dwUserIndex >= DDC_SLOTS || !pState) return ERROR_BAD_ARGUMENTS;
    if (forwarding()) return g_fwd.get_state_ex(dwUserIndex, pState);
    return get_state(dwUserIndex, pState, 1);
}

DWORD WINAPI XInputSetState(DWORD dwUserIndex, DDC_VIBRATION *pVibration) {
    if (dwUserIndex >= DDC_SLOTS || !pVibration) return ERROR_BAD_ARGUMENTS;
    int fwd = forwarding();
    int conn = fwd || connected(dwUserIndex);
    WORD l = conn ? pVibration->wLeftMotorSpeed : 0, r = conn ? pVibration->wRightMotorSpeed : 0;
    AcquireSRWLockExclusive(&g_rumble.lock);
    int changed = g_rumble.game_l[dwUserIndex] != l || g_rumble.game_r[dwUserIndex] != r;
    g_rumble.game_l[dwUserIndex] = l; /* kept in pass-through too: direct mode resends them */
    g_rumble.game_r[dwUserIndex] = r;
    int first = !g_rumble.set_logged[dwUserIndex];
    g_rumble.set_logged[dwUserIndex] = 1;
    ReleaseSRWLockExclusive(&g_rumble.lock);
    if (fwd) return g_fwd.set_state(dwUserIndex, pVibration);
    if (first)
        ddc_log("slot %u: first XInputSetState in this process (%s, %s): low %u, high %u -> %s", (unsigned)dwUserIndex,
                g_dllname, DDC_BUILD, (unsigned)pVibration->wLeftMotorSpeed, (unsigned)pVibration->wRightMotorSpeed,
                conn ? "ERROR_SUCCESS" : "ERROR_DEVICE_NOT_CONNECTED (no pad on this slot)");
    if (changed || first) {
        rumble_wake();
        if (!__atomic_load_n(&g_rumble.wake, __ATOMIC_ACQUIRE) && conn && fwd_ready()) {
            /* no worker: Wine's own synchronous way; XInputEnable reaches Wine's xinput too, which holds the
             * speeds while disabled and sends the latest again when enabled */
            DDC_VIBRATION v = {l, r};
            g_fwd.set_state(dwUserIndex, &v);
        }
    }
    return conn ? ERROR_SUCCESS : ERROR_DEVICE_NOT_CONNECTED;
}

void WINAPI XInputEnable(BOOL enable) {
    LONG was = __atomic_exchange_n(&g_enabled, enable ? 1 : 0, __ATOMIC_ACQ_REL);
    if (forwarding()) {
        g_fwd.enable(enable ? TRUE : FALSE);
        return;
    }
    HANDLE w = __atomic_load_n(&g_rumble.wake, __ATOMIC_ACQUIRE);
    if (w) {
        if (was != (enable ? 1 : 0)) SetEvent(w);
    } else if (__atomic_load_n(&g_fwd.ok, __ATOMIC_ACQUIRE)) {
        g_fwd.enable(enable ? TRUE : FALSE); /* no worker: Wine's xinput stops and resumes the motors */
    }
}

static void fill_caps(DDC_CAPABILITIES *c) {
    memset(c, 0, sizeof *c);
    c->Type = DDC_DEVTYPE_GAMEPAD;
    c->SubType = DDC_DEVSUBTYPE_GAMEPAD;
    c->Flags = 0;
    c->Gamepad.wButtons = 0xf3ff; /* every button but Guide (and the reserved 0x0800) */
    c->Gamepad.bLeftTrigger = 0xff;
    c->Gamepad.bRightTrigger = 0xff;
    c->Gamepad.sThumbLX = (SHORT)0xffc0;
    c->Gamepad.sThumbLY = (SHORT)0xffc0;
    c->Gamepad.sThumbRX = (SHORT)0xffc0;
    c->Gamepad.sThumbRY = (SHORT)0xffc0;
    c->Vibration.wLeftMotorSpeed = 0xffff;
    c->Vibration.wRightMotorSpeed = 0xffff;
}

DWORD WINAPI XInputGetCapabilities(DWORD dwUserIndex, DWORD dwFlags, DDC_CAPABILITIES *pCapabilities) {
    if (dwUserIndex >= DDC_SLOTS || !pCapabilities || (dwFlags & ~DDC_FLAG_GAMEPAD)) return ERROR_BAD_ARGUMENTS;
    if (forwarding()) return g_fwd.caps(dwUserIndex, dwFlags, pCapabilities);
    if (!connected(dwUserIndex)) return ERROR_DEVICE_NOT_CONNECTED;
    fill_caps(pCapabilities);
    return ERROR_SUCCESS;
}

DWORD WINAPI XInputGetCapabilitiesEx(DWORD dwReserved, DWORD dwUserIndex, DWORD dwFlags, DDC_CAPABILITIES_EX *pCapabilities) {
    if (dwReserved != 1 || dwUserIndex >= DDC_SLOTS || !pCapabilities || (dwFlags & ~DDC_FLAG_GAMEPAD))
        return ERROR_BAD_ARGUMENTS;
    if (forwarding()) {
        if (g_fwd.caps_ex) return g_fwd.caps_ex(dwReserved, dwUserIndex, dwFlags, pCapabilities);
        memset(pCapabilities, 0, sizeof *pCapabilities); /* a Wine without #108: its capabilities, the pad's ids */
        DWORD r = g_fwd.caps(dwUserIndex, dwFlags, &pCapabilities->Capabilities);
        if (r == ERROR_SUCCESS) {
            pCapabilities->VendorId = DDC_VID;
            pCapabilities->ProductId = DDC_PID;
            pCapabilities->VersionNumber = DDC_PVER;
        }
        return r;
    }
    if (!connected(dwUserIndex)) return ERROR_DEVICE_NOT_CONNECTED;
    memset(pCapabilities, 0, sizeof *pCapabilities);
    fill_caps(&pCapabilities->Capabilities);
    pCapabilities->VendorId = DDC_VID;
    pCapabilities->ProductId = DDC_PID;
    pCapabilities->VersionNumber = DDC_PVER;
    return ERROR_SUCCESS;
}

DWORD WINAPI XInputGetBatteryInformation(DWORD dwUserIndex, BYTE devType, DDC_BATTERY_INFORMATION *pInfo) {
    if (dwUserIndex >= DDC_SLOTS || !pInfo) return ERROR_BAD_ARGUMENTS;
    if (devType != DDC_BATTERY_DEVTYPE_GAMEPAD && devType != DDC_BATTERY_DEVTYPE_HEADSET) return ERROR_BAD_ARGUMENTS;
    if (forwarding() && g_fwd.battery) return g_fwd.battery(dwUserIndex, devType, pInfo);
    if (!connected(dwUserIndex)) return ERROR_DEVICE_NOT_CONNECTED;
    if (devType == DDC_BATTERY_DEVTYPE_GAMEPAD) {
        pInfo->BatteryType = DDC_BATTERY_TYPE_WIRED;
        pInfo->BatteryLevel = DDC_BATTERY_LEVEL_FULL;
    } else {
        pInfo->BatteryType = DDC_BATTERY_TYPE_DISCONNECTED; /* no headset */
        pInfo->BatteryLevel = DDC_BATTERY_LEVEL_EMPTY;
    }
    return ERROR_SUCCESS;
}

DWORD WINAPI XInputGetDSoundAudioDeviceGuids(DWORD dwUserIndex, GUID *pRender, GUID *pCapture) {
    if (dwUserIndex >= DDC_SLOTS || !pRender || !pCapture) return ERROR_BAD_ARGUMENTS;
    if (!connected(dwUserIndex)) return ERROR_DEVICE_NOT_CONNECTED;
    memset(pRender, 0, sizeof *pRender); /* GUID_NULL: no headset */
    memset(pCapture, 0, sizeof *pCapture);
    return ERROR_SUCCESS;
}

DWORD WINAPI XInputGetAudioDeviceIds(DWORD dwUserIndex, LPWSTR pRenderDeviceId, UINT *pRenderCount,
                                     LPWSTR pCaptureDeviceId, UINT *pCaptureCount) {
    if (dwUserIndex >= DDC_SLOTS) return ERROR_BAD_ARGUMENTS;
    if (!connected(dwUserIndex)) return ERROR_DEVICE_NOT_CONNECTED;
    if (pRenderCount) {
        if (pRenderDeviceId && *pRenderCount) pRenderDeviceId[0] = 0;
        *pRenderCount = 0;
    }
    if (pCaptureCount) {
        if (pCaptureDeviceId && *pCaptureCount) pCaptureDeviceId[0] = 0;
        *pCaptureCount = 0;
    }
    return ERROR_SUCCESS;
}

/* XInputGetKeystroke: one key event per call, from the difference between the state this slot's
 * keystroke reader last reported and the current one. */
static const WORD KEY_VK[16] = {
    0x5800, 0x5801, 0x5802, 0x5803, /* VK_PAD_A B X Y */
    0x5804, 0x5805, 0x5806, 0x5807, /* RSHOULDER LSHOULDER LTRIGGER RTRIGGER */
    0x5810, 0x5811, 0x5812, 0x5813, /* DPAD_UP DOWN LEFT RIGHT */
    0x5814, 0x5815, 0x5816, 0x5817, /* START BACK LTHUMB_PRESS RTHUMB_PRESS */
};

static uint32_t key_mask(const ddc_pad *p) {
    uint32_t m = 0;
    if (p->buttons & DDC_XI_A) m |= 1u << 0;
    if (p->buttons & DDC_XI_B) m |= 1u << 1;
    if (p->buttons & DDC_XI_X) m |= 1u << 2;
    if (p->buttons & DDC_XI_Y) m |= 1u << 3;
    if (p->buttons & DDC_XI_RIGHT_SHOULDER) m |= 1u << 4;
    if (p->buttons & DDC_XI_LEFT_SHOULDER) m |= 1u << 5;
    if (p->lt > DDC_TRIGGER_THRESHOLD) m |= 1u << 6;
    if (p->rt > DDC_TRIGGER_THRESHOLD) m |= 1u << 7;
    if (p->buttons & DDC_XI_DPAD_UP) m |= 1u << 8;
    if (p->buttons & DDC_XI_DPAD_DOWN) m |= 1u << 9;
    if (p->buttons & DDC_XI_DPAD_LEFT) m |= 1u << 10;
    if (p->buttons & DDC_XI_DPAD_RIGHT) m |= 1u << 11;
    if (p->buttons & DDC_XI_START) m |= 1u << 12;
    if (p->buttons & DDC_XI_BACK) m |= 1u << 13;
    if (p->buttons & DDC_XI_LEFT_THUMB) m |= 1u << 14;
    if (p->buttons & DDC_XI_RIGHT_THUMB) m |= 1u << 15;
    return m;
}

/* VK_PAD_xTHUMB_UP, DOWN, RIGHT, LEFT, UPLEFT, UPRIGHT, DOWNRIGHT, DOWNLEFT = base + 0..7 */
static WORD thumb_key(int16_t x, int16_t y, WORD base) {
    int up = y > DDC_THUMB_KEY_THRESHOLD, down = y < -DDC_THUMB_KEY_THRESHOLD;
    int right = x > DDC_THUMB_KEY_THRESHOLD, left = x < -DDC_THUMB_KEY_THRESHOLD;
    if (up && left) return (WORD)(base + 4);
    if (up && right) return (WORD)(base + 5);
    if (down && right) return (WORD)(base + 6);
    if (down && left) return (WORD)(base + 7);
    if (up) return base;
    if (down) return (WORD)(base + 1);
    if (right) return (WORD)(base + 2);
    if (left) return (WORD)(base + 3);
    return 0;
}

static void key_event(DDC_KEYSTROKE *k, WORD vk, int down, DWORD idx) {
    k->VirtualKey = vk;
    k->Unicode = 0;
    k->Flags = down ? DDC_KEYSTROKE_KEYDOWN : DDC_KEYSTROKE_KEYUP;
    k->UserIndex = (BYTE)idx;
    k->HidCode = 0;
}

static DWORD keystroke_one(DWORD idx, DDC_KEYSTROKE *k) {
    ddc_init();
    ddc_slot *s = &g_slots[idx];
    ddc_snap snap;
    DWORD ret = ERROR_EMPTY;
    AcquireSRWLockExclusive(&s->lock);
    if (!slot_read(s, &snap)) {
        s->ks_valid = 0;
        ReleaseSRWLockExclusive(&s->lock);
        return ERROR_DEVICE_NOT_CONNECTED;
    }
    ddc_pad p;
    ddc_map(&snap, 0, &p);
    if (!__atomic_load_n(&g_enabled, __ATOMIC_ACQUIRE)) memset(&p, 0, sizeof p);
    if (!s->ks_valid) {
        s->ks_mask = 0;
        s->ks_ldir = s->ks_rdir = 0;
        s->ks_valid = 1;
    }
    uint32_t cur = key_mask(&p), diff = cur ^ s->ks_mask;
    WORD ld = thumb_key(p.lx, p.ly, 0x5820), rd = thumb_key(p.rx, p.ry, 0x5830);
    if (diff) {
        uint32_t b = 0;
        while (!(diff & (1u << b))) b++;
        s->ks_mask ^= 1u << b;
        key_event(k, KEY_VK[b], (cur >> b) & 1u, idx);
        ret = ERROR_SUCCESS;
    } else if (ld != s->ks_ldir) {
        if (s->ks_ldir) {
            key_event(k, s->ks_ldir, 0, idx);
            s->ks_ldir = 0;
        } else {
            key_event(k, ld, 1, idx);
            s->ks_ldir = ld;
        }
        ret = ERROR_SUCCESS;
    } else if (rd != s->ks_rdir) {
        if (s->ks_rdir) {
            key_event(k, s->ks_rdir, 0, idx);
            s->ks_rdir = 0;
        } else {
            key_event(k, rd, 1, idx);
            s->ks_rdir = rd;
        }
        ret = ERROR_SUCCESS;
    }
    ReleaseSRWLockExclusive(&s->lock);
    return ret;
}

DWORD WINAPI XInputGetKeystroke(DWORD dwUserIndex, DWORD dwReserved, DDC_KEYSTROKE *pKeystroke) {
    if (!pKeystroke) return ERROR_BAD_ARGUMENTS;
    if (dwUserIndex >= DDC_SLOTS && dwUserIndex != DDC_USER_ANY) return ERROR_BAD_ARGUMENTS;
    if (forwarding()) return g_fwd.keystroke ? g_fwd.keystroke(dwUserIndex, dwReserved, pKeystroke) : ERROR_EMPTY;
    if (dwUserIndex == DDC_USER_ANY) {
        int any = 0;
        for (DWORD i = 0; i < DDC_SLOTS; i++) {
            DWORD r = keystroke_one(i, pKeystroke);
            if (r == ERROR_SUCCESS) return r;
            if (r == ERROR_EMPTY) any = 1;
        }
        return any ? ERROR_EMPTY : ERROR_DEVICE_NOT_CONNECTED;
    }
    return keystroke_one(dwUserIndex, pKeystroke);
}

/* Ordinal 101. dwFlag 0 waits (polling every 8 ms) until Guide is pressed, the slot disconnects or
 * XInputCancelGuideButtonWait is called; the asynchronous form is not supported. */
DWORD WINAPI XInputWaitForGuideButton(DWORD dwUserIndex, DWORD dwFlag, LPVOID pVoid) {
    (void)pVoid;
    if (dwUserIndex >= DDC_SLOTS) return ERROR_BAD_ARGUMENTS;
    if (dwFlag) return ERROR_NOT_SUPPORTED;
    ddc_init();
    ddc_slot *s = &g_slots[dwUserIndex];
    LONG gen = __atomic_load_n(&s->guide_cancel, __ATOMIC_ACQUIRE);
    for (;;) {
        int c, pressed;
        if (forwarding()) {
            DDC_STATE st;
            c = g_fwd.get_state_ex(dwUserIndex, &st) == ERROR_SUCCESS;
            pressed = c && (st.Gamepad.wButtons & DDC_XI_GUIDE);
        } else {
            ddc_snap snap;
            AcquireSRWLockExclusive(&s->lock);
            c = slot_read(s, &snap);
            ReleaseSRWLockExclusive(&s->lock);
            pressed = c && (snap.buttons & (1u << DDC_B_MODE));
        }
        if (!c) return ERROR_DEVICE_NOT_CONNECTED;
        if (pressed) return ERROR_SUCCESS;
        if (__atomic_load_n(&s->guide_cancel, __ATOMIC_ACQUIRE) != gen) return ERROR_SUCCESS;
        Sleep(8);
    }
}

/* Ordinal 102. */
DWORD WINAPI XInputCancelGuideButtonWait(DWORD dwUserIndex) {
    if (dwUserIndex >= DDC_SLOTS) return ERROR_BAD_ARGUMENTS;
    ddc_init();
    __atomic_add_fetch(&g_slots[dwUserIndex].guide_cancel, 1, __ATOMIC_ACQ_REL);
    return ERROR_SUCCESS;
}

/* Ordinal 103. The pad is the device's own (or the app's); there is nothing to power off. */
DWORD WINAPI XInputPowerOffController(DWORD dwUserIndex) {
    if (dwUserIndex >= DDC_SLOTS) return ERROR_BAD_ARGUMENTS;
    if (forwarding()) {
        if (g_fwd.power_off) return g_fwd.power_off(dwUserIndex);
        DDC_STATE st; /* a Wine without #103: connected as Wine sees it */
        return g_fwd.get_state(dwUserIndex, &st) == ERROR_SUCCESS ? ERROR_SUCCESS : ERROR_DEVICE_NOT_CONNECTED;
    }
    return connected(dwUserIndex) ? ERROR_SUCCESS : ERROR_DEVICE_NOT_CONNECTED;
}

BOOL WINAPI DllMain(HINSTANCE instance, DWORD reason, LPVOID reserved) {
    (void)reserved;
    if (reason == DLL_PROCESS_ATTACH) {
        g_module = instance;
        DisableThreadLibraryCalls(instance);
        log_attach(instance);
    }
    return TRUE;
}
