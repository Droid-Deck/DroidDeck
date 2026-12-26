#ifdef DDNATV_HAVE_GOSYS

#define LIBC_THUNK_WORDS 9u
#define LIBC_THUNK_SIZE (LIBC_THUNK_WORDS * 4u)
#define LIBC_MAX_SITES 4096u
#define LIBC_LOOK_BACK 64u
#define LIBC_NOP 0xd503201fu
#define LIBC_NR_SET_TID_ADDRESS 96
#define LIBC_NR_NONE (-1)
#define LIBC_NR_ANY (-2)
#define LIBC_PT_DYNAMIC 2u
#define LIBC_DT_SONAME 14u
#define LIBC_DT_FLAGS_1 0x6ffffffbu
#define LIBC_DF_1_PIE 0x08000000u
#define LIBC_SHF_EXECINSTR 4u
#define LIBC_SHT_NOBITS 8u

struct libc_site {
    uint64_t svc_v;
    struct gosys_libc_site saved;
    int in_place;
};

struct libc_scan {
    struct libc_site *sites;
    uint32_t count;
    int has_libc, failed;
};

static int libc_call_has_path(int nr) {
    switch (nr) {
    case SYS_setxattr: case SYS_lsetxattr: case SYS_getxattr: case SYS_lgetxattr: case SYS_listxattr:
    case SYS_llistxattr: case SYS_removexattr: case SYS_lremovexattr: case SYS_getcwd: case SYS_inotify_add_watch:
    case SYS_mknodat: case SYS_mkdirat: case SYS_unlinkat: case SYS_symlinkat: case SYS_linkat: case 38:
    case SYS_statfs: case SYS_truncate: case SYS_faccessat: case SYS_chdir: case SYS_chroot: case SYS_fchmodat:
    case SYS_fchownat: case SYS_openat: case SYS_readlinkat: case 79: case SYS_utimensat: case SYS_bind:
    case SYS_connect: case SYS_sendto: case SYS_sendmsg: case SYS_execve: case SYS_name_to_handle_at:
    case SYS_renameat2: case 291:
        return 1;
    default:
        return 0;
    }
}

static int a64_is_branch(uint32_t insn) {
    return (insn & 0x7c000000u) == 0x14000000u || (insn & 0xfe000000u) == 0x54000000u ||
           (insn & 0x7e000000u) == 0x34000000u || (insn & 0x7e000000u) == 0x36000000u ||
           (insn & 0xfe000000u) == 0xd6000000u;
}

static int a64_is_call(uint32_t insn) {
    return (insn & 0xfc000000u) == 0x94000000u || (insn & 0xfffffc1fu) == 0xd63f0000u;
}

static int a64_is_data_processing(uint32_t insn) {
    uint32_t op = (insn >> 25) & 15;
    return op == 8 || op == 9 || op == 5 || op == 13;
}

static int a64_is_plain_memory(uint32_t insn) {
    return ((insn >> 25) & 5) == 4 && (insn & 0x3b000000u) != 0x18000000u && (insn & 0x3f000000u) != 0x08000000u;
}

static int a64_can_move(uint32_t insn) {
    if ((insn & 0x1f000000u) == 0x10000000u) return 0;
    return a64_is_data_processing(insn) || a64_is_plain_memory(insn);
}

static int a64_writes_x8(uint32_t insn) {
    if (a64_is_data_processing(insn)) return (insn & 31) == 8;
    if (((insn >> 25) & 5) != 4) return 0;
    int pair = (insn & 0x3a000000u) == 0x28000000u;
    return (insn & 31) == 8 || (pair && ((insn >> 10) & 31) == 8);
}

static int libc_call_number(const unsigned char *code, size_t svc) {
    int crossed = 0;
    for (size_t back = 1; back <= LIBC_LOOK_BACK && back * 4 <= svc; back++) {
        uint32_t insn = rd32(code + svc - back * 4);
        if (insn == GO_SVC && !crossed) continue;
        if (a64_is_call(insn)) return LIBC_NR_NONE;
        if (a64_is_branch(insn)) {
            crossed = 1;
            continue;
        }
        if ((insn & 0x7fe0001fu) == 0x52800008u && !crossed) return (int)((insn >> 5) & 0xffff);
        if (a64_writes_x8(insn)) return LIBC_NR_ANY;
    }
    return LIBC_NR_NONE;
}

static void libc_scan_code(int fd, struct libc_scan *scan, uint64_t offset, uint64_t vaddr, uint64_t size) {
    if (size < 8 || size > DDNATV_STATIC_MAX_CODE || (offset & 3) != 0) return;
    unsigned char *code = (unsigned char *)malloc((size_t)size);
    if (!code || pread(fd, code, (size_t)size, (off_t)offset) != (ssize_t)size) {
        free(code);
        scan->failed = 1;
        return;
    }
    for (size_t at = 4; at + 8 <= size && !scan->failed; at += 4) {
        if (rd32(code + at) != GO_SVC) continue;
        int nr = libc_call_number(code, at);
        if (nr == LIBC_NR_SET_TID_ADDRESS) scan->has_libc = 1;
        if (nr != LIBC_NR_ANY && !libc_call_has_path(nr)) continue;
        if (scan->count == LIBC_MAX_SITES) {
            scan->failed = 1;
            break;
        }
        uint32_t before = rd32(code + at - 4);
        struct libc_site *site = &scan->sites[scan->count];
        site->in_place = nr == LIBC_NR_ANY && a64_can_move(before);
        site->svc_v = vaddr + at;
        site->saved.file_off = offset + at - (site->in_place ? 4 : 0);
        site->saved.original = site->in_place ? before : GO_SVC;
        site->saved.branch = 0;
        scan->count++;
    }
    free(code);
}

static int libc_scan_sections(int fd, struct libc_scan *scan, uint64_t *end) {
    unsigned char eh[64], sh[64];
    if (pread(fd, eh, sizeof(eh), 0) != (ssize_t)sizeof(eh)) return -1;
    uint64_t shoff = go_rd64(eh + 40);
    uint16_t shentsize = rd16(eh + 58), shnum = rd16(eh + 60);
    if (shoff == 0 || shnum == 0) return 0;
    if (shentsize != sizeof(sh) || shnum > ELF_MAX_SECTIONS) return -1;
    if (shoff + (uint64_t)shnum * sizeof(sh) > *end) *end = shoff + (uint64_t)shnum * sizeof(sh);
    int code = 0;
    for (uint16_t i = 0; i < shnum; i++) {
        if (pread(fd, sh, sizeof(sh), (off_t)(shoff + (uint64_t)i * sizeof(sh))) != (ssize_t)sizeof(sh)) return -1;
        uint32_t type = rd32(sh + 4);
        uint64_t offset = go_rd64(sh + 24), size = go_rd64(sh + 32);
        if (type == 0 || type == LIBC_SHT_NOBITS) continue;
        if (offset + size > *end) *end = offset + size;
        if (!(go_rd64(sh + 8) & LIBC_SHF_EXECINSTR)) continue;
        code = 1;
        libc_scan_code(fd, scan, offset, go_rd64(sh + 16), size);
    }
    return code;
}

static int libc_is_program(int fd, const struct go_ph *ph, int n, uint16_t etype) {
    if (etype == GO_ET_EXEC) return 1;
    if (etype != GO_ET_DYN) return 0;
    for (int i = 0; i < n; i++) {
        if (ph[i].type != LIBC_PT_DYNAMIC) continue;
        int pie = 0;
        for (uint64_t at = 0; at + 16 <= ph[i].filesz; at += 16) {
            unsigned char entry[16];
            if (pread(fd, entry, sizeof(entry), (off_t)(ph[i].offset + at)) != (ssize_t)sizeof(entry)) return 0;
            uint64_t tag = go_rd64(entry);
            if (tag == 0) break;
            if (tag == LIBC_DT_SONAME) return 0;
            if (tag == LIBC_DT_FLAGS_1) pie = (go_rd64(entry + 8) & LIBC_DF_1_PIE) != 0;
        }
        return pie;
    }
    return 0;
}

static int libc_spare_header(const struct go_ph *ph, int n) {
    static const uint32_t spare[] = { GO_PT_NULL, GO_PT_NOTE };
    for (size_t k = 0; k < sizeof(spare) / sizeof(spare[0]); k++)
        for (int i = 0; i < n; i++)
            if (ph[i].type == spare[k]) return i;
    return -1;
}

static int libc_write_thunk(unsigned char *thunk, struct libc_site *site, uint64_t thunk_v, uint64_t entry_v) {
    uint64_t site_v = site->svc_v - (site->in_place ? 4 : 0);
    uint32_t words[LIBC_THUNK_WORDS] = {
        site->in_place ? site->saved.original : LIBC_NOP,
        0xf81f0ffeu,
        go_branch(0x94000000u, (int64_t)entry_v - (int64_t)(thunk_v + 8)),
        0xf84107feu,
        site->in_place ? go_branch(0x14000000u, (int64_t)site->svc_v - (int64_t)(thunk_v + 16))
                       : go_branch(0x14000000u, 12),
        0xf84107feu,
        go_branch(0x14000000u, (int64_t)(site->svc_v + 4) - (int64_t)(thunk_v + 24)),
        GO_SVC,
        go_branch(0x14000000u, (int64_t)(site->svc_v + 4) - (int64_t)(thunk_v + 32)),
    };
    site->saved.branch = go_branch(0x14000000u, (int64_t)thunk_v - (int64_t)site_v);
    for (uint32_t i = 0; i < LIBC_THUNK_WORDS; i++) {
        if (words[i] == 0) return 0;
        wr32(thunk + 4 * i, words[i]);
    }
    return site->saved.branch != 0;
}

static int libc_read_trailer(int fd, uint64_t size, struct gosys_libc_trailer *t) {
    if (size < sizeof(*t) || pread(fd, t, sizeof(*t), (off_t)(size - sizeof(*t))) != (ssize_t)sizeof(*t)) return 0;
    return memcmp(t->magic, "CXLIBEND", 8) == 0 && t->cave_off < size && t->total_size == size - t->cave_off &&
           t->file_size <= t->cave_off && t->sites <= LIBC_MAX_SITES && t->table_len % 56 == 0 &&
           t->table_len <= GO_MAX_PH * 56 && t->table_off + t->table_len <= t->file_size &&
           t->sites_off >= t->cave_off &&
           t->sites_off + (uint64_t)t->sites * sizeof(struct gosys_libc_site) <= size - sizeof(*t) &&
           t->saved_off >= t->cave_off && t->saved_off + t->table_len <= size - sizeof(*t);
}

static int libc_make_header(struct gosys_hdr *h) {
    memset(h, 0, sizeof(*h));
    memcpy(h->magic, "CXGOSYS1", 8);
    h->version = GOSYS_VERSION;
    if (go_make_header(h) != 0) return 0;
    h->flags |= GOSYS_FLAG_LIBC;
    return 1;
}

static int libc_is_current(int fd, const struct gosys_libc_trailer *t) {
    struct gosys_hdr h;
    struct go_ph ph[GO_MAX_PH];
    uint16_t etype, machine;
    int n = go_read_phdrs(fd, ph, &etype, &machine), mapped = 0;
    if (t->version != GOSYS_VERSION || !libc_make_header(&h)) return 0;
    for (int i = 0; i < n; i++) mapped |= ph[i].type == GO_PT_LOAD && ph[i].offset == t->cave_off;
    size_t len = t->sites * sizeof(struct gosys_libc_site);
    unsigned char *have = (unsigned char *)malloc(GOSYS_BLOB_SIZE + len);
    int same = have && mapped && pread(fd, have, GOSYS_BLOB_SIZE, (off_t)t->cave_off) == (ssize_t)GOSYS_BLOB_SIZE &&
               pread(fd, have + GOSYS_BLOB_SIZE, len, (off_t)t->sites_off) == (ssize_t)len;
    if (same) {
        memcpy(&h.scratch_rel, have + offsetof(struct gosys_hdr, scratch_rel), sizeof(h.scratch_rel));
        same = memcmp(have, &h, sizeof(h)) == 0 &&
               memcmp(have + sizeof(h), gosys_blob + sizeof(h), GOSYS_BLOB_SIZE - sizeof(h)) == 0;
    }
    for (uint32_t i = 0; same && i < t->sites; i++) {
        struct gosys_libc_site site;
        unsigned char word[4];
        memcpy(&site, have + GOSYS_BLOB_SIZE + i * sizeof(site), sizeof(site));
        same = pread(fd, word, 4, (off_t)site.file_off) == 4 && rd32(word) == site.branch;
    }
    free(have);
    return same;
}

static int libc_half_written(const unsigned char *word, uint32_t from, uint32_t to) {
    unsigned char a[4], b[4];
    wr32(a, from);
    wr32(b, to);
    for (int n = 0; n <= 4; n++)
        if (memcmp(word, b, (size_t)n) == 0 && memcmp(word + n, a + n, (size_t)(4 - n)) == 0) return 1;
    return 0;
}

static int libc_undo(int fd, int wfd, const struct gosys_libc_trailer *t) {
    size_t len = t->sites * sizeof(struct gosys_libc_site);
    struct gosys_libc_site *sites = (struct gosys_libc_site *)malloc(len + 1);
    unsigned char table[GO_MAX_PH * 56], word[4];
    int ok = sites && pread(fd, sites, len, (off_t)t->sites_off) == (ssize_t)len &&
             pread(fd, table, t->table_len, (off_t)t->saved_off) == (ssize_t)t->table_len;
    for (uint32_t i = t->sites; ok && i-- > 0;) {
        if (sites[i].file_off + 4 > t->file_size || pread(fd, word, 4, (off_t)sites[i].file_off) != 4) ok = 0;
        if (ok && rd32(word) == sites[i].original) continue;
        if (!ok || (!libc_half_written(word, sites[i].original, sites[i].branch) &&
                    !libc_half_written(word, sites[i].branch, sites[i].original))) {
            ok = 0;
            break;
        }
        wr32(word, sites[i].original);
        if (go_pwrite_all(wfd, word, 4, sites[i].file_off) != 0) {
            free(sites);
            return DDNATV_STATIC_UNSAFE;
        }
    }
    free(sites);
    if (!ok) return -1;
    if (go_pwrite_all(wfd, table, t->table_len, t->table_off) != 0) return DDNATV_STATIC_UNSAFE;
    return ftruncate(wfd, (off_t)t->file_size);
}

static int libc_new_table(int fd, const struct go_ph *ph, int n, int rw, uint64_t rw_memsz, uint64_t cave_off,
                          uint64_t cave_v, uint64_t total, unsigned char *saved, unsigned char *table) {
    size_t len = (size_t)n * 56;
    int spare = libc_spare_header(ph, n), last = -1;
    if (spare < 0 || pread(fd, saved, len, (off_t)ph[0].pos) != (ssize_t)len) return 0;
    for (int i = 0; i < n; i++)
        if (ph[i].type == GO_PT_LOAD) last = i;
    memcpy(table, saved, len);
    go_wr64(table + rw * 56 + 40, rw_memsz);
    unsigned char added[56];
    wr32(added, GO_PT_LOAD);
    wr32(added + 4, 4u | GO_PF_X);
    go_wr64(added + 8, cave_off);
    go_wr64(added + 16, cave_v);
    go_wr64(added + 24, cave_v);
    go_wr64(added + 32, total);
    go_wr64(added + 40, total);
    go_wr64(added + 48, GO_SEGMENT_ALIGN);
    int at = spare < last ? last : last + 1;
    memmove(table + spare * 56, table + (spare + 1) * 56, (size_t)(n - spare - 1) * 56);
    memmove(table + (at + 1) * 56, table + at * 56, (size_t)(n - at - 1) * 56);
    memcpy(table + at * 56, added, sizeof(added));
    return 1;
}

static int libc_write_all(int fd, int wfd, const struct libc_scan *scan, const unsigned char *image,
                          const struct gosys_libc_trailer *t, const unsigned char *saved, const unsigned char *table) {
    unsigned char word[4];
    int written = go_pwrite_all(wfd, image, t->total_size, t->cave_off) == 0;
    if (!written || go_pwrite_all(wfd, table, t->table_len, t->table_off) != 0) {
        if (written && go_pwrite_all(wfd, saved, t->table_len, t->table_off) != 0) return DDNATV_STATIC_UNSAFE;
        (void)!ftruncate(wfd, (off_t)t->file_size);
        return -1;
    }
    for (uint32_t i = 0; i < scan->count; i++) {
        wr32(word, scan->sites[i].saved.branch);
        if (go_pwrite_all(wfd, word, 4, scan->sites[i].saved.file_off) != 0) {
            return libc_undo(fd, wfd, t) == 0 ? -1 : DDNATV_STATIC_UNSAFE;
        }
    }
    return 1;
}

static int libc_add_code(int fd, int *wfd, const char *path, const struct stat *st, int *made_writable,
                         const struct go_ph *ph, int n, struct libc_scan *scan) {
    int rw = -1;
    uint64_t end_v = 0;
    for (int i = 0; i < n; i++) {
        if (ph[i].type != GO_PT_LOAD || ph[i].vaddr + ph[i].memsz <= end_v) continue;
        end_v = ph[i].vaddr + ph[i].memsz;
        rw = i;
    }
    if (rw < 0 || !(ph[rw].flags & GO_PF_W)) return 0;

    struct gosys_hdr h;
    if (!libc_make_header(&h)) return 0;

    uint64_t scratch_v = go_align_up(end_v, 64);
    uint64_t cave_v = go_align_up(scratch_v + GOSYS_SCRATCH_SIZE, GO_SEGMENT_ALIGN);
    uint64_t thunks = go_align_up(GOSYS_BLOB_SIZE, 16);
    uint64_t sites = go_align_up(thunks + (uint64_t)scan->count * LIBC_THUNK_SIZE, 16);
    uint64_t saved_at = sites + (uint64_t)scan->count * sizeof(struct gosys_libc_site);
    uint64_t trailer = go_align_up(saved_at + (uint64_t)n * 56, 64);
    struct gosys_libc_trailer t;
    memset(&t, 0, sizeof(t));
    memcpy(t.magic, "CXLIBEND", 8);
    t.version = GOSYS_VERSION;
    t.total_size = (uint32_t)(trailer + sizeof(t));
    t.cave_off = go_align_up((uint64_t)st->st_size, GO_SEGMENT_ALIGN);
    t.file_size = (uint64_t)st->st_size;
    t.table_off = ph[0].pos;
    t.table_len = (uint32_t)n * 56;
    t.sites = scan->count;
    t.sites_off = t.cave_off + sites;
    t.saved_off = t.cave_off + saved_at;

    unsigned char saved[GO_MAX_PH * 56], table[GO_MAX_PH * 56];
    if (!libc_new_table(fd, ph, n, rw, scratch_v - ph[rw].vaddr + GOSYS_SCRATCH_SIZE, t.cave_off, cave_v, t.total_size,
                        saved, table))
        return 0;
    unsigned char *image = (unsigned char *)calloc(1, t.total_size);
    if (!image) return -1;
    memcpy(image, gosys_blob, GOSYS_BLOB_SIZE);
    h.scratch_rel = (int64_t)scratch_v - (int64_t)cave_v;
    memcpy(image, &h, sizeof(h));
    int linked = 1;
    for (uint32_t i = 0; i < scan->count && linked; i++) {
        uint64_t at = thunks + (uint64_t)i * LIBC_THUNK_SIZE;
        linked = libc_write_thunk(image + at, &scan->sites[i], cave_v + at, cave_v + GOSYS_LIBC_OFF);
        memcpy(image + sites + i * sizeof(struct gosys_libc_site), &scan->sites[i].saved, sizeof(struct gosys_libc_site));
    }
    memcpy(image + saved_at, saved, t.table_len);
    memcpy(image + trailer, &t, sizeof(t));
    int rc = 0;
    if (linked) {
        if (*wfd < 0) *wfd = go_open_for_write(fd, st, path, made_writable);
        rc = *wfd < 0 ? -1 : libc_write_all(fd, *wfd, scan, image, &t, saved, table);
    }
    free(image);
    return rc;
}

static int prepare_libc_program(int fd, const char *path, const struct stat *st) {
    struct stat now = *st;
    struct gosys_libc_trailer t;
    int wfd = -1, made_writable = 0, rc = 0;
    if (libc_read_trailer(fd, (uint64_t)now.st_size, &t)) {
        if (!go_disabled() && libc_is_current(fd, &t)) return 0;
        wfd = go_open_for_write(fd, st, path, &made_writable);
        rc = wfd < 0 ? -1 : libc_undo(fd, wfd, &t);
        if (rc == 0) rc = fstat(fd, &now) != 0 ? -1 : 1;
    }

    struct go_ph ph[GO_MAX_PH];
    uint16_t etype = 0, machine = 0;
    int n = rc < 0 || go_disabled() ? -1 : go_read_phdrs(fd, ph, &etype, &machine);
    if (n > 0 && libc_is_program(fd, ph, n, etype)) {
        struct libc_scan scan = { (struct libc_site *)calloc(LIBC_MAX_SITES, sizeof(struct libc_site)), 0, 0, 0 };
        uint64_t end = ph[0].pos + (uint64_t)n * 56;
        for (int i = 0; i < n; i++)
            if (ph[i].type == GO_PT_LOAD && ph[i].offset + ph[i].filesz > end) end = ph[i].offset + ph[i].filesz;
        int sections = scan.sites ? libc_scan_sections(fd, &scan, &end) : -1;
        for (int i = 0; sections == 0 && i < n; i++)
            if (ph[i].type == GO_PT_LOAD && (ph[i].flags & GO_PF_X))
                libc_scan_code(fd, &scan, ph[i].offset, ph[i].vaddr, ph[i].filesz);
        if (sections >= 0 && !scan.failed && scan.has_libc && scan.count > 0 && (uint64_t)now.st_size <= end) {
            int added = libc_add_code(fd, &wfd, path, &now, &made_writable, ph, n, &scan);
            if (added != 0) rc = added;
        }
        free(scan.sites);
    }

    if (wfd >= 0) {
        const struct timespec times[2] = { st->st_atim, st->st_mtim };
        futimens(wfd, times);
        close(wfd);
    }
    if (made_writable) fchmod(fd, st->st_mode & 07777);
    return rc;
}

#endif
