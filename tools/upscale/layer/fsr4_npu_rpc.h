// NPU helper protocol: the glibc layer (DroidDeck-Proton games) runs its NPU jobs in DroidDeck's Android-side helper
// process (UpscaleNpuHostService, fsr4_npu_host.c), which owns FastRPC and the QNN HTP runtime (fsr4_qnn.c).
//
// One SOCK_SEQPACKET connection on an abstract unix socket per NPU graph; the socket name comes from
// DROIDDECK_UPSCALE_NPU_HOST. The helper allocates the shared tensor buffer (an AHardwareBuffer or FastRPC rpcmem
// dma-buf), registers it with QNN and passes its dma-buf fd back (SCM_RIGHTS): the game's GPU imports that fd, so the
// GPU and the NPU work on the same memory, as in a Bionic game. Per frame only a small exec request and its reply
// cross the socket. Closing the connection frees the graph and the buffer.
#pragma once

#include <stdint.h>

#define WL_NPU_RPC_MAGIC   0x3155504eu /* "NPU1" */
#define WL_NPU_RPC_VERSION 1u

enum {
    WL_NPU_OP_INIT        = 1, // load a prepared graph or compile it; reply carries the shared buffer's fd
    WL_NPU_OP_EXEC        = 2, // run the graph on one slot; reply = ok + NPU ms
    WL_NPU_OP_POWER       = 3, // set the HTP power mode; no reply
    WL_NPU_OP_CACHE_READY = 4, // is the prepared graph there; reply = ok
};

enum {
    WL_NPU_INIT_WPACK = 0, // wl_fsr4_qnn_init_wpack_layout: load the cache, compile it from the weights when missing
    WL_NPU_INIT_CACHE = 1, // wl_fsr4_qnn_load_cache_layout: only load the cache
};

typedef struct {
    uint32_t magic;
    uint16_t version;
    uint16_t op;
    uint32_t seq;
    uint32_t len; // payload bytes after this header
} WlNpuHdr;

typedef struct {
    WlNpuHdr h;
    uint32_t kind;
    uint32_t reserved;
    uint64_t total_bytes;
    uint64_t in_offs[2];
    uint64_t out_offs[2];
    char wpack_rel[128];
    char cache_rel[128];
    char graph_name[96];
    char power_mode[32];
} WlNpuInitReq;

typedef struct {
    WlNpuHdr h;
    int32_t ok;
    uint32_t reserved;
    uint64_t bytes; // size of the shared buffer whose fd comes with this reply
    char error[64];
} WlNpuInitRep;

typedef struct {
    WlNpuHdr h;
    int32_t slot;
    int32_t zero_copy;
    uint64_t in_off;
    uint64_t out_off;
    uint32_t in_bytes;
    uint32_t out_bytes;
} WlNpuExecReq;

typedef struct {
    WlNpuHdr h;
    int32_t ok;
    uint32_t reserved;
    double ms;
} WlNpuExecRep;

typedef struct {
    WlNpuHdr h;
    char mode[32];
} WlNpuPowerReq;

typedef struct {
    WlNpuHdr h;
    char cache_rel[128];
} WlNpuCacheReq;

typedef struct {
    WlNpuHdr h;
    int32_t ok;
    uint32_t reserved;
} WlNpuCacheRep;

static inline void wl_npu_hdr(WlNpuHdr *h, uint16_t op, uint32_t seq, uint32_t total) {
    h->magic = WL_NPU_RPC_MAGIC;
    h->version = (uint16_t)WL_NPU_RPC_VERSION;
    h->op = op;
    h->seq = seq;
    h->len = total - (uint32_t)sizeof *h;
}

static inline int wl_npu_hdr_ok(const WlNpuHdr *h, uint16_t op, uint32_t total) {
    return h->magic == WL_NPU_RPC_MAGIC && h->version == WL_NPU_RPC_VERSION && h->op == op &&
           h->len == total - (uint32_t)sizeof *h;
}
