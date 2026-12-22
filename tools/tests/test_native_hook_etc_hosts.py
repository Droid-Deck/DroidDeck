import os
from pathlib import Path
import platform
import shutil
import socket
import struct
import subprocess
import tempfile
import threading
import unittest


NET_C = Path(__file__).resolve().parents[1] / "nativeguest/hook/net.c"

UNIT_HARNESS = r"""
#define _GNU_SOURCE
#define DDNATV_HOST_TEST 1
#include <arpa/inet.h>
#include <assert.h>
#include <net/if.h>
#include <netinet/in.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>

#include "tools/nativeguest/hook/net.c"

static int parse_text(const char *text, const char *wanted, int family,
                      ddnatv_host_addr_t *out, int max, char *canon, size_t cap) {
    int count = 0;
    if (canon && cap) canon[0] = '\0';
    const char *line = text;
    while (line && *line && count < max) {
        parse_hosts_line(line, wanted, family, out, &count, max, canon, cap);
        const char *nl = strchr(line, '\n');
        line = nl ? nl + 1 : NULL;
    }
    return count;
}

static void assert_ip(const ddnatv_host_addr_t *addr, int family, const char *expected) {
    assert(addr->family == family);
    char text[INET6_ADDRSTRLEN];
    assert(inet_ntop(family, addr->bytes, text, sizeof(text)) != NULL);
    assert(strcmp(text, expected) == 0);
}

static void test_hosts_parsing(void) {
    const char *hosts =
        "# leading comment\n"
        "  \t \n"
        "not-an-ip bad.invalid\n"
        "127.0.0.123\tCanonical.Invalid alias-one.invalid#inline comment\r\n"
        "127.0.0.123 duplicate.invalid alias-one.invalid\n"
        "::1 canonical.invalid. alias-two.invalid\n"
        "10.0.0.5 trailing-dot.invalid.\n"
        "127.0.0.1 localhost";

    ddnatv_host_addr_t out[DDNATV_HOSTS_MAX_ADDRS];
    char canon[128];

    int n = parse_text(hosts, "ALIAS-ONE.INVALID.", AF_UNSPEC, out, DDNATV_HOSTS_MAX_ADDRS, canon, sizeof(canon));
    assert(n == 1);
    assert_ip(&out[0], AF_INET, "127.0.0.123");
    assert(strcmp(canon, "Canonical.Invalid") == 0);

    n = parse_text(hosts, "canonical.invalid", AF_UNSPEC, out, DDNATV_HOSTS_MAX_ADDRS, canon, sizeof(canon));
    assert(n == 2);
    assert_ip(&out[0], AF_INET, "127.0.0.123");
    assert_ip(&out[1], AF_INET6, "::1");
    assert(strcmp(canon, "Canonical.Invalid") == 0);

    n = parse_text(hosts, "canonical.invalid", AF_INET6, out, DDNATV_HOSTS_MAX_ADDRS, canon, sizeof(canon));
    assert(n == 1);
    assert_ip(&out[0], AF_INET6, "::1");

    n = parse_text(hosts, "alias-one.invalid", AF_INET6, out, DDNATV_HOSTS_MAX_ADDRS, canon, sizeof(canon));
    assert(n == 0);
    assert(canon[0] == '\0');

    n = parse_text(hosts, "trailing-dot.invalid", AF_INET, out, DDNATV_HOSTS_MAX_ADDRS, canon, sizeof(canon));
    assert(n == 1);
    assert_ip(&out[0], AF_INET, "10.0.0.5");

    n = parse_text(hosts, "localhost", AF_INET, out, DDNATV_HOSTS_MAX_ADDRS, canon, sizeof(canon));
    assert(n == 1);
    assert_ip(&out[0], AF_INET, "127.0.0.1");

    // Inline comment must not match as an alias.
    n = parse_text(hosts, "inline", AF_UNSPEC, out, DDNATV_HOSTS_MAX_ADDRS, canon, sizeof(canon));
    assert(n == 0);

    // Invalid / empty queries never match.
    assert(parse_text(hosts, "", AF_UNSPEC, out, DDNATV_HOSTS_MAX_ADDRS, canon, sizeof(canon)) == 0);
    assert(parse_text(hosts, ".", AF_UNSPEC, out, DDNATV_HOSTS_MAX_ADDRS, canon, sizeof(canon)) == 0);
    assert(parse_text(hosts, "bad.invalid", AF_UNSPEC, out, DDNATV_HOSTS_MAX_ADDRS, canon, sizeof(canon)) == 0);

    // Very long line (> 4 KiB of aliases before the match).
    char *long_line = malloc(8192);
    assert(long_line != NULL);
    size_t pos = (size_t)snprintf(long_line, 8192, "127.0.0.77 long-canon.invalid");
    for (int i = 0; i < 300; i++) {
        pos += (size_t)snprintf(long_line + pos, 8192 - pos, " a%04d.invalid", i);
    }
    snprintf(long_line + pos, 8192 - pos, " tail-target.invalid\n");
    n = parse_text(long_line, "tail-target.invalid", AF_INET, out, DDNATV_HOSTS_MAX_ADDRS, canon, sizeof(canon));
    assert(n == 1);
    assert_ip(&out[0], AF_INET, "127.0.0.77");
    assert(strcmp(canon, "long-canon.invalid") == 0);
    free(long_line);
}

static void test_nsswitch_parsing(void) {
    ddnatv_hosts_nss_t nss;

    assert(parse_hosts_nss_spec("files dns", &nss) == 1);
    assert(nss.count == 2 && nss.order[0] == DDNATV_HOSTS_SRC_FILES && nss.order[1] == DDNATV_HOSTS_SRC_DNS);
    assert(nss.action[0][DDNATV_NSS_ST_SUCCESS] == DDNATV_NSS_ACT_RETURN);
    assert(nss.action[0][DDNATV_NSS_ST_NOTFOUND] == DDNATV_NSS_ACT_CONTINUE);
    assert(nss.action[0][DDNATV_NSS_ST_UNAVAIL] == DDNATV_NSS_ACT_CONTINUE);
    assert(nss.action[0][DDNATV_NSS_ST_TRYAGAIN] == DDNATV_NSS_ACT_CONTINUE);

    assert(parse_hosts_nss_spec("files [NOTFOUND=return] dns", &nss) == 1);
    assert(nss.count == 2 && nss.order[0] == DDNATV_HOSTS_SRC_FILES && nss.order[1] == DDNATV_HOSTS_SRC_DNS);
    assert(nss.action[0][DDNATV_NSS_ST_NOTFOUND] == DDNATV_NSS_ACT_RETURN);
    assert(nss.action[0][DDNATV_NSS_ST_UNAVAIL] == DDNATV_NSS_ACT_CONTINUE);
    assert(nss.action[1][DDNATV_NSS_ST_NOTFOUND] == DDNATV_NSS_ACT_CONTINUE);

    assert(parse_hosts_nss_spec("files [!UNAVAIL=return] dns", &nss) == 1);
    assert(nss.count == 2 && nss.order[0] == DDNATV_HOSTS_SRC_FILES && nss.order[1] == DDNATV_HOSTS_SRC_DNS);
    assert(nss.action[0][DDNATV_NSS_ST_SUCCESS] == DDNATV_NSS_ACT_RETURN);
    assert(nss.action[0][DDNATV_NSS_ST_NOTFOUND] == DDNATV_NSS_ACT_RETURN);
    assert(nss.action[0][DDNATV_NSS_ST_TRYAGAIN] == DDNATV_NSS_ACT_RETURN);
    assert(nss.action[0][DDNATV_NSS_ST_UNAVAIL] == DDNATV_NSS_ACT_CONTINUE);

    assert(parse_hosts_nss_spec("files [SUCCESS=continue UNAVAIL=return] dns", &nss) == 1);
    assert(nss.count == 2 && nss.action[0][DDNATV_NSS_ST_SUCCESS] == DDNATV_NSS_ACT_CONTINUE);
    assert(nss.action[0][DDNATV_NSS_ST_UNAVAIL] == DDNATV_NSS_ACT_RETURN);

    assert(parse_hosts_nss_spec("files [NOTFOUND=continue] files [NOTFOUND=return] dns", &nss) == 1);
    assert(nss.count == 2);
    assert(nss.order[0] == DDNATV_HOSTS_SRC_FILES && nss.action[0][DDNATV_NSS_ST_NOTFOUND] == DDNATV_NSS_ACT_RETURN);
    assert(nss.order[1] == DDNATV_HOSTS_SRC_DNS);

    assert(parse_hosts_nss_spec("files [SUCCESS=continue] files [SUCCESS=continue] dns", &nss) == 1);
    assert(nss.count == 2);
    assert(nss.order[0] == DDNATV_HOSTS_SRC_FILES && nss.action[0][DDNATV_NSS_ST_SUCCESS] == DDNATV_NSS_ACT_CONTINUE);
    assert(nss.order[1] == DDNATV_HOSTS_SRC_DNS);

    assert(parse_hosts_nss_spec(
        "files files files files files files files files files files "
        "files files files files files files files", &nss) == 1);
    assert(nss.count == 1 && nss.order[0] == DDNATV_HOSTS_SRC_FILES);

    // Malformed rules are rejected without modifying the caller's configuration.
    assert(parse_hosts_nss_spec("files dns", &nss) == 1);
    assert(parse_hosts_nss_spec("files [NOTFOUND=return", &nss) == 0);
    assert(nss.count == 2 && nss.order[0] == DDNATV_HOSTS_SRC_FILES && nss.order[1] == DDNATV_HOSTS_SRC_DNS);
    assert(parse_hosts_nss_spec("files [NOTFOUND=bogus] dns", &nss) == 0);
    assert(parse_hosts_nss_spec("[NOTFOUND=return] files", &nss) == 0);
    assert(parse_nsswitch_hosts("hosts: files [NOTFOUND=return\n", &nss) == 0);
    assert(nss.count == 2 && nss.order[0] == DDNATV_HOSTS_SRC_FILES && nss.order[1] == DDNATV_HOSTS_SRC_DNS);

    assert(parse_hosts_nss_spec("files", &nss) == 1);
    assert(nss.count == 1 && nss.order[0] == DDNATV_HOSTS_SRC_FILES);

    assert(parse_hosts_nss_spec("dns", &nss) == 1);
    assert(nss.count == 1 && nss.order[0] == DDNATV_HOSTS_SRC_DNS);

    assert(parse_hosts_nss_spec("dns files", &nss) == 1);
    assert(nss.count == 2 && nss.order[0] == DDNATV_HOSTS_SRC_DNS && nss.order[1] == DDNATV_HOSTS_SRC_FILES);

    assert(parse_hosts_nss_spec("resolve [!UNAVAIL=return] files myhostname dns", &nss) == 1);
    assert(nss.count == 2 && nss.order[0] == DDNATV_HOSTS_SRC_FILES && nss.order[1] == DDNATV_HOSTS_SRC_DNS);
    assert(nss.action[0][DDNATV_NSS_ST_NOTFOUND] == DDNATV_NSS_ACT_CONTINUE);

    assert(parse_hosts_nss_spec("files mdns4_minimal [NOTFOUND=return] droiddeck_android", &nss) == 1);
    assert(nss.count == 2 && nss.order[0] == DDNATV_HOSTS_SRC_FILES && nss.order[1] == DDNATV_HOSTS_SRC_DNS);
    assert(nss.action[0][DDNATV_NSS_ST_NOTFOUND] == DDNATV_NSS_ACT_CONTINUE);

    assert(parse_hosts_nss_spec("unknown_only", &nss) == 1);
    assert(nss.count == 0);

    assert(parse_hosts_nss_spec("", &nss) == 1);
    assert(nss.count == 0);

    assert(parse_nsswitch_hosts("passwd: files\n# hosts: dns\nhosts : files # comment\n", &nss) == 1);
    assert(nss.count == 1 && nss.order[0] == DDNATV_HOSTS_SRC_FILES);

    assert(parse_nsswitch_hosts("passwd: files\ngroup: files\n", &nss) == 0);
}

int main(void) {
    (void)parse_nameservers;
    (void)set_chosen_port_fd;
    (void)is_chosen_port_fd;
    test_hosts_parsing();
    test_nsswitch_parsing();
    puts("ok");
    return 0;
}
"""

HOOK_SHIM = r"""
#define _GNU_SOURCE
#include <arpa/inet.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <net/if.h>
#include <netdb.h>
#include <netinet/in.h>
#include <pthread.h>
#include <resolv.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

static char g_ddnatv_root[PATH_MAX];
static void init_ddnatv_hook(void) {
    if (!g_ddnatv_root[0]) {
        const char *r = getenv("DDNATV_ROOT");
        if (r && r[0]) snprintf(g_ddnatv_root, sizeof(g_ddnatv_root), "%s", r);
    }
}
static const char *rewrite_path(const char *path, char *buf, size_t sz) {
    init_ddnatv_hook();
    if (!path || !g_ddnatv_root[0] || path[0] != '/') return path;
    snprintf(buf, sz, "%s%s", g_ddnatv_root, path);
    return buf;
}
static const char *rewrite_path_follow(const char *path, char *buf, size_t sz) {
    return rewrite_path(path, buf, sz);
}
static uint64_t kept_close_begin(void) { return 0; }
static void kept_close_end(uint64_t t) { (void)t; }
static int kept_any(void) { return 0; }
static int is_kept_fd(int fd) { (void)fd; return 0; }
static void forget_proc_root_fd(int fd) { (void)fd; }
static void copy_proc_root_fd(int a, int b) { (void)a; (void)b; }
static int ddh_parent_pidfd_lock(int fd) { (void)fd; return 0; }
static int ddh_parent_pidfd_moves(int fd) { (void)fd; return -1; }
static void ddh_parent_pidfd_settle(int a, int b) { (void)a; (void)b; }
static void ddh_parent_pidfd_unlock(int a) { (void)a; }

#include "tools/nativeguest/hook/net.c"
"""

PROBE = r"""
#define _GNU_SOURCE
#include <arpa/inet.h>
#include <dlfcn.h>
#include <netdb.h>
#include <nss.h>
#include <stdio.h>
#include <string.h>

static const char *gai_code(int rc) {
    if (rc == EAI_AGAIN) return "again";
    if (rc == EAI_NONAME) return "noname";
    if (rc == EAI_NODATA) return "nodata";
    if (rc == EAI_ADDRFAMILY) return "family";
    return gai_strerror(rc);
}

int main(int argc, char **argv) {
    if (argc < 3) return 1;
    const char *mode = argv[1];
    const char *node = argv[2];
    if (argc == 4) {
        if (__nss_configure_lookup("hosts", argv[3]) != 0) {
            puts("nss-fail");
            return 0;
        }
    }

    if (!strcmp(mode, "legacy4") || !strcmp(mode, "legacy6")) {
        int af = !strcmp(mode, "legacy6") ? AF_INET6 : AF_INET;
        struct hostent *he = gethostbyname2(node, af);
        if (!he) {
            printf("miss %d\n", h_errno);
            return 0;
        }
        for (char **ip = he->h_addr_list; *ip; ip++) {
            char text[INET6_ADDRSTRLEN];
            printf("%s %s\n", inet_ntop(he->h_addrtype, *ip, text, sizeof(text)), he->h_name);
        }
        return 0;
    }

    if (!strcmp(mode, "nss4")) {
        typedef enum nss_status (*fn_t)(const char *, struct gaih_addrtuple **,
                                        char *, size_t, int *, int *, int32_t *);
        fn_t fn = (fn_t)dlsym(RTLD_DEFAULT, "_nss_droiddeck_android_gethostbyname4_r");
        if (!fn) { puts("missing-sym"); return 0; }
        struct gaih_addrtuple *out = NULL;
        char buf[4096];
        int err = 0, herr = 0;
        int32_t ttl = 0;
        enum nss_status st = fn(node, &out, buf, sizeof(buf), &err, &herr, &ttl);
        if (st != NSS_STATUS_SUCCESS) {
            printf("nss %d %d\n", (int)st, herr);
            return 0;
        }
        for (struct gaih_addrtuple *p = out; p; p = p->next) {
            char text[INET6_ADDRSTRLEN];
            printf("%s %s\n", inet_ntop(p->family, p->addr, text, sizeof(text)), p->name ? p->name : "-");
        }
        return 0;
    }

    if (!strcmp(mode, "nss2")) {
        typedef enum nss_status (*fn_t)(const char *, int, struct hostent *, char *, size_t, int *, int *);
        fn_t fn = (fn_t)dlsym(RTLD_DEFAULT, "_nss_droiddeck_android_gethostbyname2_r");
        if (!fn) { puts("missing-sym"); return 0; }
        struct hostent he;
        char buf[4096];
        int err = 0, herr = 0;
        enum nss_status st = fn(node, AF_INET, &he, buf, sizeof(buf), &err, &herr);
        if (st != NSS_STATUS_SUCCESS) {
            printf("nss %d %d\n", (int)st, herr);
            return 0;
        }
        for (char **ip = he.h_addr_list; *ip; ip++) {
            char text[INET6_ADDRSTRLEN];
            printf("%s %s\n", inet_ntop(he.h_addrtype, *ip, text, sizeof(text)), he.h_name ? he.h_name : "-");
        }
        return 0;
    }

    struct addrinfo hints = {0}, *list = NULL;
    hints.ai_socktype = SOCK_STREAM;
    if (!strcmp(mode, "v4")) hints.ai_family = AF_INET;
    else if (!strcmp(mode, "v6")) hints.ai_family = AF_INET6;
    else if (!strcmp(mode, "v4mapped")) { hints.ai_family = AF_INET6; hints.ai_flags = AI_V4MAPPED; }
    else if (!strcmp(mode, "v4mapped_canon")) { hints.ai_family = AF_INET6; hints.ai_flags = AI_V4MAPPED | AI_CANONNAME; }
    else if (!strcmp(mode, "v4mapped_all_canon")) { hints.ai_family = AF_INET6; hints.ai_flags = AI_V4MAPPED | AI_ALL | AI_CANONNAME; }
    else if (!strcmp(mode, "canon")) hints.ai_flags = AI_CANONNAME;

    int rc = getaddrinfo(node, NULL, &hints, &list);
    if (rc != 0) {
        puts(gai_code(rc));
        return 0;
    }
    for (struct addrinfo *a = list; a; a = a->ai_next) {
        char text[INET6_ADDRSTRLEN];
        const void *ip = a->ai_family == AF_INET ?
            (const void *)&((struct sockaddr_in *)a->ai_addr)->sin_addr :
            (const void *)&((struct sockaddr_in6 *)a->ai_addr)->sin6_addr;
        printf("%s %s\n", inet_ntop(a->ai_family, ip, text, sizeof(text)),
               a->ai_canonname ? a->ai_canonname : "-");
    }
    freeaddrinfo(list);
    return 0;
}
"""


def address_reply(*addresses):
    if not addresses:
        return struct.pack("<6i", 2, 0, 0, 0, 0, 1)
    families = bytes(10 if ":" in ip else 2 for ip in addresses)
    packed = b"".join(socket.inet_pton(socket.AF_INET6 if ":" in ip else socket.AF_INET, ip)
                      for ip in addresses)
    return struct.pack("<6i", 2, 1, len(addresses), len(packed), 0, 0) + packed + families


class MockDnsServer:
    def __init__(self, socket_path: Path, records: dict[str, tuple[str, ...]]):
        self.socket_path = socket_path
        self.records = records
        self.requests: list[str] = []
        self.errors: list[Exception] = []
        self._stop = threading.Event()
        self._server: socket.socket | None = None
        self._thread: threading.Thread | None = None

    def __enter__(self):
        self.socket_path.parent.mkdir(parents=True, exist_ok=True)
        self.socket_path.unlink(missing_ok=True)
        self._server = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        self._server.bind(str(self.socket_path))
        self._server.listen()
        self._server.settimeout(0.1)
        self._thread = threading.Thread(target=self._serve, daemon=True)
        self._thread.start()
        return self

    def _serve(self):
        assert self._server is not None
        while not self._stop.is_set():
            try:
                conn, _ = self._server.accept()
            except socket.timeout:
                continue
            except OSError:
                break
            try:
                with conn, conn.makefile("rb") as req:
                    conn.settimeout(3)
                    hdr = req.read(12)
                    if len(hdr) < 12:
                        continue
                    version, kind, size = struct.unpack("<3i", hdr)
                    if version != 2 or kind != 14:
                        continue
                    name = req.read(size).rstrip(b"\0").decode()
                    self.requests.append(name)
                    conn.sendall(address_reply(*self.records.get(name, ())))
            except Exception as exc:
                self.errors.append(exc)

    def __exit__(self, *args):
        self._stop.set()
        if self._server:
            self._server.close()
        if self._thread:
            self._thread.join(timeout=3)
        self.socket_path.unlink(missing_ok=True)


def _supported_warning_suppressions(compiler: str, names: tuple[str, ...]) -> list[str]:
    flags: list[str] = []
    for name in names:
        probe = subprocess.run(
            [compiler, "-x", "c", "-fsyntax-only", "-Werror", f"-W{name}", "-"],
            input="",
            text=True,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )
        if probe.returncode == 0:
            flags.append(f"-Wno-{name}")
    return flags


CC = os.environ.get("CC") or "cc"


@unittest.skipUnless(platform.system() == "Linux" and platform.libc_ver()[0] == "glibc" and shutil.which(CC),
                     "requires Linux glibc and a C compiler")
class NativeHookEtcHostsTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.repo_root = NET_C.parents[3]
        cls.work = tempfile.TemporaryDirectory(prefix="dd-hosts-", dir="/tmp")
        cls.addClassCleanup(cls.work.cleanup)
        base = Path(cls.work.name)
        cc = CC

        cls.unit_bin = base / "unit"
        unit_src = base / "unit.c"
        unit_src.write_text(UNIT_HARNESS)
        subprocess.run([
            cc, "-std=gnu11", "-Wall", "-Wextra", "-Werror",
            "-I", str(cls.repo_root), str(unit_src), "-o", str(cls.unit_bin),
        ], check=True)

        cls.hook_so = base / "net-hook.so"
        shim_src = base / "shim.c"
        shim_src.write_text(HOOK_SHIM)
        shim_warnings = _supported_warning_suppressions(
            cc,
            ("nonnull-compare", "format-truncation", "stringop-truncation", "unused-function"),
        )
        subprocess.run([
            cc, "-std=gnu11", "-shared", "-fPIC", "-O2", "-fno-delete-null-pointer-checks",
            "-Wall", "-Wextra", "-Werror", *shim_warnings,
            "-I", str(cls.repo_root), str(shim_src), "-o", str(cls.hook_so), "-ldl",
        ], check=True)

        cls.probe_bin = base / "probe"
        probe_src = base / "probe.c"
        probe_src.write_text(PROBE)
        subprocess.run([
            cc, "-std=gnu11", "-O2", "-Wall", "-Wextra", "-Werror",
            str(probe_src), "-o", str(cls.probe_bin), "-ldl",
        ], check=True)

    def make_root(self, hosts_text: str | None = None, nsswitch_text: str | None = None) -> Path:
        td = tempfile.TemporaryDirectory(prefix="root-", dir=self.work.name)
        self.addCleanup(td.cleanup)
        root = Path(td.name)
        (root / "etc").mkdir(parents=True)
        if hosts_text is not None:
            (root / "etc/hosts").write_text(hosts_text)
        if nsswitch_text is not None:
            (root / "etc/nsswitch.conf").write_text(nsswitch_text)
        return root

    def run_hooked(self, root: Path, argv: list[str], check: bool = True) -> subprocess.CompletedProcess:
        env = {k: v for k, v in os.environ.items() if k not in ("LD_PRELOAD", "DDNATV_ROOT")}
        env["DDNATV_ROOT"] = str(root)
        env["LD_PRELOAD"] = str(self.hook_so)
        return subprocess.run(argv, env=env, text=True, capture_output=True, check=check, timeout=8)

    def test_pure_hosts_and_nsswitch_parsers(self):
        out = subprocess.run([str(self.unit_bin)], check=True, text=True, capture_output=True, timeout=8)
        self.assertEqual("ok", out.stdout.strip())

    def test_custom_etc_hosts_and_family_fallback(self):
        root = self.make_root(
            hosts_text=(
                "127.0.0.123 droiddeck-hosts-test.invalid\n"
                "127.0.0.124 dual.test.invalid dual-alias.test.invalid\n"
            ),
            nsswitch_text="hosts: files dns\n",
        )
        # Works even without the name-service socket present.
        res = self.run_hooked(root, [str(self.probe_bin), "canon", "dual-alias.test.invalid"])
        self.assertEqual(["127.0.0.124 dual.test.invalid"], res.stdout.splitlines())
        res = self.run_hooked(root, [str(self.probe_bin), "legacy4", "dual-alias.test.invalid"])
        self.assertEqual(["127.0.0.124 dual.test.invalid"], res.stdout.splitlines())
        res = self.run_hooked(root, [str(self.probe_bin), "v4mapped", "dual.test.invalid"])
        self.assertEqual(["::ffff:127.0.0.124 -"], res.stdout.splitlines())

        records = {
            "dual.test.invalid": ("192.0.2.99", "2001:db8::53"),
            "dns-only.test.invalid": ("192.0.2.55",),
        }
        with MockDnsServer(root / "run/nscd/socket", records) as dns:
            # Unspecified / IPv4 hit in /etc/hosts does not touch DNS.
            res = self.run_hooked(root, [str(self.probe_bin), "v4", "droiddeck-hosts-test.invalid"])
            self.assertEqual(["127.0.0.123 -"], res.stdout.splitlines())
            self.assertEqual([], dns.requests)

            # IPv6 query when /etc/hosts only has IPv4 falls back to DNS.
            res = self.run_hooked(root, [str(self.probe_bin), "v6", "dual.test.invalid"])
            self.assertEqual(["2001:db8::53 -"], res.stdout.splitlines())
            self.assertEqual(["dual.test.invalid"], dns.requests)

            # Explicit -s files (via __nss_configure_lookup) suppresses DNS on family or name miss.
            dns.requests.clear()
            res = self.run_hooked(root, [str(self.probe_bin), "v6", "dual.test.invalid", "files"])
            self.assertEqual(["noname"], res.stdout.splitlines())
            res = self.run_hooked(root, [str(self.probe_bin), "v4", "dns-only.test.invalid", "files"])
            self.assertEqual(["noname"], res.stdout.splitlines())
            res = self.run_hooked(root, [str(self.probe_bin), "legacy4", "dns-only.test.invalid", "files"])
            self.assertEqual(["miss 1"], res.stdout.splitlines())
            self.assertEqual([], dns.requests)

            # Explicit -s dns skips /etc/hosts and queries DNS.
            res = self.run_hooked(root, [str(self.probe_bin), "v4", "dual.test.invalid", "dns"])
            self.assertEqual(["192.0.2.99 -"], res.stdout.splitlines())
            self.assertEqual(["dual.test.invalid"], dns.requests)
            self.assertEqual([], dns.errors)

    def test_nsswitch_order_and_browser_nss_entry(self):
        root = self.make_root(
            hosts_text="127.0.0.88 local.test.invalid local-alias.test.invalid\n",
            nsswitch_text="hosts: files\n",
        )
        records = {"dns-only.test.invalid": ("192.0.2.55",)}
        with MockDnsServer(root / "run/nscd/socket", records) as dns:
            res = self.run_hooked(root, [str(self.probe_bin), "v4", "dns-only.test.invalid"])
            self.assertEqual(["noname"], res.stdout.splitlines())
            self.assertEqual([], dns.requests)

            # _nss_droiddeck_android_gethostbyname4_r honors /etc/hosts and canonical names.
            res = self.run_hooked(root, [str(self.probe_bin), "nss4", "local-alias.test.invalid"])
            self.assertEqual(["127.0.0.88 local.test.invalid"], res.stdout.splitlines())
            self.assertEqual([], dns.requests)

        # dns before files: DNS wins when present, /etc/hosts acts as fallback.
        root_df = self.make_root(
            hosts_text=(
                "127.0.0.10 both.test.invalid\n"
                "127.0.0.11 hosts-only.test.invalid\n"
            ),
            nsswitch_text="hosts: dns files\n",
        )
        with MockDnsServer(root_df / "run/nscd/socket", {"both.test.invalid": ("192.0.2.10",)}) as dns:
            res = self.run_hooked(root_df, [str(self.probe_bin), "v4", "both.test.invalid"])
            self.assertEqual(["192.0.2.10 -"], res.stdout.splitlines())
            res = self.run_hooked(root_df, [str(self.probe_bin), "v4", "hosts-only.test.invalid"])
            self.assertEqual(["127.0.0.11 -"], res.stdout.splitlines())
            self.assertEqual(["both.test.invalid", "hosts-only.test.invalid"], dns.requests)
            self.assertEqual([], dns.errors)

    @unittest.skipUnless(shutil.which("getent"), "requires getent")
    def test_real_getent_commands(self):
        root = self.make_root(
            hosts_text=(
                "127.0.0.121 localhost\n"
                "127.0.0.123 droiddeck-hosts-test.invalid\n"
            ),
            nsswitch_text="hosts: files dns\n",
        )
        # Repro from #3463 with no name-service socket running.
        res = self.run_hooked(root, ["getent", "hosts", "droiddeck-hosts-test.invalid"])
        self.assertEqual("127.0.0.123", res.stdout.split()[0])
        res = self.run_hooked(root, ["getent", "-s", "files", "hosts", "droiddeck-hosts-test.invalid"])
        self.assertEqual("127.0.0.123", res.stdout.split()[0])

        records = {
            "dns-only.test.invalid": ("192.0.2.55",),
            "droiddeck-hosts-test.invalid": ("192.0.2.99",),
        }
        with MockDnsServer(root / "run/nscd/socket", records) as dns:
            # -s files returns guest /etc/hosts without touching DNS or outer /etc/hosts.
            res = self.run_hooked(root, ["getent", "-s", "files", "hosts", "localhost"])
            self.assertEqual(["127.0.0.121", "localhost"], res.stdout.split())
            res = self.run_hooked(root, ["getent", "-s", "files", "hosts", "droiddeck-hosts-test.invalid"])
            self.assertEqual(["127.0.0.123", "droiddeck-hosts-test.invalid"], res.stdout.split())
            res = self.run_hooked(root, ["getent", "-s", "hosts:files", "ahosts", "droiddeck-hosts-test.invalid"])
            self.assertTrue(all(line.startswith("127.0.0.123 ") for line in res.stdout.splitlines()))
            self.assertEqual([], dns.requests)

            # -s files on a DNS-only name must miss with 0 DNS queries.
            for args in (
                ["getent", "-s", "files", "hosts", "dns-only.test.invalid"],
                ["getent", "-s", "files", "ahosts", "dns-only.test.invalid"],
                ["getent", "-s", "hosts:files", "hosts", "dns-only.test.invalid"],
            ):
                miss = self.run_hooked(root, args, check=False)
                self.assertEqual(2, miss.returncode, args)
                self.assertEqual("", miss.stdout, args)
            self.assertEqual([], dns.requests)

            # Normal getent falls back to DNS for names absent from /etc/hosts.
            res = self.run_hooked(root, ["getent", "hosts", "dns-only.test.invalid"])
            self.assertEqual(["192.0.2.55", "dns-only.test.invalid"], res.stdout.split())
            self.assertIn("dns-only.test.invalid", dns.requests)

            # Explicit -s dns skips /etc/hosts.
            dns.requests.clear()
            res = self.run_hooked(root, ["getent", "-s", "dns", "hosts", "droiddeck-hosts-test.invalid"])
            self.assertEqual(["192.0.2.99", "droiddeck-hosts-test.invalid"], res.stdout.split())
            self.assertIn("droiddeck-hosts-test.invalid", dns.requests)
            self.assertEqual([], dns.errors)

    def test_nsswitch_actions_and_v4mapped_precedence(self):
        # files [NOTFOUND=return] dns must stop after a hosts miss without querying DNS.
        root_nf = self.make_root(
            hosts_text="127.0.0.10 present.test.invalid\n",
            nsswitch_text="hosts: files [NOTFOUND=return] dns\n",
        )
        with MockDnsServer(root_nf / "run/nscd/socket", {"dns-only.test.invalid": ("192.0.2.55",)}) as dns:
            res = self.run_hooked(root_nf, [str(self.probe_bin), "v4", "dns-only.test.invalid"])
            self.assertEqual(["noname"], res.stdout.splitlines())
            self.assertEqual([], dns.requests)
            self.assertEqual([], dns.errors)

        # files [!UNAVAIL=return] dns stops when /etc/hosts exists and misses, but falls back when missing.
        root_unavail = self.make_root(
            hosts_text=None,
            nsswitch_text="hosts: files [!UNAVAIL=return] dns\n",
        )
        with MockDnsServer(root_unavail / "run/nscd/socket", {"dns-only.test.invalid": ("192.0.2.55",)}) as dns:
            res = self.run_hooked(root_unavail, [str(self.probe_bin), "v4", "dns-only.test.invalid"])
            self.assertEqual(["192.0.2.55 -"], res.stdout.splitlines())
            self.assertEqual(["dns-only.test.invalid"], dns.requests)
            self.assertEqual([], dns.errors)

        # AI_V4MAPPED selects IPv6 + its canonical name first, and checks DNS AAAA before mapped IPv4.
        root_v6 = self.make_root(
            hosts_text=(
                "192.0.2.1 canon4.test.invalid mixed.test.invalid\n"
                "2001:db8::1 canon6.test.invalid mixed.test.invalid\n"
                "192.0.2.2 v4host.test.invalid v4only.test.invalid\n"
                "192.0.2.3 v4fallback.test.invalid v4fallback-alias.test.invalid\n"
            ),
            nsswitch_text="hosts: files dns\n",
        )
        records = {
            "v4only.test.invalid": ("192.0.2.99", "2001:db8::53"),
            "v4fallback-alias.test.invalid": ("192.0.2.88",),
        }
        with MockDnsServer(root_v6 / "run/nscd/socket", records) as dns:
            # IPv4 line appears first in /etc/hosts, but AF_INET6|AI_V4MAPPED|AI_CANONNAME drops IPv4 -> canon6.
            res = self.run_hooked(root_v6, [str(self.probe_bin), "v4mapped_canon", "mixed.test.invalid"])
            self.assertEqual(["2001:db8::1 canon6.test.invalid"], res.stdout.splitlines())
            self.assertEqual([], dns.requests)

            # With AI_ALL, both IPv6 and mapped IPv4 are returned, with IPv6's canonical name first.
            res = self.run_hooked(root_v6, [str(self.probe_bin), "v4mapped_all_canon", "mixed.test.invalid"])
            self.assertEqual(
                ["2001:db8::1 canon6.test.invalid", "::ffff:192.0.2.1 -"],
                res.stdout.splitlines(),
            )
            self.assertEqual([], dns.requests)

            # /etc/hosts has only IPv4, DNS has AAAA: AF_INET6|AI_V4MAPPED returns DNS AAAA, not mapped IPv4.
            res = self.run_hooked(root_v6, [str(self.probe_bin), "v4mapped", "v4only.test.invalid"])
            self.assertEqual(["2001:db8::53 -"], res.stdout.splitlines())
            self.assertEqual(["v4only.test.invalid"], dns.requests)

            # When DNS also has no AAAA, fall back to mapped IPv4 from /etc/hosts with its canonical name.
            dns.requests.clear()
            res = self.run_hooked(root_v6, [str(self.probe_bin), "v4mapped_canon", "v4fallback-alias.test.invalid"])
            self.assertEqual(["::ffff:192.0.2.3 v4fallback.test.invalid"], res.stdout.splitlines())
            self.assertEqual(["v4fallback-alias.test.invalid"], dns.requests)
            self.assertEqual([], dns.errors)

    def test_nsswitch_malformed_repeated_errors_and_status(self):
        # Malformed hosts: rule keeps the default files dns order rather than dropping DNS.
        root_bad = self.make_root(
            hosts_text="127.0.0.10 present.test.invalid\n",
            nsswitch_text="hosts: files [NOTFOUND=return\n",
        )
        with MockDnsServer(root_bad / "run/nscd/socket", {"dns-only.test.invalid": ("192.0.2.55",)}) as dns:
            res = self.run_hooked(root_bad, [str(self.probe_bin), "v4", "dns-only.test.invalid"])
            self.assertEqual(["192.0.2.55 -"], res.stdout.splitlines())
            self.assertEqual(["dns-only.test.invalid"], dns.requests)
            self.assertEqual([], dns.errors)

        # Repeated files occurrences keep distinct actions so the second stops before DNS.
        root_rep = self.make_root(
            hosts_text="127.0.0.10 present.test.invalid\n",
            nsswitch_text="hosts: files [NOTFOUND=continue] files [NOTFOUND=return] dns\n",
        )
        with MockDnsServer(root_rep / "run/nscd/socket", {"dns-only.test.invalid": ("192.0.2.55",)}) as dns:
            res = self.run_hooked(root_rep, [str(self.probe_bin), "v4", "dns-only.test.invalid"])
            self.assertEqual(["noname"], res.stdout.splitlines())
            self.assertEqual([], dns.requests)
            self.assertEqual([], dns.errors)

        # Unreadable /etc/hosts (directory -> getline EISDIR) is UNAVAIL, so [!UNAVAIL=return] falls through.
        root_dir = self.make_root(
            hosts_text=None,
            nsswitch_text="hosts: files [!UNAVAIL=return] dns\n",
        )
        (root_dir / "etc/hosts").mkdir()
        with MockDnsServer(root_dir / "run/nscd/socket", {"dns-only.test.invalid": ("192.0.2.55",)}) as dns:
            res = self.run_hooked(root_dir, [str(self.probe_bin), "v4", "dns-only.test.invalid"])
            self.assertEqual(["192.0.2.55 -"], res.stdout.splitlines())
            self.assertEqual(["dns-only.test.invalid"], dns.requests)
            self.assertEqual([], dns.errors)

        # Terminal UNAVAIL is preserved for both NSS entry points (NSS_STATUS_UNAVAIL == -1).
        root_term_unavail = self.make_root(
            hosts_text=None,
            nsswitch_text="hosts: files [UNAVAIL=return] dns\n",
        )
        with MockDnsServer(root_term_unavail / "run/nscd/socket", {"dns-only.test.invalid": ("192.0.2.55",)}) as dns:
            res4 = self.run_hooked(root_term_unavail, [str(self.probe_bin), "nss4", "dns-only.test.invalid"])
            self.assertEqual(["nss -1 3"], res4.stdout.splitlines())
            res2 = self.run_hooked(root_term_unavail, [str(self.probe_bin), "nss2", "dns-only.test.invalid"])
            self.assertEqual(["nss -1 3"], res2.stdout.splitlines())
            self.assertEqual([], dns.requests)
            self.assertEqual([], dns.errors)

        # Clean files-only miss still returns NSS_STATUS_NOTFOUND (0) and HOST_NOT_FOUND (1).
        root_clean_miss = self.make_root(
            hosts_text="127.0.0.10 present.test.invalid\n",
            nsswitch_text="hosts: files\n",
        )
        res4 = self.run_hooked(root_clean_miss, [str(self.probe_bin), "nss4", "absent.test.invalid"])
        self.assertEqual(["nss 0 1"], res4.stdout.splitlines())
        res2 = self.run_hooked(root_clean_miss, [str(self.probe_bin), "nss2", "absent.test.invalid"])
        self.assertEqual(["nss 0 1"], res2.stdout.splitlines())

        # Final status comes from the last evaluated source: dns TRYAGAIN followed by files NOTFOUND -> EAI_NONAME.
        root_df_miss = self.make_root(
            hosts_text="127.0.0.10 present.test.invalid\n",
            nsswitch_text="hosts: dns files\n",
        )
        res = self.run_hooked(root_df_miss, [str(self.probe_bin), "v4", "absent.test.invalid"])
        self.assertEqual(["noname"], res.stdout.splitlines())

        # Conversely, files NOTFOUND followed by dns TRYAGAIN -> EAI_AGAIN.
        root_fd_retry = self.make_root(
            hosts_text="127.0.0.10 present.test.invalid\n",
            nsswitch_text="hosts: files dns\n",
        )
        res = self.run_hooked(root_fd_retry, [str(self.probe_bin), "v4", "absent.test.invalid"])
        self.assertEqual(["again"], res.stdout.splitlines())

        # SUCCESS=continue discards the earlier files hit when advancing to unavailable DNS.
        root_succ_cont = self.make_root(
            hosts_text="127.0.0.10 present.test.invalid\n",
            nsswitch_text="hosts: files [SUCCESS=continue] dns\n",
        )
        res = self.run_hooked(root_succ_cont, [str(self.probe_bin), "v4", "present.test.invalid"])
        self.assertEqual(["again"], res.stdout.splitlines())
        res_legacy = self.run_hooked(root_succ_cont, [str(self.probe_bin), "legacy4", "present.test.invalid"])
        self.assertEqual(["miss 2"], res_legacy.stdout.splitlines())

        # Long repeated __nss_configure_lookup("hosts", "files " * 17) stays files-only without touching DNS.
        root_long_override = self.make_root(
            hosts_text="127.0.0.10 present.test.invalid\n",
            nsswitch_text="hosts: files dns\n",
        )
        many_files = " ".join(["files"] * 17)
        with MockDnsServer(root_long_override / "run/nscd/socket", {"dns-only.test.invalid": ("192.0.2.55",)}) as dns:
            res = self.run_hooked(root_long_override, [str(self.probe_bin), "v4", "dns-only.test.invalid", many_files])
            self.assertEqual(["noname"], res.stdout.splitlines())
            self.assertEqual([], dns.requests)
            self.assertEqual([], dns.errors)


if __name__ == "__main__":
    unittest.main()
