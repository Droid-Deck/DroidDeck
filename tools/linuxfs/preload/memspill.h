#pragma once

#include <stdint.h>

// Shared by libddsession.so, inside the programs memspill.c lists, and the tool (ddspill) that moves their cold memory to a file.
//
// No thread of the program is made to do anything: registers that are written back, or a system call made in a thread's
// name, cost it vector state and restart the timeout it waits for. All that has to happen inside is done by the mover, a
// process of its own that shares the program's memory (zr_mover() in zram.c). It holds the threads with ptrace, which
// stop and go on unchanged. If the tool dies, the mover sees its pipe end and lets go. If the mover dies, the kernel does.
//
//  1. The tool reads dd_spill (dynamic symbol of libddsession.so) and leaves the process alone unless magic matches and
//     status is DD_SPILL_IDLE, DD_SPILL_WRITE or DD_SPILL_ARMED. It stores its pipes, its file and then its pid in tool
//     and sends SIGURG. The mover opens them through /proc and answers with its own pid.
//  2. DD_MOVE_HOLD stops every thread, for value ms at most. The first time it arms the net and answers DD_MOVE_LATER,
//     with the threads running again: one stopped inside the old madvise() could still discard memory unseen. It answers
//     that too while busy is not 0 or a thread's pc is in entry[i] < pc < entry[i] + entry_len[i].
//     Held longer than DD_MOVE_HOLD_MS without another order, the threads go on and the mover ends: its last answer,
//     DD_MOVE_LET_GO, says how long they were held. Times are lengths in us: the tool's clock may be another one.
//  3. Held: DD_MOVE_TABLE is followed by value bytes, a table for every page such a file is mapped at now, by
//     /proc/pid/maps, and every page about to be mapped. The mover puts it in new memory, makes it the one in use and
//     unmaps the old one. The tool does not write there itself: when it is late, the program may have that memory.
//  4. Held: DD_MOVE_MAP sets the bits of count runs, which follow the order, and maps the file there. DD_MOVE_GO lets the
//     threads go on.
// A mover that holds the threads also holds <control file>.move alone, which a write into another process takes part in
// (vmwrite.c), so no such write falls between the comparison and the mapping. Without that file nothing is moved.
// The tool never moves the table, nor what is in own[]: the mover writes there while the threads are held.
#define DD_SPILL_MAGIC 0x324c4c4950534444ULL  // "DDSPILL2"
#define DD_SPILL_NAME ".dd-spill-"
#define DD_SPILL_PAGE 4096ULL
#define DD_SPILL_MOVES 64
#define DD_MOVE_OWN 5
#define DD_MOVE_RUNS 256
#ifndef DD_MOVE_HOLD_MS
#define DD_MOVE_HOLD_MS 300
#endif

enum {
  DD_SPILL_OFF = 0,        // not a program memspill.c lists
  DD_SPILL_IDLE = 1,       // dd_spill_arm() can be called
  DD_SPILL_ARMED = 2,      // memory may be spilled
  DD_SPILL_WRITE = 3,      // only a tracer can write the code
  DD_SPILL_BAD_CODE = -1,  // this libc's madvise() or mremap() does not look as expected
  DD_SPILL_NO_ROOM = -2,   // no memory for the jump within reach of libc
  DD_SPILL_NO_EXEC = -3,   // the kernel refused to make the jump executable
};

// Page aligned, sorted by address, not overlapping. first is the number of the run's first page in the bitmap.
struct dd_spill_run {
  uint64_t start, end, first;
};

// Followed by runs[count], then by a bitmap of 64-bit words: a set bit is a page the file may be mapped at.
struct dd_spill_table {
  uint64_t count;
  struct dd_spill_run runs[];
};

struct dd_spill_state {
  uint64_t magic;
  int32_t status;
  uint32_t busy;  // threads that may already have looked at the table
  uint64_t table;
  uint64_t entry[2], entry_len[2];
  uint64_t site[2], code_len;
  uint8_t code[2][8];
  uint32_t moves, every;  // every: moved[] is full, so each discard looks at /proc/self/maps
  uint64_t moved[DD_SPILL_MOVES][2];
  uint64_t lookups, discarded, zeroed;  // reads of /proc/self/maps, and bytes given back by each way
  int32_t orders, answers, file;  // descriptors of the tool
  uint32_t tool;                  // its pid, until the mover has started
  uint64_t own[DD_MOVE_OWN][2];
};

enum { DD_MOVE_HOLD = 1, DD_MOVE_TABLE, DD_MOVE_MAP, DD_MOVE_GO };
enum { DD_MOVE_DONE = 0, DD_MOVE_NEVER = 4, DD_MOVE_LATER = 5, DD_MOVE_STUCK = 6, DD_MOVE_LET_GO = 7 };

struct dd_move_order {
  uint32_t what, count;
  uint64_t value;
};

struct dd_move_run {
  uint64_t start, bytes, offset, protection;
};

// value: with DD_MOVE_HOLD when the first thread was stopped, with DD_MOVE_GO for how long, in microseconds; with
// DD_MOVE_MAP how many runs are mapped.
struct dd_move_answer {
  int64_t result, value;
};

extern struct dd_spill_state dd_spill;
int dd_spill_arm(void);
