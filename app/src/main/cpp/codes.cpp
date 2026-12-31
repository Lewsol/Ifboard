// SPDX-License-Identifier: LGPL-2.1-or-later
#include <jni.h>
#include <limits>
#include "ifboard_core.h"

// 所有输入只在当前调用内借用，所有输出在复制后交还给 Rust。
class Input {
public:
    Input(JNIEnv *env, jbyteArray bytes) : env(env), bytes(bytes),
            len(env->GetArrayLength(bytes)), data(reinterpret_cast<const uint8_t *>(
                    env->GetByteArrayElements(bytes, nullptr))) {}

    ~Input() {
        if (data) env->ReleaseByteArrayElements(bytes, (jbyte *) data, JNI_ABORT);
    }

    JNIEnv *env;
    jbyteArray bytes;
    jsize len;
    const uint8_t *data;
};

static jbyteArray copy(JNIEnv *env, IfbBuffer &buffer) {
    jbyteArray bytes = nullptr;
    if (!env->ExceptionCheck() && buffer.len <= std::numeric_limits<jsize>::max()) {
        const auto len = static_cast<jsize>(buffer.len);
        bytes = env->NewByteArray(len);
        if (bytes && len != 0) {
            env->SetByteArrayRegion(bytes, 0, len, reinterpret_cast<const jbyte *>(buffer.data));
        }
    }
    ifb_buffer_free(&buffer);
    return env->ExceptionCheck() ? nullptr : bytes;
}

extern "C" JNIEXPORT jobject JNICALL
Java_org_fcitx_fcitx5_android_ifboard_CodeTable_generate(
        JNIEnv *env, jclass type, jbyteArray input, jbyteArray place) {
    Input records(env, input);
    if (!records.data) return nullptr;
    Input position(env, place);
    if (!position.data) return nullptr;

    IfbCodes table{};
    if (ifb_codes_build(records.data, records.len, position.data, position.len, &table)) return nullptr;

    const auto count = table.count;
    auto bytes = copy(env, table);
    if (!bytes) return nullptr;

    const auto constructor = env->GetMethodID(type, "<init>", "(I[B)V");
    if (!constructor) return nullptr;
    return env->NewObject(type, constructor, static_cast<jint>(count), bytes);
}

extern "C" JNIEXPORT jlong JNICALL
Java_org_fcitx_fcitx5_android_ifboard_NativeCore_newDictionary(
        JNIEnv *env, jobject, jbyteArray table) {
    Input input(env, table);
    IfbDict *dict;
    if (!input.data || ifb_dict_new(input.data, input.len, &dict)) return 0;
    return reinterpret_cast<jlong>(dict);
}

extern "C" JNIEXPORT void JNICALL
Java_org_fcitx_fcitx5_android_ifboard_NativeCore_freeDictionary(
        JNIEnv *, jobject, jlong handle) {
    ifb_dict_free(reinterpret_cast<IfbDict *>(handle));
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_org_fcitx_fcitx5_android_ifboard_NativeCore_convert(
        JNIEnv *env, jobject, jlong handle, jintArray session, jbyteArray lines) {
    jint values[5];
    env->GetIntArrayRegion(session, 0, 5, values);
    if (env->ExceptionCheck()) return nullptr;

    IfbSession state{static_cast<uint32_t>(values[0]), static_cast<uint32_t>(values[1]),
                     static_cast<uint32_t>(values[2]), static_cast<uint32_t>(values[3]),
                     static_cast<uint32_t>(values[4])};
    Input input(env, lines);
    IfbBuffer words{}, codes{};
    if (!input.data || ifb_dict_convert(reinterpret_cast<IfbDict *>(handle), &state,
            input.data, input.len, &words, &codes)) return nullptr;

    auto w = copy(env, words);
    auto c = copy(env, codes);
    if (!w || !c) return nullptr;

    const jint next[]{static_cast<jint>(state.lines), static_cast<jint>(state.header),
                      static_cast<jint>(state.words), static_cast<jint>(state.codes),
                      static_cast<jint>(state.bad)};
    env->SetIntArrayRegion(session, 0, 5, next);
    auto type = env->GetObjectClass(lines);
    if (!type) return nullptr;
    auto result = env->NewObjectArray(2, type, w);
    if (result) env->SetObjectArrayElement(result, 1, c);
    return result;
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_org_fcitx_fcitx5_android_ifboard_NativeCore_mergePins(
        JNIEnv *env, jobject, jbyteArray metadata, jlong nowMs) {
    Input input(env, metadata);
    IfbBuffer indices{};
    if (!input.data || ifb_pins_merge(input.data, input.len, nowMs, &indices)) return nullptr;
    return copy(env, indices);
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_org_fcitx_fcitx5_android_ifboard_NativeCore_pinsDigest(
        JNIEnv *env, jobject, jbyteArray metadata) {
    Input input(env, metadata);
    IfbBuffer digest{};
    if (!input.data || ifb_pins_digest(input.data, input.len, &digest)) return nullptr;
    return copy(env, digest);
}
