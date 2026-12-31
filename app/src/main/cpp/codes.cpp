// SPDX-License-Identifier: LGPL-2.1-or-later
#include <jni.h>
#include <limits>
#include "ifboard_core.h"

extern "C" JNIEXPORT jobject JNICALL
Java_org_fcitx_fcitx5_android_ifboard_CodeTable_generate(
        JNIEnv *env, jclass type, jbyteArray input, jbyteArray place) {
    const jsize inputLen = env->GetArrayLength(input);
    const jsize placeLen = env->GetArrayLength(place);
    jbyte *records = env->GetByteArrayElements(input, nullptr);
    if (!records) return nullptr;
    jbyte *position = env->GetByteArrayElements(place, nullptr);
    if (!position) {
        env->ReleaseByteArrayElements(input, records, JNI_ABORT);
        return nullptr;
    }

    IfbCodes table{};
    const auto status = ifb_codes_build(
            reinterpret_cast<const uint8_t *>(records), inputLen,
            reinterpret_cast<const uint8_t *>(position), placeLen, &table);
    env->ReleaseByteArrayElements(place, position, JNI_ABORT);
    env->ReleaseByteArrayElements(input, records, JNI_ABORT);
    if (status != 0) return nullptr;

    const auto count = table.count;
    jbyteArray bytes = nullptr;
    if (table.len <= std::numeric_limits<jsize>::max()) {
        bytes = env->NewByteArray(static_cast<jsize>(table.len));
        if (bytes && table.len != 0) {
            env->SetByteArrayRegion(bytes, 0, static_cast<jsize>(table.len),
                                    reinterpret_cast<const jbyte *>(table.data));
        }
    }
    ifb_buffer_free(&table);
    if (!bytes || env->ExceptionCheck()) return nullptr;

    const auto constructor = env->GetMethodID(type, "<init>", "(I[B)V");
    if (!constructor) return nullptr;
    return env->NewObject(type, constructor, static_cast<jint>(count), bytes);
}
