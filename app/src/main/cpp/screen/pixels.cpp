// SPDX-License-Identifier: LGPL-2.1-or-later
// 把系统截屏拷成普通内存里的图。用系统自带的 Bitmap.copy 会占住画界面的线程十几到几十毫秒，动画就卡一下；
// 截屏的缓冲区本来就允许 CPU 读，在后台线程直接拷就行。minSdk 比这几个函数低，运行时再找。
#include <android/bitmap.h>
#include <android/hardware_buffer.h>
#include <dlfcn.h>
#include <jni.h>
#include <cstdint>
#include <cstring>

namespace {
struct Api {
  AHardwareBuffer *(*from)(JNIEnv *, jobject) = nullptr;
  void (*describe)(const AHardwareBuffer *, AHardwareBuffer_Desc *) = nullptr;
  int (*lock)(AHardwareBuffer *, uint64_t, int32_t, const ARect *, void **) = nullptr;
  int (*unlock)(AHardwareBuffer *, int32_t *) = nullptr;
  bool ready = false;
  Api() {
    void *a = dlopen("libandroid.so", RTLD_NOW | RTLD_LOCAL);
    void *w = dlopen("libnativewindow.so", RTLD_NOW | RTLD_LOCAL);
    if (!a || !w) return;
    from = reinterpret_cast<decltype(from)>(dlsym(a, "AHardwareBuffer_fromHardwareBuffer"));
    describe = reinterpret_cast<decltype(describe)>(dlsym(w, "AHardwareBuffer_describe"));
    lock = reinterpret_cast<decltype(lock)>(dlsym(w, "AHardwareBuffer_lock"));
    unlock = reinterpret_cast<decltype(unlock)>(dlsym(w, "AHardwareBuffer_unlock"));
    ready = from && describe && lock && unlock;
  }
};
}  // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_org_fcitx_fcitx5_android_input_ScreenPixels_nativeCopy(JNIEnv *env, jclass, jobject buffer, jobject bitmap) {
  static const Api api;
  if (!api.ready) return JNI_FALSE;
  AHardwareBuffer *hb = api.from(env, buffer);
  if (!hb) return JNI_FALSE;
  AHardwareBuffer_Desc desc{};
  api.describe(hb, &desc);
  AndroidBitmapInfo info{};
  if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;
  if (desc.format != AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM || info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 ||
      info.width != desc.width || info.height != desc.height || desc.stride < desc.width) return JNI_FALSE;
  void *src = nullptr;
  if (api.lock(hb, AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN, -1, nullptr, &src) != 0) return JNI_FALSE;
  void *dst = nullptr;
  const bool ok = src && AndroidBitmap_lockPixels(env, bitmap, &dst) == ANDROID_BITMAP_RESULT_SUCCESS;
  if (ok) {
    const size_t line = static_cast<size_t>(desc.width) * 4;
    const size_t step = static_cast<size_t>(desc.stride) * 4;
    for (uint32_t y = 0; y < desc.height; ++y) {
      memcpy(static_cast<uint8_t *>(dst) + static_cast<size_t>(y) * info.stride, static_cast<const uint8_t *>(src) + y * step, line);
    }
    AndroidBitmap_unlockPixels(env, bitmap);
  }
  api.unlock(hb, nullptr);
  return ok ? JNI_TRUE : JNI_FALSE;
}
