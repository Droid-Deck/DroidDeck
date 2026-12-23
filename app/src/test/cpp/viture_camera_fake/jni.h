#pragma once
#include <cstdint>
#include <vector>

#define JNIEXPORT
#define JNICALL
#define JNI_TRUE true
using jlong = int64_t;
using jint = int32_t;
using jsize = int32_t;
using jbyte = int8_t;
using jobject = void*;
using jbyteArray = std::vector<jbyte>*;

struct JNIEnv {
    jobject GetObjectClass(jobject object) { return object; }
    jobject GetMethodID(jobject type, const char*, const char*) { return type; }
    void DeleteLocalRef(jobject) {}
    bool CallBooleanMethod(jobject supplier, jobject) { return *static_cast<bool*>(supplier); }
    bool ExceptionCheck() { return false; }
    jbyteArray NewByteArray(jsize size) { return new std::vector<jbyte>(size); }
    void SetByteArrayRegion(jbyteArray target, jsize offset, jsize size, const jbyte* bytes) {
        for (jsize index = 0; index < size; ++index) (*target)[offset + index] = bytes[index];
    }
};
