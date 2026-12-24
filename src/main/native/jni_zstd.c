/* The JNI functions of the package-private classes for native calls. The seekable format has its own, in jni_seekable_zstd.c. */
#include "zstd_java.h"
#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#define CCTX(ptr) ((ZSTD_CCtx*)(intptr_t) (ptr))
#define DCTX(ptr) ((ZSTD_DCtx*)(intptr_t) (ptr))
#define ERROR_CODE(name) (-(jlong) ZSTD_error_##name)
#define STREAM_NO_MEMORY ((jlong) ZSTD_JAVA_STREAM_ERROR(ZSTD_error_memory_allocation))

static int is_range(jint offset, jint size, jlong length) {
    return offset >= 0 && size >= 0 && offset <= length - size;
}

/* A part of a direct buffer. Returns 0 if there is no such memory; an empty part can be NULL. */
static int get_direct(JNIEnv* env, jobject buffer, jint offset, jint size, char** part) {
    char* memory = (*env)->GetDirectBufferAddress(env, buffer);
    if (!is_range(offset, size, (*env)->GetDirectBufferCapacity(env, buffer)) || (memory == NULL && size > 0)) return 0;
    *part = memory == NULL ? NULL : memory + offset;
    return 1;
}

/* A part of an array, or NULL if there is no memory for it. Until release_array JNI holds the array, so there must be no
 * other JNI function and no Java code before that, unless it is copied: then the part is new memory of that size. */
static char* get_array(JNIEnv* env, jbyteArray array, jint offset, jint size, jboolean copied) {
    char* memory;
    if (!is_range(offset, size, (*env)->GetArrayLength(env, array))) return NULL;
    if (copied) return malloc(size > 0 ? size : 1);
    memory = (*env)->GetPrimitiveArrayCritical(env, array, NULL);
    return memory == NULL ? NULL : memory + offset;
}

/* get_array for one that zstd reads. */
static char* get_source(JNIEnv* env, jbyteArray array, jint offset, jint size, jboolean copied) {
    char* part = get_array(env, array, offset, size, copied);
    if (copied && part != NULL) (*env)->GetByteArrayRegion(env, array, offset, size, (jbyte*) part);
    return part;
}

/* For an array that zstd only read. */
static void release_source(JNIEnv* env, jbyteArray array, jint offset, char* part, jboolean copied) {
    if (copied) free(part);
    else (*env)->ReleasePrimitiveArrayCritical(env, array, part - offset, JNI_ABORT);
}

/* For an array that zstd wrote to, as many bytes as `written`. */
static void release_target(JNIEnv* env, jbyteArray array, jint offset, char* part, jboolean copied, jint written) {
    if (copied) {
        (*env)->SetByteArrayRegion(env, array, offset, written, (jbyte*) part);
        free(part);
    } else {
        (*env)->ReleasePrimitiveArrayCritical(env, array, part - offset, 0);
    }
}

static jint get_written(size_t size) {
    return ZSTD_isError(size) ? 0 : (jint) size;
}

static jint get_stream_written(jlong result) {
    return (result & ZSTD_JAVA_STREAM_ERROR(0)) != 0 ? 0 : (jint) (((unsigned long long) result >> 32) & 0x7FFFFFFF);
}

JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_JniArrays_compress
  (JNIEnv* env, jclass cls, jlong cctx, jbyteArray dst, jint dst_offset, jint dst_size,
   jbyteArray src, jint src_offset, jint src_size, jobject producer) {
    jboolean const copied = producer != NULL;
    size_t size = -ZSTD_error_memory_allocation;
    char* dst_part = get_array(env, dst, dst_offset, dst_size, copied);
    if (dst_part != NULL) {
        char* src_part = get_source(env, src, src_offset, src_size, copied);
        if (src_part != NULL) {
            size = zstd_java_compressCCtx(CCTX(cctx), dst_part, dst_size, src_part, src_size);
            release_source(env, src, src_offset, src_part, copied);
        }
        release_target(env, dst, dst_offset, dst_part, copied, get_written(size));
    }
    return size;
}

JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_JniArrays_compressStream
  (JNIEnv* env, jclass cls, jlong cctx, jbyteArray dst, jint dst_offset, jint dst_size,
   jbyteArray src, jint src_offset, jint src_size, jint end_op, jobject producer) {
    jboolean const copied = producer != NULL;
    jlong result = STREAM_NO_MEMORY;
    char* dst_part = get_array(env, dst, dst_offset, dst_size, copied);
    if (dst_part != NULL) {
        char* src_part = src == NULL ? NULL : get_source(env, src, src_offset, src_size, copied);
        if (src == NULL || src_part != NULL) {
            result = zstd_java_compressStream(CCTX(cctx), dst_part, dst_size, src_part, src_size, end_op);
            if (src_part != NULL) release_source(env, src, src_offset, src_part, copied);
        }
        release_target(env, dst, dst_offset, dst_part, copied, get_stream_written(result));
    }
    return result;
}

JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_JniArrays_compressArrayToDirectStream
  (JNIEnv* env, jclass cls, jlong cctx, jobject dst, jint dst_offset, jint dst_size,
   jbyteArray src, jint src_offset, jint src_size, jint end_op, jobject producer) {
    jboolean const copied = producer != NULL;
    jlong result = STREAM_NO_MEMORY;
    char* dst_part;
    char* src_part;
    if (!get_direct(env, dst, dst_offset, dst_size, &dst_part)) return result;
    src_part = get_source(env, src, src_offset, src_size, copied);
    if (src_part != NULL) {
        result = zstd_java_compressStream(CCTX(cctx), dst_part, dst_size, src_part, src_size, end_op);
        release_source(env, src, src_offset, src_part, copied);
    }
    return result;
}

JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_JniArrays_compressDirectToArrayStream
  (JNIEnv* env, jclass cls, jlong cctx, jbyteArray dst, jint dst_offset, jint dst_size,
   jobject src, jint src_offset, jint src_size, jint end_op, jobject producer) {
    jboolean const copied = producer != NULL;
    jlong result = STREAM_NO_MEMORY;
    char* dst_part;
    char* src_part;
    if (!get_direct(env, src, src_offset, src_size, &src_part)) return result;
    dst_part = get_array(env, dst, dst_offset, dst_size, copied);
    if (dst_part != NULL) {
        result = zstd_java_compressStream(CCTX(cctx), dst_part, dst_size, src_part, src_size, end_op);
        release_target(env, dst, dst_offset, dst_part, copied, get_stream_written(result));
    }
    return result;
}

JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_JniArrays_decompress
  (JNIEnv* env, jclass cls, jlong dctx, jbyteArray dst, jint dst_offset, jint dst_size,
   jbyteArray src, jint src_offset, jint src_size) {
    size_t size = -ZSTD_error_memory_allocation;
    char* dst_part = get_array(env, dst, dst_offset, dst_size, JNI_FALSE);
    if (dst_part != NULL) {
        char* src_part = get_array(env, src, src_offset, src_size, JNI_FALSE);
        if (src_part != NULL) {
            size = zstd_java_decompressDCtx(DCTX(dctx), dst_part, dst_size, src_part, src_size);
            release_source(env, src, src_offset, src_part, JNI_FALSE);
        }
        release_target(env, dst, dst_offset, dst_part, JNI_FALSE, get_written(size));
    }
    return size;
}

JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_JniArrays_decompressArrayToDirect
  (JNIEnv* env, jclass cls, jlong dctx, jobject dst, jint dst_offset, jint dst_size,
   jbyteArray src, jint src_offset, jint src_size) {
    size_t size = -ZSTD_error_memory_allocation;
    char* dst_part;
    char* src_part;
    if (!get_direct(env, dst, dst_offset, dst_size, &dst_part)) return size;
    src_part = get_array(env, src, src_offset, src_size, JNI_FALSE);
    if (src_part != NULL) {
        size = zstd_java_decompressDCtx(DCTX(dctx), dst_part, dst_size, src_part, src_size);
        release_source(env, src, src_offset, src_part, JNI_FALSE);
    }
    return size;
}

JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_JniArrays_decompressDirectToArray
  (JNIEnv* env, jclass cls, jlong dctx, jbyteArray dst, jint dst_offset, jint dst_size,
   jobject src, jint src_offset, jint src_size) {
    size_t size = -ZSTD_error_memory_allocation;
    char* dst_part;
    char* src_part;
    if (!get_direct(env, src, src_offset, src_size, &src_part)) return size;
    dst_part = get_array(env, dst, dst_offset, dst_size, JNI_FALSE);
    if (dst_part != NULL) {
        size = zstd_java_decompressDCtx(DCTX(dctx), dst_part, dst_size, src_part, src_size);
        release_target(env, dst, dst_offset, dst_part, JNI_FALSE, get_written(size));
    }
    return size;
}

JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_JniArrays_decompressStream
  (JNIEnv* env, jclass cls, jlong dctx, jbyteArray dst, jint dst_offset, jint dst_size,
   jbyteArray src, jint src_offset, jint src_size) {
    jlong result = STREAM_NO_MEMORY;
    char* dst_part = get_array(env, dst, dst_offset, dst_size, JNI_FALSE);
    if (dst_part != NULL) {
        char* src_part = get_array(env, src, src_offset, src_size, JNI_FALSE);
        if (src_part != NULL) {
            result = zstd_java_decompressStream(DCTX(dctx), dst_part, dst_size, src_part, src_size);
            release_source(env, src, src_offset, src_part, JNI_FALSE);
        }
        release_target(env, dst, dst_offset, dst_part, JNI_FALSE, get_stream_written(result));
    }
    return result;
}

JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_JniArrays_decompressArrayToDirectStream
  (JNIEnv* env, jclass cls, jlong dctx, jobject dst, jint dst_offset, jint dst_size,
   jbyteArray src, jint src_offset, jint src_size) {
    jlong result = STREAM_NO_MEMORY;
    char* dst_part;
    char* src_part;
    if (!get_direct(env, dst, dst_offset, dst_size, &dst_part)) return result;
    src_part = get_array(env, src, src_offset, src_size, JNI_FALSE);
    if (src_part != NULL) {
        result = zstd_java_decompressStream(DCTX(dctx), dst_part, dst_size, src_part, src_size);
        release_source(env, src, src_offset, src_part, JNI_FALSE);
    }
    return result;
}

JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_JniArrays_decompressDirectToArrayStream
  (JNIEnv* env, jclass cls, jlong dctx, jbyteArray dst, jint dst_offset, jint dst_size,
   jobject src, jint src_offset, jint src_size) {
    jlong result = STREAM_NO_MEMORY;
    char* dst_part;
    char* src_part;
    if (!get_direct(env, src, src_offset, src_size, &src_part)) return result;
    dst_part = get_array(env, dst, dst_offset, dst_size, JNI_FALSE);
    if (dst_part != NULL) {
        result = zstd_java_decompressStream(DCTX(dctx), dst_part, dst_size, src_part, src_size);
        release_target(env, dst, dst_offset, dst_part, JNI_FALSE, get_stream_written(result));
    }
    return result;
}

JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_JniArrays_loadCDict
  (JNIEnv* env, jclass cls, jlong cctx, jbyteArray dict, jint content_type) {
    size_t result = -ZSTD_error_memory_allocation;
    jsize const size = (*env)->GetArrayLength(env, dict);
    char* part = get_array(env, dict, 0, size, JNI_FALSE);
    if (part != NULL) {
        result = ZSTD_CCtx_loadDictionary_advanced(CCTX(cctx), part, size, ZSTD_dlm_byCopy, (ZSTD_dictContentType_e) content_type);
        release_source(env, dict, 0, part, JNI_FALSE);
    }
    return result;
}

JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_JniArrays_loadDDict
  (JNIEnv* env, jclass cls, jlong dctx, jbyteArray dict, jint content_type) {
    size_t result = -ZSTD_error_memory_allocation;
    jsize const size = (*env)->GetArrayLength(env, dict);
    char* part = get_array(env, dict, 0, size, JNI_FALSE);
    if (part != NULL) {
        result = ZSTD_DCtx_loadDictionary_advanced(DCTX(dctx), part, size, ZSTD_dlm_byCopy, (ZSTD_dictContentType_e) content_type);
        release_source(env, dict, 0, part, JNI_FALSE);
    }
    return result;
}

JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_JniArrays_createCDict
  (JNIEnv* env, jclass cls, jbyteArray dict, jint offset, jint size, jint level, jint content_type) {
    ZSTD_CDict* cdict = NULL;
    char* part = get_array(env, dict, offset, size, JNI_FALSE);
    if (part != NULL) {
        cdict = zstd_java_createCDict(part, size, 0, content_type, level);
        release_source(env, dict, offset, part, JNI_FALSE);
    }
    return (jlong)(intptr_t) cdict;
}

JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_JniArrays_createDDict
  (JNIEnv* env, jclass cls, jbyteArray dict, jint offset, jint size, jint content_type) {
    ZSTD_DDict* ddict = NULL;
    char* part = get_array(env, dict, offset, size, JNI_FALSE);
    if (part != NULL) {
        ddict = zstd_java_createDDict(part, size, 0, content_type);
        release_source(env, dict, offset, part, JNI_FALSE);
    }
    return (jlong)(intptr_t) ddict;
}

JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_JniArrays_findFrameCompressedSize
  (JNIEnv* env, jclass cls, jbyteArray src, jint offset, jint size) {
    size_t result = -ZSTD_error_memory_allocation;
    char* part = get_array(env, src, offset, size, JNI_FALSE);
    if (part != NULL) {
        result = ZSTD_findFrameCompressedSize(part, size);
        release_source(env, src, offset, part, JNI_FALSE);
    }
    return result;
}

JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_CompressionNative_createCCtx(JNIEnv* env, jclass cls) {
    return (jlong)(intptr_t) ZSTD_createCCtx();
}

JNIEXPORT void JNICALL Java_com_esamtrade_zstd_CompressionNative_freeCCtx(JNIEnv* env, jclass cls, jlong cctx) {
    ZSTD_freeCCtx(CCTX(cctx));
}

JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_CompressionNative_resetSession
  (JNIEnv* env, jclass cls, jlong cctx) {
    return ZSTD_CCtx_reset(CCTX(cctx), ZSTD_reset_session_only);
}

JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_CompressionNative_setParameter
  (JNIEnv* env, jclass cls, jlong cctx, jint parameter, jint value) {
    return ZSTD_CCtx_setParameter(CCTX(cctx), (ZSTD_cParameter) parameter, value);
}

JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_CompressionNative_refCDict
  (JNIEnv* env, jclass cls, jlong cctx, jlong cdict) {
    return ZSTD_CCtx_refCDict(CCTX(cctx), (ZSTD_CDict*)(intptr_t) cdict);
}

JNIEXPORT void JNICALL Java_com_esamtrade_zstd_CompressionNative_registerSequenceProducer
  (JNIEnv* env, jclass cls, jlong cctx, jlong state, jlong function) {
    ZSTD_registerSequenceProducer(CCTX(cctx), (void*)(intptr_t) state, (ZSTD_sequenceProducer_F)(intptr_t) function);
}

JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_CompressionNative_setPledgedSrcSize
  (JNIEnv* env, jclass cls, jlong cctx, jlong size) {
    return ZSTD_CCtx_setPledgedSrcSize(CCTX(cctx), (unsigned long long) size);
}

JNIEXPORT jobject JNICALL Java_com_esamtrade_zstd_CompressionNative_getFrameProgression
  (JNIEnv* env, jclass cls, jlong cctx) {
    ZSTD_frameProgression const progression = ZSTD_getFrameProgression(CCTX(cctx));
    jclass result = (*env)->FindClass(env, "com/esamtrade/zstd/ZstdFrameProgression");
    jmethodID constructor = (*env)->GetMethodID(env, result, "<init>", "(JJJJII)V");
    return (*env)->NewObject(env, result, constructor, (jlong) progression.ingested, (jlong) progression.consumed,
                             (jlong) progression.produced, (jlong) progression.flushed,
                             (jint) progression.currentJobID, (jint) progression.nbActiveWorkers);
}

JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_CompressionNative_compressDirect
  (JNIEnv* env, jclass cls, jlong cctx, jobject dst, jint dst_offset, jint dst_size,
   jobject src, jint src_offset, jint src_size) {
    char* dst_part;
    char* src_part;
    if (!get_direct(env, dst, dst_offset, dst_size, &dst_part) || !get_direct(env, src, src_offset, src_size, &src_part)) {
        return ERROR_CODE(memory_allocation);
    }
    return zstd_java_compressCCtx(CCTX(cctx), dst_part, dst_size, src_part, src_size);
}

JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_CompressionNative_compressDirectStream
  (JNIEnv* env, jclass cls, jlong cctx, jobject dst, jint dst_offset, jint dst_size,
   jobject src, jint src_offset, jint src_size, jint end_op) {
    char* dst_part;
    char* src_part;
    if (!get_direct(env, dst, dst_offset, dst_size, &dst_part) || !get_direct(env, src, src_offset, src_size, &src_part)) {
        return STREAM_NO_MEMORY;
    }
    return zstd_java_compressStream(CCTX(cctx), dst_part, dst_size, src_part, src_size, end_op);
}

JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_CompressionNative_createCDictDirect
  (JNIEnv* env, jclass cls, jobject dict, jint offset, jint size, jboolean by_reference, jint level, jint content_type) {
    char* part;
    if (!get_direct(env, dict, offset, size, &part)) return 0;
    return (jlong)(intptr_t) zstd_java_createCDict(part, size, by_reference, content_type, level);
}

JNIEXPORT void JNICALL Java_com_esamtrade_zstd_CompressionNative_freeCDict(JNIEnv* env, jclass cls, jlong cdict) {
    ZSTD_freeCDict((ZSTD_CDict*)(intptr_t) cdict);
}

JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_DecompressionNative_createDCtx(JNIEnv* env, jclass cls) {
    return (jlong)(intptr_t) ZSTD_createDCtx();
}

JNIEXPORT void JNICALL Java_com_esamtrade_zstd_DecompressionNative_freeDCtx(JNIEnv* env, jclass cls, jlong dctx) {
    ZSTD_freeDCtx(DCTX(dctx));
}

JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_DecompressionNative_resetSession
  (JNIEnv* env, jclass cls, jlong dctx) {
    return ZSTD_DCtx_reset(DCTX(dctx), ZSTD_reset_session_only);
}

JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_DecompressionNative_setParameter
  (JNIEnv* env, jclass cls, jlong dctx, jint parameter, jint value) {
    return ZSTD_DCtx_setParameter(DCTX(dctx), (ZSTD_dParameter) parameter, value);
}

JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_DecompressionNative_refDDict
  (JNIEnv* env, jclass cls, jlong dctx, jlong ddict) {
    return ZSTD_DCtx_refDDict(DCTX(dctx), (ZSTD_DDict*)(intptr_t) ddict);
}

JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_DecompressionNative_decompressDirect
  (JNIEnv* env, jclass cls, jlong dctx, jobject dst, jint dst_offset, jint dst_size,
   jobject src, jint src_offset, jint src_size) {
    char* dst_part;
    char* src_part;
    if (!get_direct(env, dst, dst_offset, dst_size, &dst_part) || !get_direct(env, src, src_offset, src_size, &src_part)) {
        return ERROR_CODE(memory_allocation);
    }
    return zstd_java_decompressDCtx(DCTX(dctx), dst_part, dst_size, src_part, src_size);
}

JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_DecompressionNative_decompressDirectStream
  (JNIEnv* env, jclass cls, jlong dctx, jobject dst, jint dst_offset, jint dst_size,
   jobject src, jint src_offset, jint src_size) {
    char* dst_part;
    char* src_part;
    if (!get_direct(env, dst, dst_offset, dst_size, &dst_part) || !get_direct(env, src, src_offset, src_size, &src_part)) {
        return STREAM_NO_MEMORY;
    }
    return zstd_java_decompressStream(DCTX(dctx), dst_part, dst_size, src_part, src_size);
}

JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_DecompressionNative_createDDictDirect
  (JNIEnv* env, jclass cls, jobject dict, jint offset, jint size, jboolean by_reference, jint content_type) {
    char* part;
    if (!get_direct(env, dict, offset, size, &part)) return 0;
    return (jlong)(intptr_t) zstd_java_createDDict(part, size, by_reference, content_type);
}

JNIEXPORT void JNICALL Java_com_esamtrade_zstd_DecompressionNative_freeDDict(JNIEnv* env, jclass cls, jlong ddict) {
    ZSTD_freeDDict((ZSTD_DDict*)(intptr_t) ddict);
}

JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_ZstdNative_compressUnsafe
  (JNIEnv* env, jclass cls, jlong dst, jlong dst_size, jlong src, jlong src_size, jint level, jboolean checksum) {
    return zstd_java_compress((void*)(intptr_t) dst, (size_t) dst_size, (void*)(intptr_t) src, (size_t) src_size, level, checksum);
}

JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_ZstdNative_decompressUnsafe
  (JNIEnv* env, jclass cls, jlong dst, jlong dst_size, jlong src, jlong src_size) {
    return ZSTD_decompress((void*)(intptr_t) dst, (size_t) dst_size, (void*)(intptr_t) src, (size_t) src_size);
}

JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_ZstdNative_compressBound(JNIEnv* env, jclass cls, jlong size) {
    return ZSTD_compressBound((size_t) size);
}

JNIEXPORT jboolean JNICALL Java_com_esamtrade_zstd_ZstdNative_isError(JNIEnv* env, jclass cls, jlong code) {
    return ZSTD_isError((size_t) code) != 0;
}

JNIEXPORT jstring JNICALL Java_com_esamtrade_zstd_ZstdNative_getErrorName(JNIEnv* env, jclass cls, jlong code) {
    return (*env)->NewStringUTF(env, ZSTD_getErrorName((size_t) code));
}

JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_ZstdNative_getErrorCode(JNIEnv* env, jclass cls, jlong code) {
    return ZSTD_getErrorCode((size_t) code);
}

JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_ZstdNative_findFrameCompressedSizeDirect
  (JNIEnv* env, jclass cls, jobject src, jint offset, jint size) {
    char* part;
    if (!get_direct(env, src, offset, size, &part)) return ERROR_CODE(memory_allocation);
    return ZSTD_findFrameCompressedSize(part, size);
}

JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_ZstdNative_getFrameContentSize
  (JNIEnv* env, jclass cls, jbyteArray src, jint offset, jint size, jboolean magicless) {
    jlong result = ERROR_CODE(memory_allocation);
    char* part = get_array(env, src, offset, size, JNI_FALSE);
    if (part != NULL) {
        result = zstd_java_decompressedSize(part, size, magicless);
        release_source(env, src, offset, part, JNI_FALSE);
    }
    return result;
}

JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_ZstdNative_getFrameContentSizeDirect
  (JNIEnv* env, jclass cls, jobject src, jint offset, jint size, jboolean magicless) {
    char* part;
    if (!get_direct(env, src, offset, size, &part)) return ERROR_CODE(memory_allocation);
    return zstd_java_decompressedSize(part, size, magicless);
}

JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_ZstdNative_getDictIdFromFrame
  (JNIEnv* env, jclass cls, jbyteArray src, jint size) {
    unsigned id = 0;
    char* part = get_array(env, src, 0, size, JNI_FALSE);
    if (part != NULL) {
        id = ZSTD_getDictID_fromFrame(part, size);
        release_source(env, src, 0, part, JNI_FALSE);
    }
    return id;
}

JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_ZstdNative_getDictIdFromFrameDirect
  (JNIEnv* env, jclass cls, jobject src, jint size) {
    char* part;
    return get_direct(env, src, 0, size, &part) ? ZSTD_getDictID_fromFrame(part, size) : 0;
}

JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_ZstdNative_getDictIdFromDict
  (JNIEnv* env, jclass cls, jbyteArray dict, jint offset, jint size) {
    unsigned id = 0;
    char* part = get_array(env, dict, offset, size, JNI_FALSE);
    if (part != NULL) {
        id = ZSTD_getDictID_fromDict(part, size);
        release_source(env, dict, offset, part, JNI_FALSE);
    }
    return id;
}

JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_ZstdNative_getDictIdFromDictDirect
  (JNIEnv* env, jclass cls, jobject dict, jint offset, jint size) {
    char* part;
    return get_direct(env, dict, offset, size, &part) ? ZSTD_getDictID_fromDict(part, size) : 0;
}

static void throw_new(JNIEnv* env, const char* type, const char* message) {
    (*env)->ThrowNew(env, (*env)->FindClass(env, type), message);
}

JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_JniArrays_trainFromBuffer
  (JNIEnv* env, jclass cls, jobjectArray samples, jbyteArray dict, jboolean legacy, jint level) {
    size_t size = -ZSTD_error_memory_allocation;
    jsize count = (*env)->GetArrayLength(env, samples);
    size_t* sizes = malloc(sizeof(size_t) * count);
    char* packed = NULL;
    size_t total = 0;
    size_t used = 0;
    jsize dict_size;
    char* dict_part;
    jsize i;
    if (sizes == NULL) {
        throw_new(env, "java/lang/OutOfMemoryError", "native heap");
        goto end;
    }
    for (i = 0; i < count; i++) {
        jbyteArray sample = (*env)->GetObjectArrayElement(env, samples, i);
        if (sample == NULL) goto end;
        sizes[i] = (*env)->GetArrayLength(env, sample);
        (*env)->DeleteLocalRef(env, sample);
        total += sizes[i];
    }
    packed = malloc(total);
    if (packed == NULL) {
        throw_new(env, "java/lang/OutOfMemoryError", "native heap");
        goto end;
    }
    for (i = 0; i < count; i++) {
        jbyteArray sample = (*env)->GetObjectArrayElement(env, samples, i);
        jsize length = (*env)->GetArrayLength(env, sample);
        if ((size_t) length > total - used) {
            throw_new(env, "java/lang/RuntimeException", "concurrent modification of samples");
            goto end;
        }
        (*env)->GetByteArrayRegion(env, sample, 0, length, (jbyte*) packed + used);
        (*env)->DeleteLocalRef(env, sample);
        used += length;
    }
    dict_size = (*env)->GetArrayLength(env, dict);
    /* Copied: training takes long, and JNI must not hold an array all that time. */
    dict_part = get_array(env, dict, 0, dict_size, JNI_TRUE);
    if (dict_part != NULL) {
        size = zstd_java_trainFromBuffer(dict_part, dict_size, packed, sizes, count, legacy, level);
        release_target(env, dict, 0, dict_part, JNI_TRUE, get_written(size));
    }
end:
    free(packed);
    free(sizes);
    return size;
}

/* The buffers are direct, and the samples have at least as many bytes as the sizes say. */
JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_ZstdNative_trainFromBufferDirect
  (JNIEnv* env, jclass cls, jobject samples, jintArray sample_sizes, jobject dict, jboolean legacy, jint level) {
    size_t size = -ZSTD_error_memory_allocation;
    jsize count = (*env)->GetArrayLength(env, sample_sizes);
    size_t* sizes = malloc(sizeof(size_t) * count);
    jint* values;
    jsize i;
    if (sizes == NULL) {
        throw_new(env, "java/lang/OutOfMemoryError", "native heap");
        return size;
    }
    values = (*env)->GetIntArrayElements(env, sample_sizes, NULL);
    if (values != NULL) {
        for (i = 0; i < count; i++) sizes[i] = values[i];
        (*env)->ReleaseIntArrayElements(env, sample_sizes, values, JNI_ABORT);
        size = zstd_java_trainFromBuffer((*env)->GetDirectBufferAddress(env, dict), (size_t) (*env)->GetDirectBufferCapacity(env, dict),
                                         (*env)->GetDirectBufferAddress(env, samples), sizes, count, legacy, level);
    }
    free(sizes);
    return size;
}

/* The names are those of the headers, so that a value is always that of the bundled zstd and of the target ABI. */
#define CONSTANT(constant) if (strcmp(name, #constant) == 0) return (int) (constant);

static int read_constant(JNIEnv* env, const char* name) {
    CONSTANT(ZSTD_MAGICNUMBER)
    CONSTANT(ZSTD_WINDOWLOG_MIN)
    CONSTANT(ZSTD_WINDOWLOG_MAX)
    CONSTANT(ZSTD_CHAINLOG_MIN)
    CONSTANT(ZSTD_CHAINLOG_MAX)
    CONSTANT(ZSTD_HASHLOG_MIN)
    CONSTANT(ZSTD_HASHLOG_MAX)
    CONSTANT(ZSTD_SEARCHLOG_MIN)
    CONSTANT(ZSTD_SEARCHLOG_MAX)
    CONSTANT(ZSTD_MINMATCH_MIN)
    CONSTANT(ZSTD_MINMATCH_MAX)
    CONSTANT(ZSTD_BLOCKSIZE_MAX)
    CONSTANT(ZSTD_CLEVEL_DEFAULT)
    CONSTANT(ZSTD_minCLevel())
    CONSTANT(ZSTD_maxCLevel())
    CONSTANT(ZSTD_CStreamOutSize())
    CONSTANT(ZSTD_DStreamInSize())
    CONSTANT(ZSTD_DStreamOutSize())

    CONSTANT(ZSTD_f_zstd1)
    CONSTANT(ZSTD_f_zstd1_magicless)
    CONSTANT(ZSTD_rmd_refMultipleDDicts)

    CONSTANT(ZSTD_c_format)
    CONSTANT(ZSTD_c_compressionLevel)
    CONSTANT(ZSTD_c_windowLog)
    CONSTANT(ZSTD_c_hashLog)
    CONSTANT(ZSTD_c_chainLog)
    CONSTANT(ZSTD_c_searchLog)
    CONSTANT(ZSTD_c_minMatch)
    CONSTANT(ZSTD_c_targetLength)
    CONSTANT(ZSTD_c_strategy)
    CONSTANT(ZSTD_c_enableLongDistanceMatching)
    CONSTANT(ZSTD_c_contentSizeFlag)
    CONSTANT(ZSTD_c_checksumFlag)
    CONSTANT(ZSTD_c_dictIDFlag)
    CONSTANT(ZSTD_c_nbWorkers)
    CONSTANT(ZSTD_c_jobSize)
    CONSTANT(ZSTD_c_overlapLog)
    CONSTANT(ZSTD_c_validateSequences)
    CONSTANT(ZSTD_c_enableSeqProducerFallback)
    CONSTANT(ZSTD_c_maxBlockSize)
    CONSTANT(ZSTD_c_srcSizeHint)
    CONSTANT(ZSTD_c_searchForExternalRepcodes)
    CONSTANT(ZSTD_d_format)
    CONSTANT(ZSTD_d_windowLogMax)
    CONSTANT(ZSTD_d_refMultipleDDicts)

    CONSTANT(ZSTD_error_no_error)
    CONSTANT(ZSTD_error_GENERIC)
    CONSTANT(ZSTD_error_prefix_unknown)
    CONSTANT(ZSTD_error_version_unsupported)
    CONSTANT(ZSTD_error_frameParameter_unsupported)
    CONSTANT(ZSTD_error_frameParameter_windowTooLarge)
    CONSTANT(ZSTD_error_corruption_detected)
    CONSTANT(ZSTD_error_checksum_wrong)
    CONSTANT(ZSTD_error_dictionary_corrupted)
    CONSTANT(ZSTD_error_dictionary_wrong)
    CONSTANT(ZSTD_error_dictionaryCreation_failed)
    CONSTANT(ZSTD_error_parameter_unsupported)
    CONSTANT(ZSTD_error_parameter_outOfBound)
    CONSTANT(ZSTD_error_tableLog_tooLarge)
    CONSTANT(ZSTD_error_maxSymbolValue_tooLarge)
    CONSTANT(ZSTD_error_maxSymbolValue_tooSmall)
    CONSTANT(ZSTD_error_stage_wrong)
    CONSTANT(ZSTD_error_init_missing)
    CONSTANT(ZSTD_error_memory_allocation)
    CONSTANT(ZSTD_error_workSpace_tooSmall)
    CONSTANT(ZSTD_error_dstSize_tooSmall)
    CONSTANT(ZSTD_error_srcSize_wrong)
    CONSTANT(ZSTD_error_dstBuffer_null)
    CONSTANT(ZSTD_error_noForwardProgress_destFull)
    CONSTANT(ZSTD_error_noForwardProgress_inputEmpty)
    throw_new(env, "java/lang/NoSuchFieldError", name);
    return 0;
}

JNIEXPORT jint JNICALL Java_com_esamtrade_zstd_ZstdConstants_read(JNIEnv* env, jclass cls, jstring name) {
    jint value = 0;
    const char* chars = (*env)->GetStringUTFChars(env, name, NULL);
    if (chars != NULL) {
        value = read_constant(env, chars);
        (*env)->ReleaseStringUTFChars(env, name, chars);
    }
    return value;
}
