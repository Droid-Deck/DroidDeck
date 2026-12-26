/* The queue of lsfg_npu_host.cpp with the engine's real worker (lsfg_npu_pipe.c), a service that answers here, and a GPU whose
 * fences the cases signal. test_lsfg_npu_queue.py puts the small classes below in the place of the LSFG chain's headers. */
#include "lsfg_npu_host.hpp"

#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <cassert>
#include <chrono>
#include <cstdarg>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

#include "lsfg_chain.hpp"
#include "lsfg_shaders.hpp"
#include "lsfg_vkd.h"
extern "C" {
#include "npu/lsfg_npu_engine.h"
#include "npu/lsfg_npu_local.h"
}

using namespace lsfg;

/* ---------- the GPU ---------- */
static constexpr int kPlaces = 6;
static std::atomic<int> signalled[kPlaces + 1], waiting[kPlaces + 1];
static uint64_t sent, finished;
static int supported = 1, supportedAsked, canQueue = 1, settles, lastFence;
static int copyImageCalls, toBufferCalls, forgotImages;
static int shaderModulesCreated, computeDispatches;
static uintptr_t nextVkHandle = 0x100;
/* What the host and the worker logged: the budget case reads it. */
static std::mutex logLock;
static std::vector<std::string> logLines;
static int said(const char* part) {
    std::lock_guard<std::mutex> hold(logLock);
    int n = 0;
    for (const std::string& line : logLines) n += line.find(part) != std::string::npos;
    return n;
}
static std::vector<VkImage> forgotList;
/* The host's clock (the build renames its clock_gettime to this one): a paused test machine is no pause of the game. */
static double clockMs = 1000;
extern "C" int clock_gettime(clockid_t, struct timespec* t) noexcept {
    t->tv_sec = (time_t)(clockMs / 1e3);
    t->tv_nsec = (long)((clockMs - (double)t->tv_sec * 1e3) * 1e6);
    return 0;
}
static void gpu(int n) {
    for (; n > 0 && finished < sent; n--) signalled[finished++ % kPlaces + 1] = 1;
}
static unsigned requestedGame, appliedGame;
extern "C" {
void vkp_framegen_set_lsfg_game(unsigned game) { requestedGame = game; }
unsigned vkp_framegen_applied_lsfg_game(void) { return appliedGame; }
int vkp_queue_supported(void) { supportedAsked++; return supported; }
int vkp_pass_can_queue(void) { return canQueue; }
void vkp_queue_settle(void) { settles++; gpu(1000); }
int vkp_completion_unknown(void) { return 0; }
VkFence vkp_pass_queue(void) {
    const int f = (int)(sent++ % kPlaces) + 1;
    while (sent - finished > kPlaces) gpu(1);
    assert(!waiting[f]);   // the worker is through with it
    signalled[f] = 0;
    lastFence = f;
    return (VkFence)(uintptr_t)f;
}
void vkp_effects_forget_image(VkImage img) { forgotImages++; forgotList.push_back(img); }
void droiddeck_log(const char*, const char* fmt, ...) {
    char line[512];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(line, sizeof line, fmt, ap);
    va_end(ap);
    std::lock_guard<std::mutex> hold(logLock);
    logLines.emplace_back(line);
}
}
static VkResult waitFences(VkDevice, uint32_t, const VkFence* f, VkBool32, uint64_t ns) {
    const int i = (int)(uintptr_t)*f;
    waiting[i]++;
    for (uint64_t t = 0; !signalled[i] && t < ns; t += 100000) usleep(100);
    waiting[i]--;
    return signalled[i] ? VK_SUCCESS : VK_TIMEOUT;
}
struct Buffer { VkDeviceSize size; uint8_t* mem; };
static Buffer* of(VkBuffer b) { return reinterpret_cast<Buffer*>(b); }
static VkResult createBuffer(VkDevice, const VkBufferCreateInfo* i, const VkAllocationCallbacks*, VkBuffer* b) {
    *b = reinterpret_cast<VkBuffer>(new Buffer{i->size + 1, nullptr});
    return VK_SUCCESS;
}
static void destroyBuffer(VkDevice, VkBuffer b, const VkAllocationCallbacks*) { delete of(b); }
static void requirements(VkDevice, VkBuffer b, VkMemoryRequirements* r) { *r = {of(b)->size, 1, 1}; }
static VkResult allocate(VkDevice, const VkMemoryAllocateInfo* i, const VkAllocationCallbacks*, VkDeviceMemory* m) {
    *m = (VkDeviceMemory)std::malloc(i->allocationSize);
    return VK_SUCCESS;
}
static void freeMemory(VkDevice, VkDeviceMemory m, const VkAllocationCallbacks*) { std::free((void*)m); }
static VkResult bind(VkDevice, VkBuffer b, VkDeviceMemory m, VkDeviceSize) {
    of(b)->mem = reinterpret_cast<uint8_t*>(m);
    return VK_SUCCESS;
}
static VkResult map(VkDevice, VkDeviceMemory m, VkDeviceSize, VkDeviceSize, VkMemoryMapFlags, void** p) { *p = (void*)m; return VK_SUCCESS; }
static void unmap(VkDevice, VkDeviceMemory) {}
static void barrier(VkCommandBuffer, VkPipelineStageFlags, VkPipelineStageFlags, VkDependencyFlags, uint32_t,
                    const VkMemoryBarrier*, uint32_t, const VkBufferMemoryBarrier*, uint32_t, const VkImageMemoryBarrier*) {}
static void copyImage(VkCommandBuffer, VkImage, VkImageLayout, VkImage, VkImageLayout, uint32_t, const VkImageCopy*) { copyImageCalls++; }
/* LSFG 4's pyramid images (ids 1000 and 2000 on) read as their level's byte, and a copy into one of the generate pass's (3000 on)
 * notes the byte that fills it: -1 for a copy of anything else. */
static int pictured[LSFG_NPU_L4_OUTS], pictures;
static uint8_t mipByte(uint32_t level) { return (uint8_t)(0x20 + level); }
static void toBuffer(VkCommandBuffer, VkImage from, VkImageLayout, VkBuffer b, uint32_t, const VkBufferImageCopy* r) {
    toBufferCalls++;
    const uintptr_t id = (uintptr_t)from;
    if (id < 1000 || id >= 3000) return;
    const uint32_t pitch = (r->bufferRowLength ? r->bufferRowLength : r->imageExtent.width) * 4;
    assert(r->bufferOffset + (VkDeviceSize)pitch * r->imageExtent.height <= of(b)->size);
    for (uint32_t y = 0; y < r->imageExtent.height; y++)
        std::memset(of(b)->mem + r->bufferOffset + (size_t)y * pitch, mipByte((uint32_t)(id % 10)), r->imageExtent.width * 4u);
}
static void toImage(VkCommandBuffer, VkBuffer b, VkImage to, VkImageLayout, uint32_t, const VkBufferImageCopy* r) {
    const uintptr_t id = (uintptr_t)to;
    if (id < 3000 || id >= 3000 + LSFG_NPU_L4_OUTS) return;
    const int k = (int)(id - 3000);
    int level = 0;
    uint32_t ch = 0, bytes = 0;
    lsfg_npu_l4_form(k, &level, &ch, &bytes);
    assert(r->bufferOffset % 4 == 0 && r->bufferOffset % (ch * bytes) == 0 && r->bufferRowLength >= r->imageExtent.width);
    const uint8_t* at = of(b)->mem + r->bufferOffset;
    pictures++;
    pictured[k] = at[0];
    for (uint32_t y = 0; y < r->imageExtent.height; y++)
        for (uint32_t x = 0; x < r->imageExtent.width * ch * bytes; x++)
            if (at[(size_t)y * r->bufferRowLength * ch * bytes + x] != at[0]) pictured[k] = -1;
}
static VkResult createShaderModule(VkDevice, const VkShaderModuleCreateInfo*, const VkAllocationCallbacks*, VkShaderModule* m) {
    shaderModulesCreated++;
    *m = (VkShaderModule)(++nextVkHandle);
    return VK_SUCCESS;
}
static void destroyShaderModule(VkDevice, VkShaderModule, const VkAllocationCallbacks*) {}
static VkResult createDsl(VkDevice, const VkDescriptorSetLayoutCreateInfo*, const VkAllocationCallbacks*, VkDescriptorSetLayout* l) {
    *l = (VkDescriptorSetLayout)(++nextVkHandle);
    return VK_SUCCESS;
}
static void destroyDsl(VkDevice, VkDescriptorSetLayout, const VkAllocationCallbacks*) {}
static VkResult createPipelineLayout(VkDevice, const VkPipelineLayoutCreateInfo*, const VkAllocationCallbacks*, VkPipelineLayout* l) {
    *l = (VkPipelineLayout)(++nextVkHandle);
    return VK_SUCCESS;
}
static void destroyPipelineLayout(VkDevice, VkPipelineLayout, const VkAllocationCallbacks*) {}
static VkResult createComputePipelines(VkDevice, VkPipelineCache, uint32_t n, const VkComputePipelineCreateInfo*,
                                       const VkAllocationCallbacks*, VkPipeline* p) {
    for (uint32_t i = 0; i < n; i++) p[i] = (VkPipeline)(++nextVkHandle);
    return VK_SUCCESS;
}
static void destroyPipeline(VkDevice, VkPipeline, const VkAllocationCallbacks*) {}
static VkResult createDescriptorPool(VkDevice, const VkDescriptorPoolCreateInfo*, const VkAllocationCallbacks*, VkDescriptorPool* p) {
    *p = (VkDescriptorPool)(++nextVkHandle);
    return VK_SUCCESS;
}
static void destroyDescriptorPool(VkDevice, VkDescriptorPool, const VkAllocationCallbacks*) {}
static VkResult allocateDescriptorSets(VkDevice, const VkDescriptorSetAllocateInfo* ai, VkDescriptorSet* sets) {
    for (uint32_t i = 0; i < ai->descriptorSetCount; i++) sets[i] = (VkDescriptorSet)(++nextVkHandle);
    return VK_SUCCESS;
}
static void updateDescriptorSets(VkDevice, uint32_t, const VkWriteDescriptorSet*, uint32_t, const VkCopyDescriptorSet*) {}
static VkResult createSampler(VkDevice, const VkSamplerCreateInfo*, const VkAllocationCallbacks*, VkSampler* s) {
    *s = (VkSampler)(++nextVkHandle);
    return VK_SUCCESS;
}
static void destroySampler(VkDevice, VkSampler, const VkAllocationCallbacks*) {}
static void cmdBindPipeline(VkCommandBuffer, VkPipelineBindPoint, VkPipeline) {}
static void cmdBindDescriptorSets(VkCommandBuffer, VkPipelineBindPoint, VkPipelineLayout, uint32_t, uint32_t,
                                  const VkDescriptorSet*, uint32_t, const uint32_t*) {}
static void cmdDispatch(VkCommandBuffer, uint32_t, uint32_t, uint32_t) { computeDispatches++; }
namespace lsfg { LsfgVkDispatch vkd; }

/* ---------- the service ---------- */
struct lsfg_npu {
    lsfg_npu_msg layout;
    uint8_t* mem;
    uint32_t ts;
    int t2_last_gen;
    uint32_t model;
};
/* What LSFG 4's service answers a frame's number with, in image k. */
static uint8_t answerByte(uint32_t number, int k) { return (uint8_t)(number * 11 + (uint32_t)k); }
static std::atomic<int> mipBase{-1};   // the byte of level 0 in the frames' pyramids; -1: mipByte's, a byte a level
static std::vector<uint32_t> models;   // the engines asked for
static std::atomic<int> failNext, opened, openable{1};
static std::atomic<int> advertiseF16{0}, advertiseTier2{0}, advertiseBacteria{0}, refuseT2Map{0}, timeoutT2Map{0}, goneT2Map{0}, advertiseThreads{4};
static std::atomic<int> t2Maps{0}, t2Unmaps{0}, t2Runs{0}, nextT2Slot{1};
static std::atomic<int> bacT1Calls{0}, bacT1Resets{0}, t2LastFlags{0}, t2FlagsSeen{0};
static std::vector<uint32_t> numbers;   // the frames' numbers as the service was told them
static uint32_t history;
extern "C" {
void lsfg_npu_local_config_init(lsfg_npu_local_config* c) { std::memset(c, 0, sizeof *c); }
int lsfg_npu_local_probe(const lsfg_npu_local_config*, lsfg_npu_local_status* s) {
    std::memset(s, 0, sizeof *s);
    return s->state = LSFG_NPU_LOCAL_OK;
}
int lsfg_npu_local_check_dll(const lsfg_npu_local_config*, char*, size_t) { return 0; }   // every Lossless.dll is refused
int lsfg_npu_local_check_dll_l4(const lsfg_npu_local_config*, char*, size_t) { return 1; }
lsfg_npu* lsfg_npu_local_open(void*, uint32_t w, uint32_t h, uint32_t model) {
    if (!openable) return nullptr;
    auto* n = new lsfg_npu{};
    n->model = model;
    models.push_back(model);
    history = 0;   // an engine knows only the frames it was given itself
    lsfg_npu_msg& l = n->layout;
    uint32_t off = 0;
    if (model == LSFG_NPU_MODEL_4) {
        const auto region = [&](int level, uint32_t ch, uint32_t bytes) {
            const lsfg_npu_region r{off, lsfg_npu_l4_size(w, level), lsfg_npu_l4_size(h, level), ch, bytes, 0, 1.0f, {}};
            off += lsfg_npu_l4_pitch(r.w, ch * bytes) * r.h;
            return r;
        };
        for (int i = 0; i < lsfg_npu_l4_levels(w, h); i++) l.l4_mip[i] = region(i, 4, 1);
        for (int i = 0; i < LSFG_NPU_L4_OUTS; i++) {
            int level = 0;
            uint32_t ch = 0, bytes = 0;
            lsfg_npu_l4_form(i, &level, &ch, &bytes);
            l.l4_out[i] = region(level, ch, bytes);
        }
        l.plan = 1u << LSFG_NPU_PLAN_L4;
        l.status = 4 | 8 | 16;
        l.mem_size = off;
        n->mem = new uint8_t[off]();
        opened++;
        return n;
    }
    for (int i = 0; i < LSFG_NPU_LEVELS; i++) {
        l.mip[i].off = off;
        off += std::max(1u, w >> i) * std::max(1u, h >> i);
    }
    const char* names[] = {"g0m", "d0o1", "d0_o2"};
    for (int i = 0; i < 3; i++) {
        lsfg_npu_region& r = l.motion[i];
        r = {off, ((w + 1) / 2 + 1) / 2, ((h + 1) / 2 + 1) / 2, 4, 2, 0, 1.0f, {}};
        std::strcpy(r.name, names[i]);
        off += r.w * r.h * 8;
    }
    l.nmotion = 3;
    l.plan = 1u << LSFG_NPU_PLAN_MOTION | 1u << LSFG_NPU_PLAN_AGAIN;
    if (advertiseF16) l.plan |= 1u << LSFG_NPU_PLAN_F16;
    if (advertiseTier2) l.plan |= 1u << LSFG_NPU_PLAN_TIER2;
    l.t2[0] = advertiseThreads.load();
    if (advertiseBacteria) {
        l.plan |= 1u << LSFG_NPU_PLAN_BACTERIA;
        const uint32_t bacCap = 65536;
        off = (off + 63u) & ~63u;
        l.t2[1] = (int32_t)off;
        off += bacCap;
        l.t2[2] = (int32_t)off;
        off += bacCap;
        l.t2[3] = (int32_t)bacCap;
    }
    l.status = 4 | 8 | 16;
    l.mem_size = off;
    n->mem = new uint8_t[off]();
    opened++;
    return n;
}
static int helloResult = 1;
int lsfg_npu_ready(lsfg_npu*) { return helloResult; }
void lsfg_npu_offer(const lsfg_npu*, uint32_t* w, uint32_t* h) { *w = *h = 0; }
const lsfg_npu_msg* lsfg_npu_layout(const lsfg_npu* n) { return &n->layout; }
uint8_t* lsfg_npu_mem(const lsfg_npu* n) { return n->mem; }
int lsfg_npu_mem_fd(const lsfg_npu*) { return -1; }
static std::atomic<uint64_t> mappedFiles[512];   // the inodes of the files the service was asked to map, in order
static std::atomic<int> mappedN{0};
int lsfg_npu_t2_map(lsfg_npu*, int fd, size_t size, int) {
    assert(fd >= 0 && size > 0);
    struct stat st{};
    assert(fstat(fd, &st) == 0);
    const int i = mappedN++;
    if (i < 512) mappedFiles[i] = (uint64_t)st.st_ino;
    if (goneT2Map.exchange(0)) return -2;
    if (timeoutT2Map.exchange(0)) return -1;
    if (refuseT2Map) return 0;
    t2Maps++;
    return nextT2Slot++;
}
int lsfg_npu_t2_unmap(lsfg_npu*, int slot, int) {
    assert(slot >= 1);
    t2Unmaps++;
    return 1;
}
static std::atomic<int> t2LastOutRot{0}, t2LastRealRotSlot{-1}, t2AgainRealRotSlot{0};
int lsfg_npu_t2_send(lsfg_npu* n, uint32_t plan, uint32_t frame, uint32_t ts, const int32_t t2[16], uint32_t, uint32_t) {
    n->ts = ts;
    t2Runs++;
    t2LastFlags = t2[0];
    t2FlagsSeen |= t2[0];   // every call of a frame: its frame call and its further ones
    t2LastOutRot = t2[13];
    if (plan == LSFG_NPU_PLAN_AGAIN) {
        t2AgainRealRotSlot = t2[14];
        n->t2_last_gen = 1;
        return 1;
    }
    t2LastRealRotSlot = t2[14];
    assert(numbers.empty() || frame > numbers.back());
    history = !numbers.empty() && frame == numbers.back() + 1 ? history + 1 : 1;
    numbers.push_back(frame);
    n->t2_last_gen = (history >= 3 && t2[7] >= 1) ? 1 : 0;
    return 1;
}
int lsfg_npu_send_ts(lsfg_npu* n, uint32_t plan, uint32_t frame, uint32_t ts, uint32_t, uint32_t) {
    n->ts = ts;
    n->t2_last_gen = -1;
    if (plan == LSFG_NPU_PLAN_AGAIN) return 1;
    assert(numbers.empty() || frame > numbers.back());
    history = !numbers.empty() && frame == numbers.back() + 1 ? history + 1 : 1;
    numbers.push_back(frame);
    if (n->model == LSFG_NPU_MODEL_4) {
        assert(plan == LSFG_NPU_PLAN_L4 && ts == 0);
        for (int l = 0; n->layout.l4_mip[l].w; l++) {
            const lsfg_npu_region& r = n->layout.l4_mip[l];
            const uint8_t want = mipBase >= 0 ? n->mem[n->layout.l4_mip[0].off] : mipByte((uint32_t)l);
            assert(mipBase < 0 || (want >= mipBase && want < mipBase + kPlaces));
            for (uint32_t y = 0; y < r.h; y++)
                for (uint32_t x = 0; x < r.w * 4; x++) assert(n->mem[r.off + y * lsfg_npu_l4_pitch(r.w, 4) + x] == want);
        }
        for (int k = 0; k < LSFG_NPU_L4_OUTS; k++) {
            const lsfg_npu_region& r = n->layout.l4_out[k];
            const uint32_t pitch = lsfg_npu_l4_pitch(r.w, r.ch * r.bytes);
            std::memset(n->mem + r.off, 0xee, (size_t)pitch * r.h);
            for (uint32_t y = 0; y < r.h; y++) std::memset(n->mem + r.off + y * pitch, answerByte(frame, k), r.w * r.ch * r.bytes);
        }
        return 1;
    }
    const uint16_t val = advertiseF16 ? lsfg_npu_half_of((float)frame) : (uint16_t)frame;
    for (int i = 0; i < 3; i++) {   /* as early as a run can rewrite them */
        const lsfg_npu_region& r = n->layout.motion[i];
        std::fill_n(reinterpret_cast<uint16_t*>(n->mem + r.off), r.w * r.h * 4, val);
    }
    return 1;
}
int lsfg_npu_send_word(lsfg_npu* n, uint32_t plan, uint32_t frame, uint32_t a, uint32_t b) { return lsfg_npu_send_ts(n, plan, frame, 0, a, b); }
int lsfg_npu_recv(lsfg_npu* n, int, lsfg_npu_msg* done) {
    usleep(200);
    if (failNext.exchange(0)) return 0;
    done->status = n->ts;
    done->history = history;
    done->has_motion = n->t2_last_gen >= 0 ? (uint32_t)n->t2_last_gen : (uint32_t)(history >= 2);
    return 1;
}
int lsfg_npu_bac_t1(lsfg_npu*, uint32_t, uint32_t, int reset, int, lsfg_npu_msg* done) {
    bacT1Calls++;
    if (reset) bacT1Resets++;
    if (done) std::memset(done, 0, sizeof *done);
    return 1;
}
void lsfg_npu_close(lsfg_npu* n) { delete[] n->mem; delete n; }
}

/* ---------- the cases ---------- */
static Device device;
static LsfgChain chain;
static LsfgShaders shaders;
static NpuHost host;
static const VkExtent2D extent{64, 32};
static uint64_t count;
static uint32_t serial, planned = 2;
static std::vector<uint64_t> out;       // the numbers of the frames shown, in order
static std::vector<uint32_t> generated; // the generated frames before each
static std::vector<uint64_t> in;

static bool frame() {
    const uint64_t n = count++;
    clockMs += 16;
    if (!host.queueFrame(VK_NULL_HANDLE, VK_NULL_HANDLE, n, planned, true, 3, ++serial)) return false;
    in.push_back(n);
    return true;
}
static void take(bool makeRoom) {
    while (host.queueReady(makeRoom)) {
        const VkImage images[3]{};
        const VkImageView views[3]{};
        VkImage real{};
        VkExtent2D e{};
        generated.push_back(host.queueOut(VK_NULL_HANDLE, images, views, 3, &real, &e));
        assert(out.size() < in.size() && e.width == extent.width);
        assert(real == chain.Queued((size_t)(chain.shown++ % NpuHost::kFlights)).Handle());   // the oldest frame's picture
        out.push_back(in[out.size()]);
    }
}
static void run(int frames) {
    for (int i = 0; i < frames; i++) {
        take(true);
        assert(frame());
        gpu(1);
        usleep(300);
        take(false);
    }
}
static void drain() {
    gpu(1000);
    for (int i = 0; i < 2000 && out.size() < in.size(); i++) { take(false); usleep(500); }
    assert(out == in && !host.queueReady(true));
}

static void order() {
    run(200);
    drain();
    for (size_t i = 0; i < generated.size(); i++) assert(generated[i] == (i < 2 ? 0u : 2u));
    for (size_t i = 1; i < numbers.size(); i++) assert(numbers[i] == numbers[i - 1] + 1);
    uint64_t answers = 0;
    assert(NpuHost::answerFd() >= 0 && read(NpuHost::answerFd(), &answers, sizeof answers) == sizeof answers && answers > 0);
    for (int i = 0; i < 5; i++) assert(frame());
    assert(!frame());   // five on their way, and no more
    gpu(2);
    for (int i = 0; i < 100; i++) { take(false); usleep(500); }
    assert(out.size() >= 201 && out.size() <= 202);   // the third has no inputs yet
    drain();
}

/* A failed answer: no game frame is lost, and frames go on without generated ones until the engine is there again. */
static void late() {
    run(20);
    failNext = 1;
    openable = 0;
    run(20);
    drain();
    assert(generated.back() == 0);
    const int before = opened;
    assert(frame() && host.queueReady(false));   // nothing to wait for
    take(false);
    openable = 1;
    usleep(3100000);   // the worker asks for the engine again after three seconds
    run(10);
    drain();
    assert(opened == before + 1 && generated.back() == 2);
}

/* A failed answer while the worker already has the next frame and waits for its inputs: the worker hands the failed answer over
 * before that wait, and the compositor does not wait for it either. */
static void stuck() {
    run(20);
    drain();
    failNext = 1;
    assert(frame());
    // Once the worker waits for the first frame's inputs, the second frame is handed to it at once.
    for (int i = 0; i < 2000 && !waiting[lastFence]; i++) usleep(500);
    assert(waiting[lastFence]);
    assert(frame());
    gpu(1);
    // Well short of the worker's wait for the second frame's inputs (kInputsMs, 500 ms).
    const auto until = std::chrono::steady_clock::now() + std::chrono::milliseconds(250);
    while (!host.queueReady(false) && std::chrono::steady_clock::now() < until) usleep(500);
    assert(host.queueReady(false));
    const auto before = std::chrono::steady_clock::now();
    take(false);
    assert(std::chrono::steady_clock::now() - before < std::chrono::milliseconds(100));
    assert(out.size() == in.size() - 1);   // the failed frame, and not the next one, whose inputs are not there yet
    assert(generated.back() == 0);
    drain();
    assert(generated.back() == 0);
}

/* x2, the next frame posted before the last is answered: each gets its own motion, not the next one's. */
static void motion() {
    lsfg_npu_pipe* p = lsfg_npu_pipe_new(nullptr);
    lsfg_npu_pipe_set_connect(p, lsfg_npu_local_open, nullptr);
    static std::vector<uint8_t> mips(64 * 32);
    static std::vector<uint16_t> images[2][LSFG_NPU_IMAGES];
    lsfg_npu_xfer x[2]{};
    for (int k = 0; k < 2; k++) {
        for (int l = 0; l < LSFG_NPU_LEVELS; l++) {
            x[k].w[l] = std::max(1u, 64u >> l);
            x[k].h[l] = std::max(1u, 32u >> l);
            x[k].mip[l] = mips.data();
        }
        x[k].ow = 16;
        x[k].oh = 8;
        for (int i = 0; i < LSFG_NPU_IMAGES; i++) {
            images[k][i].resize(16 * 8 * 4);
            x[k].mot[0][i] = images[k][i].data();
        }
    }
    assert(lsfg_npu_pipe_service(p, &x[0], 1, nullptr, nullptr, nullptr) && lsfg_npu_pipe_start(p));
    lsfg_npu_pipe_post(p, 0, 1, &x[1], 0, 1000, 0, 1);
    for (uint32_t n = 1; n <= 300; n++) {
        while (!lsfg_npu_pipe_room(p)) usleep(20);
        lsfg_npu_pipe_post(p, 0, n + 1, &x[(n + 1) % 2], 0, 1000, 0, 1);
        lsfg_npu_answer a{};
        assert(lsfg_npu_pipe_join(p, &a) && a.sets == (n < 3 ? 0 : 1));
        if (a.sets) for (uint16_t v : images[n % 2][0]) assert(lsfg_npu_half_to(v) == (float)n);
        lsfg_npu_pipe_mot_release(p, 0);
    }
    lsfg_npu_answer final{};
    assert(lsfg_npu_pipe_join(p, &final) && final.sets == 1);
    for (uint16_t v : images[1][0]) assert(lsfg_npu_half_to(v) == 301.0f);
    lsfg_npu_pipe_mot_release(p, 0);
    lsfg_npu_pipe_close(p);
}

/* LSFG 4: the host starts again with its chain, for a flow whose levels round up. */
static void lsfg4Chain(bool linear = false) {
    host.detach();
    chain.UseLsfg4(66, 38);
    if (linear) {
        chain.EnableLinearQueued();
        mipBase = 0x40;
    }
    host.ensure(&chain, extent, shaders, VK_FORMAT_R8G8B8A8_UNORM);
    assert(host.queues());
}
/* Shows `frames` more frames: each generated pair is made from its own frame's 11 images, copied once. */
static void lsfg4Run(int frames) {
    const size_t first = out.size();
    for (int i = 0; i < frames; i++) {
        assert(frame());
        gpu(1);
        for (int t = 0; t < 2000 && !host.queueReady(false); t++) usleep(200);
        uint32_t offered = 0;
        assert(host.queuePeek(false, nullptr, &offered));
        const int before = pictures, passes = chain.queuedGenCalls;
        take(false);
        assert(out.size() == first + (size_t)i + 1 && offered == generated.back());
        assert(generated.back() == (i == 0 ? 0u : planned));
        assert(chain.queuedGenCalls == passes + (int)generated.back());
        assert(pictures == before + (generated.back() ? LSFG_NPU_L4_OUTS : 0));
        for (int k = 0; generated.back() && k < LSFG_NPU_L4_OUTS; k++) assert(pictured[k] == answerByte(numbers.back(), k));
    }
}
static void lsfg4() {
    lsfg4Chain();
    lsfg4Run(20);
    planned = 1;
    clockMs += 300;   // a pause: the history begins anew
    lsfg4Run(20);
    planned = 3;
    clockMs += 300;
    lsfg4Run(20);
    assert(toBufferCalls == 60 * lsfg_npu_l4_levels(66, 38));
    assert(models == std::vector<uint32_t>{LSFG_NPU_MODEL_4});
    planned = 2;
    run(100);   // several on their way at once
    drain();
    assert(generated.back() == 2);
}
static void lsfg4_linear() {
    lsfg4Chain(true);
    lsfg4Run(20);
    assert(toBufferCalls == 0);
}
static void lsfg4_waited() {
    const VkImage images[3]{};
    const VkImageView views[3]{};
    lsfg4Chain();
    canQueue = 0;
    for (int i = 0; i < 20; i++) {
        const int before = pictures;
        const uint32_t ng = 1 + (uint32_t)i % 3;   // the number each frame asked for, not the next one's
        const uint32_t shown = host.frame(VK_NULL_HANDLE, VK_NULL_HANDLE, count++, ng, true, false, images, views, 3, ++serial);
        assert(shown == (i < 3 ? shown : 1 + (uint32_t)(i - 1) % 3));
        assert(pictures == before + (shown ? LSFG_NPU_L4_OUTS : 0));
        for (int k = 0; shown && k < LSFG_NPU_L4_OUTS; k++) assert(pictured[k] == answerByte(numbers.back(), k));
        host.frameDone();
        clockMs += 16;
    }
    host.release();
}
static void lsfg4_switch() {
    run(10);
    drain();
    assert(generated.back() == 2 && pictures == 0);
    lsfg4Chain();
    chain.shown = in.size();
    lsfg4Run(10);
    assert((models == std::vector<uint32_t>{LSFG_NPU_MODEL_3, LSFG_NPU_MODEL_4}));
}
static void lsfg4_refused() {
    char why[192];
    host.setFlowPercent(80);
    helloResult = LSFG_NPU_READY_FLOW_MEMORY;
    assert(!frame());
    assert(NpuHost::probe("/dsp", "/params", why, sizeof why, 80, false) == LSFG_NPU_FAIL_FLOW_MEMORY);
    lsfg4Chain();
    assert(NpuHost::probe("/dsp", "/params", why, sizeof why, 80, true) == NpuHost::kIdle);
    helloResult = 1;
    chain.shown = in.size();
    run(10);
    assert(NpuHost::probe("/dsp", "/params", why, sizeof why, 80, true) == LSFG_NPU_LOCAL_OK);
    drain();
    assert(generated.back() == 2);
}
static void lsfg4_tier1() {
    advertiseTier2 = 1;
    advertiseBacteria = 1;
    host.setHudHold(true);
    lsfg4Chain();
    lsfg4Run(10);
    assert(!host.t2Supported(extent) && t2Runs == 0 && bacT1Calls == 0 && computeDispatches == 0);
}
static void lsfg4_shape() {
    host.detach();
    chain.UseLsfg4(66, 38);
    chain.motion[10].extent.width++;
    host.ensure(&chain, extent, shaders, VK_FORMAT_R8G8B8A8_UNORM);
    assert(!host.queues() && !frame());
    assert(said("the motion images have another size") == 1);
}
static void lsfg4_dll() {
    char why[192];
    char dir[] = "/tmp/lsfg-npu-dll-XXXXXX";
    assert(mkdtemp(dir));
    const std::string lsfg = std::string(dir) + "/lsfg", dll = lsfg + "/Lossless.dll", params = lsfg + "/npu/params";
    assert(mkdir(lsfg.c_str(), 0700) == 0);
    FILE* f = std::fopen(dll.c_str(), "w");
    assert(f && std::fclose(f) == 0);
    assert(NpuHost::probe("/dsp", params.c_str(), why, sizeof why, 0, false) == NpuHost::kDllRefused);
    assert(NpuHost::probe("/dsp", params.c_str(), why, sizeof why, 0, true) == LSFG_NPU_LOCAL_OK);
    unlink(dll.c_str());
    rmdir(lsfg.c_str());
    rmdir(dir);
}

/* The game stood still: what it showed last is old, and the engine's history begins anew. */
static void standstill() {
    run(10);
    drain();
    const size_t before = numbers.size();
    clockMs += 300;
    run(10);
    drain();
    assert(numbers[before] > numbers[before - 1] + 1 && generated[generated.size() - 10] == 0 && generated.back() == 2);
}

/* Frame generation goes off: what is on its way is given up, and a later start begins its history anew. */
static void off() {
    run(10);
    frame(); frame(); frame();
    gpu(1000);
    host.release();
    assert(!host.queueReady(true));
    chain.shown = in.size();
    out = in;
    const size_t before = numbers.size();
    run(10);
    drain();
    assert(numbers[before] > numbers[before - 1] + 1 && generated[generated.size() - 10] == 0 && generated.back() == 2);
    const uint32_t drops = chain.queueDrops;
    host.detach();
    assert(settles > 0 && chain.queueDrops == drops + 1);
}

/* Frames that cannot be queued in between: neither order is left waiting for the other. */
static void between() {
    const VkImage images[3]{};
    const VkImageView views[3]{};
    size_t first = 0;
    run(10);
    for (int round = 0; round < 7; round++) {
        frame(); frame();
        gpu(1000);
        for (int i = 0; i < 8; i++) {
            host.frame(VK_NULL_HANDLE, VK_NULL_HANDLE, count++, planned, true, false, images, views, 3, ++serial);
            assert(!host.queueReady(true));
            if (round % 2 == 0 || i < 7) host.frameDone();   // the last one may be given up before it is shown
        }
        chain.shown = in.size();
        out = in;
        first = generated.size();
        run(10);
    }
    drain();
    assert(generated[first] == 0 && generated[first + 1] == 0);   // no answer is left over from the other order
    assert(generated.back() == 2);
}

/* An engine that does not open: the switch's row is told so once it has had the time to, and asks again later. */
static void unopened() {
    char why[192];
    host.setFlowPercent(80);
    helloResult = 0;
    assert(!frame());
    NpuHost::gameChanged();
    appliedGame = requestedGame;
    helloResult = LSFG_NPU_READY_FLOW_MEMORY;
    assert(!frame());
    assert(NpuHost::probe("/dsp", "/params", why, sizeof why, 80) == NpuHost::kBusy);
    host.release();
    assert(!frame());
    assert(NpuHost::probe("/dsp", "/params", why, sizeof why, 80) == LSFG_NPU_FAIL_FLOW_MEMORY);
    clockMs += 11000;
    NpuHost::gameChanged();
    assert(NpuHost::probe("/dsp", "/params", why, sizeof why, 80) == NpuHost::kBusy);
    host.release();
    assert(!frame());  // The old game retries before the compositor applies the new profile.
    assert(NpuHost::probe("/dsp", "/params", why, sizeof why, 80) == NpuHost::kBusy);
    appliedGame = requestedGame;
    assert(NpuHost::probe("/dsp", "/params", why, sizeof why, 80) == NpuHost::kBusy);
    host.release();
    assert(!frame());
    assert(NpuHost::probe("/dsp", "/params", why, sizeof why, 80) == LSFG_NPU_FAIL_FLOW_MEMORY);
    assert(std::strstr(why, "80%") && std::strstr(why, "0x7f02"));
    assert(!frame());   // still in backoff
    assert(NpuHost::probe("/dsp", "/params", why, sizeof why, 80) == LSFG_NPU_FAIL_FLOW_MEMORY);
    assert(NpuHost::probe("/dsp", "/params", why, sizeof why, 60) == NpuHost::kBusy);
    assert(NpuHost::probe("/dsp", "/params", why, sizeof why) == NpuHost::kBusy);
    clockMs += 11000;
    assert(NpuHost::probe("/dsp", "/params", why, sizeof why) == LSFG_NPU_LOCAL_FAILED);
    assert(std::strstr(why, "not opened") && !std::strstr(why, "0x7f02"));
    assert(NpuHost::probe("/dsp", "/params", why, sizeof why, 60) == NpuHost::kBusy);
    assert(NpuHost::probe("/dsp", "/params", why, sizeof why, 80) == LSFG_NPU_FAIL_FLOW_MEMORY);
    host.setFlowPercent(60);
    assert(NpuHost::probe("/dsp", "/params", why, sizeof why, 60) == NpuHost::kBusy);
    clockMs += 11000;
    assert(NpuHost::probe("/dsp", "/params", why, sizeof why, 60) == LSFG_NPU_LOCAL_FAILED);
    host.release();
    assert(NpuHost::probe("/dsp", "/params", why, sizeof why, NpuHost::kCapabilityOnly) == LSFG_NPU_LOCAL_OK);
    assert(NpuHost::probe("/dsp", "/params", why, sizeof why, 60) == NpuHost::kIdle);
    helloResult = -1;
    assert(!frame());
    assert(NpuHost::probe("/dsp", "/params", why, sizeof why, 60) == NpuHost::kBusy);
    host.release();
    helloResult = 1;
    openable = 0;
    assert(!frame());
    assert(NpuHost::probe("/dsp", "/params", why, sizeof why) == NpuHost::kBusy);
    clockMs += 9000;
    assert(NpuHost::probe("/dsp", "/params", why, sizeof why) == NpuHost::kBusy);
    clockMs += 2000;
    assert(NpuHost::probe("/dsp", "/params", why, sizeof why) == LSFG_NPU_LOCAL_FAILED && std::strstr(why, "not opened"));
    openable = 1;
    host.release();
    assert(NpuHost::probe("/dsp", "/params", why, sizeof why) == LSFG_NPU_LOCAL_OK);
    run(10);
    drain();
    assert(NpuHost::probe("/dsp", "/params", why, sizeof why, NpuHost::kCapabilityOnly) == NpuHost::kBusy);
    assert(NpuHost::probe("/dsp", "/params", why, sizeof why) == LSFG_NPU_LOCAL_OK);
}

/* No Lossless.dll: the row answers for the NPU alone, and LSFG's own row says that Lossless Scaling is needed. */
static void nodll() {
    char why[192];
    assert(NpuHost::probe("/dsp", "/nowhere/lsfg/npu/params", why, sizeof why) == LSFG_NPU_LOCAL_OK);
    char dir[] = "/tmp/lsfg-npu-dll-XXXXXX";
    assert(mkdtemp(dir));
    const std::string lsfg = std::string(dir) + "/lsfg", dll = lsfg + "/Lossless.dll";
    assert(mkdir(lsfg.c_str(), 0700) == 0);
    FILE* f = std::fopen(dll.c_str(), "w");
    assert(f && std::fclose(f) == 0);
    assert(NpuHost::probe("/dsp", (lsfg + "/npu/params").c_str(), why, sizeof why) == NpuHost::kDllRefused);
    unlink(dll.c_str());
    rmdir(lsfg.c_str());
    rmdir(dir);
}

/* More images than the panel has refreshes are never asked for, and no fewer than one a game frame. */
static void fit() {
    const float refresh = 120.0f;
    for (float game : {30.0f, 40.0f, 43.0f, 50.0f, 60.0f, 90.0f, 120.0f, 144.0f})
        for (uint32_t want : {1u, 2u, 3u}) {
            double images = 0;
            for (int i = 0; i < 6000; i++) {
                const uint32_t n = host.fitRefresh(want, refresh / game);
                assert(n <= want);
                images += n + 1;
            }
            const double most = std::min((double)(want + 1), refresh / game * 1.03), each = images / 6000;
            assert(each <= std::max(1.0, most) + 0.04 && each >= std::max(1.0, most) - 0.04);
        }
    // a menu far faster than the panel, then the game: its images are there within a second
    for (int i = 0; i < 12000; i++) assert(host.fitRefresh(2, refresh / 200.0f) == 0);
    uint32_t images = 0;
    for (int i = 0; i < 50; i++) images += host.fitRefresh(2, refresh / 50.0f) + 1;
    assert(images >= 115);
    assert(host.fitRefresh(2, 0.0f) == 2 && host.fitRefresh(0, 1.0f) == 0);
}

/* Tier 1: LSFG_NPU_PLAN_F16 zero-conversion, direct-compose (queuedImage skips copy), direct ring (no queueOut copy), queuePeek, detach forget. */
static void t1_direct() {
    advertiseF16 = 1;
    // Prime queueMade_ with frame 0 (first frame builds queue).
    assert(frame());
    gpu(1);
    // Take frame 0 before the loop, so that each queueOut below returns the frame queued just before it. A fixed sleep
    // here let frame 0 come out inside the loop when the worker ran late (9 of 12 runs under CPU load).
    for (int w = 0; w < 10000 && out.size() < in.size(); w++) { take(false); usleep(500); }
    assert(out.size() == in.size());
    // Now queueMade_ is true and service is connected -> queuedImage returns next Queued(k)!
    copyImageCalls = 0;
    chain.queuedGenCalls = 0;
    for (int i = 0; i < 6; i++) {
        VkImage qimg = host.queuedImage(extent, VK_FORMAT_R8G8B8A8_UNORM);
        assert(qimg != VK_NULL_HANDLE);
        const uint64_t n = count++;
        clockMs += 16;
        assert(host.queueFrame(VK_NULL_HANDLE, qimg, n, planned, true, 3, ++serial));
        in.push_back(n);
        gpu(1);
        for (int w = 0; w < 10000 && !host.queueReady(false); w++) usleep(500);
        VkExtent2D pe{};
        uint32_t pngen = 99;
        assert(host.queuePeek(false, &pe, &pngen) && pe.width == extent.width && pe.height == extent.height);
        // Peeking again must be idempotent (does not pop!).
        uint32_t pngen2 = 77;
        assert(host.queuePeek(false, &pe, &pngen2) && pngen2 == pngen);
        const VkImage images[3]{};
        const VkImageView views[3]{};
        VkImage real{};
        VkExtent2D e{};
        const uint32_t gn = host.queueOut(VK_NULL_HANDLE, images, views, 3, &real, &e);
        assert(gn == pngen);
        assert(real == qimg);
        out.push_back(n);
        generated.push_back(gn);
    }
    // Zero VkCmdCopyImage calls for all 6 direct-compose + direct-ring frames!
    assert(copyImageCalls == 0);
    assert(chain.queuedGenCalls > 0);
    assert(generated.back() == 2);
    forgotImages = 0;
    forgotList.clear();
    host.detach();
    assert(forgotImages == (int)NpuHost::kFlights);
}

/* Tier 1: linear host-cached R8 mipmaps skip vkCmdCopyImageToBuffer completely. */
static void linear_mips() {
    advertiseF16 = 1;
    chain.EnableLinearQueued();
    toBufferCalls = 0;
    run(10);
    drain();
    assert(toBufferCalls == 0);
    assert(generated.back() == 2);
}

/* Tier 2: submit -> worker acquire_out -> take (x2 and x3) -> forget_fd. */
struct T2Pool {
    int outFds[4];
    int nextOut;
    int acquired, aborted;
    uint32_t lastW, lastH;
    int lastWant;
};
static int mockAcquire(void* ctx, uint32_t w, uint32_t h, int want, lsfg_npu_t2_buf* out) {
    auto* pool = static_cast<T2Pool*>(ctx);
    pool->lastW = w;
    pool->lastH = h;
    pool->lastWant = want;
    for (int i = 0; i < want; i++) {
        out[i] = {};
        out[i].fd = pool->outFds[(pool->nextOut++) % 4];
        out[i].stride = w * 4;
        out[i].size = w * h * 4;
        out[i].slot_id = i;
        out[i].handle = (void*)(uintptr_t)(0x1000 + i);
    }
    pool->acquired += want;
    return want;
}
static void mockAbort(void* ctx, const lsfg_npu_t2_buf*, int n) {
    static_cast<T2Pool*>(ctx)->aborted += n;
}

static void tier2() {
    advertiseF16 = 1;
    advertiseTier2 = 1;
    T2Pool pool{};
    for (int i = 0; i < 4; i++) { pool.outFds[i] = open("/dev/null", O_RDONLY | O_CLOEXEC); assert(pool.outFds[i] >= 0); }
    lsfg_npu_t2_cb cb{&pool, mockAcquire, mockAbort};
    host.setT2Callbacks(&cb);
    assert(host.t2Supported(extent));

    int inFds[6];
    for (int i = 0; i < 6; i++) { inFds[i] = open("/dev/null", O_RDONLY | O_CLOEXEC); assert(inFds[i] >= 0); }
    std::vector<int> ngens;
    for (int i = 0; i < 8; i++) {
        lsfg_npu_t2_buf inBuf{};
        inBuf.fd = inFds[i % 6];
        inBuf.stride = extent.width * 4;
        inBuf.size = extent.width * extent.height * 4;
        inBuf.slot_id = i % 6;
        inBuf.handle = (void*)(uintptr_t)(0x2000 + i);
        const VkFence f = vkp_pass_queue();
        clockMs += 16;
        assert(host.t2Submit(&inBuf, f, extent, 2, ++serial));
        gpu(1);
        NpuHost::T2Done done{};
        for (int w = 0; w < 400 && !host.t2Take(false, &done); w++) usleep(500);
        assert(done.real.handle == inBuf.handle && done.extent.width == extent.width && done.realReady);
        ngens.push_back(done.ngen);
    }
    assert(ngens[0] == 0 && ngens[1] == 0 && ngens[2] == 2 && ngens.back() == 2);
    assert(t2Maps > 0 && t2Runs > 0);
    for (int i = 0; i < 6; i++) host.t2ForgetFd(inFds[i]);
    for (int i = 0; i < 4; i++) host.t2ForgetFd(pool.outFds[i]);
    for (int w = 0; w < 200 && t2Unmaps < t2Maps; w++) usleep(1000);
    assert(t2Unmaps == t2Maps);
    for (int i = 0; i < 6; i++) close(inFds[i]);
    for (int i = 0; i < 4; i++) close(pool.outFds[i]);
}

/* Tier 2 pre-rotation: portrait (h x w) outputs, real_rot slot on warm-up and steady-state, cleared on AGAIN, aborted on drop. */
static void tier2_rot() {
    advertiseF16 = 1;
    advertiseTier2 = 1;
    T2Pool pool{};
    for (int i = 0; i < 4; i++) { pool.outFds[i] = open("/dev/null", O_RDONLY | O_CLOEXEC); assert(pool.outFds[i] >= 0); }
    lsfg_npu_t2_cb cb{&pool, mockAcquire, mockAbort};
    host.setT2Callbacks(&cb);
    host.setT2Rot(1);
    assert(host.t2Supported(extent));

    int inFds[6];
    for (int i = 0; i < 6; i++) { inFds[i] = open("/dev/null", O_RDONLY | O_CLOEXEC); assert(inFds[i] >= 0); }
    for (int i = 0; i < 6; i++) {
        lsfg_npu_t2_buf inBuf{inFds[i % 6], extent.width * 4, extent.width * extent.height * 4, i % 6, (void*)(uintptr_t)(0x4000 + i)};
        const VkFence f = vkp_pass_queue();
        clockMs += 16;
        assert(host.t2Submit(&inBuf, f, extent, 2, ++serial));
        gpu(1);
        NpuHost::T2Done done{};
        for (int w = 0; w < 400 && !host.t2Take(false, &done); w++) usleep(500);
        assert(done.realReady && done.outRot == 1 && done.realRot.slot_id >= 0);
        assert(pool.lastW == extent.height && pool.lastH == extent.width);
        assert(t2LastOutRot == 1 && t2LastRealRotSlot >= 1);
        if (i < 2) {
            assert(done.ngen == 0 && pool.lastWant == 1 && done.realRot.slot_id == 0);
        } else {
            assert(done.ngen == 2 && pool.lastWant == 3 && done.realRot.slot_id == 2);
            assert(t2AgainRealRotSlot == -1);
        }
    }
    // Verify t2Drop aborts both generated slots and realRot.
    lsfg_npu_t2_buf inBuf{inFds[0], extent.width * 4, extent.width * extent.height * 4, 0, (void*)(uintptr_t)0x4099};
    const int beforeAbort = pool.aborted;
    clockMs += 16;
    assert(host.t2Submit(&inBuf, vkp_pass_queue(), extent, 2, ++serial));
    gpu(1);
    host.t2Drop();
    assert(pool.aborted == beforeAbort + 3);
    host.setT2Rot(0);
    for (int i = 0; i < 6; i++) close(inFds[i]);
    for (int i = 0; i < 4; i++) close(pool.outFds[i]);
}

/* Tier 2: transport timeout (-1) reconnects without disabling Tier 2; matching refusal (0) disables Tier 2 and leaves Tier 1 on the same session. */
static void tier2_fallback() {
    advertiseF16 = 1;
    advertiseTier2 = 1;
    T2Pool pool{};
    for (int i = 0; i < 4; i++) { pool.outFds[i] = open("/dev/null", O_RDONLY | O_CLOEXEC); assert(pool.outFds[i] >= 0); }
    lsfg_npu_t2_cb cb{&pool, mockAcquire, mockAbort};
    host.setT2Callbacks(&cb);
    assert(host.t2Supported(extent));

    int inFd = open("/dev/null", O_RDONLY | O_CLOEXEC);
    assert(inFd >= 0);
    lsfg_npu_t2_buf inBuf{inFd, extent.width * 4, extent.width * extent.height * 4, 0, (void*)(uintptr_t)0x3000};

    // Retired session (-2) reconnects without latching Tier 2 refusal or charging the MAP-timeout cooldown.
    goneT2Map = 1;
    const int beforeGoneOpens = opened;
    VkFence f = vkp_pass_queue();
    clockMs += 16;
    assert(host.t2Submit(&inBuf, f, extent, 1, ++serial));
    gpu(1);
    NpuHost::T2Done done{};
    for (int w = 0; w < 400 && !host.t2Take(false, &done); w++) usleep(500);
    assert(done.real.handle == inBuf.handle && done.realReady && done.ngen == 0);
    usleep(3100000);
    assert(host.t2Supported(extent));
    assert(opened == beforeGoneOpens + 1);

    // Single transient MAP timeout (-1) reconnects and allows Tier 2 recovery on the next connection.
    timeoutT2Map = 1;
    const int beforeTimeoutOpens = opened;
    f = vkp_pass_queue();
    clockMs += 16;
    assert(host.t2Submit(&inBuf, f, extent, 1, ++serial));
    gpu(1);
    done = {};
    for (int w = 0; w < 400 && !host.t2Take(false, &done); w++) usleep(500);
    assert(done.real.handle == inBuf.handle && done.realReady && done.ngen == 0);
    usleep(3100000);   // pipe retries after its 3 s backoff following a transport drop
    assert(host.t2Supported(extent));
    assert(opened == beforeTimeoutOpens + 1);

    // Second consecutive MAP timeout enters cooldown so Tier 1 runs on the replacement connection.
    timeoutT2Map = 1;
    f = vkp_pass_queue();
    clockMs += 16;
    assert(host.t2Submit(&inBuf, f, extent, 1, ++serial));
    gpu(1);
    done = {};
    for (int w = 0; w < 400 && !host.t2Take(false, &done); w++) usleep(500);
    assert(done.real.handle == inBuf.handle && done.realReady && done.ngen == 0);
    usleep(3100000);
    assert(!host.t2Supported(extent));
    run(6);
    drain();
    assert(generated.back() == 2);
    // After the 30 s cooldown expires, Tier 2 is eligible again.
    clockMs += 31000;
    assert(host.t2Supported(extent));

    // Matching FAIL refusal (0) disables Tier 2 and keeps Tier 1 alive on the SAME session!
    refuseT2Map = 1;
    f = vkp_pass_queue();
    clockMs += 16;
    assert(host.t2Submit(&inBuf, f, extent, 1, ++serial));
    gpu(1);
    done = {};
    for (int w = 0; w < 400 && !host.t2Take(false, &done); w++) usleep(500);
    assert(done.real.handle == inBuf.handle && done.realReady && done.ngen == 0);
    assert(!host.t2Supported(extent));
    const int beforeOpens = opened;
    run(8);
    drain();
    assert(opened == beforeOpens && generated.back() == 2);
    close(inFd);
    for (int i = 0; i < 4; i++) close(pool.outFds[i]);
}

/* A file of its own, as each DMA-BUF is. */
static int ownFile() {
    char path[] = "/tmp/droiddeck-t2-XXXXXX";
    const int fd = mkstemp(path);
    assert(fd >= 0);
    unlink(path);
    return fd;
}
static uint64_t inodeOf(int fd) {
    struct stat st{};
    assert(fstat(fd, &st) == 0);
    return (uint64_t)st.st_ino;
}
/* The service was asked to map this file since the `from`th map (a freed file's inode number can come back). */
static bool mappedSince(int from, uint64_t ino) {
    const int n = std::min(mappedN.load(), 512);
    for (int i = from; i < n; i++)
        if (mappedFiles[i] == ino) return true;
    return false;
}
/* One Tier 2 frame in the buffer `fd`, handed over and taken back. Returns its generated frames. */
static int t2Frame(int fd) {
    lsfg_npu_t2_buf b{};
    b.fd = fd;
    b.stride = extent.width * 4;
    b.size = extent.width * extent.height * 4;
    b.handle = (void*)(uintptr_t)(0x4000 + fd);
    const VkFence f = vkp_pass_queue();
    clockMs += 16;
    count++;   // a game frame, as Tier 1's frames count them
    assert(host.t2Submit(&b, f, extent, 2, ++serial));
    gpu(1);
    NpuHost::T2Done done{};
    for (int w = 0; w < 400 && !host.t2Take(false, &done); w++) usleep(500);
    assert(done.real.handle == b.handle && done.realReady);
    return done.ngen;
}
/* The compositor frees the buffer behind `fd` (it forgets the fd first) and the number then names another file, as a
 * sync fence's would. Returns that file's inode. */
static uint64_t freeAndReuse(int fd) {
    host.t2ForgetFd(fd);
    const int other = ownFile();
    const uint64_t ino = inodeOf(other);
    assert(dup2(other, fd) == fd);
    close(other);
    return ino;
}

/* Tier 2 takes its previous frame only from the Tier 2 frame just before it. On a device, after Tier 1 frames, a Tier 2
 * frame sent the number of a buffer freed in between, by then another file, and its map was refused. */
static void tier2_history() {
    advertiseF16 = 1;
    advertiseTier2 = 1;
    T2Pool pool{};
    for (int i = 0; i < 4; i++) pool.outFds[i] = ownFile();
    lsfg_npu_t2_cb cb{&pool, mockAcquire, mockAbort};
    host.setT2Callbacks(&cb);
    assert(host.t2Supported(extent));
    int fds[4];
    for (int& fd : fds) fd = ownFile();

    // Three Tier 2 frames build the history: the third generates.
    t2Frame(fds[0]);
    t2Frame(fds[1]);
    assert(t2Frame(fds[2]) == 2);

    // The last Tier 2 frame's buffer is freed before the next: that one has no previous frame, and the freed buffer's
    // number is not sent.
    const uint64_t other1 = freeAndReuse(fds[2]);
    int from = mappedN;
    assert(t2Frame(fds[3]) == 0);
    assert(!mappedSince(from, other1));
    t2Frame(fds[0]);
    assert(t2Frame(fds[1]) == 2);   // the history builds again

    // The same with a Tier 1 frame between (the order a launch with frame generation already on produces).
    run(1);
    const uint64_t other2 = freeAndReuse(fds[1]);
    from = mappedN;
    assert(t2Frame(fds[0]) == 0);
    assert(!mappedSince(from, other2));
    t2Frame(fds[3]);
    assert(t2Frame(fds[0]) == 2);

    for (int fd : fds) close(fd);
    for (int i = 0; i < 4; i++) close(pool.outFds[i]);
}

/* One Tier 2 frame in a buffer the engine has not mapped yet, whose map is refused. */
static void t2RefusedFrame() {
    const int fd = ownFile();
    refuseT2Map = 1;
    assert(t2Frame(fd) == 0);
    refuseT2Map = 0;
    assert(!host.t2Supported(extent));
    host.t2ForgetFd(fd);
    close(fd);
}

/* A refused map gives Tier 1 for 30 s, then 60, then 90, with good Tier 2 frames between them, and after four refusals
 * in one engine session Tier 1 until the next session, which starts clean. */
static void tier2_refusals() {
    advertiseF16 = 1;
    advertiseTier2 = 1;
    T2Pool pool{};
    for (int i = 0; i < 4; i++) pool.outFds[i] = ownFile();
    lsfg_npu_t2_cb cb{&pool, mockAcquire, mockAbort};
    host.setT2Callbacks(&cb);
    int fds[3];
    for (int& fd : fds) fd = ownFile();

    for (int n = 1; n <= 3; n++) {
        assert(host.t2Supported(extent));
        for (int fd : fds) t2Frame(fd);
        t2RefusedFrame();
        clockMs += 30000.0 * n - 1000;
        assert(!host.t2Supported(extent));
        clockMs += 2000;
    }
    assert(host.t2Supported(extent));
    for (int fd : fds) t2Frame(fd);
    t2RefusedFrame();
    clockMs += 600000;
    assert(!host.t2Supported(extent));

    // A new engine session: Tier 2 again, and its first refusal waits 30 s.
    const int before = opened;
    failNext = 1;
    run(5);
    drain();
    usleep(3100000);   // the worker asks for the engine again after three seconds
    run(10);
    drain();
    assert(opened == before + 1);
    assert(host.t2Supported(extent));
    t2RefusedFrame();
    clockMs += 31000;
    assert(host.t2Supported(extent));

    for (int fd : fds) close(fd);
    for (int i = 0; i < 4; i++) close(pool.outFds[i]);
}

/* The chain's flow levels (and the motion images that go with them) as DroidDeck makes them, at its 80 % flow scale. */
static void flowAt80(VkExtent2D e) {
    const uint32_t w = e.width * 4 / 5, h = e.height * 4 / 5;
    for (auto& set : chain.flow)
        for (uint32_t i = 0; i < 7; i++) set[i].extent = {std::max(1u, w >> i), std::max(1u, h >> i)};
    for (auto& m : chain.motion) m.extent = {((w + 1) / 2 + 1) / 2, ((h + 1) / 2 + 1) / 2};
}

/* Tier 2 DSP frame-budget gate: 2-, 4- and 6-HVX across 1080p/720p/540p, x2/x3/x4, 60/90/120 Hz, flow at 80 %. */
static void tier2_budget() {
    advertiseF16 = 1;
    advertiseTier2 = 1;
    T2Pool pool{};
    lsfg_npu_t2_cb cb{&pool, mockAcquire, mockAbort};
    host.setT2Callbacks(&cb);

    const VkExtent2D e1080{1920, 1080}, e720{1280, 720}, e540{960, 540};

    // 2-HVX DSP: thread count must NOT be clamped up to 4; 720p x2 @ 120 Hz exceeds budget (19.5 ms > 13.3 ms).
    advertiseThreads = 2;
    host.detach();
    flowAt80(e720);
    host.ensure(&chain, e720, shaders, VK_FORMAT_R8G8B8A8_UNORM);
    host.configureBudget(2, 0, 120.0f);
    assert(!host.t2Supported(e720));

    // 4-HVX (Snapdragon 8 Gen 2): 1080p x2 @ 120 Hz and x3 @ 120 Hz stay on Tier 1, while 1080p x2 @ 60 Hz
    // (20.8 ms <= 26.7 ms), 720p x2/x3 @ 120 Hz (9.9 / 18.6 ms), and 540p up to x4 @ 120 Hz use Tier 2;
    // 720p x4 @ 120 Hz (27.3 ms > 26.7 ms) stays on Tier 1. Where a size's costs are above the per-call floors
    // (9.08 ms a frame call, 7.58 ms a further call), the estimate and its refusal line are what they were.
    advertiseThreads = 4;
    host.detach();
    flowAt80(e1080);
    host.ensure(&chain, e1080, shaders, VK_FORMAT_R8G8B8A8_UNORM);
    host.configureBudget(3, 0, 120.0f);
    assert(!host.t2Supported(e1080));
    host.configureBudget(2, 0, 120.0f);
    assert(!host.t2Supported(e1080));
    assert(said("Tier 2 DSP estimate 20.8 ms exceeds 13.3 ms frame budget (1920x1080 x2 @ 120 Hz, 4 HVX); using Tier 1") == 1);
    host.configureBudget(2, 0, 60.0f);
    assert(host.t2Supported(e1080));
    host.configureBudget(2, 60, 120.0f);   // target cap 60 fps on 120 Hz panel fits Tier 2 at 1080p
    assert(host.t2Supported(e1080));

    host.detach();
    flowAt80(e720);
    host.ensure(&chain, e720, shaders, VK_FORMAT_R8G8B8A8_UNORM);
    host.configureBudget(2, 0, 120.0f);
    assert(host.t2Supported(e720));
    host.configureBudget(3, 0, 120.0f);
    assert(host.t2Supported(e720));
    // Portrait pre-rotation adds ~1.0 ms at 720p x3: still fits 120 Hz (19.6 <= 20.0 ms), but exceeds a tight 124 Hz
    // budget (19.35 ms) where landscape (18.6 ms) fits.
    host.setT2Rot(1);
    assert(host.t2Supported(e720));
    host.configureBudget(3, 0, 124.0f);
    assert(!host.t2Supported(e720));
    host.setT2Rot(0);
    assert(host.t2Supported(e720));
    host.configureBudget(4, 0, 120.0f);
    assert(!host.t2Supported(e720));
    assert(said("Tier 2 DSP estimate 27.3 ms exceeds 26.7 ms frame budget (1280x720 x4 @ 120 Hz, 4 HVX); using Tier 1") == 1);

    // 540p: both calls at their floors, 9.08 + (x - 2) * 7.58 ms, in landscape and in portrait.
    host.detach();
    flowAt80(e540);
    host.ensure(&chain, e540, shaders, VK_FORMAT_R8G8B8A8_UNORM);
    host.configureBudget(3, 0, 120.0f);   // 16.7 ms against 20.0 ms
    assert(host.t2Supported(e540));
    host.configureBudget(4, 0, 120.0f);   // 24.2 ms against 26.7 ms (23.8 to 25.1 ms measured on the Thor)
    assert(host.t2Supported(e540));
    host.setT2Rot(1);
    assert(host.t2Supported(e540));
    // ... which a 144 Hz panel's x4 has no room for (22.2 ms): the costs alone said 15.9 ms (16.7 portrait)
    host.configureBudget(4, 0, 144.0f);
    assert(!host.t2Supported(e540));
    assert(said("Tier 2 DSP estimate 24.2 ms exceeds 22.2 ms frame budget (960x540 x4 @ 144 Hz, 4 HVX, portrait rot); using Tier 1") == 1);
    host.setT2Rot(0);
    assert(!host.t2Supported(e540));
    assert(said("Tier 2 DSP estimate 24.2 ms exceeds 22.2 ms frame budget (960x540 x4 @ 144 Hz, 4 HVX); using Tier 1") == 1);
    // A 2-HVX DSP's costs at 540p are above the floors, which are not scaled by the thread count: x3 @ 120 Hz is
    // 21.3 ms of 20.0 with the floors and without them.
    advertiseThreads = 2;
    host.detach();
    flowAt80(e540);
    host.ensure(&chain, e540, shaders, VK_FORMAT_R8G8B8A8_UNORM);
    host.configureBudget(3, 0, 120.0f);
    assert(!host.t2Supported(e540));
    assert(said("Tier 2 DSP estimate 21.3 ms exceeds 20.0 ms frame budget (960x540 x3 @ 120 Hz, 2 HVX); using Tier 1") == 1);
    advertiseThreads = 4;

    // 6-HVX (Snapdragon 8 Gen 3 / 8 Elite): 720p x3 @ 120 Hz and 1080p x2 @ 60/90 Hz use Tier 2;
    // 1080p x2/x3 @ 120 Hz stay Tier 1.
    advertiseThreads = 6;
    host.detach();
    flowAt80(e720);
    host.ensure(&chain, e720, shaders, VK_FORMAT_R8G8B8A8_UNORM);
    host.configureBudget(3, 0, 120.0f);
    assert(host.t2Supported(e720));

    host.detach();
    flowAt80(e1080);
    host.ensure(&chain, e1080, shaders, VK_FORMAT_R8G8B8A8_UNORM);
    host.configureBudget(2, 0, 60.0f);
    assert(host.t2Supported(e1080));
    host.configureBudget(2, 0, 90.0f);
    assert(host.t2Supported(e1080));
    host.configureBudget(2, 0, 120.0f);
    assert(!host.t2Supported(e1080));
    host.configureBudget(3, 0, 120.0f);
    assert(!host.t2Supported(e1080));
}

/* Tier 1 BacterIA HUD hold: zero Vulkan shaders/dispatches/DSP calls when off; live toggle on/off without DSP restart. */
static void hud_hold_t1() {
    advertiseF16 = 1;
    advertiseBacteria = 1;
    shaderModulesCreated = 0;
    computeDispatches = 0;
    bacT1Calls = 0;
    bacT1Resets = 0;

    // Off by default: zero shaders created, zero compute dispatches, zero BacterIA RPCs.
    run(6);
    drain();
    assert(generated.back() == 2);
    assert(shaderModulesCreated == 0 && computeDispatches == 0 && bacT1Calls == 0);

    // Enable live mid-session without tearing down the DSP connection.
    const int beforeOpens = opened;
    host.setHudHold(true);
    const VkImage outImgs[3]{(VkImage)0x501, (VkImage)0x502, (VkImage)0x503};
    const VkImageView outViews[3]{(VkImageView)0x601, (VkImageView)0x602, (VkImageView)0x603};
    for (int i = 0; i < 8; i++) {
        while (host.queueReady(true)) {
            VkImage real{};
            VkExtent2D e{};
            generated.push_back(host.queueOut(VK_NULL_HANDLE, outImgs, outViews, 3, &real, &e));
            out.push_back(in[out.size()]);
            chain.shown++;
        }
        assert(frame());
        gpu(1);
        usleep(300);
    }
    gpu(1000);
    for (int w = 0; w < 2000 && out.size() < in.size(); w++) {
        while (host.queueReady(false)) {
            VkImage real{};
            VkExtent2D e{};
            generated.push_back(host.queueOut(VK_NULL_HANDLE, outImgs, outViews, 3, &real, &e));
            out.push_back(in[out.size()]);
            chain.shown++;
        }
        usleep(500);
    }
    assert(out == in);
    assert(opened == beforeOpens);
    assert(shaderModulesCreated == 2);
    assert(bacT1Calls >= 6 && bacT1Resets >= 1);
    assert(computeDispatches >= 12);   // pack on submit + blend on generated frames
    assert(generated.back() == 2);

    // Turn off live mid-session: RPCs and compute dispatches stop immediately.
    host.setHudHold(false);
    const int bacAfterOn = bacT1Calls.load();
    const int dispAfterOn = computeDispatches;
    run(6);
    drain();
    assert(opened == beforeOpens);
    assert(bacT1Calls.load() == bacAfterOn);
    assert(computeDispatches == dispAfterOn);
    assert(generated.back() == 2);

    // Oversized frame (3840x2160 needs 2,592,000 B > service capacity): must skip allocation, pack dispatch, and RPC.
    host.detach();
    const VkExtent2D e4k{3840, 2160};
    host.ensure(&chain, e4k, shaders, VK_FORMAT_R8G8B8A8_UNORM);
    host.setHudHold(true);
    shaderModulesCreated = 0;
    computeDispatches = 0;
    bacT1Calls = 0;
    in.clear();
    out.clear();
    generated.clear();
    for (int i = 0; i < 6; i++) {
        while (host.queueReady(true)) {
            VkImage real{};
            VkExtent2D e{};
            generated.push_back(host.queueOut(VK_NULL_HANDLE, outImgs, outViews, 3, &real, &e));
            assert(e.width == e4k.width && e.height == e4k.height);
            out.push_back(in[out.size()]);
        }
        assert(frame());
        gpu(1);
        usleep(300);
    }
    gpu(1000);
    for (int w = 0; w < 2000 && out.size() < in.size(); w++) {
        while (host.queueReady(false)) {
            VkImage real{};
            VkExtent2D e{};
            generated.push_back(host.queueOut(VK_NULL_HANDLE, outImgs, outViews, 3, &real, &e));
            assert(e.width == e4k.width && e.height == e4k.height);
            out.push_back(in[out.size()]);
        }
        usleep(500);
    }
    assert(out == in);
    assert(generated.back() == 2);
    assert(shaderModulesCreated == 0 && computeDispatches == 0 && bacT1Calls == 0);
}

/* Tier 2 BacterIA HUD hold: sets TFG_DO_BACTERIA live without DSP restart and accounts for BacterIA in Tier 2 budget. */
static void hud_hold_t2() {
    advertiseF16 = 1;
    advertiseTier2 = 1;
    advertiseBacteria = 1;
    advertiseThreads = 4;
    T2Pool pool{};
    for (int i = 0; i < 4; i++) pool.outFds[i] = ownFile();
    lsfg_npu_t2_cb cb{&pool, mockAcquire, mockAbort};
    host.setT2Callbacks(&cb);
    assert(host.t2Supported(extent));

    int fds[4];
    for (int& fd : fds) fd = ownFile();

    // Off: TFG_DO_BACTERIA must stay clear.
    host.setHudHold(false);
    t2Frame(fds[0]);
    t2Frame(fds[1]);
    assert(t2Frame(fds[2]) == 2);
    assert((t2LastFlags.load() & TFG_DO_BACTERIA) == 0);

    // On live: TFG_DO_BACTERIA must be set without reopening the DSP session.
    const int beforeOpens = opened;
    host.setHudHold(true);
    assert(t2Frame(fds[3]) == 2);
    assert((t2LastFlags.load() & TFG_DO_BACTERIA) != 0);
    assert(opened == beforeOpens);

    // Budget gate with HUD hold ON vs OFF (flow at 80%).
    const VkExtent2D e1080{1920, 1080}, e720{1280, 720}, e540{960, 540};
    host.detach();
    flowAt80(e720);
    host.ensure(&chain, e720, shaders, VK_FORMAT_R8G8B8A8_UNORM);
    host.configureBudget(3, 0, 120.0f);
    host.setHudHold(false);
    assert(host.t2Supported(e720));   // 18.6 <= 20.0 ms on 4-HVX
    host.setHudHold(true);
    assert(!host.t2Supported(e720));  // 21.5 > 20.0 ms -> drops to Tier 1 on 4-HVX
    host.configureBudget(2, 0, 120.0f);
    assert(host.t2Supported(e720));   // 12.3 <= 13.3 ms stays Tier 2

    host.detach();
    flowAt80(e1080);
    host.ensure(&chain, e1080, shaders, VK_FORMAT_R8G8B8A8_UNORM);
    host.configureBudget(2, 0, 60.0f);
    assert(host.t2Supported(e1080));  // 26.1 <= 26.7 ms stays Tier 2

    host.detach();
    flowAt80(e540);
    host.ensure(&chain, e540, shaders, VK_FORMAT_R8G8B8A8_UNORM);
    host.configureBudget(3, 0, 120.0f);
    assert(host.t2Supported(e540));   // 12.5 <= 20.0 ms
    host.configureBudget(4, 0, 120.0f);
    assert(host.t2Supported(e540));   // 17.8 <= 26.7 ms

    // 6-HVX fits 720p x3 @ 120 Hz even with HUD hold ON (14.4 <= 20.0 ms).
    advertiseThreads = 6;
    host.detach();
    flowAt80(e720);
    host.ensure(&chain, e720, shaders, VK_FORMAT_R8G8B8A8_UNORM);
    host.configureBudget(3, 0, 120.0f);
    assert(host.t2Supported(e720));

    for (int fd : fds) close(fd);
    for (int i = 0; i < 4; i++) close(pool.outFds[i]);
}

/* A service that offers Tier 2 but not BacterIA (its slot 0 did not map). With the HUD hold on, no call of a frame asks
 * for BacterIA work, and the budget leaves the hold's cost out: dispatch and budget go by the same offer. */
static void hud_hold_t2_unoffered() {
    advertiseF16 = 1;
    advertiseTier2 = 1;
    advertiseBacteria = 0;
    advertiseThreads = 4;
    T2Pool pool{};
    for (int i = 0; i < 4; i++) pool.outFds[i] = ownFile();
    lsfg_npu_t2_cb cb{&pool, mockAcquire, mockAbort};
    host.setT2Callbacks(&cb);
    host.setHudHold(true);
    assert(host.t2Supported(extent));

    int fds[3];
    for (int& fd : fds) fd = ownFile();
    t2Frame(fds[0]);
    t2Frame(fds[1]);
    t2FlagsSeen = 0;
    assert(t2Frame(fds[2]) == 2);
    assert((t2FlagsSeen.load() & TFG_DO_GENERATE) != 0);
    assert((t2FlagsSeen.load() & TFG_DO_BACTERIA) == 0);

    // The budget agrees: 1280x720 x3 at 120 Hz on 4 HVX is 18.6 ms without the hold, under 20.0 (21.5 with it).
    const VkExtent2D e720{1280, 720};
    host.detach();
    flowAt80(e720);
    host.ensure(&chain, e720, shaders, VK_FORMAT_R8G8B8A8_UNORM);
    host.configureBudget(3, 0, 120.0f);
    assert(host.t2Supported(e720));

    for (int fd : fds) close(fd);
    for (int i = 0; i < 4; i++) close(pool.outFds[i]);
}

int main(int argc, char** argv) {
    assert(argc == 2);
    const std::string name = argv[1];
    vkd.WaitForFences = waitFences; vkd.CreateBuffer = createBuffer; vkd.DestroyBuffer = destroyBuffer;
    vkd.GetBufferMemoryRequirements = requirements; vkd.AllocateMemory = allocate; vkd.FreeMemory = freeMemory;
    vkd.BindBufferMemory = bind; vkd.MapMemory = map; vkd.UnmapMemory = unmap; vkd.CmdPipelineBarrier = barrier;
    vkd.CmdCopyImage = copyImage; vkd.CmdCopyImageToBuffer = toBuffer; vkd.CmdCopyBufferToImage = toImage;
    vkd.CreateShaderModule = createShaderModule; vkd.DestroyShaderModule = destroyShaderModule;
    vkd.CreateDescriptorSetLayout = createDsl; vkd.DestroyDescriptorSetLayout = destroyDsl;
    vkd.CreatePipelineLayout = createPipelineLayout; vkd.DestroyPipelineLayout = destroyPipelineLayout;
    vkd.CreateComputePipelines = createComputePipelines; vkd.DestroyPipeline = destroyPipeline;
    vkd.CreateDescriptorPool = createDescriptorPool; vkd.DestroyDescriptorPool = destroyDescriptorPool;
    vkd.AllocateDescriptorSets = allocateDescriptorSets; vkd.UpdateDescriptorSets = updateDescriptorSets;
    vkd.CreateSampler = createSampler; vkd.DestroySampler = destroySampler;
    vkd.CmdBindPipeline = cmdBindPipeline; vkd.CmdBindDescriptorSets = cmdBindDescriptorSets;
    vkd.CmdDispatch = cmdDispatch;
    host.init(device);
    if (name == "disabled") {
        host.configure(false, "/dsp", "/params");
        assert(!host.enabled() && !host.queues() && supportedAsked == 0 && NpuHost::answerFd() < 0 && !host.queueReady(true));
        return 0;
    }
    host.configure(true, "/dsp", "/params");
    host.ensure(&chain, extent, shaders, VK_FORMAT_R8G8B8A8_UNORM);
    assert(host.queues());
    if (name == "order") order();
    else if (name == "late") late();
    else if (name == "stuck") stuck();
    else if (name == "pause") standstill();
    else if (name == "motion") motion();
    else if (name == "off") off();
    else if (name == "between") between();
    else if (name == "fit") fit();
    else if (name == "unopened") unopened();
    else if (name == "nodll") nodll();
    else if (name == "lsfg4") lsfg4();
    else if (name == "lsfg4_linear") lsfg4_linear();
    else if (name == "lsfg4_waited") lsfg4_waited();
    else if (name == "lsfg4_switch") lsfg4_switch();
    else if (name == "lsfg4_refused") lsfg4_refused();
    else if (name == "lsfg4_tier1") lsfg4_tier1();
    else if (name == "lsfg4_shape") lsfg4_shape();
    else if (name == "lsfg4_dll") lsfg4_dll();
    else if (name == "t1_direct") t1_direct();
    else if (name == "linear_mips") linear_mips();
    else if (name == "tier2") tier2();
    else if (name == "tier2_rot") tier2_rot();
    else if (name == "tier2_fallback") tier2_fallback();
    else if (name == "tier2_history") tier2_history();
    else if (name == "tier2_refusals") tier2_refusals();
    else if (name == "tier2_budget") tier2_budget();
    else if (name == "hud_hold_t1") hud_hold_t1();
    else if (name == "hud_hold_t2") hud_hold_t2();
    else if (name == "hud_hold_t2_unoffered") hud_hold_t2_unoffered();
    else return 2;
    return 0;
}
