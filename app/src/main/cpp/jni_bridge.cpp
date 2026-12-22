#include <jni.h>

#include <cstdint>
#include <new>

#include "raw_pipeline.h"

namespace {

hdr::RawPipeline* toPipeline(jlong handle) {
    return reinterpret_cast<hdr::RawPipeline*>(static_cast<intptr_t>(handle));
}

}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_ahmed_hdrlutcamera_NativeRawProcessor_nativeCreate(JNIEnv* /*env*/, jobject /*thiz*/) {
    try {
        hdr::RawPipeline* pipeline = new (std::nothrow) hdr::RawPipeline();
        return reinterpret_cast<jlong>(pipeline);
    } catch (...) {
        return 0;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_ahmed_hdrlutcamera_NativeRawProcessor_nativeDestroy(JNIEnv* /*env*/, jobject /*thiz*/,
                                                             jlong handle) {
    delete toPipeline(handle);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_ahmed_hdrlutcamera_NativeRawProcessor_nativeSetLut(JNIEnv* env, jobject /*thiz*/,
                                                            jlong handle, jfloatArray data,
                                                            jint size) {
    hdr::RawPipeline* pipeline = toPipeline(handle);
    if (pipeline == nullptr || data == nullptr) return JNI_FALSE;
    if (size != hdr::kLutSize) return JNI_FALSE;
    if (env->GetArrayLength(data) != hdr::kLutValues) return JNI_FALSE;

    jboolean result = JNI_FALSE;
    jfloat* elements = env->GetFloatArrayElements(data, nullptr);
    if (elements != nullptr) {
        try {
            result = pipeline->setLut(elements, static_cast<int>(size)) ? JNI_TRUE : JNI_FALSE;
        } catch (...) {
            result = JNI_FALSE;
        }
        env->ReleaseFloatArrayElements(data, elements, JNI_ABORT);
    }
    return result;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_ahmed_hdrlutcamera_NativeRawProcessor_nativeCopyRaw(JNIEnv* env, jobject /*thiz*/,
                                                             jlong handle, jobject buffer,
                                                             jint width, jint height,
                                                             jint rowStride, jint pixelStride) {
    hdr::RawPipeline* pipeline = toPipeline(handle);
    if (pipeline == nullptr || buffer == nullptr) return JNI_FALSE;
    if (env->GetDirectBufferAddress(buffer) == nullptr) return JNI_FALSE;
    const uint8_t* source = static_cast<const uint8_t*>(env->GetDirectBufferAddress(buffer));
    const jlong capacity = env->GetDirectBufferCapacity(buffer);
    if (capacity <= 0) return JNI_FALSE;

    try {
        return pipeline->copyRaw(source, static_cast<size_t>(capacity), static_cast<int>(width),
                                 static_cast<int>(height), static_cast<int>(rowStride),
                                 static_cast<int>(pixelStride))
                   ? JNI_TRUE
                   : JNI_FALSE;
    } catch (...) {
        return JNI_FALSE;
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_ahmed_hdrlutcamera_NativeRawProcessor_nativeProcess(
    JNIEnv* env, jobject /*thiz*/, jlong handle, jint width, jint height, jint arrangement,
    jfloat blackR, jfloat blackGr, jfloat blackGb, jfloat blackB, jfloat whiteLevel, jfloat gainR,
    jfloat gainGr, jfloat gainGb, jfloat gainB, jfloatArray ccmArray, jint rotationDegrees,
    jint outWidth, jint outHeight, jobject outBuffer) {
    hdr::RawPipeline* pipeline = toPipeline(handle);
    if (pipeline == nullptr || ccmArray == nullptr || outBuffer == nullptr) return JNI_FALSE;
    if (env->GetArrayLength(ccmArray) != 9) return JNI_FALSE;
    if (env->GetDirectBufferAddress(outBuffer) == nullptr) return JNI_FALSE;
    if (outWidth <= 0 || outHeight <= 0) return JNI_FALSE;

    uint8_t* destination = static_cast<uint8_t*>(env->GetDirectBufferAddress(outBuffer));
    const jlong capacity = env->GetDirectBufferCapacity(outBuffer);
    const jlong needed = static_cast<jlong>(outWidth) * static_cast<jlong>(outHeight) * 4;
    if (capacity < needed) return JNI_FALSE;

    hdr::RawParams params;
    params.width = static_cast<int>(width);
    params.height = static_cast<int>(height);
    params.arrangement = static_cast<int>(arrangement);
    params.black[0] = static_cast<float>(blackR);
    params.black[1] = static_cast<float>(blackGr);
    params.black[2] = static_cast<float>(blackGb);
    params.black[3] = static_cast<float>(blackB);
    params.whiteLevel = static_cast<float>(whiteLevel);
    params.gain[0] = static_cast<float>(gainR);
    params.gain[1] = static_cast<float>(gainGr);
    params.gain[2] = static_cast<float>(gainGb);
    params.gain[3] = static_cast<float>(gainB);
    params.rotationDegrees = static_cast<int>(rotationDegrees);

    jboolean result = JNI_FALSE;
    jfloat* elements = env->GetFloatArrayElements(ccmArray, nullptr);
    if (elements != nullptr) {
        for (int i = 0; i < 9; ++i) {
            params.ccm[i] = static_cast<float>(elements[i]);
        }
        env->ReleaseFloatArrayElements(ccmArray, elements, JNI_ABORT);
        try {
            result = pipeline->process(params, static_cast<int>(outWidth), static_cast<int>(outHeight),
                                       destination)
                         ? JNI_TRUE
                         : JNI_FALSE;
        } catch (...) {
            result = JNI_FALSE;
        }
    }
    return result;
}
