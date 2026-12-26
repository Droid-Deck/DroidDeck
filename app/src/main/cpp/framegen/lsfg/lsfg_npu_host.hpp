// SPDX-License-Identifier: GPL-3.0-or-later

// The LSFG chain with its motion estimation on the Hexagon compute DSP: LSFG 3.1's alpha, beta, gamma and delta, or all of
// LSFG 4 between its pyramid and its generated frame. Only the flow inputs (mipmaps, the pyramid) and the generate pass stay
// on the GPU. The engine runs on a thread of this process (npu/lsfg_npu_local.h) and
// is reached through the worker of npu/lsfg_npu_pipe.h; this class owns the buffers between the GPU and plain memory and
// the order of the frames. All of it runs on the compositor's thread.
//
// A frame for the display layer is queued (queueFrame): its picture and flow inputs go to the GPU on their own, the engine
// takes them when they are there, and when it has answered queueOut records what is shown for the frame, the frames
// generated before it and then its own picture. Up to five frames are on their way at once and leave in the order they
// came in. Nothing here waits for the GPU while there is room for another frame. While the engine does not answer, frames
// keep their place in the queue and are shown as they are.
//
// A frame that cannot be queued (HDR, the swapchain path, no memory for the queue) goes through frame(), one game frame
// late: its flow inputs go to the engine when the compositor's wait for its GPU work ends, and when the next frame arrives
// the frames generated before it are shown, then the frame itself.
//
// LSFG 3.1 answers with a set of images for each generated frame. LSFG 4's one set serves every frame generated between the
// same two game frames.
//
// A frame the engine has no answer for is shown without a generated one; the GPU's own flow passes never run in its place.
#pragma once

#include <cstddef>
#include <cstdint>

#include "lsfg_bacteria_vk.hpp"
#include "lsfg_common.hpp"

extern "C" {
#include "npu/lsfg_npu_pipe.h"
}

namespace lsfg {

class LsfgChain;
class LsfgShaders;

class NpuHost {
public:
    NpuHost() = default;
    ~NpuHost();
    NpuHost(const NpuHost&) = delete;
    NpuHost& operator=(const NpuHost&) = delete;

    // Asks the engine whether this process can run it, from any thread but the compositor's: it opens a session on
    // the DSP, which takes tens of milliseconds.
    // Returns the engine's lsfg_npu_local_state with its one-line reason, or kBusy without asking while an engine of
    // this process is open or opening: a probe must not run beside it. An engine that has not opened for 10 s is
    // LSFG_NPU_LOCAL_FAILED.
    static constexpr int kBusy = -1;
    static constexpr int kDllRefused = -3;
    // A positive liveFlow reads only the active pipeline. It never starts a DSP session.
    static constexpr int kIdle = -4;
    // The pipeline may engage between a live idle answer and the drawer's capability probe.
    static constexpr int kCapabilityOnly = -1;
    static int probe(const char* dspDir, const char* paramsDir, char* reason, size_t n, int liveFlow = 0, bool lsfg4 = false);
    static void gameChanged();
    void setFlowPercent(int percent);

    void init(const Device& device) { device_ = &device; }
    void configure(bool on, const char* dspDir, const char* paramsDir);
    void setHudHold(bool on);
    bool hudHold() const { return hudHold_; }
    void configureBudget(uint32_t multiplier, uint32_t targetRate, float refreshHz);
    bool enabled() const;

    // The flow size the engine offered for a chain of this size that asked for `asked` ({0, 0}: none)
    VkExtent2D fit(VkExtent2D extent, VkExtent2D asked) const;
    void ensure(LsfgChain* chain, VkExtent2D extent, const LsfgShaders& shaders, VkFormat format) {
        if (chain_ == chain || refused_ == chain) return;
        shaders_ = &shaders;
        format_ = format;
        if (!attach(chain, extent)) refused_ = chain;
    }
    void forgetTargets() { bacVk_.forgetTargets(); }
    // False when the GPU may still use the chain: then its owner must not destroy it.
    bool detach();
    void release();
    uint32_t genCap();

    // The places of the queue, one more than the frames that can be on their way (VKP_QUEUE_FRAMES).
    static constexpr uint64_t kFlights = 6;
    // Frames of this session are queued wherever they can be.
    bool queues() const;
    // Returns the next queued NPU picture VkImage for direct composition at extent/format, or VK_NULL_HANDLE.
    VkImage queuedImage(VkExtent2D extent, VkFormat format) const;
    // The generated frames to ask for when a game frame has `room` panel refreshes (0: not known).
    uint32_t fitRefresh(uint32_t planned, float room);
    // Takes a frame in, or returns false when it has to go through frame().
    bool queueFrame(VkCommandBuffer cmd, VkImage source, uint64_t count, uint32_t planned, bool warm, uint32_t capacity,
                    uint32_t serial);
    // The oldest frame on its way has its answer. With `makeRoom` a full queue counts as well, and queueOut then waits.
    bool queueReady(bool makeRoom);
    // Peeks the oldest ready queued frame's dimensions and generated count WITHOUT popping it.
    bool queuePeek(bool makeRoom, VkExtent2D* extent, uint32_t* ngen);
    // Records the frames generated before the oldest frame into images[0 ..] and returns their number; *real is that
    // frame's own picture, in GENERAL.
    uint32_t queueOut(VkCommandBuffer cmd, const VkImage* images, const VkImageView* views, uint32_t capacity,
                      VkImage* real, VkExtent2D* extent);
    // The frames on their way are given up: none of them is shown. `why` is for the log (nullptr: not logged).
    void queueDrop(const char* why);
    // Readable when the engine has answered (-1 before there is an engine to answer).
    static int answerFd();

    // Tier 2: unified DSP mipmaps + flow + generate -> direct linear RGBA8 AHB scanout.
    struct T2Done {
        VkExtent2D extent{};
        int ngen{};
        int outRot{};
        bool realReady{true};
        lsfg_npu_t2_buf gen[LSFG_NPU_GENS]{};
        lsfg_npu_t2_buf real{};
        lsfg_npu_t2_buf realRot{-1, 0, 0, -1, nullptr};
    };
    void setT2Callbacks(const lsfg_npu_t2_cb* cb);
    void setT2Rot(int rot);
    bool t2Supported(VkExtent2D extent);
    bool t2Submit(const lsfg_npu_t2_buf* in, VkFence gpuFence, VkExtent2D extent, uint32_t planned, uint32_t serial);
    bool t2Take(bool makeRoom, T2Done* out);
    void t2ForgetFd(int fd);
    void t2Drop();
    static constexpr int kT2MaxRefusals = 4;   // refused Tier 2 maps in one engine session before Tier 1 until the next

    // A frame that is not queued: `count` is this frame's number, `planned` the generated frames the pacer wants for it
    // (shown with the next frame). Records the frames generated between count - 2 and count - 1 into images[0 ..], this frame's
    // copy into the chain and the read-back of its flow inputs, and leaves frame count - 1 in `source`. Returns the
    // number of images to show before `source`.
    uint32_t frame(VkCommandBuffer cmd, VkImage source, uint64_t count, uint32_t planned, bool warm, bool target,
                   const VkImage* images, const VkImageView* views, uint32_t capacity, uint32_t serial);
    // The frame's GPU work has completed: its flow inputs are readable.
    void frameDone();

private:
    struct Mem {
        VkBuffer buffer{VK_NULL_HANDLE};
        VkDeviceMemory memory{VK_NULL_HANDLE};
        uint8_t* map{};
        VkDeviceSize size{};
    };
    struct RpcmemImport {
        int srcFd{-1};
        uint64_t connId{0};
        VkBuffer buffer{VK_NULL_HANDLE};
        VkDeviceMemory memory{VK_NULL_HANDLE};
        VkDeviceSize size{};
        bool tried{};
        bool ok{};
    };
    bool makeMem(Mem& m, VkDeviceSize size, VkBufferUsageFlags usage);
    void freeMem(Mem& m);
    bool tryImportRpcmem(int memFd, uint64_t connId, VkDeviceSize size);
    void freeRpcmem();
    bool hasInputs() const;
    bool attach(LsfgChain* chain, VkExtent2D extent);
    bool bacFitsService();
    bool ensureBacNonQueued();
    bool ensureBacQueued();
    bool engineReady();
    bool makeQueue();
    bool queueFull() const { return queueIn_ - queueOut_ >= kFlights - 1; }
    void queueFeed();
    void takeOwed();
    void queueBare();
    void letGo();
    bool t2Full() const { return t2In_ - t2Out_ >= kFlights - 1; }
    void t2Feed();
    void t2Bare();
    bool lsfg4() const { return x_.model == LSFG_NPU_MODEL_4; }
    void setMip(lsfg_npu_xfer& x, int level, const uint8_t* data, uint32_t stride) const;
    void setMotion(lsfg_npu_xfer& x, uint8_t* out) const;
    // The frames that can be generated from an answer to a frame that asked for `asked`.
    uint32_t generated(const lsfg_npu_answer& a, int asked) const;
    void readMips(VkCommandBuffer cmd, int flight = -1);
    void writeMotion(VkCommandBuffer cmd, uint32_t generation, VkBuffer from);
    void writeMotionDirect(VkCommandBuffer cmd, VkBuffer from, const lsfg_npu_msg* layout);
    void copyFrame(VkCommandBuffer cmd, VkImage from, VkImageLayout fromOld, VkAccessFlags fromAccess,
                   VkImage to, VkImageLayout toOld, VkAccessFlags toAccess);
    void quiesce();
    void idle(bool wanted, const char* why);

    const Device* device_{};
    bool on_{};

    LsfgChain* chain_{};
    LsfgChain* refused_{};
    VkExtent2D extent_{};
    Mem in_{}, out_{}, bacIn_{}, bacOut_{};
    RpcmemImport rpcMem_{};
    LsfgBacteriaVk bacVk_{};
    bool hudHold_{};
    bool bacTried_{};
    bool bacWasOn_{};
    bool bacSkipLogged_{};
    VkDeviceSize inSize_{};
    // The exchange buffers' images: the flow inputs and a set of what the engine answers with; rows in texels.
    int levels_{}, images_{};
    uint32_t mipRow_[LSFG_NPU_LEVELS]{}, motRow_[LSFG_NPU_L4_OUTS]{};
    VkDeviceSize mipOff_[LSFG_NPU_LEVELS]{}, motOff_[LSFG_NPU_GENS][LSFG_NPU_L4_OUTS]{};
    lsfg_npu_xfer x_{};

    VkExtent2D fit_{}, fitFor_{}, fitAsked_{};

    bool inside_{}, insideAsked_{};
    bool pending_{}, pendingAsked_{};
    uint64_t pendingCount_{};
    int pendingNg_{1}, insideNg_{1};
    int idle_{}, idleTold_{};

    uint32_t lastSerial_{}, skip_{};
    double postMs_{};
    int breaks_{};

    // The queue's ring. The GPU runs everything in the order it was sent, and the engine writes a frame's motion only after
    // it was given that frame's inputs, so what a frame used is free when its place comes round again.
    struct Flight {
        uint64_t count{};
        uint64_t number{};   // as the engine is told it, with the gaps noticed until then
        int generations{1};
        bool asked{};
        bool bare{};         // the engine has no part in it
        double sentMs{};
        Mem in{}, out{}, bacIn{}, bacOut{};
        lsfg_npu_xfer x{};
    };
    Flight flight_[kFlights]{};
    uint64_t queueIn_{}, queuePosted_{}, queueOut_{};   // frames taken in, given to the worker, and taken out, ever
    int owed_{};                                        // answers the worker still owes
    bool failed_{};                                     // an answer failed: the engine is let go when none is owed
    bool queueMade_{}, queueRefused_{}, queuedLast_{};
    int quiet_{};
    float room_{};
    const LsfgShaders* shaders_{};
    VkFormat format_{};

    // Tier 2 direct linear AHB ring.
    // A buffer's fd is the compositor's: it frees the buffer, and the number can then name another file, while a flight
    // still holds it. So a flight also keeps the file the number named when it was handed over.
    struct FileId {
        uint64_t dev{}, ino{};
    };
    struct T2Flight {
        lsfg_npu_t2_buf in{};
        lsfg_npu_t2_buf prev{};
        FileId inFile{}, prevFile{};
        bool hasPrev{};
        uint64_t number{};
        int generations{1};
        bool bare{};
        VkExtent2D extent{};
        double sentMs{};
    };
    T2Flight t2Flight_[kFlights]{};
    lsfg_npu_t2_cb t2Cb_{};
    uint64_t t2In_{}, t2Posted_{}, t2Out_{}, t2Count_{};
    int t2Owed_{};
    // t2Last_: the frame before was a Tier 2 frame; t2Break_ says why it is not (null: an ordinary start).
    bool t2Failed_{}, t2Refused_{}, t2Last_{};
    const char* t2Break_{};
    uint64_t t2Restarts_{};
    void t2EndHistory(const char* why);
    void t2NoteRefusal();
    int t2MapTimeouts_{}, t2MapRefusals_{};
    double t2CooldownUntilMs_{}, t2RefusedUntilMs_{};
    uint64_t t2ConnId_{};   // the READY connection the refusal state above belongs to
    int flowPercent_{100};
    uint32_t budgetMult_{2};
    uint32_t budgetTarget_{};
    float budgetRefreshHz_{};
    VkExtent2D t2BudgetLoggedExt_{};
    uint32_t t2BudgetLoggedNgen_{};
    int t2BudgetLoggedHz_{};
    int t2BudgetLoggedThreads_{};
    int t2OutRot_{};
    int t2BudgetLoggedRot_{-1};
    int t2BudgetLoggedHudHold_{-1};
};

}
