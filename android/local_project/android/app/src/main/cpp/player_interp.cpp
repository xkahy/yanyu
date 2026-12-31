// 兼容：NDK 28 的 libc++ 已无 std::__ndk1::__hash_memory，而 ncnn-20261020 预编译的 libglslang.a 引用了它（链接期缺符号）
// 这里提供一个等价的 FNV-1a 实现，仅供 glslang 内部 hash 用（不影响 RIFE 数值）。
#include <cstddef>
#include <cstdint>
namespace std { inline namespace __ndk1 {
size_t __hash_memory(const void* ptr, size_t len) noexcept {
    const unsigned char* p = (const unsigned char*)ptr;
    uint64_t h = 0xcbf29ce484222325ULL;
    for (size_t i = 0; i < len; ++i) { h ^= p[i]; h *= 0x100000001b3ULL; }
    return (size_t)h;
}
} }
// 1.5.64：播放器 RIFE-lite 插帧 native（ncnn + Vulkan，CPU 回退）—— 实验版
// 模型：rife-v4.6 ncnn（in0=prev, in1=cur, in2=timestep 1ch, out0=中间帧 RGB 0..1）
// 接口（JNI）：init(param, bin, useVulkan) / interpolate(prevRGBA, curRGBA, outRGBA, w, h, timestep) / release()
// 输入输出：直接 ByteBuffer（RGBA8888，w*h*4），在 GL 线程 readPixels 后的帧字节。
#include <jni.h>
#include <android/log.h>
#include <mutex>
#include <chrono>
#include <cstring>
#include <cmath>
#include <vector>
#include <string>

#include "net.h"
#include "gpu.h"
#include "rife_ops.h" // 1.5.67：RIFE 自定义层 rife.Warp
DEFINE_LAYER_CREATOR(Warp)

#define TAG "YanYuRemote"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

static ncnn::Net g_net;
static bool g_ready = false;
static bool g_vulkan = false;
static std::mutex g_mtx;
static std::string g_err; // 1.5.66：最近一次 nativeInit 失败原因

extern "C" JNIEXPORT jboolean JNICALL
Java_com_yanyu_remote_PlayerInterp_nativeInit(JNIEnv* env, jclass, jstring paramPath, jstring binPath, jboolean useVulkan) {
    std::lock_guard<std::mutex> lk(g_mtx);
    if (g_ready) return JNI_TRUE;
    if (paramPath == nullptr || binPath == nullptr) return JNI_FALSE;
    const char* pp = env->GetStringUTFChars(paramPath, nullptr);
    const char* bp = env->GetStringUTFChars(binPath, nullptr);
    // 1.5.85：Vulkan 初始化对照 nihui/rife-ncnn-vulkan 官方流程：create_gpu_instance() → get_gpu_device(0) → net.set_vulkan_device(vkdev)，
    // 且必须在 load_param/load_model 之前（否则各层（含 rife.Warp）建 pipeline 时 vkdev 为空 → pipeline=0 → forward 空指针闪退）。
    if (useVulkan) {
        int cr = ncnn::create_gpu_instance();
        int gcnt = ncnn::get_gpu_count();
        const ncnn::VulkanDevice* vkdev = gcnt > 0 ? ncnn::get_gpu_device(0) : nullptr;
        if (!vkdev || !vkdev->is_valid()) {
            g_err = "vulkan gpu unavailable: create_gpu_instance=" + std::to_string(cr) + " count=" + std::to_string(gcnt);
            LOGE("[player][interp] %s", g_err.c_str());
            g_net.clear();
            return JNI_FALSE;
        }
        g_net.opt.use_vulkan_compute = true;
        g_net.set_vulkan_device(vkdev);
        g_net.opt.use_fp16_packed = vkdev->info.support_fp16_packed();
        g_net.opt.use_fp16_storage = vkdev->info.support_fp16_storage();
        g_net.opt.use_fp16_arithmetic = vkdev->info.support_fp16_arithmetic();
        LOGI("[player][interp] vulkan gpu=%s api=%u fp16_packed=%d fp16_storage=%d fp16_arith=%d", vkdev->info.device_name(), (unsigned)vkdev->info.api_version(), (int)g_net.opt.use_fp16_packed, (int)g_net.opt.use_fp16_storage, (int)g_net.opt.use_fp16_arithmetic);
    } else {
        g_net.opt.use_vulkan_compute = false;
    }
    // 1.5.72：不再强制 fp16（部分 GPU 不支持 fp16 存储/计算会崩）；交给 ncnn 默认/设备能力判断
    g_net.opt.num_threads = 4;
    // 1.5.67：注册 RIFE 自定义层（param 中 rife.Warp ×8）；否则 load_param 返回 -1
    g_net.register_custom_layer("rife.Warp", Warp_layer_creator);
    int r1 = g_net.load_param(pp);
    int r2 = g_net.load_model(bp);
    if (pp) env->ReleaseStringUTFChars(paramPath, pp);
    if (bp) env->ReleaseStringUTFChars(binPath, bp);
    if (r1 != 0 || r2 != 0) {
        g_err = "ncnn load failed: load_param=" + std::to_string(r1) + " load_model=" + std::to_string(r2) + " vulkan=" + (useVulkan ? "1" : "0");
        LOGE("[player][interp] %s", g_err.c_str());
        g_net.clear();
        return JNI_FALSE;
    }
    g_err.clear();
    g_vulkan = useVulkan ? true : false;
    g_ready = true;
    LOGI("[player][interp] ncnn ready vulkan=%d", g_vulkan ? 1 : 0);
    return JNI_TRUE;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_yanyu_remote_PlayerInterp_nativeLastError(JNIEnv* env, jclass) {
    return env->NewStringUTF(g_err.c_str());
}

extern "C" JNIEXPORT jfloat JNICALL
Java_com_yanyu_remote_PlayerInterp_nativeInterpolate(JNIEnv* env, jclass, jobject prevBuf, jobject curBuf, jobject outBuf, jint w, jint h, jfloat timestep) {
    if (!g_ready) return -1.0f;
    if (w <= 0 || h <= 0) return -1.0f;
    unsigned char* p = (unsigned char*)env->GetDirectBufferAddress(prevBuf);
    unsigned char* c = (unsigned char*)env->GetDirectBufferAddress(curBuf);
    unsigned char* o = (unsigned char*)env->GetDirectBufferAddress(outBuf);
    if (p == nullptr || c == nullptr || o == nullptr) return -1.0f;

    std::lock_guard<std::mutex> lk(g_mtx);
    auto t0 = std::chrono::steady_clock::now();
        const float norm3[3] = {1.0f / 255.0f, 1.0f / 255.0f, 1.0f / 255.0f};
        ncnn::Mat in0 = ncnn::Mat::from_pixels(p, ncnn::Mat::PIXEL_RGBA2RGB, w, h);
        ncnn::Mat in1 = ncnn::Mat::from_pixels(c, ncnn::Mat::PIXEL_RGBA2RGB, w, h);
        in0.substract_mean_normalize(nullptr, norm3);
        in1.substract_mean_normalize(nullptr, norm3);

        // timestep plane (1 ch, 0..1)
        std::vector<unsigned char> ts((size_t)w * (size_t)h);
        unsigned char tv = (unsigned char)std::lround((double)timestep * 255.0);
        std::memset(ts.data(), tv, ts.size());
        ncnn::Mat in2 = ncnn::Mat::from_pixels(ts.data(), ncnn::Mat::PIXEL_GRAY, w, h);
        const float norm1[1] = {1.0f / 255.0f};
        in2.substract_mean_normalize(nullptr, norm1);

        ncnn::Extractor ex = g_net.create_extractor();
        ex.set_light_mode(true);
        ex.input("in0", in0);
        ex.input("in1", in1);
        ex.input("in2", in2);
        ncnn::Mat out;
        int ret = ex.extract("out0", out);
        if (ret != 0) {
            g_err = "extract out0 failed ret=" + std::to_string(ret);
            LOGE("[player][interp] %s", g_err.c_str());
            return -1.0f;
        }
        out.to_pixels(o, ncnn::Mat::PIXEL_RGB2RGBA);
    auto t1 = std::chrono::steady_clock::now();
    return (float)std::chrono::duration_cast<std::chrono::microseconds>(t1 - t0).count() / 1000.0f;
}

extern "C" JNIEXPORT void JNICALL
Java_com_yanyu_remote_PlayerInterp_nativeRelease(JNIEnv*, jclass) {
    std::lock_guard<std::mutex> lk(g_mtx);
    g_net.clear();
    if (g_vulkan) {
        g_vulkan = false;
        ncnn::destroy_gpu_instance();
    }
    g_ready = false;
    LOGI("[player][interp] ncnn released");
}
