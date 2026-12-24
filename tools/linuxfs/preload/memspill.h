#pragma once

#include <stdint.h>

// Shared by memspill.c, inside the programs it lists, and the tool that moves its cold memory to a file.
//
// The tool, with every thread stopped:
//  1. Reads dd_spill (dynamic symbol of libddsession.so) and leaves the process alone unless magic matches and
//     status is DD_SPILL_IDLE or DD_SPILL_ARMED.
//  2. IDLE: runs dd_spill_arm() on one thread and reads status again. DD_SPILL_WRITE: the kernel lets only a tracer
//     change code, so writes the code_len bytes of code[i] at site[i] for both i, and stores DD_SPILL_ARMED in status.
//     On x86-64, where the jump covers more than one instruction, no thread may stand inside entry[i] meanwhile.
//     Then lets the process go on and comes back later: a thread stopped inside the old madvise() could still
//     discard memory unseen.
//  3. ARMED: gives up for now if busy is not 0, or a thread's pc is in entry[i] < pc < entry[i] + entry_len[i].
//  4. Writes the pages to a new file whose name starts with DD_SPILL_NAME, opens it in the process and unlinks it.
//  5. Puts a table in new memory of the process, for every page such a file is mapped at now, by /proc/pid/maps,
//     and every page about to be mapped. Stores its address in dd_spill.table, 0 in moves and every, and only
//     then maps the file, private. The old table can be unmapped.
// It never spills the table, nor the page with the rseq area (PTRACE_GET_RSEQ_CONFIGURATION) of the thread it makes
// system calls on: the kernel writes the CPU number there on each return, so a copy is old once it is mapped.
// Linux 7.3 ends the process for that, older kernels leave it with the wrong number.
#define DD_SPILL_MAGIC 0x314c4c4950534444ULL  // "DDSPILL1"
#define DD_SPILL_NAME ".dd-spill-"
#define DD_SPILL_PAGE 4096ULL
#define DD_SPILL_MOVES 64

enum {
  DD_SPILL_OFF = 0,        // not a program it lists
  DD_SPILL_IDLE = 1,       // dd_spill_arm() can be called
  DD_SPILL_ARMED = 2,      // memory may be spilled
  DD_SPILL_WRITE = 3,      // the tool has to write the code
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
};

extern struct dd_spill_state dd_spill;
int dd_spill_arm(void);
