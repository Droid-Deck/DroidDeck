#ifndef MADV_WIPEONFORK
#define MADV_WIPEONFORK 18
#endif

typedef int (*ddnatv_once_fn)(pthread_once_t *, void (*)(void));

struct ddnatv_left_sigchld { struct sigaction act; pid_t from; };

enum { DDNATV_SETUP_NONE, DDNATV_SETUP_RUNS, DDNATV_SETUP_SET_SIGCHLD };

static pid_t *g_memory_owner;
static struct ddnatv_left_sigchld *g_left_sigchld;
static pid_t g_sigchld_taker;
static int g_borrowed_action;
static pthread_once_t g_once_done = PTHREAD_ONCE_INIT;
static __thread int t_borrowed_setup;
static __thread void (*t_once_init)(void);

static int (*get_real_sigaction(void))(int, const struct sigaction *, struct sigaction *);
static void ddnatv_adopt_sigchld(int alone);
static void ddnatv_set_sigchld(const struct sigaction *act);

static int ddnatv_borrows_memory(void) {
    pid_t owner = g_memory_owner ? __atomic_load_n(g_memory_owner, __ATOMIC_ACQUIRE) : 0;
    return owner && owner != (pid_t)syscall(SYS_getpid) && owner == (pid_t)syscall(SYS_getppid);
}

static void ddnatv_own_memory(void) {
    if (__atomic_load_n(&g_borrowed_action, __ATOMIC_ACQUIRE)) ddnatv_adopt_sigchld(1);
    struct ddnatv_left_sigchld *left = __atomic_load_n(&g_left_sigchld, __ATOMIC_ACQUIRE);
    if (left && left->from == (pid_t)syscall(SYS_getppid)) __atomic_store_n(&g_left_sigchld, NULL, __ATOMIC_RELEASE);
    __atomic_store_n(g_memory_owner, (pid_t)syscall(SYS_getpid), __ATOMIC_RELEASE);
}

static int ddnatv_unowned_copy(void) {
    return g_memory_owner && !__atomic_load_n(g_memory_owner, __ATOMIC_ACQUIRE);
}

static void ddnatv_forked(void) {
    if (g_memory_owner) ddnatv_own_memory();
}

static void ddnatv_once_nothing(void) {}

static ddnatv_once_fn ddnatv_real_once(void) {
    static ddnatv_once_fn real_once = NULL;
    ddnatv_once_fn once = __atomic_load_n(&real_once, __ATOMIC_ACQUIRE);
    if (once) return once;
    once = (ddnatv_once_fn)dlsym(RTLD_NEXT, "pthread_once");
    if (!once) return NULL;
    once(&g_once_done, ddnatv_once_nothing);
    __atomic_store_n(&real_once, once, __ATOMIC_RELEASE);
    return once;
}

static void ddnatv_track_memory_owner(void) {
    ddnatv_real_once();
    size_t size = (size_t)sysconf(_SC_PAGESIZE);
    void *page = mmap(NULL, size, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (page == MAP_FAILED) return;
    if (madvise(page, size, MADV_WIPEONFORK) != 0 || pthread_atfork(NULL, NULL, ddnatv_forked) != 0) {
        munmap(page, size);
        return;
    }
    *(pid_t *)page = (pid_t)syscall(SYS_getpid);
    __atomic_store_n(&g_memory_owner, page, __ATOMIC_RELEASE);
}

static void ddnatv_take_sigchld(void) {
    if (ddnatv_borrows_memory()) return;
    if (ddnatv_unowned_copy()) ddnatv_own_memory();
    const pid_t me = (pid_t)syscall(SYS_getpid);
    uint64_t block = ~(1ull << (SIGSYS - 1)), mask = 0;
    syscall(SYS_rt_sigprocmask, SIG_SETMASK, &block, &mask, sizeof(mask));
    for (;;) {
        pid_t taker = __atomic_load_n(&g_sigchld_taker, __ATOMIC_ACQUIRE);
        if (taker != me && __atomic_compare_exchange_n(&g_sigchld_taker, &taker, me, 0, __ATOMIC_ACQ_REL, __ATOMIC_ACQUIRE)) break;
        sched_yield();
    }
    struct ddnatv_left_sigchld *left;
    while ((left = __atomic_load_n(&g_left_sigchld, __ATOMIC_ACQUIRE))) {
        ddnatv_set_sigchld(&left->act);
        __atomic_compare_exchange_n(&g_left_sigchld, &left, NULL, 0, __ATOMIC_ACQ_REL, __ATOMIC_ACQUIRE);
    }
    __atomic_store_n(&g_sigchld_taker, 0, __ATOMIC_RELEASE);
    syscall(SYS_rt_sigprocmask, SIG_SETMASK, &mask, NULL, sizeof(mask));
}

static void ddnatv_borrowed_init(void) {
    int (*real_sig)(int, const struct sigaction *, struct sigaction *) = get_real_sigaction();
    const int before = t_borrowed_setup;
    t_borrowed_setup = DDNATV_SETUP_RUNS;
    t_once_init();
    if (t_borrowed_setup == DDNATV_SETUP_SET_SIGCHLD) {
        struct ddnatv_left_sigchld *left = mmap(NULL, sizeof(*left), PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
        if (left != MAP_FAILED && real_sig(SIGCHLD, NULL, &left->act) == 0) {
            left->from = (pid_t)syscall(SYS_getpid);
            __atomic_store_n(&g_left_sigchld, left, __ATOMIC_RELEASE);
        }
    }
    t_borrowed_setup = before;
}

int pthread_once(pthread_once_t *control, void (*init)(void)) {
    ddnatv_once_fn once = ddnatv_real_once();
    if (!once) return ENOSYS;
    if (__atomic_load_n(control, __ATOMIC_ACQUIRE) != g_once_done && ddnatv_borrows_memory()) {
        t_once_init = init;
        return once(control, ddnatv_borrowed_init);
    }
    int result = once(control, init);
    if (__atomic_load_n(&g_left_sigchld, __ATOMIC_ACQUIRE)) ddnatv_take_sigchld();
    return result;
}
