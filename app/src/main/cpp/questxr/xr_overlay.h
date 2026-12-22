#pragma once
#include <GLES3/gl3.h>
#include <openxr/openxr.h>
#include <algorithm>
#include <cmath>
#include <stdexcept>
#include "xr_host.h"

struct XrVec3 { float x, y, z; };

static inline XrVec3 xrv(float x, float y, float z) { return {x, y, z}; }
static inline XrVec3 operator+(XrVec3 a, XrVec3 b) { return {a.x + b.x, a.y + b.y, a.z + b.z}; }
static inline XrVec3 operator-(XrVec3 a, XrVec3 b) { return {a.x - b.x, a.y - b.y, a.z - b.z}; }
static inline XrVec3 operator*(XrVec3 a, float s) { return {a.x * s, a.y * s, a.z * s}; }
static inline float dot(XrVec3 a, XrVec3 b) { return a.x * b.x + a.y * b.y + a.z * b.z; }
static inline XrVec3 cross(XrVec3 a, XrVec3 b) { return {a.y * b.z - a.z * b.y, a.z * b.x - a.x * b.z, a.x * b.y - a.y * b.x}; }
static inline XrVec3 normalized(XrVec3 a) {
    float length = std::sqrt(dot(a, a));
    return length > 1e-6f ? a * (1.f / length) : xrv(0, 0, 0);
}

static inline XrVec3 rotate(const float q[4], XrVec3 v) {
    XrVec3 u{q[0], q[1], q[2]};
    float s = q[3];
    return u * (2.f * dot(u, v)) + v * (s * s - dot(u, u)) + cross(u, v) * (2.f * s);
}

class XrOverlay {
public:
    void initialize() {
        GLuint vertex = compile(GL_VERTEX_SHADER,
            "#version 300 es\nlayout(location=0) in vec3 position; layout(location=1) in vec2 coordinate;"
            "uniform mat4 viewProjection; out vec2 uv;"
            "void main(){uv=coordinate;gl_Position=viewProjection*vec4(position,1.0);}");
        GLuint fragment = compile(GL_FRAGMENT_SHADER,
            "#version 300 es\nprecision highp float; in vec2 uv; uniform int mode; uniform float progress, burst, time;"
            "uniform vec3 color; uniform sampler2D logo; uniform int hasLogo; out vec4 outputColor;"
            "void main(){"
            " if(mode==0){float across=1.0-abs(uv.y); float a=smoothstep(0.0,0.7,across)*mix(0.95,0.35,uv.x);"
            "  outputColor=vec4(color*a,a);return;}"
            " if(mode==1){float r=length(uv); float a=1.0-smoothstep(0.55,1.0,r); outputColor=vec4(vec3(1.0)*a,a);return;}"
            " float r=length(uv); vec3 c=vec3(0.0); float a=0.0;"
            " float pulse=0.5+0.5*sin(time*6.0);"
            " float glow=exp(-pow(max(r-0.45,0.0)*6.0,2.0))*(0.25+0.2*pulse)*step(0.5,r); c+=color*glow; a=max(a,glow*0.7);"
            " if(hasLogo==1&&r<0.52){vec4 l=texture(logo,vec2(0.5+uv.x/1.04,0.5-uv.y/1.04)); c=c*(1.0-l.a)+l.rgb; a=a*(1.0-l.a)+l.a;}"
            " else if(r<0.5){float core=1.0-smoothstep(0.46,0.5,r); c+=color*core; a=max(a,core);}"
            " float angle=atan(uv.x,uv.y); float sweep=(angle<0.0?angle+6.2831853:angle)/6.2831853;"
            " float band=1.0-smoothstep(0.0,0.03,abs(r-0.64));"
            " float track=band*0.25; float fill=band*step(sweep,progress);"
            " c+=vec3(1.0)*track+color*fill*1.4; a=max(a,max(track,fill));"
            " if(burst>0.0){float ring=(1.0-smoothstep(0.0,0.06,abs(r-(0.64+burst*0.3))))*(1.0-burst); c+=color*ring*2.0; a=max(a,ring);}"
            " a=clamp(a,0.0,1.0); outputColor=vec4(c*a,a);"
            "}");
        program_ = glCreateProgram();
        glAttachShader(program_, vertex); glAttachShader(program_, fragment);
        glLinkProgram(program_); glDeleteShader(vertex); glDeleteShader(fragment);
        GLint linked = 0; glGetProgramiv(program_, GL_LINK_STATUS, &linked);
        if (!linked) throw std::runtime_error("Overlay shader link failed");
        viewProjection_ = glGetUniformLocation(program_, "viewProjection");
        mode_ = glGetUniformLocation(program_, "mode");
        progress_ = glGetUniformLocation(program_, "progress");
        burst_ = glGetUniformLocation(program_, "burst");
        time_ = glGetUniformLocation(program_, "time");
        color_ = glGetUniformLocation(program_, "color");
        logoSampler_ = glGetUniformLocation(program_, "logo");
        hasLogo_ = glGetUniformLocation(program_, "hasLogo");
        glGenVertexArrays(1, &vertexArray_);
        glGenBuffers(1, &buffer_);
        glBindVertexArray(vertexArray_);
        glBindBuffer(GL_ARRAY_BUFFER, buffer_);
        glBufferData(GL_ARRAY_BUFFER, sizeof(float) * 5 * 6, nullptr, GL_DYNAMIC_DRAW);
        glEnableVertexAttribArray(0);
        glVertexAttribPointer(0, 3, GL_FLOAT, GL_FALSE, sizeof(float) * 5, nullptr);
        glEnableVertexAttribArray(1);
        glVertexAttribPointer(1, 2, GL_FLOAT, GL_FALSE, sizeof(float) * 5, reinterpret_cast<void *>(sizeof(float) * 3));
        glBindVertexArray(0);
    }

    /** [pixels] are premultiplied RGBA rows, top row first, as an Android ARGB_8888 bitmap holds them. */
    void setLogo(const void *pixels, int width, int height, int stride) {
        if (!logo_) glGenTextures(1, &logo_);
        glBindTexture(GL_TEXTURE_2D, logo_);
        glPixelStorei(GL_UNPACK_ROW_LENGTH, stride / 4);
        glTexImage2D(GL_TEXTURE_2D, 0, GL_SRGB8_ALPHA8, width, height, 0, GL_RGBA, GL_UNSIGNED_BYTE, pixels);
        glPixelStorei(GL_UNPACK_ROW_LENGTH, 0);
        glGenerateMipmap(GL_TEXTURE_2D);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR_MIPMAP_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    }

    void destroy() {
        if (logo_) glDeleteTextures(1, &logo_);
        logo_ = 0;
        if (program_) glDeleteProgram(program_);
        if (buffer_) glDeleteBuffers(1, &buffer_);
        if (vertexArray_) glDeleteVertexArrays(1, &vertexArray_);
        program_ = buffer_ = vertexArray_ = 0;
    }

    static bool active(const DroidDeckXrHostControl &control) {
        return control.orb.visible || control.hands[0].laser > 0.f || control.hands[1].laser > 0.f;
    }

    void draw(const XrPosef &eye, const XrFovf &fov, const DroidDeckXrHostControl &control,
              const DroidDeckXrHostState &state, float seconds) {
        if (!active(control)) return;
        float matrix[16];
        viewProjectionOf(eye, fov, matrix);
        const float eyeOrientation[4] = {eye.orientation.x, eye.orientation.y, eye.orientation.z, eye.orientation.w};
        const XrVec3 eyePosition{eye.position.x, eye.position.y, eye.position.z};
        glUseProgram(program_);
        glUniformMatrix4fv(viewProjection_, 1, GL_FALSE, matrix);
        glUniform3f(color_, 0.12f, 0.62f, 1.0f);
        glUniform1f(time_, seconds);
        glBindVertexArray(vertexArray_);
        glBindBuffer(GL_ARRAY_BUFFER, buffer_);
        glEnable(GL_DEPTH_TEST);
        glDepthFunc(GL_LEQUAL);
        glDepthMask(GL_TRUE);
        glColorMask(GL_FALSE, GL_FALSE, GL_FALSE, GL_FALSE);
        glDisable(GL_BLEND);
        glUniform1i(mode_, 0);
        for (const auto &layer : control.layers) {
            if (!layer.visible || !(layer.width > 0.f) || !(layer.height > 0.f)) continue;
            if (layer.flags & DROIDDECK_XR_HOST_LAYER_HEAD_LOCKED) continue;
            XrVec3 center{layer.pose.position[0], layer.pose.position[1], layer.pose.position[2]};
            XrVec3 right = rotate(layer.pose.orientation, xrv(layer.width / 2.f, 0, 0));
            XrVec3 up = rotate(layer.pose.orientation, xrv(0, layer.height / 2.f, 0));
            quad(center - right - up, center + right - up, center - right + up, center + right + up, 0.f, 1.f);
        }
        glColorMask(GL_TRUE, GL_TRUE, GL_TRUE, GL_TRUE);
        glDepthMask(GL_FALSE);
        glEnable(GL_BLEND);
        glBlendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
        for (int hand = 0; hand < 2; hand++) {
            float length = control.hands[hand].laser;
            if (!(length > 0.f) || !state.hands[hand].active) continue;
            const auto &aim = state.hands[hand].aim;
            XrVec3 start{aim.position[0], aim.position[1], aim.position[2]};
            XrVec3 direction = normalized(rotate(aim.orientation, xrv(0, 0, -1)));
            XrVec3 end = start + direction * std::max(length - 0.004f, 0.f);
            XrVec3 side = normalized(cross(direction, eyePosition - start)) * 0.0022f;
            glUniform1i(mode_, 0);
            quad(start - side, start + side, end - side, end + side, 0.f, 1.f);
            XrVec3 right = rotate(eyeOrientation, xrv(1, 0, 0)) * 0.007f;
            XrVec3 up = rotate(eyeOrientation, xrv(0, 1, 0)) * 0.007f;
            glUniform1i(mode_, 1);
            billboard(end + normalized(eyePosition - end) * 0.008f, right, up);
        }
        if (control.orb.visible) {
            const auto &pose = control.orb.pose;
            XrVec3 center{pose.position[0], pose.position[1], pose.position[2]};
            float size = control.orb.radius * 1.25f;
            XrVec3 right = rotate(eyeOrientation, xrv(1, 0, 0)) * size;
            XrVec3 up = rotate(eyeOrientation, xrv(0, 1, 0)) * size;
            glUniform1i(mode_, 2);
            glActiveTexture(GL_TEXTURE0);
            glBindTexture(GL_TEXTURE_2D, logo_);
            glUniform1i(logoSampler_, 0);
            glUniform1i(hasLogo_, logo_ ? 1 : 0);
            glUniform1f(progress_, control.orb.progress);
            glUniform1f(burst_, control.orb.burst);
            billboard(center, right, up);
        }
        glBindVertexArray(0);
        glDisable(GL_BLEND);
        glDisable(GL_DEPTH_TEST);
        glDepthMask(GL_TRUE);
    }

private:
    GLuint program_ = 0, buffer_ = 0, vertexArray_ = 0, logo_ = 0;
    GLint viewProjection_ = -1, mode_ = -1, progress_ = -1, burst_ = -1, time_ = -1, color_ = -1;
    GLint logoSampler_ = -1, hasLogo_ = -1;

    static GLuint compile(GLenum type, const char *text) {
        GLuint handle = glCreateShader(type);
        glShaderSource(handle, 1, &text, nullptr); glCompileShader(handle);
        GLint success = 0; glGetShaderiv(handle, GL_COMPILE_STATUS, &success);
        if (!success) { glDeleteShader(handle); throw std::runtime_error("Overlay shader compile failed"); }
        return handle;
    }

    void billboard(XrVec3 center, XrVec3 right, XrVec3 up) {
        quadUv(center - right - up, center + right - up, center - right + up, center + right + up);
    }

    void quad(XrVec3 a0, XrVec3 a1, XrVec3 b0, XrVec3 b1, float from, float to) {
        const float vertices[] = {
            a0.x, a0.y, a0.z, from, -1, a1.x, a1.y, a1.z, from, 1, b0.x, b0.y, b0.z, to, -1,
            b0.x, b0.y, b0.z, to, -1, a1.x, a1.y, a1.z, from, 1, b1.x, b1.y, b1.z, to, 1};
        glBufferSubData(GL_ARRAY_BUFFER, 0, sizeof(vertices), vertices);
        glDrawArrays(GL_TRIANGLES, 0, 6);
    }

    void quadUv(XrVec3 bottomLeft, XrVec3 bottomRight, XrVec3 topLeft, XrVec3 topRight) {
        const float vertices[] = {
            bottomLeft.x, bottomLeft.y, bottomLeft.z, -1, -1, bottomRight.x, bottomRight.y, bottomRight.z, 1, -1,
            topLeft.x, topLeft.y, topLeft.z, -1, 1, topLeft.x, topLeft.y, topLeft.z, -1, 1,
            bottomRight.x, bottomRight.y, bottomRight.z, 1, -1, topRight.x, topRight.y, topRight.z, 1, 1};
        glBufferSubData(GL_ARRAY_BUFFER, 0, sizeof(vertices), vertices);
        glDrawArrays(GL_TRIANGLES, 0, 6);
    }

    static void viewProjectionOf(const XrPosef &pose, const XrFovf &fov, float out[16]) {
        const float q[4] = {pose.orientation.x, pose.orientation.y, pose.orientation.z, pose.orientation.w};
        XrVec3 xAxis = rotate(q, xrv(1, 0, 0)), yAxis = rotate(q, xrv(0, 1, 0)), zAxis = rotate(q, xrv(0, 0, 1));
        XrVec3 position{pose.position.x, pose.position.y, pose.position.z};
        float view[16] = {
            xAxis.x, yAxis.x, zAxis.x, 0, xAxis.y, yAxis.y, zAxis.y, 0, xAxis.z, yAxis.z, zAxis.z, 0,
            -dot(xAxis, position), -dot(yAxis, position), -dot(zAxis, position), 1};
        const float nearZ = 0.05f, farZ = 100.f;
        float left = std::tan(fov.angleLeft), right = std::tan(fov.angleRight);
        float up = std::tan(fov.angleUp), down = std::tan(fov.angleDown);
        float width = right - left, height = up - down;
        float projection[16] = {
            2.f / width, 0, 0, 0, 0, 2.f / height, 0, 0,
            (right + left) / width, (up + down) / height, -(farZ + nearZ) / (farZ - nearZ), -1,
            0, 0, -2.f * farZ * nearZ / (farZ - nearZ), 0};
        for (int column = 0; column < 4; column++)
            for (int row = 0; row < 4; row++) {
                float sum = 0;
                for (int k = 0; k < 4; k++) sum += projection[k * 4 + row] * view[column * 4 + k];
                out[column * 4 + row] = sum;
            }
    }
};
