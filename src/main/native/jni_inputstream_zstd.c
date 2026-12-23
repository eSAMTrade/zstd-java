#include <jni.h>
#include <zstd.h>
#include <zstd_errors.h>
#include <stdlib.h>
#include <stdint.h>

/* field IDs can't change in the same VM */
static jfieldID src_pos_id;
static jfieldID dst_pos_id;

/* Defined in ffm_zstd.c, which FFM calls directly. */
size_t zstd_java_decompressStream(ZSTD_DCtx* dctx, void* dst, size_t dstCapacity, size_t* dstPos,
                                  const void* src, size_t srcSize, size_t* srcPos);

/*
 * Class:     com_esamtrade_zstd_ZstdInputStreamNoFinalizer
 * Method:    recommendedDInSize
 * Signature: ()J
 */
JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_ZstdInputStreamNoFinalizer_recommendedDInSize
  (JNIEnv *env, jclass obj) {
    return (jlong) ZSTD_DStreamInSize();
}

/*
 * Class:     com_esamtrade_zstd_ZstdInputStreamNoFinalizer
 * Method:    recommendedDOutSize
 * Signature: ()J
 */
JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_ZstdInputStreamNoFinalizer_recommendedDOutSize
  (JNIEnv *env, jclass obj) {
    return (jlong) ZSTD_DStreamOutSize();
}

/*
 * Class:     com_esamtrade_zstd_ZstdInputStreamNoFinalizer
 * Method:    createDStream
 * Signature: ()J
 */
JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_ZstdInputStreamNoFinalizer_createDStream
  (JNIEnv *env, jclass obj) {
    return (jlong)(intptr_t) ZSTD_createDStream();
}

/*
 * Class:     com_esamtrade_zstd_ZstdInputStreamNoFinalizer
 * Method:    freeDStream
 * Signature: (J)I
 */
JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_ZstdInputStreamNoFinalizer_freeDStream
  (JNIEnv *env, jclass obj, jlong stream) {
    return ZSTD_freeDCtx((ZSTD_DCtx *)(intptr_t) stream);
}

/*
 * Class:     com_esamtrade_zstd_ZstdInputStreamNoFinalizer
 * Method:    initDStream
 * Signature: (J)I
 */
JNIEXPORT jint JNICALL Java_com_esamtrade_zstd_ZstdInputStreamNoFinalizer_initDStream
  (JNIEnv *env, jclass obj, jlong stream) {
    // Not GetObjectClass: a subclass can have a field with the same name, and the ids are for all objects.
    jclass clazz = (*env)->FindClass(env, "com/esamtrade/zstd/ZstdInputStreamNoFinalizer");
    // Initialize the fields ids only once - they can't change
    src_pos_id = (*env)->GetFieldID(env, clazz, "srcPos", "J");
    dst_pos_id = (*env)->GetFieldID(env, clazz, "dstPos", "J");
    return 0;
}

/*
 * Class:     com_esamtrade_zstd_ZstdInputStreamNoFinalizer
 * Method:    resetDStream
 * Signature: (J)J
 *
 * Resets the native ZSTD_DStream session state without clearing loaded
 * dictionaries or parameters. Uses ZSTD_DCtx_reset with
 * ZSTD_reset_session_only, which preserves the internal window buffer
 * and any previously loaded dictionary.
 */
JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_ZstdInputStreamNoFinalizer_resetDStream
  (JNIEnv *env, jclass obj, jlong stream) {
    return (jlong) ZSTD_DCtx_reset((ZSTD_DCtx *)(intptr_t) stream, ZSTD_reset_session_only);
}

/*
 * Class:     com_esamtrade_zstd_ZstdInputStreamNoFinalizer
 * Method:    decompressStream
 * Signature: (J[BI[BII)I
 */
JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_ZstdInputStreamNoFinalizer_decompressStream
  (JNIEnv *env, jclass obj, jlong stream, jbyteArray dst, jint dst_size, jbyteArray src, jint src_offset, jint src_size) {

    size_t size = -ZSTD_error_memory_allocation;

    size_t src_pos = (size_t) (*env)->GetLongField(env, obj, src_pos_id);
    size_t dst_pos = (size_t) (*env)->GetLongField(env, obj, dst_pos_id);

    char *dst_buff = (char*)(*env)->GetPrimitiveArrayCritical(env, dst, NULL);
    if (dst_buff == NULL) goto E1;
    char *src_buff = (char*)(*env)->GetPrimitiveArrayCritical(env, src, NULL);
    if (src_buff == NULL) goto E2;

    size = zstd_java_decompressStream((ZSTD_DCtx *)(intptr_t) stream, dst_buff, dst_size, &dst_pos,
                                      src_buff + src_offset, src_size, &src_pos);

    (*env)->ReleasePrimitiveArrayCritical(env, src, src_buff, JNI_ABORT);
E2: (*env)->ReleasePrimitiveArrayCritical(env, dst, dst_buff, 0);
    (*env)->SetLongField(env, obj, dst_pos_id, dst_pos);
    (*env)->SetLongField(env, obj, src_pos_id, src_pos);
E1: return (jlong) size;
}
