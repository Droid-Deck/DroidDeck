#pragma once
#include <jni.h>

namespace droiddeck::viture {
inline bool command_allowed(JNIEnv* env, jobject supplier) {
    if (!supplier) return false;
    const auto type = env->GetObjectClass(supplier);
    if (!type) return false;
    const auto method = env->GetMethodID(type, "getAsBoolean", "()Z");
    env->DeleteLocalRef(type);
    if (!method) return false;
    const auto result = env->CallBooleanMethod(supplier, method);
    return !env->ExceptionCheck() && result == JNI_TRUE;
}
}
