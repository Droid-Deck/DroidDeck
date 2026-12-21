// Part of libddnatv-hook.so, included by ddnatv-hook.c (one translation unit, so the
// parts share their static functions and are built with the same command as before).
//
// Statically linked programs: their seccomp-blocked system calls are patched before they run.

// ---- Static programs ----------------------------------------------------------------------
// A statically linked program (gcc -static) carries its own copy of glibc, whose system calls the
// preloaded hook never sees. The ones Android's seccomp filter answers with SIGSYS therefore kill it:
// set_robust_list at start-up, clone3 for every thread, rseq, and the others the hook's SIGSYS
// handler catches for dynamic programs. Before such a program runs, The native userland patches those call sites
// in its file to what that handler answers (0 for set_robust_list and the set*id family, -ENOSYS,
// which glibc falls back from, for the rest), as scripts/patch-bootstrap-ld.py does to the rootfs
// ld.so and libc at build time. The scanning is a pure function over a buffer, so tests/native can
// check it against the script.

#define DDNATV_STATIC_WINDOW 16 // instructions between "mov x8, #nr" and its "svc #0"

// AArch64: what the SIGSYS handler answers for syscall `nr`: 1 for 0, 2 for -ENOSYS, 0 to leave it.
// set_robust_list keeps the script's no-op (x0 then holds its non-error first argument).
static int a64_blocked_syscall(unsigned int nr) {
    switch (nr) {
    case 99: // set_robust_list
        return 3;
    case 100: // get_robust_list
    case 143: case 144: case 145: case 146: case 147: case 149: // setregid setgid setreuid setuid setresuid setresgid
    case 151: case 152: case 159: // setfsuid setfsgid setgroups
        return 1;
    case 97: case 217: case 218: case 219: // unshare add_key request_key keyctl
    case 268: case 277: case 280: case 293: // setns seccomp bpf rseq
        return 2;
    default:
        return (nr >= 424 && nr < 512) ? 2 : 0; // newer than Android's filter (clone3, close_range, ...)
    }
}

static uint32_t rd32(const unsigned char *p) { return (uint32_t)p[0] | ((uint32_t)p[1] << 8) | ((uint32_t)p[2] << 16) | ((uint32_t)p[3] << 24); }
static uint16_t rd16(const unsigned char *p) { return (uint16_t)(p[0] | (p[1] << 8)); }
static void wr32(unsigned char *p, uint32_t v) { p[0] = v & 0xff; p[1] = (v >> 8) & 0xff; p[2] = (v >> 16) & 0xff; p[3] = (v >> 24) & 0xff; }
static void wr16(unsigned char *p, uint16_t v) { p[0] = v & 0xff; p[1] = (v >> 8) & 0xff; }

// An AArch64 instruction that ends the search for the "svc #0" of a "mov x8, #nr": a branch, another
// svc, or anything with x8 in its first register field (another write to x8, most likely).
static int a64_ends_syscall_window(uint32_t insn) {
    if ((insn & 0x1f) == 8) return 1;
    if ((insn & 0xffe0001f) == 0xd4000001u) return 1;  // svc #imm
    if ((insn & 0x7c000000u) == 0x14000000u) return 1; // b, bl
    if ((insn & 0xff000010u) == 0x54000000u) return 1; // b.cond
    if ((insn & 0x7e000000u) == 0x34000000u) return 1; // cbz, cbnz
    if ((insn & 0x7e000000u) == 0x36000000u) return 1; // tbz, tbnz
    if ((insn & 0xfe000000u) == 0xd6000000u) return 1; // br, blr, ret
    return 0;
}

static size_t a64_patch_seccomp_syscalls(unsigned char *data, size_t start, size_t end) {
    size_t patched = 0;
    start = (start + 3) & ~(size_t)3;
    for (size_t pos = start; pos + 4 <= end; pos += 4) {
        uint32_t insn = rd32(data + pos);
        // movz x8, #nr / movz w8, #nr
        if ((insn & 0x7fe0001fu) != 0x52800008u) continue;
        int result = a64_blocked_syscall((insn >> 5) & 0xffff);
        if (!result) continue;
        for (size_t s = pos + 4, i = 0; s + 4 <= end && i < DDNATV_STATIC_WINDOW; s += 4, i++) {
            uint32_t next = rd32(data + s);
            if (next == 0xd4000001u) { // svc #0
                wr32(data + s, result == 3 ? 0xd503201fu  /* nop */
                             : result == 1 ? 0xd2800000u  /* mov x0, #0 */
                                           : 0x928004a0u); /* mov x0, #-38 */
                patched++;
                break;
            }
            if (a64_ends_syscall_window(next)) break;
        }
    }
    return patched;
}

// 32-bit ARM: the three calls glibc makes on its own, with the exact patterns of the script
// (ARM mode, Thumb-2 with r7, and Thumb-2 through __libc_do_syscall with r12).
static long thumb_bl_target(const unsigned char *data, size_t size, size_t off) {
    if (off + 4 > size) return -1;
    uint16_t hw1 = rd16(data + off), hw2 = rd16(data + off + 2);
    if ((hw1 & 0xf800) != 0xf000 || (hw2 & 0xd000) != 0xd000) return -1;
    long s = (hw1 >> 10) & 1;
    long imm10 = hw1 & 0x3ff;
    long j1 = (hw2 >> 13) & 1, j2 = (hw2 >> 11) & 1;
    long imm11 = hw2 & 0x7ff;
    long i1 = (j1 ^ s) ^ 1, i2 = (j2 ^ s) ^ 1;
    long imm25 = (s << 24) | (i1 << 23) | (i2 << 22) | (imm10 << 12) | (imm11 << 1);
    if (s) imm25 -= (1L << 25);
    return (long)off + 4 + imm25;
}

static size_t arm_patch_seccomp_syscalls(unsigned char *data, size_t start, size_t end) {
    static const struct { uint32_t movw_r7; uint32_t repl; } arm[] = {
        { 0xe3007152u, 0xe320f000u }, // movw r7, #338 (set_robust_list) -> nop
        { 0xe30071b3u, 0xe3e00025u }, // movw r7, #435 (clone3) -> mvn r0, #37
        { 0xe300718eu, 0xe3e00025u }, // movw r7, #398 (rseq) -> mvn r0, #37
    };
    static const struct { uint16_t hw1, hw2; int nop_only; } thumb_r7[] = {
        { 0xf240, 0x1752, 1 }, // movw r7, #338
        { 0xf240, 0x17b3, 0 }, // movw r7, #435
        { 0xf240, 0x178e, 0 }, // movw r7, #398
    };
    static const struct { uint16_t hw1, hw2; uint16_t repl1, repl2; } thumb_r12[] = {
        { 0xf44f, 0x7ca9, 0xf04f, 0x0000 }, // mov.w r12, #338 -> mov.w r0, #0
        { 0xf44f, 0x7cc7, 0xf06f, 0x0025 }, // mov.w r12, #398 -> mvn.w r0, #37
        { 0xf240, 0x1cb3, 0xf06f, 0x0025 }, // movw r12, #435 -> mvn.w r0, #37
    };
    static const unsigned char do_syscall_stub[6] = { 0x80, 0xb5, 0x67, 0x46, 0x00, 0xdf };
    size_t patched = 0;

    size_t a4 = (start + 3) & ~(size_t)3, e4 = end & ~(size_t)3;
    for (size_t pos = a4; pos + 4 < e4; pos += 4) {
        uint32_t insn = rd32(data + pos);
        for (size_t k = 0; k < sizeof(arm) / sizeof(arm[0]); k++) {
            if (insn != arm[k].movw_r7) continue;
            for (size_t s = pos + 4; s < e4 && s < pos + 68; s += 4) {
                if (rd32(data + s) == 0xef000000u) { // svc #0
                    wr32(data + s, arm[k].repl);
                    patched++;
                    break;
                }
            }
        }
    }

    size_t a2 = (start + 1) & ~(size_t)1, e2 = end & ~(size_t)1;
    for (size_t t = a2; t + 4 < e2; t += 2) {
        uint16_t hw1 = rd16(data + t), hw2 = rd16(data + t + 2);
        int matched_r7 = 0;
        for (size_t k = 0; k < sizeof(thumb_r7) / sizeof(thumb_r7[0]); k++) {
            if (hw1 != thumb_r7[k].hw1 || hw2 != thumb_r7[k].hw2) continue;
            matched_r7 = 1;
            size_t limit = (e2 - 2 < t + 64 ? e2 - 2 : t + 64) + 2;
            for (size_t s = t + 4; s < limit; s += 2) {
                if (rd16(data + s) == 0xdf00) { // svc #0
                    if (!thumb_r7[k].nop_only) {
                        wr16(data + t, 0xf06f); // mvn.w r0, #37 in place of the movw
                        wr16(data + t + 2, 0x0025);
                    }
                    wr16(data + s, 0xbf00); // nop
                    patched++;
                    break;
                }
            }
            break;
        }
        if (matched_r7) continue;
        for (size_t k = 0; k < sizeof(thumb_r12) / sizeof(thumb_r12[0]); k++) {
            if (hw1 != thumb_r12[k].hw1 || hw2 != thumb_r12[k].hw2) continue;
            size_t limit = (e2 - 4 < t + 48 ? e2 - 4 : t + 48) + 2;
            for (size_t s = t + 4; s < limit; s += 2) {
                long target = thumb_bl_target(data, end, s);
                if (target >= (long)start && target + 6 <= (long)end && memcmp(data + target, do_syscall_stub, 6) == 0) {
                    wr16(data + s, thumb_r12[k].repl1);
                    wr16(data + s + 2, thumb_r12[k].repl2);
                    patched++;
                    break;
                }
            }
            break;
        }
    }
    return patched;
}

#ifndef EM_ARM
#define EM_ARM 40
#endif
#ifndef EM_AARCH64
#define EM_AARCH64 183
#endif

// Patches the blocked syscalls in data[start, end), code of an ELF for `e_machine`; returns how many.
static size_t patch_seccomp_syscalls(unsigned char *data, size_t start, size_t end, uint16_t e_machine) {
    if (!data || end <= start) return 0;
    if (e_machine == EM_AARCH64) return a64_patch_seccomp_syscalls(data, start, end);
    if (e_machine == EM_ARM) return arm_patch_seccomp_syscalls(data, start, end);
    return 0;
}

// Reads the program headers of an ELF file into `ph` (as 64-bit fields); returns their number, or -1.
struct ddnatv_phdr { uint32_t type, flags; uint64_t offset, filesz; };
static int read_elf_phdrs(int fd, uint16_t *machine, struct ddnatv_phdr *ph, int max) {
    unsigned char eh[64];
    if (pread(fd, eh, sizeof(eh), 0) < 52 || memcmp(eh, "\x7f" "ELF", 4) != 0 || eh[5] != 1) return -1;
    int is64 = eh[4] == 2;
    uint64_t phoff = is64 ? ((uint64_t)rd32(eh + 32) | ((uint64_t)rd32(eh + 36) << 32)) : rd32(eh + 28);
    uint16_t phentsize = rd16(eh + (is64 ? 54 : 42));
    uint16_t phnum = rd16(eh + (is64 ? 56 : 44));
    *machine = rd16(eh + 18);
    if (phentsize < (is64 ? 56 : 32) || phnum == 0 || phnum > max) return -1;
    for (int i = 0; i < phnum; i++) {
        unsigned char e[64];
        if (pread(fd, e, phentsize < sizeof(e) ? phentsize : sizeof(e), (off_t)(phoff + (uint64_t)i * phentsize)) < (is64 ? 56 : 32)) return -1;
        ph[i].type = rd32(e);
        if (is64) {
            ph[i].flags = rd32(e + 4);
            ph[i].offset = (uint64_t)rd32(e + 8) | ((uint64_t)rd32(e + 12) << 32);
            ph[i].filesz = (uint64_t)rd32(e + 32) | ((uint64_t)rd32(e + 36) << 32);
        } else {
            ph[i].offset = rd32(e + 4);
            ph[i].filesz = rd32(e + 16);
            ph[i].flags = rd32(e + 24);
        }
    }
    return phnum;
}

// Whether the ELF has a Go build-ID note: Go programs make their own system calls and never these.
static int elf_is_go(int fd, const struct ddnatv_phdr *ph, int n) {
    for (int i = 0; i < n; i++) {
        if (ph[i].type != 4 /* PT_NOTE */ || ph[i].filesz < 16) continue;
        for (uint64_t at = 0; at + 16 <= ph[i].filesz;) {
            unsigned char note[16];
            if (pread(fd, note, sizeof(note), (off_t)(ph[i].offset + at)) != (ssize_t)sizeof(note)) break;
            uint32_t namesz = rd32(note), descsz = rd32(note + 4);
            if (namesz == 4 && memcmp(note + 12, "Go\0\0", 4) == 0) return 1;
            uint64_t next = at + 12 + (((uint64_t)namesz + 3) & ~3ull) + (((uint64_t)descsz + 3) & ~3ull);
            if (next <= at || next > ph[i].filesz) break;
            at = next;
        }
    }
    // a Go program given its code in a segment of its own: that segment's header was the note's
    // (go_programs.c go_append), and it ends in the code's trailer
    for (int i = 0; i < n; i++) {
        char magic[8];
        if (ph[i].type != 1 /* PT_LOAD */ || ph[i].filesz < 64) continue;
        if (pread(fd, magic, sizeof(magic), (off_t)(ph[i].offset + ph[i].filesz - 64)) == (ssize_t)sizeof(magic) &&
            memcmp(magic, "CXGOEND1", 8) == 0)
            return 1;
    }
    return 0;
}

#define DDNATV_STATIC_MAX_CODE (256u * 1024 * 1024)

#ifdef DDNATV_HAVE_GOSYS
static int prepare_go_program(int fd, const char *path, const struct stat *st);
static uint32_t go_blob_fingerprint(void);
static int go_disabled(void);
#endif

// ---- The program cache ---------------------------------------------------------------------
// A program is never changed where it is: it may be the user's own (a download, a build, a file in a
// chosen folder). A patched copy of it is kept in the rootfs' program cache and started in its place.
// A copy is named for the file it was made from (its device and inode) and for what it was made of: its
// size and modification time, the rootfs, the code Go programs are given and whether that is off. A file
// that needs nothing gets an empty ".none" entry, so it is not scanned again.
#define DDNATV_PROGRAM_CACHE "/var/cache/droiddeck-programs"

static int program_cache_dir(char *dir, size_t size) {
    if (!g_ddnatv_root_len) return 0;
    if (snprintf(dir, size, "%s%s", g_ddnatv_root, DDNATV_PROGRAM_CACHE) >= (int)size) return 0;
    for (char *slash = dir + g_ddnatv_root_len + 1; (slash = strchr(slash, '/')) != NULL; slash++) {
        *slash = '\0';
        mkdir(dir, 0755);
        *slash = '/';
    }
    if (mkdir(dir, 0700) != 0 && errno != EEXIST) return 0;
    struct stat st;
    return stat(dir, &st) == 0 && S_ISDIR(st.st_mode);
}

// The path is part of it: a copy tells a Go program where it was started from (go_make_header)
static void program_cache_key(const char *path, const struct stat *st, int go_only, char *buf, size_t size) {
    unsigned fingerprint = 0;
    const char *off = "";
#ifdef DDNATV_HAVE_GOSYS
    fingerprint = go_blob_fingerprint();
    if (go_disabled()) off = " off";
#endif
    char text[PATH_MAX + 128];
    char text_path[PATH_MAX * 2 + 160];
    snprintf(text, sizeof(text), "4 %lld %lld.%09ld %08x %d %s%s", (long long)st->st_size, (long long)st->st_mtim.tv_sec,
             (long)st->st_mtim.tv_nsec, fingerprint, go_only, g_ddnatv_root, off);
    snprintf(text_path, sizeof(text_path), "%s %s", text, path);
    uint64_t h = 1469598103934665603ull;
    for (const char *p = text_path; *p; p++) h = (h ^ (unsigned char)*p) * 1099511628211ull;
    snprintf(buf, size, "%llx-%llx-%016llx", (unsigned long long)st->st_dev, (unsigned long long)st->st_ino, (unsigned long long)h);
}

// Removes the older copies of the file whose copy is `name` (the entries with its device and inode)
static void program_cache_prune(const char *dir, const char *name) {
    const char *dash = strchr(name, '-');
    dash = dash ? strchr(dash + 1, '-') : NULL;
    if (!dash) return;
    size_t prefix = (size_t)(dash - name) + 1;
    DIR *d = opendir(dir);
    if (!d) return;
    struct dirent *e;
    while ((e = readdir(d)) != NULL) {
        if (strncmp(e->d_name, name, prefix) != 0 || strncmp(e->d_name, name, strlen(name)) == 0) continue;
        if (strstr(e->d_name, ".tmp-")) continue;
        unlinkat(dirfd(d), e->d_name, 0);
    }
    closedir(d);
}

static int copy_file_contents(int from, int to, off_t size) {
    char buf[1 << 16];
    off_t at = 0;
    while (at < size) {
        ssize_t n = pread(from, buf, sizeof(buf), at);
        if (n <= 0) return -1;
        for (ssize_t done = 0; done < n;) {
            ssize_t w = pwrite(to, buf + done, (size_t)(n - done), at + done);
            if (w <= 0) return -1;
            done += w;
        }
        at += n;
    }
    return 0;
}

// The blocked calls of a static program's code patched in the file `wfd` (a copy), read from `fd`: how
// many, or -1 on a failure. With wfd -1 they are only counted.
static int patch_static_code(int fd, int wfd, const struct ddnatv_phdr *ph, int n, const struct stat *st, uint16_t machine) {
    int total = 0;
    for (int i = 0; i < n; i++) {
        if (ph[i].type != 1 /* PT_LOAD */ || !(ph[i].flags & 1 /* PF_X */) || ph[i].filesz == 0) continue;
        if (ph[i].filesz > DDNATV_STATIC_MAX_CODE || ph[i].offset > (uint64_t)st->st_size ||
            ph[i].filesz > (uint64_t)st->st_size - ph[i].offset) continue;
        size_t len = (size_t)ph[i].filesz;
        unsigned char *code = (unsigned char *)malloc(len);
        if (!code) return -1;
        if (pread(fd, code, len, (off_t)ph[i].offset) != (ssize_t)len) {
            free(code);
            continue;
        }
        size_t patched = patch_seccomp_syscalls(code, 0, len, machine);
        int failed = patched > 0 && wfd >= 0 && pwrite(wfd, code, len, (off_t)ph[i].offset) != (ssize_t)len;
        free(code);
        if (failed) return -1;
        total += (int)patched;
    }
    return total;
}

// Whether a Go program carries the code of go_programs.c: a loadable segment ends in its trailer
static int go_code_in_file(int fd, const struct ddnatv_phdr *ph, int n) {
    char tag[8];
    for (int i = 0; i < n; i++)
        if (ph[i].type == 1 && ph[i].filesz >= 64 &&
            pread(fd, tag, sizeof(tag), (off_t)(ph[i].offset + ph[i].filesz - 64)) == (ssize_t)sizeof(tag) &&
            !memcmp(tag, "CXGOEND1", 8))
            return 1;
    return 0;
}

#ifdef DDNATV_HAVE_GOSYS
static int g_go_restoring;
// the program a copy being patched was made from: the code shows it as the program's own path
static char g_go_exe[PATH_MAX];

// A Go program an older hook patched where it is: given back as it was built (go_programs.c records
// what it changed). Its copy is made from it as it is now.
static void restore_go_program(const char *path) {
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return;
    struct stat st;
    if (fstat(fd, &st) == 0) {
        g_go_restoring = 1;
        prepare_go_program(fd, path, &st);
        g_go_restoring = 0;
    }
    close(fd);
}
#endif

// The program to start for `path` (see "The program cache" above): `path` itself when it needs nothing
// or cannot be copied, else its patched copy, written to `out`. go_only: leave the file alone unless it is
// an AArch64 Go program; that is for a program that asks for Android's linker (GOOS=android): it is
// started like the dynamic ones, but it makes its own system calls, so it gets the code of the static Go
// programs (#42). A copy that cannot be made leaves the program to start as it is.
static const char *prepare_program_copy(const char *path, int go_only, char *out, size_t size, int may_restore);

static const char *prepare_static_program_ex(const char *path, int go_only, char *out, size_t size) {
    return prepare_program_copy(path, go_only, out, size, 1);
}

static const char *prepare_program_copy(const char *path, int go_only, char *out, size_t size, int may_restore) {
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return path;
    struct stat st;
    char dir[PATH_MAX], name[128], none[PATH_MAX + 160];
    if (fstat(fd, &st) != 0 || !S_ISREG(st.st_mode) || !program_cache_dir(dir, sizeof(dir))) {
        close(fd);
        return path;
    }
    struct ddnatv_phdr ph[64];
    uint16_t machine = 0;
    int n = read_elf_phdrs(fd, &machine, ph, 64);
#ifdef DDNATV_HAVE_GOSYS
    // an older hook's code in the file itself, which may have kept its size and time: looked for first
    if (may_restore && n >= 0 && machine == EM_AARCH64 && go_code_in_file(fd, ph, n)) {
        close(fd);
        restore_go_program(path);
        return prepare_program_copy(path, go_only, out, size, 0);
    }
#endif
    program_cache_key(path, &st, go_only, name, sizeof(name));
    if (snprintf(out, size, "%s/%s", dir, name) >= (int)size || snprintf(none, sizeof(none), "%s.none", out) >= (int)sizeof(none)) {
        close(fd);
        return path;
    }
    if (access(out, X_OK) == 0) {
        close(fd);
        return out;
    }
    if (access(none, F_OK) == 0) {
        close(fd);
        return path;
    }

    int go = n >= 0 && machine == EM_AARCH64 && elf_is_go(fd, ph, n);
    int wanted = 0;
#ifdef DDNATV_HAVE_GOSYS
    if (go) wanted = !go_disabled();
#endif
    if (!go && !go_only && n >= 0 && (machine == EM_AARCH64 || machine == EM_ARM))
        wanted = patch_static_code(fd, -1, ph, n, &st, machine) > 0;
    if (!wanted) {
        int marker = open(none, O_WRONLY | O_CREAT | O_CLOEXEC, 0600);
        if (marker >= 0) close(marker);
        close(fd);
        return path;
    }

    char tmp[PATH_MAX + 200];
    snprintf(tmp, sizeof(tmp), "%s.tmp-%d-%d", out, (int)getpid(), (int)syscall(SYS_gettid));
    int wfd = open(tmp, O_RDWR | O_CREAT | O_EXCL | O_CLOEXEC, 0700);
    int ok = wfd >= 0 && copy_file_contents(fd, wfd, st.st_size) == 0, served = 1;
    if (ok) {
        struct stat copy;
        ok = fstat(wfd, &copy) == 0;
#ifdef DDNATV_HAVE_GOSYS
        if (ok && go) {
            // 0 is a Go program the code cannot serve, or one that already has it (patched where it is
            // by an older hook, and not given back)
            snprintf(g_go_exe, sizeof(g_go_exe), "%s", path);
            ok = prepare_go_program(wfd, tmp, &copy) >= 0;
            g_go_exe[0] = '\0';
            if (ok) {
                int m = read_elf_phdrs(wfd, &machine, ph, 64);
                served = m >= 0 && go_code_in_file(wfd, ph, m);
            }
        }
#endif
        if (ok && !go) ok = patch_static_code(fd, wfd, ph, n, &st, machine) > 0;
        ok = ok && served && fchmod(wfd, (st.st_mode & 0755) | 0700) == 0;
    }
    if (wfd >= 0) close(wfd);
    close(fd);
    if (!served) {
        int marker = open(none, O_WRONLY | O_CREAT | O_CLOEXEC, 0600);
        if (marker >= 0) close(marker);
    }
    if (!ok || rename(tmp, out) != 0) {
        unlink(tmp);
        return path;
    }
    program_cache_prune(dir, name);
    return out;
}

static const char *prepare_static_program(const char *path, char *out, size_t size) {
    return prepare_static_program_ex(path, 0, out, size);
}
