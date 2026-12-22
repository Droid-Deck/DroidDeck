// The driver sees the caller's storage on record and the shim's saved values on replay.
#include "vkshim.c"
#include <assert.h>

static unsigned draws, barriers, updates;
static int fail_chunk;
void *__real_malloc(size_t);
void *__wrap_malloc(size_t size) {
  if (fail_chunk && size >= 8192) {
    fail_chunk = 0;
    return NULL;
  }
  return __real_malloc(size);
}

static void *grow_table(void *unused) {
  pthread_mutex_lock(&recs_lock);
  size_t initial = scap;
  for (uint64_t h = 100; scap == initial; h++) assert(state_get(h, 1) != &state_sink);
  pthread_mutex_unlock(&recs_lock);
  return NULL;
}

static int grow_during_draw;
static VkResult begin(VkCommandBuffer cb, const VkCommandBufferBeginInfo *info) { return VK_SUCCESS; }
static VkResult end(VkCommandBuffer cb) { return VK_SUCCESS; }
static VkResult reset(VkCommandBuffer cb, VkCommandBufferResetFlags flags) { return VK_SUCCESS; }
static VkResult reset_pool(VkDevice dev, VkCommandPool pool, VkCommandPoolResetFlags flags) { return VK_SUCCESS; }

static void draw(VkCommandBuffer cb, uint32_t count, uint32_t instances, uint32_t first, uint32_t instance) {
  if (grow_during_draw) {
    pthread_t thread;
    grow_during_draw = 0;
    assert(!pthread_create(&thread, NULL, grow_table, NULL));
    assert(!pthread_join(thread, NULL));
  }
  assert(first == draws % 256);
  draws++;
}

static void barrier(VkCommandBuffer cb, const VkDependencyInfo *info) {
  assert(info->memoryBarrierCount == 1 && info->pMemoryBarriers[0].srcStageMask == VK_PIPELINE_STAGE_2_DRAW_INDIRECT_BIT);
  barriers++;
}

static void update(VkCommandBuffer cb, VkBuffer buffer, VkDeviceSize offset, VkDeviceSize size, const void *bytes) {
  assert(size == 8192 && ((const unsigned char *)bytes)[size - 1] == 42);
  updates++;
}

static VkResult reject(VkCommandBuffer cb, const VkPerformanceMarkerInfoINTEL *info) { return VK_ERROR_UNKNOWN; }

#define CALL(name) ((PFN_##name)shim_lookup(#name))

static VkQueue returned_queue;

static void get_queue(VkDevice dev, uint32_t family, uint32_t index, VkQueue *out) {
  assert(family == 2 && index == 1);
  *out = returned_queue;
}

static void get_queue2(VkDevice dev, const VkDeviceQueueInfo2 *info, VkQueue *out) {
  get_queue(dev, info->queueFamilyIndex, info->queueIndex, out);
}

static void queue_replay(int version2) {
  uintptr_t device_dispatch = 0x1234, queue_dispatch = 0, other = 0;
  VkDevice dev = (VkDevice)&device_dispatch;
  VkQueue queue;
  returned_queue = (VkQueue)&queue_dispatch;
  if (version2) {
    down.vkGetDeviceQueue2 = get_queue2;
    VkDeviceQueueInfo2 info = {.sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_INFO_2, .queueFamilyIndex = 2, .queueIndex = 1};
    CALL(vkGetDeviceQueue2)(dev, &info, &queue);
  } else {
    down.vkGetDeviceQueue = get_queue;
    CALL(vkGetDeviceQueue)(dev, 2, 1, &queue);
  }
  struct shim_rec *rec = recs_tail;
  assert(queue == returned_queue && !rec->nmade && rec->owner == (uintptr_t)dev);
  for (int i = 0; i < 2; i++) {
    queue_dispatch = 0x01CDC0DE;
    assert(!replay_create(rec));
    assert(queue_dispatch == device_dispatch);
  }
  returned_queue = (VkQueue)&other;
  assert(replay_create(rec) < 0 && !other);
  rec_unlink(rec);
  rec_free(rec);
  if (version2) {
    returned_queue = VK_NULL_HANDLE;
    VkDeviceQueueInfo2 info = {.sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_INFO_2, .queueFamilyIndex = 2, .queueIndex = 1};
    CALL(vkGetDeviceQueue2)(dev, &info, &queue);
    rec = recs_tail;
    assert(!queue && !replay_create(rec));
    rec_unlink(rec);
    rec_free(rec);
  }
}

static VkSwapchainKHR expected_old, created;

static VkResult create_swapchain(VkDevice dev, const VkSwapchainCreateInfoKHR *info, const VkAllocationCallbacks *alloc,
                                 VkSwapchainKHR *out) {
  assert(info->oldSwapchain == expected_old);
  *out = created;
  return VK_SUCCESS;
}

static void swapchain_replay(int reuse) {
  VkDevice dev = (VkDevice)4;
  VkSwapchainKHR old, next;
  VkSwapchainCreateInfoKHR info = {.sType = VK_STRUCTURE_TYPE_SWAPCHAIN_CREATE_INFO_KHR};
  down.vkCreateSwapchainKHR = create_swapchain;
  expected_old = VK_NULL_HANDLE;
  created = (VkSwapchainKHR)10;
  assert(CALL(vkCreateSwapchainKHR)(dev, &info, NULL, &old) == VK_SUCCESS);
  info.oldSwapchain = expected_old = old;
  created = (VkSwapchainKHR)11;
  assert(CALL(vkCreateSwapchainKHR)(dev, &info, NULL, &next) == VK_SUCCESS);
  struct shim_rec *rec = hget((uintptr_t)next)->rec;
  assert(!replay_create(rec));
  handle_died((uintptr_t)old);
  expected_old = VK_NULL_HANDLE;
  if (reuse) {
    VkSwapchainCreateInfoKHR fresh = {.sType = VK_STRUCTURE_TYPE_SWAPCHAIN_CREATE_INFO_KHR};
    created = old;
    assert(CALL(vkCreateSwapchainKHR)(dev, &fresh, NULL, &old) == VK_SUCCESS);
    created = next;
  }
  assert(!replay_create(rec));
  assert(info.oldSwapchain == old);
  handle_died((uintptr_t)next);
  if (reuse) handle_died((uintptr_t)old);
}

static uint64_t next_set = 1000;

static VkResult allocate_sets(VkDevice dev, const VkDescriptorSetAllocateInfo *info, VkDescriptorSet *out) {
  for (uint32_t i = 0; i < info->descriptorSetCount; i++) out[i] = (VkDescriptorSet)next_set++;
  return VK_SUCCESS;
}

static void write_sets(VkDevice dev, uint32_t writes, const VkWriteDescriptorSet *w, uint32_t copies,
                       const VkCopyDescriptorSet *c) {}

static void write_buffers(VkDescriptorSet set, uint32_t binding, uint32_t element, uint32_t count, uint64_t buffer) {
  VkDescriptorBufferInfo info[4];
  for (uint32_t i = 0; i < count; i++) info[i] = (VkDescriptorBufferInfo){(VkBuffer)(buffer + i), 0, VK_WHOLE_SIZE};
  VkWriteDescriptorSet w = {.sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, .dstSet = set, .dstBinding = binding,
                            .dstArrayElement = element, .descriptorCount = count,
                            .descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, .pBufferInfo = info};
  CALL(vkUpdateDescriptorSets)((VkDevice)4, 1, &w, 0, NULL);
}

// The first buffer of each update that is kept, oldest first; 0 for a copy.
static void kept(uint32_t count, const uint64_t *buffers) {
  updates_prune();
  assert(updates_count == count);
  uint32_t i = 0;
  for (struct shim_rec *r = updates_head; r; r = r->cb_next, i++) {
    const struct rec_vkUpdateDescriptorSets *u = (const struct rec_vkUpdateDescriptorSets *)r;
    assert(i < count);
    assert(buffers[i] == (u->descriptorCopyCount ? 0 : (uint64_t)(uintptr_t)u->pDescriptorWrites[0].pBufferInfo[0].buffer));
    if (!r->cb_next) assert(r == updates_tail);
  }
  assert(i == count);
}

static void descriptor_updates(void) {
  VkDevice dev = (VkDevice)4;
  VkDescriptorSet set[2];
  VkDescriptorSetLayout layouts[2] = {(VkDescriptorSetLayout)7, (VkDescriptorSetLayout)7};
  VkDescriptorSetAllocateInfo info = {.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO,
                                      .descriptorPool = (VkDescriptorPool)6, .descriptorSetCount = 2, .pSetLayouts = layouts};
  down.vkAllocateDescriptorSets = allocate_sets;
  down.vkUpdateDescriptorSets = write_sets;
  assert(CALL(vkAllocateDescriptorSets)(dev, &info, set) == VK_SUCCESS);

  // The same sets written every frame.
  for (uint64_t frame = 0; frame < 20000; frame++) {
    write_buffers(set[frame & 1], 0, 0, 2, 100000 + frame);
    assert(updates_count <= 1028);
  }
  kept(2, (uint64_t[]){119998, 119999});

  // Written in part: the rest of the older update still counts.
  write_buffers(set[0], 0, 1, 1, 200);
  kept(3, (uint64_t[]){119998, 119999, 200});
  write_buffers(set[0], 0, 0, 1, 300);
  kept(3, (uint64_t[]){119999, 200, 300});

  // A copy reads what its source held before the newer write.
  VkCopyDescriptorSet copy = {.sType = VK_STRUCTURE_TYPE_COPY_DESCRIPTOR_SET, .srcSet = set[0], .dstSet = set[1],
                              .dstBinding = 1, .descriptorCount = 2};
  CALL(vkUpdateDescriptorSets)(dev, 0, NULL, 1, &copy);
  write_buffers(set[0], 0, 0, 2, 400);
  kept(5, (uint64_t[]){119999, 200, 300, 0, 400});

  // Sets that die take their updates with them.
  handle_died((uintptr_t)set[0]);
  handle_died((uintptr_t)set[1]);
  kept(0, NULL);
}

static int pair[2], replacement;

int __wrap_connect(int fd, const struct sockaddr *addr, socklen_t size) {
  assert(addr->sa_family == AF_UNIX);
  return dup2(pair[0], fd) == fd ? 0 : -1;
}

static VkResult memory_fd(VkDevice dev, const VkMemoryGetFdInfoKHR *info, int *fd) {
  *fd = dup(replacement);
  return *fd < 0 ? VK_ERROR_OUT_OF_HOST_MEMORY : VK_SUCCESS;
}

static void expect_request(uint32_t op, uint64_t ino) {
  struct broker_msg m;
  assert(recv(pair[1], &m, sizeof(m), MSG_WAITALL) == sizeof(m));
  assert(m.op == op && m.ino == ino);
}

static void shared_memory(void) {
  assert(!socketpair(AF_UNIX, SOCK_STREAM, 0, pair));
  down.vkGetMemoryFdKHR = memory_fd;
  broker_up = 1;
  struct shim_steer exported = {.handle = 41}, imported = {.handle = 42};
  struct shim_rec source = {.made = &exported, .nmade = 1};
  VkImportMemoryFdInfoKHR im = {.sType = VK_STRUCTURE_TYPE_IMPORT_MEMORY_FD_INFO_KHR};
  VkMemoryAllocateInfo info = {.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, .pNext = &im};
  struct rec_vkAllocateMemory allocation = {.pAllocateInfo = &info};
  struct shim_rec *sink = (struct shim_rec *)&allocation;
  sink->made = &imported;
  sink->nmade = 1;
  struct obj_state *out = state_get(exported.handle, 1);
  uint64_t key = 123;
  out->export_ino = sink->import_ino = key;
  for (int pass = 0; pass < 2; pass++) {
    replacement = memfd_create("replacement", MFD_CLOEXEC);
    assert(replacement >= 0);
    assert(!reexport(&source));
    expect_request(1, key);
    assert(!broker_send(pair[1], 1, 0, key, replacement));
    assert(reimport(sink) == 1);
    expect_request(2, key);
    uint64_t current = import_ino_of(&im, NULL);
    assert(current && current != key);
    assert(out->export_ino == current && sink->import_ino == current);
    key = current;
    close(im.fd);
    close(replacement);
  }
  assert(!broker_send(pair[1], 0, 0, key, -1));
  assert(!reimport(sink) && !info.pNext && !sink->import_ino);
  expect_request(2, key);
  close(pair[0]);
  close(pair[1]);
  broker_up = 0;
}

int main(void) {
  queue_replay(0);
  queue_replay(1);
  shared_memory();
  swapchain_replay(0);
  swapchain_replay(1);
  descriptor_updates();
  VkCommandBuffer a = (VkCommandBuffer)1, b = (VkCommandBuffer)2;
  VkCommandBufferBeginInfo start = {.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
  down.vkBeginCommandBuffer = begin;
  down.vkEndCommandBuffer = end;
  down.vkResetCommandBuffer = reset;
  down.vkResetCommandPool = reset_pool;
  down.vkCmdDraw = draw;
  down.vkCmdPipelineBarrier2 = barrier;
  down.vkCmdUpdateBuffer = update;
  down.vkCmdSetPerformanceMarkerINTEL = reject;
  for (int cycle = 0; cycle < 3; cycle++) {
    assert(CALL(vkBeginCommandBuffer)(a, &start) == VK_SUCCESS);
    assert(CALL(vkBeginCommandBuffer)(b, &start) == VK_SUCCESS);
    VkMemoryBarrier2 memory = {.sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER_2, .srcStageMask = VK_PIPELINE_STAGE_2_DRAW_INDIRECT_BIT};
    VkDependencyInfo dep = {.sType = VK_STRUCTURE_TYPE_DEPENDENCY_INFO, .memoryBarrierCount = 1, .pMemoryBarriers = &memory};
    CALL(vkCmdPipelineBarrier2)(a, &dep);
    memory.srcStageMask = 0;
    dep.memoryBarrierCount = 0;
    grow_during_draw = !cycle;
    for (unsigned i = 0; i < 256; i++) CALL(vkCmdDraw)(a, 3, 1, i, 0);
    unsigned char bytes[8192] = {0};
    bytes[8191] = 42;
    CALL(vkCmdUpdateBuffer)(b, (VkBuffer)5, 0, sizeof(bytes), bytes);
    bytes[8191] = 0;
    VkPerformanceMarkerInfoINTEL marker = {.sType = VK_STRUCTURE_TYPE_PERFORMANCE_MARKER_INFO_INTEL};
    assert(CALL(vkCmdSetPerformanceMarkerINTEL)(a, &marker) == VK_ERROR_UNKNOWN);
    assert(CALL(vkEndCommandBuffer)(a) == VK_SUCCESS);
    assert(CALL(vkEndCommandBuffer)(b) == VK_SUCCESS);
    struct obj_state *sa = state_get(1, 0);
    assert(sa->ended && sa->commands->first->cmd == SHIM_vkCmdPipelineBarrier2);
    unsigned chunks = 0;
    for (struct dc_chunk *c = sa->begin->dc.head; c; c = c->next) chunks++;
    assert(chunks > 1 && chunks < 128);
    for (struct shim_command *c = sa->commands->first; c; c = c->next) {
      assert(c->cmd == SHIM_vkCmdDraw || c->cmd == SHIM_vkCmdPipelineBarrier2);
      shim_replay_command(c);
    }
    assert(draws == 512 && barriers == 2);
    draws = barriers = 0;
    assert(CALL(vkResetCommandBuffer)(a, 0) == VK_SUCCESS);
    assert(!sa->begin && !sa->commands && !sa->ended);
    struct obj_state *sb = state_get(2, 0);
    assert(sb->commands->first == sb->commands->last);
    shim_replay_command(sb->commands->first);
    assert(updates == 2);
    updates = 0;
    assert(CALL(vkBeginCommandBuffer)(b, &start) == VK_SUCCESS);
    assert(!state_get(2, 0)->commands->first && !state_get(2, 0)->ended);
    assert(CALL(vkEndCommandBuffer)(b) == VK_SUCCESS);
    pool_join(3, 2);
    assert(CALL(vkResetCommandPool)((VkDevice)4, (VkCommandPool)3, 0) == VK_SUCCESS);
    assert(!state_get(2, 0)->commands && !state_get(2, 0)->begin);
    assert(!recs_incomplete);
  }
  assert(CALL(vkBeginCommandBuffer)(a, &start) == VK_SUCCESS);
  unsigned char data[8192] = {0};
  data[8191] = 42;
  fail_chunk = 1;
  CALL(vkCmdUpdateBuffer)(a, (VkBuffer)5, 0, sizeof(data), data);
  assert(!fail_chunk && updates == 1 && recs_incomplete);
  assert(!state_get(1, 0)->commands->first);
  assert(CALL(vkEndCommandBuffer)(a) == VK_SUCCESS);
  assert(CALL(vkResetCommandBuffer)(a, 0) == VK_SUCCESS);
  assert(!state_get(1, 0)->commands);
  return 0;
}
