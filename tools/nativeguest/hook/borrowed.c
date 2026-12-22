#ifndef MADV_WIPEONFORK
#define MADV_WIPEONFORK 18
#endif

typedef int (*ddnatv_once_fn)(pthread_once_t *, void (*)(void));

static pid_t *g_memory_owner;
static pthread_once_t *g_reopen[8];
static unsigned g_reopen_marks;
static pthread_mutex_t g_reopen_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_once_t g_once_done = PTHREAD_ONCE_INIT;
static __thread int t_borrowed_handlers;
static __thread int t_forks_while_borrowing;
static __thread void (*t_once_init)(void);
static __thread pthread_once_t *t_once_control;

static int ddnatv_borrows_memory(void) {
    pid_t owner = g_memory_owner ? __atomic_load_n(g_memory_owner, __ATOMIC_ACQUIRE) : 0;
    return owner && owner != (pid_t)syscall(SYS_getpid) && owner == (pid_t)syscall(SYS_getppid);
}

static void ddnatv_forking(void) {
    t_forks_while_borrowing = __atomic_load_n(&g_reopen_marks, __ATOMIC_SEQ_CST) && ddnatv_borrows_memory();
}

static void ddnatv_forked(void) {
    pthread_mutex_init(&g_reopen_lock, NULL);
    if (t_forks_while_borrowing) memset(g_reopen, 0, sizeof(g_reopen));
    if (g_memory_owner) __atomic_store_n(g_memory_owner, (pid_t)syscall(SYS_getpid), __ATOMIC_RELEASE);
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
    if (madvise(page, size, MADV_WIPEONFORK) != 0 || pthread_atfork(ddnatv_forking, NULL, ddnatv_forked) != 0) {
        munmap(page, size);
        return;
    }
    *(pid_t *)page = (pid_t)syscall(SYS_getpid);
    __atomic_store_n(&g_memory_owner, page, __ATOMIC_RELEASE);
}

static int ddnatv_reopen_marked(pthread_once_t *control) {
    if (!__atomic_load_n(&g_reopen_marks, __ATOMIC_SEQ_CST)) return 0;
    for (size_t i = 0; i < sizeof(g_reopen) / sizeof(g_reopen[0]); i++)
        if (__atomic_load_n(&g_reopen[i], __ATOMIC_SEQ_CST) == control) return 1;
    return 0;
}

static void ddnatv_mark_reopen(pthread_once_t *control) {
    if (ddnatv_reopen_marked(control)) return;
    for (size_t i = 0; i < sizeof(g_reopen) / sizeof(g_reopen[0]); i++) {
        pthread_once_t *empty = NULL;
        if (!__atomic_compare_exchange_n(&g_reopen[i], &empty, control, 0, __ATOMIC_SEQ_CST, __ATOMIC_SEQ_CST)) continue;
        __atomic_add_fetch(&g_reopen_marks, 1, __ATOMIC_SEQ_CST);
        return;
    }
}

static void ddnatv_reopen(pthread_once_t *control) {
    pthread_mutex_lock(&g_reopen_lock);
    for (size_t i = 0; i < sizeof(g_reopen) / sizeof(g_reopen[0]); i++) {
        if (__atomic_load_n(&g_reopen[i], __ATOMIC_SEQ_CST) != control) continue;
        pthread_once_t state = __atomic_load_n(control, __ATOMIC_SEQ_CST);
        if (state != g_once_done && state != PTHREAD_ONCE_INIT) break;
        if (state == g_once_done) __atomic_store_n(control, PTHREAD_ONCE_INIT, __ATOMIC_SEQ_CST);
        __atomic_store_n(&g_reopen[i], NULL, __ATOMIC_SEQ_CST);
        break;
    }
    pthread_mutex_unlock(&g_reopen_lock);
}

static void ddnatv_borrowed_init(void) {
    pthread_once_t *control = t_once_control;
    int before = t_borrowed_handlers;
    t_once_init();
    if (t_borrowed_handlers != before) ddnatv_mark_reopen(control);
}

int pthread_once(pthread_once_t *control, void (*init)(void)) {
    ddnatv_once_fn once = ddnatv_real_once();
    if (!once) return ENOSYS;
    if ((__atomic_load_n(control, __ATOMIC_SEQ_CST) != g_once_done || ddnatv_reopen_marked(control)) && ddnatv_borrows_memory()) {
        t_once_control = control;
        t_once_init = init;
        return once(control, ddnatv_borrowed_init);
    }
    for (;;) {
        unsigned marks = __atomic_load_n(&g_reopen_marks, __ATOMIC_SEQ_CST);
        int marked = ddnatv_reopen_marked(control);
        if (marked) ddnatv_reopen(control);
        int result = once(control, init);
        if (result || (!marked && marks == __atomic_load_n(&g_reopen_marks, __ATOMIC_SEQ_CST))) return result;
        if (!ddnatv_reopen_marked(control) && __atomic_load_n(control, __ATOMIC_SEQ_CST) == g_once_done) return 0;
    }
}
