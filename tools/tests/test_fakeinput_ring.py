import fcntl
import mmap
import os
from pathlib import Path
import shutil
import struct
import subprocess
import sys
import tempfile
import threading
import time
import unittest

SOURCE = Path(__file__).resolve().parents[2] / "app/src/main/cpp/fakeinput_steam.cpp"
RING_MAGIC = 0x46494252
DESCRIPTION_MAGIC = 0x46495544
HEADER = 64
EVENT = 24
CAPACITY = 4096
DESCRIPTION = 1824
RING_SIZE = HEADER + CAPACITY * EVENT
DECK_IMU = 64
TRITON_BLOCK = 256
TRITON_MAGIC = 0x4E525454
TOUCH_MAGIC = 0x31484354
TOUCH_RING_SIZE = 256
PAD_TYPE_DECK = 0
PAD_TYPE_STEAM = 1
READER = r"""
#include <fcntl.h>
#include <linux/input.h>
#include <poll.h>
#include <stdio.h>
#include <sys/uio.h>
#include <unistd.h>

ssize_t __read_chk(int fd, void *buffer, size_t size, size_t buffer_size);
int __poll_chk(struct pollfd *fds, nfds_t nfds, int timeout, size_t fds_size);

static int vector_count;
static int fortified;

static ssize_t controller_read(int fd, void *buffer, size_t size)
{
    if (fortified)
        return __read_chk(fd, buffer, size, size);
    if (!vector_count)
        return read(fd, buffer, size);
    struct iovec vectors[3] = {
        {buffer, sizeof(struct input_event)},
        {(char *)buffer + sizeof(struct input_event), 0},
        {(char *)buffer + sizeof(struct input_event), size - sizeof(struct input_event)},
    };
    if (vector_count == 1) {
        vectors[0].iov_len = size;
        return readv(fd, vectors, 1);
    }
    return readv(fd, vectors, 3);
}

int main(int argc, char **argv)
{
    fortified = argc > 1 && argv[1][0] == 'f';
    vector_count = argc > 1 && !fortified ? (argv[1][0] == '1' ? 1 : 3) : 0;
    struct input_event events[64];
    int fd = open("/dev/input/event16", O_RDONLY | O_NONBLOCK);
    if (fd < 0) {
        perror("open");
        return 1;
    }
    while (controller_read(fd, events, sizeof(events)) > 0)
        ;
    struct pollfd idle = {fd, POLLIN, 0};
    if (fortified && __poll_chk(&idle, 1, 0, sizeof(idle)) != 0)
        return 3;
    puts("ready");
    fflush(stdout);
    char go;
    if (read(0, &go, 1) != 1)
        return 1;
    struct pollfd ready = {fd, POLLIN, 0};
    if (fortified && (__poll_chk(&ready, 1, 1000, sizeof(ready)) != 1 || !(ready.revents & POLLIN)))
        return 2;
    ssize_t got = controller_read(fd, events, sizeof(events));
    for (ssize_t i = 0; i < got / (ssize_t)sizeof(events[0]); i++)
        printf("%ld.%06ld %u %u %d\n", (long)events[i].time.tv_sec, (long)events[i].time.tv_usec, events[i].type,
               events[i].code, events[i].value);
    return got > 0 ? 0 : 1;
}
"""
PROBE = r"""
#include <errno.h>
#include <fcntl.h>
#include <linux/input.h>
#include <linux/joystick.h>
#include <stdio.h>
#include <sys/ioctl.h>

int main(void)
{
    char name[128] = "";
    struct input_id id = {0};
    int fd = open("/dev/input/event16", O_RDONLY | O_NONBLOCK);
    if (fd < 0)
        return 1;
    int joydev = ioctl(fd, JSIOCGNAME(sizeof(name)), name);
    printf("JSIOCGNAME %d %s\n", joydev, joydev < 0 && errno == EINVAL ? "EINVAL" : name);
    if (ioctl(fd, EVIOCGID, &id) < 0 || ioctl(fd, EVIOCGNAME(sizeof(name)), name) < 0)
        return 1;
    printf("%04x:%04x %s\n", id.vendor, id.product, name);
    return 0;
}
"""
READV_CHECKS = r"""
#include <errno.h>
#include <fcntl.h>
#include <linux/input.h>
#include <stdio.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/uio.h>
#include <unistd.h>

int main(void)
{
    struct input_event events[64];
    int fd = open("/dev/input/event16", O_RDONLY | O_NONBLOCK);
    if (fd < 0)
        return 1;
    while (read(fd, events, sizeof(events)) > 0)
        ;
    struct iovec vector = {events, sizeof(events)};
    if (readv(fd, &vector, 1) != -1 || errno != EAGAIN)
        return 2;
    if (readv(fd, NULL, 0) != 0)
        return 3;
    vector.iov_len = 0;
    if (readv(fd, &vector, 1) != 0)
        return 4;
    vector.iov_len = sizeof(struct input_event) - 1;
    if (readv(fd, &vector, 1) != -1 || errno != EINVAL)
        return 5;
    ssize_t (*invoke)(int, const struct iovec *, int) = readv;
    if (invoke(fd, NULL, -1) != -1 || errno != EINVAL)
        return 6;
    if (invoke(fd, NULL, 1025) != -1 || errno != EINVAL)
        return 7;
    if (invoke(fd, NULL, 1) != -1 || errno != EFAULT)
        return 8;
    long page = sysconf(_SC_PAGESIZE);
    void *area = mmap(NULL, 2 * page, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (area == MAP_FAILED)
        return 10;
    struct iovec *boundary = (struct iovec *)((char *)area + page - sizeof(struct iovec));
    *boundary = vector;
    if (mprotect((char *)area + page, page, PROT_NONE))
        return 11;
    if (invoke(fd, boundary, 2) != -1 || errno != EFAULT)
        return 12;
    if (invoke(fd, boundary + 1, 1) != -1 || errno != EFAULT)
        return 13;
    if (munmap(area, 2 * page))
        return 14;
    if (invoke(fd, boundary, 1) != -1 || errno != EFAULT)
        return 15;
    int pipefd[2];
    char text[5] = {0};
    struct iovec parts[2] = {{text, 1}, {text + 1, 3}};
    if (pipe(pipefd) || write(pipefd[1], "test", 4) != 4 ||
        readv(pipefd[0], parts, 2) != 4 || strcmp(text, "test"))
        return 9;
    puts("ok");
    return 0;
}
"""
READV_DESTINATION_CHECKS = r"""
#include <errno.h>
#include <fcntl.h>
#include <linux/input.h>
#include <stdio.h>
#include <sys/mman.h>
#include <sys/uio.h>
#include <unistd.h>

int main(int argc, char **argv)
{
    struct input_event events[64];
    int fd = open("/dev/input/event16", O_RDONLY | O_NONBLOCK);
    if (fd < 0)
        return 1;
    if (argc > 1)
        while (read(fd, events, sizeof(events)) > 0)
            ;
    puts("ready");
    fflush(stdout);
    char go;
    if (read(0, &go, 1) != 1)
        return 2;
    long page = sysconf(_SC_PAGESIZE);
    char *area = mmap(NULL, 2 * page, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (area == MAP_FAILED || mprotect(area + page, page, PROT_NONE))
        return 3;
    struct iovec vector = {area + page, sizeof(struct input_event)};
    if (readv(fd, &vector, 1) != -1 || errno != EFAULT)
        return 4;
    if (read(fd, vector.iov_base, vector.iov_len) != -1 || errno != EFAULT)
        return 5;
    if (mprotect(area, page, PROT_READ))
        return 6;
    vector.iov_base = area;
    if (readv(fd, &vector, 1) != -1 || errno != EFAULT)
        return 7;
    if (mprotect(area, page, PROT_READ | PROT_WRITE) || munmap(area + page, page))
        return 8;
    vector.iov_base = area + page;
    if (readv(fd, &vector, 1) != -1 || errno != EFAULT)
        return 9;
    vector.iov_base = area + page - 1;
    if (readv(fd, &vector, 1) != -1 || errno != EFAULT)
        return 15;
    vector.iov_base = area + page - sizeof(struct input_event);
    vector.iov_len = 2 * sizeof(struct input_event);
    if (readv(fd, &vector, 1) != sizeof(struct input_event))
        return 10;
    struct input_event *first = vector.iov_base;
    if (first->type != EV_KEY || first->code != BTN_A)
        return 11;
    struct iovec parts[2] = {{events, sizeof(struct input_event)}, {NULL, sizeof(struct input_event)}};
    if (readv(fd, parts, 2) != sizeof(struct input_event))
        return 12;
    if (events[0].type != (argc > 1 ? EV_ABS : EV_KEY) || events[0].code != (argc > 1 ? ABS_Y : BTN_B))
        return 13;
    vector.iov_base = events;
    vector.iov_len = sizeof(events);
    ssize_t got = readv(fd, &vector, 1);
    if (got != (argc > 1 ? 1 : 18) * sizeof(struct input_event) ||
        events[0].type != (argc > 1 ? EV_SYN : EV_KEY) || events[0].code != (argc > 1 ? SYN_REPORT : BTN_X))
        return 14;
    munmap(area, page);
    puts("ok");
    return 0;
}
"""
HIDRAW_PROBE = r"""
#include <errno.h>
#include <fcntl.h>
#include <linux/hidraw.h>
#include <poll.h>
#include <stdio.h>
#include <sys/ioctl.h>
#include <unistd.h>

int main(int argc, char **argv)
{
    int fd = open(argv[1], O_RDONLY | O_NONBLOCK);
    if (fd < 0) {
        puts(errno == ENOENT ? "refused" : "failed");
        return 0;
    }
    struct hidraw_devinfo info;
    if (ioctl(fd, HIDIOCGRAWINFO, &info) < 0)
        return 1;
    struct pollfd ready = {fd, POLLIN, 0};
    unsigned char report[64];
    if (poll(&ready, 1, 2000) != 1 || read(fd, report, sizeof(report)) <= 0)
        return 2;
    printf("%04hx:%04hx report %02x\n", info.vendor, info.product, report[0]);
    return 0;
}
"""
FEATURE_PROBE = r"""
#include <fcntl.h>
#include <linux/hidraw.h>
#include <stdio.h>
#include <stdlib.h>
#include <sys/ioctl.h>

int main(int argc, char **argv)
{
    unsigned char id = (unsigned char)strtoul(argv[1], NULL, 0);
    int fd = open("/dev/hidraw18", O_RDWR);
    if (fd < 0)
        return 1;
    int count = argc > 2 ? atoi(argv[2]) : 200, wrong = 0;
    for (int i = 0; i < count; i++) {
        unsigned char report[64] = {id};
        if (ioctl(fd, HIDIOCGFEATURE(sizeof(report)), report) < 0 || report[0] != id || report[1] != id)
            wrong++;
    }
    printf("%d wrong\n", wrong);
    return 0;
}
"""
IMU_MODE_PROBE = r"""
#include <fcntl.h>
#include <linux/hidraw.h>
#include <stdlib.h>
#include <sys/ioctl.h>

int main(int argc, char **argv)
{
    unsigned mode = (unsigned)strtoul(argv[1], NULL, 0);
    int fd = open("/dev/hidraw16", O_RDWR);
    if (fd < 0)
        return 1;
    unsigned char report[65] = {0x00, 0x87, 3, 48, mode & 0xff, mode >> 8};
    return ioctl(fd, HIDIOCSFEATURE(sizeof(report)), report) < 0;
}
"""
TRITON_DISCONNECT_PROBE = r"""
#include <fcntl.h>
#include <linux/hidraw.h>
#include <poll.h>
#include <stdio.h>
#include <sys/ioctl.h>
#include <sys/uio.h>
#include <unistd.h>

int main(void)
{
    int fd = open("/dev/hidraw18", O_RDWR | O_NONBLOCK);
    if (fd < 0)
        return 1;
    puts("opened");
    fflush(stdout);
    struct pollfd p = {fd, POLLIN, 0};
    unsigned char buf[64];
    for (int i = 0; i < 100; i++) {
        if (poll(&p, 1, 50) > 0) {
            if (p.revents & POLLHUP)
                break;
            if (p.revents & POLLIN)
                (void)read(fd, buf, sizeof(buf));
        }
    }
    if (!(p.revents & POLLHUP))
        return 2;
    usleep(30000);
    unsigned char out[8] = {0x80, 1, 2, 3, 4, 5, 6, 7};
    if (write(fd, out, sizeof(out)) != (ssize_t)sizeof(out))
        return 3;
    struct iovec vec = {out, sizeof(out)};
    if (writev(fd, &vec, 1) != (ssize_t)sizeof(out))
        return 4;
    unsigned char feat[8] = {0x01, 0x87, 1, 2, 3, 4, 5, 6};
    if (ioctl(fd, HIDIOCSFEATURE(sizeof(feat)), feat) < 0)
        return 5;
    unsigned char get_feat[8] = {0x11};
    if (ioctl(fd, HIDIOCGFEATURE(sizeof(get_feat)), get_feat) < 0 || get_feat[0] != 0x11 || get_feat[1] != 0x11)
        return 6;
    close(fd);
    puts("ok");
    return 0;
}
"""
OVERLAY_READ = r"""
#include <sys/uio.h>
#include <unistd.h>

ssize_t read(int fd, void *buffer, size_t size)
{
    struct iovec vector = {buffer, size};
    return readv(fd, &vector, 1);
}
"""


def can_build(bits):
    with tempfile.TemporaryDirectory() as tmp:
        probe = Path(tmp) / "probe.cpp"
        probe.write_text("#include <string>\nint main() { return std::string().size(); }\n")
        return subprocess.run(["g++", bits, "-static-libstdc++", "-o", str(Path(tmp) / "probe"), str(probe)],
                              capture_output=True).returncode == 0


@unittest.skipUnless(sys.platform == "linux" and os.uname().machine == "x86_64" and shutil.which("g++")
                     and shutil.which("gcc"), "needs gcc and g++ on an x86-64 Linux host")
class FakeinputRingTest(unittest.TestCase):
    def setUp(self):
        self.tmp = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.tmp, True)

    def ring(self, virtual=True):
        hooks = self.tmp / "hooks"
        hooks.mkdir()
        (hooks / ("event16" if virtual else "event0")).touch()
        ring = bytearray(HEADER + CAPACITY * EVENT + (DESCRIPTION if virtual else 0))
        struct.pack_into("<IIIIQQQ", ring, 0, RING_MAGIC, 2, EVENT, CAPACITY, 5, 0, 0)
        if virtual:
            struct.pack_into("<IiHHHHI80s", ring, HEADER + CAPACITY * EVENT, DESCRIPTION_MAGIC, os.getpid(),
                             3, 0x28de, 0x11ff, 1, 16, b"Microsoft X-Box 360 pad 0")
        path = hooks / ".uinput-event16" if virtual else self.tmp / "ring0"
        path.write_bytes(bytes(ring))
        return hooks, path

    def build(self, bits, program, name):
        if not can_build(bits):
            self.skipTest("no %s C++ toolchain" % bits)
        library = self.tmp / ("libfakeinput%s.so" % bits)
        subprocess.run(["g++", bits, "-shared", "-fPIC", "-O2", "-Wno-attributes", "-pthread", "-std=c++17",
                        "-static-libstdc++", "-static-libgcc", "-Wl,--exclude-libs,ALL", "-o", str(library),
                        str(SOURCE), "-ldl"], check=True, capture_output=True)
        binary = self.tmp / (name + bits)
        (self.tmp / (name + ".c")).write_text(program)
        subprocess.run(["gcc", bits, "-o", str(binary), str(self.tmp / (name + ".c"))], check=True)
        return library, binary

    def read_through(self, bits, vectors=None, overlay=False, virtual=True, program=READER, fortified=False):
        if not virtual:
            program = program.replace("event16", "event0")
        library, reader = self.build(bits, program, "reader")
        hooks, path = self.ring(virtual=virtual)
        env = dict(os.environ, LD_PRELOAD=str(library), FAKE_EVDEV_DIR=str(hooks))
        if not virtual:
            env["FAKE_EVDEV_MEMFD_PATHS"] = "0=" + str(path)
        if overlay:
            source = self.tmp / "overlay.c"
            source.write_text(OVERLAY_READ)
            overlay_library = self.tmp / "overlay.so"
            subprocess.run(["gcc", bits, "-shared", "-fPIC", "-o", str(overlay_library), str(source)], check=True)
            env["LD_PRELOAD"] = str(overlay_library) + ":" + str(library)
        command = [str(reader)] + (["fortified"] if fortified else [str(vectors)] if vectors else [])
        process = subprocess.Popen(command, stdin=subprocess.PIPE, stdout=subprocess.PIPE, env=env, text=True)
        self.addCleanup(process.kill)
        self.assertEqual(process.stdout.readline(), "ready\n")
        with open(path, "r+b") as ring:
            for i, (kind, code, value) in enumerate(((1, 304, 1), (3, 1, -32768), (0, 0, 0))):
                ring.seek(HEADER + (5 + i) * EVENT)
                ring.write(struct.pack("<qqHHi", 1700000000 + i, 250000, kind, code, value))
            ring.seek(16)
            ring.write(struct.pack("<Q", 8))
        output, _ = process.communicate("g", timeout=10)
        self.assertEqual(process.returncode, 0)
        return output

    def test_a_32_bit_guest_reads_the_64_bit_ring(self):
        self.assertEqual(self.read_through("-m32"),
                         "1700000000.250000 1 304 1\n1700000001.250000 3 1 -32768\n1700000002.250000 0 0 0\n")

    def test_a_64_bit_guest_reads_the_same_ring(self):
        self.assertEqual(self.read_through("-m64"),
                         "1700000000.250000 1 304 1\n1700000001.250000 3 1 -32768\n1700000002.250000 0 0 0\n")

    def test_a_fortified_guest_polls_and_reads_the_ring(self):
        self.assertEqual(self.read_through("-m64", virtual=False, fortified=True),
                         "1700000000.250000 1 304 1\n1700000001.250000 3 1 -32768\n1700000002.250000 0 0 0\n")

    def test_readv_reads_events_instead_of_the_backing_file(self):
        self.assertEqual(self.read_through("-m64", vectors=1),
                         "1700000000.250000 1 304 1\n1700000001.250000 3 1 -32768\n1700000002.250000 0 0 0\n")

    def test_readv_reads_the_original_controller_ring(self):
        self.assertEqual(self.read_through("-m64", vectors=1, virtual=False),
                         "1700000000.250000 1 304 1\n1700000001.250000 3 1 -32768\n1700000002.250000 0 0 0\n")

    def test_an_overlay_read_fallback_to_readv_reads_events_without_recursion(self):
        self.assertEqual(self.read_through("-m64", overlay=True),
                         "1700000000.250000 1 304 1\n1700000001.250000 3 1 -32768\n1700000002.250000 0 0 0\n")

    def test_readv_reads_event_aligned_vectors_and_skips_empty_ones(self):
        self.assertEqual(self.read_through("-m64", vectors=3),
                         "1700000000.250000 1 304 1\n1700000001.250000 3 1 -32768\n1700000002.250000 0 0 0\n")

    def test_a_32_bit_guest_reads_the_same_events_with_readv(self):
        self.assertEqual(self.read_through("-m32", vectors=1),
                         "1700000000.250000 1 304 1\n1700000001.250000 3 1 -32768\n1700000002.250000 0 0 0\n")

    def test_readv_preserves_nonblocking_errors_and_other_descriptors(self):
        library, probe = self.build("-m64", READV_CHECKS, "readv-checks")
        hooks, _ = self.ring()
        run = subprocess.run([str(probe)], capture_output=True, text=True, timeout=10,
                             env=dict(os.environ, LD_PRELOAD=str(library), FAKE_EVDEV_DIR=str(hooks)))
        self.assertEqual(run.returncode, 0, run.stderr)
        self.assertEqual(run.stdout, "ok\n")

    def test_readv_keyframes_handle_destination_faults_and_partial_progress(self):
        self.assertEqual(self.read_through("-m64", program=READV_DESTINATION_CHECKS), "ok\n")

    def test_readv_ring_events_handle_destination_faults_and_partial_progress(self):
        self.assertEqual(self.read_through("-m64", vectors=1, program=READV_DESTINATION_CHECKS), "ok\n")

    def test_a_32_bit_guest_handles_readv_destination_faults(self):
        self.assertEqual(self.read_through("-m32", program=READV_DESTINATION_CHECKS), "ok\n")

    def test_an_event_node_rejects_joydev_requests_so_sdl_reads_its_id(self):
        library, probe = self.build("-m64", PROBE, "probe")
        hooks, _ = self.ring()
        run = subprocess.run([str(probe)], capture_output=True, text=True, timeout=10,
                             env=dict(os.environ, LD_PRELOAD=str(library), FAKE_EVDEV_DIR=str(hooks)))
        self.assertEqual(run.returncode, 0, run.stderr)
        self.assertEqual(run.stdout, "JSIOCGNAME -1 EINVAL\n28de:11ff Microsoft X-Box 360 pad 0\n")

    def test_switch_pro_reports_nintendo_identity_to_steam(self):
        library, binary = self.build("-m64", PROBE.replace("event16", "event0"), "probe")
        _, env = self.pad_ring(6)
        run = subprocess.run([self.as_process(binary, "steam")], capture_output=True, text=True,
                             env=dict(env, LD_PRELOAD=str(library)), timeout=10)
        self.assertEqual(run.returncode, 0, run.stderr)
        self.assertIn("057e:2009 Nintendo Switch Pro Controller", run.stdout)

    def test_steam_switch_pro_button_order_and_snapshot(self):
        program = r"""
#include <errno.h>
#include <fcntl.h>
#include <linux/input.h>
#include <linux/joystick.h>
#include <stdio.h>
#include <unistd.h>
#define HAS(bits, n) ((bits)[(n)/8] & (1 << ((n)%8)))
int main(void) {
    int fd = open("/dev/input/event0", O_RDONLY | O_NONBLOCK);
    unsigned char keys[KEY_MAX/8+1] = {0}, axes[ABS_MAX/8+1] = {0}, down[sizeof(keys)] = {0};
    if (fd < 0 || ioctl(fd, EVIOCGBIT(EV_KEY, sizeof(keys)), keys) < 0 ||
        ioctl(fd, EVIOCGBIT(EV_ABS, sizeof(axes)), axes) < 0 ||
        ioctl(fd, EVIOCGKEY(sizeof(down)), down) < 0) return 1;
    struct input_absinfo info;
    if (ioctl(fd, EVIOCGABS(ABS_X), &info) < 0) return 2;
    if (HAS(keys, BTN_TL2)) {
        int triggers[] = {ABS_Z, ABS_RZ, ABS_BRAKE, ABS_GAS};
        for (int i = 0; i < 4; ++i)
            if (HAS(axes, triggers[i]) || ioctl(fd, EVIOCGABS(triggers[i]), &info) != -1 || errno != EINVAL)
                return 3;
    } else if (ioctl(fd, EVIOCGABS(ABS_Z), &info) < 0 || info.value != 128) return 4;
    int index = 0;
    for (int i = BTN_GAMEPAD; i <= KEY_MAX; ++i)
        if (HAS(keys, i)) printf("%d:%d%s ", index++, i, HAS(down, i) ? "*" : "");
    int js = open("/dev/input/js0", O_RDONLY | O_NONBLOCK);
    unsigned char axis_count, button_count;
    if (js < 0 || ioctl(js, JSIOCGAXES, &axis_count) < 0 ||
        ioctl(js, JSIOCGBUTTONS, &button_count) < 0) return 5;
    if (button_count != index || axis_count != (HAS(keys, BTN_TL2) ? 6 : 8)) return 6;
    printf("analog=%d\n", !!(HAS(axes, ABS_Z) || HAS(axes, ABS_BRAKE)));
    return 0;
}
"""
        library, binary = self.build("-m64", program, "buttons")
        ring, env = self.pad_ring(6)
        (Path(env["FAKE_EVDEV_DIR"]) / "js0").touch()
        data = bytearray(ring.read_bytes())
        struct.pack_into("<I6h", data, 40, (1 << 2) | (1 << 6) | (1 << 7), 0, 0, 0, 0, 127, 128)
        ring.write_bytes(data)
        for name, expected in (
            ("steam", "0:304 1:305 2:307 3:308* 4:309 5:310 6:311 7:312* 8:313 9:314* 10:315* 11:316 12:317 13:318 analog=0"),
            ("game", "0:304 1:305 2:307* 3:308 4:310 5:311 6:314* 7:315* 8:316 9:317 10:318 analog=1"),
        ):
            run = subprocess.run([self.as_process(binary, name)], capture_output=True, text=True,
                                 env=dict(env, LD_PRELOAD=str(library)), timeout=10)
            self.assertEqual(run.returncode, 0, run.stderr)
            self.assertEqual(run.stdout.strip(), expected)

    def test_switch_pro_reopens_event0_with_a_fresh_held_button_snapshot(self):
        program = r"""
#include <assert.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/input.h>
#include <poll.h>
#include <stdlib.h>
#include <unistd.h>

static void check_keys(int fd, int key, int held) {
    unsigned char down[KEY_MAX/8+1] = {0};
    assert(fd >= 0 && ioctl(fd, EVIOCGKEY(sizeof(down)), down) >= 0);
    assert(!!(down[BTN_X/8] & (1 << (BTN_X%8))) == (held && key == BTN_X));
    assert(!!(down[BTN_Y/8] & (1 << (BTN_Y%8))) == (held && key == BTN_Y));
}

static int open_pad(int key, int held) {
    int fd = open("/dev/input/event0", O_RDONLY | O_NONBLOCK);
    check_keys(fd, key, held);
    return fd;
}

static void disconnected(int fd) {
    struct input_event ev;
    struct input_id id;
    struct pollfd p = {fd, POLLIN, 0};
    assert(read(fd, &ev, sizeof(ev)) == -1 && errno == ENODEV);
    assert(poll(&p, 1, 0) == 1 && (p.revents & POLLHUP));
    assert(ioctl(fd, EVIOCGID, &id) == -1 && errno == ENODEV);
}

int main(int argc, char **argv) {
    int ring = open(argv[1], O_RDWR);
    off_t offset = atol(argv[2]);
    int second = open("/dev/input/event1", O_RDONLY | O_NONBLOCK);
    int xbox = open_pad(BTN_X, 1);
    unsigned int type = 0x80000006;
    assert(pwrite(ring, &type, sizeof(type), offset) == sizeof(type));
    disconnected(xbox);
    int pro = open_pad(BTN_Y, 1);
    check_keys(second, BTN_X, 1);
    unsigned int released = 0;
    assert(pwrite(ring, &released, sizeof(released), 40) == sizeof(released));
    check_keys(pro, BTN_Y, 0);
    type = 0x80000002;
    assert(pwrite(ring, &type, sizeof(type), offset) == sizeof(type));
    struct pollfd p = {pro, POLLIN, 0};
    assert(poll(&p, 1, 0) == 1 && (p.revents & POLLHUP));
    disconnected(pro);
    disconnected(xbox);
    check_keys(second, BTN_X, 1);
    close(open_pad(BTN_X, 0));
    return 0;
}
"""
        library, binary = self.build("-m64", program, "switch")
        ring, env = self.pad_ring(2)
        with ring.open("r+b") as data:
            data.seek(40)
            data.write(struct.pack("<I", 1 << 2))
        second = self.tmp / "ring1"
        shutil.copyfile(ring, second)
        (Path(env["FAKE_EVDEV_DIR"]) / "event1").touch()
        env["FAKE_EVDEV_MEMFD_PATHS"] += ";1=" + str(second)
        run = subprocess.run([self.as_process(binary, "steam"), str(ring), str(RING_SIZE + 44)],
                             env=dict(env, LD_PRELOAD=str(library)), capture_output=True, text=True, timeout=10)
        self.assertEqual(run.returncode, 0, run.stderr)

    def pad_ring(self, pad_type, triton_connected=False):
        hooks, ring = self.ring(virtual=False)
        data = bytearray(ring.read_bytes()) + bytearray(DECK_IMU + TRITON_BLOCK)
        struct.pack_into("<I", data, RING_SIZE + 44, 0x80000000 | pad_type)
        struct.pack_into("<II", data, RING_SIZE + DECK_IMU, TRITON_MAGIC, 1 if triton_connected else 0)
        ring.write_bytes(bytes(data))
        env = dict(os.environ, FAKE_EVDEV_DIR=str(hooks), FAKE_EVDEV_DECK="1", FAKE_EVDEV_TRITON="1",
                   FAKE_EVDEV_MEMFD_PATHS="0=" + str(ring))
        return ring, env

    def as_process(self, binary, name):
        named = self.tmp / name
        shutil.copy(binary, named)
        return str(named)

    def assert_opened_by_steam_and_remote_play_only(self, device, expected, env):
        library, probe = self.build("-m64", HIDRAW_PROBE, "hidraw-probe")
        env = dict(env, LD_PRELOAD=str(library))
        for name, want in (("steam", expected), ("streaming_client", expected), ("game", "refused\n")):
            with self.subTest(name=name):
                run = subprocess.run([self.as_process(probe, name), device], capture_output=True, text=True,
                                     timeout=10, env=env)
                self.assertEqual(run.returncode, 0, run.stderr)
                self.assertEqual(run.stdout, want)

    def test_watched_socket_poll_only_allocates_for_a_mixed_ring_set(self):
        probe = self.tmp / "socket_poll.cpp"
        probe.write_text(r"""
#include <cassert>
static int allocations;
void *operator new(size_t n) {
    ++allocations;
    if (void *p = malloc(n)) return p;
    throw std::bad_alloc();
}
void operator delete(void *p) noexcept { free(p); }
void operator delete(void *p, size_t) noexcept { free(p); }

int main() {
    int pair[2];
    assert(socketpair(AF_UNIX, SOCK_SEQPACKET, 0, pair) == 0);
    watch_fd(pair[0]);
    pollfd fds[] = {{pair[0], POLLIN, 0}, {pair[1], POLLIN, 0}, {pair[0], POLLIN, 0}};
    assert(poll(fds, 1, 0) == 0);
    allocations = 0;
    assert(poll(fds, 1, 0) == 0);
    assert(allocations == 0);
    assert(send(pair[1], "x", 1, 0) == 1);
    assert(poll(fds, 1, 0) == 1 && fds[0].revents == POLLIN);

    auto fake = std::make_shared<FakeController>();
    fake->closed = true;
    controller_map()[pair[1]] = fake;
    watch_fd(pair[1]);
    assert(poll(fds, 3, 0) == 3);
    assert(fds[0].revents == POLLIN && fds[1].revents == POLLNVAL && fds[2].revents == POLLIN);
    controller_map().erase(pair[1]);
    unwatch_fd(pair[1]);
    unwatch_fd(pair[0]);
    close(pair[0]);
    close(pair[1]);
}
""")
        binary = self.tmp / "socket_poll"
        subprocess.run(["g++", "-std=c++17", "-O2", "-Wno-attributes", "-pthread", "-include",
                        str(SOURCE), str(probe), "-ldl", "-o", str(binary)], check=True)
        subprocess.run([str(binary)], check=True, timeout=5)

    def test_a_blocked_poll_sleeps_until_the_pad_has_something(self):
        probe = self.tmp / "pad_wake.cpp"
        probe.write_text(r"""
#include <cassert>
#include <sys/resource.h>
#include <sys/wait.h>
#include <thread>
static FakeInputRingHeader *ring;
static uint64_t published;
static std::shared_ptr<FakeController> plug(int *fd) {
    auto fake = std::make_shared<FakeController>();
    fake->ring = static_cast<FakeInputRingHeader *>(mmap(nullptr, FAKE_INPUT_RING_SIZE, PROT_READ | PROT_WRITE,
                                                         MAP_SHARED | MAP_ANONYMOUS, -1, 0));
    fake->mapping_size = FAKE_INPUT_RING_SIZE;
    fake->needs_keyframe = false;
    ring = fake->ring;
    published = 0;
    *fd = open("/dev/null", O_RDWR | O_CLOEXEC);
    controller_map()[*fd] = fake;
    watch_fd(*fd);
    return fake;
}
static void publish_after(int ms) {
    usleep(ms * 1000);
    __atomic_store_n(&published, monotonic_us(), __ATOMIC_SEQ_CST);
    __atomic_add_fetch(&ring->write_seq, 1, __ATOMIC_SEQ_CST);
    ring_wake(ring);
}
// Publishes 10 ms after a poll has started to wait on the wake descriptor; a timed check would come about 40 ms later.
static void publish_to(FakeController *held) {
    while (!__atomic_load_n(&held->wake_claimed_by, __ATOMIC_SEQ_CST)) usleep(500);
    publish_after(10);
}
static long naps() {
    struct rusage use;
    assert(getrusage(RUSAGE_THREAD, &use) == 0);
    return use.ru_nvcsw;
}
int main() {
    config();
    int fd, extra[2];
    assert(pipe(extra) == 0);
    auto fake = plug(&fd);
    pollfd fds[] = {{fd, POLLIN, 0}, {extra[0], POLLIN, 0}};

    assert(poll(fds, 2, 0) == 0 && fake->wake_read < 0);
    long before = naps();
    uint64_t began = monotonic_us();
    assert(poll(fds, 2, 500) == 0);
    assert(monotonic_us() - began >= 499000 && fake->wake_read >= 0);
    assert(naps() - before < 20);

    int prompt = 0;
    for (int i = 0; i < 20; i++) {
        std::thread writer(publish_to, fake.get());
        assert(poll(fds, 2, -1) == 1 && fds[0].revents == POLLIN && !fds[1].revents);
        prompt += monotonic_us() - published < 10000;
        writer.join();
        fake->read_seq = ring->write_seq;
    }
    assert(prompt > 10);
    assert(poll(fds, 2, 60) == 0);

    std::thread other([&] { usleep(20000); assert(write(extra[1], "x", 1) == 1); });
    assert(poll(fds, 2, -1) == 1 && fds[1].revents == POLLIN && !fds[0].revents);
    other.join();
    char byte;
    assert(syscall(SYS_read, extra[0], &byte, 1) == 1);

    // Two threads on one pad both hear of an event.
    std::atomic<int> heard{0};
    std::atomic<int> inside{0};
    auto wait = [&] {
        pollfd p = {fd, POLLIN, 0};
        // Waits that time out show the thread got as far as blocking.
        assert(poll(&p, 1, 20) == 0);
        inside++;
        const long slept = naps();
        if (poll(&p, 1, 2000) == 1 && p.revents == POLLIN && naps() > slept) heard++;
    };
    std::thread one(wait), two(wait);
    while (inside < 2) usleep(1000);
    std::thread writer(publish_after, 50);
    one.join();
    two.join();
    writer.join();
    assert(heard == 2);
    fake->read_seq = ring->write_seq;

    // A thread that ends inside its poll gives the pad back.
    pthread_t ending;
    assert(pthread_create(&ending, nullptr, [](void *arg) -> void * {
        PadWakes wakes;
        assert(wakes.claim(*static_cast<std::shared_ptr<FakeController> *>(arg)));
        wakes.held.clear();
        syscall(SYS_exit, 0);
        return nullptr;
    }, &fake) == 0);
    while (!fake->wake_claimed_by || syscall(SYS_tgkill, getpid(), fake->wake_claimed_by, 0) == 0) usleep(1000);
    {
        PadWakes wakes;
        assert(wakes.claim(fake));
    }

    // The waiter thread does not follow a fork: the child lets go of the parent's and starts its own.
    fake->wake_sent = true;
    pid_t child = fork();
    if (child == 0) {
        if (fake->wake_read >= 0 || fake->wake_owner || fake.use_count() != 2) _exit(2);
        for (int i = 0, soon = 0; i < 9; i++) {
            std::thread late(publish_to, fake.get());
            pollfd p = {fd, POLLIN, 0};
            int ready = poll(&p, 1, 1000);
            soon += monotonic_us() - published < 10000;
            late.join();
            fake->read_seq = ring->write_seq;
            if (ready != 1 || fake->wake_owner != getpid() || (i == 8 && soon < 5)) _exit(1);
        }
        std::weak_ptr<FakeController> left = fake;
        fake.reset();
        close(fd);
        for (int i = 0; i < 100 && !left.expired(); i++) usleep(10000);
        _exit(left.expired() ? 0 : 3);
    }
    int status;
    assert(waitpid(child, &status, 0) == child && status == 0);
    fake->read_seq = ring->write_seq;

    // A pad that was withdrawn and came back is heard of again.
    uint64_t generation = fake->generation;
    std::thread withdraw([&] {
        while (!__atomic_load_n(&fake->wake_claimed_by, __ATOMIC_SEQ_CST)) usleep(500);
        std::lock_guard<std::recursive_mutex> guard(controller_mutex());
        published = monotonic_us();
        fake->generation = generation + 1;
    });
    // Only the worker can end this wait before its own check after 1000 ms.
    assert(poll(fds, 1, 5000) == 1 && fds[0].revents == POLLHUP);
    assert(monotonic_us() - published < 500000);
    withdraw.join();
    fake->generation = generation;
    prompt = 0;
    for (int i = 0; i < 9; i++) {
        std::thread writer(publish_to, fake.get());
        assert(poll(fds, 1, 2000) == 1 && fds[0].revents == POLLIN);
        prompt += monotonic_us() - published < 10000;
        writer.join();
        fake->read_seq = ring->write_seq;
    }
    assert(prompt > 4);

    // A program that closed the descriptors and reused their numbers keeps its files, and still gets its events.
    assert(poll(fds, 1, 100) == 0);
    int file = memfd_create("reused", 0);
    const int taken[] = {fake->wake_read, fake->wake_write};
    for (int number : taken) assert(syscall(SYS_dup3, file, number, 0) == number);
    std::thread again(publish_after, 20);
    assert(poll(fds, 1, 2000) == 1 && fds[0].revents == POLLIN);
    again.join();
    fake->read_seq = ring->write_seq;

    // Its next wait gets new ones, as it does in a session loaded from a save.
    assert(poll(fds, 1, 100) == 0);
    for (int number : taken) assert(fake->wake_read != number && fake->wake_write != number);
    prompt = 0;
    for (int i = 0; i < 9; i++) {
        std::thread writer(publish_to, fake.get());
        assert(poll(fds, 1, 2000) == 1 && fds[0].revents == POLLIN);
        prompt += monotonic_us() - published < 10000;
        writer.join();
        fake->read_seq = ring->write_seq;
    }
    assert(prompt > 4);
    std::weak_ptr<FakeController> reused = fake;
    fake.reset();
    close(fd);
    for (int i = 0; i < 100 && !reused.expired(); i++) usleep(10000);
    assert(reused.expired());
    struct stat st;
    for (int number : taken) assert(fstat(number, &st) == 0 && S_ISREG(st.st_mode) && st.st_size == 0);

    int second;
    auto unplugged = plug(&second);
    pollfd gone = {second, POLLIN, 0};
    std::thread leave([&] {
        usleep(60000);
        published = monotonic_us();
        __atomic_add_fetch(&ring->generation, 1, __ATOMIC_SEQ_CST);
    });
    assert(poll(&gone, 1, 2000) == 1 && gone.revents == POLLHUP);
    assert(monotonic_us() - published < 250000);
    leave.join();

    // A second event that lands while the first one's signal is being read is still heard of.
    int fourth;
    auto busy = plug(&fourth);
    PadWakes direct;
    assert(direct.claim(busy));
    std::atomic<uint64_t> read_to{ring_write_seq(ring)};
    std::thread pairs([&] {
        for (int i = 0; i < 5000; i++) {
            for (int event = 0; event < 2; event++) {
                __atomic_add_fetch(&ring->write_seq, 1, __ATOMIC_SEQ_CST);
                ring_wake(ring);
                for (volatile int spin = 0; spin < i % 100 * 40; spin = spin + 1) {}
            }
            while (read_to != ring_write_seq(ring)) sched_yield();
        }
    });
    const uint64_t end = read_to + 10000;
    while (read_to != end) {
        pollfd p = {busy->wake_read, POLLIN, 0};
        assert(syscall(SYS_poll, &p, 1, 5000) == 1);
        drain_pad_wake(*busy);
        read_to = ring_write_seq(ring);
    }
    pairs.join();
    direct.release();

    int third;
    auto closing = plug(&third);
    std::weak_ptr<FakeController> left = closing;
    pollfd last = {third, POLLIN, 0};
    assert(poll(&last, 1, 30) == 0 && closing->wake_read >= 0);
    closing.reset();
    close(third);
    for (int i = 0; i < 100 && !left.expired(); i++) usleep(10000);
    assert(left.expired());
}
""")
        binary = self.tmp / "pad_wake"
        subprocess.run(["g++", "-std=c++17", "-O2", "-Wno-attributes", "-pthread", "-include",
                        str(SOURCE), str(probe), "-ldl", "-o", str(binary)], check=True)
        subprocess.run([str(binary)], check=True, timeout=20)

    def test_stalled_pad_resumes_after_one_raw_read_without_growing_the_queue(self):
        probe = self.tmp / "stalled.cpp"
        probe.write_text(r"""
#include <cassert>
int main() {
    int pair[2];
    assert(socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0, pair) == 0);
    DeckHidraw pad;
    pad.peer = pair[1];
    int requested = DECK_REPORT_BYTES * 4;
    assert(setsockopt(pad.peer, SOL_SOCKET, SO_SNDBUF, &requested, sizeof(requested)) == 0);
    auto limit = [&] {
        int size;
        socklen_t len = sizeof(size);
        assert(getsockopt(pad.peer, SOL_SOCKET, SO_SNDBUF, &size, &len) == 0);
        return size;
    };
    int original = limit();
    uint8_t packet[DECK_REPORT_BYTES] = {};
    int queued = 0;
    while (send(pad.peer, packet, sizeof(packet), MSG_DONTWAIT) >= 0) ++queued;
    assert(errno == EAGAIN && queued > 1);
    assert(wait_for_report_space(pad.peer) == ReportWait::Timeout);
    assert(limit() == original);

    int reader = dup(pair[0]);
    assert(reader >= 0);
    close(pair[0]);
    assert(syscall(SYS_read, reader, packet, sizeof(packet)) == sizeof(packet));
    assert(wait_for_report_space(pad.peer) == ReportWait::Ready);
    assert(limit() == original);
    packet[0] = 42;
    assert(send_pad_report(pad, packet, sizeof(packet), false, 0, 1));
    assert(send(pad.peer, packet, sizeof(packet), MSG_DONTWAIT) == -1 && errno == EAGAIN);
    for (int i = 1; i <= queued; ++i) {
        assert(recv(reader, packet, sizeof(packet), MSG_DONTWAIT) == sizeof(packet));
        assert(packet[0] == (i == queued ? 42 : 0));
    }
    close(reader);
    assert(wait_for_report_space(pad.peer) == ReportWait::Closed);
}
""")
        binary = self.tmp / "stalled"
        subprocess.run(["g++", "-std=c++17", "-O2", "-Wno-attributes", "-pthread", "-include",
                        str(SOURCE), str(probe), "-ldl", "-o", str(binary)], check=True)
        subprocess.run([str(binary)], check=True, timeout=5)

    def test_quiet_wait_detects_publication_before_sleep_and_wakes_all_readers(self):
        probe = self.tmp / "wait.cpp"
        probe.write_text(r"""
#include <cassert>
#include <thread>
int main() {
    DeckHidraw pad;
    QuietReports quiet(8, 24, 30, 44, 16);
    quiet.sent_us = monotonic_us();
    assert(!deck_imu(pad));
    assert(!wait_quiet_report(nullptr, 0, quiet));
    DeckImu imu{};
    assert(!wait_quiet_report(&imu, -1, quiet));
    imu.report_signal = 2;
    assert(wait_quiet_report(&imu, 1, quiet) && errno == EAGAIN);
    std::atomic<int> parked{0};
    auto reader = [&] {
        for (;;) {
            QuietReports cycle = quiet;
            cycle.sent_us = monotonic_us();
            int signal = __atomic_load_n(&imu.report_signal, __ATOMIC_ACQUIRE);
            if (signal < 0) break;
            ++parked;
            assert(wait_quiet_report(&imu, signal, cycle));
        }
    };
    std::thread first(reader), second(reader);
    while (parked < 2) std::this_thread::yield();
    int woken = 0;
    for (int i = 0; i < 2000 && woken != 2; ++i) {
        usleep(1000);
        woken = syscall(SYS_futex, &imu.report_signal, FUTEX_WAKE, INT_MAX, nullptr, nullptr, 0);
    }
    assert(woken == 2);
    __atomic_store_n(&imu.report_signal, -2, __ATOMIC_RELEASE);
    syscall(SYS_futex, &imu.report_signal, FUTEX_WAKE, INT_MAX, nullptr, nullptr, 0);
    first.join();
    second.join();
    quiet.sent_us = monotonic_us() - QuietReports::KEEPALIVE_US;
    assert(wait_quiet_report(&imu, 2, quiet));
}
""")
        binary = self.tmp / "wait"
        subprocess.run(["g++", "-std=c++17", "-O2", "-Wno-attributes", "-pthread", "-include",
                        str(SOURCE), str(probe), "-ldl", "-o", str(binary)], check=True)
        subprocess.run([str(binary)], check=True, timeout=5)

    def test_the_steam_pad_loop_waits_for_a_report_only_while_every_pad_rests(self):
        probe = self.tmp / "steam_loop.cpp"
        probe.write_text(r"""
#include <cassert>
#include <thread>
static int pads[2], peers[2], plain;
static void check(int fd) {
    struct pollfd p = {fd, POLLIN, 0};
    char byte;
    if (poll(&p, 1, 0) > 0) assert(recv(fd, &byte, 1, 0) >= 0);
}
enum Turn { Plain, Scans, SkipsPad, PollsBoth, UsesPpoll };
static int turns(int ms, Turn turn = Plain, int sleep_us = 2000) {
    int n = 0;
    uint64_t scan = 0;
    for (uint64_t end = monotonic_us() + ms * 1000ull; monotonic_us() < end; n++) {
        check(pads[0]);
        if (turn != SkipsPad || n % 2) check(pads[1]);
        if (turn == Scans && monotonic_us() - scan > 100000) {
            check(plain);
            scan = monotonic_us();
        }
        if (turn == PollsBoth) {
            struct pollfd both[2] = {{pads[0], POLLIN, 0}, {pads[1], POLLIN, 0}};
            poll(both, 2, 0);
        }
        if (turn == UsesPpoll) {
            struct pollfd p = {plain, POLLIN, 0};
            struct timespec none = {};
            ppoll(&p, 1, &none, nullptr);
        }
        struct timespec wait = {0, sleep_us * 1000L};
        if (n / 8 % 2) usleep(sleep_us);
        else nanosleep(&wait, nullptr);
    }
    return n;
}
int main() {
    for (int i = 0; i < 2; i++) {
        int pair[2];
        assert(!socketpair(AF_UNIX, SOCK_SEQPACKET, 0, pair));
        pads[i] = pair[0];
        peers[i] = pair[1];
        deck_map()[pair[0]] = std::make_shared<DeckHidraw>();
        watch_fd(pair[0]);
    }
    int pair[2];
    assert(!socketpair(AF_UNIX, SOCK_SEQPACKET, 0, pair));
    plain = pair[0];

    assert(turns(500) > 100);
    turns(1700);
    int rest = turns(1000);
    assert(rest > 30 && rest < 90);

    std::thread keepalive([] {
        for (int i = 0; i < 20; i++) { sleep_us(100000); assert(send(peers[0], "k", 1, 0) == 1); }
    });
    int kept = turns(1900);
    keepalive.join();
    assert(kept < 220);
    turns(2300);

    uint64_t fastest = UINT64_MAX;
    for (int attempt = 0; attempt < 10 && fastest >= 12000; attempt++) {
        std::thread press([] { sleep_us(5000); assert(send(peers[1], "p", 1, 0) == 1); });
        check(pads[0]);
        check(pads[1]);
        uint64_t began = monotonic_us();
        usleep(2000);
        struct pollfd p = {pads[1], POLLIN, 0};
        bool ready = poll(&p, 1, 0) == 1;
        uint64_t woke = monotonic_us();
        press.join();
        if (ready) fastest = std::min(fastest, woke - began);
        // Polling this report a second time would count as pad activity and end the rest.
        char byte;
        (void)recv(pads[1], &byte, 1, MSG_DONTWAIT);
        turns(200);
    }
    assert(fastest < 12000);

    std::atomic<bool> stop{false};
    std::thread used([&] { while (!stop) { send(peers[0], "r", 1, MSG_DONTWAIT); sleep_us(4000); } });
    turns(100);
    assert(turns(500) > 100);
    stop = true;
    used.join();
    assert(turns(1000) > 200);
    turns(1200);
    assert(turns(500) < 50);

    int scans = turns(1000, Scans);
    assert(scans > 30 && scans < 110);
    assert(turns(500, PollsBoth) > 100);
    assert(turns(500, UsesPpoll) > 100);
    assert(turns(200) < 30);

    signal(SIGUSR1, [](int) {});
    pthread_t self = pthread_self();
    for (int call = 0; call < 2; call++) {
        int result = 0, error = 0;
        struct timespec left = {9, 9};
        for (int attempt = 0; attempt < 10 && result == 0; attempt++) {
            std::atomic<bool> returned{false};
            std::thread interrupt([&] {
                for (int i = 0; i < 1000 && !returned; i++) { sleep_us(1000); pthread_kill(self, SIGUSR1); }
            });
            check(pads[0]);
            check(pads[1]);
            struct timespec wait = {0, 4000000};
            result = call ? usleep(4000) : nanosleep(&wait, &left);
            error = errno;
            returned = true;
            interrupt.join();
            turns(50);
        }
        assert(result == -1 && error == EINTR);
        assert(call || (left.tv_sec == 0 && left.tv_nsec <= 4000000));
    }

    uint64_t shortest = UINT64_MAX;
    for (int attempt = 0; attempt < 5 && shortest >= 12000; attempt++) {
        check(pads[0]);
        check(pads[1]);
        struct timespec whole = {1, 0}, brief = {0, 2000000};
        nanosleep(&whole, nullptr);
        uint64_t alone = monotonic_us();
        nanosleep(&brief, nullptr);
        shortest = std::min(shortest, monotonic_us() - alone);
        turns(2200);
    }
    assert(shortest < 12000);

    send_vibration(1, 1, 1, 0);
    assert(turns(500) > 100);
    turns(1600);
    turns(50);
    uint64_t began = monotonic_us();
    turns(1, Plain, 30000);
    assert(monotonic_us() - began >= 30000);

    assert(turns(500, SkipsPad) > 40);
    turns(2200);
    close(peers[0]);
    int closed = turns(500);
    assert(closed > 50 && closed < 400);
}
""")
        binary = self.tmp / "steam"
        subprocess.run(["g++", "-std=c++17", "-O2", "-Wno-attributes", "-pthread", "-include",
                        str(SOURCE), str(probe), "-ldl", "-o", str(binary)], check=True)
        env = dict(os.environ, FAKE_EVDEV_DECK="1", FAKE_EVDEV_DIR=str(self.tmp), FAKE_EVDEV_IDLE_POLL_MS="16")
        subprocess.run([str(binary)], check=True, timeout=60, env=env)

    def test_a_pad_at_rest_sends_only_keepalives_and_anything_held_keeps_the_full_rate(self):
        probe = self.tmp / "quiet.cpp"
        probe.write_text(r"""
#include <cassert>
static QuietReports deck_quiet() { return QuietReports(8, 24, 30, 44, 16); }
static QuietReports touch_quiet() { return QuietReports(0, 28, 34, 40, 33); }

static int sends(QuietReports &quiet, const uint8_t *report, size_t size, bool rest, uint64_t &now, uint64_t until,
                 uint32_t *packet = nullptr, size_t noise_at = 0, int noise = 0) {
    int sent = 0, tick = 0;
    uint8_t copy[64];
    memcpy(copy, report, size);
    for (; now < until; now += 4000, tick++) {
        if (packet) put32(copy + 4, ++*packet);
        if (noise)
            for (int i = 0; i < 3; i++)
                put16(copy + noise_at + i * 2, static_cast<int16_t>(QuietReports::axis(report + noise_at + i * 2) +
                                                                    ((tick + i) % 3 - 1) * noise));
        if (!quiet.skip(copy, size, rest, now)) sent++;
    }
    return sent;
}

int main() {
    int32_t axes[8] = {};
    DeckExtras extras;
    uint8_t rest[DECK_REPORT_BYTES];
    build_deck_report(rest, 1, 0, axes, extras);
    assert(deck_report_at_rest(rest));

    QuietReports quiet = deck_quiet();
    uint64_t now = 10000000;
    uint32_t packet = 0;
    assert(sends(quiet, rest, sizeof(rest), true, now, now + 1000000, &packet) == 250);
    int idle = sends(quiet, rest, sizeof(rest), true, now, now + 1000000, &packet);
    assert(idle >= 9 && idle <= 11);

    uint8_t pressed[DECK_REPORT_BYTES];
    build_deck_report(pressed, 1, 1, axes, extras);
    assert(!deck_report_at_rest(pressed));
    assert(!quiet.skip(pressed, sizeof(pressed), false, now + 4000));
    now += 4000;
    assert(sends(quiet, pressed, sizeof(pressed), false, now, now + 3000000) == 750);

    // A still device on a desk: gyro jittering 5 counts around zero, accelerometer 16 counts around gravity.
    extras.accel[1] = 16384;
    uint8_t desk[DECK_REPORT_BYTES];
    build_deck_report(desk, 1, 0, axes, extras);
    QuietReports noisy = deck_quiet();
    now = 10000000;
    assert(sends(noisy, desk, sizeof(desk), true, now, now + 1000000, nullptr, 30, 5) == 250);
    idle = sends(noisy, desk, sizeof(desk), true, now, now + 1000000, nullptr, 30, 5);
    assert(idle >= 9 && idle <= 11);
    idle = sends(noisy, desk, sizeof(desk), true, now, now + 1000000, nullptr, 24, 16);
    assert(idle >= 9 && idle <= 11);

    uint8_t turning[DECK_REPORT_BYTES];
    extras.gyro[2] = 20;
    build_deck_report(turning, 1, 0, axes, extras);
    assert(deck_report_at_rest(turning));
    noisy.skip(turning, sizeof(turning), true, now += 4000);
    idle = sends(noisy, desk, sizeof(desk), true, now, now + 1000000);
    assert(idle >= 9 && idle <= 11);

    // Half a degree a second stays under the per-sample limit but adds up to a quarter degree within half a second.
    extras.gyro[2] = 9;
    build_deck_report(turning, 1, 0, axes, extras);
    assert(sends(noisy, turning, sizeof(turning), true, now, now + 500000) > 5);
    assert(sends(noisy, turning, sizeof(turning), true, now, now + 1000000) == 250);
    extras.gyro[2] = 0;
    sends(noisy, desk, sizeof(desk), true, now, now + 2000000);
    extras.gyro[2] = 40;
    build_deck_report(turning, 1, 0, axes, extras);
    assert(!noisy.skip(turning, sizeof(turning), true, now += 4000));
    extras.gyro[2] = 0;
    sends(noisy, desk, sizeof(desk), true, now, now + 2000000);
    extras.accel[0] = 400;
    uint8_t tilted[DECK_REPORT_BYTES];
    build_deck_report(tilted, 1, 0, axes, extras);
    assert(!noisy.skip(tilted, sizeof(tilted), true, now += 4000));
    extras.accel[0] = 0;
    extras.accel[1] = 0;

    axes[2] = 1;
    uint8_t stick[DECK_REPORT_BYTES];
    build_deck_report(stick, 1, 0, axes, extras);
    assert(!deck_report_at_rest(stick));
    axes[2] = 0;
    axes[4] = 255;
    build_deck_report(stick, 1, 0, axes, extras);
    assert(!deck_report_at_rest(stick));
    axes[4] = 0;
    extras.pads[1] = 7;
    build_deck_report(stick, 1, 0, axes, extras);
    assert(!deck_report_at_rest(stick));
    extras.pads[1] = 0;

    uint8_t touch[TOUCH_REPORT_BYTES] = {};
    QuietReports fingers = touch_quiet();
    now = 10000000;
    sends(fingers, touch, sizeof(touch), zero_bytes(touch, 28), now, now + 1000000);
    idle = sends(fingers, touch, sizeof(touch), zero_bytes(touch, 28), now, now + 1000000, nullptr, 34, 10);
    assert(idle >= 9 && idle <= 11);
    touch[17] = 3;
    assert(!zero_bytes(touch, 28));
    assert(sends(fingers, touch, sizeof(touch), zero_bytes(touch, 28), now, now + 2000000) == 500);
}
""")
        binary = self.tmp / "quiet"
        subprocess.run(["g++", "-std=c++17", "-O2", "-Wno-attributes", "-pthread", "-include",
                        str(SOURCE), str(probe), "-ldl", "-o", str(binary)], check=True)
        subprocess.run([str(binary)], check=True, timeout=5)

    def test_the_deck_pad_opens_in_steam_and_its_remote_play_client_only(self):
        _, env = self.pad_ring(PAD_TYPE_DECK)
        self.assert_opened_by_steam_and_remote_play_only("/dev/hidraw16", "28de:1205 report 01\n", env)

    def test_the_steam_controller_pad_opens_in_steam_and_its_remote_play_client_only(self):
        _, env = self.pad_ring(PAD_TYPE_STEAM)
        self.assert_opened_by_steam_and_remote_play_only("/dev/hidraw19", "28de:1302 report 42\n", env)

    def test_paired_steam_controller_with_builtin_pad_and_slot_zero_hidden(self):
        ring, env = self.pad_ring(PAD_TYPE_DECK, triton_connected=True)
        env.pop("FAKE_EVDEV_DECK")
        env.pop("FAKE_EVDEV_MEMFD_PATHS")
        env["FAKE_EVDEV_TRITON_RING"] = str(ring)
        (Path(env["FAKE_EVDEV_DIR"]) / "event0").unlink()
        self.assert_opened_by_steam_and_remote_play_only("/dev/hidraw18", "28de:1303 report 45\n", env)
        library, probe = self.build("-m64", HIDRAW_PROBE, "no-builtin-probe")
        env["LD_PRELOAD"] = str(library)
        for path in ("/dev/hidraw16", "/dev/hidraw19", "/dev/hidraw20", "/dev/hidraw21"):
            with self.subTest(path=path):
                run = subprocess.run([self.as_process(probe, "steam"), path], capture_output=True,
                                     text=True, timeout=10, env=env)
                self.assertEqual(run.returncode, 0, run.stderr)
                self.assertEqual(run.stdout, "refused\n")
        data = bytearray(ring.read_bytes())
        struct.pack_into("<I", data, RING_SIZE + DECK_IMU + 4, 0)
        ring.write_bytes(data)
        run = subprocess.run([self.as_process(probe, "steam"), "/dev/hidraw18"], capture_output=True,
                             text=True, timeout=10, env=env)
        self.assertEqual(run.returncode, 0, run.stderr)
        self.assertEqual(run.stdout, "refused\n")

    def test_the_touch_controller_opens_in_steam_and_its_remote_play_client_only(self):
        _, env = self.pad_ring(PAD_TYPE_DECK)
        touch = self.tmp / "touchctl"
        data = bytearray(TOUCH_RING_SIZE)
        struct.pack_into("<I", data, 0, TOUCH_MAGIC)
        struct.pack_into("<I", data, 56, 1)
        touch.write_bytes(bytes(data))
        env["FAKE_TOUCHCTL_RING"] = str(touch)
        self.assert_opened_by_steam_and_remote_play_only("/dev/hidraw17", "0000:11fb report 00\n", env)

    def ask_paired_controller(self, probes, locks_unavailable=False, held=False, count=200):
        library, probe = self.build("-m64", FEATURE_PROBE, "feature-probe")
        ring, env = self.pad_ring(PAD_TYPE_DECK, triton_connected=True)
        env["LD_PRELOAD"] = str(library)
        lock = Path(env["FAKE_EVDEV_DIR"]) / ".triton-feature.lock"
        if locks_unavailable:
            lock.mkdir()
        holder = open(lock, "w") if held else None
        if holder:
            self.addCleanup(holder.close)
            fcntl.flock(holder, fcntl.LOCK_EX)
        block = RING_SIZE + DECK_IMU
        stop = threading.Event()

        def controller():
            with open(ring, "r+b") as f, mmap.mmap(f.fileno(), 0) as shared:
                served = 0
                while not stop.is_set():
                    request = struct.unpack_from("<Q", shared, block + 168)[0]
                    if request == served:
                        time.sleep(0.0001)
                        continue
                    report_id = struct.unpack_from("<I", shared, block + 184)[0]
                    struct.pack_into("<i", shared, block + 188, 2)
                    struct.pack_into("<BB", shared, block + 192, report_id, report_id)
                    struct.pack_into("<Q", shared, block + 176, request)
                    served = request

        thread = threading.Thread(target=controller)
        thread.start()
        try:
            runs = [subprocess.Popen([self.as_process(probe, name), report_id, str(count)], stdout=subprocess.PIPE,
                                     text=True, env=env)
                    for name, report_id in probes]
            outputs = [run.communicate(timeout=60)[0] for run in runs]
        finally:
            stop.set()
            thread.join()
        self.assertEqual([run.returncode for run in runs], [0] * len(probes))
        return outputs

    def test_steam_and_its_remote_play_client_take_turns_with_the_paired_controllers_features(self):
        outputs = self.ask_paired_controller((("steam", "0x11"), ("streaming_client", "0x22")))
        self.assertEqual(outputs, ["0 wrong\n", "0 wrong\n"])

    def test_without_the_lock_only_steam_asks_the_paired_controller(self):
        outputs = self.ask_paired_controller((("steam", "0x11"), ("streaming_client", "0x22")), locks_unavailable=True)
        self.assertEqual(outputs, ["0 wrong\n", "200 wrong\n"])

    def test_a_stopped_lock_holder_does_not_stall_steam_or_its_remote_play_client(self):
        started = time.monotonic()
        outputs = self.ask_paired_controller((("steam", "0x11"), ("streaming_client", "0x22")), held=True, count=3)
        self.assertEqual(outputs, ["3 wrong\n", "3 wrong\n"])
        self.assertLess(time.monotonic() - started, 20)

    def test_steam_turning_motion_off_leaves_it_on_for_its_remote_play_client(self):
        library, probe = self.build("-m64", IMU_MODE_PROBE, "imu-mode-probe")
        ring, env = self.pad_ring(PAD_TYPE_DECK)
        env["LD_PRELOAD"] = str(library)
        pids = {}
        for name, mode in (("steam", "0x18"), ("streaming_client", "0x18"), ("steam", "0x00")):
            run = subprocess.Popen([self.as_process(probe, name), mode], env=env)
            self.assertEqual(run.wait(timeout=10), 0)
            pids[name] = run.pid
        data = ring.read_bytes()
        self.assertEqual(struct.unpack_from("<I", data, RING_SIZE + 4)[0], 0x80000000)
        self.assertEqual(struct.unpack_from("<II", data, RING_SIZE + 52), (0x80000018, pids["streaming_client"]))

    def test_triton_disconnect_keeps_ring_mapped_until_fd_closes(self):
        library, probe = self.build("-m64", TRITON_DISCONNECT_PROBE, "triton-disconnect-probe")
        ring, env = self.pad_ring(PAD_TYPE_DECK, triton_connected=True)
        env["LD_PRELOAD"] = str(library)
        block = RING_SIZE + DECK_IMU
        stop = threading.Event()

        def controller():
            with open(ring, "r+b") as f, mmap.mmap(f.fileno(), 0) as shared:
                served = 0
                while not stop.is_set():
                    request = struct.unpack_from("<Q", shared, block + 168)[0]
                    if request == served:
                        time.sleep(0.0005)
                        continue
                    report_id = struct.unpack_from("<I", shared, block + 184)[0]
                    struct.pack_into("<i", shared, block + 188, 2)
                    struct.pack_into("<BB", shared, block + 192, report_id, report_id)
                    struct.pack_into("<Q", shared, block + 176, request)
                    served = request

        thread = threading.Thread(target=controller)
        thread.start()
        try:
            run = subprocess.Popen([self.as_process(probe, "steam")], stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                                   text=True, env=env)
            self.assertEqual(run.stdout.readline(), "opened\n")
            with open(ring, "r+b") as f, mmap.mmap(f.fileno(), 0) as shared:
                struct.pack_into("<I", shared, block + 4, 0)
            rest, err = run.communicate(timeout=15)
        finally:
            stop.set()
            thread.join()
        self.assertEqual(run.returncode, 0, err)
        self.assertEqual(rest, "ok\n")


if __name__ == "__main__":
    unittest.main()
