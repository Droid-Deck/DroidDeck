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
// path, size and modification and change times, the rootfs, the code Go programs are given and whether
// that is off. A file that needs nothing gets a ".none" entry, so it is not scanned again. Beside each
// entry is the path it was made for (".src", or the ".none" entry itself), by which entries of programs
// that are gone or changed are removed, and the cache is kept under DDNATV_PROGRAM_CACHE_MAX.
#define DDNATV_PROGRAM_CACHE "/var/cache/droiddeck-programs"
#define DDNATV_PROGRAM_CACHE_MAX (2ll << 30)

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
    // the change time too: a program rewritten with its size and modification time kept is another
    snprintf(text, sizeof(text), "5 %lld %lld.%09ld %lld.%09ld %08x %d %s%s", (long long)st->st_size,
             (long long)st->st_mtim.tv_sec, (long)st->st_mtim.tv_nsec, (long long)st->st_ctim.tv_sec,
             (long)st->st_ctim.tv_nsec, fingerprint, go_only, g_ddnatv_root, off);
    snprintf(text_path, sizeof(text_path), "%s %s", text, path);
    uint64_t h = 1469598103934665603ull;
    for (const char *p = text_path; *p; p++) h = (h ^ (unsigned char)*p) * 1099511628211ull;
    snprintf(buf, size, "%llx-%llx-%016llx", (unsigned long long)st->st_dev, (unsigned long long)st->st_ino, (unsigned long long)h);
}

// The path an entry of the cache was made for (see above), or "" when it does not say
static void program_cache_source(int dir, const char *entry, char *out, size_t size) {
    out[0] = '\0';
    char side[NAME_MAX + 8];
    size_t len = strlen(entry);
    if (len > 5 && !strcmp(entry + len - 5, ".none")) snprintf(side, sizeof(side), "%s", entry);
    else snprintf(side, sizeof(side), "%s.src", entry);
    int fd = openat(dir, side, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return;
    ssize_t n = read(fd, out, size - 1);
    close(fd);
    out[n > 0 ? n : 0] = '\0';
}

static int program_cache_write_source(const char *file, const char *path) {
    int fd = open(file, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
    if (fd < 0) return -1;
    size_t len = strlen(path);
    int ok = write(fd, path, len) == (ssize_t)len;
    close(fd);
    return ok ? 0 : -1;
}

static void program_cache_remove(int dir, const char *entry) {
    unlinkat(dir, entry, 0);
    size_t len = strlen(entry);
    if (len > 5 && !strcmp(entry + len - 5, ".none")) return;
    char side[NAME_MAX + 8];
    snprintf(side, sizeof(side), "%s.src", entry);
    unlinkat(dir, side, 0);
}

// Takes out of the cache: the other entries made for `path`, those of programs that are gone or are
// another file now, copies left half made, and then the oldest copies past DDNATV_PROGRAM_CACHE_MAX.
// `keep` is the entry just made.
static void program_cache_sweep(const char *dir_path, const char *path, const char *keep) {
    DIR *d = opendir(dir_path);
    if (!d) return;
    int dir = dirfd(d);
    struct { char name[64]; time_t made; off_t size; } kept[512];
    int nkept = 0;
    long long total = 0;
    time_t now = time(NULL);
    struct dirent *e;
    while ((e = readdir(d)) != NULL) {
        const char *name = e->d_name;
        if (name[0] == '.') continue;
        size_t len = strlen(name);
        if (len > 4 && !strcmp(name + len - 4, ".src")) continue;
        struct stat st;
        if (fstatat(dir, name, &st, AT_SYMLINK_NOFOLLOW) != 0) continue;
        if (strstr(name, ".tmp-")) {
            if (now - st.st_mtime > 600) unlinkat(dir, name, 0);
            continue;
        }
        if (!strcmp(name, keep)) {
            total += st.st_size;
            continue;
        }
        char source[PATH_MAX];
        program_cache_source(dir, name, source, sizeof(source));
        unsigned long long dev = 0, ino = 0;
        struct stat src;
        int same = source[0] && sscanf(name, "%llx-%llx-", &dev, &ino) == 2 && stat(source, &src) == 0 &&
                   (unsigned long long)src.st_dev == dev && (unsigned long long)src.st_ino == ino;
        if (!same || !strcmp(source, path)) {
            program_cache_remove(dir, name);
            continue;
        }
        total += st.st_size;
        if (nkept < (int)(sizeof(kept) / sizeof(kept[0])) && len < sizeof(kept[0].name) && st.st_size > 0) {
            snprintf(kept[nkept].name, sizeof(kept[nkept].name), "%s", name);
            kept[nkept].made = st.st_mtime;
            kept[nkept].size = st.st_size;
            nkept++;
        }
    }
    while (total > DDNATV_PROGRAM_CACHE_MAX && nkept > 0) {
        int oldest = 0;
        for (int i = 1; i < nkept; i++)
            if (kept[i].made < kept[oldest].made) oldest = i;
        program_cache_remove(dir, kept[oldest].name);
        total -= kept[oldest].size;
        kept[oldest] = kept[--nkept];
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

#if defined(__aarch64__)
// ---- A static program's own path ---------------------------------------------------------------
// A copy started in a program's place reads the copy's path from /proc/self/exe, where a program looks
// for the files it came with. Its readlinkat calls go to this code, added to the copy in a segment of
// its own: it answers /proc/self/exe, /proc/thread-self/exe and /proc/<its pid>/exe with the program's path, stored right
// after it with its length in the last word before, and makes every other call as it was. Registers are
// kept as the kernel keeps them (only x0 changes); x29 and x30 are kept by the link from the call site.
__asm__(
    ".pushsection .rodata.ddnatv_exe_stub, \"a\"\n"
    ".balign 8\n"
    ".globl ddnatv_exe_stub\n.hidden ddnatv_exe_stub\n"
    "ddnatv_exe_stub:\n"
    "  stp x4, x5, [sp, #-16]!\n"
    "  stp x6, x7, [sp, #-16]!\n"
    "  stp x9, x10, [sp, #-16]!\n"
    "  stp x0, x8, [sp, #-16]!\n"
    "  cbz x1, 40f\n"
    "  cbz x3, 40f\n"
    "  adr x4, 50f\n"
    "  mov x5, x1\n"
    "10: ldrb w6, [x4], #1\n"
    "  ldrb w7, [x5], #1\n"
    "  cmp w6, w7\n"
    "  b.ne 20f\n"
    "  cbnz w6, 10b\n"
    "  b 30f\n"
    "20: adr x4, 51f\n"
    "  mov x5, x1\n"
    "21: ldrb w6, [x4], #1\n"
    "  ldrb w7, [x5], #1\n"
    "  cmp w6, w7\n"
    "  b.ne 60f\n"
    "  cbnz w6, 21b\n"
    "  b 30f\n"
    "60: adr x4, 53f\n"
    "  mov x5, x1\n"
    "61: ldrb w6, [x4], #1\n"
    "  cbz w6, 62f\n"
    "  ldrb w7, [x5], #1\n"
    "  cmp w6, w7\n"
    "  b.ne 40f\n"
    "  b 61b\n"
    "62: mov x6, #0\n"
    "  mov x9, #0\n"
    "63: ldrb w7, [x5]\n"
    "  sub w7, w7, #48\n"
    "  cmp w7, #9\n"
    "  b.hi 64f\n"
    "  add x6, x6, x6, lsl #2\n"
    "  lsl x6, x6, #1\n"
    "  add x6, x6, w7, uxtw\n"
    "  add x5, x5, #1\n"
    "  add x9, x9, #1\n"
    "  b 63b\n"
    "64: cbz x9, 40f\n"
    "  adr x4, 54f\n"
    "65: ldrb w7, [x4], #1\n"
    "  ldrb w10, [x5], #1\n"
    "  cmp w7, w10\n"
    "  b.ne 40f\n"
    "  cbnz w7, 65b\n"
    "  mov x8, #172\n"
    "  svc #0\n"
    "  cmp x0, x6\n"
    "  b.ne 40f\n"
    "30: ldr x9, 52f\n"
    "  cmp x9, x3\n"
    "  csel x9, x9, x3, ls\n"
    "  adr x4, ddnatv_exe_stub_end\n"
    "  mov x10, x2\n"
    "  mov x5, x9\n"
    "  cbz x5, 35f\n"
    "31: ldrb w6, [x4], #1\n"
    "  strb w6, [x10], #1\n"
    "  subs x5, x5, #1\n"
    "  b.ne 31b\n"
    "35: ldp x0, x8, [sp], #16\n"
    "  mov x0, x9\n"
    "  ldp x9, x10, [sp], #16\n"
    "  ldp x6, x7, [sp], #16\n"
    "  ldp x4, x5, [sp], #16\n"
    "  ret\n"
    "40: ldp x0, x8, [sp], #16\n"
    "  ldp x9, x10, [sp], #16\n"
    "  ldp x6, x7, [sp], #16\n"
    "  ldp x4, x5, [sp], #16\n"
    "  svc #0\n"
    "  ret\n"
    "50: .asciz \"/proc/self/exe\"\n"
    "51: .asciz \"/proc/thread-self/exe\"\n"
    "53: .asciz \"/proc/\"\n"
    "54: .asciz \"/exe\"\n"
    ".balign 8\n"
    "52: .quad 0\n"
    ".globl ddnatv_exe_stub_end\n.hidden ddnatv_exe_stub_end\n"
    "ddnatv_exe_stub_end:\n"
    ".popsection\n");
extern const unsigned char ddnatv_exe_stub[], ddnatv_exe_stub_end[];

static uint64_t rd64(const unsigned char *p) { return (uint64_t)rd32(p) | ((uint64_t)rd32(p + 4) << 32); }
static void wr64(unsigned char *p, uint64_t v) { wr32(p, (uint32_t)v); wr32(p + 4, (uint32_t)(v >> 32)); }

static int a64_branch(uint32_t op, uint64_t from, uint64_t to, uint32_t *insn) {
    int64_t d = (int64_t)(to - from);
    if (d < -(1ll << 27) || d >= (1ll << 27) || (d & 3)) return 0;
    *insn = op | ((uint32_t)(d >> 2) & 0x3ffffffu);
    return 1;
}

#define EXE_MAX_SITES 256
#define EXE_SEG_ALIGN 0x10000ull

// Sends the readlinkat calls of the static AArch64 program in `wfd` (a copy of `path`) to the code
// above: 1 when done, 0 when it makes none, -1 on a failure to write, -2 when the code cannot be put where
// its calls reach it (the copy then runs with its own path). The code goes in a segment of its own, whose
// entry in the program header table takes that of a PT_NOTE; a program without one gets the table in the
// new segment, at the address the kernel gives the program for it (AT_PHDR: the first segment's offset
// and address apart, as all kernels count it).
static int redirect_own_path(int wfd, const char *path) {
    unsigned char eh[64];
    struct stat st;
    if (fstat(wfd, &st) != 0 || pread(wfd, eh, 64, 0) != 64 || eh[4] != 2 || rd16(eh + 18) != EM_AARCH64) return 0;
    uint64_t phoff = rd64(eh + 32);
    uint16_t phentsize = rd16(eh + 54), phnum = rd16(eh + 56);
    if (phentsize != 56 || phnum == 0 || phnum >= 64) return 0;
    unsigned char old[64 * 56], table[64 * 56];
    size_t size = (size_t)phnum * 56;
    if (pread(wfd, old, size, (off_t)phoff) != (ssize_t)size) return 0;
    int note = -1, first_load = -1, last_load = -1;
    uint64_t top = 0;
    for (int i = 0; i < phnum; i++) {
        const unsigned char *e = old + (size_t)i * 56;
        if (rd32(e) == 4 /* PT_NOTE */ && note < 0) note = i;
        if (rd32(e) == 1 /* PT_LOAD */) {
            if (first_load < 0) first_load = i;
            last_load = i;
            if (rd64(e + 16) + rd64(e + 40) > top) top = rd64(e + 16) + rd64(e + 40);
        }
    }
    if (last_load < 0) return 0;

    // the sites: "mov w8/x8, #78" and its "svc #0", as a64_patch_seccomp_syscalls finds the blocked ones
    uint64_t site_off[EXE_MAX_SITES], site_v[EXE_MAX_SITES];
    int sites = 0;
    for (int i = 0; i < phnum && sites < EXE_MAX_SITES; i++) {
        const unsigned char *e = old + (size_t)i * 56;
        if (rd32(e) != 1 || !(rd32(e + 4) & 1 /* PF_X */)) continue;
        uint64_t off = rd64(e + 8), vaddr = rd64(e + 16), filesz = rd64(e + 32);
        if (filesz == 0 || filesz > DDNATV_STATIC_MAX_CODE || off > (uint64_t)st.st_size || filesz > (uint64_t)st.st_size - off) continue;
        unsigned char *code = (unsigned char *)malloc((size_t)filesz);
        if (!code) return -1;
        if (pread(wfd, code, (size_t)filesz, (off_t)off) != (ssize_t)filesz) {
            free(code);
            continue;
        }
        for (size_t pos = 0; pos + 4 <= filesz && sites < EXE_MAX_SITES; pos += 4) {
            uint32_t insn = rd32(code + pos);
            if ((insn & 0x7fe0001fu) != 0x52800008u || ((insn >> 5) & 0xffff) != 78 /* readlinkat */) continue;
            for (size_t s = pos + 4, k = 0; s + 4 <= filesz && k < DDNATV_STATIC_WINDOW; s += 4, k++) {
                uint32_t next = rd32(code + s);
                if (next == 0xd4000001u) {
                    site_off[sites] = off + s;
                    site_v[sites] = vaddr + s;
                    sites++;
                    break;
                }
                if (a64_ends_syscall_window(next)) break;
            }
        }
        free(code);
    }
    if (sites == 0) return 0;

    int moved = note < 0;  // the table goes into the new segment
    size_t table_size = moved ? size + 56 : 0;
    size_t stub_at = (table_size + 15) & ~(size_t)15;
    size_t stub = (size_t)(ddnatv_exe_stub_end - ddnatv_exe_stub);
    size_t path_len = strlen(path);
    size_t thunks_at = (stub_at + stub + path_len + 1 + 15) & ~(size_t)15;
    size_t seg_size = thunks_at + (size_t)sites * 16;
    const unsigned char *fl = old + (size_t)first_load * 56;
    uint64_t bias = rd64(fl + 16) - rd64(fl + 8);
    // after everything the program maps, its offset in the file as far from the first segment's as its
    // address is. It cannot go below the first segment: kernels before 5.18 count AT_PHDR from that one.
    uint64_t after = (uint64_t)st.st_size > top - bias ? (uint64_t)st.st_size : top - bias;
    uint64_t seg_off = (after + EXE_SEG_ALIGN - 1) & ~(EXE_SEG_ALIGN - 1);
    uint64_t seg_v = bias + seg_off;
    uint32_t site_insn[EXE_MAX_SITES], bl[EXE_MAX_SITES], back[EXE_MAX_SITES];
    for (int k = 0; k < sites; k++) {
        uint64_t t = seg_v + thunks_at + (uint64_t)k * 16;
        if (!a64_branch(0x94000000u, t + 4, seg_v + stub_at, &bl[k]) || !a64_branch(0x14000000u, t + 12, site_v[k] + 4, &back[k]) ||
            !a64_branch(0x14000000u, site_v[k], t, &site_insn[k]))
            return -2;
    }

    unsigned char *seg = (unsigned char *)calloc(1, seg_size);
    if (!seg) return -1;
    memcpy(seg + stub_at, ddnatv_exe_stub, stub);
    wr64(seg + stub_at + stub - 8, path_len);
    memcpy(seg + stub_at + stub, path, path_len);
    for (int k = 0; k < sites; k++) {
        unsigned char *th = seg + thunks_at + (size_t)k * 16;
        wr32(th, 0xa9bf7bfdu);      // stp x29, x30, [sp, #-16]!
        wr32(th + 4, bl[k]);        // bl the code
        wr32(th + 8, 0xa8c17bfdu);  // ldp x29, x30, [sp], #16
        wr32(th + 12, back[k]);     // b the instruction after the call
    }
    // the new segment's entry, among the loadable ones in address order
    unsigned char added[56];
    memset(added, 0, sizeof(added));
    wr32(added, 1);
    wr32(added + 4, 5 /* PF_R | PF_X */);
    wr64(added + 8, seg_off);
    wr64(added + 16, seg_v);
    wr64(added + 24, seg_v);
    wr64(added + 32, seg_size);
    wr64(added + 40, seg_size);
    wr64(added + 48, EXE_SEG_ALIGN);
    int k = 0;
    for (int i = 0; i < phnum; i++) {
        if (i == note) continue;
        memcpy(table + (size_t)k * 56, old + (size_t)i * 56, 56);
        if (moved && rd32(table + (size_t)k * 56) == 6 /* PT_PHDR */) {
            unsigned char *e = table + (size_t)k * 56;
            wr64(e + 8, seg_off);
            wr64(e + 16, seg_v);
            wr64(e + 24, seg_v);
            wr64(e + 32, table_size);
            wr64(e + 40, table_size);
        }
        k++;
        if (i == last_load) memcpy(table + (size_t)k++ * 56, added, 56);
    }
    size_t new_size = (size_t)k * 56;
    if (moved) memcpy(seg, table, new_size);
    int ok = pwrite(wfd, seg, seg_size, (off_t)seg_off) == (ssize_t)seg_size;
    free(seg);
    if (ok && moved) {
        unsigned char w[8];
        wr64(w, seg_off);
        ok = pwrite(wfd, w, 8, 32) == 8;
        uint16_t count = (uint16_t)k;
        unsigned char c[2] = { (unsigned char)count, (unsigned char)(count >> 8) };
        ok = ok && pwrite(wfd, c, 2, 56) == 2;
    } else if (ok) {
        ok = pwrite(wfd, table, new_size, (off_t)phoff) == (ssize_t)new_size;
    }
    for (int i = 0; ok && i < sites; i++) {
        unsigned char w[4];
        wr32(w, site_insn[i]);
        ok = pwrite(wfd, w, 4, (off_t)site_off[i]) == 4;
    }
    return ok ? 1 : -1;
}
#endif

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
// the program a copy being patched was made from: the code shows it as the program's own path. One per
// thread: two threads may prepare two programs at once.
static __thread char g_go_exe[PATH_MAX];

#endif

// The program to start for `path` (see "The program cache" above): `path` itself when it needs nothing
// or cannot be copied, else its patched copy, written to `out`. go_only: leave the file alone unless it is
// an AArch64 Go program; that is for a program that asks for Android's linker (GOOS=android): it is
// started like the dynamic ones, but it makes its own system calls, so it gets the code of the static Go
// programs (#42). A copy that cannot be made leaves the program to start as it is.
static const char *prepare_static_program_ex(const char *path, int go_only, char *out, size_t size) {
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return path;
    struct stat st;
    char dir[PATH_MAX], name[128], none[PATH_MAX + 160];
    if (fstat(fd, &st) != 0 || !S_ISREG(st.st_mode) || !program_cache_dir(dir, sizeof(dir))) {
        close(fd);
        return path;
    }
    // the program's own rights decide whether it runs: its copy can always be run (the kernel's answer
    // for the program itself, as the hook's access() is root's). One for Android's linker is started
    // through ld.so, which needs no exec bit (exec.c).
    if (!go_only && call_orig_syscall(SYS_faccessat, AT_FDCWD, (unsigned long)path, X_OK, 0, 0, 0) != 0) {
        close(fd);
        return path;
    }
    // a copy is started as it is
    size_t dir_len = strlen(dir);
    if (!strncmp(path, dir, dir_len) && path[dir_len] == '/') {
        close(fd);
        return path;
    }
    struct ddnatv_phdr ph[64];
    uint16_t machine = 0;
    int n = read_elf_phdrs(fd, &machine, ph, 64);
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
    // with the code turned off, a program an older hook patched where it is runs from a copy without it
    if (go) wanted = !go_disabled() || go_code_in_file(fd, ph, n);
#endif
    if (!go && !go_only && n >= 0 && (machine == EM_AARCH64 || machine == EM_ARM))
        wanted = patch_static_code(fd, -1, ph, n, &st, machine) > 0;
    if (!wanted) {
        if (program_cache_write_source(none, path) == 0) program_cache_sweep(dir, path, strrchr(none, '/') + 1);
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
            // a copy is served when it has the code, or, with the code turned off, when it has it no more
            snprintf(g_go_exe, sizeof(g_go_exe), "%s", path);
            ok = prepare_go_program(wfd, tmp, &copy) >= 0;
            g_go_exe[0] = '\0';
            if (ok) {
                int m = read_elf_phdrs(wfd, &machine, ph, 64);
                served = m >= 0 && go_code_in_file(wfd, ph, m) == !go_disabled();
            }
        }
#endif
        if (ok && !go) ok = patch_static_code(fd, wfd, ph, n, &st, machine) > 0;
#if defined(__aarch64__)
        // -2, code its calls cannot reach: the copy runs, and shows its own path
        if (ok && !go && machine == EM_AARCH64) ok = redirect_own_path(wfd, path) != -1;
#endif
        ok = ok && served && fchmod(wfd, (st.st_mode & 0755) | 0700) == 0;
    }
    if (wfd >= 0) close(wfd);
    close(fd);
    if (!served && program_cache_write_source(none, path) == 0) program_cache_sweep(dir, path, strrchr(none, '/') + 1);
    char side[PATH_MAX + 168];
    snprintf(side, sizeof(side), "%s.src", out);
    if (!ok || program_cache_write_source(side, path) != 0 || rename(tmp, out) != 0) {
        unlink(tmp);
        return path;
    }
    program_cache_sweep(dir, path, name);
    return out;
}

static const char *prepare_static_program(const char *path, char *out, size_t size) {
    return prepare_static_program_ex(path, 0, out, size);
}
