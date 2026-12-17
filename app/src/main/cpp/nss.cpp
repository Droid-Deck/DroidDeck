#include "nss_graph.h"
#include <arm_neon.h>
#include <cmath>
#include <jni.h>
#include <memory>
#include <thread>

namespace nss {
using Color = float32x4_t;
constexpr int width = W*2, height = H*2;
static Color rgb(uint32_t pixel) {
    return vcvtq_f32_u32(vmovl_u16(vget_low_u16(vmovl_u8(vcreate_u8(pixel)))));
}

static Color linear(uint32_t pixel) {
    Color c = rgb(pixel) * (1.f/255);
    return c*c;
}
static Color mapped(Color c) {
    return c * (1.f/(1.f + std::max(c[0],std::max(c[1],c[2]))));
}
static float saturate(float v) { return std::clamp(v,0.f,1.f); }

template<class F> static void rows(int count, F fn) {
    std::thread a(fn,0,count/4), b(fn,count/4,count/2), c(fn,count/2,3*count/4);
    fn(3*count/4,count);
    a.join();
    b.join();
    c.join();
}

struct Renderer {
    Graph net;
    std::vector<Color> samples = std::vector<Color>(W*H);
    std::vector<uint32_t> history = std::vector<uint32_t>(width*height);
    std::vector<uint32_t> prior = std::vector<uint32_t>(W*H);
    std::vector<float> stability = std::vector<float>(W*H);
    Clock::time_point last{};
    int phase = 0;

    float render(uint32_t* pixels, float strength, bool split, bool temporal) {
        auto now = Clock::now();
        bool warm = temporal && now-last < std::chrono::milliseconds(220);
        last = now;
        if (!warm) phase = 0;
        int sx = phase&1, sy = phase>>1;
        phase = (phase+1)%4;
        rows(H,[&](int first,int end) {
            for (int y=first;y<end;++y) for (int x=0;x<int(W);++x) {
                int i = y*W+x, j = y*2*width+2*x;
                auto color = pixels[j+sy*width+sx];
                samples[i] = linear(color);
                Color delta = vabsq_f32(rgb(pixels[j])-rgb(prior[i]));
                prior[i] = pixels[j];
                float change = std::max({delta[0],delta[1],delta[2]});
                float keep = warm ? saturate((32-change)/24) : 0.f;
                stability[i] = keep;
                auto f = net.features.data()+12*i;
                Color old = mapped(linear(history[j]))*keep;
                Color current = mapped((linear(pixels[j])+linear(pixels[j+1])+
                                        linear(pixels[j+width])+linear(pixels[j+width+1]))*.25f);
                for (int k=0;k<3;++k) {
                    f[k]=old[k];
                    f[3+k]=current[k];
                }
                f[6]=warm ? 1-keep : 0;
                for (int k=0;k<4;++k) f[7+k]=net.feedback[i*4+k]*keep;
                f[11]=warm ? saturate(change/255) : 0;
            }
        });
        float ms = net.run();
        rows(height,[&](int first,int end) {
            for (int y=first;y<end;++y) for (int x=0;x<width;++x) {
                int j = y*width+x, i = (y/2)*W+x/2;
                int ox = (x&1)^sx, oy = (y&1)^sy;
                Color m = {}, m2 = {};
                // The 2x phase selects nine channels from the predicted 6x6 kernel.
                for (int u=0;u<3;++u) {
                    int tx=std::clamp((x+ox)/2+u-1,0,int(W)-1);
                    for (int v=0;v<3;++v) {
                        int ty=std::clamp((y+oy)/2+v-1,0,int(H)-1);
                        int k=(ty/4*(W/4)+tx/4)*36+(2*u+ox)*6+2*v+oy;
                        float w=net.kernels[k];
                        Color tap=samples[ty*W+tx];
                        m=vfmaq_n_f32(m,tap,w);
                        m2=vfmaq_n_f32(m2,tap*tap,w);
                    }
                }
                float scale=1.f/std::max(.00001f,m[3]);
                m*=scale;
                auto p=net.feedback.data()+4*i;
                float theta=p[0], inv=1-theta;
                theta=theta*theta/(theta*theta+inv*inv);
                Color sigma=vsqrtq_f32(vmaxq_f32(m2*scale-m*m,vdupq_n_f32(0)))*(2.f*p[2]);
                Color old=linear(history[j]);
                Color rect=vminq_f32(m+sigma,vmaxq_f32(m-sigma,old));
                float keep=stability[i];
                Color filtered=m+(rect+(old-rect)*theta-m)*keep;
                if (!(ox|oy)) filtered+=(samples[i]-filtered)*(keep*(.05f+.35f*p[1]));
                Color result=vsqrtq_f32(vmaxq_f32(filtered,vdupq_n_f32(0)))*255.f;
                auto pack=[](Color c) {
                    return vget_lane_u32(vreinterpret_u32_u8(vqmovn_u16(vcombine_u16(
                        vqmovn_u32(vcvtnq_u32_f32(c)),vdup_n_u16(0)))),0);
                };
                history[j]=pack(result)|0xff000000;
                if (split && x == width/2) {
                    pixels[j]=0xffcaef65u;
                    continue;
                }
                if ((split && x<width/2) || strength<=0) {
                    pixels[j]=0;
                    continue;
                }
                Color src=rgb(pixels[j]);
                float opacity=std::min(strength,1.f);
                if (warm) opacity*=.25f+.75f*keep;
                Color mixed=(src+(result-src)*std::max(1.f,strength))*opacity;
                mixed[3]=255*opacity;
                pixels[j]=pack(vminq_f32(mixed,vdupq_n_f32(mixed[3])));
            }
        });
        return ms;
    }
};
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_droiddeck_launcher_NssService_open(JNIEnv* env,jobject,jstring dir,jboolean gpu,jbyteArray bytes) {
    if (env->GetArrayLength(bytes)!=nss::weightsCount*4) return 0;
    try {
        std::vector<float> weights(nss::weightsCount);
        env->GetByteArrayRegion(bytes,0,weights.size()*4,reinterpret_cast<jbyte*>(weights.data()));
        auto r=std::make_unique<nss::Renderer>();
        const char* path=env->GetStringUTFChars(dir,nullptr);
        if (!path) return 0;
        std::string folder(path);
        env->ReleaseStringUTFChars(dir,path);
        r->net.open(folder,gpu,weights.data());
        return reinterpret_cast<jlong>(r.release());
    } catch (const std::exception& e) {
        __android_log_print(ANDROID_LOG_ERROR,"ArmNSS","open: %s",e.what());
        return 0;
    }
}
extern "C" JNIEXPORT jfloat JNICALL
Java_com_droiddeck_launcher_NssService_render(JNIEnv* env,jobject,jlong handle,jobject buffer,
                                             jfloat strength,jboolean split,jboolean temporal) {
    if (!handle || env->GetDirectBufferCapacity(buffer)!=nss::width*nss::height*4) return -1;
    try {
        auto pixels=static_cast<uint32_t*>(env->GetDirectBufferAddress(buffer));
        return reinterpret_cast<nss::Renderer*>(handle)->render(pixels,strength,split,temporal);
    } catch (const std::exception& e) {
        __android_log_print(ANDROID_LOG_ERROR,"ArmNSS","frame: %s",e.what());
        return -1;
    }
}
extern "C" JNIEXPORT void JNICALL
Java_com_droiddeck_launcher_NssService_close(JNIEnv*,jobject,jlong handle) {
    delete reinterpret_cast<nss::Renderer*>(handle);
}
