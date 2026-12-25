import os
from pathlib import Path
import socket
import struct
import subprocess
import tempfile
import threading
import unittest

from tools.tests.test_usr2_preload import runner


HOOK_BUILD = Path(__file__).resolve().parents[1] / "nativeguest/build.sh"
PROBE = r"""
#define _GNU_SOURCE
#include <arpa/inet.h>
#include <dlfcn.h>
#include <netdb.h>
#include <nss.h>
#include <resolv.h>
#include <stdio.h>
#include <string.h>

static void print_servers(res_state state) {
    for (int i = 0; i < state->nscount; i++) {
        char text[INET6_ADDRSTRLEN];
        struct sockaddr_in6 *six = state->_u._ext.nsaddrs[i];
        int v4 = state->nsaddr_list[i].sin_family == AF_INET;
        const void *ip = v4 ? (const void *)&state->nsaddr_list[i].sin_addr : (const void *)&six->sin6_addr;
        puts(inet_ntop(v4 ? AF_INET : AF_INET6, ip, text, sizeof(text)));
    }
}

int main(int argc, char **argv) {
    if (argc != 2) return 1;
    const char *mode = argv[1];
    if (!strcmp(mode, "servers-global")) {
        if (res_init()) return 5;
        print_servers(&_res);
        return 0;
    }
    if (!strcmp(mode, "servers-state")) {
        struct __res_state state;
        if (res_ninit(&state)) return 5;
        print_servers(&state);
        res_nclose(&state);
        return 0;
    }
    struct addrinfo hints = {0}, *list = NULL;
    const char *node = "dd.test.invalid", *service = NULL;
    if (!strcmp(mode, "legacy")) {
        struct hostent *entry = gethostbyname2(node, AF_INET);
        if (!entry) return 2;
        for (char **ip = entry->h_addr_list; *ip; ip++) {
            char text[INET_ADDRSTRLEN];
            puts(inet_ntop(AF_INET, *ip, text, sizeof(text)));
        }
        return 0;
    }
    if (!strcmp(mode, "udp")) hints.ai_protocol = IPPROTO_UDP;
    if (!strcmp(mode, "service")) service = "dd-test-datagram";
    if (!strcmp(mode, "missing-service")) service = "dd-service-missing";
    if (!strcmp(mode, "mapped") || !strcmp(mode, "all") || !strcmp(mode, "numeric")) {
        hints.ai_family = AF_INET6;
        hints.ai_socktype = SOCK_STREAM;
        if (strcmp(mode, "numeric")) hints.ai_flags = AI_V4MAPPED;
        if (!strcmp(mode, "all")) hints.ai_flags |= AI_ALL;
        if (!strcmp(mode, "numeric")) node = "127.0.0.1";
    }
    if (!strcmp(mode, "canonical")) hints.ai_flags = AI_CANONNAME;
    if (!strcmp(mode, "hosts-canon")) {
        node = "hosts-alias.test.invalid";
        hints.ai_socktype = SOCK_STREAM;
        hints.ai_flags = AI_CANONNAME;
    }
    if (!strcmp(mode, "files-only-hit") || !strcmp(mode, "files-only-miss")) {
        if (__nss_configure_lookup("hosts", "files") != 0) return 4;
        hints.ai_socktype = SOCK_STREAM;
        if (!strcmp(mode, "files-only-hit")) node = "hosts-only.test.invalid";
    }
    if (!strcmp(mode, "hosts-ipv6-fallback")) {
        hints.ai_family = AF_INET6;
        hints.ai_socktype = SOCK_STREAM;
    }
    int (*resolver)(const char *, const char *, const struct addrinfo *, struct addrinfo **) = getaddrinfo;
    if (!strncmp(mode, "direct-", 7)) {
        void *libc = dlopen("libc.so.6", RTLD_LAZY | RTLD_NOLOAD);
        resolver = libc ? dlsym(libc, "getaddrinfo") : NULL;
        if (!resolver || resolver == getaddrinfo) return 3;
        hints.ai_socktype = SOCK_STREAM;
        if (!strcmp(mode, "direct-ipv4")) hints.ai_family = AF_INET;
        if (!strcmp(mode, "direct-hosts")) node = "hosts-only.test.invalid";
    }
    int rc = resolver(node, service, &hints, &list);
    if (rc) {
        puts(rc == EAI_AGAIN ? "again" : rc == EAI_NONAME ? "noname" :
             rc == EAI_ADDRFAMILY ? "family" : rc == EAI_SERVICE ? "service" : gai_strerror(rc));
        return 0;
    }
    for (struct addrinfo *a = list; a; a = a->ai_next) {
        char text[INET6_ADDRSTRLEN];
        const void *ip = a->ai_family == AF_INET ?
            (const void *)&((struct sockaddr_in *)a->ai_addr)->sin_addr :
            (const void *)&((struct sockaddr_in6 *)a->ai_addr)->sin6_addr;
        printf("%s %d %s\n", inet_ntop(a->ai_family, ip, text, sizeof(text)), a->ai_socktype,
               a->ai_canonname ? a->ai_canonname : "-");
    }
    freeaddrinfo(list);
    return 0;
}
"""


PACKET_PROBE = r"""
#define _GNU_SOURCE
#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <netdb.h>
#include <netinet/in.h>
#include <arpa/nameser.h>
#include <poll.h>
#include <pthread.h>
#include <resolv.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

static void show(struct sockaddr_storage *a) {
    char text[INET6_ADDRSTRLEN];
    const void *ip = a->ss_family == AF_INET ? (void *)&((struct sockaddr_in *)a)->sin_addr
                                             : (void *)&((struct sockaddr_in6 *)a)->sin6_addr;
    printf("%s %d\n", inet_ntop(a->ss_family, ip, text, sizeof(text)), ntohs(((struct sockaddr_in *)a)->sin_port));
}

static int open_socket(void) {
    int fd = socket(AF_INET, SOCK_DGRAM, 0);
    struct timeval wait = {2, 0};
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &wait, sizeof(wait));
    return fd;
}

static void ask(int fd, const char *address, int port) {
    unsigned char packet[20] = {0, 33, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0, 2, 'd', 'd', 0, 0, 1, 0, 1};
    struct sockaddr_in to = {.sin_family = AF_INET, .sin_port = htons(port)};
    inet_pton(AF_INET, address, &to.sin_addr);
    sendto(fd, packet, sizeof(packet), 0, (struct sockaddr *)&to, sizeof(to));
}

static void show_reply(int fd) {
    unsigned char reply[512];
    struct sockaddr_storage from = {0};
    socklen_t len = sizeof(from);
    if (recvfrom(fd, reply, sizeof(reply), 0, (struct sockaddr *)&from, &len) < 12) puts("failed");
    else show(&from);
}

static void write_port(const char *path, const char *port) {
    FILE *config = fopen(path, "w");
    if (!config) exit(1);
    fprintf(config, "%s\n", port);
    fclose(config);
    struct timespec expire = {5, 200000000};
    nanosleep(&expire, NULL);
}

static void *keep_asking(void *stop) {
    while (!__atomic_load_n((int *)stop, __ATOMIC_ACQUIRE)) {
        int fd = open_socket();
        ask(fd, "127.0.0.1", 53);
        close(fd);
    }
    return NULL;
}

static void ask_from_threads(void) {
    static int never;
    pthread_t workers[4];
    for (int i = 0; i < 4; i++) pthread_create(&workers[i], NULL, keep_asking, &never);
    struct timespec started = {0, 20000000};
    nanosleep(&started, NULL);
}

static int descriptors(const char *mode, char **args) {
    int first = open_socket(), second = open_socket();
    if (!strcmp(mode, "collide")) {
        int low = dup2(first, 107), high = dup2(second, 107 + 64);
        ask(low, "127.0.0.53", 53);
        ask(high, "127.0.0.1", 53);
        show_reply(low);
        show_reply(high);
    } else if (!strcmp(mode, "targets")) {
        ask(first, "127.0.0.53", 53);
        struct pollfd ready = {first, POLLIN, 0};
        poll(&ready, 1, 2000);
        write_port(args[0], args[1]);
        ask(first, "127.0.0.1", 53);
        show_reply(first);
        show_reply(first);
    } else if (!strcmp(mode, "replaced")) {
        ask(first, "127.0.0.53", 53);
        dup2(second, first);
        ask(first, "127.0.0.1", atoi(args[0]));
        show_reply(first);
    } else if (!strcmp(mode, "first-fork")) {
        pthread_atfork(ask_from_threads, NULL, NULL);
        pid_t child = fork();
        if (!child) {
            alarm(5);
            ask(first, "127.0.0.53", 53);
            _exit(0);
        }
        int status = 0;
        pid_t waited;
        do waited = waitpid(child, &status, 0);
        while (waited < 0 && errno == EINTR);
        if (child < 0 || waited != child) puts("failed");
        else if (WIFSIGNALED(status) && WTERMSIG(status) == SIGALRM) puts("stuck");
        else puts(WIFEXITED(status) && !WEXITSTATUS(status) ? "done" : "failed");
        fflush(stdout);
        _exit(0);
    } else if (!strcmp(mode, "fork")) {
        int stop = 0, stuck = 0;
        pthread_t worker;
        pthread_create(&worker, NULL, keep_asking, &stop);
        for (int i = 0; i < 50; i++) {
            pid_t child = fork();
            if (!child) {
                alarm(5);
                ask(first, "127.0.0.53", 53);
                close(first);
                _exit(0);
            }
            int status = 0;
            if (child < 0 || waitpid(child, &status, 0) != child) return puts("failed"), 0;
            // qemu-user hangs a forked child now and then, also without the hook.
            int hung = WIFSIGNALED(status) && WTERMSIG(status) == SIGALRM;
            if (hung && ++stuck <= atoi(args[0])) continue;
            if (status) return puts(hung ? "stuck" : "failed"), 0;
        }
        __atomic_store_n(&stop, 1, __ATOMIC_RELEASE);
        pthread_join(worker, NULL);
        puts("done");
    } else {
        ask(first, "127.0.0.53", 53);
        int copy = !strcmp(mode, "dup") ? dup(first) : !strcmp(mode, "dup2") ? dup2(first, 90) :
                   !strcmp(mode, "dup3") ? dup3(first, 90, O_CLOEXEC) : !strcmp(mode, "same") ? dup2(first, first) :
                   fcntl(first, F_DUPFD_CLOEXEC, 90);
        if (copy != first) close(first);
        show_reply(copy);
    }
    return 0;
}

int main(int argc, char **argv) {
    if (argc < 3) return 1;
    if (!strcmp(argv[1], "fds")) return descriptors(argv[2], argv + 3);
    unsigned char reply[512];
    int type = atoi(argv[2]);
    if (!strcmp(argv[1], "query") || !strcmp(argv[1], "servers")) {
        res_init();
        if (!strcmp(argv[1], "servers")) {
            for (int i = 0; i < _res.nscount; i++) show((struct sockaddr_storage *)&_res.nsaddr_list[i]);
            return 0;
        }
        int n = res_query("dd.test.invalid", C_IN, type, reply, sizeof(reply));
        if (n < 0) printf("error %d\n", h_errno);
        else printf("answer %d %d.%d.%d.%d\n", reply[7], reply[n - 4], reply[n - 3], reply[n - 2], reply[n - 1]);
        return 0;
    }
    struct sockaddr_storage to = {0}, from = {0};
    socklen_t len = sizeof(struct sockaddr_in), from_len = sizeof(from);
    if (inet_pton(AF_INET, argv[3], &((struct sockaddr_in *)&to)->sin_addr) == 1) {
        to.ss_family = AF_INET;
    } else {
        to.ss_family = AF_INET6;
        inet_pton(AF_INET6, argv[3], &((struct sockaddr_in6 *)&to)->sin6_addr);
        len = sizeof(struct sockaddr_in6);
    }
    ((struct sockaddr_in *)&to)->sin_port = htons(53);
    unsigned char packet[64] = {0, 33, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0, 2, 'd', 'd', 0, 0, 0, 0, 1};
    packet[17] = type;
    int size = 20, stream = !strcmp(argv[1], "tcp");
    int fd = socket(to.ss_family, stream ? SOCK_STREAM : SOCK_DGRAM, 0);
    struct timeval wait = {2, 0};
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &wait, sizeof(wait));
    ssize_t n = -1;
    if (stream) {
        unsigned char prefix[2] = {0, size};
        if (connect(fd, (struct sockaddr *)&to, len) || send(fd, prefix, 2, 0) != 2 || send(fd, packet, size, 0) != size ||
            recv(fd, prefix, 2, MSG_WAITALL) != 2) return puts("failed"), 0;
        n = recv(fd, reply, prefix[1], MSG_WAITALL);
        getpeername(fd, (struct sockaddr *)&from, &from_len);
    } else if (!strcmp(argv[1], "sendmsg")) {
        struct iovec part = {packet, size};
        struct msghdr msg = {.msg_name = &to, .msg_namelen = len, .msg_iov = &part, .msg_iovlen = 1};
        sendmsg(fd, &msg, 0);
        struct iovec into = {reply, sizeof(reply)};
        struct msghdr got = {.msg_name = &from, .msg_namelen = sizeof(from), .msg_iov = &into, .msg_iovlen = 1};
        n = recvmsg(fd, &got, 0);
    } else {
        sendto(fd, packet, size, 0, (struct sockaddr *)&to, len);
        if (argc > 5) {
            struct pollfd ready = {fd, POLLIN, 0};
            poll(&ready, 1, 2000);
            FILE *config = fopen(argv[4], "w");
            if (!config) return 1;
            fprintf(config, "%s\n", argv[5]);
            fclose(config);
            struct timespec expire = {5, 200000000};
            nanosleep(&expire, NULL);
            struct sockaddr_in other = {.sin_family = AF_INET, .sin_port = htons(53)};
            inet_pton(AF_INET, "127.0.0.1", &other.sin_addr);
            connect(socket(AF_INET, SOCK_DGRAM, 0), (struct sockaddr *)&other, sizeof(other));
        }
        n = recvfrom(fd, reply, sizeof(reply), 0, (struct sockaddr *)&from, &from_len);
    }
    if (n < 12) return puts("failed"), 0;
    printf("answer %d %d.%d.%d.%d\n", reply[7], reply[n - 4], reply[n - 3], reply[n - 2], reply[n - 1]);
    show(&from);
    return 0;
}
"""


class PacketServer:
    def __init__(self):
        self.queries = []
        for attempt in range(20):
            self.sockets = []
            try:
                self.listen()
                break
            except OSError:
                self.close()
                if attempt == 19:
                    raise
        for item in self.sockets:
            threading.Thread(target=self.serve, args=(item,), daemon=True).start()

    def listen(self):
        four = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.sockets.append(four)
        four.bind(("127.0.0.1", 0))
        self.port = four.getsockname()[1]
        self.sockets.append(socket.create_server(("127.0.0.1", self.port)))
        if socket.has_ipv6:
            six = socket.socket(socket.AF_INET6, socket.SOCK_DGRAM)
            self.sockets.append(six)
            six.setsockopt(socket.IPPROTO_IPV6, socket.IPV6_V6ONLY, 1)
            six.bind(("::1", self.port))
            self.sockets.append(socket.create_server(("::1", self.port), family=socket.AF_INET6))

    def answer(self, query):
        self.queries.append(query)
        end = query.index(b"\0", 12) + 5
        kind = struct.unpack("!H", query[end - 4:end - 2])[0]
        if kind != 1:
            return query[:2] + b"\x81\x84" + query[4:6] + bytes(6) + query[12:end]
        return (query[:2] + b"\x81\x80" + query[4:6] + b"\0\1" + bytes(4) + query[12:end] +
                b"\xc0\x0c\0\1\0\1" + struct.pack("!IH", 60, 4) + bytes([192, 0, 2, 44]))

    def serve(self, item):
        try:
            while True:
                if item.type == socket.SOCK_DGRAM:
                    query, sender = item.recvfrom(4096)
                    if not query:
                        return
                    item.sendto(self.answer(query), sender)
                else:
                    client, _ = item.accept()
                    with client, client.makefile("rb") as stream:
                        reply = self.answer(stream.read(struct.unpack("!H", stream.read(2))[0]))
                        client.sendall(struct.pack("!H", len(reply)) + reply)
        except OSError:
            pass

    def close(self):
        for item in self.sockets:
            try:
                item.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass
            item.close()


def address_reply(*addresses):
    families = bytes(10 if ":" in ip else 2 for ip in addresses)
    packed = b"".join(socket.inet_pton(socket.AF_INET6 if ":" in ip else socket.AF_INET, ip)
                      for ip in addresses)
    return struct.pack("<6i", 2, 1, len(addresses), len(packed), 0, 0) + packed + families


class NativeGuestDnsTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.cc, cls.prefix = runner()
        if cls.cc is None:
            raise unittest.SkipTest("no aarch64 compiler and runner")
        work = tempfile.TemporaryDirectory(dir="/tmp")
        cls.addClassCleanup(work.cleanup)
        base = Path(work.name)
        cls.root = base / "root"
        (cls.root / "etc").mkdir(parents=True)
        (cls.root / "etc/services").write_text("dd-test-datagram 44678/udp\n")
        (cls.root / "run/nscd").mkdir(parents=True)
        cls.socket_path = cls.root / "run/nscd/socket"
        cls.probe, cls.hook = base / "probe", base / "hook.so"
        cls.browser = base / "steamwebhelper"
        cls.browser.symlink_to(cls.probe)
        (base / "libnss_droiddeck_android.so.2").symlink_to(cls.hook)
        cls.packet_probe = base / "packet-probe"
        packet_source = base / "packet-probe.c"
        packet_source.write_text(PACKET_PROBE)
        subprocess.run([cls.cc, "-O2", "-o", str(cls.packet_probe), str(packet_source), "-lresolv", "-pthread"], check=True)
        source = base / "probe.c"
        source.write_text(PROBE)
        subprocess.run(["bash", str(HOOK_BUILD), str(cls.hook), cls.cc], check=True)
        subprocess.run([cls.cc, "-O2", "-o", str(cls.probe), str(source), "-ldl"], check=True)

    def run_probe(self, mode, reply=None):
        requests = []
        errors = []
        server = None
        worker = None
        if reply is not None:
            server = socket.socket(socket.AF_UNIX)
            server.settimeout(4)
            server.bind(str(self.socket_path))
            server.listen()

            def answer():
                try:
                    connection, _ = server.accept()
                    with connection, connection.makefile("rb") as request:
                        connection.settimeout(3)
                        version, kind, size = struct.unpack("<3i", request.read(12))
                        requests.append((version, kind, request.read(size)))
                        connection.sendall(reply)
                except Exception as exc:
                    errors.append(exc)

            worker = threading.Thread(target=answer, daemon=True)
            worker.start()

        hook_env = {"DDNATV_ROOT": str(self.root), "LD_PRELOAD": str(self.hook)}
        direct = mode.startswith("direct-")
        if direct:
            hook_env["LD_LIBRARY_PATH"] = str(self.hook.parent)
        env = {k: v for k, v in os.environ.items() if k not in hook_env}
        cmd = list(self.prefix)
        if cmd:
            for k, v in hook_env.items():
                cmd += ["-E", f"{k}={v}"]
        else:
            env.update(hook_env)
        try:
            out = subprocess.run(cmd + [str(self.browser if direct else self.probe), mode], env=env, text=True,
                                 capture_output=True, check=True, timeout=8)
            if worker:
                worker.join(timeout=5)
                self.assertFalse(worker.is_alive())
                self.assertFalse(errors, errors)
                self.assertEqual([(2, 14, b"dd.test.invalid\0")], requests)
            return out.stdout.splitlines()
        finally:
            if server:
                server.close()
                self.socket_path.unlink(missing_ok=True)

    def test_keeps_all_addresses_and_transport_variants(self):
        reply = address_reply("192.0.2.10", "192.0.2.11", "2001:db8::1")
        all_rows = self.run_probe("unspecified", reply)
        self.assertTrue({"192.0.2.10 1 -", "192.0.2.10 2 -", "192.0.2.11 1 -",
                         "192.0.2.11 2 -", "2001:db8::1 1 -", "2001:db8::1 2 -"}.issubset(all_rows))
        self.assertEqual(["192.0.2.10 2 -", "192.0.2.11 2 -", "2001:db8::1 2 -"],
                         self.run_probe("udp", reply))
        self.assertEqual(self.run_probe("udp", reply), self.run_probe("service", reply))
        self.assertEqual(["192.0.2.10", "192.0.2.11"], self.run_probe("legacy", reply))
        rows = self.run_probe("canonical", reply)
        self.assertTrue(rows[0].endswith(" dd.test.invalid"))
        self.assertTrue(all(row.endswith(" -") for row in rows[1:]))

    def test_steam_browser_uses_android_even_when_calling_glibc_directly(self):
        reply = address_reply("192.0.2.10", "192.0.2.11", "2001:db8::1")
        self.assertEqual({"192.0.2.10 1 -", "192.0.2.11 1 -", "2001:db8::1 1 -"},
                         set(self.run_probe("direct-unspecified", reply)))
        self.assertEqual({"192.0.2.10 1 -", "192.0.2.11 1 -"},
                         set(self.run_probe("direct-ipv4", reply)))
        self.assertEqual(["again"], self.run_probe("direct-unspecified"))
        self.assertEqual(["noname"], self.run_probe("direct-unspecified", struct.pack("<6i", 2, 0, 0, 0, 0, 1)))

    def require_loopback_only_libc(self):
        for mode in ("servers-global", "servers-state"):
            if any(not server.startswith("127.") for server in self.run_probe(mode)):
                self.skipTest("the C library already has a usable server here")

    def test_resolver_state_always_names_a_server(self):
        self.require_loopback_only_libc()
        config = self.root / "etc/resolv.conf"
        self.addCleanup(config.unlink, missing_ok=True)
        for text in ("nameserver 127.0.0.1\n", "options timeout:1\n", None):
            config.unlink(missing_ok=True)
            if text is not None:
                config.write_text(text)
            for mode in ("servers-global", "servers-state"):
                with self.subTest(config=text, mode=mode):
                    self.assertTrue(self.run_probe(mode))

    def test_resolver_state_prefers_the_configured_servers(self):
        self.require_loopback_only_libc()
        config = self.root / "etc/resolv.conf"
        self.addCleanup(config.unlink, missing_ok=True)
        config.write_text("nameserver 127.0.0.1\nnameserver 192.0.2.53\nnameserver 2001:db8::53\n")
        for mode in ("servers-global", "servers-state"):
            with self.subTest(mode=mode):
                self.assertEqual(["192.0.2.53", "2001:db8::53"], self.run_probe(mode))

    def test_v4mapped_follows_family_flags(self):
        self.assertEqual(["::ffff:192.0.2.10 1 -"], self.run_probe("mapped", address_reply("192.0.2.10")))
        reply = address_reply("2001:db8::1", "192.0.2.10")
        self.assertEqual(["2001:db8::1 1 -"], self.run_probe("mapped", reply))
        self.assertEqual(["2001:db8::1 1 -", "::ffff:192.0.2.10 1 -"], self.run_probe("all", reply))

    def test_temporary_truncated_and_definitive_failures(self):
        self.assertEqual(["again"], self.run_probe("udp"))
        self.assertEqual(["again"], self.run_probe("service"))
        self.assertEqual(["service"], self.run_probe("missing-service"))
        self.assertEqual(["again"], self.run_probe("udp", struct.pack("<6i", 2, 0, 0, 0, 0, 2)))
        self.assertEqual(["again"], self.run_probe("udp", address_reply("192.0.2.10", "192.0.2.11")[:-1]))
        self.assertEqual(["noname"], self.run_probe("udp", struct.pack("<6i", 2, 0, 0, 0, 0, 1)))
        self.assertEqual(["family"], self.run_probe("numeric"))

    def test_guest_etc_hosts_and_files_only_nss(self):
        hosts_file = self.root / "etc/hosts"
        nss_file = self.root / "etc/nsswitch.conf"
        self.addCleanup(hosts_file.unlink, missing_ok=True)
        self.addCleanup(nss_file.unlink, missing_ok=True)
        hosts_file.write_text(
            "127.0.0.123 hosts-only.test.invalid hosts-alias.test.invalid\n"
            "127.0.0.124 dd.test.invalid\n"
        )
        nss_file.write_text("hosts: files dns\n")

        # Guest /etc/hosts resolves with canonical name and no name-service socket.
        self.assertEqual(["127.0.0.123 1 hosts-only.test.invalid"], self.run_probe("hosts-canon"))
        self.assertEqual(["127.0.0.123 1 -"], self.run_probe("files-only-hit"))
        self.assertEqual(["127.0.0.123 1 -"], self.run_probe("direct-hosts"))

        # Normal IPv6 query falls back to DNS when guest /etc/hosts only has IPv4.
        self.assertEqual(["2001:db8::53 1 -"],
                         self.run_probe("hosts-ipv6-fallback", address_reply("2001:db8::53")))

        # Explicit files-only NSS misses without touching the listening DNS socket.
        requests = []
        stop = threading.Event()
        server = socket.socket(socket.AF_UNIX)
        self.socket_path.unlink(missing_ok=True)
        server.bind(str(self.socket_path))
        server.listen()
        server.settimeout(0.1)

        def accept_any():
            while not stop.is_set():
                try:
                    conn, _ = server.accept()
                except socket.timeout:
                    continue
                except OSError:
                    break
                with conn:
                    requests.append(conn.recv(64))
                    conn.sendall(address_reply("192.0.2.55"))

        worker = threading.Thread(target=accept_any, daemon=True)
        worker.start()
        try:
            hosts_file.write_text("127.0.0.123 hosts-only.test.invalid\n")
            self.assertEqual(["noname"], self.run_probe("files-only-miss"))
        finally:
            stop.set()
            server.close()
            worker.join(timeout=3)
            self.socket_path.unlink(missing_ok=True)
        self.assertEqual([], requests)

    def packets(self, *args, resolver="nameserver 127.0.0.1\n", listening=True):
        server = PacketServer()
        port_file = self.root / "run/nscd/dns-port"
        resolv = self.root / "etc/resolv.conf"
        resolv.write_text(resolver)
        if listening:
            port_file.write_text(f"{server.port}\n")
        hook_env = {"DDNATV_ROOT": str(self.root), "LD_PRELOAD": str(self.hook)}
        env = {k: v for k, v in os.environ.items() if k not in hook_env}
        cmd = list(self.prefix)
        if cmd:
            for k, v in hook_env.items():
                cmd += ["-E", f"{k}={v}"]
        else:
            env.update(hook_env)
        try:
            out = subprocess.run(cmd + [str(self.packet_probe), *map(str, args)], env=env, text=True,
                                 capture_output=True, check=True, timeout=40)
            return out.stdout.splitlines(), server
        finally:
            server.close()
            port_file.unlink(missing_ok=True)
            resolv.unlink(missing_ok=True)

    def test_loopback_packets_reach_the_android_resolver(self):
        for mode in ("udp", "sendmsg", "tcp"):
            for address in ("127.0.0.1", "127.0.0.53", "::1"):
                with self.subTest(mode=mode, address=address):
                    rows, server = self.packets(mode, 1, address)
                    self.assertEqual(["answer 1 192.0.2.44", f"{address} 53"], rows)
                    self.assertEqual(1, len(server.queries))

    def test_reply_source_survives_a_configuration_change(self):
        port_file = self.root / "run/nscd/dns-port"
        for path, text in ((port_file, "9"), (self.root / "etc/resolv.conf", "nameserver 192.0.2.1")):
            with self.subTest(path=path.name):
                rows, _ = self.packets("udp", 1, "127.0.0.53", path, text)
                self.assertEqual(["answer 1 192.0.2.44", "127.0.0.53 53"], rows)

    def test_every_descriptor_of_a_socket_keeps_the_reply_source(self):
        for mode in ("dup", "dup2", "dup3", "same", "fcntl"):
            with self.subTest(mode=mode):
                self.assertEqual(["127.0.0.53 53"], self.packets("fds", mode)[0])

    def test_two_live_sockets_never_share_a_reply_source(self):
        self.assertEqual(["127.0.0.53 53", "127.0.0.1 53"], self.packets("fds", "collide")[0])

    def test_replies_from_an_earlier_port_keep_their_own_source(self):
        later = PacketServer()
        self.addCleanup(later.close)
        rows, _ = self.packets("fds", "targets", self.root / "run/nscd/dns-port", later.port)
        self.assertEqual(["127.0.0.53 53", "127.0.0.1 53"], rows)
        self.assertEqual(1, len(later.queries))

    def test_a_replaced_descriptor_forgets_the_earlier_socket(self):
        direct = PacketServer()
        self.addCleanup(direct.close)
        self.assertEqual([f"127.0.0.1 {direct.port}"], self.packets("fds", "replaced", direct.port)[0])

    def test_forked_children_can_use_dns_sockets(self):
        emulator_hangs = 1
        self.assertEqual(["done"], self.packets("fds", "fork", emulator_hangs)[0])

    def test_fork_during_the_first_dns_packet_leaves_the_child_usable(self):
        runs, emulator_hangs = 60, 3
        results = [self.packets("fds", "first-fork")[0] for _ in range(runs)]
        self.assertLessEqual(results.count(["stuck"]), emulator_hangs)
        self.assertEqual(runs, results.count(["stuck"]) + results.count(["done"]))

    def test_resolver_library_queries_reach_the_android_resolver(self):
        self.require_loopback_only_libc()
        rows, _ = self.packets("query", 1)
        self.assertEqual(["answer 1 192.0.2.44"], rows)
        rows, server = self.packets("query", 16)
        self.assertEqual("error", rows[0].split()[0])
        self.assertTrue(server.queries)

    def test_configured_server_wins_over_the_android_resolver(self):
        self.require_loopback_only_libc()
        rows, server = self.packets("servers", 0, resolver="nameserver 192.0.2.53\n")
        self.assertEqual(["192.0.2.53 53"], rows)
        rows, server = self.packets("udp", 1, "127.0.0.1", resolver="nameserver 192.0.2.53\n")
        self.assertEqual(["failed"], rows)
        self.assertEqual([], server.queries)

    def test_without_a_session_nothing_else_is_asked(self):
        rows, server = self.packets("udp", 1, "127.0.0.1", listening=False)
        self.assertEqual(["failed"], rows)
        self.assertEqual([], server.queries)
