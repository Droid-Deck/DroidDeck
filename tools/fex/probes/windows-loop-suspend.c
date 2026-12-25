/* windows-loop-suspend <kind> <out>, built for x86-64 and x86 and run under Proton: a thread runs a loop with a
 * known result while the main thread suspends it, reads its context and resumes it over and over. Kinds: jcc
 * (conditional back edge), loop (LOOP), jmp (unconditional back edge), rep (REPE CMPSB). The loop's result must
 * be exact, and a context read at the loop head must fit. Exits with 0 only if all of that holds. */
#include <windows.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define N 600000000u
#define REP_SIZE (16u << 20)
#ifdef _WIN64
#define AX Rax
#define BX Rbx
#define CX Rcx
#define IP Rip
#define LEA_HEAD "lea 1f(%%rip),%%rax\n mov %%rax,%[head]\n xorl %%eax,%%eax\n"
#else
#define AX Eax
#define BX Ebx
#define CX Ecx
#define IP Eip
#define LEA_HEAD "movl $1f,%[head]\n"
#endif

static volatile ULONG_PTR head;
static volatile LONG bad_result, finished;
static const char *kind;
static char *buf1, *buf2;

static DWORD WINAPI worker( void *arg )
{
    if (!strcmp( kind, "jcc" ))
    {
        unsigned int a = 0, b = 0, n = N;
        __asm__ volatile( LEA_HEAD "1: addl $1,%%eax\n addl $3,%%ebx\n decl %%ecx\n jnz 1b\n"
                          : "=&a"(a), "+b"(b), "+c"(n), [head] "=m"(head) : "0"(0) : "cc" );
        if (a != N || b != 3u * N || n) bad_result = 1;
    }
    else if (!strcmp( kind, "loop" ))
    {
        unsigned int a, b = 0, n = N / 2;
        __asm__ volatile( LEA_HEAD "1: addl $1,%%eax\n addl $3,%%ebx\n loop 1b\n"
                          : "=&a"(a), "+b"(b), "+c"(n), [head] "=m"(head) : "0"(0) : "cc" );
        if (a != N / 2 || b != 3u * (N / 2) || n) bad_result = 1;
    }
    else if (!strcmp( kind, "jmp" ))
    {
        unsigned int a, b = 0, n = N;
        __asm__ volatile( LEA_HEAD "1: addl $1,%%eax\n addl $3,%%ebx\n decl %%ecx\n jz 2f\n jmp 1b\n 2:\n"
                          : "=&a"(a), "+b"(b), "+c"(n), [head] "=m"(head) : "0"(0) : "cc" );
        if (a != N || b != 3u * N || n) bad_result = 1;
    }
    else
    {
        int i;
        for (i = 0; i < 200; i++)
        {
            const char *s = buf1, *d = buf2;
            size_t n = REP_SIZE;
            unsigned char eq;
            __asm__ volatile( "cld\n repe cmpsb\n sete %0\n" : "=q"(eq), "+S"(s), "+D"(d), "+c"(n) :: "cc", "memory" );
            /* the only difference is the last byte */
            if (eq || n || s != buf1 + REP_SIZE || d != buf2 + REP_SIZE) bad_result = 1;
        }
    }
    finished = 1;
    return 0;
}

int main( int argc, char **argv )
{
    unsigned int suspends = 0, at_head = 0, misfit = 0;
    BOOL ok;
    DWORD start = GetTickCount();
    HANDLE thread;
    FILE *f;

    if (argc < 3 || !(f = fopen( argv[2], "a" )))
    {
        fprintf( stderr, "usage: %s <kind> <writable output file>\n", argv[0] );
        return 2;
    }
    kind = argv[1];
    buf1 = calloc( 1, REP_SIZE );
    buf2 = calloc( 1, REP_SIZE );
    buf2[REP_SIZE - 1] = 1;
    thread = CreateThread( NULL, 0, worker, NULL, 0, NULL );
    while (!finished && GetTickCount() - start < 60000)
    {
        CONTEXT c = { .ContextFlags = CONTEXT_CONTROL | CONTEXT_INTEGER };
        Sleep( 2 );
        if (SuspendThread( thread ) == (DWORD)-1) break;
        if (GetThreadContext( thread, &c ) && head && c.IP == head)
        {
            unsigned int a = c.AX, b = c.BX, n = c.CX, total = strcmp( kind, "loop" ) ? N : N / 2;
            at_head++;
            if (b != 3u * a || a + n != total) misfit++;
        }
        ResumeThread( thread );
        suspends++;
    }
    WaitForSingleObject( thread, 5000 );
    /* a loop that never looks for a suspend is still caught once, when it ends */
    ok = finished && !bad_result && !misfit && suspends > 1;
    fprintf( f, "%s %u-bit finished %ld result %s suspends %u at-head %u misfit %u ms %lu\n", kind,
             (unsigned int)sizeof(void *) * 8, finished, ok ? "ok" : "WRONG", suspends, at_head, misfit,
             GetTickCount() - start );
    fclose( f );
    ExitProcess( !ok );
}
