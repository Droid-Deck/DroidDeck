// The Vulkan snapshot shim: an ICD the loader loads in place of the real driver, which it loads itself.
// It forwards every call, records what is needed to recreate the driver's objects, and at a checkpoint
// tears the driver down; after the process is restored it recreates every object at its old address.
#pragma once
#include <stddef.h>
#include <stdint.h>
#include <vulkan/vulkan.h>

// A command buffer's begin record owns the copies of its commands and their arguments.
struct dc_chunk;
struct dc {
  struct dc_chunk *head;
  size_t left;
  char *at;
  int failed;  // a copy did not get memory: the record is incomplete
};
void *dc_alloc(struct dc *a, size_t n);
void *dc_bytes(struct dc *a, const void *p, size_t n);
const char *dc_str(struct dc *a, const char *s);
const char *const *dc_strs(struct dc *a, const char *const *s, size_t n);
void dc_unknown(VkStructureType type);
const void *dc_chain(struct dc *a, const void *p);
void dc_free(struct dc *a);

// One recorded call. Creating calls also remember which allocation of the call each handle came from.
struct shim_steer {
  uint64_t handle;
  uint32_t ordinal;  // the allocation's place among the call's allocations
  uint32_t live;
  uint64_t addr, size;
  uint64_t loader;  // a dispatchable object's first word (the loader's dispatch pointer), kept at checkpoint
};

struct shim_library {
  struct shim_rec *rec;
  uint32_t index;
  VkPipeline *at;
};

// A pipeline layout or render pass a pipeline names, and where its create info names it.
struct shim_input {
  struct shim_rec *rec;
  void *at;
};

struct shim_rec {
  int cmd;
  VkResult replay_result;
  uint64_t owner;  // the first argument's handle (instance, device, queue or command buffer)
  uint64_t seq;
  struct dc dc;
  struct shim_rec *prev, *next;      // the creation order
  struct shim_rec *cb_next;          // a command buffer's recorded commands
  struct shim_steer *made;           // handles a creating call returned
  size_t nmade;
  size_t children;
  void *out;                         // where a replay writes the handles it gets
  uint64_t import_ino;               // memory imported from a dma-buf: that buffer's inode
  struct shim_steer *steer;          // a call that made objects it did not return (the physical devices of
  size_t nsteer;                     // a count query): its allocations, which its replay is steered to
  struct shim_rec **modules;
  size_t nmodules;
  struct shim_library *libraries;    // the pipeline libraries a pipeline is linked from
  size_t nlibraries;
  struct shim_input *inputs;         // the layouts and render passes of a pipeline
  size_t ninputs;
  int holds_sets;                    // a pipeline layout: its set layouts are kept until it is let go
  uint64_t *again;                   // during a restore: destroyed pipelines a later one is linked from
  struct shim_rec *again_next;
  size_t needed;
  int gone;
};

struct shim_command {
  int cmd;
  VkResult replay_result;
  uint64_t seq;  // the newest record when the command was: what it names was made by then
  struct shim_command *next;
};

struct shim_commands {
  struct dc *arena;
  struct shim_command *first, *last;
};

extern __thread uint64_t tls_unrecorded_cb, tls_cb_epoch;
extern uint64_t cb_epoch;

static inline int shim_transient_cached(uint64_t owner) {
  return owner == tls_unrecorded_cb && tls_cb_epoch == __atomic_load_n(&cb_epoch, __ATOMIC_RELAXED);
}

int shim_begin_needs_record(uint64_t owner, const VkCommandBufferBeginInfo *info, VkResult res);
void shim_cb_end(VkCommandBuffer cb);
void shim_cb_reset(VkCommandBuffer cb);
void shim_pool_reset(VkCommandPool pool);
void shim_submitted(uint32_t count, const VkSubmitInfo *submits, VkFence fence);
void shim_submitted2(uint32_t count, const VkSubmitInfo2 *submits, VkFence fence);
void shim_fences_reset(uint32_t count, const VkFence *fences);
void shim_mapped(VkDeviceMemory memory, void *data, VkDeviceSize offset, VkDeviceSize size);
void shim_unmapped(VkDeviceMemory memory);
void shim_exported(VkDeviceMemory memory, const int *fd);
int shim_cmd_new(int cmd, size_t size, uint64_t owner, struct shim_commands **commands, struct shim_command **record);
void shim_cmd_recorded(struct shim_commands *commands, struct shim_command *r, VkResult res);
void *shim_rec_new(int cmd, size_t size, uint64_t owner);
void shim_enter(void);
void shim_enter_cmd(int cmd);
void shim_leave(void);
const VkAllocationCallbacks *shim_allocator(void);
void shim_create_begin(struct shim_rec *r);
void shim_created(struct shim_rec *r, VkResult res, const uint64_t *handles, size_t hsize, size_t n);
void shim_destroyed(uint64_t owner, const uint64_t *handles, size_t hsize, size_t n);
void shim_recorded(struct shim_rec *r, VkResult res);
void shim_log(const char *fmt, ...);
