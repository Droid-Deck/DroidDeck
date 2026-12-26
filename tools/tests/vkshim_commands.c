// The driver sees the caller's storage on record and the shim's saved values on replay.
#include "vkshim.c"
#include <assert.h>
#include <sys/wait.h>

static unsigned draws, barriers, updates;
static size_t fail_chunk;
static int fail_record;
static VkResult mock_result;
static __thread int no_heap;
void *__real_calloc(size_t, size_t);
void *__wrap_calloc(size_t count, size_t size) {
  assert(!no_heap);
  if (fail_record && size == sizeof(struct rec_vkBeginCommandBuffer)) {
    fail_record = 0;
    return NULL;
  }
  return __real_calloc(count, size);
}

void *__real_malloc(size_t);
void *__wrap_malloc(size_t size) {
  assert(!no_heap);
  if (fail_chunk && size >= fail_chunk) {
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
static VkResult begin(VkCommandBuffer cb, const VkCommandBufferBeginInfo *info) { return mock_result; }
static VkResult end(VkCommandBuffer cb) { return mock_result; }
static VkResult reset(VkCommandBuffer cb, VkCommandBufferResetFlags flags) { return mock_result; }
static VkResult reset_pool(VkDevice dev, VkCommandPool pool, VkCommandPoolResetFlags flags) { return mock_result; }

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

static uint64_t next_module = 3000, next_pipeline = 4000, seen_modules[2];
static VkPipelineCache seen_cache;
static uint32_t live_modules, module_code[8000];
static int fail_module;

static VkResult create_module(VkDevice dev, const VkShaderModuleCreateInfo *info, const VkAllocationCallbacks *alloc,
                              VkShaderModule *out) {
  if (fail_module) return VK_ERROR_OUT_OF_HOST_MEMORY;
  *out = (VkShaderModule)++next_module;
  module_code[next_module] = info->pCode[0];
  live_modules++;
  return VK_SUCCESS;
}

static void destroy_module(VkDevice dev, VkShaderModule module, const VkAllocationCallbacks *alloc) {
  assert(module_code[(uintptr_t)module]);
  module_code[(uintptr_t)module] = 0;
  live_modules--;
}

static VkResult create_cache(VkDevice dev, const VkPipelineCacheCreateInfo *info, const VkAllocationCallbacks *alloc,
                             VkPipelineCache *out) {
  *out = (VkPipelineCache)3900;
  return VK_SUCCESS;
}

static void destroy_cache(VkDevice dev, VkPipelineCache cache, const VkAllocationCallbacks *alloc) {}
static void destroy_pipeline(VkDevice dev, VkPipeline pipeline, const VkAllocationCallbacks *alloc) {}

static VkResult create_compute(VkDevice dev, VkPipelineCache cache, uint32_t n, const VkComputePipelineCreateInfo *info,
                               const VkAllocationCallbacks *alloc, VkPipeline *out) {
  seen_cache = cache;
  for (uint32_t i = 0; i < n; i++) {
    seen_modules[i] = module_code[(uintptr_t)info[i].stage.module];
    out[i] = (VkPipeline)(next_pipeline + i);
  }
  return VK_SUCCESS;
}

static VkResult create_graphics(VkDevice dev, VkPipelineCache cache, uint32_t n, const VkGraphicsPipelineCreateInfo *info,
                                const VkAllocationCallbacks *alloc, VkPipeline *out) {
  seen_cache = cache;
  for (uint32_t i = 0; i < info->stageCount; i++) seen_modules[i] = module_code[(uintptr_t)info->pStages[i].module];
  out[0] = (VkPipeline)next_pipeline;
  return VK_SUCCESS;
}

static VkShaderModule make_module(VkDevice dev, uint32_t code) {
  VkShaderModuleCreateInfo info = {VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO, NULL, 0, sizeof(code), &code};
  VkShaderModule module;
  assert(CALL(vkCreateShaderModule)(dev, &info, NULL, &module) == VK_SUCCESS);
  return module;
}

static size_t records(void) {
  size_t n = 0;
  for (struct shim_rec *r = recs_head; r; r = r->next) n++;
  return n;
}

static void pipelines_outlive_modules(void) {
  VkDevice dev = (VkDevice)4;
  size_t before = records();
  down.vkCreateShaderModule = create_module;
  down.vkDestroyShaderModule = destroy_module;
  down.vkCreatePipelineCache = create_cache;
  down.vkDestroyPipelineCache = destroy_cache;
  down.vkCreateComputePipelines = create_compute;
  down.vkCreateGraphicsPipelines = create_graphics;
  down.vkDestroyPipeline = destroy_pipeline;
  VkPipelineCacheCreateInfo cache_info = {.sType = VK_STRUCTURE_TYPE_PIPELINE_CACHE_CREATE_INFO};
  VkPipelineCache cache;
  assert(CALL(vkCreatePipelineCache)(dev, &cache_info, NULL, &cache) == VK_SUCCESS);
  VkShaderModule first = make_module(dev, 11), second = make_module(dev, 22);
  VkComputePipelineCreateInfo info[2] = {
      {.sType = VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO,
       .stage = {.sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO, .module = first, .pName = "main"}},
      {.sType = VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO,
       .stage = {.sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO, .module = second, .pName = "main"}}};
  VkPipeline compute[2], graphics;
  assert(CALL(vkCreateComputePipelines)(dev, cache, 2, info, NULL, compute) == VK_SUCCESS);
  next_pipeline += 10;
  VkPipelineShaderStageCreateInfo stages[2] = {info[0].stage, info[1].stage};
  VkGraphicsPipelineCreateInfo draw_info = {
      .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO, .stageCount = 2, .pStages = stages};
  assert(CALL(vkCreateGraphicsPipelines)(dev, cache, 1, &draw_info, NULL, &graphics) == VK_SUCCESS);
  struct shim_rec *cr = hget((uintptr_t)compute[0])->rec, *gr = hget((uintptr_t)graphics)->rec;
  next_pipeline -= 10;
  assert(!replay_create(cr) && seen_modules[0] == 11 && seen_modules[1] == 22 && seen_cache == cache && live_modules == 2);

  CALL(vkDestroyShaderModule)(dev, first, NULL);
  assert(live_modules == 1 && !hget((uintptr_t)first));
  assert(!replay_create(cr) && seen_modules[0] == 11 && seen_modules[1] == 22 && live_modules == 1);
  CALL(vkDestroyShaderModule)(dev, second, NULL);
  CALL(vkDestroyPipelineCache)(dev, cache, NULL);
  next_module = (uintptr_t)first - 1;
  VkShaderModule reused = make_module(dev, 33);
  assert(reused == first);
  for (int again = 0; again < 2; again++) {
    assert(!replay_create(cr) && seen_modules[0] == 11 && seen_modules[1] == 22 && !seen_cache && live_modules == 1);
    next_pipeline += 10;
    assert(!replay_create(gr) && seen_modules[0] == 11 && seen_modules[1] == 22 && !seen_cache && live_modules == 1);
    next_pipeline -= 10;
  }
  fail_module = 1;
  assert(replay_create(cr) == -1 && live_modules == 1);
  fail_module = 0;

  struct shim_rec *held = cr->modules[0];
  assert(held->gone && held->needed == 2);
  CALL(vkDestroyPipeline)(dev, compute[0], NULL);
  assert(held->needed == 2);
  CALL(vkDestroyPipeline)(dev, compute[1], NULL);
  assert(held->needed == 1);
  CALL(vkDestroyPipeline)(dev, graphics, NULL);
  CALL(vkDestroyShaderModule)(dev, reused, NULL);
  assert(!live_modules && records() == before && !recs_incomplete);
}

static uint32_t library_code[16], live_libraries, seen_libraries[2];
static uint64_t next_library = 5000;
static int fail_library;

static VkResult create_linked(VkDevice dev, VkPipelineCache cache, uint32_t n, const VkGraphicsPipelineCreateInfo *info,
                              const VkAllocationCallbacks *alloc, VkPipeline *out) {
  for (uint32_t i = 0; i < n; i++) {
    const VkPipelineLibraryCreateInfoKHR *l = info[i].pNext;
    if (info[i].stageCount) {
      if (fail_library) return VK_ERROR_OUT_OF_HOST_MEMORY;
      out[i] = (VkPipeline)next_library;
      library_code[next_library++ - 5000] = module_code[(uintptr_t)info[i].pStages[0].module];
      live_libraries++;
      continue;
    }
    for (uint32_t k = 0; k < l->libraryCount; k++) seen_libraries[k] = library_code[(uintptr_t)l->pLibraries[k] - 5000];
    out[i] = (VkPipeline)next_pipeline;
  }
  return VK_SUCCESS;
}

static void destroy_linked(VkDevice dev, VkPipeline pipeline, const VkAllocationCallbacks *alloc) {
  if ((uintptr_t)pipeline < 5000) return;
  assert(library_code[(uintptr_t)pipeline - 5000]);
  library_code[(uintptr_t)pipeline - 5000] = 0;
  live_libraries--;
}

static void pipelines_outlive_libraries(void) {
  VkDevice dev = (VkDevice)4;
  size_t before = records();
  down.vkCreateGraphicsPipelines = create_linked;
  down.vkDestroyPipeline = destroy_linked;
  VkShaderModule module[2] = {make_module(dev, 44), make_module(dev, 55)};
  VkPipelineShaderStageCreateInfo stage[2];
  VkGraphicsPipelineCreateInfo part[2];
  for (int i = 0; i < 2; i++) {
    stage[i] = (VkPipelineShaderStageCreateInfo){
        .sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO, .module = module[i], .pName = "main"};
    part[i] = (VkGraphicsPipelineCreateInfo){.sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
                                             .flags = VK_PIPELINE_CREATE_LIBRARY_BIT_KHR,
                                             .stageCount = 1,
                                             .pStages = &stage[i]};
  }
  VkPipeline library[2], linked;
  assert(CALL(vkCreateGraphicsPipelines)(dev, VK_NULL_HANDLE, 2, part, NULL, library) == VK_SUCCESS);
  VkPipelineLibraryCreateInfoKHR from = {VK_STRUCTURE_TYPE_PIPELINE_LIBRARY_CREATE_INFO_KHR, NULL, 2, library};
  VkGraphicsPipelineCreateInfo info = {.sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO, .pNext = &from};
  assert(CALL(vkCreateGraphicsPipelines)(dev, VK_NULL_HANDLE, 1, &info, NULL, &linked) == VK_SUCCESS);
  struct shim_rec *lr = hget((uintptr_t)linked)->rec;
  assert(!replay_create(lr) && seen_libraries[0] == 44 && seen_libraries[1] == 55 && live_libraries == 2);

  CALL(vkDestroyPipeline)(dev, library[0], NULL);
  assert(!replay_create(lr) && seen_libraries[0] == 44 && seen_libraries[1] == 55 && live_libraries == 2);
  libraries_drop();
  assert(live_libraries == 1);
  CALL(vkDestroyPipeline)(dev, library[1], NULL);
  CALL(vkDestroyShaderModule)(dev, module[0], NULL);
  CALL(vkDestroyShaderModule)(dev, module[1], NULL);
  for (int again = 0; again < 2; again++) {
    assert(!replay_create(lr) && !replay_create(lr) && seen_libraries[0] == 44 && seen_libraries[1] == 55);
    assert(live_libraries == 2 && !live_modules);
    libraries_drop();
    assert(!live_libraries);
  }
  fail_library = 1;
  assert(replay_create(lr) == -1 && !live_modules);
  fail_library = 0;
  libraries_drop();
  CALL(vkDestroyPipeline)(dev, linked, NULL);
  assert(records() == before && !recs_incomplete);
}

// A driver that checks what it is handed: every object a create info names is one that lives.
static uint8_t dep_live[10000];
static uint64_t next_dep = 6000, next_part = 7000;
static int fail_layout, deps_made;

static VkResult create_checked_layout(VkDevice dev, const VkPipelineLayoutCreateInfo *info, const VkAllocationCallbacks *alloc,
                                      VkPipelineLayout *out) {
  if (fail_layout) return VK_ERROR_OUT_OF_HOST_MEMORY;
  for (uint32_t i = 0; i < info->setLayoutCount; i++) assert(dep_live[(uintptr_t)info->pSetLayouts[i]]);
  dep_live[next_dep] = 1;
  *out = (VkPipelineLayout)next_dep++;
  deps_made++;
  return VK_SUCCESS;
}

static VkResult create_checked_set_layout(VkDevice dev, const VkDescriptorSetLayoutCreateInfo *info,
                                          const VkAllocationCallbacks *alloc, VkDescriptorSetLayout *out) {
  dep_live[next_dep] = 1;
  *out = (VkDescriptorSetLayout)next_dep++;
  return VK_SUCCESS;
}

static VkResult create_checked_pass(VkDevice dev, const VkRenderPassCreateInfo *info, const VkAllocationCallbacks *alloc,
                                    VkRenderPass *out) {
  dep_live[next_dep] = 1;
  *out = (VkRenderPass)next_dep++;
  deps_made++;
  return VK_SUCCESS;
}

static VkResult create_checked_pass2(VkDevice dev, const VkRenderPassCreateInfo2 *info, const VkAllocationCallbacks *alloc,
                                     VkRenderPass *out) {
  dep_live[next_dep] = 1;
  *out = (VkRenderPass)next_dep++;
  deps_made++;
  return VK_SUCCESS;
}

static void destroy_checked(uint64_t h) {
  assert(dep_live[h]);
  dep_live[h] = 0;
}

static void destroy_checked_layout(VkDevice dev, VkPipelineLayout h, const VkAllocationCallbacks *alloc) {
  destroy_checked((uintptr_t)h);
}
static void destroy_checked_set_layout(VkDevice dev, VkDescriptorSetLayout h, const VkAllocationCallbacks *alloc) {
  destroy_checked((uintptr_t)h);
}
static void destroy_checked_pass(VkDevice dev, VkRenderPass h, const VkAllocationCallbacks *alloc) {
  destroy_checked((uintptr_t)h);
}
static void destroy_checked_pipeline(VkDevice dev, VkPipeline h, const VkAllocationCallbacks *alloc) {
  destroy_checked((uintptr_t)h);
}

// Libraries get a new handle each time; any other pipeline is the one its subpass names.
static VkResult create_checked(VkDevice dev, VkPipelineCache cache, uint32_t n, const VkGraphicsPipelineCreateInfo *info,
                               const VkAllocationCallbacks *alloc, VkPipeline *out) {
  for (uint32_t i = 0; i < n; i++) {
    const VkPipelineCreateFlags2CreateInfo *f2 =
        chain_find(info[i].pNext, VK_STRUCTURE_TYPE_PIPELINE_CREATE_FLAGS_2_CREATE_INFO);
    int derivative = f2 ? !!(f2->flags & VK_PIPELINE_CREATE_2_DERIVATIVE_BIT)
                        : !!(info[i].flags & VK_PIPELINE_CREATE_DERIVATIVE_BIT);
    if (derivative && info[i].basePipelineHandle)
      assert(info[i].basePipelineIndex == -1 && dep_live[(uintptr_t)info[i].basePipelineHandle]);
    else if (derivative)
      assert(info[i].basePipelineIndex >= 0 && info[i].basePipelineIndex < (int32_t)i);
    assert(!info[i].layout || dep_live[(uintptr_t)info[i].layout]);
    assert(!info[i].renderPass || dep_live[(uintptr_t)info[i].renderPass]);
    const VkPipelineLibraryCreateInfoKHR *l = chain_find(info[i].pNext, VK_STRUCTURE_TYPE_PIPELINE_LIBRARY_CREATE_INFO_KHR);
    for (uint32_t k = 0; l && k < l->libraryCount; k++) assert(dep_live[(uintptr_t)l->pLibraries[k]]);
    uint64_t made = info[i].flags & VK_PIPELINE_CREATE_LIBRARY_BIT_KHR ? next_part++ : 8000 + info[i].subpass;
    dep_live[made] = 1;
    out[i] = (VkPipeline)made;
  }
  return VK_SUCCESS;
}

static size_t live_in(uint64_t from, uint64_t to) {
  size_t n = 0;
  for (uint64_t h = from; h < to; h++) n += dep_live[h];
  return n;
}

static void checked_driver(void) {
  down.vkCreatePipelineLayout = create_checked_layout;
  down.vkDestroyPipelineLayout = destroy_checked_layout;
  down.vkCreateDescriptorSetLayout = create_checked_set_layout;
  down.vkDestroyDescriptorSetLayout = destroy_checked_set_layout;
  down.vkCreateRenderPass = create_checked_pass;
  down.vkCreateRenderPass2 = create_checked_pass2;
  down.vkDestroyRenderPass = destroy_checked_pass;
  down.vkCreateGraphicsPipelines = create_checked;
  down.vkDestroyPipeline = destroy_checked_pipeline;
}

static void libraries_outlive_layouts_and_passes(void) {
  VkDevice dev = (VkDevice)4;
  size_t before = records();
  checked_driver();
  VkDescriptorSetLayoutCreateInfo sci = {.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO};
  VkDescriptorSetLayout set;
  assert(CALL(vkCreateDescriptorSetLayout)(dev, &sci, NULL, &set) == VK_SUCCESS);
  VkPipelineLayoutCreateInfo lci = {
      .sType = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO, .setLayoutCount = 1, .pSetLayouts = &set};
  VkPipelineLayout a, b;
  assert(CALL(vkCreatePipelineLayout)(dev, &lci, NULL, &a) == VK_SUCCESS);
  assert(CALL(vkCreatePipelineLayout)(dev, &lci, NULL, &b) == VK_SUCCESS);
  VkRenderPassCreateInfo pci = {.sType = VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO};
  VkRenderPassCreateInfo2 pci2 = {.sType = VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO_2};
  VkRenderPass pass, pass2;
  assert(CALL(vkCreateRenderPass)(dev, &pci, NULL, &pass) == VK_SUCCESS);
  assert(CALL(vkCreateRenderPass2)(dev, &pci2, NULL, &pass2) == VK_SUCCESS);
  VkGraphicsPipelineCreateInfo part = {.sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
                                       .flags = VK_PIPELINE_CREATE_LIBRARY_BIT_KHR,
                                       .layout = a,
                                       .renderPass = pass};
  VkPipeline library, linked;
  assert(CALL(vkCreateGraphicsPipelines)(dev, VK_NULL_HANDLE, 1, &part, NULL, &library) == VK_SUCCESS);
  VkPipelineLibraryCreateInfoKHR from = {VK_STRUCTURE_TYPE_PIPELINE_LIBRARY_CREATE_INFO_KHR, NULL, 1, &library};
  VkGraphicsPipelineCreateInfo info = {.sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
                                       .pNext = &from,
                                       .layout = b,
                                       .renderPass = pass2,
                                       .subpass = 1};
  assert(CALL(vkCreateGraphicsPipelines)(dev, VK_NULL_HANDLE, 1, &info, NULL, &linked) == VK_SUCCESS);
  struct shim_rec *lr = hget((uintptr_t)linked)->rec;
  deps_made = 0;
  assert(!replay_create(lr) && !deps_made);
  libraries_drop();

  CALL(vkDestroyPipeline)(dev, library, NULL);
  CALL(vkDestroyPipelineLayout)(dev, a, NULL);
  CALL(vkDestroyPipelineLayout)(dev, b, NULL);
  CALL(vkDestroyRenderPass)(dev, pass, NULL);
  CALL(vkDestroyRenderPass)(dev, pass2, NULL);
  CALL(vkDestroyDescriptorSetLayout)(dev, set, NULL);
  assert(dep_live[(uintptr_t)set]);
  for (int again = 0; again < 2; again++) {
    assert(!replay_create(lr));
    libraries_drop();
    assert(live_in(6000, next_dep) == 1 && !live_in(7000, next_part));
  }
  fail_layout = 1;
  assert(replay_create(lr) == -1);
  fail_layout = 0;
  libraries_drop();
  assert(live_in(6000, next_dep) == 1 && !live_in(7000, next_part));
  CALL(vkDestroyPipeline)(dev, linked, NULL);
  assert(!dep_live[(uintptr_t)set] && records() == before && !recs_incomplete);
}

static void pipelines_made_again_do_not_name_gone_bases(void) {
  VkDevice dev = (VkDevice)4;
  size_t before = records();
  checked_driver();
  VkPipelineCreateFlags2CreateInfo flags2 = {
      VK_STRUCTURE_TYPE_PIPELINE_CREATE_FLAGS_2_CREATE_INFO, NULL,
      VK_PIPELINE_CREATE_2_LIBRARY_BIT_KHR | VK_PIPELINE_CREATE_2_DERIVATIVE_BIT};
  VkGraphicsPipelineCreateInfo part[2] = {
      {.sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
       .flags = VK_PIPELINE_CREATE_ALLOW_DERIVATIVES_BIT,
       .basePipelineIndex = -1,
       .subpass = 2},
      {.sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
       .pNext = &flags2,
       .flags = VK_PIPELINE_CREATE_LIBRARY_BIT_KHR | VK_PIPELINE_CREATE_DERIVATIVE_BIT,
       .basePipelineIndex = 0}};
  VkPipeline made[2], library[2], linked, child;
  assert(CALL(vkCreateGraphicsPipelines)(dev, VK_NULL_HANDLE, 2, part, NULL, made) == VK_SUCCESS);
  VkGraphicsPipelineCreateInfo of = {.sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO,
                                     .flags = VK_PIPELINE_CREATE_LIBRARY_BIT_KHR | VK_PIPELINE_CREATE_DERIVATIVE_BIT,
                                     .basePipelineHandle = made[0],
                                     .basePipelineIndex = -1};
  library[0] = made[1];
  assert(CALL(vkCreateGraphicsPipelines)(dev, VK_NULL_HANDLE, 1, &of, NULL, &library[1]) == VK_SUCCESS);
  VkPipelineLibraryCreateInfoKHR from = {VK_STRUCTURE_TYPE_PIPELINE_LIBRARY_CREATE_INFO_KHR, NULL, 2, library};
  VkGraphicsPipelineCreateInfo info = {
      .sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO, .pNext = &from, .basePipelineIndex = -1, .subpass = 3};
  assert(CALL(vkCreateGraphicsPipelines)(dev, VK_NULL_HANDLE, 1, &info, NULL, &linked) == VK_SUCCESS);
  of.flags = VK_PIPELINE_CREATE_DERIVATIVE_BIT;
  of.subpass = 4;
  assert(CALL(vkCreateGraphicsPipelines)(dev, VK_NULL_HANDLE, 1, &of, NULL, &child) == VK_SUCCESS);
  struct shim_rec *lr = hget((uintptr_t)linked)->rec, *cr = hget((uintptr_t)child)->rec;
  struct rec_vkCreateGraphicsPipelines *kept = (struct rec_vkCreateGraphicsPipelines *)hget((uintptr_t)made[1])->rec;
  CALL(vkDestroyPipeline)(dev, made[0], NULL);
  CALL(vkDestroyPipeline)(dev, made[1], NULL);
  CALL(vkDestroyPipeline)(dev, library[1], NULL);
  assert(!replay_create(lr));
  libraries_drop();
  const VkPipelineCreateFlags2CreateInfo *f2 = kept->pCreateInfos[1].pNext;
  assert(kept->pCreateInfos[1].basePipelineIndex == 0 &&
         kept->pCreateInfos[1].flags == (VK_PIPELINE_CREATE_LIBRARY_BIT_KHR | VK_PIPELINE_CREATE_DERIVATIVE_BIT) &&
         f2->flags == flags2.flags);
  // a pipeline whose base is gone is not handed the dead handle either
  assert(!replay_create(cr));
  CALL(vkDestroyPipeline)(dev, linked, NULL);
  CALL(vkDestroyPipeline)(dev, child, NULL);
  assert(records() == before && !recs_incomplete);

  // a batch replayed for the pipeline that lives does not leave the destroyed one behind
  VkGraphicsPipelineCreateInfo both[2] = {
      {.sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO, .basePipelineIndex = -1, .subpass = 5},
      {.sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO, .basePipelineIndex = -1, .subpass = 6}};
  assert(CALL(vkCreateGraphicsPipelines)(dev, VK_NULL_HANDLE, 2, both, NULL, made) == VK_SUCCESS);
  struct shim_rec *pair_rec = hget((uintptr_t)made[1])->rec;
  CALL(vkDestroyPipeline)(dev, made[0], NULL);
  assert(!replay_create(pair_rec) && !dep_live[8005] && dep_live[8006]);
  CALL(vkDestroyPipeline)(dev, made[1], NULL);
  assert(records() == before && !recs_incomplete);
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

static uint64_t next_layout = 500;
static uint64_t next_buffer = 8000;
static uint64_t next_view = 9000;
static uint64_t next_pool = 700;
static uint64_t forced_set = 0;
static uint64_t forced_buffer = 0;

static VkResult create_set_layout(VkDevice dev, const VkDescriptorSetLayoutCreateInfo *info,
                                  const VkAllocationCallbacks *alloc, VkDescriptorSetLayout *out) {
  *out = (VkDescriptorSetLayout)next_layout++;
  return VK_SUCCESS;
}

static VkResult create_buffer(VkDevice dev, const VkBufferCreateInfo *info, const VkAllocationCallbacks *alloc,
                              VkBuffer *out) {
  *out = (VkBuffer)(forced_buffer ? forced_buffer : next_buffer++);
  forced_buffer = 0;
  return VK_SUCCESS;
}

static void destroy_buffer(VkDevice dev, VkBuffer buf, const VkAllocationCallbacks *alloc) {}

static VkResult create_image_view(VkDevice dev, const VkImageViewCreateInfo *info, const VkAllocationCallbacks *alloc,
                                  VkImageView *out) {
  *out = (VkImageView)next_view++;
  return VK_SUCCESS;
}

static VkResult create_descriptor_pool(VkDevice dev, const VkDescriptorPoolCreateInfo *info,
                                       const VkAllocationCallbacks *alloc, VkDescriptorPool *out) {
  *out = (VkDescriptorPool)next_pool++;
  return VK_SUCCESS;
}

static VkResult reset_descriptor_pool(VkDevice dev, VkDescriptorPool pool, VkDescriptorPoolResetFlags flags) {
  return mock_result;
}

static VkResult free_descriptor_sets(VkDevice dev, VkDescriptorPool pool, uint32_t count, const VkDescriptorSet *sets) {
  return VK_SUCCESS;
}

static VkResult allocate_sets_forced(VkDevice dev, const VkDescriptorSetAllocateInfo *info, VkDescriptorSet *out) {
  for (uint32_t i = 0; i < info->descriptorSetCount; i++) {
    out[i] = (VkDescriptorSet)(forced_set ? forced_set : next_set++);
    forced_set = 0;
  }
  return VK_SUCCESS;
}

// Simulated descriptor table driven by down.vkUpdateDescriptorSets during replay_update() checks.
#define SIM_SETS 8
#define SIM_BINDINGS 4
#define SIM_ELEMS 16
static VkDescriptorSet sim_sets[SIM_SETS];
static uint32_t sim_set_count;
static uint32_t sim_binding_counts[SIM_BINDINGS];
static uint64_t sim_val[SIM_SETS][SIM_BINDINGS][SIM_ELEMS];
static VkDescriptorType sim_type[SIM_SETS][SIM_BINDINGS][SIM_ELEMS];
static uint32_t sim_replayed_writes, sim_replayed_copies;

static void sim_reset(const VkDescriptorSet *sets, uint32_t nsets, const uint32_t *bcounts, uint32_t nbindings) {
  sim_set_count = nsets;
  for (uint32_t i = 0; i < nsets; i++) sim_sets[i] = sets[i];
  for (uint32_t b = 0; b < SIM_BINDINGS; b++) sim_binding_counts[b] = b < nbindings ? bcounts[b] : 0;
  memset(sim_val, 0, sizeof(sim_val));
  memset(sim_type, 0, sizeof(sim_type));
  sim_replayed_writes = sim_replayed_copies = 0;
}

static int sim_find_set(VkDescriptorSet s) {
  for (uint32_t i = 0; i < sim_set_count; i++)
    if (sim_sets[i] == s) return (int)i;
  return -1;
}

static void sim_step_slot(uint32_t *b, uint32_t *e) {
  (*e)++;
  while (*b < SIM_BINDINGS && *e >= sim_binding_counts[*b]) {
    (*b)++;
    *e = 0;
  }
}

static void sim_apply_updates(VkDevice dev, uint32_t nw, const VkWriteDescriptorSet *ws, uint32_t nc,
                              const VkCopyDescriptorSet *cs) {
  sim_replayed_writes += nw;
  sim_replayed_copies += nc;
  for (uint32_t i = 0; i < nw; i++) {
    int s = sim_find_set(ws[i].dstSet);
    if (s < 0) continue;
    uint32_t b = ws[i].dstBinding, e = ws[i].dstArrayElement;
    while (b < SIM_BINDINGS && sim_binding_counts[b] == 0) {
      b++;
      e = 0;
    }
    for (uint32_t j = 0; j < ws[i].descriptorCount; j++) {
      assert(b < SIM_BINDINGS && e < sim_binding_counts[b]);
      uint64_t v = 0;
      if (ws[i].pBufferInfo) v = (uint64_t)(uintptr_t)ws[i].pBufferInfo[j].buffer;
      else if (ws[i].pImageInfo) v = (uint64_t)(uintptr_t)ws[i].pImageInfo[j].imageView;
      else if (ws[i].pTexelBufferView) v = (uint64_t)(uintptr_t)ws[i].pTexelBufferView[j];
      sim_val[s][b][e] = v;
      sim_type[s][b][e] = ws[i].descriptorType;
      if (j + 1 < ws[i].descriptorCount) sim_step_slot(&b, &e);
    }
  }
  for (uint32_t i = 0; i < nc; i++) {
    int ss = sim_find_set(cs[i].srcSet), ds = sim_find_set(cs[i].dstSet);
    if (ss < 0 || ds < 0) continue;
    uint64_t tmp_v[64];
    VkDescriptorType tmp_t[64];
    uint32_t sb = cs[i].srcBinding, se = cs[i].srcArrayElement;
    while (sb < SIM_BINDINGS && sim_binding_counts[sb] == 0) {
      sb++;
      se = 0;
    }
    for (uint32_t j = 0; j < cs[i].descriptorCount; j++) {
      assert(sb < SIM_BINDINGS && se < sim_binding_counts[sb]);
      tmp_v[j] = sim_val[ss][sb][se];
      tmp_t[j] = sim_type[ss][sb][se];
      if (j + 1 < cs[i].descriptorCount) sim_step_slot(&sb, &se);
    }
    uint32_t db = cs[i].dstBinding, de = cs[i].dstArrayElement;
    while (db < SIM_BINDINGS && sim_binding_counts[db] == 0) {
      db++;
      de = 0;
    }
    for (uint32_t j = 0; j < cs[i].descriptorCount; j++) {
      assert(db < SIM_BINDINGS && de < sim_binding_counts[db]);
      sim_val[ds][db][de] = tmp_v[j];
      sim_type[ds][db][de] = tmp_t[j];
      if (j + 1 < cs[i].descriptorCount) sim_step_slot(&db, &de);
    }
  }
}

static void replay_all_updates_into_sim(void) {
  PFN_vkUpdateDescriptorSets prev = down.vkUpdateDescriptorSets;
  down.vkUpdateDescriptorSets = sim_apply_updates;
  for (struct shim_rec *r = updates_head; r; r = r->cb_next) assert(replay_update(r) == 0);
  down.vkUpdateDescriptorSets = prev;
}

static VkBuffer make_live_buffer(VkDevice dev) {
  VkBufferCreateInfo bci = {.sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO, .size = 256,
                            .usage = VK_BUFFER_USAGE_STORAGE_BUFFER_BIT};
  VkBuffer b = VK_NULL_HANDLE;
  assert(CALL(vkCreateBuffer)(dev, &bci, NULL, &b) == VK_SUCCESS);
  return b;
}

static VkImageView make_live_image_view(VkDevice dev) {
  VkImageViewCreateInfo ici = {.sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO};
  VkImageView v = VK_NULL_HANDLE;
  assert(CALL(vkCreateImageView)(dev, &ici, NULL, &v) == VK_SUCCESS);
  return v;
}

static void descriptor_copy_and_mutable_updates(void) {
  VkDevice dev = (VkDevice)4;
  down.vkCreateDescriptorSetLayout = create_set_layout;
  down.vkAllocateDescriptorSets = allocate_sets_forced;
  down.vkUpdateDescriptorSets = write_sets;
  down.vkCreateBuffer = create_buffer;
  down.vkDestroyBuffer = destroy_buffer;
  down.vkCreateImageView = create_image_view;
  down.vkCreateDescriptorPool = create_descriptor_pool;
  down.vkResetDescriptorPool = reset_descriptor_pool;
  down.vkFreeDescriptorSets = free_descriptor_sets;

  VkDescriptorPoolSize pool_sizes[4] = {
      {.type = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, .descriptorCount = 4096},
      {.type = VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE, .descriptorCount = 1024},
      {.type = VK_DESCRIPTOR_TYPE_MUTABLE_EXT, .descriptorCount = 1024},
      {.type = VK_DESCRIPTOR_TYPE_INLINE_UNIFORM_BLOCK, .descriptorCount = 256},
  };
  VkDescriptorPoolCreateInfo pci = {.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO,
                                    .flags = VK_DESCRIPTOR_POOL_CREATE_FREE_DESCRIPTOR_SET_BIT, .maxSets = 64,
                                    .poolSizeCount = 4, .pPoolSizes = pool_sizes};
  VkDescriptorPool pool_a, pool_b;
  assert(CALL(vkCreateDescriptorPool)(dev, &pci, NULL, &pool_a) == VK_SUCCESS);
  assert(CALL(vkCreateDescriptorPool)(dev, &pci, NULL, &pool_b) == VK_SUCCESS);

  VkDescriptorType mutable_allowed[2] = {VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE};
  VkMutableDescriptorTypeListEXT mutable_lists[2] = {
      {.descriptorTypeCount = 2, .pDescriptorTypes = mutable_allowed},
      {.descriptorTypeCount = 0, .pDescriptorTypes = NULL},
  };
  VkMutableDescriptorTypeCreateInfoEXT mutable_info = {
      .sType = VK_STRUCTURE_TYPE_MUTABLE_DESCRIPTOR_TYPE_CREATE_INFO_EXT,
      .mutableDescriptorTypeListCount = 2,
      .pMutableDescriptorTypeLists = mutable_lists,
  };
  VkDescriptorSetLayoutBinding heap_bindings[2] = {
      {.binding = 0, .descriptorType = VK_DESCRIPTOR_TYPE_MUTABLE_EXT, .descriptorCount = 16},
      {.binding = 1, .descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, .descriptorCount = 16},
  };
  VkDescriptorSetLayoutCreateInfo heap_ci = {.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO,
                                             .pNext = &mutable_info, .bindingCount = 2, .pBindings = heap_bindings};
  VkDescriptorSetLayout heap_layout;
  assert(CALL(vkCreateDescriptorSetLayout)(dev, &heap_ci, NULL, &heap_layout) == VK_SUCCESS);

  VkDescriptorSetLayout layouts[3] = {heap_layout, heap_layout, heap_layout};
  VkDescriptorSet set[3];
  VkDescriptorSetAllocateInfo alloc = {.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO,
                                       .descriptorPool = pool_a, .descriptorSetCount = 3, .pSetLayouts = layouts};
  assert(CALL(vkAllocateDescriptorSets)(dev, &alloc, set) == VK_SUCCESS);

  VkBuffer live_buf[4];
  for (int i = 0; i < 4; i++) live_buf[i] = make_live_buffer(dev);
  VkImageView live_img[2] = {make_live_image_view(dev), make_live_image_view(dev)};

  for (uint64_t frame = 0; frame < 20000; frame++) {
    if ((frame & 1) == 0) {
      VkDescriptorBufferInfo bi[2] = {{live_buf[frame & 3], 0, VK_WHOLE_SIZE},
                                      {live_buf[(frame + 1) & 3], 0, VK_WHOLE_SIZE}};
      VkWriteDescriptorSet w = {.sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, .dstSet = set[0], .dstBinding = 0,
                                .dstArrayElement = 0, .descriptorCount = 2,
                                .descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, .pBufferInfo = bi};
      CALL(vkUpdateDescriptorSets)(dev, 1, &w, 0, NULL);
    } else {
      VkDescriptorImageInfo ii[2] = {{VK_NULL_HANDLE, live_img[0], VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL},
                                     {VK_NULL_HANDLE, live_img[1], VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL}};
      VkWriteDescriptorSet w = {.sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, .dstSet = set[0], .dstBinding = 0,
                                .dstArrayElement = 0, .descriptorCount = 2,
                                .descriptorType = VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE, .pImageInfo = ii};
      CALL(vkUpdateDescriptorSets)(dev, 1, &w, 0, NULL);
    }
    VkCopyDescriptorSet copy = {.sType = VK_STRUCTURE_TYPE_COPY_DESCRIPTOR_SET, .srcSet = set[0], .srcBinding = 0,
                                .dstSet = set[1], .dstBinding = 0, .descriptorCount = 2};
    CALL(vkUpdateDescriptorSets)(dev, 0, NULL, 1, &copy);
    assert(updates_count <= 1032);
  }
  updates_prune();
  assert(updates_count == 3);
  sim_reset(set, 3, (uint32_t[]){16, 16}, 2);
  replay_all_updates_into_sim();
  assert(sim_replayed_copies == 0);
  assert(sim_val[0][0][0] == (uintptr_t)live_img[0] && sim_type[0][0][0] == VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE);
  assert(sim_val[0][0][1] == (uintptr_t)live_img[1] && sim_type[0][0][1] == VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE);
  assert(sim_val[1][0][0] == (uintptr_t)live_img[0] && sim_type[1][0][0] == VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE);
  assert(sim_val[1][0][1] == (uintptr_t)live_img[1] && sim_type[1][0][1] == VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE);

  VkDescriptorBufferInfo cyc_bi = {live_buf[0], 0, VK_WHOLE_SIZE};
  VkWriteDescriptorSet cyc_init = {.sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, .dstSet = set[0], .dstBinding = 1,
                                   .dstArrayElement = 0, .descriptorCount = 1,
                                   .descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, .pBufferInfo = &cyc_bi};
  CALL(vkUpdateDescriptorSets)(dev, 1, &cyc_init, 0, NULL);
  VkCopyDescriptorSet ab = {.sType = VK_STRUCTURE_TYPE_COPY_DESCRIPTOR_SET, .srcSet = set[0], .srcBinding = 1,
                            .dstSet = set[1], .dstBinding = 1, .descriptorCount = 1};
  VkCopyDescriptorSet ba = {.sType = VK_STRUCTURE_TYPE_COPY_DESCRIPTOR_SET, .srcSet = set[1], .srcBinding = 1,
                            .dstSet = set[0], .dstBinding = 1, .descriptorCount = 1};
  for (uint32_t i = 0; i < 100000; i++) {
    CALL(vkUpdateDescriptorSets)(dev, 0, NULL, 1, (i & 1) ? &ba : &ab);
    assert(updates_count <= 1040);
  }
  updates_prune();
  assert(updates_count <= 6);
  sim_reset(set, 3, (uint32_t[]){16, 16}, 2);
  replay_all_updates_into_sim();
  assert(sim_val[0][1][0] == (uintptr_t)live_buf[0] && sim_val[1][1][0] == (uintptr_t)live_buf[0]);

  VkDescriptorBufferInfo sw_a = {live_buf[1], 0, VK_WHOLE_SIZE};
  VkDescriptorBufferInfo sw_b = {live_buf[2], 0, VK_WHOLE_SIZE};
  VkWriteDescriptorSet sw_init[2] = {
      {.sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, .dstSet = set[0], .dstBinding = 1, .dstArrayElement = 1,
       .descriptorCount = 1, .descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, .pBufferInfo = &sw_a},
      {.sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, .dstSet = set[1], .dstBinding = 1, .dstArrayElement = 1,
       .descriptorCount = 1, .descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, .pBufferInfo = &sw_b},
  };
  CALL(vkUpdateDescriptorSets)(dev, 2, sw_init, 0, NULL);
  VkCopyDescriptorSet c_ac = {.sType = VK_STRUCTURE_TYPE_COPY_DESCRIPTOR_SET, .srcSet = set[0], .srcBinding = 1,
                              .srcArrayElement = 1, .dstSet = set[2], .dstBinding = 1, .dstArrayElement = 1,
                              .descriptorCount = 1};
  VkCopyDescriptorSet c_ba = {.sType = VK_STRUCTURE_TYPE_COPY_DESCRIPTOR_SET, .srcSet = set[1], .srcBinding = 1,
                              .srcArrayElement = 1, .dstSet = set[0], .dstBinding = 1, .dstArrayElement = 1,
                              .descriptorCount = 1};
  VkCopyDescriptorSet c_cb = {.sType = VK_STRUCTURE_TYPE_COPY_DESCRIPTOR_SET, .srcSet = set[2], .srcBinding = 1,
                              .srcArrayElement = 1, .dstSet = set[1], .dstBinding = 1, .dstArrayElement = 1,
                              .descriptorCount = 1};
  for (uint32_t i = 0; i < 3001; i++) {
    CALL(vkUpdateDescriptorSets)(dev, 0, NULL, 1, &c_ac);
    CALL(vkUpdateDescriptorSets)(dev, 0, NULL, 1, &c_ba);
    CALL(vkUpdateDescriptorSets)(dev, 0, NULL, 1, &c_cb);
    assert(updates_count <= 1050);
  }
  updates_prune();
  assert(updates_count <= 10);
  sim_reset(set, 3, (uint32_t[]){16, 16}, 2);
  replay_all_updates_into_sim();
  assert(sim_val[0][1][1] == (uintptr_t)live_buf[2]);
  assert(sim_val[1][1][1] == (uintptr_t)live_buf[1]);
  assert(sim_val[2][1][1] == (uintptr_t)live_buf[1]);

  VkDescriptorBufferInfo m0 = {live_buf[0], 0, VK_WHOLE_SIZE};
  VkDescriptorBufferInfo m1 = {live_buf[1], 0, VK_WHOLE_SIZE};
  VkDescriptorBufferInfo m2 = {live_buf[2], 0, VK_WHOLE_SIZE};
  VkWriteDescriptorSet mw0 = {.sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, .dstSet = set[0], .dstBinding = 1,
                              .dstArrayElement = 3, .descriptorCount = 1,
                              .descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, .pBufferInfo = &m0};
  CALL(vkUpdateDescriptorSets)(dev, 1, &mw0, 0, NULL);
  VkWriteDescriptorSet mixed_w = {.sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, .dstSet = set[0], .dstBinding = 1,
                                  .dstArrayElement = 3, .descriptorCount = 1,
                                  .descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, .pBufferInfo = &m1};
  VkCopyDescriptorSet mixed_c = {.sType = VK_STRUCTURE_TYPE_COPY_DESCRIPTOR_SET, .srcSet = set[0], .srcBinding = 1,
                                 .srcArrayElement = 3, .dstSet = set[1], .dstBinding = 1, .dstArrayElement = 3,
                                 .descriptorCount = 1};
  CALL(vkUpdateDescriptorSets)(dev, 1, &mixed_w, 1, &mixed_c);
  VkWriteDescriptorSet mw2 = {.sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, .dstSet = set[0], .dstBinding = 1,
                              .dstArrayElement = 3, .descriptorCount = 1,
                              .descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, .pBufferInfo = &m2};
  CALL(vkUpdateDescriptorSets)(dev, 1, &mw2, 0, NULL);
  updates_prune();
  sim_reset(set, 3, (uint32_t[]){16, 16}, 2);
  replay_all_updates_into_sim();
  assert(sim_val[0][1][3] == (uintptr_t)live_buf[2] && sim_val[1][1][3] == (uintptr_t)live_buf[1]);

  // Compatibility case: null VK_DESCRIPTOR_TYPE_MUTABLE_EXT reset writes.
  for (uint64_t i = 0; i < 5000; i++) {
    VkWriteDescriptorSet mw = {.sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, .dstSet = set[0], .dstBinding = 0,
                               .dstArrayElement = 4, .descriptorCount = 2,
                               .descriptorType = VK_DESCRIPTOR_TYPE_MUTABLE_EXT};
    CALL(vkUpdateDescriptorSets)(dev, 1, &mw, 0, NULL);
    assert(updates_count <= 1060);
  }
  updates_prune();
  uint32_t mutable_kept = 0;
  for (struct shim_rec *r = updates_head; r; r = r->cb_next) {
    const struct rec_vkUpdateDescriptorSets *u = (const struct rec_vkUpdateDescriptorSets *)r;
    if (u->descriptorWriteCount && u->pDescriptorWrites[0].descriptorType == VK_DESCRIPTOR_TYPE_MUTABLE_EXT)
      mutable_kept++;
  }
  assert(mutable_kept == 1);

  assert(CALL(vkFreeDescriptorSets)(dev, pool_a, 3, set) == VK_SUCCESS);
  kept(0, NULL);

  VkDescriptorSet src_a, dst_b;
  VkDescriptorSetAllocateInfo alloc_a = {.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO,
                                         .descriptorPool = pool_a, .descriptorSetCount = 1, .pSetLayouts = &heap_layout};
  VkDescriptorSetAllocateInfo alloc_b = {.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO,
                                         .descriptorPool = pool_b, .descriptorSetCount = 1, .pSetLayouts = &heap_layout};
  assert(CALL(vkAllocateDescriptorSets)(dev, &alloc_a, &src_a) == VK_SUCCESS);
  assert(CALL(vkAllocateDescriptorSets)(dev, &alloc_b, &dst_b) == VK_SUCCESS);

  VkDescriptorBufferInfo lb0 = {live_buf[0], 0, VK_WHOLE_SIZE};
  VkWriteDescriptorSet w_a = {.sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, .dstSet = src_a, .dstBinding = 1,
                              .dstArrayElement = 0, .descriptorCount = 1,
                              .descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, .pBufferInfo = &lb0};
  VkCopyDescriptorSet c_ab = {.sType = VK_STRUCTURE_TYPE_COPY_DESCRIPTOR_SET, .srcSet = src_a, .srcBinding = 1,
                              .dstSet = dst_b, .dstBinding = 1, .descriptorCount = 1};
  CALL(vkUpdateDescriptorSets)(dev, 1, &w_a, 0, NULL);
  CALL(vkUpdateDescriptorSets)(dev, 0, NULL, 1, &c_ab);
  uint64_t saved_src_handle = (uint64_t)(uintptr_t)src_a;
  assert(CALL(vkFreeDescriptorSets)(dev, pool_a, 1, &src_a) == VK_SUCCESS);
  sim_reset(&dst_b, 1, (uint32_t[]){16, 16}, 2);
  replay_all_updates_into_sim();
  assert(sim_val[0][1][0] == (uintptr_t)live_buf[0]);

  forced_set = saved_src_handle;
  VkDescriptorSet src_reused;
  assert(CALL(vkAllocateDescriptorSets)(dev, &alloc_a, &src_reused) == VK_SUCCESS);
  assert((uint64_t)(uintptr_t)src_reused == saved_src_handle);
  VkDescriptorBufferInfo lb1 = {live_buf[1], 0, VK_WHOLE_SIZE};
  VkWriteDescriptorSet w_reused = {.sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, .dstSet = src_reused,
                                   .dstBinding = 1, .dstArrayElement = 0, .descriptorCount = 1,
                                   .descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, .pBufferInfo = &lb1};
  CALL(vkUpdateDescriptorSets)(dev, 1, &w_reused, 0, NULL);
  VkDescriptorSet pair_sets[2] = {src_reused, dst_b};
  sim_reset(pair_sets, 2, (uint32_t[]){16, 16}, 2);
  replay_all_updates_into_sim();
  assert(sim_val[0][1][0] == (uintptr_t)live_buf[1]);
  assert(sim_val[1][1][0] == (uintptr_t)live_buf[0]);

  VkDescriptorBufferInfo lb2 = {live_buf[2], 0, VK_WHOLE_SIZE};
  VkWriteDescriptorSet w_a2 = {.sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, .dstSet = src_reused, .dstBinding = 1,
                               .dstArrayElement = 1, .descriptorCount = 1,
                               .descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, .pBufferInfo = &lb2};
  VkCopyDescriptorSet c_ab2 = {.sType = VK_STRUCTURE_TYPE_COPY_DESCRIPTOR_SET, .srcSet = src_reused, .srcBinding = 1,
                               .srcArrayElement = 1, .dstSet = dst_b, .dstBinding = 1, .dstArrayElement = 1,
                               .descriptorCount = 1};
  CALL(vkUpdateDescriptorSets)(dev, 1, &w_a2, 0, NULL);
  CALL(vkUpdateDescriptorSets)(dev, 0, NULL, 1, &c_ab2);
  assert(CALL(vkResetDescriptorPool)(dev, pool_a, 0) == VK_SUCCESS);
  sim_reset(&dst_b, 1, (uint32_t[]){16, 16}, 2);
  replay_all_updates_into_sim();
  assert(sim_val[0][1][0] == (uintptr_t)live_buf[0]);
  assert(sim_val[0][1][1] == (uintptr_t)live_buf[2]);

  VkDescriptorSet src_r;
  assert(CALL(vkAllocateDescriptorSets)(dev, &alloc_a, &src_r) == VK_SUCCESS);
  VkBuffer doomed_buf = make_live_buffer(dev);
  uint64_t doomed_handle = (uint64_t)(uintptr_t)doomed_buf;
  VkDescriptorBufferInfo lb_doomed = {doomed_buf, 0, VK_WHOLE_SIZE};
  VkWriteDescriptorSet w_doomed = {.sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, .dstSet = src_r, .dstBinding = 1,
                                   .dstArrayElement = 2, .descriptorCount = 1,
                                   .descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, .pBufferInfo = &lb_doomed};
  VkCopyDescriptorSet c_doomed = {.sType = VK_STRUCTURE_TYPE_COPY_DESCRIPTOR_SET, .srcSet = src_r, .srcBinding = 1,
                                  .srcArrayElement = 2, .dstSet = dst_b, .dstBinding = 1, .dstArrayElement = 2,
                                  .descriptorCount = 1};
  CALL(vkUpdateDescriptorSets)(dev, 1, &w_doomed, 0, NULL);
  CALL(vkUpdateDescriptorSets)(dev, 0, NULL, 1, &c_doomed);
  CALL(vkDestroyBuffer)(dev, doomed_buf, NULL);
  forced_buffer = doomed_handle;
  VkBuffer reused_buf = make_live_buffer(dev);
  assert((uint64_t)(uintptr_t)reused_buf == doomed_handle);
  updates_prune();
  sim_reset(&dst_b, 1, (uint32_t[]){16, 16}, 2);
  replay_all_updates_into_sim();
  assert(sim_val[0][1][2] == 0);
  CALL(vkDestroyBuffer)(dev, reused_buf, NULL);

  assert(CALL(vkResetDescriptorPool)(dev, pool_a, 0) == VK_SUCCESS);
  assert(CALL(vkResetDescriptorPool)(dev, pool_b, 0) == VK_SUCCESS);
  kept(0, NULL);

  VkDescriptorSetLayoutBinding x_bindings[3] = {
      {.binding = 2, .descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, .descriptorCount = 2},
      {.binding = 1, .descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, .descriptorCount = 0},
      {.binding = 0, .descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, .descriptorCount = 1},
  };
  VkDescriptorSetLayoutCreateInfo x_ci = {.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO,
                                          .bindingCount = 3, .pBindings = x_bindings};
  VkDescriptorSetLayout x_layout;
  assert(CALL(vkCreateDescriptorSetLayout)(dev, &x_ci, NULL, &x_layout) == VK_SUCCESS);
  VkDescriptorSetLayout x_layouts[3] = {x_layout, x_layout, x_layout};
  VkDescriptorSet xset[3];
  VkDescriptorSetAllocateInfo xalloc = {.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO,
                                        .descriptorPool = pool_a, .descriptorSetCount = 3, .pSetLayouts = x_layouts};
  assert(CALL(vkAllocateDescriptorSets)(dev, &xalloc, xset) == VK_SUCCESS);

  for (uint32_t i = 0; i < 5000; i++) {
    VkDescriptorBufferInfo xbi[3] = {{live_buf[0], 0, VK_WHOLE_SIZE},
                                     {live_buf[1], 0, VK_WHOLE_SIZE},
                                     {live_buf[2], 0, VK_WHOLE_SIZE}};
    VkWriteDescriptorSet xw = {.sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, .dstSet = xset[0], .dstBinding = 0,
                               .dstArrayElement = 0, .descriptorCount = 3,
                               .descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, .pBufferInfo = xbi};
    CALL(vkUpdateDescriptorSets)(dev, 1, &xw, 0, NULL);
    assert(updates_count <= 1028);
  }
  updates_prune();
  assert(updates_count == 1);

  VkCopyDescriptorSet xcopy = {.sType = VK_STRUCTURE_TYPE_COPY_DESCRIPTOR_SET, .srcSet = xset[0], .srcBinding = 0,
                               .dstSet = xset[1], .dstBinding = 0, .descriptorCount = 3};
  CALL(vkUpdateDescriptorSets)(dev, 0, NULL, 1, &xcopy);
  VkDescriptorBufferInfo xover = {live_buf[3], 0, VK_WHOLE_SIZE};
  VkWriteDescriptorSet xw0 = {.sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, .dstSet = xset[0], .dstBinding = 0,
                              .dstArrayElement = 0, .descriptorCount = 1,
                              .descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, .pBufferInfo = &xover};
  VkWriteDescriptorSet xw2 = {.sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, .dstSet = xset[0], .dstBinding = 2,
                              .dstArrayElement = 0, .descriptorCount = 1,
                              .descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, .pBufferInfo = &xover};
  VkWriteDescriptorSet xw3 = {.sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, .dstSet = xset[0], .dstBinding = 2,
                              .dstArrayElement = 1, .descriptorCount = 1,
                              .descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, .pBufferInfo = &xover};
  CALL(vkUpdateDescriptorSets)(dev, 1, &xw0, 0, NULL);
  CALL(vkUpdateDescriptorSets)(dev, 1, &xw2, 0, NULL);
  CALL(vkUpdateDescriptorSets)(dev, 1, &xw3, 0, NULL);
  assert(CALL(vkFreeDescriptorSets)(dev, pool_a, 1, &xset[0]) == VK_SUCCESS);
  updates_prune();
  assert(updates_count == 3);
  sim_reset(&xset[1], 1, (uint32_t[]){1, 0, 2}, 3);
  replay_all_updates_into_sim();
  assert(sim_val[0][0][0] == (uintptr_t)live_buf[0]);
  assert(sim_val[0][2][0] == (uintptr_t)live_buf[1]);
  assert(sim_val[0][2][1] == (uintptr_t)live_buf[2]);

  VkBuffer xdead = make_live_buffer(dev);
  VkDescriptorBufferInfo xbi_partial[3] = {{xdead, 0, VK_WHOLE_SIZE},
                                           {live_buf[1], 0, VK_WHOLE_SIZE},
                                           {live_buf[2], 0, VK_WHOLE_SIZE}};
  VkWriteDescriptorSet xw_partial = {.sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, .dstSet = xset[2], .dstBinding = 0,
                                     .dstArrayElement = 0, .descriptorCount = 3,
                                     .descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, .pBufferInfo = xbi_partial};
  CALL(vkUpdateDescriptorSets)(dev, 1, &xw_partial, 0, NULL);
  CALL(vkDestroyBuffer)(dev, xdead, NULL);
  sim_reset(&xset[2], 1, (uint32_t[]){1, 0, 2}, 3);
  replay_all_updates_into_sim();
  assert(sim_val[0][0][0] == 0);
  assert(sim_val[0][2][0] == (uintptr_t)live_buf[1]);
  assert(sim_val[0][2][1] == (uintptr_t)live_buf[2]);

  assert(CALL(vkResetDescriptorPool)(dev, pool_a, 0) == VK_SUCCESS);
  kept(0, NULL);

  VkDescriptorSetLayoutBinding wide_bindings[2] = {
      {.binding = 0, .descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, .descriptorCount = 320},
      {.binding = 1, .descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, .descriptorCount = 320},
  };
  VkDescriptorSetLayoutCreateInfo wide_ci = {.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO,
                                             .bindingCount = 2, .pBindings = wide_bindings};
  VkDescriptorSetLayout wide_layout;
  assert(CALL(vkCreateDescriptorSetLayout)(dev, &wide_ci, NULL, &wide_layout) == VK_SUCCESS);
  VkDescriptorSet wide_a, wide_b;
  VkDescriptorSetAllocateInfo walloc_a = {.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO,
                                          .descriptorPool = pool_a, .descriptorSetCount = 1, .pSetLayouts = &wide_layout};
  VkDescriptorSetAllocateInfo walloc_b = {.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO,
                                          .descriptorPool = pool_b, .descriptorSetCount = 1, .pSetLayouts = &wide_layout};
  assert(CALL(vkAllocateDescriptorSets)(dev, &walloc_a, &wide_a) == VK_SUCCESS);
  assert(CALL(vkAllocateDescriptorSets)(dev, &walloc_b, &wide_b) == VK_SUCCESS);

  VkDescriptorBufferInfo wide_bi[300];
  for (uint32_t j = 0; j < 300; j++) wide_bi[j] = (VkDescriptorBufferInfo){live_buf[j & 3], 0, VK_WHOLE_SIZE};
  VkWriteDescriptorSet wide_w = {.sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, .dstSet = wide_a, .dstBinding = 0,
                                 .dstArrayElement = 0, .descriptorCount = 300,
                                 .descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, .pBufferInfo = wide_bi};
  CALL(vkUpdateDescriptorSets)(dev, 1, &wide_w, 0, NULL);
  VkCopyDescriptorSet wab = {.sType = VK_STRUCTURE_TYPE_COPY_DESCRIPTOR_SET, .srcSet = wide_a, .srcBinding = 0,
                             .dstSet = wide_b, .dstBinding = 0, .descriptorCount = 1};
  VkCopyDescriptorSet wba = {.sType = VK_STRUCTURE_TYPE_COPY_DESCRIPTOR_SET, .srcSet = wide_b, .srcBinding = 0,
                             .dstSet = wide_a, .dstBinding = 0, .descriptorCount = 1};
  for (uint32_t i = 0; i < 20000; i++) {
    CALL(vkUpdateDescriptorSets)(dev, 0, NULL, 1, (i & 1) ? &wba : &wab);
    assert(updates_count <= 1040);
  }
  updates_prune();
  assert(updates_count <= 4);
  int saw_a0 = 0, saw_b0_cyc = 0;
  for (struct shim_rec *r = updates_head; r; r = r->cb_next) {
    const struct rec_vkUpdateDescriptorSets *u = (const struct rec_vkUpdateDescriptorSets *)r;
    assert(u->descriptorCopyCount == 0);
    for (uint32_t i = 0; i < u->descriptorWriteCount; i++) {
      const VkWriteDescriptorSet *w = &u->pDescriptorWrites[i];
      if (w->dstSet == wide_a && w->dstBinding == 0 && w->dstArrayElement == 0 && w->pBufferInfo[0].buffer == live_buf[0])
        saw_a0 = 1;
      if (w->dstSet == wide_b && w->dstBinding == 0 && w->dstArrayElement == 0 && w->pBufferInfo[0].buffer == live_buf[0])
        saw_b0_cyc = 1;
    }
  }
  assert(saw_a0 && saw_b0_cyc);

  VkCopyDescriptorSet uab = {.sType = VK_STRUCTURE_TYPE_COPY_DESCRIPTOR_SET, .srcSet = wide_a, .srcBinding = 1,
                             .srcArrayElement = 5, .dstSet = wide_b, .dstBinding = 1, .dstArrayElement = 5,
                             .descriptorCount = 1};
  VkCopyDescriptorSet uba = {.sType = VK_STRUCTURE_TYPE_COPY_DESCRIPTOR_SET, .srcSet = wide_b, .srcBinding = 1,
                             .srcArrayElement = 5, .dstSet = wide_a, .dstBinding = 1, .dstArrayElement = 5,
                             .descriptorCount = 1};
  for (uint32_t i = 0; i < 10000; i++) {
    CALL(vkUpdateDescriptorSets)(dev, 0, NULL, 1, (i & 1) ? &uba : &uab);
    assert(updates_count <= 1040);
  }
  updates_prune();
  assert(updates_count <= 4);

  assert(CALL(vkResetDescriptorPool)(dev, pool_b, 0) == VK_SUCCESS);
  assert(CALL(vkResetDescriptorPool)(dev, pool_a, 0) == VK_SUCCESS);
  kept(0, NULL);

  VkDescriptorSet u_set[3];
  VkDescriptorSetAllocateInfo u_alloc = {.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO,
                                         .descriptorPool = pool_a, .descriptorSetCount = 3, .pSetLayouts = layouts};
  assert(CALL(vkAllocateDescriptorSets)(dev, &u_alloc, u_set) == VK_SUCCESS);
  VkCopyDescriptorSet u_ac = {.sType = VK_STRUCTURE_TYPE_COPY_DESCRIPTOR_SET, .srcSet = u_set[0], .srcBinding = 1,
                              .dstSet = u_set[2], .dstBinding = 1, .descriptorCount = 1};
  VkCopyDescriptorSet u_ba = {.sType = VK_STRUCTURE_TYPE_COPY_DESCRIPTOR_SET, .srcSet = u_set[1], .srcBinding = 1,
                              .dstSet = u_set[0], .dstBinding = 1, .descriptorCount = 1};
  VkCopyDescriptorSet u_cb = {.sType = VK_STRUCTURE_TYPE_COPY_DESCRIPTOR_SET, .srcSet = u_set[2], .srcBinding = 1,
                              .dstSet = u_set[1], .dstBinding = 1, .descriptorCount = 1};
  for (uint32_t i = 0; i < 3001; i++) {
    CALL(vkUpdateDescriptorSets)(dev, 0, NULL, 1, &u_ac);
    CALL(vkUpdateDescriptorSets)(dev, 0, NULL, 1, &u_ba);
    CALL(vkUpdateDescriptorSets)(dev, 0, NULL, 1, &u_cb);
    assert(updates_count <= 1040);
  }
  kept(0, NULL);
  assert(CALL(vkFreeDescriptorSets)(dev, pool_a, 3, u_set) == VK_SUCCESS);

  VkDescriptorSetLayoutBinding iub_side_b[1] = {
      {.binding = 0, .descriptorType = VK_DESCRIPTOR_TYPE_INLINE_UNIFORM_BLOCK, .descriptorCount = 64},
  };
  VkDescriptorSetLayoutCreateInfo iub_side_ci = {.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO,
                                                 .bindingCount = 1, .pBindings = iub_side_b};
  VkDescriptorSetLayout iub_side_layout;
  assert(CALL(vkCreateDescriptorSetLayout)(dev, &iub_side_ci, NULL, &iub_side_layout) == VK_SUCCESS);
  VkDescriptorSetLayout iub_side_ls[2] = {iub_side_layout, iub_side_layout};
  VkDescriptorSet iub_side[2];
  VkDescriptorSetAllocateInfo iub_side_alloc = {.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO,
                                                .descriptorPool = pool_b, .descriptorSetCount = 2,
                                                .pSetLayouts = iub_side_ls};
  assert(CALL(vkAllocateDescriptorSets)(dev, &iub_side_alloc, iub_side) == VK_SUCCESS);
  VkCopyDescriptorSet iub_side_copy = {.sType = VK_STRUCTURE_TYPE_COPY_DESCRIPTOR_SET, .srcSet = iub_side[0],
                                       .srcBinding = 0, .dstSet = iub_side[1], .dstBinding = 0, .descriptorCount = 16};
  CALL(vkUpdateDescriptorSets)(dev, 0, NULL, 1, &iub_side_copy);

  assert(CALL(vkAllocateDescriptorSets)(dev, &walloc_a, &wide_a) == VK_SUCCESS);
  assert(CALL(vkAllocateDescriptorSets)(dev, &walloc_b, &wide_b) == VK_SUCCESS);
  VkDescriptorBufferInfo one_bi = {live_buf[2], 0, VK_WHOLE_SIZE};
  VkWriteDescriptorSet wa0 = {.sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, .dstSet = wide_a, .dstBinding = 0,
                              .dstArrayElement = 0, .descriptorCount = 1,
                              .descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, .pBufferInfo = &one_bi};
  VkCopyDescriptorSet cab0 = {.sType = VK_STRUCTURE_TYPE_COPY_DESCRIPTOR_SET, .srcSet = wide_a, .srcBinding = 0,
                              .dstSet = wide_b, .dstBinding = 0, .descriptorCount = 1};
  VkWriteDescriptorSet wb1 = {.sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, .dstSet = wide_b, .dstBinding = 1,
                              .dstArrayElement = 0, .descriptorCount = 300,
                              .descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, .pBufferInfo = wide_bi};
  CALL(vkUpdateDescriptorSets)(dev, 1, &wa0, 0, NULL);
  CALL(vkUpdateDescriptorSets)(dev, 0, NULL, 1, &cab0);
  CALL(vkUpdateDescriptorSets)(dev, 1, &wb1, 0, NULL);
  assert(CALL(vkFreeDescriptorSets)(dev, pool_a, 1, &wide_a) == VK_SUCCESS);
  assert(!recs_incomplete);
  uint32_t saw_b0 = 0, saw_b1 = 0;
  for (struct shim_rec *r = updates_head; r; r = r->cb_next) {
    const struct rec_vkUpdateDescriptorSets *u = (const struct rec_vkUpdateDescriptorSets *)r;
    for (uint32_t i = 0; i < u->descriptorWriteCount; i++) {
      const VkWriteDescriptorSet *w = &u->pDescriptorWrites[i];
      if (w->dstSet != wide_b) continue;
      if (w->dstBinding == 0 && w->descriptorCount == 1 && w->pBufferInfo[0].buffer == live_buf[2]) saw_b0 = 1;
      if (w->dstBinding == 1 && w->descriptorCount == 300) saw_b1 = 1;
    }
  }
  assert(saw_b0 && saw_b1);

  assert(CALL(vkAllocateDescriptorSets)(dev, &walloc_a, &wide_a) == VK_SUCCESS);
  wide_w.dstSet = wide_a;
  CALL(vkUpdateDescriptorSets)(dev, 1, &wide_w, 0, NULL);
  VkCopyDescriptorSet wide_copy = {.sType = VK_STRUCTURE_TYPE_COPY_DESCRIPTOR_SET, .srcSet = wide_a, .srcBinding = 0,
                                   .dstSet = wide_b, .dstBinding = 0, .descriptorCount = 300};
  CALL(vkUpdateDescriptorSets)(dev, 0, NULL, 1, &wide_copy);
  fail_chunk = 8192;
  assert(CALL(vkFreeDescriptorSets)(dev, pool_a, 1, &wide_a) == VK_SUCCESS);
  assert(!fail_chunk && recs_incomplete);
  recs_incomplete = 0;

  assert(CALL(vkFreeDescriptorSets)(dev, pool_b, 2, iub_side) == VK_SUCCESS);
  assert(CALL(vkResetDescriptorPool)(dev, pool_a, 0) == VK_SUCCESS);
  assert(CALL(vkResetDescriptorPool)(dev, pool_b, 0) == VK_SUCCESS);
  kept(0, NULL);

  // Unknown dst layout keeps copies so Pass 2 exercises backward-shift deletion.
  VkDescriptorSetLayoutBinding big_bindings[1] = {
      {.binding = 0, .descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, .descriptorCount = 256},
  };
  VkDescriptorSetLayoutCreateInfo big_ci = {.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO,
                                            .bindingCount = 1, .pBindings = big_bindings};
  VkDescriptorSetLayout big_layout;
  assert(CALL(vkCreateDescriptorSetLayout)(dev, &big_ci, NULL, &big_layout) == VK_SUCCESS);
  VkDescriptorSetLayout b_layouts[2] = {big_layout, (VkDescriptorSetLayout)7};
  VkDescriptorSet bset[2];
  VkDescriptorSetAllocateInfo balloc = {.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO,
                                        .descriptorPool = pool_a, .descriptorSetCount = 2, .pSetLayouts = b_layouts};
  assert(CALL(vkAllocateDescriptorSets)(dev, &balloc, bset) == VK_SUCCESS);
  for (uint32_t e = 0; e < 200; e++) write_buffers(bset[0], 0, e, 1, 40000 + e);
  for (uint32_t e = 0; e < 200; e += 2) {
    VkCopyDescriptorSet c = {.sType = VK_STRUCTURE_TYPE_COPY_DESCRIPTOR_SET, .srcSet = bset[0], .srcBinding = 0,
                             .srcArrayElement = e, .dstSet = bset[1], .dstBinding = 0, .dstArrayElement = e,
                             .descriptorCount = 1};
    CALL(vkUpdateDescriptorSets)(dev, 0, NULL, 1, &c);
  }
  for (uint32_t e = 0; e < 200; e++) write_buffers(bset[0], 0, e, 1, 50000 + e);
  updates_prune();
  uint32_t old_kept = 0, new_kept = 0, copies_kept = 0;
  for (struct shim_rec *r = updates_head; r; r = r->cb_next) {
    const struct rec_vkUpdateDescriptorSets *u = (const struct rec_vkUpdateDescriptorSets *)r;
    if (u->descriptorCopyCount) {
      copies_kept++;
    } else {
      uint64_t b = (uint64_t)(uintptr_t)u->pDescriptorWrites[0].pBufferInfo[0].buffer;
      if (b >= 40000 && b < 40200) {
        assert(((b - 40000) & 1) == 0);
        old_kept++;
      } else if (b >= 50000 && b < 50200) {
        new_kept++;
      }
    }
  }
  assert(old_kept == 100 && new_kept == 200 && copies_kept == 100);

  assert(CALL(vkResetDescriptorPool)(dev, pool_a, 0) == VK_SUCCESS);
  kept(0, NULL);

  // Inline uniform block byte-range overwrite pruning and mixed-layout origin preservation.
  VkDescriptorSetLayoutBinding mix_bindings[2] = {
      {.binding = 0, .descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, .descriptorCount = 4},
      {.binding = 1, .descriptorType = VK_DESCRIPTOR_TYPE_INLINE_UNIFORM_BLOCK, .descriptorCount = 64},
  };
  VkDescriptorSetLayoutCreateInfo mix_ci = {.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO,
                                            .bindingCount = 2, .pBindings = mix_bindings};
  VkDescriptorSetLayout mix_layout;
  assert(CALL(vkCreateDescriptorSetLayout)(dev, &mix_ci, NULL, &mix_layout) == VK_SUCCESS);
  VkDescriptorSetLayout m_layouts[3] = {mix_layout, mix_layout, mix_layout};
  VkDescriptorSet mset[3];
  VkDescriptorSetAllocateInfo malloc_sets = {.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO,
                                             .descriptorPool = pool_a, .descriptorSetCount = 3, .pSetLayouts = m_layouts};
  assert(CALL(vkAllocateDescriptorSets)(dev, &malloc_sets, mset) == VK_SUCCESS);
  VkDescriptorBufferInfo mix_bi = {live_buf[0], 0, VK_WHOLE_SIZE};
  VkWriteDescriptorSet mix_w = {.sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, .dstSet = mset[1], .dstBinding = 0,
                                .dstArrayElement = 0, .descriptorCount = 1,
                                .descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, .pBufferInfo = &mix_bi};
  VkCopyDescriptorSet mix_iub = {.sType = VK_STRUCTURE_TYPE_COPY_DESCRIPTOR_SET, .srcSet = mset[0], .srcBinding = 1,
                                 .dstSet = mset[1], .dstBinding = 1, .descriptorCount = 16};
  VkCopyDescriptorSet mix_sb = {.sType = VK_STRUCTURE_TYPE_COPY_DESCRIPTOR_SET, .srcSet = mset[1], .srcBinding = 0,
                                .dstSet = mset[2], .dstBinding = 0, .descriptorCount = 1};
  CALL(vkUpdateDescriptorSets)(dev, 1, &mix_w, 0, NULL);
  CALL(vkUpdateDescriptorSets)(dev, 0, NULL, 1, &mix_iub);
  CALL(vkUpdateDescriptorSets)(dev, 0, NULL, 1, &mix_sb);
  updates_prune();
  sim_reset(mset, 3, (uint32_t[]){4, 16}, 2);
  replay_all_updates_into_sim();
  assert(sim_val[1][0][0] == (uintptr_t)live_buf[0]);
  assert(sim_val[2][0][0] == (uintptr_t)live_buf[0]);

  uint32_t iub_bytes[4] = {1, 2, 3, 4};
  VkWriteDescriptorSetInlineUniformBlock iub_p0 = {.sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET_INLINE_UNIFORM_BLOCK,
                                                   .dataSize = 8, .pData = iub_bytes};
  VkWriteDescriptorSetInlineUniformBlock iub_p1 = {.sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET_INLINE_UNIFORM_BLOCK,
                                                   .dataSize = 8, .pData = iub_bytes + 2};
  VkWriteDescriptorSet iub_w0 = {.sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, .pNext = &iub_p0, .dstSet = mset[1],
                                 .dstBinding = 1, .dstArrayElement = 0, .descriptorCount = 8,
                                 .descriptorType = VK_DESCRIPTOR_TYPE_INLINE_UNIFORM_BLOCK};
  VkWriteDescriptorSet iub_w1 = {.sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, .pNext = &iub_p1, .dstSet = mset[1],
                                 .dstBinding = 1, .dstArrayElement = 8, .descriptorCount = 8,
                                 .descriptorType = VK_DESCRIPTOR_TYPE_INLINE_UNIFORM_BLOCK};
  // Partial overwrite keeps mix_iub; completing the overwrite drops it so freeing mset[0] does not set recs_incomplete.
  CALL(vkUpdateDescriptorSets)(dev, 1, &iub_w0, 0, NULL);
  updates_prune();
  uint32_t iub_copies = 0;
  for (struct shim_rec *r = updates_head; r; r = r->cb_next)
    if (((const struct rec_vkUpdateDescriptorSets *)r)->descriptorCopyCount) iub_copies++;
  assert(iub_copies == 1);
  CALL(vkUpdateDescriptorSets)(dev, 1, &iub_w1, 0, NULL);
  assert(CALL(vkFreeDescriptorSets)(dev, pool_a, 1, &mset[0]) == VK_SUCCESS);
  assert(!recs_incomplete);
  for (struct shim_rec *r = updates_head; r; r = r->cb_next)
    assert(((const struct rec_vkUpdateDescriptorSets *)r)->descriptorCopyCount == 0);
  assert(CALL(vkResetDescriptorPool)(dev, pool_a, 0) == VK_SUCCESS);
  kept(0, NULL);

  // Same-call inline copy chain A -> B, B -> C followed by overwriting B still depends on A.
  assert(CALL(vkAllocateDescriptorSets)(dev, &malloc_sets, mset) == VK_SUCCESS);
  VkWriteDescriptorSetInlineUniformBlock iub_full_p = {
      .sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET_INLINE_UNIFORM_BLOCK, .dataSize = 16, .pData = iub_bytes};
  VkWriteDescriptorSet iub_wa = {.sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, .pNext = &iub_full_p,
                                 .dstSet = mset[0], .dstBinding = 1, .dstArrayElement = 0, .descriptorCount = 16,
                                 .descriptorType = VK_DESCRIPTOR_TYPE_INLINE_UNIFORM_BLOCK};
  VkWriteDescriptorSet iub_wb = {.sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, .pNext = &iub_full_p,
                                 .dstSet = mset[1], .dstBinding = 1, .dstArrayElement = 0, .descriptorCount = 16,
                                 .descriptorType = VK_DESCRIPTOR_TYPE_INLINE_UNIFORM_BLOCK};
  VkCopyDescriptorSet iub_chain[2] = {
      {.sType = VK_STRUCTURE_TYPE_COPY_DESCRIPTOR_SET, .srcSet = mset[0], .srcBinding = 1,
       .dstSet = mset[1], .dstBinding = 1, .descriptorCount = 16},
      {.sType = VK_STRUCTURE_TYPE_COPY_DESCRIPTOR_SET, .srcSet = mset[1], .srcBinding = 1,
       .dstSet = mset[2], .dstBinding = 1, .descriptorCount = 16},
  };
  CALL(vkUpdateDescriptorSets)(dev, 1, &iub_wa, 0, NULL);
  CALL(vkUpdateDescriptorSets)(dev, 0, NULL, 2, iub_chain);
  CALL(vkUpdateDescriptorSets)(dev, 1, &iub_wb, 0, NULL);
  assert(CALL(vkFreeDescriptorSets)(dev, pool_a, 1, &mset[0]) == VK_SUCCESS);
  assert(recs_incomplete);
  recs_incomplete = 0;
  assert(CALL(vkResetDescriptorPool)(dev, pool_a, 0) == VK_SUCCESS);
  kept(0, NULL);

  VkDescriptorSetLayoutBinding fuzz_bindings[2] = {
      {.binding = 0, .descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, .descriptorCount = 4},
      {.binding = 1, .descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, .descriptorCount = 4},
  };
  VkDescriptorSetLayoutCreateInfo fuzz_ci = {.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO,
                                             .bindingCount = 2, .pBindings = fuzz_bindings};
  VkDescriptorSetLayout fuzz_layout;
  assert(CALL(vkCreateDescriptorSetLayout)(dev, &fuzz_ci, NULL, &fuzz_layout) == VK_SUCCESS);
  VkDescriptorSetLayout f_layouts[4] = {fuzz_layout, fuzz_layout, fuzz_layout, fuzz_layout};
  VkDescriptorSet fset[4];
  VkDescriptorSetAllocateInfo falloc = {.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO,
                                        .descriptorPool = pool_a, .descriptorSetCount = 4, .pSetLayouts = f_layouts};
  assert(CALL(vkAllocateDescriptorSets)(dev, &falloc, fset) == VK_SUCCESS);

  VkBuffer fuzz_bufs[16];
  for (uint32_t i = 0; i < 16; i++) fuzz_bufs[i] = make_live_buffer(dev);

  uint64_t truth[4][8] = {{0}};
  uint64_t rng = 0x123456789ABCDEF0ull;
  for (uint32_t step = 0; step < 3000; step++) {
    rng = rng * 6364136223846793005ull + 1442695040888963407ull;
    uint32_t kind = (uint32_t)((rng >> 56) % 6);
    if (kind < 2) {
      uint32_t s = (uint32_t)((rng >> 8) & 3);
      uint32_t flat = (uint32_t)((rng >> 12) & 7);
      uint32_t cnt = 1 + (uint32_t)((rng >> 16) % (8 - flat));
      if (cnt > 4) cnt = 4;
      VkDescriptorBufferInfo bi[4];
      for (uint32_t j = 0; j < cnt; j++) {
        VkBuffer b = fuzz_bufs[(step + j) & 15];
        bi[j] = (VkDescriptorBufferInfo){b, 0, VK_WHOLE_SIZE};
        truth[s][flat + j] = (uint64_t)(uintptr_t)b;
      }
      VkWriteDescriptorSet fw = {.sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, .dstSet = fset[s],
                                 .dstBinding = flat / 4, .dstArrayElement = flat % 4, .descriptorCount = cnt,
                                 .descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, .pBufferInfo = bi};
      CALL(vkUpdateDescriptorSets)(dev, 1, &fw, 0, NULL);
    } else if (kind < 4) {
      uint32_t ss = (uint32_t)((rng >> 8) & 3), ds = (uint32_t)((rng >> 10) & 3);
      uint32_t sf = (uint32_t)((rng >> 12) & 7), df = (uint32_t)((rng >> 16) & 7);
      uint32_t maxc = (8 - sf < 8 - df) ? (8 - sf) : (8 - df);
      uint32_t cnt = 1 + (uint32_t)((rng >> 20) % maxc);
      if (cnt > 4) cnt = 4;
      if (ss == ds && sf < df + cnt && df < sf + cnt) continue;
      VkCopyDescriptorSet c = {.sType = VK_STRUCTURE_TYPE_COPY_DESCRIPTOR_SET, .srcSet = fset[ss],
                               .srcBinding = sf / 4, .srcArrayElement = sf % 4, .dstSet = fset[ds],
                               .dstBinding = df / 4, .dstArrayElement = df % 4, .descriptorCount = cnt};
      CALL(vkUpdateDescriptorSets)(dev, 0, NULL, 1, &c);
      uint64_t tmp[4];
      for (uint32_t j = 0; j < cnt; j++) tmp[j] = truth[ss][sf + j];
      for (uint32_t j = 0; j < cnt; j++) truth[ds][df + j] = tmp[j];
    } else if (kind == 4) {
      uint32_t ws = (uint32_t)((rng >> 8) & 3), wf = (uint32_t)((rng >> 12) & 7);
      uint32_t ds = (uint32_t)((rng >> 16) & 3), df = (uint32_t)((rng >> 20) & 7);
      VkBuffer b = fuzz_bufs[step & 15];
      VkDescriptorBufferInfo fbi = {b, 0, VK_WHOLE_SIZE};
      VkWriteDescriptorSet fw = {.sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, .dstSet = fset[ws],
                                 .dstBinding = wf / 4, .dstArrayElement = wf % 4, .descriptorCount = 1,
                                 .descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, .pBufferInfo = &fbi};
      VkCopyDescriptorSet fc = {.sType = VK_STRUCTURE_TYPE_COPY_DESCRIPTOR_SET, .srcSet = fset[ws],
                                .srcBinding = wf / 4, .srcArrayElement = wf % 4, .dstSet = fset[ds],
                                .dstBinding = df / 4, .dstArrayElement = df % 4, .descriptorCount = 1};
      CALL(vkUpdateDescriptorSets)(dev, 1, &fw, 1, &fc);
      truth[ws][wf] = (uint64_t)(uintptr_t)b;
      truth[ds][df] = truth[ws][wf];
    } else if ((step % 40) == 0) {
      uint32_t s = (uint32_t)((rng >> 8) & 3);
      uint64_t old_h = (uint64_t)(uintptr_t)fset[s];
      assert(CALL(vkFreeDescriptorSets)(dev, pool_a, 1, &fset[s]) == VK_SUCCESS);
      if ((rng >> 24) & 1) forced_set = old_h;
      VkDescriptorSetAllocateInfo re = {.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO,
                                        .descriptorPool = pool_a, .descriptorSetCount = 1, .pSetLayouts = &fuzz_layout};
      assert(CALL(vkAllocateDescriptorSets)(dev, &re, &fset[s]) == VK_SUCCESS);
      memset(truth[s], 0, sizeof(truth[s]));
    }
    if ((step % 137) == 0) updates_prune();
  }
  updates_prune();
  assert(updates_count <= 4 * 8);

  sim_reset(fset, 4, (uint32_t[]){4, 4}, 2);
  replay_all_updates_into_sim();
  for (uint32_t s = 0; s < 4; s++)
    for (uint32_t flat = 0; flat < 8; flat++)
      assert(sim_val[s][flat / 4][flat % 4] == truth[s][flat]);

  assert(CALL(vkResetDescriptorPool)(dev, pool_a, 0) == VK_SUCCESS);
  kept(0, NULL);
  for (uint32_t i = 0; i < 16; i++) CALL(vkDestroyBuffer)(dev, fuzz_bufs[i], NULL);
  for (int i = 0; i < 4; i++) CALL(vkDestroyBuffer)(dev, live_buf[i], NULL);
}

#define KEPT_SETS 4
#define KEPT_BLOCK 8
struct kept_slot {
  VkSampler sampler;
  VkImageView view;
  uint8_t bytes[KEPT_BLOCK];
};
static VkDescriptorSet kept_sets[KEPT_SETS];
static VkSampler kept_immutable[KEPT_SETS];
static struct kept_slot kept_table[KEPT_SETS][2];

static int kept_index(VkDescriptorSet set) {
  for (int i = 0; i < KEPT_SETS; i++)
    if (kept_sets[i] == set) return i;
  assert(0);
  return -1;
}

static void kept_apply(VkDevice dev, uint32_t nw, const VkWriteDescriptorSet *ws, uint32_t nc,
                       const VkCopyDescriptorSet *cs) {
  for (uint32_t i = 0; i < nw; i++) {
    int s = kept_index(ws[i].dstSet);
    struct kept_slot *slot = &kept_table[s][ws[i].dstBinding];
    if (ws[i].descriptorType == VK_DESCRIPTOR_TYPE_INLINE_UNIFORM_BLOCK) {
      const VkWriteDescriptorSetInlineUniformBlock *block = ws[i].pNext;
      for (uint32_t j = 0; j < ws[i].descriptorCount; j++) {
        uint32_t at = ws[i].dstArrayElement + j;
        slot[at / KEPT_BLOCK].bytes[at % KEPT_BLOCK] = ((const uint8_t *)block->pData)[j];
      }
    } else {
      slot->view = ws[i].pImageInfo->imageView;
      slot->sampler = kept_immutable[s] ? kept_immutable[s] : ws[i].pImageInfo->sampler;
    }
  }
  for (uint32_t i = 0; i < nc; i++) {
    int from = kept_index(cs[i].srcSet), to = kept_index(cs[i].dstSet);
    if (cs[i].descriptorCount == 1) {
      kept_table[to][cs[i].dstBinding] = kept_table[from][cs[i].srcBinding];
      if (kept_immutable[to]) kept_table[to][cs[i].dstBinding].sampler = kept_immutable[to];
      continue;
    }
    for (uint32_t j = 0; j < cs[i].descriptorCount; j++) {
      uint32_t src = cs[i].srcArrayElement + j, dst = cs[i].dstArrayElement + j;
      kept_table[to][cs[i].dstBinding + dst / KEPT_BLOCK].bytes[dst % KEPT_BLOCK] =
          kept_table[from][cs[i].srcBinding + src / KEPT_BLOCK].bytes[src % KEPT_BLOCK];
    }
  }
}

static void kept_replay(void) {
  updates_prune();
  memset(kept_table, 0, sizeof(kept_table));
  for (int i = 0; i < KEPT_SETS; i++) kept_table[i][0].sampler = kept_table[i][1].sampler = kept_immutable[i];
  down.vkUpdateDescriptorSets = kept_apply;
  for (struct shim_rec *r = updates_head; r; r = r->cb_next) assert(replay_update(r) == 0);
  down.vkUpdateDescriptorSets = write_sets;
}

static VkDescriptorPool kept_begin(VkDevice dev, VkDescriptorType type, uint32_t count, const VkSampler *immutable) {
  VkDescriptorPoolSize size = {type, 1024};
  VkDescriptorPoolCreateInfo pci = {.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO,
                                    .flags = VK_DESCRIPTOR_POOL_CREATE_FREE_DESCRIPTOR_SET_BIT,
                                    .maxSets = KEPT_SETS, .poolSizeCount = 1, .pPoolSizes = &size};
  VkDescriptorPool pool;
  assert(CALL(vkCreateDescriptorPool)(dev, &pci, NULL, &pool) == VK_SUCCESS);
  for (int i = 0; i < KEPT_SETS; i++) {
    int fixed = immutable && i == 1;
    VkDescriptorSetLayoutBinding bindings[2] = {
        {.binding = 0, .descriptorType = type, .descriptorCount = count, .pImmutableSamplers = fixed ? immutable : NULL},
        {.binding = 1, .descriptorType = type, .descriptorCount = count, .pImmutableSamplers = fixed ? immutable : NULL},
    };
    VkDescriptorSetLayoutCreateInfo lci = {.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO,
                                           .bindingCount = 2, .pBindings = bindings};
    VkDescriptorSetLayout layout;
    assert(CALL(vkCreateDescriptorSetLayout)(dev, &lci, NULL, &layout) == VK_SUCCESS);
    VkDescriptorSetAllocateInfo info = {.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO,
                                        .descriptorPool = pool, .descriptorSetCount = 1, .pSetLayouts = &layout};
    assert(CALL(vkAllocateDescriptorSets)(dev, &info, &kept_sets[i]) == VK_SUCCESS);
    kept_immutable[i] = fixed ? *immutable : VK_NULL_HANDLE;
  }
  recs_incomplete = 0;
  return pool;
}

static void kept_end(VkDevice dev, VkDescriptorPool pool) {
  CALL(vkResetDescriptorPool)(dev, pool, 0);
  updates_prune();
  assert(updates_count == 0);
  recs_incomplete = 0;
}

static VkCopyDescriptorSet kept_copy(int from, uint32_t src, int to, uint32_t dst, uint32_t count) {
  return (VkCopyDescriptorSet){.sType = VK_STRUCTURE_TYPE_COPY_DESCRIPTOR_SET, .srcSet = kept_sets[from],
                               .srcBinding = src, .dstSet = kept_sets[to], .dstBinding = dst,
                               .descriptorCount = count};
}

static void kept_image(VkDevice dev, int set, VkSampler sampler, VkImageView view) {
  VkDescriptorImageInfo info = {sampler, view, VK_IMAGE_LAYOUT_GENERAL};
  VkWriteDescriptorSet w = {.sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, .dstSet = kept_sets[set],
                            .descriptorCount = 1, .descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
                            .pImageInfo = &info};
  CALL(vkUpdateDescriptorSets)(dev, 1, &w, 0, NULL);
}

static void kept_block(VkDevice dev, uint32_t binding, uint8_t value, uint32_t count) {
  uint8_t data[2 * KEPT_BLOCK];
  memset(data, value, sizeof(data));
  VkWriteDescriptorSetInlineUniformBlock block = {
      .sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET_INLINE_UNIFORM_BLOCK, .dataSize = count, .pData = data};
  VkWriteDescriptorSet w = {.sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, .pNext = &block, .dstSet = kept_sets[0],
                            .dstBinding = binding, .descriptorCount = count,
                            .descriptorType = VK_DESCRIPTOR_TYPE_INLINE_UNIFORM_BLOCK};
  CALL(vkUpdateDescriptorSets)(dev, 1, &w, 0, NULL);
}

static VkResult create_sampler(VkDevice dev, const VkSamplerCreateInfo *info, const VkAllocationCallbacks *alloc,
                               VkSampler *out) {
  static uintptr_t next_sampler = 0x5a00;
  *out = (VkSampler)next_sampler++;
  return VK_SUCCESS;
}

static void copies_from_immutable_samplers(void) {
  VkDevice dev = (VkDevice)4;
  VkSamplerCreateInfo sci = {.sType = VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO};
  VkSampler fixed, plain;
  down.vkCreateSampler = create_sampler;
  assert(CALL(vkCreateSampler)(dev, &sci, NULL, &fixed) == VK_SUCCESS);
  assert(CALL(vkCreateSampler)(dev, &sci, NULL, &plain) == VK_SUCCESS);
  VkImageView view[3];
  for (int i = 0; i < 3; i++) view[i] = make_live_image_view(dev);

  VkDescriptorPool pool = kept_begin(dev, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, 1, &fixed);
  VkCopyDescriptorSet out = kept_copy(1, 0, 2, 0, 1);
  kept_image(dev, 1, VK_NULL_HANDLE, view[0]);
  CALL(vkUpdateDescriptorSets)(dev, 0, NULL, 1, &out);
  kept_image(dev, 1, VK_NULL_HANDLE, view[1]);
  kept_replay();
  assert(kept_table[2][0].sampler == fixed && kept_table[2][0].view == view[0]);
  assert(kept_table[1][0].sampler == fixed && kept_table[1][0].view == view[1]);

  VkCopyDescriptorSet in = kept_copy(0, 0, 1, 0, 1);
  kept_image(dev, 0, plain, view[2]);
  CALL(vkUpdateDescriptorSets)(dev, 0, NULL, 1, &in);
  CALL(vkUpdateDescriptorSets)(dev, 0, NULL, 1, &out);
  CALL(vkFreeDescriptorSets)(dev, pool, 1, &kept_sets[0]);
  kept_replay();
  assert(kept_table[1][0].sampler == fixed && kept_table[1][0].view == view[2]);
  assert(kept_table[2][0].sampler == fixed && kept_table[2][0].view == view[2]);
  assert(!recs_incomplete);
  CALL(vkFreeDescriptorSets)(dev, pool, 1, &kept_sets[1]);
  assert(recs_incomplete);
  kept_end(dev, pool);

  pool = kept_begin(dev, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, 1, &fixed);
  VkCopyDescriptorSet first = kept_copy(3, 0, 1, 0, 1);
  VkCopyDescriptorSet chain[3] = {kept_copy(1, 0, 2, 0, 1), kept_copy(0, 0, 1, 0, 1), kept_copy(1, 0, 2, 1, 1)};
  kept_image(dev, 0, plain, view[0]);
  kept_image(dev, 3, plain, view[1]);
  CALL(vkUpdateDescriptorSets)(dev, 0, NULL, 1, &first);
  CALL(vkUpdateDescriptorSets)(dev, 0, NULL, 3, chain);
  kept_replay();
  assert(kept_table[2][0].sampler == fixed && kept_table[2][0].view == view[1]);
  assert(kept_table[2][1].sampler == fixed && kept_table[2][1].view == view[0]);
  CALL(vkFreeDescriptorSets)(dev, pool, 1, &kept_sets[3]);
  kept_replay();
  assert(kept_table[2][0].view == view[1] && kept_table[2][1].view == view[0] && !recs_incomplete);
  CALL(vkFreeDescriptorSets)(dev, pool, 1, &kept_sets[0]);
  assert(recs_incomplete);
  kept_end(dev, pool);

  pool = kept_begin(dev, VK_DESCRIPTOR_TYPE_SAMPLER, 1, &fixed);
  for (int i = 0; i < 5000; i++) {
    CALL(vkUpdateDescriptorSets)(dev, 0, NULL, 1, &(VkCopyDescriptorSet){
        .sType = VK_STRUCTURE_TYPE_COPY_DESCRIPTOR_SET, .srcSet = kept_sets[1], .dstSet = kept_sets[2],
        .descriptorCount = 1});
    assert(updates_count <= 1032);
  }
  kept_replay();
  assert(updates_count == 1 && kept_table[2][0].sampler == fixed);
  kept_end(dev, pool);
}

static void inline_copies_across_bindings(void) {
  VkDevice dev = (VkDevice)4;
  VkDescriptorPool pool = kept_begin(dev, VK_DESCRIPTOR_TYPE_INLINE_UNIFORM_BLOCK, KEPT_BLOCK, NULL);
  VkCopyDescriptorSet both = kept_copy(0, 0, 1, 0, 2 * KEPT_BLOCK), second = kept_copy(0, 1, 2, 1, KEPT_BLOCK);
  kept_block(dev, 0, 0x11, KEPT_BLOCK);
  kept_block(dev, 1, 0x22, KEPT_BLOCK);
  CALL(vkUpdateDescriptorSets)(dev, 0, NULL, 1, &both);
  kept_block(dev, 1, 0x33, KEPT_BLOCK);
  kept_replay();
  assert(kept_table[1][0].bytes[0] == 0x11 && kept_table[1][1].bytes[0] == 0x22 && kept_table[0][1].bytes[0] == 0x33);

  kept_block(dev, 0, 0x44, 2 * KEPT_BLOCK);
  CALL(vkUpdateDescriptorSets)(dev, 0, NULL, 1, &second);
  kept_block(dev, 0, 0x55, 2 * KEPT_BLOCK);
  kept_replay();
  assert(kept_table[2][1].bytes[KEPT_BLOCK - 1] == 0x44 && kept_table[0][1].bytes[0] == 0x55);
  assert(kept_table[1][0].bytes[0] == 0x11 && kept_table[1][1].bytes[0] == 0x22);
  kept_end(dev, pool);

  pool = kept_begin(dev, VK_DESCRIPTOR_TYPE_INLINE_UNIFORM_BLOCK, KEPT_BLOCK, NULL);
  for (int i = 0; i < 5000; i++) kept_block(dev, 0, (uint8_t)i, KEPT_BLOCK);
  kept_replay();
  assert(updates_count == 1 && kept_table[0][0].bytes[0] == (uint8_t)4999);
  kept_end(dev, pool);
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
  if (mock_result) return mock_result;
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

static void memory_total(void) {
  uint64_t before = ddsnap_vk_control.memory;
  uint64_t handles[] = {0x7001, 0x7002};
  VkImportMemoryHostPointerInfoEXT host = {.sType = VK_STRUCTURE_TYPE_IMPORT_MEMORY_HOST_POINTER_INFO_EXT};
  VkMemoryAllocateInfo own = {.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, .allocationSize = 3u << 20};
  VkMemoryAllocateInfo imported = {.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, .pNext = &host, .allocationSize = 5u << 20};
  const VkMemoryAllocateInfo *infos[] = {&own, &imported};
  for (int i = 0; i < 2; i++) {
    struct rec_vkAllocateMemory *r = shim_rec_new(SHIM_vkAllocateMemory, sizeof(*r), 1);
    r->pAllocateInfo = infos[i];
    shim_create_begin((struct shim_rec *)r);
    shim_created((struct shim_rec *)r, VK_SUCCESS, &handles[i], sizeof(handles[i]), 1);
  }
  assert(ddsnap_vk_control.memory == before + (3u << 20));
  shim_destroyed(1, handles, sizeof(handles[0]), 2);
  assert(ddsnap_vk_control.memory == before);
}

#define BUFFERS 5

static struct {
  uint64_t address;
  uint64_t size;
} buffers[BUFFERS];
static int rebuilding, buffers_made, plain_buffers, replay_supported, refuse_replay_device, devices_made;
static uintptr_t device_words[4];

static void address_features(VkPhysicalDevice pd, VkPhysicalDeviceFeatures2 *out) {
  VkPhysicalDeviceBufferDeviceAddressFeatures *f = out->pNext;
  assert(f->sType == VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_BUFFER_DEVICE_ADDRESS_FEATURES);
  f->bufferDeviceAddress = VK_TRUE;
  f->bufferDeviceAddressCaptureReplay = replay_supported;
}

static void memory_types(VkPhysicalDevice pd, VkPhysicalDeviceMemoryProperties *out) {
  *out = (VkPhysicalDeviceMemoryProperties){.memoryTypeCount = 3, .memoryHeapCount = 1};
  out->memoryTypes[0].propertyFlags = VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT;
  out->memoryTypes[1].propertyFlags = VK_MEMORY_PROPERTY_LAZILY_ALLOCATED_BIT;
  out->memoryTypes[2].propertyFlags = VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT;
}

static int device_replays(const void *chain) {
  const VkPhysicalDeviceVulkan12Features *all = chain_find(chain, VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_2_FEATURES);
  return all && all->bufferDeviceAddressCaptureReplay;
}

static VkResult create_device(VkPhysicalDevice pd, const VkDeviceCreateInfo *info, const VkAllocationCallbacks *a, VkDevice *out) {
  if (refuse_replay_device && device_replays(info->pNext)) return VK_ERROR_FEATURE_NOT_PRESENT;
  *out = (VkDevice)&device_words[devices_made];
  return VK_SUCCESS;
}

static void destroy_device(VkDevice dev, const VkAllocationCallbacks *a) {}
static void destroy_instance(VkInstance instance, const VkAllocationCallbacks *a) {}

static VkResult allocate_buffer(VkDevice dev, const VkMemoryAllocateInfo *info, const VkAllocationCallbacks *a, VkDeviceMemory *out) {
  const VkMemoryAllocateFlagsInfo *flags = chain_find(info->pNext, VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_FLAGS_INFO);
  const VkMemoryOpaqueCaptureAddressAllocateInfo *at =
      chain_find(info->pNext, VK_STRUCTURE_TYPE_MEMORY_OPAQUE_CAPTURE_ADDRESS_ALLOCATE_INFO);
  if (!flags || !(flags->flags & VK_MEMORY_ALLOCATE_DEVICE_ADDRESS_CAPTURE_REPLAY_BIT)) plain_buffers++;
  void *want = at ? (void *)(uintptr_t)at->opaqueCaptureAddress : NULL;
  assert(!want == !rebuilding);
  void *got = mmap(want, info->allocationSize, PROT_READ | PROT_WRITE,
                   MAP_SHARED | MAP_ANONYMOUS | (want ? MAP_FIXED_NOREPLACE : 0), -1, 0);
  if (got == MAP_FAILED) return VK_ERROR_INVALID_OPAQUE_CAPTURE_ADDRESS;
  buffers[buffers_made].address = (uintptr_t)got;
  buffers[buffers_made].size = info->allocationSize;
  *out = (VkDeviceMemory)(uintptr_t)(0x500 + buffers_made++);
  return VK_SUCCESS;
}

static void *buffer_at(VkDeviceMemory mem) { return (void *)(uintptr_t)buffers[(uintptr_t)mem - 0x500].address; }

static void free_buffer(VkDevice dev, VkDeviceMemory mem, const VkAllocationCallbacks *a) {
  assert(!munmap(buffer_at(mem), buffers[(uintptr_t)mem - 0x500].size));
}

static char *taken_place;

static void free_buffer_to_another(VkDevice dev, VkDeviceMemory mem, const VkAllocationCallbacks *a) {
  free_buffer(dev, mem, a);
  taken_place = mmap(buffer_at(mem), 4096, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED_NOREPLACE, -1, 0);
  assert(taken_place == buffer_at(mem));
  *taken_place = 5;
}

static VkResult map_buffer(VkDevice dev, VkDeviceMemory mem, VkDeviceSize offset, VkDeviceSize size, VkMemoryMapFlags flags, void **out) {
  *out = (char *)buffer_at(mem) + offset;
  return VK_SUCCESS;
}

static void unmap_buffer(VkDevice dev, VkDeviceMemory mem) {}

static uint64_t buffer_address(VkDevice dev, const VkDeviceMemoryOpaqueCaptureAddressInfo *info) {
  return (uintptr_t)buffer_at(info->memory);
}

static VkDevice make_device(int wants_addresses, int places) {
  VkBaseInStructure loader = {.sType = VK_STRUCTURE_TYPE_LOADER_DEVICE_CREATE_INFO};
  VkPhysicalDeviceVulkan12Features features = {.sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_2_FEATURES,
                                               .pNext = &loader, .bufferDeviceAddress = wants_addresses};
  const char *ext = "VK_EXT_map_memory_placed";
  VkDeviceCreateInfo info = {.sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO, .pNext = &features,
                             .enabledExtensionCount = places ? 1 : 0, .ppEnabledExtensionNames = &ext};
  VkDevice dev;
  assert(CALL(vkCreateDevice)((VkPhysicalDevice)&device_words[3], &info, NULL, &dev) == VK_SUCCESS);
  assert(!features.bufferDeviceAddressCaptureReplay);
  return dev;
}

static VkDeviceMemory make_buffer(VkDevice dev, uint32_t type, uint64_t size, const void *chain) {
  VkMemoryAllocateInfo info = {.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, .pNext = chain, .allocationSize = size,
                               .memoryTypeIndex = type};
  VkDeviceMemory mem;
  assert(CALL(vkAllocateMemory)(dev, &info, NULL, &mem) == VK_SUCCESS);
  return mem;
}

static void address_driver(void) {
  down.vkGetPhysicalDeviceFeatures2 = address_features;
  down.vkGetPhysicalDeviceMemoryProperties = memory_types;
  down.vkCreateDevice = create_device;
  down.vkDestroyDevice = destroy_device;
  down.vkDestroyInstance = destroy_instance;
  down.vkAllocateMemory = allocate_buffer;
  down.vkFreeMemory = free_buffer;
  down.vkMapMemory = map_buffer;
  down.vkUnmapMemory = unmap_buffer;
  down.vkGetDeviceMemoryOpaqueCaptureAddress = buffer_address;
}

static void addresses_survive(void) {
  replay_supported = 1;
  address_driver();
  VkDevice dev = make_device(1, 0);
  VkMemoryAllocateFlagsInfo flags = {.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_FLAGS_INFO, .flags = VK_MEMORY_ALLOCATE_DEVICE_ADDRESS_BIT};
  VkDeviceMemory whole = make_buffer(dev, 0, 8192, &flags), part = make_buffer(dev, 0, 3 * 65536, NULL),
                 unmapped = make_buffer(dev, 2, 65536 + 100, NULL);
  assert(!plain_buffers && flags.flags == VK_MEMORY_ALLOCATE_DEVICE_ADDRESS_BIT);
  void *at[3] = {buffer_at(whole), buffer_at(part), buffer_at(unmapped)};
  void *seen;
  assert(!CALL(vkMapMemory)(dev, whole, 0, VK_WHOLE_SIZE, 0, &seen) && seen == at[0]);
  assert(!CALL(vkMapMemory)(dev, part, 65536, 65536, 0, &seen) && seen == (char *)at[1] + 65536);
  memset(at[0], 1, 8192);
  memset(at[1], 2, 3 * 65536);
  memset(at[2], 3, 65536 + 100);
  for (int alone = 1; alone >= 0; alone--) {
    assert(!checkpoint());
    assert(((char *)at[0])[8191] == 1 && ((char *)at[1])[0] == 2);
    char before = ((char *)at[0])[100], after = before ^ 0x55;
    ((char *)at[0])[100] = after;
    if (!alone)
      for (int i = 0; i < 2; i++)
        assert(mmap(at[i], buffers[i].size, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED, -1, 0) == at[i]);
    for (int i = 0; i < 8; i++) {
      char *other = mmap(at[i % 3], 4096, PROT_READ, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
      for (int k = 0; k < 3; k++) assert(other + 4096 <= (char *)at[k] || other >= (char *)at[k] + buffers[k].size);
    }
    buffers_made = 0;
    rebuilding = 1;
    assert(!restore(alone));
    rebuilding = 0;
    gate_open();
    assert(buffer_at(whole) == at[0] && buffer_at(part) == at[1] && buffer_at(unmapped) == at[2]);
    assert(((char *)at[0])[100] == (alone ? after : before) && ((char *)at[0])[8191] == 1);
    assert(((char *)at[1])[0] == 2 && ((char *)at[1])[3 * 65536 - 1] == 2);
    assert(((char *)at[2])[0] == 3 && ((char *)at[2])[65536 + 99] == 3);
  }

  VkExportMemoryAllocateInfo shared = {.sType = VK_STRUCTURE_TYPE_EXPORT_MEMORY_ALLOCATE_INFO,
                                       .handleTypes = VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT};
  make_buffer(dev, 0, 4096, &shared);
  assert(plain_buffers == 1);
  make_buffer(dev, 1, 4096, NULL);
  assert(plain_buffers == 2);
}

static void addresses_left_alone(int wants, int supported, int refused, int places) {
  replay_supported = supported;
  refuse_replay_device = refused;
  address_driver();
  VkDevice dev = make_device(wants, places);
  make_buffer(dev, 0, 4096, NULL);
  assert(plain_buffers == 1);
}

static void a_taken_place_is_left_alone(void) {
  replay_supported = 1;
  address_driver();
  down.vkFreeMemory = free_buffer_to_another;
  VkDevice dev = make_device(1, 0);
  make_buffer(dev, 0, 4096, NULL);
  assert(checkpoint() != 0 && taken_place);
  buffers_made = 0;
  rebuilding = 1;
  assert(restore(1) != 0);
  assert(*taken_place == 5);
}

static void apart(void (*run)(void)) {
  pid_t child = fork();
  assert(child >= 0);
  if (!child) {
    run();
    _exit(0);
  }
  int status;
  assert(waitpid(child, &status, 0) == child && WIFEXITED(status) && !WEXITSTATUS(status));
}

static void without_the_feature(void) { addresses_left_alone(0, 1, 0, 0); }
static void without_support(void) { addresses_left_alone(1, 0, 0, 0); }
static void with_a_refused_device(void) { addresses_left_alone(1, 1, 1, 0); }
static void with_placed_mappings(void) { addresses_left_alone(1, 1, 0, 1); }

static void aligned_heap(void) {
  for (int i = 0; i < 32; i++) {
    unsigned char *p = heap_realloc(NULL, NULL, 64, 256, VK_SYSTEM_ALLOCATION_SCOPE_OBJECT);
    assert(p && (uintptr_t)p % 256 == 0);
    memset(p, i + 1, 64);
    p = heap_realloc(NULL, p, 100 + i, 1024, VK_SYSTEM_ALLOCATION_SCOPE_OBJECT);
    assert(p && (uintptr_t)p % 1024 == 0);
    for (int j = 0; j < 64; j++) assert(p[j] == i + 1);
    assert(!heap_realloc(NULL, p, 0, 16, VK_SYSTEM_ALLOCATION_SCOPE_OBJECT));
  }
}

// Objects for command buffers to name: each create gives the next handle.
static uint64_t next_named = 9000, begun[64];
static size_t nbegun;
static unsigned binds, vertex_binds, passes, renderings, pushes, executes, barriers_seen;

static VkResult named_begin(VkCommandBuffer cb, const VkCommandBufferBeginInfo *info) {
  begun[nbegun++] = (uintptr_t)cb;
  return VK_SUCCESS;
}
static VkResult allocate_named(VkDevice dev, const VkCommandBufferAllocateInfo *info, VkCommandBuffer *out) {
  for (uint32_t i = 0; i < info->commandBufferCount; i++) out[i] = (VkCommandBuffer)++next_named;
  return VK_SUCCESS;
}
#define NAMED(name, info, type)                                                                                     \
  static VkResult name(VkDevice dev, const info *i, const VkAllocationCallbacks *a, type *out) {                    \
    *out = (type)++next_named;                                                                                      \
    return VK_SUCCESS;                                                                                              \
  }
NAMED(named_buffer, VkBufferCreateInfo, VkBuffer)
NAMED(named_image, VkImageCreateInfo, VkImage)
NAMED(named_view, VkImageViewCreateInfo, VkImageView)
NAMED(named_framebuffer, VkFramebufferCreateInfo, VkFramebuffer)
NAMED(named_pass, VkRenderPassCreateInfo, VkRenderPass)
static void unname_buffer(VkDevice dev, VkBuffer h, const VkAllocationCallbacks *a) {}
static void unname_image(VkDevice dev, VkImage h, const VkAllocationCallbacks *a) {}
static void unname_view(VkDevice dev, VkImageView h, const VkAllocationCallbacks *a) {}
static void unname_pipeline(VkDevice dev, VkPipeline h, const VkAllocationCallbacks *a) {}
static void bind_named(VkCommandBuffer cb, VkPipelineBindPoint point, VkPipeline pipeline) { binds++; }
static void bind_vertices(VkCommandBuffer cb, uint32_t first, uint32_t n, const VkBuffer *b, const VkDeviceSize *o) {
  vertex_binds++;
}
static void begin_pass(VkCommandBuffer cb, const VkRenderPassBeginInfo *info, VkSubpassContents contents) { passes++; }
static void begin_rendering(VkCommandBuffer cb, const VkRenderingInfo *info) { renderings++; }
static void push_set(VkCommandBuffer cb, VkPipelineBindPoint point, VkPipelineLayout layout, uint32_t set, uint32_t n,
                     const VkWriteDescriptorSet *w) {
  pushes++;
}
static void execute(VkCommandBuffer cb, uint32_t n, const VkCommandBuffer *secondaries) { executes++; }
static void barrier_named(VkCommandBuffer cb, const VkDependencyInfo *info) { barriers_seen++; }

static int was_begun(VkCommandBuffer cb) {
  for (size_t i = 0; i < nbegun; i++)
    if (begun[i] == (uintptr_t)cb) return 1;
  return 0;
}

static VkPipeline named_pipeline(VkDevice dev) {
  VkComputePipelineCreateInfo info = {.sType = VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO,
                                      .stage = {.sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO, .pName = "main"}};
  VkPipeline pipeline;
  next_pipeline = ++next_named;
  assert(CALL(vkCreateComputePipelines)(dev, VK_NULL_HANDLE, 1, &info, NULL, &pipeline) == VK_SUCCESS);
  return pipeline;
}

static void destroyed_objects_are_not_replayed(void) {
  VkDevice dev = (VkDevice)4;
  down.vkAllocateCommandBuffers = allocate_named;
  down.vkBeginCommandBuffer = named_begin;
  down.vkEndCommandBuffer = end;
  down.vkCreateComputePipelines = create_compute;
  down.vkDestroyPipeline = unname_pipeline;
  down.vkCreateBuffer = named_buffer;
  down.vkDestroyBuffer = unname_buffer;
  down.vkCreateImage = named_image;
  down.vkDestroyImage = unname_image;
  down.vkCreateImageView = named_view;
  down.vkDestroyImageView = unname_view;
  down.vkCreateFramebuffer = named_framebuffer;
  down.vkCreateRenderPass = named_pass;
  down.vkCmdBindPipeline = bind_named;
  down.vkCmdBindVertexBuffers = bind_vertices;
  down.vkCmdBeginRenderPass = begin_pass;
  down.vkCmdBeginRendering = begin_rendering;
  down.vkCmdPushDescriptorSet = push_set;
  down.vkCmdExecuteCommands = execute;
  down.vkCmdPipelineBarrier2 = barrier_named;

  VkPipeline live = named_pipeline(dev), dead = named_pipeline(dev), reused = named_pipeline(dev);
  VkBufferCreateInfo bci = {.sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO};
  VkBuffer buffer, gone_buffer;
  assert(CALL(vkCreateBuffer)(dev, &bci, NULL, &buffer) == VK_SUCCESS);
  assert(CALL(vkCreateBuffer)(dev, &bci, NULL, &gone_buffer) == VK_SUCCESS);
  VkImageCreateInfo ici = {.sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO};
  VkImage image, gone_image;
  assert(CALL(vkCreateImage)(dev, &ici, NULL, &image) == VK_SUCCESS);
  assert(CALL(vkCreateImage)(dev, &ici, NULL, &gone_image) == VK_SUCCESS);
  VkImageViewCreateInfo vci = {.sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO, .image = image};
  VkImageView view, gone_view, view_of_gone_image;
  assert(CALL(vkCreateImageView)(dev, &vci, NULL, &view) == VK_SUCCESS);
  assert(CALL(vkCreateImageView)(dev, &vci, NULL, &gone_view) == VK_SUCCESS);
  vci.image = gone_image;
  assert(CALL(vkCreateImageView)(dev, &vci, NULL, &view_of_gone_image) == VK_SUCCESS);
  VkRenderPassCreateInfo pci = {.sType = VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO};
  VkRenderPass pass;
  assert(CALL(vkCreateRenderPass)(dev, &pci, NULL, &pass) == VK_SUCCESS);
  VkFramebufferCreateInfo fci = {
      .sType = VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO, .renderPass = pass, .attachmentCount = 1, .pAttachments = &view};
  VkFramebuffer framebuffer, gone_under, imageless;
  assert(CALL(vkCreateFramebuffer)(dev, &fci, NULL, &framebuffer) == VK_SUCCESS);
  fci.pAttachments = &gone_view;
  assert(CALL(vkCreateFramebuffer)(dev, &fci, NULL, &gone_under) == VK_SUCCESS);
  fci.flags = VK_FRAMEBUFFER_CREATE_IMAGELESS_BIT;
  fci.pAttachments = NULL;
  assert(CALL(vkCreateFramebuffer)(dev, &fci, NULL, &imageless) == VK_SUCCESS);

  enum { BINDS_LIVE, BINDS_DEAD, BINDS_REUSED, VERTICES, PASS_LIVE, PASS_DEAD_VIEW, PASS_IMAGELESS, RESOLVE_UNREAD,
         RESOLVE_DEAD, VIEW_OF_DEAD, PUSH_LIVE, PUSH_DEAD, BARRIER, EXECUTES_DEAD, EXECUTES_LIVE, RECORDING, PRIMARIES };
  VkCommandBuffer cb[PRIMARIES], sec[2];
  VkCommandBufferAllocateInfo ai = {.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
                                    .commandBufferCount = PRIMARIES};
  assert(CALL(vkAllocateCommandBuffers)(dev, &ai, cb) == VK_SUCCESS);
  ai.level = VK_COMMAND_BUFFER_LEVEL_SECONDARY;
  ai.commandBufferCount = 2;
  assert(CALL(vkAllocateCommandBuffers)(dev, &ai, sec) == VK_SUCCESS);
  VkCommandBufferBeginInfo start = {.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
  for (int i = 0; i < PRIMARIES; i++) assert(CALL(vkBeginCommandBuffer)(cb[i], &start) == VK_SUCCESS);
  for (int i = 0; i < 2; i++) assert(CALL(vkBeginCommandBuffer)(sec[i], &start) == VK_SUCCESS);

  CALL(vkCmdBindPipeline)(cb[BINDS_LIVE], VK_PIPELINE_BIND_POINT_COMPUTE, live);
  CALL(vkCmdBindPipeline)(cb[BINDS_DEAD], VK_PIPELINE_BIND_POINT_COMPUTE, dead);
  CALL(vkCmdBindPipeline)(cb[BINDS_REUSED], VK_PIPELINE_BIND_POINT_COMPUTE, reused);
  VkBuffer vertices[2] = {VK_NULL_HANDLE, gone_buffer};
  VkDeviceSize offsets[2] = {0, 0};
  CALL(vkCmdBindVertexBuffers)(cb[VERTICES], 0, 2, vertices, offsets);
  VkRenderPassBeginInfo rp = {.sType = VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO, .renderPass = pass, .framebuffer = framebuffer};
  CALL(vkCmdBeginRenderPass)(cb[PASS_LIVE], &rp, VK_SUBPASS_CONTENTS_INLINE);
  rp.framebuffer = gone_under;
  CALL(vkCmdBeginRenderPass)(cb[PASS_DEAD_VIEW], &rp, VK_SUBPASS_CONTENTS_INLINE);
  VkRenderPassAttachmentBeginInfo attached = {VK_STRUCTURE_TYPE_RENDER_PASS_ATTACHMENT_BEGIN_INFO, NULL, 1, &gone_view};
  rp.framebuffer = imageless;
  rp.pNext = &attached;
  CALL(vkCmdBeginRenderPass)(cb[PASS_IMAGELESS], &rp, VK_SUBPASS_CONTENTS_INLINE);
  VkRenderingAttachmentInfo color = {.sType = VK_STRUCTURE_TYPE_RENDERING_ATTACHMENT_INFO, .imageView = view,
                                     .resolveImageView = (VkImageView)12345};
  VkRenderingInfo rendering = {.sType = VK_STRUCTURE_TYPE_RENDERING_INFO, .colorAttachmentCount = 1,
                               .pColorAttachments = &color};
  CALL(vkCmdBeginRendering)(cb[RESOLVE_UNREAD], &rendering);
  color.resolveMode = VK_RESOLVE_MODE_AVERAGE_BIT;
  color.resolveImageView = gone_view;
  CALL(vkCmdBeginRendering)(cb[RESOLVE_DEAD], &rendering);
  color.resolveMode = VK_RESOLVE_MODE_NONE;
  color.imageView = view_of_gone_image;
  CALL(vkCmdBeginRendering)(cb[VIEW_OF_DEAD], &rendering);
  VkDescriptorBufferInfo range = {buffer, 0, 4};
  VkWriteDescriptorSet write = {.sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET, .dstSet = (VkDescriptorSet)12345,
                                .descriptorCount = 1, .descriptorType = VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER,
                                .pBufferInfo = &range};
  CALL(vkCmdPushDescriptorSet)(cb[PUSH_LIVE], VK_PIPELINE_BIND_POINT_COMPUTE, VK_NULL_HANDLE, 0, 1, &write);
  range.buffer = gone_buffer;
  CALL(vkCmdPushDescriptorSet)(cb[PUSH_DEAD], VK_PIPELINE_BIND_POINT_COMPUTE, VK_NULL_HANDLE, 0, 1, &write);
  VkImageMemoryBarrier2 of_image = {.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER_2, .image = gone_image};
  VkDependencyInfo dep = {.sType = VK_STRUCTURE_TYPE_DEPENDENCY_INFO, .imageMemoryBarrierCount = 1,
                          .pImageMemoryBarriers = &of_image};
  CALL(vkCmdPipelineBarrier2)(cb[BARRIER], &dep);
  CALL(vkCmdBindPipeline)(sec[0], VK_PIPELINE_BIND_POINT_COMPUTE, dead);
  CALL(vkCmdBindPipeline)(sec[1], VK_PIPELINE_BIND_POINT_COMPUTE, live);
  for (int i = 0; i < 2; i++) assert(CALL(vkEndCommandBuffer)(sec[i]) == VK_SUCCESS);
  CALL(vkCmdExecuteCommands)(cb[EXECUTES_DEAD], 1, &sec[0]);
  CALL(vkCmdExecuteCommands)(cb[EXECUTES_LIVE], 1, &sec[1]);
  CALL(vkCmdBindPipeline)(cb[RECORDING], VK_PIPELINE_BIND_POINT_COMPUTE, live);
  CALL(vkCmdBindPipeline)(cb[RECORDING], VK_PIPELINE_BIND_POINT_COMPUTE, dead);
  for (int i = 0; i < RECORDING; i++) assert(CALL(vkEndCommandBuffer)(cb[i]) == VK_SUCCESS);

  nbegun = 0;
  binds = vertex_binds = passes = renderings = pushes = executes = barriers_seen = 0;
  assert(!commands_replay());
  assert(nbegun == PRIMARIES + 2 && binds == 7 && vertex_binds == 1 && passes == 3 && renderings == 3 && pushes == 2 &&
         executes == 2 && barriers_seen == 1);

  CALL(vkDestroyPipeline)(dev, dead, NULL);
  CALL(vkDestroyPipeline)(dev, reused, NULL);
  next_named = (uintptr_t)reused - 1;
  assert(named_pipeline(dev) == reused);
  next_named = 9500;
  CALL(vkDestroyBuffer)(dev, gone_buffer, NULL);
  CALL(vkDestroyImageView)(dev, gone_view, NULL);
  CALL(vkDestroyImage)(dev, gone_image, NULL);
  for (int again = 0; again < 2; again++) {
    nbegun = 0;
    binds = vertex_binds = passes = renderings = pushes = executes = barriers_seen = 0;
    assert(!commands_replay());
    assert(was_begun(cb[BINDS_LIVE]) && was_begun(cb[PASS_LIVE]) && was_begun(cb[RESOLVE_UNREAD]) &&
           was_begun(cb[PUSH_LIVE]) && was_begun(cb[EXECUTES_LIVE]) && was_begun(sec[1]) && was_begun(cb[RECORDING]));
    assert(nbegun == 7);
    // the buffer still being recorded keeps its live bind
    assert(binds == 3 && !vertex_binds && passes == 1 && renderings == 1 && pushes == 1 && executes == 1 && !barriers_seen);
  }
}

static _Atomic int workers_ready, workers_stop, workers_inside;

static void *gate_worker(void *arg) {
  shim_enter_cmd(SHIM_vkCmdDraw);
  workers_ready++;
  while (!__atomic_load_n(&gate_stop, __ATOMIC_RELAXED)) sched_yield();
  shim_enter_cmd(SHIM_vkCmdUpdateBuffer);
  assert(my_gate->active == 2 && my_gate->cmd == SHIM_vkCmdDraw);
  shim_leave();
  shim_leave();
  while (!workers_stop) {
    shim_enter();
    workers_inside++;
    sched_yield();
    workers_inside--;
    shim_leave();
  }
  return NULL;
}

static void concurrent_gates(void) {
  for (int mode = 0; mode < 2; mode++) {
    if (mode) gate_register();
    pthread_t workers[3];
    workers_ready = workers_stop = 0;
    for (int i = 0; i < 3; i++) assert(!pthread_create(&workers[i], NULL, gate_worker, NULL));
    while (workers_ready < 3) sched_yield();
    for (int i = 0; i < 40; i++) {
      assert(!gate_close(1000));
      assert(!workers_inside);
      sched_yield();
      assert(!workers_inside);
      gate_open();
      sched_yield();
    }
    workers_stop = 1;
    for (int i = 0; i < 3; i++) assert(!pthread_join(workers[i], NULL));
  }
}

static VkDevice test_device = (VkDevice)4;
static VkCommandPool test_pool = (VkCommandPool)5;
static VkQueue test_queue = (VkQueue)6;
static VkCommandBuffer primary[3], secondary_cb;
static const VkCommandBufferBeginInfo once = {.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO,
                                               .flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT};
static const VkCommandBufferBeginInfo reusable = {.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
static uint64_t dispatch[4];

static VkResult allocate_cbs(VkDevice dev, const VkCommandBufferAllocateInfo *info, VkCommandBuffer *out) {
  unsigned base = info->level == VK_COMMAND_BUFFER_LEVEL_SECONDARY ? 3 : 0;
  for (uint32_t i = 0; i < info->commandBufferCount; i++) out[i] = (VkCommandBuffer)&dispatch[base + i];
  return VK_SUCCESS;
}

static void free_cbs(VkDevice dev, VkCommandPool pool, uint32_t count, const VkCommandBuffer *buffers) {}
static VkResult create_test_pool(VkDevice dev, const VkCommandPoolCreateInfo *info, const VkAllocationCallbacks *alloc,
                                 VkCommandPool *out) {
  *out = test_pool;
  return VK_SUCCESS;
}

static void destroy_test_pool(VkDevice dev, VkCommandPool pool, const VkAllocationCallbacks *alloc) {}
static VkResult submit(VkQueue queue, uint32_t count, const VkSubmitInfo *info, VkFence fence) { return mock_result; }
static VkResult submit2(VkQueue queue, uint32_t count, const VkSubmitInfo2 *info, VkFence fence) { return mock_result; }
static VkResult reset_fences(VkDevice dev, uint32_t count, const VkFence *fences) { return mock_result; }

static void command_driver(void) {
  down.vkAllocateCommandBuffers = allocate_cbs;
  down.vkFreeCommandBuffers = free_cbs;
  down.vkCreateCommandPool = create_test_pool;
  down.vkDestroyCommandPool = destroy_test_pool;
  VkCommandPoolCreateInfo pool = {.sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO,
                                  .flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT};
  assert(!CALL(vkCreateCommandPool)(test_device, &pool, NULL, &test_pool));
  down.vkBeginCommandBuffer = begin;
  down.vkEndCommandBuffer = end;
  down.vkResetCommandBuffer = reset;
  down.vkResetCommandPool = reset_pool;
  down.vkCmdDraw = draw;
  down.vkCmdUpdateBuffer = update;
  down.vkCmdSetPerformanceMarkerINTEL = reject;
  down.vkQueueSubmit = submit;
  down.vkQueueSubmit2 = submit2;
  down.vkResetFences = reset_fences;
  VkCommandBufferAllocateInfo ai = {.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
                                    .commandPool = test_pool, .commandBufferCount = 3};
  assert(!CALL(vkAllocateCommandBuffers)(test_device, &ai, primary));
  ai.level = VK_COMMAND_BUFFER_LEVEL_SECONDARY;
  ai.commandBufferCount = 1;
  assert(!CALL(vkAllocateCommandBuffers)(test_device, &ai, &secondary_cb));
}

static struct obj_state *cb_state(VkCommandBuffer cb) { return state_get((uintptr_t)cb, 0); }

static void *record_reusable(void *arg) {
  assert(!CALL(vkResetCommandBuffer)(primary[0], 0));
  assert(!CALL(vkBeginCommandBuffer)(primary[0], &reusable));
  return NULL;
}

static void fill_half_table(void) {
  for (uint64_t h = 10000; scount < scap / 2; h++) assert(state_get(h, 1) != &state_sink);
  assert(scap && scount == scap / 2);
}

static void transient_rebegin(void) {
  command_driver();
  VkCommandBuffer cb = primary[0];
  struct obj_state *st = cb_state(cb);
  assert(!CALL(vkBeginCommandBuffer)(cb, &once));
  assert(!CALL(vkBeginCommandBuffer)(cb, &reusable));
  assert(!open_transient_cbs && !tls_unrecorded_cb && st->commands);
  CALL(vkCmdDraw)(cb, 3, 1, 0, 0);
  assert(st->commands->first);
  assert(!CALL(vkEndCommandBuffer)(cb));
  struct shim_rec *recorded = st->begin;
  mock_result = VK_ERROR_OUT_OF_HOST_MEMORY;
  assert(CALL(vkBeginCommandBuffer)(cb, &once) == mock_result);
  assert(st->begin == recorded && st->ended && st->commands->first);
  mock_result = VK_SUCCESS;
  assert(!CALL(vkBeginCommandBuffer)(cb, &once));
  draining_cbs = 1;
  assert(!CALL(vkBeginCommandBuffer)(cb, &once));
  draining_cbs = 0;
  assert(!open_transient_cbs && !tls_unrecorded_cb && st->commands);
  assert(!CALL(vkBeginCommandBuffer)(cb, &once));
  mock_result = VK_ERROR_OUT_OF_HOST_MEMORY;
  assert(CALL(vkBeginCommandBuffer)(cb, &once) == mock_result);
  assert(!open_transient_cbs && !tls_unrecorded_cb && !st->transient_open && !st->begin && !recs_incomplete);
  mock_result = VK_SUCCESS;
  for (int copy = 0; copy < 2; copy++) {
    assert(!CALL(vkBeginCommandBuffer)(cb, &once));
    if (copy) fail_chunk = 1;
    else fail_record = 1;
    assert(!CALL(vkBeginCommandBuffer)(cb, &reusable));
    assert(!fail_chunk && !fail_record && recs_incomplete);
    assert(!open_transient_cbs && !tls_unrecorded_cb && !st->transient_open && !st->begin);
    recs_incomplete = 0;
  }
  assert(!CALL(vkBeginCommandBuffer)(cb, &once));
  recs_incomplete = 1;
  uint64_t started = now_ns();
  assert(checkpoint() == -1 && !gate_stop && !draining_cbs && !released);
  assert(now_ns() - started < 1000000000ULL);
}

static void *end_own_buffer(void *unused) {
  assert(!CALL(vkBeginCommandBuffer)(primary[1], &once));
  assert(!CALL(vkEndCommandBuffer)(primary[1]));
  return NULL;
}

static void *end_other_buffer(void *unused) {
  assert(!CALL(vkEndCommandBuffer)(primary[0]));
  return NULL;
}

static void *share_buffer(void *unused) {
  CALL(vkCmdDraw)(primary[0], 3, 1, 1, 0);
  assert(shim_transient_cached((uintptr_t)primary[0]));
  return NULL;
}

static void *free_other_buffer(void *unused) {
  CALL(vkFreeCommandBuffers)(test_device, test_pool, 1, primary);
  return NULL;
}

static void on_worker(void *(*run)(void *)) {
  pthread_t thread;
  assert(!pthread_create(&thread, NULL, run, NULL));
  assert(!pthread_join(thread, NULL));
}

static void transient_threads(void) {
  command_driver();
  VkCommandBuffer cb = primary[0];
  assert(!CALL(vkBeginCommandBuffer)(cb, &once));
  uint64_t epoch = cb_epoch;
  assert(!CALL(vkBeginCommandBuffer)(secondary_cb, &once));
  assert(!CALL(vkEndCommandBuffer)(secondary_cb));
  on_worker(end_own_buffer);
  assert(cb_epoch == epoch && shim_transient_cached((uintptr_t)cb));
  pthread_mutex_lock(&recs_lock);
  CALL(vkCmdDraw)(cb, 3, 1, 0, 0);
  pthread_mutex_unlock(&recs_lock);
  on_worker(end_other_buffer);
  epoch++;
  assert(cb_epoch == epoch && !shim_transient_cached((uintptr_t)cb));
  assert(!CALL(vkBeginCommandBuffer)(cb, &once));
  on_worker(share_buffer);
  assert(!CALL(vkEndCommandBuffer)(cb));
  epoch++;
  assert(cb_epoch == epoch && !tls_unrecorded_cb);
  assert(!CALL(vkBeginCommandBuffer)(cb, &once));
  on_worker(free_other_buffer);
  epoch++;
  assert(cb_epoch == epoch && !shim_transient_cached((uintptr_t)cb));
  assert(open_transient_cbs == 1);
  assert(!CALL(vkBeginCommandBuffer)(primary[2], &once));
  down.vkDestroyDevice = destroy_device;
  CALL(vkDestroyDevice)(test_device, NULL);
  assert(!open_transient_cbs && !tls_unrecorded_cb && !hget((uintptr_t)primary[2]));
}

static void submit_edges(void) {
  command_driver();
  VkCommandBuffer cb = primary[0], both[] = {cb, cb};
  VkFence fence = (VkFence)7;
  VkSemaphore sem = (VkSemaphore)8;
  struct obj_state *fs = state_get((uintptr_t)fence, 1);
  VkTimelineSemaphoreSubmitInfo timeline = {.sType = VK_STRUCTURE_TYPE_TIMELINE_SEMAPHORE_SUBMIT_INFO,
                                             .signalSemaphoreValueCount = 1};
  VkSubmitInfo si = {.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO, .pNext = &timeline, .commandBufferCount = 2,
                     .pCommandBuffers = both, .signalSemaphoreCount = 1, .pSignalSemaphores = &sem};
  VkCommandBufferSubmitInfo cmd = {.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_SUBMIT_INFO};
  VkSemaphoreSubmitInfo signals[] = {{.sType = VK_STRUCTURE_TYPE_SEMAPHORE_SUBMIT_INFO, .semaphore = sem},
                                     {.sType = VK_STRUCTURE_TYPE_SEMAPHORE_SUBMIT_INFO, .value = 42}};
  VkSubmitInfo2 si2 = {.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO_2, .commandBufferInfoCount = 1,
                       .pCommandBufferInfos = &cmd, .signalSemaphoreInfoCount = 2, .pSignalSemaphoreInfos = signals};
  fill_half_table();
  no_heap = 1;
  assert(!CALL(vkBeginCommandBuffer)(cb, &once));
  mock_result = VK_ERROR_OUT_OF_HOST_MEMORY;
  assert(CALL(vkEndCommandBuffer)(cb) == mock_result);
  assert(CALL(vkResetCommandBuffer)(cb, 0) == mock_result);
  assert(CALL(vkResetCommandPool)(test_device, test_pool, 0) == mock_result);
  assert(open_transient_cbs == 1 && !cb_state(cb)->ended && shim_transient_cached((uintptr_t)cb));
  mock_result = VK_SUCCESS;
  assert(!CALL(vkEndCommandBuffer)(cb));
  assert(!CALL(vkQueueSubmit)(test_queue, 1, &si, NULL) && !open_transient_cbs);
  assert(!CALL(vkQueueSubmit)(test_queue, 0, NULL, fence) && fs->in_flight);
  mock_result = VK_ERROR_OUT_OF_HOST_MEMORY;
  assert(CALL(vkResetFences)(test_device, 1, &fence) == mock_result && fs->in_flight);
  mock_result = VK_SUCCESS;
  assert(!CALL(vkResetFences)(test_device, 1, &fence) && !fs->in_flight);
  assert(!CALL(vkQueueSubmit2)(test_queue, 1, &si2, NULL));
  assert(!state_get((uintptr_t)sem, 0) && !recs_incomplete);
  si.pCommandBuffers = NULL;
  si.pSignalSemaphores = NULL;
  uint64_t value = 12;
  timeline.pSignalSemaphoreValues = &value;
  si2.pCommandBufferInfos = NULL;
  si2.pSignalSemaphoreInfos = NULL;
  assert(!CALL(vkQueueSubmit)(test_queue, 1, &si, NULL));
  assert(!CALL(vkQueueSubmit2)(test_queue, 1, &si2, NULL));
  shim_submitted(1, NULL, NULL);
  shim_submitted2(1, NULL, NULL);
  shim_fences_reset(1, NULL);
  shim_cb_end(NULL);
  shim_cb_reset(NULL);
  shim_unmapped(NULL);
  assert(!recs_incomplete && scount == scap / 2);
  no_heap = 0;
}

static void transient_lifetime(void) {
  command_driver();
  VkCommandBuffer a = primary[0], b = primary[1];
  VkFence fence = (VkFence)7;
  VkSemaphore sem = (VkSemaphore)8;
  struct obj_state *fs = state_get((uintptr_t)fence, 1), *ss = state_get((uintptr_t)sem, 1);
  uint64_t value = 42;
  VkTimelineSemaphoreSubmitInfo timeline = {.sType = VK_STRUCTURE_TYPE_TIMELINE_SEMAPHORE_SUBMIT_INFO,
                                             .signalSemaphoreValueCount = 1, .pSignalSemaphoreValues = &value};
  VkSubmitInfo si = {.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO, .pNext = &timeline, .commandBufferCount = 1,
                     .pCommandBuffers = &a, .signalSemaphoreCount = 1, .pSignalSemaphores = &sem};
  VkCommandBufferSubmitInfo cb = {.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_SUBMIT_INFO, .commandBuffer = b};
  VkSemaphoreSubmitInfo signal = {.sType = VK_STRUCTURE_TYPE_SEMAPHORE_SUBMIT_INFO, .semaphore = sem, .value = 53};
  VkSubmitInfo2 si2 = {.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO_2, .commandBufferInfoCount = 1,
                       .pCommandBufferInfos = &cb, .signalSemaphoreInfoCount = 1, .pSignalSemaphoreInfos = &signal};
  unsigned char data[8192] = {[8191] = 42};
  fill_half_table();
  no_heap = 1;
  assert(!CALL(vkBeginCommandBuffer)(a, &once));
  assert(!CALL(vkBeginCommandBuffer)(b, &once));
  assert(open_transient_cbs == 2 && shim_transient_cached((uintptr_t)b));
  pthread_mutex_lock(&recs_lock);
  CALL(vkCmdDraw)(b, 3, 1, 0, 0);
  pthread_mutex_unlock(&recs_lock);
  CALL(vkCmdUpdateBuffer)(a, (VkBuffer)9, 0, sizeof(data), data);
  assert(shim_transient_cached((uintptr_t)a));
  CALL(vkCmdDraw)(b, 3, 1, 1, 0);
  assert(shim_transient_cached((uintptr_t)b) && draws == 2 && updates == 1);
  assert(CALL(vkCmdSetPerformanceMarkerINTEL)(b, NULL) == VK_ERROR_UNKNOWN);
  assert(!cb_state(a)->begin && !cb_state(b)->commands && !recs_incomplete);
  assert(!CALL(vkEndCommandBuffer)(b) && !tls_unrecorded_cb);
  assert(!CALL(vkEndCommandBuffer)(a) && open_transient_cbs == 2);
  mock_result = VK_ERROR_OUT_OF_HOST_MEMORY;
  assert(CALL(vkQueueSubmit)(test_queue, 1, &si, fence) == mock_result);
  assert(open_transient_cbs == 2 && !fs->in_flight && !ss->pending_max);
  mock_result = VK_SUCCESS;
  assert(!CALL(vkQueueSubmit)(test_queue, 1, &si, fence));
  assert(open_transient_cbs == 1 && fs->in_flight && ss->pending_max == 42);
  assert(!CALL(vkResetFences)(test_device, 1, &fence) && !fs->in_flight);
  assert(!CALL(vkResetCommandBuffer)(a, 0) && open_transient_cbs == 1);
  assert(!CALL(vkQueueSubmit2KHR)(test_queue, 1, &si2, fence));
  assert(!open_transient_cbs && fs->in_flight && ss->pending_max == 53);
  assert(!CALL(vkBeginCommandBuffer)(a, &once));
  assert(!CALL(vkEndCommandBuffer)(a));
  assert(!CALL(vkBeginCommandBuffer)(a, &once) && open_transient_cbs == 1);
  assert(!CALL(vkResetCommandBuffer)(a, 0) && !open_transient_cbs && !tls_unrecorded_cb);
  assert(!CALL(vkBeginCommandBuffer)(a, &once));
  assert(!CALL(vkBeginCommandBuffer)(b, &once));
  assert(!CALL(vkResetCommandPool)(test_device, test_pool, 0) && !open_transient_cbs && !tls_unrecorded_cb);
  assert(!CALL(vkBeginCommandBuffer)(a, &once));
  no_heap = 0;
  pthread_t thread;
  assert(!pthread_create(&thread, NULL, record_reusable, NULL));
  assert(!pthread_join(thread, NULL));
  assert(!shim_transient_cached((uintptr_t)a) && !open_transient_cbs);
  CALL(vkCmdDraw)(a, 3, 1, 2, 0);
  assert(cb_state(a)->commands->first && !recs_incomplete);
  assert(!CALL(vkBeginCommandBuffer)(b, &once));
  CALL(vkFreeCommandBuffers)(test_device, test_pool, 1, &b);
  assert(!open_transient_cbs && !tls_unrecorded_cb);
  assert(!CALL(vkBeginCommandBuffer)(primary[2], &once));
  CALL(vkDestroyCommandPool)(test_device, test_pool, NULL);
  assert(!open_transient_cbs && !tls_unrecorded_cb && !hget((uintptr_t)a));
}

static _Atomic int producer_ready;

static void *producer(void *unused) {
  assert(!CALL(vkBeginCommandBuffer)(primary[0], &once));
  producer_ready = 1;
  while (!draining_cbs) sched_yield();
  assert(!CALL(vkBeginCommandBuffer)(primary[1], &once));
  assert(cb_state(primary[1])->commands);
  CALL(vkCmdDraw)(primary[1], 3, 1, 1, 0);
  assert(!CALL(vkEndCommandBuffer)(primary[1]));
  CALL(vkCmdDraw)(primary[0], 3, 1, 2, 0);
  assert(!CALL(vkEndCommandBuffer)(primary[0]));
  VkSubmitInfo si = {.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO, .commandBufferCount = 1, .pCommandBuffers = primary};
  assert(!CALL(vkQueueSubmit)(test_queue, 1, &si, NULL));
  return NULL;
}

static void drain_and_replay(void) {
  gate_register();
  command_driver();
  assert(!CALL(vkBeginCommandBuffer)(secondary_cb, &once));
  CALL(vkCmdDraw)(secondary_cb, 3, 1, 0, 0);
  assert(!CALL(vkEndCommandBuffer)(secondary_cb));
  assert(!CALL(vkBeginCommandBuffer)(primary[2], &reusable));
  unsigned char data[8192] = {[8191] = 42};
  CALL(vkCmdUpdateBuffer)(primary[2], VK_NULL_HANDLE, 0, sizeof(data), data);
  data[8191] = 0;
  assert(!CALL(vkEndCommandBuffer)(primary[2]));
  assert(!open_transient_cbs && cb_state(secondary_cb)->commands && cb_state(primary[2])->commands);
  pthread_t thread;
  assert(!pthread_create(&thread, NULL, producer, NULL));
  while (!producer_ready) sched_yield();
  assert(open_transient_cbs == 1);
  assert(!checkpoint() && released && !draining_cbs && !open_transient_cbs);
  assert(!pthread_join(thread, NULL));
  assert(draws == 3 && updates == 1);
  draws = 0;
  assert(!restore(1));
  gate_open();
  assert(draws == 2 && updates == 2 && !recs_incomplete);
}

static void stale_transient(void) {
  command_driver();
  assert(!CALL(vkBeginCommandBuffer)(primary[0], &once));
  assert(!CALL(vkEndCommandBuffer)(primary[0]));
  assert(!CALL(vkBeginCommandBuffer)(primary[1], &once));
  assert(checkpoint() == -1 && !released && !gate_stop && !draining_cbs && open_transient_cbs == 2);
  CALL(vkCmdDraw)(primary[1], 3, 1, 0, 0);
  assert(!CALL(vkResetCommandBuffer)(primary[1], 0));
  assert(!CALL(vkResetCommandBuffer)(primary[0], 0));
  assert(!CALL(vkBeginCommandBuffer)(primary[0], &once) && open_transient_cbs == 1);
  assert(!CALL(vkResetCommandBuffer)(primary[0], 0) && !open_transient_cbs);
  assert(!checkpoint() && released && !restore(1));
  gate_open();
}

static VkResult map_test(VkDevice dev, VkDeviceMemory mem, VkDeviceSize offset, VkDeviceSize size, VkMemoryMapFlags flags, void **out) {
  if (out) *out = dispatch;
  return mock_result;
}

static VkResult map_test2(VkDevice dev, const VkMemoryMapInfo *info, void **out) {
  if (out) *out = dispatch + 1;
  return mock_result;
}

static VkResult unmap_test2(VkDevice dev, const VkMemoryUnmapInfo *info) { return mock_result; }

static VkResult acquire(VkDevice dev, VkSwapchainKHR sc, uint64_t timeout, VkSemaphore sem, VkFence fence, uint32_t *index) {
  *index = 1;
  return VK_SUCCESS;
}

static VkResult acquire2(VkDevice dev, const VkAcquireNextImageInfoKHR *info, uint32_t *index) {
  *index = 2;
  return VK_SUBOPTIMAL_KHR;
}

static VkResult present(VkQueue queue, const VkPresentInfoKHR *info) {
  *info->pResults = VK_SUBOPTIMAL_KHR;
  return VK_SUBOPTIMAL_KHR;
}

static void direct_state(void) {
  down.vkMapMemory = map_test;
  down.vkMapMemory2 = map_test2;
  down.vkUnmapMemory = unmap_buffer;
  down.vkUnmapMemory2 = unmap_test2;
  down.vkGetMemoryFdKHR = memory_fd;
  down.vkAcquireNextImageKHR = acquire;
  down.vkAcquireNextImage2KHR = acquire2;
  down.vkQueuePresentKHR = present;
  down.vkResetDescriptorPool = reset_descriptor_pool;
  down.vkAllocateDescriptorSets = allocate_sets_forced;
  VkDescriptorSetLayout layout = VK_NULL_HANDLE;
  VkDescriptorSetAllocateInfo ai = {.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO,
                                    .descriptorPool = (VkDescriptorPool)123, .descriptorSetCount = 1, .pSetLayouts = &layout};
  VkDescriptorSet set;
  assert(!CALL(vkAllocateDescriptorSets)(test_device, &ai, &set));
  VkDeviceMemory mem = (VkDeviceMemory)100;
  struct obj_state *st = state_get((uintptr_t)mem, 1);
  VkMemoryMapInfo map = {.sType = VK_STRUCTURE_TYPE_MEMORY_MAP_INFO, .memory = mem, .offset = 32, .size = 64};
  VkMemoryUnmapInfo unmap = {.sType = VK_STRUCTURE_TYPE_MEMORY_UNMAP_INFO, .memory = mem};
  VkMemoryGetFdInfoKHR info = {.sType = VK_STRUCTURE_TYPE_MEMORY_GET_FD_INFO_KHR, .memory = mem};
  replacement = memfd_create("export", 0);
  void *ptr;
  int fd;
  struct stat sb;
  fill_half_table();
  no_heap = 1;
  mock_result = VK_ERROR_OUT_OF_HOST_MEMORY;
  assert(CALL(vkMapMemory)(test_device, mem, 16, 128, 0, &ptr) == mock_result);
  assert(CALL(vkMapMemory2)(test_device, &map, &ptr) == mock_result);
  assert(!st->mapped && !st->map_offset && !st->map_size);
  fd = replacement;
  assert(CALL(vkGetMemoryFdKHR)(test_device, &info, &fd) == mock_result && !st->export_ino);
  assert(CALL(vkResetDescriptorPool)(test_device, ai.descriptorPool, 0) == mock_result);
  assert(hget((uintptr_t)set));
  mock_result = VK_SUCCESS;
  assert(!CALL(vkMapMemory)(test_device, mem, 16, 128, 0, NULL));
  assert(!CALL(vkMapMemory2)(test_device, NULL, &ptr));
  assert(!CALL(vkMapMemory2)(test_device, &map, NULL));
  assert(!CALL(vkUnmapMemory2)(test_device, NULL));
  assert(!CALL(vkGetMemoryFdKHR)(test_device, NULL, &fd));
  close(fd);
  assert(!st->mapped && !st->export_ino);
  assert(!CALL(vkMapMemory)(test_device, mem, 16, 128, 0, &ptr));
  assert(st->mapped == dispatch && st->map_offset == 16 && st->map_size == 128);
  CALL(vkUnmapMemory)(test_device, mem);
  assert(!st->mapped);
  assert(!CALL(vkMapMemory2KHR)(test_device, &map, &ptr));
  assert(st->mapped == dispatch + 1 && st->map_offset == 32 && st->map_size == 64);
  mock_result = VK_ERROR_OUT_OF_HOST_MEMORY;
  assert(CALL(vkUnmapMemory2)(test_device, &unmap) == mock_result && st->mapped == dispatch + 1);
  mock_result = VK_SUCCESS;
  assert(!CALL(vkUnmapMemory2)(test_device, &unmap) && !st->mapped);
  assert(!CALL(vkGetMemoryFdKHR)(test_device, &info, &fd));
  assert(!fstat(fd, &sb) && st->export_ino == dmabuf_identity(sb.st_ino));
  close(fd);
  close(replacement);
  assert(hget((uintptr_t)set));
  assert(!CALL(vkResetDescriptorPool)(test_device, ai.descriptorPool, 0));
  assert(!hget((uintptr_t)set) && !recs_incomplete);
  VkSwapchainKHR sc = (VkSwapchainKHR)321;
  uint32_t index = 0;
  VkResult result = VK_SUCCESS;
  VkAcquireNextImageInfoKHR next = {.sType = VK_STRUCTURE_TYPE_ACQUIRE_NEXT_IMAGE_INFO_KHR, .swapchain = sc};
  VkPresentInfoKHR show = {.sType = VK_STRUCTURE_TYPE_PRESENT_INFO_KHR, .swapchainCount = 1,
                           .pSwapchains = &sc, .pImageIndices = &index, .pResults = &result};
  assert(!CALL(vkAcquireNextImageKHR)(test_device, sc, 0, NULL, NULL, &index) && index == 1);
  assert(CALL(vkAcquireNextImage2KHR)(test_device, &next, &index) == VK_SUBOPTIMAL_KHR && index == 2);
  assert(CALL(vkQueuePresentKHR)(test_queue, &show) == VK_SUBOPTIMAL_KHR && result == VK_SUBOPTIMAL_KHR);
  no_heap = 0;
}

int main(void) {
  apart(concurrent_gates);
  apart(transient_rebegin);
  apart(transient_threads);
  apart(submit_edges);
  apart(transient_lifetime);
  apart(drain_and_replay);
  apart(stale_transient);
  apart(direct_state);
  memory_total();
  aligned_heap();
  apart(addresses_survive);
  apart(a_taken_place_is_left_alone);
  apart(without_the_feature);
  apart(without_support);
  apart(with_a_refused_device);
  apart(with_placed_mappings);
  queue_replay(0);
  queue_replay(1);
  shared_memory();
  swapchain_replay(0);
  swapchain_replay(1);
  pipelines_outlive_modules();
  pipelines_outlive_libraries();
  libraries_outlive_layouts_and_passes();
  pipelines_made_again_do_not_name_gone_bases();
  descriptor_updates();
  descriptor_copy_and_mutable_updates();
  copies_from_immutable_samplers();
  inline_copies_across_bindings();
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
  fail_chunk = 8192;
  CALL(vkCmdUpdateBuffer)(a, (VkBuffer)5, 0, sizeof(data), data);
  assert(!fail_chunk && updates == 1 && recs_incomplete);
  assert(!state_get(1, 0)->commands->first);
  assert(CALL(vkEndCommandBuffer)(a) == VK_SUCCESS);
  assert(CALL(vkResetCommandBuffer)(a, 0) == VK_SUCCESS);
  assert(!state_get(1, 0)->commands);
  destroyed_objects_are_not_replayed();
  return 0;
}
