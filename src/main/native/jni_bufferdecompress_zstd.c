#include <jni.h>
#include <zstd.h>
#include <zstd_errors.h>
#include <stdlib.h>
#include <stdint.h>

/* field IDs can't change in the same VM */
static jfieldID consumed_id;
static jfieldID produced_id;

/* Defined in ffm_zstd.c, which FFM calls directly. */
size_t zstd_java_decompressStream(ZSTD_DCtx* dctx, void* dst, size_t dstCapacity, size_t* dstPos,
                                  const void* src, size_t srcSize, size_t* srcPos);

/*
 * Class:     com_esamtrade_zstd_ZstdBufferDecompressingStreamNoFinalizer
 * Method:    recommendedDOutSizeNative
 */
JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_ZstdBufferDecompressingStreamNoFinalizer_recommendedDOutSizeNative
  (JNIEnv *env, jclass obj) {
    return ZSTD_DStreamOutSize();
}

/*
 * Class:     com_esamtrade_zstd_ZstdBufferDecompressingStreamNoFinalizer
 * Method:    createDStreamNative
 * Signature: ()J
 */
JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_ZstdBufferDecompressingStreamNoFinalizer_createDStreamNative
  (JNIEnv *env, jclass obj) {
    return (jlong)(intptr_t) ZSTD_createDStream();
}

/*
 * Class:     com_esamtrade_zstd_ZstdBufferDecompressingStreamNoFinalizer
 * Method:    freeDStreamNative
 * Signature: (J)J
 */
JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_ZstdBufferDecompressingStreamNoFinalizer_freeDStreamNative
  (JNIEnv *env, jclass obj, jlong stream) {
    return ZSTD_freeDCtx((ZSTD_DCtx *)(intptr_t) stream);
}

/*
 * Class:     com_esamtrade_zstd_ZstdBufferDecompressingStreamNoFinalizer
 * Method:    initDStreamNative
 * Signature: (J)J
 */
JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_ZstdBufferDecompressingStreamNoFinalizer_initDStreamNative
  (JNIEnv *env, jclass obj, jlong stream) {
    // Not GetObjectClass: a subclass can have a field with the same name, and the ids are for all objects.
    jclass clazz = (*env)->FindClass(env, "com/esamtrade/zstd/ZstdBufferDecompressingStreamNoFinalizer");
    consumed_id = (*env)->GetFieldID(env, clazz, "consumed", "I");
    produced_id = (*env)->GetFieldID(env, clazz, "produced", "I");
    return ZSTD_initDStream((ZSTD_DCtx *)(intptr_t) stream);
}

/*
 * Class:     com_esamtrade_zstd_ZstdBufferDecompressingStreamNoFinalizer
 * Method:    decompressStreamNative
 * Signature: (JLjava/nio/ByteBuffer;IILjava/nio/ByteBuffer;II)I
 */
JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_ZstdBufferDecompressingStreamNoFinalizer_decompressStreamNative
  (JNIEnv *env, jclass obj, jlong stream, jbyteArray dst, jint dst_offset, jint dst_size, jbyteArray src, jint src_offset, jint src_size) {
    // input validation
    if (NULL == dst) return -ZSTD_error_dstSize_tooSmall;
    if (NULL == src) return -ZSTD_error_srcSize_wrong;
    if (0 > dst_offset) return -ZSTD_error_dstSize_tooSmall;
    if (0 > src_offset) return -ZSTD_error_srcSize_wrong;
    if (0 > src_size) return -ZSTD_error_srcSize_wrong;
    if (0 > dst_size) return -ZSTD_error_dstSize_tooSmall;
    if (src_size > (*env)->GetArrayLength(env, src) - src_offset) return -ZSTD_error_srcSize_wrong;
    if (dst_size > (*env)->GetArrayLength(env, dst) - dst_offset) return -ZSTD_error_dstSize_tooSmall;

    size_t size = -ZSTD_error_memory_allocation;
    size_t src_pos = 0;
    size_t dst_pos = 0;
    char *dst_buf_ptr = (char*)(*env)->GetPrimitiveArrayCritical(env, dst, NULL);
    if (dst_buf_ptr == NULL) goto E1;
    char *src_buf_ptr = (char*)(*env)->GetPrimitiveArrayCritical(env, src, NULL);
    if (src_buf_ptr == NULL) goto E2;

    size = zstd_java_decompressStream((ZSTD_DCtx *)(intptr_t) stream, dst_buf_ptr + dst_offset, dst_size, &dst_pos,
                                      src_buf_ptr + src_offset, src_size, &src_pos);

    (*env)->ReleasePrimitiveArrayCritical(env, src, src_buf_ptr, JNI_ABORT);
E2: (*env)->ReleasePrimitiveArrayCritical(env, dst, dst_buf_ptr, 0);
    (*env)->SetIntField(env, obj, consumed_id, src_pos);
    (*env)->SetIntField(env, obj, produced_id, dst_pos);
E1: return size;
}
