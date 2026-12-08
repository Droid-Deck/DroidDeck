/* The queue of lsfg_npu_host.cpp with the engine's real worker (lsfg_npu_pipe.c), a service that answers here, and a GPU whose
 * fences the cases signal. test_lsfg_npu_queue.py puts the small classes below in the place of the LSFG chain's headers. */
#include "lsfg_npu_host.hpp"

#include <sys/stat.h>
#include <unistd.h>

#include <atomic>
#include <cassert>
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <vector>

#include "lsfg_chain.hpp"
#include "lsfg_shaders.hpp"
#include "lsfg_vkd.h"
extern "C" {
#include "npu/lsfg_npu_local.h"
}

using namespace lsfg;

/* ---------- the GPU ---------- */
static constexpr int kPlaces = 6;
static std::atomic<int> signalled[kPlaces + 1], waiting[kPlaces + 1];
static uint64_t sent, finished;
static int supported = 1, supportedAsked, canQueue = 1, settles, lastFence;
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
extern "C" {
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
void droiddeck_log(const char*, const char*, ...) {}
}
static VkResult waitFences(VkDevice, uint32_t, const VkFence* f, VkBool32, uint64_t ns) {
    const int i = (int)(uintptr_t)*f;
    waiting[i]++;
    for (uint64_t t = 0; !signalled[i] && t < ns; t += 100000) usleep(100);
    waiting[i]--;
    return signalled[i] ? VK_SUCCESS : VK_TIMEOUT;
}
static VkResult createBuffer(VkDevice, const VkBufferCreateInfo* i, const VkAllocationCallbacks*, VkBuffer* b) {
    *b = (VkBuffer)(uintptr_t)(i->size + 1);
    return VK_SUCCESS;
}
static void destroyBuffer(VkDevice, VkBuffer, const VkAllocationCallbacks*) {}
static void requirements(VkDevice, VkBuffer b, VkMemoryRequirements* r) { *r = {(VkDeviceSize)(uintptr_t)b, 1, 1}; }
static VkResult allocate(VkDevice, const VkMemoryAllocateInfo* i, const VkAllocationCallbacks*, VkDeviceMemory* m) {
    *m = (VkDeviceMemory)std::malloc(i->allocationSize);
    return VK_SUCCESS;
}
static void freeMemory(VkDevice, VkDeviceMemory m, const VkAllocationCallbacks*) { std::free((void*)m); }
static VkResult bind(VkDevice, VkBuffer, VkDeviceMemory, VkDeviceSize) { return VK_SUCCESS; }
static VkResult map(VkDevice, VkDeviceMemory m, VkDeviceSize, VkDeviceSize, VkMemoryMapFlags, void** p) { *p = (void*)m; return VK_SUCCESS; }
static void unmap(VkDevice, VkDeviceMemory) {}
static void barrier(VkCommandBuffer, VkPipelineStageFlags, VkPipelineStageFlags, VkDependencyFlags, uint32_t,
                    const VkMemoryBarrier*, uint32_t, const VkBufferMemoryBarrier*, uint32_t, const VkImageMemoryBarrier*) {}
static void copyImage(VkCommandBuffer, VkImage, VkImageLayout, VkImage, VkImageLayout, uint32_t, const VkImageCopy*) {}
static void toBuffer(VkCommandBuffer, VkImage, VkImageLayout, VkBuffer, uint32_t, const VkBufferImageCopy*) {}
static void toImage(VkCommandBuffer, VkBuffer, VkImage, VkImageLayout, uint32_t, const VkBufferImageCopy*) {}
namespace lsfg { LsfgVkDispatch vkd; }

/* ---------- the service ---------- */
struct lsfg_npu {
    lsfg_npu_msg layout;
    uint8_t* mem;
    uint32_t ts;
};
static std::atomic<int> failNext, opened, openable{1};
static std::vector<uint32_t> numbers;   // the frames' numbers as the service was told them
static uint32_t history;
extern "C" {
void lsfg_npu_local_config_init(lsfg_npu_local_config* c) { std::memset(c, 0, sizeof *c); }
int lsfg_npu_local_probe(const lsfg_npu_local_config*, lsfg_npu_local_status* s) {
    std::memset(s, 0, sizeof *s);
    return s->state = LSFG_NPU_LOCAL_OK;
}
int lsfg_npu_local_check_dll(const lsfg_npu_local_config*, char*, size_t) { return 0; }   // every Lossless.dll is refused
lsfg_npu* lsfg_npu_local_open(void*, uint32_t w, uint32_t h) {
    if (!openable) return nullptr;
    auto* n = new lsfg_npu{};
    lsfg_npu_msg& l = n->layout;
    uint32_t off = 0;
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
    l.status = 4 | 8 | 16;
    n->mem = new uint8_t[off]();
    opened++;
    return n;
}
int lsfg_npu_ready(lsfg_npu*) { return 1; }
void lsfg_npu_offer(const lsfg_npu*, uint32_t* w, uint32_t* h) { *w = *h = 0; }
const lsfg_npu_msg* lsfg_npu_layout(const lsfg_npu* n) { return &n->layout; }
uint8_t* lsfg_npu_mem(const lsfg_npu* n) { return n->mem; }
int lsfg_npu_send_ts(lsfg_npu* n, uint32_t plan, uint32_t frame, uint32_t ts, uint32_t, uint32_t) {
    n->ts = ts;
    if (plan == LSFG_NPU_PLAN_AGAIN) return 1;
    assert(numbers.empty() || frame > numbers.back());
    history = !numbers.empty() && frame == numbers.back() + 1 ? history + 1 : 1;
    numbers.push_back(frame);
    for (int i = 0; i < 3; i++) {   /* as early as a run can rewrite them */
        const lsfg_npu_region& r = n->layout.motion[i];
        std::fill_n(reinterpret_cast<uint16_t*>(n->mem + r.off), r.w * r.h * 4, (uint16_t)frame);
    }
    return 1;
}
int lsfg_npu_send_word(lsfg_npu* n, uint32_t plan, uint32_t frame, uint32_t a, uint32_t b) { return lsfg_npu_send_ts(n, plan, frame, 0, a, b); }
int lsfg_npu_recv(lsfg_npu* n, int, lsfg_npu_msg* done) {
    usleep(200);
    if (failNext.exchange(0)) return 0;
    done->status = n->ts;
    done->history = history;
    done->has_motion = history >= 2;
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
    assert(lsfg_npu_pipe_service(p, &x[0], 1, nullptr, nullptr) && lsfg_npu_pipe_start(p));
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

int main(int argc, char** argv) {
    assert(argc == 2);
    const std::string name = argv[1];
    vkd.WaitForFences = waitFences; vkd.CreateBuffer = createBuffer; vkd.DestroyBuffer = destroyBuffer;
    vkd.GetBufferMemoryRequirements = requirements; vkd.AllocateMemory = allocate; vkd.FreeMemory = freeMemory;
    vkd.BindBufferMemory = bind; vkd.MapMemory = map; vkd.UnmapMemory = unmap; vkd.CmdPipelineBarrier = barrier;
    vkd.CmdCopyImage = copyImage; vkd.CmdCopyImageToBuffer = toBuffer; vkd.CmdCopyBufferToImage = toImage;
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
    else return 2;
    return 0;
}
