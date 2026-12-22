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
                                                             jlong handle, jint slot,
                                                             jobject buffer, jint width, jint height,
                                                             jint rowStride, jint pixelStride) {
    hdr::RawPipeline* pipeline = toPipeline(handle);
    if (pipeline == nullptr || buffer == nullptr) return JNI_FALSE;
    const uint8_t* source = static_cast<const uint8_t*>(env->GetDirectBufferAddress(buffer));
    if (source == nullptr) return JNI_FALSE;
    const jlong capacity = env->GetDirectBufferCapacity(buffer);
    if (capacity <= 0) return JNI_FALSE;

    try {
        return pipeline->copyRaw(static_cast<int>(slot), source, static_cast<size_t>(capacity),
                                 static_cast<int>(width), static_cast<int>(height),
                                 static_cast<int>(rowStride), static_cast<int>(pixelStride))
                   ? JNI_TRUE
                   : JNI_FALSE;
    } catch (...) {
        return JNI_FALSE;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_ahmed_hdrlutcamera_NativeRawProcessor_nativeClearRaw(JNIEnv* /*env*/, jobject /*thiz*/,
                                                              jlong handle) {
    hdr::RawPipeline* pipeline = toPipeline(handle);
    if (pipeline != nullptr) pipeline->clearRaw();
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_ahmed_hdrlutcamera_NativeRawProcessor_nativeProcessBurst(
    JNIEnv* env, jobject /*thiz*/, jlong handle, jint width, jint height, jint arrangement,
    jintArray slotsArray, jfloatArray blackArray, jfloatArray whiteArray, jlongArray exposureArray,
    jint referenceIndex, jfloatArray gainArray, jfloatArray ccmArray, jint rotationDegrees,
    jint outWidth, jint outHeight, jobject outBuffer) {
    hdr::RawPipeline* pipeline = toPipeline(handle);
    if (pipeline == nullptr || slotsArray == nullptr || blackArray == nullptr ||
        whiteArray == nullptr || exposureArray == nullptr || gainArray == nullptr ||
        ccmArray == nullptr || outBuffer == nullptr) {
        return JNI_FALSE;
    }
    if (env->GetArrayLength(slotsArray) != hdr::kBurstFrames) return JNI_FALSE;
    if (env->GetArrayLength(blackArray) != hdr::kBurstFrames * 4) return JNI_FALSE;
    if (env->GetArrayLength(whiteArray) != hdr::kBurstFrames) return JNI_FALSE;
    if (env->GetArrayLength(exposureArray) != hdr::kBurstFrames) return JNI_FALSE;
    if (env->GetArrayLength(gainArray) != 4) return JNI_FALSE;
    if (env->GetArrayLength(ccmArray) != 9) return JNI_FALSE;
    if (referenceIndex != hdr::kReferenceIndex) return JNI_FALSE;
    if (env->GetDirectBufferAddress(outBuffer) == nullptr) return JNI_FALSE;
    if (outWidth <= 0 || outHeight <= 0) return JNI_FALSE;

    uint8_t* destination = static_cast<uint8_t*>(env->GetDirectBufferAddress(outBuffer));
    const jlong capacity = env->GetDirectBufferCapacity(outBuffer);
    const jlong needed = static_cast<jlong>(outWidth) * static_cast<jlong>(outHeight) * 4;
    if (capacity < needed) return JNI_FALSE;

    hdr::BurstParams params;
    params.width = static_cast<int>(width);
    params.height = static_cast<int>(height);
    params.arrangement = static_cast<int>(arrangement);
    params.rotationDegrees = static_cast<int>(rotationDegrees);

    jboolean result = JNI_FALSE;
    jint* slots = env->GetIntArrayElements(slotsArray, nullptr);
    jfloat* black = env->GetFloatArrayElements(blackArray, nullptr);
    jfloat* white = env->GetFloatArrayElements(whiteArray, nullptr);
    jlong* exposure = env->GetLongArrayElements(exposureArray, nullptr);
    jfloat* gain = env->GetFloatArrayElements(gainArray, nullptr);
    jfloat* ccm = env->GetFloatArrayElements(ccmArray, nullptr);

    if (slots != nullptr && black != nullptr && white != nullptr && exposure != nullptr &&
        gain != nullptr && ccm != nullptr) {
        for (int k = 0; k < hdr::kBurstFrames; ++k) {
            params.frames[k].slot = static_cast<int>(slots[k]);
            for (int role = 0; role < 4; ++role) {
                params.frames[k].black[role] = static_cast<float>(black[k * 4 + role]);
            }
            params.frames[k].whiteLevel = static_cast<float>(white[k]);
            params.frames[k].exposureTimeNs = static_cast<int64_t>(exposure[k]);
        }
        for (int role = 0; role < 4; ++role) {
            params.gain[role] = static_cast<float>(gain[role]);
        }
        for (int i = 0; i < 9; ++i) {
            params.ccm[i] = static_cast<float>(ccm[i]);
        }
        try {
            result = pipeline->processBurst(params, static_cast<int>(outWidth),
                                            static_cast<int>(outHeight), destination)
                         ? JNI_TRUE
                         : JNI_FALSE;
        } catch (...) {
            result = JNI_FALSE;
        }
    }

    if (slots != nullptr) env->ReleaseIntArrayElements(slotsArray, slots, JNI_ABORT);
    if (black != nullptr) env->ReleaseFloatArrayElements(blackArray, black, JNI_ABORT);
    if (white != nullptr) env->ReleaseFloatArrayElements(whiteArray, white, JNI_ABORT);
    if (exposure != nullptr) env->ReleaseLongArrayElements(exposureArray, exposure, JNI_ABORT);
    if (gain != nullptr) env->ReleaseFloatArrayElements(gainArray, gain, JNI_ABORT);
    if (ccm != nullptr) env->ReleaseFloatArrayElements(ccmArray, ccm, JNI_ABORT);
    return result;
}
