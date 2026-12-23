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
 * Class:     com_esamtrade_zstd_ZstdDirectBufferDecompressingStreamNoFinalizer
 * Method:    recommendedDOutSizeNative
 */
JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_ZstdDirectBufferDecompressingStreamNoFinalizer_recommendedDOutSizeNative
  (JNIEnv *env, jclass obj) {
    return ZSTD_DStreamOutSize();
}

/*
 * Class:     com_esamtrade_zstd_ZstdDirectBufferDecompressingStreamNoFinalizer
 * Method:    createDStreamNative
 * Signature: ()J
 */
JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_ZstdDirectBufferDecompressingStreamNoFinalizer_createDStreamNative
  (JNIEnv *env, jclass obj) {
    return (jlong)(intptr_t) ZSTD_createDStream();
}

/*
 * Class:     com_esamtrade_zstd_ZstdDirectBufferDecompressingStreamNoFinalizer
 * Method:    freeDStreamNative
 * Signature: (J)J
 */
JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_ZstdDirectBufferDecompressingStreamNoFinalizer_freeDStreamNative
  (JNIEnv *env, jclass obj, jlong stream) {
    return ZSTD_freeDCtx((ZSTD_DCtx *)(intptr_t) stream);
}

/*
 * Class:     com_esamtrade_zstd_ZstdDirectBufferDecompressingStreamNoFinalizer
 * Method:    initDStreamNative
 * Signature: (J)J
 */
JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_ZstdDirectBufferDecompressingStreamNoFinalizer_initDStreamNative
  (JNIEnv *env, jclass obj, jlong stream) {
    // Not GetObjectClass: a subclass can have a field with the same name, and the ids are for all objects.
    jclass clazz = (*env)->FindClass(env, "com/esamtrade/zstd/ZstdDirectBufferDecompressingStreamNoFinalizer");
    consumed_id = (*env)->GetFieldID(env, clazz, "consumed", "I");
    produced_id = (*env)->GetFieldID(env, clazz, "produced", "I");
    return ZSTD_initDStream((ZSTD_DCtx *)(intptr_t) stream);
}

/*
 * Class:     com_esamtrade_zstd_ZstdDirectBufferDecompressingStreamNoFinalizer
 * Method:    decompressStreamNative
 * Signature: (JLjava/nio/ByteBuffer;IILjava/nio/ByteBuffer;II)I
 */
JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_ZstdDirectBufferDecompressingStreamNoFinalizer_decompressStreamNative
  (JNIEnv *env, jclass obj, jlong stream, jobject dst_buf, jint dst_offset, jint dst_size, jobject src_buf, jint src_offset, jint src_size) {
    size_t size = -ZSTD_error_memory_allocation;
    size_t src_pos = 0;
    size_t dst_pos = 0;

    jsize dst_cap = (*env)->GetDirectBufferCapacity(env, dst_buf);
    if (dst_size < 0 || dst_offset < 0 || dst_size > dst_cap - dst_offset) return -ZSTD_error_dstSize_tooSmall;
    jsize src_cap = (*env)->GetDirectBufferCapacity(env, src_buf);
    if (src_size < 0 || src_offset < 0 || src_size > src_cap - src_offset) return -ZSTD_error_srcSize_wrong;
    char *dst_buf_ptr = (char*)(*env)->GetDirectBufferAddress(env, dst_buf);
    if (dst_buf_ptr == NULL && dst_size > 0) goto E1;
    char *src_buf_ptr = (char*)(*env)->GetDirectBufferAddress(env, src_buf);
    if (src_buf_ptr == NULL && src_size > 0) goto E1;

    size = zstd_java_decompressStream((ZSTD_DCtx *)(intptr_t) stream, dst_buf_ptr + dst_offset, dst_size, &dst_pos,
                                      src_buf_ptr + src_offset, src_size, &src_pos);

    (*env)->SetIntField(env, obj, consumed_id, src_pos);
    (*env)->SetIntField(env, obj, produced_id, dst_pos);
E1: return size;
}
