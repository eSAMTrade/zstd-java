/* The functions of ffm_zstd.c that the JNI code calls too: FFM and JNI give the same results because both run these. */
#ifndef ZSTD_JAVA_H
#define ZSTD_JAVA_H

#ifndef ZSTD_STATIC_LINKING_ONLY
#define ZSTD_STATIC_LINKING_ONLY
#endif
#include "zstd.h"
#include "zstd_errors.h"

#if defined(_WIN32)
#  define ZSTD_JAVA_API __declspec(dllexport)
#elif defined(__GNUC__)
#  define ZSTD_JAVA_API __attribute__((visibility("default")))
#else
#  define ZSTD_JAVA_API
#endif

ZSTD_JAVA_API ZSTD_CDict* zstd_java_createCDict(const void* dict, size_t dictSize, int byReference, int dictContentType, int level);
ZSTD_JAVA_API ZSTD_DDict* zstd_java_createDDict(const void* dict, size_t dictSize, int byReference, int dictContentType);

ZSTD_JAVA_API unsigned long long zstd_java_decompressedSize(const void* buf, size_t bufSize, int magicless);

ZSTD_JAVA_API size_t zstd_java_compress(void* dst, size_t dstCapacity, const void* src, size_t srcSize, int level, int checksum);
ZSTD_JAVA_API size_t zstd_java_compressCCtx(ZSTD_CCtx* cctx, void* dst, size_t dstCapacity, const void* src, size_t srcSize);
ZSTD_JAVA_API size_t zstd_java_decompressDCtx(ZSTD_DCtx* dctx, void* dst, size_t dstCapacity, const void* src, size_t srcSize);

ZSTD_JAVA_API unsigned long long zstd_java_compressStream(ZSTD_CCtx* cctx, void* dst, int dstCapacity, const void* src, int srcSize,
                                                          int endOp);
ZSTD_JAVA_API unsigned long long zstd_java_decompressStream(ZSTD_DCtx* dctx, void* dst, int dstCapacity, const void* src, int srcSize);
/* An error as the two functions above return it: see StreamResult.java. */
#define ZSTD_JAVA_STREAM_ERROR(code) ((1ULL << 31) | (unsigned long long) (code))

ZSTD_JAVA_API size_t zstd_java_trainFromBuffer(void* dictBuffer, size_t dictBufferCapacity, const void* samplesBuffer,
                                               const size_t* samplesSizes, unsigned nbSamples, int legacy, int compressionLevel);

#endif
