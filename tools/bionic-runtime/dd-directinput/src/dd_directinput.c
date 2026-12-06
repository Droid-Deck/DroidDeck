/*
 * dd-directinput: an XInput DLL that reads the pad straight from DroidDeck's controller ring files.
 * Based on Bannerlator's direct XInput DLL (The412Banner/Bannerlator, GPL-3.0).
 *
 * WHY
 *   Wine's own xinput reads the HID reports winebus makes from the evdev events fakeinput_steam.cpp
 *   replays out of the ring, one report per change, through a queue per handle. A game that reads them
 *   slower than the pad reports gets old stick positions: the character keeps moving after the stick is
 *   let go. XInput is a "current state" API, so this DLL answers XInputGetState from the snapshot of the
 *   whole pad the app keeps in each ring file's header (dd_directinput_ring.h): no queue, nothing to fall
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
 *   dd-directinput-wine-xinput.dll, so rumble takes DroidDeck's usual path (winebus force feedback,
 *   fakeinput, the app's vibration and its Game vibration switch). Wine's XInputSetState holds its lock
 *   across a synchronous output report; on the worker that never holds up a game thread.
 *
 * ENVIRONMENT
 *   DD_DIRECTINPUT_LOG=0         no diagnostics (default: one line per load, attach and loss)
 *   DD_DIRECTINPUT_LOGVIA        auto (default) | stderr | ods: where diagnostics go
 *   DD_DIRECTINPUT_PATHMODE      auto (default) | wine | unix | z: which DOS path form to use
 */
#define WIN32_LEAN_AND_MEAN
#include <windows.h>

#include <stdarg.h>
#include <stdio.h>
#include <string.h>

#include "dd_directinput_ring.h"

#ifndef DDI_VERSION
#define DDI_VERSION "1.0"
#endif

#if defined(__arm64ec__) || defined(_M_ARM64EC)
#define DDI_ARCH "arm64ec"
#elif defined(__x86_64__)
#define DDI_ARCH "x86_64"
#elif defined(__i386__)
#define DDI_ARCH "i386"
#elif defined(__aarch64__)
#define DDI_ARCH "aarch64"
#else
#define DDI_ARCH "unknown"
#endif
#if defined(DDI_HYBRID) && DDI_HYBRID
#define DDI_BUILD DDI_ARCH " half of ARM64X"
#else
#define DDI_BUILD DDI_ARCH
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
} DDI_GAMEPAD;

typedef struct {
    DWORD dwPacketNumber;
    DDI_GAMEPAD Gamepad;
} DDI_STATE;

typedef struct {
    WORD wLeftMotorSpeed;
    WORD wRightMotorSpeed;
} DDI_VIBRATION;

typedef struct {
    BYTE Type;
    BYTE SubType;
    WORD Flags;
    DDI_GAMEPAD Gamepad;
    DDI_VIBRATION Vibration;
} DDI_CAPABILITIES;

typedef struct {
    DDI_CAPABILITIES Capabilities;
    WORD VendorId;
    WORD ProductId;
    WORD VersionNumber;
    WORD unk1;
    DWORD unk2;
} DDI_CAPABILITIES_EX;

typedef struct {
    BYTE BatteryType;
    BYTE BatteryLevel;
} DDI_BATTERY_INFORMATION;

typedef struct {
    WORD VirtualKey;
    WCHAR Unicode;
    WORD Flags;
    BYTE UserIndex;
    BYTE HidCode;
} DDI_KEYSTROKE;

_Static_assert(sizeof(DDI_GAMEPAD) == 12, "XINPUT_GAMEPAD");
_Static_assert(sizeof(DDI_STATE) == 16, "XINPUT_STATE");
_Static_assert(sizeof(DDI_VIBRATION) == 4, "XINPUT_VIBRATION");
_Static_assert(sizeof(DDI_CAPABILITIES) == 20, "XINPUT_CAPABILITIES");
_Static_assert(sizeof(DDI_CAPABILITIES_EX) == 32, "XINPUT_CAPABILITIES_EX");
_Static_assert(sizeof(DDI_BATTERY_INFORMATION) == 2, "XINPUT_BATTERY_INFORMATION");
_Static_assert(sizeof(DDI_KEYSTROKE) == 8, "XINPUT_KEYSTROKE");

#define DDI_SLOTS 4u
#define DDI_USER_ANY 0xffu
#define DDI_FLAG_GAMEPAD 0x1u
#define DDI_DEVTYPE_GAMEPAD 0x01
#define DDI_DEVSUBTYPE_GAMEPAD 0x01
#define DDI_BATTERY_DEVTYPE_GAMEPAD 0x00
#define DDI_BATTERY_DEVTYPE_HEADSET 0x01
#define DDI_BATTERY_TYPE_DISCONNECTED 0x00
#define DDI_BATTERY_TYPE_WIRED 0x01
#define DDI_BATTERY_LEVEL_EMPTY 0x00
#define DDI_BATTERY_LEVEL_FULL 0x03
#define DDI_KEYSTROKE_KEYDOWN 0x0001
#define DDI_KEYSTROKE_KEYUP 0x0002
#define DDI_TRIGGER_THRESHOLD 30
#define DDI_THUMB_KEY_THRESHOLD 20000
/* What XInputGetCapabilitiesEx reports: the Xbox 360 wired pad the evdev side presents too
 * (FAKE_EVDEV_IDENTITY=xbox360). */
#define DDI_VID 0x045e
#define DDI_PID 0x028e
#define DDI_PVER 0x0114

#define DDI_RECHECK_MS 1000u
#define DDI_SNAP_ATTEMPTS 64u
#define DDI_WINE_COPY L"dd-directinput-wine-xinput.dll"

enum { PATH_AUTO, PATH_WINE, PATH_UNIX, PATH_Z };

typedef struct ddi_slot {
    SRWLOCK lock;            /* held (exclusive) for every read: the view is never unmapped under a reader */
    uint32_t index;
    int configured;
    char *ring_path;         /* UTF-8 unix path */
    char *node_path;         /* UTF-8 unix path of FAKE_EVDEV_DIR/eventN, or NULL (no node check) */
    const uint8_t *view;     /* read-only MAP_SHARED view of the ring header, or NULL */
    ULONGLONG next_check;    /* earliest next open / node check (GetTickCount64), 0 = now */
    int node_present;
    int missing_logged, absent_logged;
    ddi_snap last;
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
} ddi_slot;

static ddi_slot g_slots[DDI_SLOTS];
static INIT_ONCE g_init = INIT_ONCE_STATIC_INIT;
static HMODULE g_module;
static volatile LONG g_enabled = 1;
static char g_dllname[64] = "xinput";
static int g_pathmode = PATH_AUTO;
static uint32_t g_mask;
typedef WCHAR *(CDECL *wine_dos_fn)(const char *);
static wine_dos_fn g_wine_dos;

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
    if (env_is(L"DD_DIRECTINPUT_LOG", L"0")) g_logvia = LOG_OFF;
    else if (env_is(L"DD_DIRECTINPUT_LOGVIA", L"stderr")) g_logvia = LOG_STDERR;
    else if (env_is(L"DD_DIRECTINPUT_LOGVIA", L"ods")) g_logvia = LOG_ODS;
    else if (g_wine_dbg_output) g_logvia = LOG_WINE;
    else g_logvia = LOG_STDERR;
    return TRUE;
}

static void ddi_log(const char *fmt, ...) {
    InitOnceExecuteOnce(&g_log_init, log_once, NULL, NULL);
    if (g_logvia == LOG_OFF) return;
    char buf[1400];
    int n = snprintf(buf, sizeof buf, "dd-directinput: ");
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
    ddi_log("%s %s (%s) loaded into %s (pid %lu) [log via %s]", DDI_VERSION, dll, DDI_BUILD, image,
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

DDI_DEFINE_PARSE_PATHS(ddi_parse_paths_w, WCHAR)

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
    for (uint32_t i = 0; i < DDI_SLOTS; i++) g_slots[i].index = i;
    if (env_is(L"DD_DIRECTINPUT_PATHMODE", L"wine")) g_pathmode = PATH_WINE;
    else if (env_is(L"DD_DIRECTINPUT_PATHMODE", L"unix")) g_pathmode = PATH_UNIX;
    else if (env_is(L"DD_DIRECTINPUT_PATHMODE", L"z")) g_pathmode = PATH_Z;
    HMODULE k32 = GetModuleHandleW(L"kernel32.dll");
    if (k32) g_wine_dos = (wine_dos_fn)(void (*)(void))GetProcAddress(k32, "wine_get_dos_file_name");
    WCHAR *paths = env_dup(L"FAKE_EVDEV_MEMFD_PATHS");
    if (paths) {
        ddi_parse_paths_w(paths, take_path, NULL, DDI_SLOTS);
        HeapFree(GetProcessHeap(), 0, paths);
    }
    WCHAR *dir = env_dup(L"FAKE_EVDEV_DIR");
    char *udir = dir ? utf8_dup(dir, (size_t)lstrlenW(dir)) : NULL;
    if (dir) HeapFree(GetProcessHeap(), 0, dir);
    for (uint32_t i = 0; udir && i < DDI_SLOTS; i++) {
        if (!g_slots[i].configured) continue;
        size_t n = strlen(udir) + 16;
        char *node = HeapAlloc(GetProcessHeap(), 0, n);
        if (!node) continue;
        snprintf(node, n, "%s/event%u", udir, (unsigned)i);
        g_slots[i].node_path = node;
    }
    static const char *const modes[] = {"auto", "wine", "unix", "z"};
    ddi_log("%s %s (%s) slots 0x%x from FAKE_EVDEV_MEMFD_PATHS, pad nodes %s, paths %s%s", DDI_VERSION, g_dllname,
            DDI_BUILD, (unsigned)g_mask, udir ? udir : "(no FAKE_EVDEV_DIR: not checked)", modes[g_pathmode],
            g_wine_dos ? "" : " (no wine_get_dos_file_name)");
    if (udir) HeapFree(GetProcessHeap(), 0, udir);
    return TRUE;
}

static void ddi_init(void) {
    InitOnceExecuteOnce(&g_init, init_once, NULL, NULL);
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
    if (!GetFileSizeEx(f, &size) || size.QuadPart < (LONGLONG)DDI_RING_HEADER_SIZE) {
        CloseHandle(f);
        return -1;
    }
    HANDLE m = CreateFileMappingW(f, NULL, PAGE_READONLY, 0, 0, NULL);
    CloseHandle(f);
    if (!m) return 0;
    const uint8_t *v = MapViewOfFile(m, FILE_MAP_READ, 0, 0, DDI_RING_HEADER_SIZE);
    CloseHandle(m); /* the view keeps the section alive */
    if (!v) return 0;
    if (!ddi_valid(v)) {
        UnmapViewOfFile(v);
        return -1;
    }
    *view = v;
    return 1;
}

static int slot_open(ddi_slot *s) {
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
            s->view = v;
            s->have_last = 0;
            s->missing_logged = 0;
            ddi_log("slot %u attached: %s", s->index, shown);
            HeapFree(GetProcessHeap(), 0, p);
            return 1;
        }
        HeapFree(GetProcessHeap(), 0, p);
        if (last < 0) break; /* there but not a ring: another path form names the same file */
    }
    if (!s->missing_logged) {
        ddi_log("slot %u: %s %s; not connected, retrying once a second", s->index, s->ring_path,
                last < 0 ? "is not a version-2 controller ring" : "cannot be opened yet");
        s->missing_logged = 1;
    }
    return 0;
}

static void slot_close(ddi_slot *s) {
    if (s->view) UnmapViewOfFile(s->view);
    s->view = NULL;
    s->have_last = 0;
}

/* Whether fakeinput shows a pad on this slot (its node file exists); no node path = yes. */
static int node_exists(const ddi_slot *s) {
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

/* Under s->lock. The current snapshot into *out; returns 1 if the slot is connected. */
static int slot_read(ddi_slot *s, ddi_snap *out) {
    if (!s->configured) return 0;
    ULONGLONG now = GetTickCount64();
    if (!s->next_check || now >= s->next_check) {
        s->next_check = now + DDI_RECHECK_MS;
        if (s->view && !ddi_valid(s->view)) {
            ddi_log("slot %u: its ring file no longer holds a controller ring, re-opening", s->index);
            slot_close(s);
        }
        if (!s->view) slot_open(s);
        int present = node_exists(s);
        if (present != s->node_present || !s->absent_logged) {
            if (!present) ddi_log("slot %u: no pad on this slot (%s missing)", s->index, s->node_path);
            else if (s->absent_logged) ddi_log("slot %u: pad present", s->index);
            s->absent_logged = 1;
        }
        s->node_present = present;
    }
    if (!s->view || !s->node_present) return 0;
    if (ddi_snapshot(s->view, out, DDI_SNAP_ATTEMPTS)) {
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
    ddi_init();
    ddi_slot *s = &g_slots[idx];
    ddi_snap snap;
    AcquireSRWLockExclusive(&s->lock);
    int c = slot_read(s, &snap);
    ReleaseSRWLockExclusive(&s->lock);
    return c;
}

/* ---------------------------------------------------------------------------------------------- */
/* rumble: Wine's own xinput on a worker thread */

typedef DWORD(WINAPI *fwd_set_fn)(DWORD, DDI_VIBRATION *);

static struct {
    INIT_ONCE once;
    SRWLOCK lock;
    HANDLE wake;              /* auto-reset */
    fwd_set_fn set_state;     /* Wine's XInputSetState, NULL = rumble off */
    WORD game_l[DDI_SLOTS], game_r[DDI_SLOTS];
    WORD sent_l[DDI_SLOTS], sent_r[DDI_SLOTS];
    int sent_valid[DDI_SLOTS];
    int set_logged[DDI_SLOTS];
    int logged_on[DDI_SLOTS];
    DWORD log_tick[DDI_SLOTS];
} g_rumble = {INIT_ONCE_STATIC_INIT, SRWLOCK_INIT, NULL, NULL, {0}, {0}, {0}, {0}, {0}, {0}, {0}, {0}};

/* 1 if the file at `path` is one of our own DLLs (it carries our marker). */
static int file_is_ours(const WCHAR *path) {
    HANDLE f = CreateFileW(path, GENERIC_READ, FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE, NULL, OPEN_EXISTING,
                           FILE_ATTRIBUTE_NORMAL, NULL);
    if (f == INVALID_HANDLE_VALUE) return 0;
    static const char marker[] = "dd-directinput: ";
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

static DWORD WINAPI rumble_worker(LPVOID param) {
    (void)param;
    for (;;) {
        WaitForSingleObject(g_rumble.wake, INFINITE);
        for (DWORD i = 0; i < DDI_SLOTS; i++) {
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
            DDI_VIBRATION v = {l, r};
            DWORD rc = g_rumble.set_state(i, &v);
            if (note) ddi_log("slot %u: motors %s (low %u, high %u) -> Wine's xinput returned %lu", (unsigned)i,
                              (l || r) ? "ON" : "off", (unsigned)l, (unsigned)r, (unsigned long)rc);
        }
    }
    return 0;
}

/* Never from DllMain: the first XInputSetState loads Wine's xinput copy and starts the worker. */
static BOOL CALLBACK rumble_once(PINIT_ONCE once, PVOID param, PVOID *ctx) {
    (void)once; (void)param; (void)ctx;
    HMODULE h = LoadLibraryExW(DDI_WINE_COPY, NULL, LOAD_LIBRARY_SEARCH_SYSTEM32);
    if (!h) {
        ddi_log("rumble off: %ls does not load from system32 (error %lu)", DDI_WINE_COPY, (unsigned long)GetLastError());
        return TRUE;
    }
    WCHAR path[MAX_PATH];
    char shown[MAX_PATH * 3] = "?";
    DWORD n = GetModuleFileNameW(h, path, MAX_PATH);
    if (n && n < MAX_PATH) WideCharToMultiByte(CP_UTF8, 0, path, -1, shown, (int)sizeof shown, NULL, NULL);
    shown[sizeof shown - 1] = 0;
    if (h == g_module || (n && n < MAX_PATH && file_is_ours(path))) {
        ddi_log("rumble off: %s is one of our own DLLs, not Wine's xinput", shown);
        FreeLibrary(h);
        return TRUE;
    }
    fwd_set_fn set = (fwd_set_fn)(void (*)(void))GetProcAddress(h, "XInputSetState");
    if (!set) {
        ddi_log("rumble off: %s has no XInputSetState", shown);
        FreeLibrary(h);
        return TRUE;
    }
    HANDLE wake = CreateEventW(NULL, FALSE, FALSE, NULL);
    HANDLE t = wake ? CreateThread(NULL, 0, rumble_worker, NULL, 0, NULL) : NULL;
    if (!t) {
        ddi_log("rumble off: no worker thread (error %lu)", (unsigned long)GetLastError());
        if (wake) CloseHandle(wake);
        FreeLibrary(h);
        return TRUE;
    }
    CloseHandle(t);
    g_rumble.wake = wake;
    __atomic_store_n(&g_rumble.set_state, set, __ATOMIC_RELEASE);
    ddi_log("rumble through Wine's xinput %s (%s, %s), on a worker thread", shown, g_dllname, DDI_BUILD);
    return TRUE;
}

static void rumble_wake(void) {
    InitOnceExecuteOnce(&g_rumble.once, rumble_once, NULL, NULL);
    if (__atomic_load_n(&g_rumble.set_state, __ATOMIC_ACQUIRE)) SetEvent(g_rumble.wake);
}

/* ---------------------------------------------------------------------------------------------- */
/* exports */

static DWORD get_state(DWORD idx, DDI_STATE *st, int guide) {
    if (idx >= DDI_SLOTS || !st) return ERROR_BAD_ARGUMENTS;
    ddi_init();
    ddi_slot *s = &g_slots[idx];
    ddi_snap snap;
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
        ddi_pad p;
        ddi_map(&snap, guide, &p);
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

DWORD WINAPI XInputGetState(DWORD dwUserIndex, DDI_STATE *pState) {
    return get_state(dwUserIndex, pState, 0);
}

DWORD WINAPI XInputGetStateEx(DWORD dwUserIndex, DDI_STATE *pState) {
    return get_state(dwUserIndex, pState, 1);
}

DWORD WINAPI XInputSetState(DWORD dwUserIndex, DDI_VIBRATION *pVibration) {
    if (dwUserIndex >= DDI_SLOTS || !pVibration) return ERROR_BAD_ARGUMENTS;
    int conn = connected(dwUserIndex);
    WORD l = conn ? pVibration->wLeftMotorSpeed : 0, r = conn ? pVibration->wRightMotorSpeed : 0;
    AcquireSRWLockExclusive(&g_rumble.lock);
    int changed = g_rumble.game_l[dwUserIndex] != l || g_rumble.game_r[dwUserIndex] != r;
    g_rumble.game_l[dwUserIndex] = l;
    g_rumble.game_r[dwUserIndex] = r;
    int first = !g_rumble.set_logged[dwUserIndex];
    g_rumble.set_logged[dwUserIndex] = 1;
    ReleaseSRWLockExclusive(&g_rumble.lock);
    if (first)
        ddi_log("slot %u: first XInputSetState in this process (%s, %s): low %u, high %u -> %s", (unsigned)dwUserIndex,
                g_dllname, DDI_BUILD, (unsigned)pVibration->wLeftMotorSpeed, (unsigned)pVibration->wRightMotorSpeed,
                conn ? "ERROR_SUCCESS" : "ERROR_DEVICE_NOT_CONNECTED (no pad on this slot)");
    if (changed || first) rumble_wake();
    return conn ? ERROR_SUCCESS : ERROR_DEVICE_NOT_CONNECTED;
}

void WINAPI XInputEnable(BOOL enable) {
    LONG was = __atomic_exchange_n(&g_enabled, enable ? 1 : 0, __ATOMIC_ACQ_REL);
    if (was != (enable ? 1 : 0) && __atomic_load_n(&g_rumble.set_state, __ATOMIC_ACQUIRE)) SetEvent(g_rumble.wake);
}

static void fill_caps(DDI_CAPABILITIES *c) {
    memset(c, 0, sizeof *c);
    c->Type = DDI_DEVTYPE_GAMEPAD;
    c->SubType = DDI_DEVSUBTYPE_GAMEPAD;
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

DWORD WINAPI XInputGetCapabilities(DWORD dwUserIndex, DWORD dwFlags, DDI_CAPABILITIES *pCapabilities) {
    if (dwUserIndex >= DDI_SLOTS || !pCapabilities || (dwFlags & ~DDI_FLAG_GAMEPAD)) return ERROR_BAD_ARGUMENTS;
    if (!connected(dwUserIndex)) return ERROR_DEVICE_NOT_CONNECTED;
    fill_caps(pCapabilities);
    return ERROR_SUCCESS;
}

DWORD WINAPI XInputGetCapabilitiesEx(DWORD dwReserved, DWORD dwUserIndex, DWORD dwFlags, DDI_CAPABILITIES_EX *pCapabilities) {
    if (dwReserved != 1 || dwUserIndex >= DDI_SLOTS || !pCapabilities || (dwFlags & ~DDI_FLAG_GAMEPAD))
        return ERROR_BAD_ARGUMENTS;
    if (!connected(dwUserIndex)) return ERROR_DEVICE_NOT_CONNECTED;
    memset(pCapabilities, 0, sizeof *pCapabilities);
    fill_caps(&pCapabilities->Capabilities);
    pCapabilities->VendorId = DDI_VID;
    pCapabilities->ProductId = DDI_PID;
    pCapabilities->VersionNumber = DDI_PVER;
    return ERROR_SUCCESS;
}

DWORD WINAPI XInputGetBatteryInformation(DWORD dwUserIndex, BYTE devType, DDI_BATTERY_INFORMATION *pInfo) {
    if (dwUserIndex >= DDI_SLOTS || !pInfo) return ERROR_BAD_ARGUMENTS;
    if (devType != DDI_BATTERY_DEVTYPE_GAMEPAD && devType != DDI_BATTERY_DEVTYPE_HEADSET) return ERROR_BAD_ARGUMENTS;
    if (!connected(dwUserIndex)) return ERROR_DEVICE_NOT_CONNECTED;
    if (devType == DDI_BATTERY_DEVTYPE_GAMEPAD) {
        pInfo->BatteryType = DDI_BATTERY_TYPE_WIRED;
        pInfo->BatteryLevel = DDI_BATTERY_LEVEL_FULL;
    } else {
        pInfo->BatteryType = DDI_BATTERY_TYPE_DISCONNECTED; /* no headset */
        pInfo->BatteryLevel = DDI_BATTERY_LEVEL_EMPTY;
    }
    return ERROR_SUCCESS;
}

DWORD WINAPI XInputGetDSoundAudioDeviceGuids(DWORD dwUserIndex, GUID *pRender, GUID *pCapture) {
    if (dwUserIndex >= DDI_SLOTS || !pRender || !pCapture) return ERROR_BAD_ARGUMENTS;
    if (!connected(dwUserIndex)) return ERROR_DEVICE_NOT_CONNECTED;
    memset(pRender, 0, sizeof *pRender); /* GUID_NULL: no headset */
    memset(pCapture, 0, sizeof *pCapture);
    return ERROR_SUCCESS;
}

DWORD WINAPI XInputGetAudioDeviceIds(DWORD dwUserIndex, LPWSTR pRenderDeviceId, UINT *pRenderCount,
                                     LPWSTR pCaptureDeviceId, UINT *pCaptureCount) {
    if (dwUserIndex >= DDI_SLOTS) return ERROR_BAD_ARGUMENTS;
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

static uint32_t key_mask(const ddi_pad *p) {
    uint32_t m = 0;
    if (p->buttons & DDI_XI_A) m |= 1u << 0;
    if (p->buttons & DDI_XI_B) m |= 1u << 1;
    if (p->buttons & DDI_XI_X) m |= 1u << 2;
    if (p->buttons & DDI_XI_Y) m |= 1u << 3;
    if (p->buttons & DDI_XI_RIGHT_SHOULDER) m |= 1u << 4;
    if (p->buttons & DDI_XI_LEFT_SHOULDER) m |= 1u << 5;
    if (p->lt > DDI_TRIGGER_THRESHOLD) m |= 1u << 6;
    if (p->rt > DDI_TRIGGER_THRESHOLD) m |= 1u << 7;
    if (p->buttons & DDI_XI_DPAD_UP) m |= 1u << 8;
    if (p->buttons & DDI_XI_DPAD_DOWN) m |= 1u << 9;
    if (p->buttons & DDI_XI_DPAD_LEFT) m |= 1u << 10;
    if (p->buttons & DDI_XI_DPAD_RIGHT) m |= 1u << 11;
    if (p->buttons & DDI_XI_START) m |= 1u << 12;
    if (p->buttons & DDI_XI_BACK) m |= 1u << 13;
    if (p->buttons & DDI_XI_LEFT_THUMB) m |= 1u << 14;
    if (p->buttons & DDI_XI_RIGHT_THUMB) m |= 1u << 15;
    return m;
}

/* VK_PAD_xTHUMB_UP, DOWN, RIGHT, LEFT, UPLEFT, UPRIGHT, DOWNRIGHT, DOWNLEFT = base + 0..7 */
static WORD thumb_key(int16_t x, int16_t y, WORD base) {
    int up = y > DDI_THUMB_KEY_THRESHOLD, down = y < -DDI_THUMB_KEY_THRESHOLD;
    int right = x > DDI_THUMB_KEY_THRESHOLD, left = x < -DDI_THUMB_KEY_THRESHOLD;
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

static void key_event(DDI_KEYSTROKE *k, WORD vk, int down, DWORD idx) {
    k->VirtualKey = vk;
    k->Unicode = 0;
    k->Flags = down ? DDI_KEYSTROKE_KEYDOWN : DDI_KEYSTROKE_KEYUP;
    k->UserIndex = (BYTE)idx;
    k->HidCode = 0;
}

static DWORD keystroke_one(DWORD idx, DDI_KEYSTROKE *k) {
    ddi_init();
    ddi_slot *s = &g_slots[idx];
    ddi_snap snap;
    DWORD ret = ERROR_EMPTY;
    AcquireSRWLockExclusive(&s->lock);
    if (!slot_read(s, &snap)) {
        s->ks_valid = 0;
        ReleaseSRWLockExclusive(&s->lock);
        return ERROR_DEVICE_NOT_CONNECTED;
    }
    ddi_pad p;
    ddi_map(&snap, 0, &p);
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

DWORD WINAPI XInputGetKeystroke(DWORD dwUserIndex, DWORD dwReserved, DDI_KEYSTROKE *pKeystroke) {
    (void)dwReserved;
    if (!pKeystroke) return ERROR_BAD_ARGUMENTS;
    if (dwUserIndex >= DDI_SLOTS && dwUserIndex != DDI_USER_ANY) return ERROR_BAD_ARGUMENTS;
    if (dwUserIndex == DDI_USER_ANY) {
        int any = 0;
        for (DWORD i = 0; i < DDI_SLOTS; i++) {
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
    if (dwUserIndex >= DDI_SLOTS) return ERROR_BAD_ARGUMENTS;
    if (dwFlag) return ERROR_NOT_SUPPORTED;
    ddi_init();
    ddi_slot *s = &g_slots[dwUserIndex];
    LONG gen = __atomic_load_n(&s->guide_cancel, __ATOMIC_ACQUIRE);
    for (;;) {
        ddi_snap snap;
        AcquireSRWLockExclusive(&s->lock);
        int c = slot_read(s, &snap);
        ReleaseSRWLockExclusive(&s->lock);
        if (!c) return ERROR_DEVICE_NOT_CONNECTED;
        if (snap.buttons & (1u << DDI_B_MODE)) return ERROR_SUCCESS;
        if (__atomic_load_n(&s->guide_cancel, __ATOMIC_ACQUIRE) != gen) return ERROR_SUCCESS;
        Sleep(8);
    }
}

/* Ordinal 102. */
DWORD WINAPI XInputCancelGuideButtonWait(DWORD dwUserIndex) {
    if (dwUserIndex >= DDI_SLOTS) return ERROR_BAD_ARGUMENTS;
    ddi_init();
    __atomic_add_fetch(&g_slots[dwUserIndex].guide_cancel, 1, __ATOMIC_ACQ_REL);
    return ERROR_SUCCESS;
}

/* Ordinal 103. The pad is the device's own (or the app's); there is nothing to power off. */
DWORD WINAPI XInputPowerOffController(DWORD dwUserIndex) {
    if (dwUserIndex >= DDI_SLOTS) return ERROR_BAD_ARGUMENTS;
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
