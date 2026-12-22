#ifndef MADV_WIPEONFORK
#define MADV_WIPEONFORK 18
#endif

#define DDNATV_REOPENING 1UL

typedef int (*ddnatv_once_fn)(pthread_once_t *, void (*)(void));

static pid_t *g_memory_owner;
static struct { uintptr_t control; void *handler; } g_reopen[8];
static unsigned g_reopen_marks;
static int g_borrowed_action;
static pthread_mutex_t g_reopen_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_once_t g_once_done = PTHREAD_ONCE_INIT;
static __thread void *t_borrowed_handler;
static __thread void (*t_once_init)(void);
static __thread pthread_once_t *t_once_control;

static void *ddnatv_adopt_sigchld(int alone);

static int ddnatv_borrows_memory(void) {
    pid_t owner = g_memory_owner ? __atomic_load_n(g_memory_owner, __ATOMIC_ACQUIRE) : 0;
    return owner && owner != (pid_t)syscall(SYS_getpid) && owner == (pid_t)syscall(SYS_getppid);
}

static void ddnatv_own_memory(void) {
    if (__atomic_load_n(&g_borrowed_action, __ATOMIC_ACQUIRE)) {
        void *own = ddnatv_adopt_sigchld(1);
        for (size_t i = 0; own && i < sizeof(g_reopen) / sizeof(g_reopen[0]); i++)
            if (g_reopen[i].handler == own) g_reopen[i].control = 0;
    }
    __atomic_store_n(g_memory_owner, (pid_t)syscall(SYS_getpid), __ATOMIC_RELEASE);
}

static int ddnatv_unowned_copy(void) {
    return g_memory_owner && !__atomic_load_n(g_memory_owner, __ATOMIC_ACQUIRE);
}

static void ddnatv_forked(void) {
    pthread_mutex_init(&g_reopen_lock, NULL);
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

static int ddnatv_reopen_slot(pthread_once_t *control) {
    if (!__atomic_load_n(&g_reopen_marks, __ATOMIC_SEQ_CST)) return -1;
    for (int i = 0; i < (int)(sizeof(g_reopen) / sizeof(g_reopen[0])); i++)
        if ((__atomic_load_n(&g_reopen[i].control, __ATOMIC_SEQ_CST) & ~DDNATV_REOPENING) == (uintptr_t)control) return i;
    return -1;
}

static void ddnatv_mark_reopen(pthread_once_t *control, void *handler) {
    int slot = ddnatv_reopen_slot(control);
    for (int i = 0; slot < 0 && i < (int)(sizeof(g_reopen) / sizeof(g_reopen[0])); i++) {
        uintptr_t empty = 0;
        if (__atomic_compare_exchange_n(&g_reopen[i].control, &empty, (uintptr_t)control, 0, __ATOMIC_SEQ_CST, __ATOMIC_SEQ_CST)) slot = i;
    }
    if (slot < 0) return;
    __atomic_store_n(&g_reopen[slot].handler, handler, __ATOMIC_SEQ_CST);
    __atomic_store_n(&g_reopen[slot].control, (uintptr_t)control, __ATOMIC_SEQ_CST);
    __atomic_add_fetch(&g_reopen_marks, 1, __ATOMIC_SEQ_CST);
}

static void ddnatv_reopen(pthread_once_t *control) {
    pthread_mutex_lock(&g_reopen_lock);
    int slot = ddnatv_reopen_slot(control);
    if (slot >= 0) {
        uintptr_t reopening = (uintptr_t)control | DDNATV_REOPENING;
        __atomic_store_n(&g_reopen[slot].control, reopening, __ATOMIC_SEQ_CST);
        pthread_once_t state = __atomic_load_n(control, __ATOMIC_SEQ_CST);
        if (state == g_once_done) __atomic_store_n(control, PTHREAD_ONCE_INIT, __ATOMIC_SEQ_CST);
        if (state == g_once_done || state == PTHREAD_ONCE_INIT)
            __atomic_compare_exchange_n(&g_reopen[slot].control, &reopening, 0, 0, __ATOMIC_SEQ_CST, __ATOMIC_SEQ_CST);
    }
    pthread_mutex_unlock(&g_reopen_lock);
}

static void ddnatv_borrowed_init(void) {
    pthread_once_t *control = t_once_control;
    void *before = t_borrowed_handler;
    t_borrowed_handler = NULL;
    t_once_init();
    if (t_borrowed_handler) ddnatv_mark_reopen(control, t_borrowed_handler);
    else t_borrowed_handler = before;
}

int pthread_once(pthread_once_t *control, void (*init)(void)) {
    ddnatv_once_fn once = ddnatv_real_once();
    if (!once) return ENOSYS;
    if ((__atomic_load_n(control, __ATOMIC_SEQ_CST) != g_once_done || ddnatv_reopen_slot(control) >= 0) && ddnatv_borrows_memory()) {
        t_once_control = control;
        t_once_init = init;
        return once(control, ddnatv_borrowed_init);
    }
    if (ddnatv_reopen_slot(control) >= 0 && ddnatv_unowned_copy()) ddnatv_own_memory();
    for (;;) {
        unsigned marks = __atomic_load_n(&g_reopen_marks, __ATOMIC_SEQ_CST);
        int marked = ddnatv_reopen_slot(control) >= 0;
        if (marked) ddnatv_reopen(control);
        int result = once(control, init);
        if (result || (!marked && marks == __atomic_load_n(&g_reopen_marks, __ATOMIC_SEQ_CST))) return result;
        if (ddnatv_reopen_slot(control) < 0 && __atomic_load_n(control, __ATOMIC_SEQ_CST) == g_once_done) return 0;
    }
}
