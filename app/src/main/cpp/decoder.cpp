// Copyright © 2026 Starlight
// SPDX-License-Identifier: Apache-2.0
//
// Software HEVC/H.265 (including Main 4:4:4 8-bit and Main 4:4:4 10-bit HDR) and H.264 decoding
// with FFmpeg's libavcodec, rendered straight from the decoded YUV planes to an Android Surface
// with OpenGL ES 3. Keeping the 4:4:4 planes avoids chroma subsampling on the remote desktop's
// text, and rendering on the GPU keeps 4K virtual displays fluid.

#include <jni.h>
#include <android/log.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES3/gl3.h>

#include <sys/resource.h>
#include <sys/time.h>
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <atomic>
#include <condition_variable>
#include <deque>
#include <cstring>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

extern "C" {
#include <libavcodec/avcodec.h>
#include <libavutil/frame.h>
#include <libavutil/imgutils.h>
#include <libavutil/log.h>
#include <libavutil/pixfmt.h>
#include <libavutil/time.h>
#include <libavutil/error.h>
#include <libswscale/swscale.h>
}

#define LOG_TAG "BlizkoDecoder"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

constexpr int CODEC_H264 = 1;

std::string avError(int code) {
    char buffer[AV_ERROR_MAX_STRING_SIZE] = {0};
    av_strerror(code, buffer, sizeof(buffer));
    return std::string(buffer);
}

class EglRenderer {
public:
    EglRenderer() = default;
    ~EglRenderer() { destroy(); }

    bool setWindow(ANativeWindow* newWindow) {
        if (window_ == newWindow) {
            if (newWindow) ANativeWindow_release(newWindow);
            return true;
        }
        destroy();
        window_ = newWindow;
        if (window_ == nullptr) return true;
        return create();
    }

    bool hasWindow() const { return window_ != nullptr && surface_ != EGL_NO_SURFACE; }

    // Profiling accumulators (renderThread only)
    int64_t profLastLogUs_ = 0;
    int profFrames_ = 0;
    int64_t profDropped_ = 0;
    int64_t profUploadUs_ = 0;
    int64_t profSwapUs_ = 0;
    int64_t profTotalUs_ = 0;

    void render(AVFrame* frame, int64_t droppedCount) {
        if (!hasWindow()) return;
        const int64_t t0 = av_gettime_relative();
        const int width = frame->width;
        const int height = frame->height;
        const AVPixelFormat format = static_cast<AVPixelFormat>(frame->format);
        static int loggedFormat = -1;
        if (loggedFormat != static_cast<int>(format)) {
            loggedFormat = static_cast<int>(format);
            int cy = height / 2, cx = width / 2;
            LOGI("frame format=%d (%s) %dx%d range=%d colorspace=%d trc=%d lines=%d,%d,%d midY=%u midU=%u midV=%u ptr=%p,%p,%p",
                 static_cast<int>(format), av_get_pix_fmt_name(format), width, height,
                 static_cast<int>(frame->color_range), static_cast<int>(frame->colorspace), static_cast<int>(frame->color_trc),
                 frame->linesize[0], frame->linesize[1], frame->linesize[2],
                 frame->data[0] ? frame->data[0][cy * frame->linesize[0] + cx] : 0,
                 frame->data[1] ? frame->data[1][cy * frame->linesize[1] + cx / 2] : 0,
                 frame->data[2] ? frame->data[2][cy * frame->linesize[2] + cx / 2] : 0,
                 (void*)frame->data[0], (void*)frame->data[1], (void*)frame->data[2]);
        }

        const uint8_t* planes[3] = {frame->data[0], frame->data[1], frame->data[2]};
        int strides[3] = {frame->linesize[0], frame->linesize[1], frame->linesize[2]};
        bool tenBit = false;
        int chromaShiftX = 1, chromaShiftY = 1;

        switch (format) {
            case AV_PIX_FMT_YUV420P: case AV_PIX_FMT_YUVJ420P:
                chromaShiftX = chromaShiftY = 1; break;
            case AV_PIX_FMT_YUV422P: case AV_PIX_FMT_YUVJ422P:
                chromaShiftX = 1; chromaShiftY = 0; break;
            case AV_PIX_FMT_YUV444P: case AV_PIX_FMT_YUVJ444P:
                chromaShiftX = chromaShiftY = 0; break;
            case AV_PIX_FMT_YUV420P10LE:
                tenBit = true; chromaShiftX = chromaShiftY = 1; break;
            case AV_PIX_FMT_YUV422P10LE:
                tenBit = true; chromaShiftX = 1; chromaShiftY = 0; break;
            case AV_PIX_FMT_YUV444P10LE:
                tenBit = true; chromaShiftX = chromaShiftY = 0; break;
            default:
                renderConverted(frame);
                return;
        }

        const bool fullRange = format == AV_PIX_FMT_YUVJ420P || format == AV_PIX_FMT_YUVJ422P ||
                               format == AV_PIX_FMT_YUVJ444P || frame->color_range == AVCOL_RANGE_JPEG ||
                               tenBit;
        const bool pq = frame->color_trc == AVCOL_TRC_SMPTE2084;

        uploadAndDraw(planes, strides, width, height, chromaShiftX, chromaShiftY, tenBit, fullRange, pq, frame);
        const int64_t tUp1 = av_gettime_relative();
        eglSwapBuffers(display_, surface_);
        const int64_t tEnd = av_gettime_relative();

        profFrames_++;
        profDropped_ += droppedCount;
        profUploadUs_ += (tUp1 - t0);
        profSwapUs_ += (tEnd - tUp1);
        profTotalUs_ += (tEnd - t0);
        maybeLogPerf(tEnd);
    }

    void maybeLogPerf(int64_t nowUs) {
        if (profLastLogUs_ == 0) { profLastLogUs_ = nowUs; return; }
        if (nowUs - profLastLogUs_ >= 1000000) {
            const double sec = (nowUs - profLastLogUs_) / 1e6;
            const int n = std::max(1, profFrames_);
            __android_log_print(ANDROID_LOG_INFO, "BlizkoPerf",
                "RENDER fps=%.1f (drop=%lld) avg_ms: total=%.2f up=%.2f swap=%.2f",
                profFrames_ / sec, static_cast<long long>(profDropped_),
                profTotalUs_ / 1000.0 / n, profUploadUs_ / 1000.0 / n, profSwapUs_ / 1000.0 / n);
            profLastLogUs_ = nowUs;
            profFrames_ = 0;
            profDropped_ = 0;
            profUploadUs_ = profSwapUs_ = profTotalUs_ = 0;
        }
    }

    void drawBlackIfNeeded() {
        if (!hasWindow()) return;
        int w = 0, h = 0;
        queryWindowSize(w, h);
        glViewport(0, 0, w, h);
        glClearColor(0.0f, 0.0f, 0.0f, 1.0f);
        glClear(GL_COLOR_BUFFER_BIT);
        eglSwapBuffers(display_, surface_);
    }

private:
    ANativeWindow* window_ = nullptr;
    EGLDisplay display_ = EGL_NO_DISPLAY;
    EGLContext context_ = EGL_NO_CONTEXT;
    EGLSurface surface_ = EGL_NO_SURFACE;
    static constexpr int kTexSlots = 2;
    GLuint program8_ = 0, program10_ = 0;
    GLint u8TexY_ = -1, u8TexU_ = -1, u8TexV_ = -1, u8FullRange_ = -1, u8UsePq_ = -1, u8MaxU_ = -1;
    GLint u10TexY_ = -1, u10TexU_ = -1, u10TexV_ = -1, u10MaxU_ = -1;
    GLuint textures_[kTexSlots][3] = {{0, 0, 0}, {0, 0, 0}};
    int texWidth_[kTexSlots][3] = {{0, 0, 0}, {0, 0, 0}};
    int texHeight_[kTexSlots][3] = {{0, 0, 0}, {0, 0, 0}};
    bool texTenBit_[kTexSlots][3] = {{false, false, false}, {false, false, false}};
    int texSlot_ = 0;
    AVFrame* converted_ = nullptr;
    SwsContext* sws_ = nullptr;

    static const char* kVertexShader;
    static const char* kFragment8;
    static const char* kFragment10;

    bool create() {
        display_ = eglGetDisplay(EGL_DEFAULT_DISPLAY);
        if (display_ == EGL_NO_DISPLAY) { LOGE("no EGL display"); return false; }
        EGLint major = 0, minor = 0;
        if (!eglInitialize(display_, &major, &minor)) { LOGE("eglInitialize failed"); display_ = EGL_NO_DISPLAY; return false; }
        const EGLint configAttribs[] = {
            EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
            EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8,
            EGL_SURFACE_TYPE, EGL_WINDOW_BIT,
            EGL_NONE
        };
        EGLConfig config = nullptr;
        EGLint numConfigs = 0;
        if (!eglChooseConfig(display_, configAttribs, &config, 1, &numConfigs) || numConfigs < 1) {
            LOGE("no ES3 EGL config"); destroy(); return false;
        }
        const EGLint format = 0x3057; // EGL_NATIVE_VISUAL_ID equivalent is not needed for window surfaces.
        (void)format;
        surface_ = eglCreateWindowSurface(display_, config, window_, nullptr);
        if (surface_ == EGL_NO_SURFACE) { LOGE("eglCreateWindowSurface failed: 0x%x", eglGetError()); destroy(); return false; }
        const EGLint contextAttribs[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
        context_ = eglCreateContext(display_, config, EGL_NO_CONTEXT, contextAttribs);
        if (context_ == EGL_NO_CONTEXT) { LOGE("eglCreateContext failed: 0x%x", eglGetError()); destroy(); return false; }
        if (!eglMakeCurrent(display_, surface_, surface_, context_)) {
            LOGE("eglMakeCurrent failed: 0x%x", eglGetError()); destroy(); return false;
        }
        program8_ = buildProgram(kVertexShader, kFragment8);
        program10_ = buildProgram(kVertexShader, kFragment10);
        if (program8_ == 0 || program10_ == 0) { destroy(); return false; }
        u8TexY_ = glGetUniformLocation(program8_, "texY");
        u8TexU_ = glGetUniformLocation(program8_, "texU");
        u8TexV_ = glGetUniformLocation(program8_, "texV");
        u8FullRange_ = glGetUniformLocation(program8_, "fullRange");
        u8UsePq_ = glGetUniformLocation(program8_, "usePq");
        u8MaxU_ = glGetUniformLocation(program8_, "maxU");
        u10TexY_ = glGetUniformLocation(program10_, "texY");
        u10TexU_ = glGetUniformLocation(program10_, "texU");
        u10TexV_ = glGetUniformLocation(program10_, "texV");
        u10MaxU_ = glGetUniformLocation(program10_, "maxU");
        glUseProgram(program8_);
        glUniform1i(u8TexY_, 0); glUniform1i(u8TexU_, 1); glUniform1i(u8TexV_, 2);
        glUseProgram(program10_);
        glUniform1i(u10TexY_, 0); glUniform1i(u10TexU_, 1); glUniform1i(u10TexV_, 2);
        for (int s = 0; s < kTexSlots; ++s) {
            glGenTextures(3, textures_[s]);
            for (int i = 0; i < 3; ++i) {
                glBindTexture(GL_TEXTURE_2D, textures_[s][i]);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
                texWidth_[s][i] = 0; texHeight_[s][i] = 0; texTenBit_[s][i] = false;
            }
        }
        texSlot_ = 0;
        eglSwapInterval(display_, 0);
        LOGI("EGL ready (%d.%d)", major, minor);
        // Keep the context current on the dedicated renderThread so every frame avoids
        // eglMakeCurrent/release overhead.
        return true;
    }

    void destroy() {
        if (display_ != EGL_NO_DISPLAY) {
            if (context_ != EGL_NO_CONTEXT && surface_ != EGL_NO_SURFACE) {
                if (eglMakeCurrent(display_, surface_, surface_, context_)) {
                    if (program8_) glDeleteProgram(program8_);
                    if (program10_) glDeleteProgram(program10_);
                    for (int s = 0; s < kTexSlots; ++s) {
                        if (textures_[s][0]) glDeleteTextures(3, textures_[s]);
                    }
                    eglMakeCurrent(display_, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
                }
            }
            program8_ = program10_ = 0;
            for (int s = 0; s < kTexSlots; ++s) {
                textures_[s][0] = textures_[s][1] = textures_[s][2] = 0;
            }
            if (surface_ != EGL_NO_SURFACE) eglDestroySurface(display_, surface_);
            if (context_ != EGL_NO_CONTEXT) eglDestroyContext(display_, context_);
            eglTerminate(display_);
        }
        display_ = EGL_NO_DISPLAY; context_ = EGL_NO_CONTEXT; surface_ = EGL_NO_SURFACE;
        if (sws_) { sws_freeContext(sws_); sws_ = nullptr; }
        if (converted_) { av_frame_free(&converted_); converted_ = nullptr; }
        if (window_ != nullptr) { ANativeWindow_release(window_); window_ = nullptr; }
    }

    bool makeCurrent() {
        if (!eglMakeCurrent(display_, surface_, surface_, context_)) {
            LOGE("eglMakeCurrent failed: 0x%x", eglGetError());
            return false;
        }
        return true;
    }

    void releaseCurrent() {
        eglMakeCurrent(display_, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    }

    void queryWindowSize(int& w, int& h) {
        w = ANativeWindow_getWidth(window_);
        h = ANativeWindow_getHeight(window_);
        if (w <= 0 || h <= 0) { w = 1; h = 1; }
    }

    static GLuint compile(GLenum type, const char* source) {
        GLuint shader = glCreateShader(type);
        glShaderSource(shader, 1, &source, nullptr);
        glCompileShader(shader);
        GLint ok = 0;
        glGetShaderiv(shader, GL_COMPILE_STATUS, &ok);
        if (!ok) {
            char log[1024]; glGetShaderInfoLog(shader, sizeof(log), nullptr, log);
            LOGE("shader compile failed: %s", log);
            glDeleteShader(shader);
            return 0;
        }
        return shader;
    }

    static GLuint buildProgram(const char* vsSource, const char* fsSource) {
        GLuint vs = compile(GL_VERTEX_SHADER, vsSource);
        GLuint fs = compile(GL_FRAGMENT_SHADER, fsSource);
        if (!vs || !fs) { if (vs) glDeleteShader(vs); if (fs) glDeleteShader(fs); return 0; }
        GLuint program = glCreateProgram();
        glAttachShader(program, vs);
        glAttachShader(program, fs);
        glLinkProgram(program);
        glDeleteShader(vs); glDeleteShader(fs);
        GLint ok = 0;
        glGetProgramiv(program, GL_LINK_STATUS, &ok);
        if (!ok) {
            char log[1024]; glGetProgramInfoLog(program, sizeof(log), nullptr, log);
            LOGE("program link failed: %s", log);
            glDeleteProgram(program);
            return 0;
        }
        return program;
    }

    void renderConverted(AVFrame* frame) {
        // Anything unexpected is converted to planar 4:4:4 8-bit before rendering.
        const AVPixelFormat target = AV_PIX_FMT_YUV444P;
        sws_ = sws_getCachedContext(sws_, frame->width, frame->height, static_cast<AVPixelFormat>(frame->format),
                                    frame->width, frame->height, target, SWS_BILINEAR, nullptr, nullptr, nullptr);
        if (!sws_) return;
        if (!converted_) {
            converted_ = av_frame_alloc();
            if (!converted_) return;
        }
        if (converted_->width != frame->width || converted_->height != frame->height || converted_->format != target) {
            av_frame_unref(converted_);
            converted_->width = frame->width; converted_->height = frame->height; converted_->format = target;
            if (av_frame_get_buffer(converted_, 32) < 0) return;
        }
        sws_scale(sws_, frame->data, frame->linesize, 0, frame->height, converted_->data, converted_->linesize);
        const uint8_t* planes[3] = {converted_->data[0], converted_->data[1], converted_->data[2]};
        int strides[3] = {converted_->linesize[0], converted_->linesize[1], converted_->linesize[2]};
        uploadAndDraw(planes, strides, frame->width, frame->height, 0, 0, false, frame->color_range == AVCOL_RANGE_JPEG, false, nullptr);
        eglSwapBuffers(display_, surface_);
    }

    void uploadPlaneContiguous(int slot, int index, const uint8_t* data, int texW, int height, bool tenBit) {
        glActiveTexture(GL_TEXTURE0 + index);
        glBindTexture(GL_TEXTURE_2D, textures_[slot][index]);
        glPixelStorei(GL_UNPACK_ALIGNMENT, 1);
        glPixelStorei(GL_UNPACK_ROW_LENGTH, 0);
        if (texWidth_[slot][index] != texW || texHeight_[slot][index] != height || texTenBit_[slot][index] != tenBit) {
            texWidth_[slot][index] = texW;
            texHeight_[slot][index] = height;
            texTenBit_[slot][index] = tenBit;
            GLint filter = tenBit ? GL_NEAREST : GL_LINEAR;
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, filter);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, filter);
            if (tenBit) {
                glTexImage2D(GL_TEXTURE_2D, 0, GL_R16UI, texW, height, 0, GL_RED_INTEGER, GL_UNSIGNED_SHORT, data);
            } else {
                glTexImage2D(GL_TEXTURE_2D, 0, GL_R8, texW, height, 0, GL_RED, GL_UNSIGNED_BYTE, data);
            }
        } else {
            if (tenBit) {
                glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, texW, height, GL_RED_INTEGER, GL_UNSIGNED_SHORT, data);
            } else {
                glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, texW, height, GL_RED, GL_UNSIGNED_BYTE, data);
            }
        }
    }

    void uploadAndDraw(const uint8_t* planes[3], const int strides[3], int width, int height,
                       int shiftX, int shiftY, bool tenBit, bool fullRange, bool pq,
                       AVFrame* frameForSlot = nullptr) {
        (void)frameForSlot;
        const int bps = tenBit ? 2 : 1;
        const int cw = (width + (1 << shiftX) - 1) >> shiftX;
        const int ch = (height + (1 << shiftY) - 1) >> shiftY;
        const int yTexW = std::max(width, strides[0] / bps);
        const int uTexW = std::max(cw, strides[1] / bps);
        const int vTexW = std::max(cw, strides[2] / bps);

        // Ping-pong between two texture sets so uploading frame N never stalls waiting for the
        // GPU to finish sampling frame N-1. Sizing each texture to stride/bps keeps
        // GL_UNPACK_ROW_LENGTH at 0 so Mali uploads each plane as one contiguous transfer.
        const int slot = texSlot_;
        texSlot_ = (texSlot_ + 1) % kTexSlots;
        uploadPlaneContiguous(slot, 0, planes[0], yTexW, height, tenBit);
        uploadPlaneContiguous(slot, 1, planes[1], uTexW, ch, tenBit);
        uploadPlaneContiguous(slot, 2, planes[2], vTexW, ch, tenBit);
        glPixelStorei(GL_UNPACK_ALIGNMENT, 4);

        int winW = 0, winH = 0;
        queryWindowSize(winW, winH);
        const float frameAspect = static_cast<float>(width) / static_cast<float>(std::max(1, height));
        const float viewAspect = static_cast<float>(winW) / static_cast<float>(std::max(1, winH));
        int vw = winW, vh = winH;
        if (frameAspect > viewAspect) vh = static_cast<int>(winW / frameAspect);
        else vw = static_cast<int>(winH * frameAspect);
        if (vw < winW || vh < winH) {
            glViewport(0, 0, winW, winH);
            glClearColor(0.0f, 0.0f, 0.0f, 1.0f);
            glClear(GL_COLOR_BUFFER_BIT);
        }
        glViewport((winW - vw) / 2, (winH - vh) / 2, std::max(1, vw), std::max(1, vh));

        // Clamp horizontal UV inside the valid pixel area so bilinear filtering never samples
        // FFmpeg's row-padding bytes on the right edge.
        const float maxUY = (yTexW > width) ? (static_cast<float>(width) - 0.5f) / static_cast<float>(yTexW) : 1.0f;
        const float maxUU = (uTexW > cw) ? (static_cast<float>(cw) - 0.5f) / static_cast<float>(uTexW) : 1.0f;
        const float maxUV = (vTexW > cw) ? (static_cast<float>(cw) - 0.5f) / static_cast<float>(vTexW) : 1.0f;

        GLuint program = tenBit ? program10_ : program8_;
        glUseProgram(program);
        glActiveTexture(GL_TEXTURE0); glBindTexture(GL_TEXTURE_2D, textures_[slot][0]);
        glActiveTexture(GL_TEXTURE1); glBindTexture(GL_TEXTURE_2D, textures_[slot][1]);
        glActiveTexture(GL_TEXTURE2); glBindTexture(GL_TEXTURE_2D, textures_[slot][2]);
        if (tenBit) {
            glUniform3f(u10MaxU_, maxUY, maxUU, maxUV);
        } else {
            glUniform1f(u8FullRange_, fullRange ? 1.0f : 0.0f);
            glUniform1f(u8UsePq_, pq ? 1.0f : 0.0f);
            glUniform3f(u8MaxU_, maxUY, maxUU, maxUV);
        }
        glDrawArrays(GL_TRIANGLES, 0, 3);
    }
};

const char* EglRenderer::kVertexShader = R"(#version 300 es
out vec2 vUv;
void main() {
    vec2 pos = vec2((gl_VertexID == 1) ? 3.0 : -1.0, (gl_VertexID == 2) ? 3.0 : -1.0);
    vUv = vec2(pos.x * 0.5 + 0.5, 0.5 - pos.y * 0.5);
    gl_Position = vec4(pos, 0.0, 1.0);
}
)";

const char* EglRenderer::kFragment8 = R"(#version 300 es
precision mediump float;
in vec2 vUv;
out vec4 fragColor;
uniform sampler2D texY;
uniform sampler2D texU;
uniform sampler2D texV;
uniform float fullRange;
uniform float usePq;
uniform vec3 maxU;

vec3 matrix(float y, float u, float v) {
    if (fullRange > 0.5) {
        u -= 0.5; v -= 0.5;
    } else {
        y = (y - 16.0 / 255.0) * (255.0 / 219.0);
        u = (u - 128.0 / 255.0) * (255.0 / 224.0);
        v = (v - 128.0 / 255.0) * (255.0 / 224.0);
    }
    return vec3(y + 1.5748 * v, y - 0.1873 * u - 0.4681 * v, y + 1.8556 * u);
}

vec3 srgb(vec3 c) {
    c = clamp(c, 0.0, 1.0);
    return mix(12.92 * c, 1.055 * pow(c, vec3(1.0 / 2.4)) - 0.055, step(vec3(0.0031308), c));
}

float pq(float v) {
    const float m1 = 0.1593017578125;
    const float m2 = 78.84375;
    const float c1 = 0.8359375;
    const float c2 = 18.8515625;
    const float c3 = 18.6875;
    float vp = pow(clamp(v, 0.0, 1.0), 1.0 / m2);
    float l = pow(max(vp - c1, 0.0) / max(c2 - c3 * vp, 1e-5), 1.0 / m1);
    return l * 100.0; // 100 nits maps to SDR white
}

void main() {
    float y = texture(texY, vec2(vUv.x * maxU.x, vUv.y)).r;
    float u = texture(texU, vec2(vUv.x * maxU.y, vUv.y)).r;
    float v = texture(texV, vec2(vUv.x * maxU.z, vUv.y)).r;
    vec3 rgb = matrix(y, u, v);
    if (usePq > 0.5) rgb = srgb(vec3(pq(rgb.r), pq(rgb.g), pq(rgb.b)));
    fragColor = vec4(clamp(rgb, 0.0, 1.0), 1.0);
}
)";

const char* EglRenderer::kFragment10 = R"(#version 300 es
precision highp float;
precision highp usampler2D;
in vec2 vUv;
out vec4 fragColor;
uniform usampler2D texY;
uniform usampler2D texU;
uniform usampler2D texV;
uniform vec3 maxU;

float pq(float v) {
    const float m1 = 0.1593017578125;
    const float m2 = 78.84375;
    const float c1 = 0.8359375;
    const float c2 = 18.8515625;
    const float c3 = 18.6875;
    float vp = pow(clamp(v, 0.0, 1.0), 1.0 / m2);
    float l = pow(max(vp - c1, 0.0) / max(c2 - c3 * vp, 1e-5), 1.0 / m1);
    return l * 100.0;
}

vec3 srgb(vec3 c) {
    c = clamp(c, 0.0, 1.0);
    return mix(12.92 * c, 1.055 * pow(c, vec3(1.0 / 2.4)) - 0.055, step(vec3(0.0031308), c));
}

void main() {
    // HEVC Main 4:4:4 10 from a Mac: full range, BT.709 matrix, PQ transfer, Display P3 primaries.
    float y = float(texture(texY, vec2(vUv.x * maxU.x, vUv.y)).r) / 1023.0;
    float u = float(texture(texU, vec2(vUv.x * maxU.y, vUv.y)).r) / 1023.0 - 0.5;
    float v = float(texture(texV, vec2(vUv.x * maxU.z, vUv.y)).r) / 1023.0 - 0.5;
    vec3 rgb = vec3(y + 1.5748 * v, y - 0.1873 * u - 0.4681 * v, y + 1.8556 * u);
    vec3 linear = vec3(pq(rgb.r), pq(rgb.g), pq(rgb.b));
    // Display P3 to sRGB (linear), then sRGB transfer. Clamp HDR highlights that exceed SDR white.
    const mat3 p3ToSrgb = mat3(
        1.2249, -0.0420, -0.0197,
       -0.2247,  1.0419, -0.0786,
        0.0000, -0.0000,  1.0983);
    linear = clamp(p3ToSrgb * linear, 0.0, 1.0);
    fragColor = vec4(srgb(linear), 1.0);
}
)";

class VideoDecoder {
public:
    std::mutex mutex;
    AVCodecContext* context = nullptr;
    int codecId = -1;
    EglRenderer renderer;
    std::vector<uint8_t> scratch;
    int64_t framesDecoded = 0;
    int64_t framesRendered = 0;
    std::atomic<int64_t> framesDropped{0};
    int64_t decProfLastUs = 0;
    int decProfCalls = 0;
    int decProfOut = 0;
    int64_t decProfTotalUs = 0;
    int64_t decProfMaxUs = 0;
    int64_t decProfBytes = 0;

    // Rendering is decoupled from decoding and always uses the newest picture. An e-ink panel
    // takes 200-400 ms to refresh a full screen and blocks eglSwapBuffers for that long; decoding
    // on the same thread would queue every picture behind the panel and turn a click into many
    // seconds of lag. Decoding now replaces the one pending frame, and the render thread draws
    // whatever is newest when the panel is ready, so the screen is never more than one refresh old.
    std::mutex renderMutex;
    std::condition_variable renderCv;
    std::thread renderThread;
    AVFrame* pendingFrame = nullptr;
    // Surface attach/detach is ordered: surfaceChanged sends null then the new Surface, and both
    // must run so the EGL surface is recreated for the new size.
    std::deque<ANativeWindow*> pendingWindows;
    bool renderStopped = false;

    VideoDecoder() {
        renderThread = std::thread([this] { renderLoop(); });
    }

    ~VideoDecoder() {
        {
            std::lock_guard<std::mutex> guard(renderMutex);
            renderStopped = true;
            if (pendingFrame) { av_frame_free(&pendingFrame); pendingFrame = nullptr; }
            for (ANativeWindow* window : pendingWindows) if (window) ANativeWindow_release(window);
            pendingWindows.clear();
        }
        renderCv.notify_all();
        if (renderThread.joinable()) renderThread.join();
        if (context) avcodec_free_context(&context);
    }

    void setWindow(ANativeWindow* window) {
        {
            std::lock_guard<std::mutex> guard(renderMutex);
            if (renderStopped) {
                if (window) ANativeWindow_release(window);
                return;
            }
            pendingWindows.push_back(window);
        }
        renderCv.notify_one();
    }

    void submitFrame(AVFrame* frame) {
        AVFrame* copy = av_frame_clone(frame);
        if (!copy) return;
        {
            std::lock_guard<std::mutex> guard(renderMutex);
            if (renderStopped) { av_frame_free(&copy); return; }
            if (pendingFrame) { av_frame_free(&pendingFrame); framesDropped.fetch_add(1, std::memory_order_relaxed); }
            pendingFrame = copy;
        }
        renderCv.notify_one();
    }

    void renderLoop() {
        setpriority(PRIO_PROCESS, 0, -4);
        while (true) {
            AVFrame* frame = nullptr;
            std::deque<ANativeWindow*> windows;
            {
                std::unique_lock<std::mutex> lock(renderMutex);
                renderCv.wait(lock, [this] { return renderStopped || !pendingWindows.empty() || pendingFrame != nullptr; });
                if (renderStopped) {
                    if (pendingFrame) { av_frame_free(&pendingFrame); pendingFrame = nullptr; }
                    for (ANativeWindow* window : pendingWindows) if (window) ANativeWindow_release(window);
                    pendingWindows.clear();
                    break;
                }
                windows.swap(pendingWindows);
                if (pendingFrame) { frame = pendingFrame; pendingFrame = nullptr; }
            }
            for (ANativeWindow* window : windows) renderer.setWindow(window);
            if (frame) {
                if (renderer.hasWindow()) {
                    int64_t dropped = framesDropped.exchange(0, std::memory_order_relaxed);
                    renderer.render(frame, dropped);
                    framesRendered++;
                }
                av_frame_free(&frame);
            }
        }
        renderer.setWindow(nullptr);
    }

    bool ensureCodec(int wanted) {
        if (context && codecId == wanted) return true;
        if (context) avcodec_free_context(&context);
        AVCodecID id = wanted == CODEC_H264 ? AV_CODEC_ID_H264 : AV_CODEC_ID_HEVC;
        const AVCodec* codec = avcodec_find_decoder(id);
        if (!codec) { LOGE("FFmpeg has no decoder for codec %d", wanted); return false; }
        context = avcodec_alloc_context3(codec);
        if (!context) return false;
        // FFmpeg 7.1's HEVC slice threading can stall inside WPP progress waits; frame threads
        // decode several pictures in parallel instead, which matters for software 4:4:4 decoding.
        context->flags2 |= AV_CODEC_FLAG2_FAST;
        context->thread_count = 4;
        context->thread_type = FF_THREAD_FRAME;
        context->err_recognition = 0;
        int status = avcodec_open2(context, codec, nullptr);
        if (status < 0) {
            LOGE("avcodec_open2 failed: %s", avError(status).c_str());
            avcodec_free_context(&context);
            return false;
        }
        codecId = wanted;
        LOGI("decoder opened: %s", codec->name);
        return true;
    }

    void flush() {
        if (context) avcodec_flush_buffers(context);
    }

    int64_t decode(const uint8_t* data, size_t size, int64_t pts, int wantedCodec) {
        const int64_t startedUs = av_gettime_relative();
        if (!ensureCodec(wantedCodec)) return -1;
        AVPacket* packet = av_packet_alloc();
        if (!packet) return -1;
        if (av_new_packet(packet, static_cast<int>(size)) < 0) { av_packet_free(&packet); return -1; }
        std::memcpy(packet->data, data, size);
        packet->pts = pts;
        packet->dts = pts;
        int status = avcodec_send_packet(context, packet);
        av_packet_free(&packet);
        if (status < 0 && status != AVERROR(EAGAIN)) {
            LOGW("send_packet: %s", avError(status).c_str());
            return -1;
        }
        int64_t decodedPts = -1;
        AVFrame* frame = av_frame_alloc();
        if (!frame) return -1;
        while (true) {
            int received = avcodec_receive_frame(context, frame);
            if (received == AVERROR(EAGAIN) || received == AVERROR_EOF) break;
            if (received < 0) {
                LOGW("receive_frame: %s", avError(received).c_str());
                break;
            }
            decodedPts = frame->best_effort_timestamp != AV_NOPTS_VALUE ? frame->best_effort_timestamp : frame->pts;
            submitFrame(frame);
            framesDecoded++;
            av_frame_unref(frame);
        }
        av_frame_free(&frame);
        const int64_t nowUs = av_gettime_relative();
        const int64_t elapsedUs = nowUs - startedUs;
        const int64_t elapsedMs = elapsedUs / 1000;
        if (framesDecoded <= 3) {
            LOGI("decoded pts=%lld in %lld ms (frames %lld)", static_cast<long long>(decodedPts), static_cast<long long>(elapsedMs), static_cast<long long>(framesDecoded));
        }
        decProfCalls++;
        if (decodedPts >= 0) decProfOut++;
        decProfTotalUs += elapsedUs;
        if (elapsedUs > decProfMaxUs) decProfMaxUs = elapsedUs;
        decProfBytes += static_cast<int64_t>(size);
        if (decProfLastUs == 0) decProfLastUs = nowUs;
        else if (nowUs - decProfLastUs >= 1000000) {
            const double sec = (nowUs - decProfLastUs) / 1e6;
            const int n = std::max(1, decProfCalls);
            __android_log_print(ANDROID_LOG_INFO, "BlizkoPerf",
                "DECODE in=%.1f/s out=%.1f/s avg=%.2fms max=%.2fms Mbps=%.2f",
                decProfCalls / sec, decProfOut / sec,
                decProfTotalUs / 1000.0 / n, decProfMaxUs / 1000.0,
                (decProfBytes * 8.0 / 1e6) / sec);
            decProfLastUs = nowUs;
            decProfCalls = decProfOut = 0;
            decProfTotalUs = decProfMaxUs = decProfBytes = 0;
        }
        return decodedPts;
    }
};

} // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_app_bystarlight_blizko_media_NativeVideoDecoder_nativeCreate(JNIEnv*, jclass) {
    auto* decoder = new VideoDecoder();
    LOGI("created");
    return reinterpret_cast<jlong>(decoder);
}

extern "C" JNIEXPORT void JNICALL
Java_app_bystarlight_blizko_media_NativeVideoDecoder_nativeDestroy(JNIEnv*, jclass, jlong handle) {
    auto* decoder = reinterpret_cast<VideoDecoder*>(handle);
    if (!decoder) return;
    delete decoder;
}

extern "C" JNIEXPORT void JNICALL
Java_app_bystarlight_blizko_media_NativeVideoDecoder_nativeSetSurface(JNIEnv* env, jclass, jlong handle, jobject surface) {
    auto* decoder = reinterpret_cast<VideoDecoder*>(handle);
    if (!decoder) return;
    ANativeWindow* window = surface ? ANativeWindow_fromSurface(env, surface) : nullptr;
    decoder->setWindow(window);
}

extern "C" JNIEXPORT jlong JNICALL
Java_app_bystarlight_blizko_media_NativeVideoDecoder_nativeDecode(
        JNIEnv* env, jclass, jlong handle, jbyteArray data, jlong pts, jint codec) {
    auto* decoder = reinterpret_cast<VideoDecoder*>(handle);
    if (!decoder || !data) return -1;
    const jsize length = env->GetArrayLength(data);
    std::lock_guard<std::mutex> guard(decoder->mutex);
    decoder->scratch.resize(static_cast<size_t>(length) + AV_INPUT_BUFFER_PADDING_SIZE);
    env->GetByteArrayRegion(data, 0, length, reinterpret_cast<jbyte*>(decoder->scratch.data()));
    std::memset(decoder->scratch.data() + length, 0, AV_INPUT_BUFFER_PADDING_SIZE);
    return decoder->decode(decoder->scratch.data(), static_cast<size_t>(length), pts, codec);
}

extern "C" JNIEXPORT void JNICALL
Java_app_bystarlight_blizko_media_NativeVideoDecoder_nativeRequestKeyframe(JNIEnv*, jclass, jlong handle) {
    auto* decoder = reinterpret_cast<VideoDecoder*>(handle);
    if (!decoder) return;
    std::lock_guard<std::mutex> guard(decoder->mutex);
    decoder->flush();
}

extern "C" JNIEXPORT jint JNICALL
Java_app_bystarlight_blizko_media_NativeVideoDecoder_nativeFramesDecoded(JNIEnv*, jclass, jlong handle) {
    auto* decoder = reinterpret_cast<VideoDecoder*>(handle);
    if (!decoder) return 0;
    std::lock_guard<std::mutex> guard(decoder->mutex);
    return static_cast<jint>(decoder->framesDecoded);
}

extern "C" JNIEXPORT jstring JNICALL
Java_app_bystarlight_blizko_media_NativeVideoDecoder_nativeDecoderName(JNIEnv* env, jclass) {
    return env->NewStringUTF("FFmpeg 7.1 HEVC/H.264 (4:4:4 8/10-bit)");
}
