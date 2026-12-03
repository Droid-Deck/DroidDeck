#pragma once
#include <EGL/eglext.h>
#include <GLES3/gl31.h>
#include <GLES2/gl2ext.h>
#include <android/hardware_buffer.h>
#include <cstdlib>
#include <stdexcept>
#include "xr_gpu_channel.h"

class QuestGpuFrames {
public:
    bool Start(const std::string &filename, EGLDisplay display) {
        const char *extensions = reinterpret_cast<const char *>(glGetString(GL_EXTENSIONS));
        const char *eglExtensions = eglQueryString(display, EGL_EXTENSIONS);
        if (!extensions || !eglExtensions || !strstr(extensions, "GL_EXT_external_buffer")
            || !strstr(eglExtensions, "EGL_ANDROID_get_native_client_buffer")) return false;
        storage_ = reinterpret_cast<PFNGLBUFFERSTORAGEEXTERNALEXTPROC>(eglGetProcAddress("glBufferStorageExternalEXT"));
        client_ = reinterpret_cast<PFNEGLGETNATIVECLIENTBUFFERANDROIDPROC>(eglGetProcAddress("eglGetNativeClientBufferANDROID"));
        if (strstr(extensions, "GL_OES_texture_view")) view_ = reinterpret_cast<PFNGLTEXTUREVIEWOESPROC>(eglGetProcAddress("glTextureViewOES"));
        else if (strstr(extensions, "GL_EXT_texture_view")) view_ = reinterpret_cast<PFNGLTEXTUREVIEWOESPROC>(eglGetProcAddress("glTextureViewEXT"));
        GLint major = 0, minor = 0;
        glGetIntegerv(GL_MAJOR_VERSION, &major); glGetIntegerv(GL_MINOR_VERSION, &minor);
        if (major > 3 || (major == 3 && minor >= 2))
            copy_ = reinterpret_cast<PFNGLCOPYIMAGESUBDATAOESPROC>(eglGetProcAddress("glCopyImageSubData"));
        else if (strstr(extensions, "GL_OES_copy_image"))
            copy_ = reinterpret_cast<PFNGLCOPYIMAGESUBDATAOESPROC>(eglGetProcAddress("glCopyImageSubDataOES"));
        else if (strstr(extensions, "GL_EXT_copy_image"))
            copy_ = reinterpret_cast<PFNGLCOPYIMAGESUBDATAOESPROC>(eglGetProcAddress("glCopyImageSubDataEXT"));
        if (!storage_ || !client_ || (!view_ && !copy_) || filename.size() >= sizeof(sockaddr_un::sun_path)) return false;
        const char *source = "#version 310 es\nlayout(local_size_x=8,local_size_y=8)in;"
            "layout(std430,binding=0)readonly buffer Source{uint pixels[];};"
            "layout(rgba8,binding=0)writeonly uniform highp image2D target;uniform bool bgra;uniform int firstRow,rows;"
            "void main(){ivec2 p=ivec2(gl_GlobalInvocationID.xy),size=imageSize(target);"
            "if(p.x>=size.x||p.y>=rows)return;vec4 value=unpackUnorm4x8(pixels[p.y*size.x+p.x]);p.y+=firstRow;"
            "imageStore(target,p,bgra?value.bgra:value);}";
        GLuint shader = glCreateShader(GL_COMPUTE_SHADER); glShaderSource(shader, 1, &source, nullptr); glCompileShader(shader);
        program_ = glCreateProgram(); glAttachShader(program_, shader); glLinkProgram(program_); glDeleteShader(shader);
        GLint linked{}; glGetProgramiv(program_, GL_LINK_STATUS, &linked);
        if (!linked) { Stop(); return false; }
        // Some GLES drivers expose texture views that do not share image-write results.
        views_ = view_ && TextureViewsWork();
        if (!views_ && !copy_) { Stop(); return false; }
        __android_log_print(ANDROID_LOG_INFO, "DroidDeckXR", "GPU sRGB path=%s", views_ ? "texture-view" : "image-copy");
        lock_ = open((filename + ".lock").c_str(), O_CREAT | O_RDWR | O_CLOEXEC | O_NOFOLLOW, 0600);
        struct stat status{};
        if (lock_ < 0 || fstat(lock_, &status) || !S_ISREG(status.st_mode) || status.st_uid != getuid()
            || flock(lock_, LOCK_EX | LOCK_NB)) { Stop(); return false; }
        if (lstat(filename.c_str(), &status) == 0) {
            if (!S_ISSOCK(status.st_mode) || status.st_uid != getuid() || unlink(filename.c_str())) { Stop(); return false; }
        } else if (errno != ENOENT) { Stop(); return false; }
        listener_ = socket(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
        sockaddr_un address{}; address.sun_family = AF_UNIX; strcpy(address.sun_path, filename.c_str());
        if (listener_ < 0 || bind(listener_, reinterpret_cast<sockaddr *>(&address), sizeof(address))) { Stop(); return false; }
        filename_ = filename;
        if (chmod(filename.c_str(), 0600) || listen(listener_, 2)) { Stop(); return false; }
        return true;
    }

    bool Take(DroidDeckXrFrameHeader &header, GLuint &texture) {
        if (listener_ < 0) return false;
        if (peer_ < 0) {
            peer_ = accept4(listener_, nullptr, nullptr, SOCK_CLOEXEC | SOCK_NONBLOCK);
            if (peer_ < 0) return false;
            if (!xr_frame_peer(peer_)) { Disconnect(); return false; }
            configured_ = false; deadline_ = xr_frame_now() + 2000000000LL;
        }
        pollfd ready{peer_, POLLIN, 0};
        if (poll(&ready, 1, 0) <= 0) {
            if (!configured_ && xr_frame_now() > deadline_) Disconnect();
            return false;
        }
        if (!(ready.revents & POLLIN)) { Disconnect(); return false; }
        if (!configured_) {
            XrGpuRequest request;
            if (!xr_gpu_receive(peer_, &request, sizeof(request)) || request.magic != XR_GPU_MAGIC
                || request.version != XR_GPU_VERSION) { Disconnect(); return false; }
            if (!xr_gpu_dimensions(request.width, request.height))
                throw std::runtime_error("XR GPU frame dimensions unsupported: " +
                    std::to_string(request.width) + "x" + std::to_string(request.height));
            Allocate(request.width, request.height);
            XrGpuPoolInfo info; info.width = width_; info.height = height_;
            for (unsigned index = 0; index < XR_GPU_SLOTS; index++) info.sizes[index] = sizes_[index];
            configured_ = xr_gpu_send(peer_, &info, sizeof(info), fds_.data(), fds_.size());
            for (int &fd : fds_) { if (fd >= 0) close(fd); fd = -1; }
            if (!configured_) Disconnect();
            return false;
        }
        XrGpuFrame frame;
        if (!xr_gpu_receive(peer_, &frame, sizeof(frame))) { Disconnect(); return false; }
        auto state = xr_gpu_frame_state(frame, width_, height_, lastFrame_, xr_frame_now());
        if (state == XrGpuFrameState::Invalid) {
            rejected_++; Disconnect(); return false;
        }
        lastFrame_ = frame.header.frame_id;
        if (state == XrGpuFrameState::Stale) {
            dropped_++;
            if (!xr_gpu_send(peer_, &frame.header.frame_id, sizeof(frame.header.frame_id))) Disconnect();
            return false;
        }
        if (!Output()) throw std::runtime_error("XR GPU source texture allocation failed: " +
            std::to_string(width_) + "x" + std::to_string(height_));
        glMemoryBarrier(GL_ALL_BARRIER_BITS);
        glUseProgram(program_);
        glUniform1i(glGetUniformLocation(program_, "bgra"), !!(frame.flags & XR_GPU_BGRA));
        glBindImageTexture(0, raw_, 0, GL_FALSE, 0, GL_WRITE_ONLY, GL_RGBA8);
        const uint64_t rowBytes = uint64_t(width_) * 4;
        for (uint32_t row = 0; row < height_; row += batchRows_) {
            const uint32_t rows = std::min(batchRows_, height_ - row);
            glBindBufferRange(GL_SHADER_STORAGE_BUFFER, 0, buffers_[frame.slot], row * rowBytes, rows * rowBytes);
            glUniform1i(glGetUniformLocation(program_, "firstRow"), row);
            glUniform1i(glGetUniformLocation(program_, "rows"), rows);
            glDispatchCompute((width_ + 7) / 8, (rows + 7) / 8, 1);
        }
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 0, 0);
        if (!views_ && frame.header.color_space == DROIDDECK_XR_COLOR_SRGB_RGBA8) {
            glMemoryBarrier(GL_TEXTURE_UPDATE_BARRIER_BIT);
            copy_(raw_, GL_TEXTURE_2D, 0, 0, 0, 0, srgb_, GL_TEXTURE_2D, 0, 0, 0, 0, width_, height_, 1);
        }
        glMemoryBarrier(GL_TEXTURE_FETCH_BARRIER_BIT | GL_SHADER_IMAGE_ACCESS_BARRIER_BIT);
        glFinish();
        const GLenum error = glGetError();
        if (error != GL_NO_ERROR) {
            rejected_++;
            throw std::runtime_error("XR GPU frame conversion failed: " + std::to_string(error) +
                " at " + std::to_string(width_) + "x" + std::to_string(height_));
        }
        if (!xr_gpu_send(peer_, &frame.header.frame_id, sizeof(frame.header.frame_id))) Disconnect();
        received_++;
        header = frame.header;
        texture = header.color_space == DROIDDECK_XR_COLOR_SRGB_RGBA8 ? srgb_ : raw_;
        return true;
    }

    uint64_t Received() const { return received_; }
    uint64_t Rejected() const { return rejected_; }
    uint64_t Dropped() const { return dropped_; }
    void Stop() {
        Disconnect(); DropPool();
        glDeleteTextures(1, &srgb_); glDeleteTextures(1, &raw_); srgb_ = raw_ = 0;
        if (program_) glDeleteProgram(program_); program_ = 0;
        if (listener_ >= 0) close(listener_); listener_ = -1;
        if (!filename_.empty()) unlink(filename_.c_str()); filename_.clear();
        if (lock_ >= 0) close(lock_); lock_ = -1;
    }
private:
    int listener_ = -1, peer_ = -1, lock_ = -1;
    std::string filename_;
    bool configured_ = false;
    int64_t deadline_{};
    uint32_t width_{}, height_{}, outputWidth_{}, outputHeight_{}, batchRows_{};
    uint64_t lastFrame_{}, received_{}, rejected_{}, dropped_{};
    std::array<AHardwareBuffer *, XR_GPU_SLOTS> hardware_{};
    std::array<GLuint, XR_GPU_SLOTS> buffers_{};
    std::array<int, XR_GPU_SLOTS> fds_{{-1, -1, -1}};
    std::array<uint64_t, XR_GPU_SLOTS> sizes_{};
    GLuint raw_{}, srgb_{}, program_{};
    PFNGLBUFFERSTORAGEEXTERNALEXTPROC storage_{};
    PFNEGLGETNATIVECLIENTBUFFERANDROIDPROC client_{};
    PFNGLTEXTUREVIEWOESPROC view_{};
    PFNGLCOPYIMAGESUBDATAOESPROC copy_{};
    bool views_{};

    bool TextureViewsWork() {
        GLint draw = 0, read = 0, program = 0, binding = 0, indexed = 0, texture = 0;
        glGetIntegerv(GL_DRAW_FRAMEBUFFER_BINDING, &draw); glGetIntegerv(GL_READ_FRAMEBUFFER_BINDING, &read);
        glGetIntegerv(GL_CURRENT_PROGRAM, &program); glGetIntegerv(GL_SHADER_STORAGE_BUFFER_BINDING, &binding);
        glGetIntegeri_v(GL_SHADER_STORAGE_BUFFER_BINDING, 0, &indexed); glGetIntegerv(GL_TEXTURE_BINDING_2D, &texture);
        GLuint buffer = 0, raw = 0, srgb = 0, framebuffer = 0;
        std::array<uint32_t, 64> pixels; pixels.fill(0xffbb8844u);
        glGenBuffers(1, &buffer); glBindBuffer(GL_SHADER_STORAGE_BUFFER, buffer);
        glBufferData(GL_SHADER_STORAGE_BUFFER, sizeof(pixels), pixels.data(), GL_STATIC_DRAW);
        glGenTextures(1, &raw); glBindTexture(GL_TEXTURE_2D, raw);
        glTexStorage2D(GL_TEXTURE_2D, 1, GL_RGBA8, 8, 8);
        glGenTextures(1, &srgb); view_(srgb, GL_TEXTURE_2D, raw, GL_SRGB8_ALPHA8, 0, 1, 0, 1);
        glUseProgram(program_); glUniform1i(glGetUniformLocation(program_, "bgra"), GL_FALSE);
        glUniform1i(glGetUniformLocation(program_, "firstRow"), 0);
        glUniform1i(glGetUniformLocation(program_, "rows"), 8);
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 0, buffer);
        glBindImageTexture(0, raw, 0, GL_FALSE, 0, GL_WRITE_ONLY, GL_RGBA8);
        glDispatchCompute(1, 1, 1); glMemoryBarrier(GL_ALL_BARRIER_BITS);
        glGenFramebuffers(1, &framebuffer); glBindFramebuffer(GL_FRAMEBUFFER, framebuffer);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, srgb, 0);
        bool complete = glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE;
        std::array<uint32_t, 64> actual{};
        if (complete) glReadPixels(0, 0, 8, 8, GL_RGBA, GL_UNSIGNED_BYTE, actual.data());
        bool valid = glGetError() == GL_NO_ERROR && complete && pixels == actual;
        glBindImageTexture(0, 0, 0, GL_FALSE, 0, GL_WRITE_ONLY, GL_RGBA8);
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, draw); glBindFramebuffer(GL_READ_FRAMEBUFFER, read);
        glUseProgram(program); glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 0, indexed);
        glBindBuffer(GL_SHADER_STORAGE_BUFFER, binding); glBindTexture(GL_TEXTURE_2D, texture);
        glDeleteFramebuffers(1, &framebuffer); glDeleteTextures(1, &srgb); glDeleteTextures(1, &raw);
        glDeleteBuffers(1, &buffer);
        return valid;
    }

    void Disconnect() { if (peer_ >= 0) close(peer_); peer_ = -1; configured_ = false; lastFrame_ = 0; }
    void DropPool() {
        if (buffers_[0]) glFinish();
        for (GLuint buffer : buffers_) {
            if (!buffer) continue;
            glBindBuffer(GL_SHADER_STORAGE_BUFFER, buffer);
            GLint64 bytes = 0;
            glGetBufferParameteri64v(GL_SHADER_STORAGE_BUFFER, GL_BUFFER_SIZE, &bytes);
            // External-buffer deletion can unmap a null CPU address if it was never mapped.
            if (bytes > 0 && !glMapBufferRange(GL_SHADER_STORAGE_BUFFER, 0, bytes, GL_MAP_READ_BIT)) {
                __android_log_print(ANDROID_LOG_ERROR, "DroidDeckXR", "External buffer release mapping failed: %x", glGetError());
                std::abort();
            }
        }
        glDeleteBuffers(buffers_.size(), buffers_.data()); buffers_.fill(0);
        for (auto *&buffer : hardware_) { if (buffer) AHardwareBuffer_release(buffer); buffer = nullptr; }
        for (int &fd : fds_) { if (fd >= 0) close(fd); fd = -1; }
    }
    static int AllocationFd(AHardwareBuffer *buffer, uint64_t bytes, uint64_t &allocation) {
        int pair[2];
        if (socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, pair)) return -1;
        if (AHardwareBuffer_sendHandleToUnixSocket(buffer, pair[0])) { close(pair[0]); close(pair[1]); return -1; }
        close(pair[0]);
        int selected = -1; unsigned candidates = 0;
        for (;;) {
            unsigned char data[1024]; iovec bytesReceived{data, sizeof(data)};
            alignas(cmsghdr) unsigned char control[CMSG_SPACE(32 * sizeof(int))]{};
            msghdr message{}; message.msg_iov = &bytesReceived; message.msg_iovlen = 1;
            message.msg_control = control; message.msg_controllen = sizeof(control);
            ssize_t result = recvmsg(pair[1], &message, MSG_CMSG_CLOEXEC);
            if (result < 0 && errno == EINTR) continue;
            if (result <= 0) break;
            for (auto *item = CMSG_FIRSTHDR(&message); item; item = CMSG_NXTHDR(&message, item)) {
                if (item->cmsg_level != SOL_SOCKET || item->cmsg_type != SCM_RIGHTS) continue;
                auto *fds = reinterpret_cast<int *>(CMSG_DATA(item));
                for (unsigned index = 0; index < (item->cmsg_len - CMSG_LEN(0)) / sizeof(int); index++) {
                    uint64_t size{};
                    if (xr_buffer_allocation_size(fds[index], size) && size >= bytes
                        && size <= bytes + 65536) {
                        candidates++; if (selected >= 0) close(selected);
                        selected = fds[index]; allocation = size;
                    } else close(fds[index]);
                }
            }
            if (message.msg_flags & (MSG_TRUNC | MSG_CTRUNC)) { candidates = 0; break; }
        }
        close(pair[1]);
        if (candidates != 1) { if (selected >= 0) close(selected); return -1; }
        return selected;
    }
    void Allocate(uint32_t width, uint32_t height) {
        DropPool(); width_ = width; height_ = height;
        const uint64_t bytes = uint64_t(width) * height * 4;
        const auto fail = [&](const std::string &reason) {
            DropPool();
            throw std::runtime_error("XR GPU " + reason + ": " + std::to_string(width) + "x" +
                std::to_string(height) + " (" + std::to_string(bytes) + " bytes)");
        };
        GLint64 limit{};
        GLint alignment{}, maximum{}, groupsX{}, groupsY{};
        glGetInteger64v(GL_MAX_SHADER_STORAGE_BLOCK_SIZE, &limit);
        glGetIntegerv(GL_SHADER_STORAGE_BUFFER_OFFSET_ALIGNMENT, &alignment);
        glGetIntegerv(GL_MAX_TEXTURE_SIZE, &maximum);
        glGetIntegeri_v(GL_MAX_COMPUTE_WORK_GROUP_COUNT, 0, &groupsX);
        glGetIntegeri_v(GL_MAX_COMPUTE_WORK_GROUP_COUNT, 1, &groupsY);
        if (glGetError() != GL_NO_ERROR || limit <= 0 || alignment <= 0 || maximum <= 0
            || groupsX <= 0 || groupsY <= 0) fail("capability query failed");
        if (width > static_cast<uint32_t>(maximum) || height > static_cast<uint32_t>(maximum))
            fail("source exceeds texture limit " + std::to_string(maximum));
        if ((width + 7) / 8 > static_cast<uint32_t>(groupsX)) fail("source exceeds compute width limit");
        const uint64_t dispatchBytes = uint64_t(groupsY) * 8 * width * 4;
        batchRows_ = xr_gpu_row_batch(width, height, std::min(uint64_t(limit), dispatchBytes), alignment);
        if (!batchRows_) fail("cannot align a shader storage row within block limit " + std::to_string(limit));
        __android_log_print(ANDROID_LOG_INFO, "DroidDeckXR",
            "GPU frame pool %ux%u bytes=%llu blockLimit=%lld alignment=%d batchRows=%u batches=%u textureLimit=%d",
            width, height, static_cast<unsigned long long>(bytes), static_cast<long long>(limit), alignment,
            batchRows_, (height + batchRows_ - 1) / batchRows_, maximum);
        AHardwareBuffer_Desc description{}; description.width = bytes; description.height = description.layers = 1;
        description.format = AHARDWAREBUFFER_FORMAT_BLOB;
        description.usage = AHARDWAREBUFFER_USAGE_GPU_DATA_BUFFER;
        glGenBuffers(buffers_.size(), buffers_.data());
        for (unsigned index = 0; index < XR_GPU_SLOTS; index++) {
            const int allocated = AHardwareBuffer_allocate(&description, &hardware_[index]);
            if (allocated) fail("external buffer allocation failed " + std::to_string(allocated));
            fds_[index] = AllocationFd(hardware_[index], bytes, sizes_[index]);
            if (fds_[index] < 0) fail("external buffer size validation failed");
            glBindBuffer(GL_SHADER_STORAGE_BUFFER, buffers_[index]);
            storage_(GL_SHADER_STORAGE_BUFFER, 0, bytes, client_(hardware_[index]), GL_MAP_READ_BIT);
            const GLenum error = glGetError();
            if (error != GL_NO_ERROR) fail("external buffer import failed " + std::to_string(error));
        }
        glBindBuffer(GL_SHADER_STORAGE_BUFFER, 0);
    }
    bool Output() {
        if (raw_ && outputWidth_ == width_ && outputHeight_ == height_) return true;
        glDeleteTextures(1, &srgb_); glDeleteTextures(1, &raw_); srgb_ = raw_ = 0;
        glGenTextures(1, &raw_); glBindTexture(GL_TEXTURE_2D, raw_);
        glTexStorage2D(GL_TEXTURE_2D, 1, GL_RGBA8, width_, height_);
        glGenTextures(1, &srgb_);
        if (views_) view_(srgb_, GL_TEXTURE_2D, raw_, GL_SRGB8_ALPHA8, 0, 1, 0, 1);
        else {
            glBindTexture(GL_TEXTURE_2D, srgb_);
            glTexStorage2D(GL_TEXTURE_2D, 1, GL_SRGB8_ALPHA8, width_, height_);
        }
        for (GLuint texture : {raw_, srgb_}) {
            glBindTexture(GL_TEXTURE_2D, texture);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR); glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE); glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        }
        outputWidth_ = width_; outputHeight_ = height_;
        return glGetError() == GL_NO_ERROR;
    }
};
