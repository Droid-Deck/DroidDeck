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
// that are gone or changed are removed, and the cache is kept under DDNATV_PROGRAM_CACHE_MAX. Whoever makes a
// copy or starts one shares a lock on the folder until the program runs; only who has it alone removes entries,
// and none that a program runs from.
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
    // and the page size: the code a copy is given goes in pages of it (redirect_own_path)
    snprintf(text, sizeof(text), "6 %lld %lld.%09ld %lld.%09ld %08x %d %ld %s%s", (long long)st->st_size,
             (long long)st->st_mtim.tv_sec, (long)st->st_mtim.tv_nsec, (long long)st->st_ctim.tv_sec,
             (long)st->st_ctim.tv_nsec, fingerprint, go_only, sysconf(_SC_PAGESIZE), g_ddnatv_root, off);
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

static int program_cache_running(const char *dir_path, const char *name);

// False when a program runs from the copy: it reads its path from the link beside it
static int program_cache_remove(int dir, const char *dir_path, const char *entry) {
    size_t len = strlen(entry);
    if (len > 5 && !strcmp(entry + len - 5, ".none")) {
        unlinkat(dir, entry, 0);
        return 1;
    }
    int fd = openat(dir, entry, O_WRONLY | O_NOFOLLOW | O_CLOEXEC);
    if ((fd < 0 && errno == ETXTBSY) || program_cache_running(dir_path, entry)) {
        if (fd >= 0) close(fd);
        return 0;
    }
    if (fd >= 0) close(fd);
    unlinkat(dir, entry, 0);
    char side[NAME_MAX + 8];
    snprintf(side, sizeof(side), "%s.src", entry);
    unlinkat(dir, side, 0);
    snprintf(side, sizeof(side), "%s.exe", entry);
    unlinkat(dir, side, 0);
    return 1;
}

// Whether a process runs from the copy `name` of the cache. A kernel that can tells it at once and for certain
// (ETXTBSY, program_cache_remove); this is for a copy that is run by another program.
static int program_cache_running(const char *dir_path, const char *name) {
    char resolved[PATH_MAX], copy[PATH_MAX + NAME_MAX + 2], link[64], exe[PATH_MAX + 128];
    if (!realpath(dir_path, resolved)) return 1;
    size_t len = (size_t)snprintf(copy, sizeof(copy), "%s/%s", resolved, name);
    DIR *d = opendir("/proc");
    if (!d) return 1;
    int running = 0;
    struct dirent *e;
    while (!running && (e = readdir(d)) != NULL) {
        if (e->d_name[0] < '1' || e->d_name[0] > '9') continue;
        // what an emulator or ld.so runs is mapped by it
        snprintf(link, sizeof(link), "/proc/%.20s/maps", e->d_name);
        int fd = open(link, O_RDONLY | O_CLOEXEC);
        FILE *maps = fd >= 0 ? fdopen(fd, "r") : NULL;
        if (!maps) {
            if (fd >= 0) close(fd);
            continue;
        }
        while (!running && fgets(exe, sizeof(exe), maps)) {
            char *at = strchr(exe, '/');
            running = at && !strncmp(at, copy, len) && (at[len] == '\n' || at[len] == ' ');
        }
        fclose(maps);
    }
    closedir(d);
    return running;
}

// Takes out of the cache: the other entries made for `path`, those of programs that are gone or are
// another file now, what was left half made, and then the oldest copies past DDNATV_PROGRAM_CACHE_MAX.
// `keep` is the entry just made. The caller has the lock alone.
static void program_cache_sweep(const char *dir_path, const char *path, const char *keep) {
    DIR *d = opendir(dir_path);
    if (!d) return;
    int dir = dirfd(d);
    struct { char name[64]; time_t made; off_t size; } kept[512];
    int nkept = 0;
    long long total = 0;
    struct dirent *e;
    while ((e = readdir(d)) != NULL) {
        const char *name = e->d_name;
        if (name[0] == '.') continue;
        size_t len = strlen(name);
        struct stat st;
        if (len > 4 && len < NAME_MAX && (!strcmp(name + len - 4, ".src") || !strcmp(name + len - 4, ".exe"))) {
            char copy[NAME_MAX + 1];
            memcpy(copy, name, len - 4);
            copy[len - 4] = '\0';
            if (fstatat(dir, copy, &st, AT_SYMLINK_NOFOLLOW) != 0 && errno == ENOENT) unlinkat(dir, name, 0);
            continue;
        }
        if (fstatat(dir, name, &st, AT_SYMLINK_NOFOLLOW) != 0) continue;
        if (strstr(name, ".tmp-")) {
            unlinkat(dir, name, 0);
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
        if ((!same || !strcmp(source, path)) && program_cache_remove(dir, dir_path, name)) continue;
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
        if (program_cache_remove(dir, dir_path, kept[oldest].name)) total -= kept[oldest].size;
        kept[oldest] = kept[--nkept];
    }
    closedir(d);
}

// Sweeps, unless a program is being started or a copy made now: the next one made does it then
static void program_cache_try_sweep(const char *dir_path, const char *path, const char *keep) {
    int fd = open(dir_path, O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (fd < 0) return;
    if (flock(fd, LOCK_EX | LOCK_NB) == 0) {
        program_cache_sweep(dir_path, path, keep);
        flock(fd, LOCK_UN);
    }
    close(fd);
}

static void program_cache_end(int *starting) {
    if (*starting < 0) return;
    int saved = errno;
    close(*starting);
    *starting = -1;
    errno = saved;
}

// The lock a program is started under, closed by its exec or at the end of the function that starts it
#define DDNATV_STARTING __attribute__((cleanup(program_cache_end))) int

static int program_cache_begin(const char *dir_path, int *starting) {
    if (*starting >= 0) return 1;
    int fd = open(dir_path, O_RDONLY | O_DIRECTORY | O_CLOEXEC), r = -1;
    if (fd < 0) return 0;
    while ((r = flock(fd, LOCK_SH)) != 0 && errno == EINTR) {}
    if (r != 0) {
        close(fd);
        return 0;
    }
    *starting = fd;
    return 1;
}

// Whether `path`'s file is as `st` says, and was for long enough that a write since would show in its times
static int program_unchanged(int fd, const struct stat *st) {
    struct stat now;
    struct timespec t;
    while (clock_gettime(CLOCK_REALTIME, &t) == 0) {
        long long age = (t.tv_sec - st->st_ctim.tv_sec) * 1000ll + (t.tv_nsec - st->st_ctim.tv_nsec) / 1000000;
        if (age < 0 || age > 20) break;
        nanosleep(&(struct timespec){ 0, 5000000 }, NULL);
    }
    return fstat(fd, &now) == 0 && now.st_size == st->st_size && now.st_mtim.tv_sec == st->st_mtim.tv_sec && now.st_mtim.tv_nsec == st->st_mtim.tv_nsec &&
           now.st_ctim.tv_sec == st->st_ctim.tv_sec && now.st_ctim.tv_nsec == st->st_ctim.tv_nsec;
}

// Waits until nothing has the new copy open for writing: a child another thread forked meanwhile has it until its
// exec, and the kernel starts no program that is open so. False when one keeps it.
static int program_cache_closed(const char *copy) {
    int fd = open(copy, O_RDONLY | O_CLOEXEC), r = -1;
    if (fd < 0) return 0;
    for (int i = 0; i < 2000 && (r = fcntl(fd, F_SETLEASE, F_RDLCK)) != 0 && errno == EAGAIN; i++) nanosleep(&(struct timespec){ 0, 1000000 }, NULL);
    int busy = r != 0 && errno == EAGAIN;
    if (r == 0) fcntl(fd, F_SETLEASE, F_UNLCK);
    close(fd);
    return !busy;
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
// for the files it came with. Its readlink calls go to the code below, added to the copy in segments of
// its own, before the call is made: when the link asked for is the one to the copy (the kernel's answer
// for it is the copy's path, "(deleted)" added or not), the call is made on a link beside the copy that
// holds the program's path, so the kernel answers it as for the program (sizes, faults, errors); every
// other call is made as it was. All registers but the result and the flags are kept.
//
// Data at the code's end, written by the hook: the length of the copy's path, the stack the code takes
// to read a link into, the copy's path and the path of the link.
__asm__(
    ".pushsection .rodata.ddnatv_exe_stub, \"a\"\n"
    ".balign 8\n"
    ".globl ddnatv_exe_stub\n.hidden ddnatv_exe_stub\n"
    "ddnatv_exe_stub:\n"
    "  hint #34\n"                // bti c: the program's code may be guarded
    "  sub sp, sp, #96\n"
    "  stp x0, x1, [sp]\n"
    "  stp x2, x3, [sp, #16]\n"
    "  stp x4, x5, [sp, #32]\n"
    "  stp x6, x7, [sp, #48]\n"
    "  stp x8, x9, [sp, #64]\n"
    "  mrs x9, nzcv\n"
    "  str x9, [sp, #80]\n"
    "  cmp x8, #78\n"
    "  b.ne 90f\n"
    "  cbz x1, 90f\n"
    "  adr x4, ddnatv_exe_stub_end\n"
    "  ldr x5, [x4]\n"
    "  ldr x6, [x4, #8]\n"
    "  sub sp, sp, x6\n"
    "  mov x2, sp\n"
    "  add x3, x5, #11\n"
    "  svc #0\n"
    "  mov x7, x0\n"
    "  cmp x7, x5\n"
    "  b.eq 30f\n"
    "  add x9, x5, #10\n"
    "  cmp x7, x9\n"
    "  b.ne 80f\n"
    "  add x2, sp, x5\n"
    "  adr x3, 70f\n"
    "  mov x9, #10\n"
    "21: ldrb w0, [x2], #1\n"
    "  ldrb w1, [x3], #1\n"
    "  cmp w0, w1\n"
    "  b.ne 80f\n"
    "  subs x9, x9, #1\n"
    "  b.ne 21b\n"
    "30: mov x2, sp\n"
    "  add x3, x4, #16\n"
    "  mov x9, x5\n"
    "  cbz x9, 40f\n"
    "31: ldrb w0, [x2], #1\n"
    "  ldrb w1, [x3], #1\n"
    "  cmp w0, w1\n"
    "  b.ne 80f\n"
    "  subs x9, x9, #1\n"
    "  b.ne 31b\n"
    "40: add sp, sp, x6\n"
    "  add x1, x4, #17\n"
    "  add x1, x1, x5\n"
    "  ldr x0, [sp]\n"
    "  ldp x2, x3, [sp, #16]\n"
    "  mov x8, #78\n"
    "  svc #0\n"
    "  cmn x0, #2\n"             // the link is gone (ENOENT): the kernel's own answer
    "  b.eq 90f\n"
    "  ldr x1, [sp, #8]\n"
    "  ldp x2, x3, [sp, #16]\n"
    "  ldp x4, x5, [sp, #32]\n"
    "  ldp x6, x7, [sp, #48]\n"
    "  ldr x9, [sp, #80]\n"
    "  msr nzcv, x9\n"
    "  ldp x8, x9, [sp, #64]\n"
    "  add sp, sp, #96\n"
    "  ret\n"
    "80: add sp, sp, x6\n"
    "90: ldr x9, [sp, #80]\n"
    "  msr nzcv, x9\n"
    "  ldp x0, x1, [sp]\n"
    "  ldp x2, x3, [sp, #16]\n"
    "  ldp x4, x5, [sp, #32]\n"
    "  ldp x6, x7, [sp, #48]\n"
    "  ldp x8, x9, [sp, #64]\n"
    "  add sp, sp, #96\n"
    "  svc #0\n"
    "  ret\n"
    "70: .ascii \" (deleted)\"\n"
    ".balign 8\n"
    ".globl ddnatv_exe_stub_end\n.hidden ddnatv_exe_stub_end\n"
    "ddnatv_exe_stub_end:\n"
    ".popsection\n");
extern const unsigned char ddnatv_exe_stub[], ddnatv_exe_stub_end[];

// The same for 32-bit ARM programs, in ARM code: r7 is 85 (readlink) or 332 (readlinkat). The data at
// its end holds 32-bit words.
static const uint32_t a32_exe_stub[] = {
    0xe92d40ff, // push {r0-r7, lr}
    0xe10f4000, // mrs r4, apsr
    0xe52d4004, // push {r4}
    0xe3570055, // cmp r7, #85
    0x0a000005, // beq 1f
    0xe300414c, // movw r4, #332
    0xe1570004, // cmp r7, r4
    0x1a000040, // bne 90f
    0xe1a05001, // mov r5, r1
    0xe1a06000, // mov r6, r0
    0xea000001, // b 2f
    0xe1a05000, // 1: mov r5, r0
    0xe3e06063, // mvn r6, #99 (AT_FDCWD)
    0xe3550000, // 2: cmp r5, #0
    0x0a000039, // beq 90f
    0xe28f4c01, // adr r4, data
    0xe5942004, // ldr r2, [r4, #4]
    0xe04dd002, // sub sp, sp, r2
    0xe1a00006, // mov r0, r6
    0xe1a01005, // mov r1, r5
    0xe1a0200d, // mov r2, sp
    0xe5943000, // ldr r3, [r4]
    0xe283300b, // add r3, r3, #11
    0xe300714c, // movw r7, #332
    0xef000000, // svc #0
    0xe5943000, // ldr r3, [r4]
    0xe1500003, // cmp r0, r3
    0x0a00000b, // beq 30f
    0xe283100a, // add r1, r3, #10
    0xe1500001, // cmp r0, r1
    0x1a000027, // bne 80f
    0xe08d1003, // add r1, sp, r3
    0xe28f20b0, // adr r2, deleted
    0xe3a0600a, // mov r6, #10
    0xe4d10001, // 21: ldrb r0, [r1], #1
    0xe4d25001, // ldrb r5, [r2], #1
    0xe1500005, // cmp r0, r5
    0x1a000020, // bne 80f
    0xe2566001, // subs r6, r6, #1
    0x1afffff9, // bne 21b
    0xe1a0100d, // 30: mov r1, sp
    0xe2842008, // add r2, r4, #8
    0xe1b06003, // movs r6, r3
    0x0a000005, // beq 40f
    0xe4d10001, // 31: ldrb r0, [r1], #1
    0xe4d25001, // ldrb r5, [r2], #1
    0xe1500005, // cmp r0, r5
    0x1a000016, // bne 80f
    0xe2566001, // subs r6, r6, #1
    0x1afffff9, // bne 31b
    0xe5942004, // 40: ldr r2, [r4, #4]
    0xe08dd002, // add sp, sp, r2
    0xe2845009, // add r5, r4, #9
    0xe0855003, // add r5, r5, r3
    0xe59d7020, // ldr r7, [sp, #32]
    0xe3570055, // cmp r7, #85
    0x01a00005, // moveq r0, r5
    0x059d1008, // ldreq r1, [sp, #8]
    0x059d200c, // ldreq r2, [sp, #12]
    0x159d0004, // ldrne r0, [sp, #4]
    0x11a01005, // movne r1, r5
    0x159d200c, // ldrne r2, [sp, #12]
    0x159d3010, // ldrne r3, [sp, #16]
    0xef000000, // svc #0
    0xe3700002, // cmn r0, #2
    0x0a000006, // beq 90f
    0xe49d4004, // pop {r4}
    0xe12cf004, // msr APSR_nzcvqg, r4
    0xe28dd004, // add sp, sp, #4
    0xe8bd40fe, // pop {r1-r7, lr}
    0xe12fff1e, // bx lr
    0xe5942004, // 80: ldr r2, [r4, #4]
    0xe08dd002, // add sp, sp, r2
    0xe49d4004, // 90: pop {r4}
    0xe12cf004, // msr APSR_nzcvqg, r4
    0xe8bd40ff, // pop {r0-r7, lr}
    0xef000000, // svc #0
    0xe12fff1e, // bx lr
    0x65642820, 0x6574656c, 0x00002964, // deleted: " (deleted)"
};

static uint64_t rd64(const unsigned char *p) { return (uint64_t)rd32(p) | ((uint64_t)rd32(p + 4) << 32); }
static void wr64(unsigned char *p, uint64_t v) { wr32(p, (uint32_t)v); wr32(p + 4, (uint32_t)(v >> 32)); }

static int a64_branch(uint32_t op, uint64_t from, uint64_t to, uint32_t *insn) {
    int64_t d = (int64_t)(to - from);
    if (d < -(1ll << 27) || d >= (1ll << 27) || (d & 3)) return 0;
    *insn = op | ((uint32_t)(d >> 2) & 0x3ffffffu);
    return 1;
}

// ARM b (0xea000000) or bl (0xeb000000)
static int a32_branch(uint32_t op, uint64_t from, uint64_t to, uint32_t *insn) {
    int64_t d = (int64_t)(to - (from + 8));
    if (d < -(1ll << 25) || d >= (1ll << 25) || (d & 3)) return 0;
    *insn = op | ((uint32_t)(d >> 2) & 0xffffffu);
    return 1;
}

// Thumb-2 b.w (0), bl (1) or blx to ARM code (2)
static int t32_branch(int kind, uint64_t from, uint64_t to, unsigned char *at) {
    uint64_t pc = from + 4;
    if (kind == 2) pc &= ~3ull;
    int64_t d = (int64_t)(to - pc);
    if (d < -(1ll << 24) || d >= (1ll << 24) || (d & (kind == 2 ? 3 : 1))) return 0;
    uint32_t s = (uint32_t)(d >> 24) & 1, i1 = (uint32_t)(d >> 23) & 1, i2 = (uint32_t)(d >> 22) & 1;
    uint32_t j1 = !(i1 ^ s), j2 = !(i2 ^ s);
    wr16(at, (uint16_t)(0xf000 | s << 10 | ((uint32_t)(d >> 12) & 0x3ff)));
    wr16(at + 2, (uint16_t)((kind == 0 ? 0x9000 : kind == 1 ? 0xd000 : 0xc000) | j1 << 13 | j2 << 11 | ((uint32_t)(d >> 1) & 0x7ff)));
    return 1;
}

// Where a direct Thumb branch at `v` goes (b, b.cond, cbz, cbnz, b.w, bl, blx), or 0
static uint64_t t32_branch_target(const unsigned char *p, size_t left, uint64_t v) {
    uint16_t hw = rd16(p);
    if ((hw & 0xf000) == 0xd000 && (hw & 0x0e00) != 0x0e00) return v + 4 + (uint64_t)(int64_t)(int8_t)(hw & 0xff) * 2;
    if ((hw & 0xf800) == 0xe000) return v + 4 + (uint64_t)(((int64_t)(hw & 0x7ff) << 53) >> 52);
    if ((hw & 0xf500) == 0xb100) return v + 4 + (((hw >> 2) & 0x3e) | ((hw >> 3) & 0x40));
    if (left < 4 || (hw & 0xf800) != 0xf000) return 0;
    uint16_t hw2 = rd16(p + 2);
    int64_t s = (hw >> 10) & 1, j1 = (hw2 >> 13) & 1, j2 = (hw2 >> 11) & 1;
    if ((hw2 & 0xd000) == 0x8000 && (hw & 0x0380) != 0x0380) {
        int64_t imm = (s << 20) | (j2 << 19) | (j1 << 18) | ((int64_t)(hw & 0x3f) << 12) | ((int64_t)(hw2 & 0x7ff) << 1);
        return v + 4 + (uint64_t)((imm << 43) >> 43);
    }
    if ((hw2 & 0x9000) == 0x9000 || (hw2 & 0xd000) == 0xc000) {
        int64_t i1 = !(j1 ^ s), i2 = !(j2 ^ s);
        int64_t imm = (s << 24) | (i1 << 23) | (i2 << 22) | ((int64_t)(hw & 0x3ff) << 12) | ((int64_t)(hw2 & 0x7ff) << 1);
        uint64_t pc = (hw2 & 0x1000) ? v + 4 : (v + 4) & ~3ull;
        return pc + (uint64_t)((imm << 39) >> 39);
    }
    return 0;
}

static int t32_wide(uint16_t hw) { return (hw & 0xf800) >= 0xe800; }

static uint32_t t32_expand_imm(uint32_t imm12) {
    uint32_t b = imm12 & 0xff;
    if ((imm12 >> 10) == 0) {
        switch ((imm12 >> 8) & 3) {
        case 0: return b;
        case 1: return b << 16 | b;
        case 2: return b << 24 | b << 8;
        default: return b * 0x01010101u;
        }
    }
    uint32_t value = 0x80 | (imm12 & 0x7f), rot = imm12 >> 7;
    return (value >> rot) | (value << (32 - rot));
}

// A Thumb "mov rd, #imm" (movs, mov.w, movw): its length, or 0
static int t32_mov_imm(const unsigned char *p, size_t left, int *rd, uint32_t *imm) {
    if (left < 2) return 0;
    uint16_t hw = rd16(p);
    if ((hw & 0xf800) == 0x2000) {
        *rd = (hw >> 8) & 7;
        *imm = hw & 0xff;
        return 2;
    }
    if (left < 4 || !t32_wide(hw)) return 0;
    uint16_t hw2 = rd16(p + 2);
    if (hw2 & 0x8000) return 0;
    uint32_t imm12 = ((uint32_t)(hw >> 10) & 1) << 11 | ((uint32_t)(hw2 >> 12) & 7) << 8 | (hw2 & 0xff);
    *rd = (hw2 >> 8) & 0xf;
    if ((hw & 0xfbef) == 0xf04f) *imm = t32_expand_imm(imm12);
    else if ((hw & 0xfbf0) == 0xf240) *imm = (uint32_t)(hw & 0xf) << 12 | imm12;
    else return 0;
    return 4;
}

// An ARM "mov rd, #imm" (mov, movw), unconditional: 1 when it is one
static int a32_mov_imm(uint32_t insn, int *rd, uint32_t *imm) {
    if ((insn & 0xffef0000u) == 0xe3a00000u) {
        uint32_t rot = ((insn >> 8) & 0xf) * 2, b = insn & 0xff;
        *imm = rot ? (b >> rot) | (b << (32 - rot)) : b;
    } else if ((insn & 0xfff00000u) == 0xe3000000u) {
        *imm = ((insn >> 4) & 0xf000) | (insn & 0xfff);
    } else {
        return 0;
    }
    *rd = (insn >> 12) & 0xf;
    return 1;
}

// An ARM instruction that ends the search for the svc of a "mov r7, #nr": a branch, another svc, or one
// that may write r7 or the pc
static int a32_ends_syscall_window(uint32_t insn) {
    if ((insn >> 28) == 0xf) return 1;
    if ((insn & 0x0e000000u) == 0x0a000000u || (insn & 0x0f000000u) == 0x0f000000u) return 1;
    if ((insn & 0x0ffffff0u) == 0x012fff10u || (insn & 0x0ffffff0u) == 0x012fff30u) return 1;
    if ((insn & 0x0e108000u) == 0x08108000u || (insn & 0x0e100080u) == 0x08100080u) return 1; // ldm with pc, r7
    uint32_t rd = (insn >> 12) & 0xf;
    return rd == 7 || rd == 15;
}

// Whether the 16-bit Thumb instruction `hw` may write register `r`
static int t16_writes(uint16_t hw, int r) {
    int low = hw & 7, mid = (hw >> 8) & 7;
    if (hw < 0x2000) return low == r;                      // shifts, add, sub
    if (hw < 0x4000) return (hw >> 11) != 5 && mid == r;  // mov, add, sub (not cmp)
    if (hw < 0x4400) return low == r;                      // data processing
    if (hw < 0x4700) return ((hw & 7) | ((hw >> 4) & 8)) == r;
    if (hw < 0x4800) return 1;                             // bx, blx
    if (hw < 0x5000) return mid == r;                      // ldr literal
    if (hw < 0x9000) return low == r;                      // load, store
    if (hw < 0xb000) return mid == r;                      // sp-relative, adr, add sp
    if ((hw & 0xfe00) == 0xbc00) return (hw >> r) & 1 || (hw & 0x100);
    if (hw < 0xc000) return (hw & 0xf600) == 0xb200 ? low == r : 0;
    if (hw < 0xd000) return (hw & 0x0800) && ((hw >> r) & 1); // ldm
    return 1;
}

// Whether the Thumb instruction at `p` runs the same at another place: no branch, no IT, nothing it reads
// or writes is the pc
static int t32_movable(const unsigned char *p) {
    uint16_t hw = rd16(p);
    if (!t32_wide(hw)) {
        if ((hw & 0xf800) == 0x4800 || (hw & 0xf800) == 0xa000) return 0;  // ldr literal, adr
        if ((hw & 0xfc00) == 0x4400)
            return (hw & 0xff00) != 0x4700 && ((hw >> 3) & 0xf) != 15 && ((hw & 7) | ((hw >> 4) & 8)) != 15;
        if ((hw & 0xf000) == 0xd000 || (hw & 0xf800) == 0xe000) return 0;  // b, svc, udf
        if ((hw & 0xf500) == 0xb100) return 0;                             // cbz, cbnz
        if ((hw & 0xff00) == 0xbf00 && (hw & 0xf)) return 0;               // it
        if ((hw & 0xff00) == 0xbd00) return 0;                             // pop with the pc
        return 1;
    }
    uint16_t hw2 = rd16(p + 2);
    int rn = hw & 0xf, rd = (hw2 >> 8) & 0xf;
    if ((hw & 0xfa00) == 0xf000 && !(hw2 & 0x8000)) {                     // modified immediate
        int op = (hw >> 5) & 0xf;
        if (rn == 15 && op != 2 && op != 3) return 0;
        return rd != 15 || op == 0 || op == 4 || op == 8 || op == 13;
    }
    if ((hw & 0xfa00) == 0xf200 && !(hw2 & 0x8000))                       // plain immediate
        return rd != 15 && (rn != 15 || (hw & 0xfb70) == 0xf240);         // movw, movt
    if ((hw & 0xfe00) == 0xea00) {                                       // shifted register
        int op = (hw >> 5) & 0xf;
        if ((hw2 & 0xf) == 15 || (rn == 15 && op != 2 && op != 3)) return 0;
        return rd != 15 || op == 0 || op == 4 || op == 8 || op == 13;
    }
    if ((hw & 0xff00) == 0xfa00 || (hw & 0xff00) == 0xfb00)                // register, multiply
        return rn != 15 && rd != 15 && (hw2 & 0xf) != 15 && ((hw2 >> 12) & 0xf) != 15;
    if ((hw & 0xfe00) == 0xf800)                                         // load, store
        return rn != 15 && ((hw2 >> 12) & 0xf) != 15;
    if ((hw & 0xfe00) == 0xe800)                                         // multiple, dual, exclusive
        return rn != 15 && !(hw2 & 0x8000) && (hw & 0xfff0) != 0xe8d0;
    if ((hw & 0xec00) == 0xec00) return rn != 15;                         // coprocessor, floating point
    return 0;
}

enum { EXE_A64, EXE_A32, EXE_T_BL, EXE_T_RANGE };
struct exe_site {
    int kind, region;
    uint64_t off, v;     // the instruction replaced (EXE_T_RANGE: the one before the svc, moved to the thunk)
    uint32_t len;        // bytes replaced
    uint64_t svc;        // EXE_T_RANGE: the svc
    uint64_t thunk;
};
struct exe_code { uint64_t off, v, size; unsigned char *bytes; };
struct exe_region { uint64_t v, off, room, size; int used, table; };

#define EXE_SEG_ALIGN 0x10000ull
#define EXE_MAX_REGIONS 8

static uint32_t exe_thunk_size(const struct exe_site *s) {
    if (s->kind == EXE_A64 || s->kind == EXE_A32) return 16;
    if (s->kind == EXE_T_BL) return 12;
    return (uint32_t)(s->len - 2 + 16 + 3) & ~3u;
}

// The instructions at the site and its thunk at `t` (the site's bytes and the thunk's): 0 when they
// do not reach each other
static int exe_encode(const struct exe_site *s, const struct exe_code *code, uint64_t t, uint64_t stub,
                      unsigned char *site, unsigned char *thunk) {
    uint32_t a, b, c;
    switch (s->kind) {
    case EXE_A64:
        if (!a64_branch(0x14000000u, s->v, t, &a) || !a64_branch(0x94000000u, t + 4, stub, &b) ||
            !a64_branch(0x14000000u, t + 12, s->v + 4, &c))
            return 0;
        wr32(site, a);
        wr32(thunk, 0xa9bf7bfdu);      // stp x29, x30, [sp, #-16]!
        wr32(thunk + 4, b);            // bl the code
        wr32(thunk + 8, 0xa8c17bfdu);  // ldp x29, x30, [sp], #16
        wr32(thunk + 12, c);           // b the instruction after the call
        return 1;
    case EXE_A32:
        if (!a32_branch(0xea000000u, s->v, t, &a) || !a32_branch(0xeb000000u, t + 4, stub, &b) ||
            !a32_branch(0xea000000u, t + 12, s->v + 4, &c))
            return 0;
        wr32(site, a);
        wr32(thunk, 0xe52de004u);      // str lr, [sp, #-4]!
        wr32(thunk + 4, b);            // bl the code
        wr32(thunk + 8, 0xe49de004u);  // ldr lr, [sp], #4
        wr32(thunk + 12, c);           // b the instruction after the call
        return 1;
    case EXE_T_BL:
        // in __libc_do_syscall's place: push {r7, lr}; mov r7, ip; the code; pop {r7, pc}
        if (!t32_branch(1, s->v, t, site) || !t32_branch(2, t + 4, stub, thunk + 4)) return 0;
        wr16(thunk, 0xb580);
        wr16(thunk + 2, 0x4667);
        wr16(thunk + 8, 0xbd80);
        wr16(thunk + 10, 0xbf00);
        return 1;
    default: {
        // the instruction before the svc, then str.w lr, [sp, #-4]!; blx the code; ldr.w lr, [sp], #4;
        // b.w the instruction after the svc
        uint32_t moved = s->len - 2, at = moved;
        if (!t32_branch(0, s->v, t, site) || !t32_branch(2, t + at + 4, stub, thunk + at + 4) ||
            !t32_branch(0, t + at + 12, s->svc + 2, thunk + at + 12))
            return 0;
        for (uint32_t k = 4; k < s->len; k += 2) wr16(site + k, 0xbf00);
        memcpy(thunk, code->bytes + (s->off - code->off), moved);
        wr16(thunk + at, 0xf84d);
        wr16(thunk + at + 2, 0xed04);
        wr16(thunk + at + 8, 0xf85d);
        wr16(thunk + at + 10, 0xeb04);
        return 1;
    }
    }
}

static int exe_add_site(struct exe_site **sites, int *n, int *cap, const struct exe_site *s) {
    if (*n == *cap) {
        int more = *cap ? *cap * 2 : 16;
        struct exe_site *grown = (struct exe_site *)realloc(*sites, (size_t)more * sizeof(**sites));
        if (!grown) return -1;
        *sites = grown;
        *cap = more;
    }
    (*sites)[(*n)++] = *s;
    return 0;
}

static int exe_readlink_nr(uint32_t nr, int arm) { return arm ? nr == 85 || nr == 332 : nr == 78; }

// The readlink calls in `c`: -1 when memory runs out
static int exe_find_sites(const struct exe_code *c, int arm, struct exe_site **sites, int *n, int *cap) {
    const unsigned char *code = c->bytes;
    size_t size = (size_t)c->size;
    if (!arm) {
        // "mov w8/x8, #78" and its "svc #0", as a64_patch_seccomp_syscalls finds the blocked ones
        for (size_t pos = 0; pos + 4 <= size; pos += 4) {
            uint32_t insn = rd32(code + pos);
            if ((insn & 0x7fe0001fu) != 0x52800008u || !exe_readlink_nr((insn >> 5) & 0xffff, 0)) continue;
            for (size_t s = pos + 4, k = 0; s + 4 <= size && k < DDNATV_STATIC_WINDOW; s += 4, k++) {
                uint32_t next = rd32(code + s);
                if (next == 0xd4000001u) {
                    struct exe_site site = { EXE_A64, -1, c->off + s, c->v + s, 4, 0, 0 };
                    if (exe_add_site(sites, n, cap, &site) != 0) return -1;
                    break;
                }
                if (a64_ends_syscall_window(next)) break;
            }
        }
        return 0;
    }
    // ARM code: "mov r7, #nr" and its "svc #0"
    for (size_t pos = 0; pos + 4 <= size; pos += 4) {
        int rd;
        uint32_t imm;
        if (!a32_mov_imm(rd32(code + pos), &rd, &imm) || rd != 7 || !exe_readlink_nr(imm, 1)) continue;
        for (size_t s = pos + 4, k = 0; s + 4 <= size && k < DDNATV_STATIC_WINDOW; s += 4, k++) {
            uint32_t next = rd32(code + s);
            if (next == 0xef000000u) {
                struct exe_site site = { EXE_A32, -1, c->off + s, c->v + s, 4, 0, 0 };
                if (exe_add_site(sites, n, cap, &site) != 0) return -1;
                break;
            }
            if (a32_ends_syscall_window(next)) break;
        }
    }
    static const unsigned char do_syscall[6] = { 0x80, 0xb5, 0x67, 0x46, 0x00, 0xdf };
    for (size_t pos = 0; pos + 4 <= size; pos += 2) {
        int rd;
        uint32_t imm;
        int len = t32_mov_imm(code + pos, size - pos, &rd, &imm);
        if (len && (rd == 7 || rd == 12) && exe_readlink_nr(imm, 1)) {
            // Thumb glibc: "mov ip, #nr" and "bl __libc_do_syscall"; else "mov r7, #nr" and its svc
            size_t at = pos, prev = pos;
            for (int k = 0; k < DDNATV_STATIC_WINDOW && at + 2 <= size; k++) {
                uint16_t hw = rd16(code + at);
                size_t step = t32_wide(hw) ? 4 : 2;
                if (at + step > size) break;
                if (at > pos && rd == 12 && step == 4 && (rd16(code + at + 2) & 0xd000) == 0xd000) {
                    uint64_t target = t32_branch_target(code + at, size - at, c->v + at);
                    if (target >= c->v && target + 6 <= c->v + size && !memcmp(code + (target - c->v), do_syscall, 6)) {
                        struct exe_site site = { EXE_T_BL, -1, c->off + at, c->v + at, 4, 0, 0 };
                        if (exe_add_site(sites, n, cap, &site) != 0) return -1;
                    }
                    break;
                }
                if (at > pos && rd == 7 && hw == 0xdf00) {
                    if (t32_movable(code + prev)) {
                        struct exe_site site = { EXE_T_RANGE, -1, c->off + prev, c->v + prev, (uint32_t)(at + 2 - prev), c->v + at, 0 };
                        if (exe_add_site(sites, n, cap, &site) != 0) return -1;
                    }
                    break;
                }
                if (at > pos) {
                    if (t32_branch_target(code + at, size - at, c->v + at) || hw == 0xdf00) break;
                    if (step == 2 ? t16_writes(hw, rd) : (((rd16(code + at + 2) >> 8) & 0xf) == rd || ((rd16(code + at + 2) >> 12) & 0xf) == rd)) break;
                    if (step == 2 && (hw & 0xff00) == 0xbf00 && (hw & 0xf)) break;
                }
                prev = at;
                at += step;
            }
        }
        // musl's Thumb code: "mov rX, r7; mov r7, rY; svc 0; mov r7, rX", the number in rY. Unless it is
        // set just before to another one, the code looks at the number when the call is made.
        uint16_t h0 = rd16(code + pos);
        if (pos + 8 <= size && (h0 & 0xff78) == 0x4638 && (rd16(code + pos + 2) & 0xff87) == 0x4607 &&
            rd16(code + pos + 4) == 0xdf00 && (rd16(code + pos + 6) & 0xff87) == 0x4607 &&
            ((rd16(code + pos + 6) >> 3) & 0xf) == ((h0 & 7) | ((h0 >> 4) & 8))) {
            int ry = (rd16(code + pos + 2) >> 3) & 0xf, known = 0, r;
            uint32_t value;
            if (pos >= 2 && t32_mov_imm(code + pos - 2, 2, &r, &value) == 2 && r == ry) known = 1;
            else if (pos >= 4 && t32_mov_imm(code + pos - 4, 4, &r, &value) == 4 && r == ry) known = 1;
            if (!known || exe_readlink_nr(value, 1)) {
                struct exe_site site = { EXE_T_RANGE, -1, c->off + pos + 2, c->v + pos + 2, 4, c->v + pos + 4, 0 };
                if (exe_add_site(sites, n, cap, &site) != 0) return -1;
            }
        }
    }
    return 0;
}

// Drops the sites that overlap another (the same bytes read as ARM and as Thumb code), and the Thumb
// sites whose svc a branch goes to or that are in an IT block: the instruction moved to the thunk must
// be the only way to the svc
static void exe_drop_unsafe(struct exe_site *sites, int *n, const struct exe_code *codes, int ncodes) {
    for (int i = 0; i < *n; i++)
        for (int j = 0; j < *n; j++)
            if (i != j && sites[i].kind >= 0 && sites[j].kind >= 0 && sites[i].off < sites[j].off + sites[j].len &&
                sites[j].off < sites[i].off + sites[i].len)
                sites[i].kind = sites[j].kind = -1;
    int ranges = 0;
    for (int i = 0; i < *n; i++) ranges += sites[i].kind == EXE_T_RANGE;
    for (int i = 0; i < *n; i++) {
        if (sites[i].kind != EXE_T_RANGE) continue;
        for (int j = 0; j < ncodes; j++) {
            const struct exe_code *c = &codes[j];
            if (sites[i].v < c->v || sites[i].v >= c->v + c->size) continue;
            for (uint64_t back = 2; back <= 8 && back <= sites[i].v - c->v; back += 2) {
                uint16_t hw = rd16(c->bytes + (sites[i].v - back - c->v));
                if ((hw & 0xff00) == 0xbf00 && (hw & 0xf)) sites[i].kind = -1;
            }
        }
    }
    for (int j = 0; ranges && j < ncodes; j++) {
        const struct exe_code *c = &codes[j];
        for (size_t pos = 0; pos + 2 <= c->size; pos += 2) {
            uint64_t target = t32_branch_target(c->bytes + pos, (size_t)c->size - pos, c->v + pos);
            uint32_t a = (pos & 3) == 0 && pos + 4 <= c->size ? rd32(c->bytes + pos) : 0;
            uint64_t arm = (a & 0x0e000000u) == 0x0a000000u ? c->v + pos + 8 + (uint64_t)(((int64_t)(a & 0xffffff) << 40) >> 38) : 0;
            if (!target && !arm) continue;
            for (int i = 0; i < *n; i++)
                if (sites[i].kind == EXE_T_RANGE && (target == sites[i].svc || arm == sites[i].svc)) sites[i].kind = -1;
        }
    }
    int k = 0;
    for (int i = 0; i < *n; i++)
        if (sites[i].kind >= 0) sites[k++] = sites[i];
    *n = k;
}

struct exe_ph { uint32_t type, flags; uint64_t offset, vaddr, paddr, filesz, memsz, align; };

static void exe_ph_read(const unsigned char *e, int is64, struct exe_ph *p) {
    p->type = rd32(e);
    if (is64) {
        p->flags = rd32(e + 4);
        p->offset = rd64(e + 8); p->vaddr = rd64(e + 16); p->paddr = rd64(e + 24);
        p->filesz = rd64(e + 32); p->memsz = rd64(e + 40); p->align = rd64(e + 48);
    } else {
        p->offset = rd32(e + 4); p->vaddr = rd32(e + 8); p->paddr = rd32(e + 12);
        p->filesz = rd32(e + 16); p->memsz = rd32(e + 20); p->flags = rd32(e + 24); p->align = rd32(e + 28);
    }
}

static void exe_ph_write(unsigned char *e, int is64, const struct exe_ph *p) {
    wr32(e, p->type);
    if (is64) {
        wr32(e + 4, p->flags);
        wr64(e + 8, p->offset); wr64(e + 16, p->vaddr); wr64(e + 24, p->paddr);
        wr64(e + 32, p->filesz); wr64(e + 40, p->memsz); wr64(e + 48, p->align);
    } else {
        wr32(e + 4, (uint32_t)p->offset); wr32(e + 8, (uint32_t)p->vaddr); wr32(e + 12, (uint32_t)p->paddr);
        wr32(e + 16, (uint32_t)p->filesz); wr32(e + 20, (uint32_t)p->memsz); wr32(e + 24, p->flags); wr32(e + 28, (uint32_t)p->align);
    }
}

// Sends the readlink calls of the static program in `wfd` (a copy, at `copy` as the kernel names it) to
// the code above, which answers the link to the copy from the link `link`: 1 when done, 0 when it makes
// none, -1 on a failure to write, -2 when the code cannot be put where its calls reach it (the copy then
// runs with its own path).
//
// The code goes in a segment after everything the program maps, its offset in the file as far from the
// first segment's as its address is; for calls that do not reach that far, in the free addresses
// between the program's segments (as many pages as it needs, at the device's page size). Never below the
// first segment: kernels before 5.18 count the program header table's address (AT_PHDR) from it. One new
// segment takes the entry of a PT_NOTE; with more, or no note, the table goes into the first of them, at
// the address the kernel gives the program for it.
static int redirect_own_path(int wfd, const char *copy, const char *link) {
    unsigned char eh[64];
    struct stat st;
    if (fstat(wfd, &st) != 0 || pread(wfd, eh, 64, 0) != 64 || memcmp(eh, "\x7f" "ELF", 4) != 0 || eh[5] != 1) return 0;
    uint16_t machine = rd16(eh + 18);
    int is64 = eh[4] == 2, arm = machine == EM_ARM;
    if (is64 ? machine != EM_AARCH64 : !arm) return 0;
    uint64_t phoff = is64 ? rd64(eh + 32) : rd32(eh + 28);
    size_t phent = is64 ? 56 : 32;
    uint16_t phentsize = rd16(eh + (is64 ? 54 : 42)), phnum = rd16(eh + (is64 ? 56 : 44));
    if (phentsize != phent || phnum == 0 || phnum > 64) return 0;
    struct exe_ph ph[64];
    unsigned char raw[64 * 56];
    if (pread(wfd, raw, phnum * phent, (off_t)phoff) != (ssize_t)(phnum * phent)) return 0;
    int note = -1, first_load = -1;
    uint64_t top = 0, prev_v = 0;
    for (int i = 0; i < phnum; i++) {
        exe_ph_read(raw + (size_t)i * phent, is64, &ph[i]);
        if (ph[i].type == 4 /* PT_NOTE */ && note < 0) note = i;
        if (ph[i].type != 1 /* PT_LOAD */) continue;
        if (first_load >= 0 && ph[i].vaddr < prev_v) return -2;  // loads out of address order
        if (first_load < 0) first_load = i;
        prev_v = ph[i].vaddr;
        if (ph[i].vaddr + ph[i].memsz > top) top = ph[i].vaddr + ph[i].memsz;
    }
    if (first_load < 0) return 0;

    struct exe_code codes[64];
    int ncodes = 0, nsites = 0, cap = 0, result = 0;
    struct exe_site *sites = NULL;
    unsigned char *segs[EXE_MAX_REGIONS] = { 0 };
    for (int i = 0; i < phnum; i++) {
        if (ph[i].type != 1 || !(ph[i].flags & 1 /* PF_X */)) continue;
        uint64_t off = ph[i].offset, filesz = ph[i].filesz;
        if (filesz == 0 || filesz > DDNATV_STATIC_MAX_CODE || off > (uint64_t)st.st_size || filesz > (uint64_t)st.st_size - off) continue;
        unsigned char *bytes = (unsigned char *)malloc((size_t)filesz);
        if (!bytes) { result = -1; goto out; }
        codes[ncodes++] = (struct exe_code){ off, ph[i].vaddr, filesz, bytes };
        if (pread(wfd, bytes, (size_t)filesz, (off_t)off) != (ssize_t)filesz ||
            exe_find_sites(&codes[ncodes - 1], arm, &sites, &nsites, &cap) != 0) {
            result = -1;
            goto out;
        }
    }
    exe_drop_unsafe(sites, &nsites, codes, ncodes);
    if (nsites == 0) goto out;

    size_t stub = arm ? sizeof(a32_exe_stub) : (size_t)(ddnatv_exe_stub_end - ddnatv_exe_stub);
    size_t word = is64 ? 8 : 4, copy_len = strlen(copy), link_len = strlen(link);
    size_t data = 2 * word + copy_len + 1 + link_len + 1;
    uint64_t thunks = 0;
    for (int i = 0; i < nsites; i++) thunks += exe_thunk_size(&sites[i]);
    uint64_t table_max = (uint64_t)(phnum + EXE_MAX_REGIONS) * phent;
    uint64_t bound = (((table_max + 15) & ~15ull) + stub + data + 16 + thunks + 15) & ~15ull;
    uint64_t page = (uint64_t)sysconf(_SC_PAGESIZE);
    if (page < 4096 || (page & (page - 1))) page = 4096;
    const struct exe_ph *fl = &ph[first_load];
    uint64_t bias = fl->vaddr - fl->offset;

    // the regions, the one after the program first
    struct exe_region regions[EXE_MAX_REGIONS];
    int nregions = 0;
    uint64_t after = (uint64_t)st.st_size > top - bias ? (uint64_t)st.st_size : top - bias;
    regions[nregions++] = (struct exe_region){ bias + ((after + EXE_SEG_ALIGN - 1) & ~(EXE_SEG_ALIGN - 1)), 0, ~0ull, 0, 0, 0 };
    regions[0].off = regions[0].v - bias;
    for (int i = first_load, j; i < phnum && nregions < EXE_MAX_REGIONS; i = j) {
        for (j = i + 1; j < phnum && ph[j].type != 1; j++) {}
        if (j >= phnum) break;
        uint64_t lo = (ph[i].vaddr + ph[i].memsz + page - 1) & ~(page - 1), hi = ph[j].vaddr & ~(page - 1);
        if (hi > lo && hi - lo >= ((bound + page - 1) & ~(page - 1))) regions[nregions++] = (struct exe_region){ lo, 0, hi - lo, 0, 0, 0 };
    }

    // each call to the first region its thunk reaches from anywhere in it
    unsigned char scratch_site[8], scratch_thunk[32];
    int skipped = 0;
    for (int i = 0; i < nsites; i++) {
        const struct exe_code *c = NULL;
        for (int j = 0; j < ncodes; j++)
            if (sites[i].v >= codes[j].v && sites[i].v < codes[j].v + codes[j].size) c = &codes[j];
        for (int r = 0; r < nregions && sites[i].region < 0; r++) {
            uint64_t lo = regions[r].v, hi = regions[r].v + bound;
            if (exe_encode(&sites[i], c, lo, hi, scratch_site, scratch_thunk) && exe_encode(&sites[i], c, hi, lo, scratch_site, scratch_thunk))
                sites[i].region = r;
        }
        if (sites[i].region < 0) skipped++;
        else regions[sites[i].region].used = 1;
    }
    int added = 0;
    for (int r = 0; r < nregions; r++) added += regions[r].used;
    if (added == 0) { result = -2; goto out; }
    int moved = note < 0 || added > 1;
    if (moved && !regions[0].used) {
        regions[0].used = 1;
        added++;
    }
    regions[0].table = moved;
    int entries = phnum - (moved ? 0 : 1) + added;
    size_t table_size = (size_t)entries * phent;

    // the layout: [table] code data thunks; offsets after the program's file, the first region's first
    uint64_t file_end = (uint64_t)st.st_size;
    uint64_t stub_at[EXE_MAX_REGIONS], thunk_at[EXE_MAX_REGIONS];
    for (int r = 0; r < nregions; r++) {
        if (!regions[r].used) continue;
        uint64_t at = regions[r].table ? (table_size + 15) & ~15ull : 0;
        stub_at[r] = at;
        thunk_at[r] = (at + stub + data + 15) & ~15ull;
        regions[r].size = thunk_at[r];
        for (int i = 0; i < nsites; i++)
            if (sites[i].region == r) regions[r].size += exe_thunk_size(&sites[i]);
        if (r == 0) file_end = regions[0].off + regions[0].size;
    }
    for (int r = 1; r < nregions; r++) {
        if (!regions[r].used) continue;
        regions[r].off = (file_end + page - 1) & ~(page - 1);
        file_end = regions[r].off + regions[r].size;
    }

    for (int r = 0; r < nregions; r++) {
        if (!regions[r].used) continue;
        unsigned char *seg = segs[r] = (unsigned char *)calloc(1, (size_t)regions[r].size);
        if (!seg) { result = -1; goto out; }
        unsigned char *d = seg + stub_at[r] + stub;
        if (arm) {
            for (size_t k = 0; k < sizeof(a32_exe_stub) / 4; k++) wr32(seg + stub_at[r] + k * 4, a32_exe_stub[k]);
        } else {
            memcpy(seg + stub_at[r], ddnatv_exe_stub, stub);
        }
        uint64_t stack = (copy_len + 11 + 15) & ~15ull;
        if (is64) { wr64(d, copy_len); wr64(d + 8, stack); }
        else { wr32(d, (uint32_t)copy_len); wr32(d + 4, (uint32_t)stack); }
        memcpy(d + 2 * word, copy, copy_len + 1);
        memcpy(d + 2 * word + copy_len + 1, link, link_len + 1);
        uint64_t t = thunk_at[r];
        for (int i = 0; i < nsites; i++) {
            if (sites[i].region != r) continue;
            const struct exe_code *c = NULL;
            for (int j = 0; j < ncodes; j++)
                if (sites[i].v >= codes[j].v && sites[i].v < codes[j].v + codes[j].size) c = &codes[j];
            sites[i].thunk = t;
            unsigned char patch[8];
            if (!exe_encode(&sites[i], c, regions[r].v + t, regions[r].v + stub_at[r], patch, seg + t)) { result = -2; goto out; }
            memcpy(c->bytes + (sites[i].off - c->off), patch, sites[i].len);
            t += exe_thunk_size(&sites[i]);
        }
    }

    // the table: the new segments among the loadable ones in address order
    // the gaps in address order, then the region after the program
    int order[EXE_MAX_REGIONS], norder = 0;
    for (int r = 1; r < nregions; r++)
        if (regions[r].used) order[norder++] = r;
    if (regions[0].used) order[norder++] = 0;
    unsigned char table[(64 + EXE_MAX_REGIONS) * 56];
    int k = 0, o = 0;
    for (int i = 0; i <= phnum; i++) {
        for (; o < norder && (i == phnum || (ph[i].type == 1 && regions[order[o]].v < ph[i].vaddr)); o++) {
            const struct exe_region *g = &regions[order[o]];
            struct exe_ph add = { 1, 5 /* PF_R | PF_X */, g->off, g->v, g->v, g->size, g->size, order[o] == 0 ? EXE_SEG_ALIGN : page };
            exe_ph_write(table + (size_t)k++ * phent, is64, &add);
        }
        if (i == phnum) break;
        if (i == note && !moved) continue;
        struct exe_ph e = ph[i];
        if (moved && e.type == 6 /* PT_PHDR */) {
            e.offset = regions[0].off;
            e.vaddr = e.paddr = regions[0].v;
            e.filesz = e.memsz = table_size;
        }
        exe_ph_write(table + (size_t)k++ * phent, is64, &e);
    }
    if (k != entries) { result = -2; goto out; }
    if (moved) memcpy(segs[0], table, table_size);

    int ok = 1;
    for (int r = 0; ok && r < nregions; r++)
        if (regions[r].used) ok = pwrite(wfd, segs[r], (size_t)regions[r].size, (off_t)regions[r].off) == (ssize_t)regions[r].size;
    if (ok && moved) {
        unsigned char w[8];
        if (is64) wr64(w, regions[0].off);
        else wr32(w, (uint32_t)regions[0].off);
        ok = pwrite(wfd, w, word, is64 ? 32 : 28) == (ssize_t)word;
    } else if (ok) {
        ok = pwrite(wfd, table, table_size, (off_t)phoff) == (ssize_t)table_size;
    }
    if (ok) {
        unsigned char c[2];
        wr16(c, (uint16_t)entries);
        ok = pwrite(wfd, c, 2, is64 ? 56 : 44) == 2;
    }
    for (int i = 0; ok && i < nsites; i++) {
        if (sites[i].region < 0) continue;
        for (int j = 0; j < ncodes; j++)
            if (sites[i].off >= codes[j].off && sites[i].off < codes[j].off + codes[j].size)
                ok = pwrite(wfd, codes[j].bytes + (sites[i].off - codes[j].off), sites[i].len, (off_t)sites[i].off) == (ssize_t)sites[i].len;
    }
    result = ok ? (skipped ? -2 : 1) : -1;
out:
    for (int r = 0; r < EXE_MAX_REGIONS; r++) free(segs[r]);
    for (int j = 0; j < ncodes; j++) free(codes[j].bytes);
    free(sites);
    return result;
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
#if defined(__aarch64__)
// The link beside the copy `name` that holds the program's path, made at `link`; `real` is the copy's
// path as the kernel gives it (the cache's folder with its links resolved)
static int own_path_link(const char *dir, const char *name, const char *path, char *link, size_t link_size,
                         char *real, size_t real_size) {
    char resolved[PATH_MAX];
    if (!realpath(dir, resolved) || snprintf(real, real_size, "%s/%s", resolved, name) >= (int)real_size ||
        snprintf(link, link_size, "%s/%s.exe", resolved, name) >= (int)link_size) {
        link[0] = '\0';
        return -1;
    }
    // Every preparation of this program makes the same link (the copy's name stands for its path), so one
    // that is there is used, and never taken away: another copy may be running with it
    char target[PATH_MAX];
    long n = raw_readlinkat(AT_FDCWD, link, target, sizeof(target) - 1);
    if (n > 0) {
        target[n] = '\0';
        if (!strcmp(target, path) && call_orig_syscall(SYS_utimensat, AT_FDCWD, (unsigned long)link, 0, AT_SYMLINK_NOFOLLOW, 0, 0) == 0)
            return 0;
        unlink(link);
    }
    if (symlink(path, link) != 0 && errno != EEXIST) {
        link[0] = '\0';
        return -1;
    }
    return 0;
}
#endif

static const char *prepare_static_program_ex(const char *path, int go_only, char *out, size_t size, int *starting) {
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
    // through ld.so, which needs no exec bit (exec.c). Asked of the open file, which is what is copied.
    char opened[32];
    snprintf(opened, sizeof(opened), "/proc/self/fd/%d", fd);
    if (!go_only && call_orig_syscall(SYS_faccessat, AT_FDCWD, (unsigned long)opened, X_OK, 0, 0, 0) != 0) {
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
    if (access(none, F_OK) == 0) {
        close(fd);
        return path;
    }
    if (!program_cache_begin(dir, starting)) {
        close(fd);
        return path;
    }
    if (access(out, X_OK) == 0) {
        close(fd);
        return out;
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
        int kept = program_unchanged(fd, &st) && program_cache_write_source(none, path) == 0;
        program_cache_end(starting);
        if (kept) program_cache_try_sweep(dir, path, strrchr(none, '/') + 1);
        close(fd);
        return path;
    }

    char tmp[PATH_MAX + 200], link[PATH_MAX + 168] = "", real[PATH_MAX + 168];
    snprintf(tmp, sizeof(tmp), "%s.tmp-%d-%d", out, (int)getpid(), (int)syscall(SYS_gettid));
    int wfd = open(tmp, O_RDWR | O_CREAT | O_EXCL | O_CLOEXEC, 0700);
    // a file that is still being written would be kept half old, half new
    int ok = wfd >= 0 && copy_file_contents(fd, wfd, st.st_size) == 0 && program_unchanged(fd, &st), served = 1;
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
        // the link the copy's own path is read from: the program's path. -2, code its calls cannot reach:
        // the copy runs, and shows its own path
        if (ok && !go) ok = own_path_link(dir, name, path, link, sizeof(link), real, sizeof(real)) == 0 &&
                            redirect_own_path(wfd, real, link) != -1;
#endif
        ok = ok && served && fchmod(wfd, (st.st_mode & 0755) | 0700) == 0;
    }
    if (wfd >= 0) close(wfd);
    close(fd);
    if (!served && program_cache_write_source(none, path) == 0) {
        unlink(tmp);
        program_cache_end(starting);
        program_cache_try_sweep(dir, path, strrchr(none, '/') + 1);
        return path;
    }
    char side[PATH_MAX + 168];
    snprintf(side, sizeof(side), "%s.src", out);
    if (!ok || !program_cache_closed(tmp) || program_cache_write_source(side, path) != 0 || rename(tmp, out) != 0) {
        unlink(tmp);
        program_cache_end(starting);
        return path;
    }
    program_cache_end(starting);
    program_cache_try_sweep(dir, path, name);
    // another may have swept since
    return program_cache_begin(dir, starting) && access(out, X_OK) == 0 ? out : path;
}

static const char *prepare_static_program(const char *path, char *out, size_t size, int *starting) {
    return prepare_static_program_ex(path, 0, out, size, starting);
}
