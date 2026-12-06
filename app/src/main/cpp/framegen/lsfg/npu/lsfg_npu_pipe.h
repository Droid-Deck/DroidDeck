// SPDX-License-Identifier: GPL-3.0-or-later

// The host's side of frame generation on the NPU, without the host: the service's connection (lsfg_npu.h), the worker thread that overlaps the service's call with the
// game's next frame, and the conversion of the service's motion codes into the three RGBA16F images LSFG's generate pass reads. No Vulkan and no host types: a host
// gives plain memory (where a frame's seven flow inputs can be read, where the motion is to be written) and two optional waits for its GPU.
//
// One frame is with the worker at a time. Per game frame n the host's present thread:
//   lsfg_npu_pipe_post(n)   once frame n's flow inputs are (or will be) readable in x.mip: the worker copies them into the service's memory, sends RUN (and one AGAIN
//                           RUN for each further timestamp of x3, x4), converts the answer into x.mot and holds it
//   lsfg_npu_pipe_join()    blocks until the answer of the frame posted before is there (every wait of the worker has its own limit, so it returns): the motion
//                           sets in x.mot[0 .. sets - 1] are for the frames generated between the two game frames before n
//   lsfg_npu_pipe_mot_release()  once the GPU work that uploads from x.mot is submitted (or done): the worker may write x.mot again
// The present thread drops, closes or reopens the service only when no frame is with the worker (after a join).
#pragma once
#include "lsfg_npu.h"
#include <stddef.h>
#ifdef __cplusplus
extern "C" {
#endif

enum { LSFG_NPU_GENS = 3, LSFG_NPU_IMAGES = 3 };   // generated frames a game frame at most (x4); the images generate reads: gamma's finest motion, delta's two outputs

typedef struct {
    uint32_t w[LSFG_NPU_LEVELS], h[LSFG_NPU_LEVELS];   // flow level l: (w[0] >> l) x (h[0] >> l), at least 1
    uint32_t ow, oh;                                    // the motion images: ((w[0] + 1) / 2 + 1) / 2 and the same of h[0]
    const uint8_t *mip[LSFG_NPU_LEVELS];               // level l as the GPU's mipmaps pass wrote it: h[l] rows of w[l] bytes
    uint16_t *mot[LSFG_NPU_GENS][LSFG_NPU_IMAGES];     // generation g's three images: oh rows of ow RGBA16F texels
} lsfg_npu_xfer;

typedef struct {
    void *ctx;
    void (*log)(void *ctx, const char *line);                         // one line, no newline
    int (*wait_inputs)(void *ctx, uint64_t token, int timeout_ms);    // 1: the posted frame's flow inputs are readable; 0: not within the time (0 ms: a poll).
                                                                      // NULL: they are readable when the frame is posted
    int (*wait_motion)(void *ctx, uint64_t token, int timeout_ms);    // the same for the GPU's last read of x.mot (the token of lsfg_npu_pipe_mot_release; never
                                                                      // called with token 0). NULL: free when released
    void (*answered)(void *ctx);                                      // an answer is there to be joined (called by the worker; may be NULL)
} lsfg_npu_host;

typedef struct lsfg_npu_pipe lsfg_npu_pipe;
lsfg_npu_pipe *lsfg_npu_pipe_new(const lsfg_npu_host *host);   // lives as long as the process (its worker thread is never joined)

// The service, from the present thread with no frame inside. `only`: the NPU mode proper (nothing is generated without the service, so it is asked again every few
// seconds however often it failed; the other modes back off to a minute).
// 1: connected and prepared for x's flow size (lsfg_npu_pipe_motion_ok: its motion can be used). 0: not (yet). When it refused the size and offers another
// (lsfg_npu.h, FAIL to a HELLO), *offer_w and *offer_h are that size and the connection is closed: the host makes its chain again with that flow and asks again
int lsfg_npu_pipe_service(lsfg_npu_pipe *p, const lsfg_npu_xfer *x, int only, uint32_t *offer_w, uint32_t *offer_h);
int lsfg_npu_pipe_connected(const lsfg_npu_pipe *p);    // a service is connected and has said READY
int lsfg_npu_pipe_motion_ok(const lsfg_npu_pipe *p);
size_t lsfg_npu_pipe_gen_cap(const lsfg_npu_pipe *p);   // generated frames a game frame it can give: 1, or more with a service that offers the timestamps (AGAIN)
void lsfg_npu_pipe_drop(lsfg_npu_pipe *p, const char *why, int only);   // after a late or failed answer: closed, asked again later
void lsfg_npu_pipe_close(lsfg_npu_pipe *p);                             // quietly (the chain goes away, the mode is switched off): asked again at once
// How the engine is reached: fn(ctx, w, h) gives a connected client (lsfg_npu_local_open), or NULL: not now. Set from the present thread before the first
// lsfg_npu_pipe_service; without it no engine is ever found.
typedef lsfg_npu *(*lsfg_npu_connect_fn)(void *ctx, uint32_t w, uint32_t h);
void lsfg_npu_pipe_set_connect(lsfg_npu_pipe *p, lsfg_npu_connect_fn fn, void *ctx);

// The worker
int lsfg_npu_pipe_start(lsfg_npu_pipe *p);   // 1: the worker thread runs
// ng: the generated frames asked of the service for this frame (1: x2's one at 1/2; 2, 3: x3, x4 at k / (ng + 1)). token: for wait_inputs
void lsfg_npu_pipe_post(lsfg_npu_pipe *p, uint64_t token, uint64_t count, const lsfg_npu_xfer *x, int wait_ms, int deadline_ms, int early, int ng);
int lsfg_npu_pipe_room(lsfg_npu_pipe *p);        // 1: a further frame can be posted now (the one posted last is in the worker's hands, not only handed over)
int lsfg_npu_pipe_answered(lsfg_npu_pipe *p);    // 1: an answer is there: join returns at once
void lsfg_npu_pipe_wait_put(lsfg_npu_pipe *p);   // the posted frame's flow inputs are out of x.mip (the next frame's may be read back into it)
typedef struct {
    int ok, sets;                // the service answered; the motion sets converted into x.mot (0: none: it had no motion yet, or the answer failed)
    lsfg_npu_msg done;           // the frame's own DONE (exec_us[1] summed over its AGAIN calls)
    double ms[4];                // the wait for the inputs, copy in, the service, copy out (the conversion)
    int early; double mot_ms;    // converted before the wait for the next frame's inputs; the worker's wait for the motion area
} lsfg_npu_answer;
int lsfg_npu_pipe_join(lsfg_npu_pipe *p, lsfg_npu_answer *a);   // 1: the service answered
void lsfg_npu_pipe_mot_release(lsfg_npu_pipe *p, uint64_t token);

// Since the last line: one game frame's figures in, and the line Peanuts' host logs every 120 frames (the same words, so the same scripts read both hosts)
void lsfg_npu_pipe_account(lsfg_npu_pipe *p, const lsfg_npu_answer *a, int generated, double join_ms);
int lsfg_npu_pipe_frames(const lsfg_npu_pipe *p);
void lsfg_npu_pipe_log(lsfg_npu_pipe *p, int mode);

// Half floats and the conversion, as the worker uses them (for a host's own compare, and the tests)
uint16_t lsfg_npu_half_of(float f);
float lsfg_npu_half_to(uint16_t u);
// One motion region (16-bit codes, value = (code + zero) * scale, ch channels a texel) into channels ch0.. of an RGBA16F image of px texels
void lsfg_npu_codes_to_half(const uint16_t *src, uint16_t *dst, size_t px, int ch, int ch0, int32_t zero, float scale);
// Which image and first channel a motion region of this name and channel count is: 1 and *img, *ch0; 0: not one of the three images
int lsfg_npu_motion_place(const char *name, uint32_t ch, int *img, int *ch0);

#ifdef __cplusplus
}
#endif
