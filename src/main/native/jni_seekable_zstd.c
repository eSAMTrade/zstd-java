#include <jni.h>
#include <stdint.h>
#include <stdlib.h>

#define ZSTD_STATIC_LINKING_ONLY
#include <zstd.h>
#include <zstd_errors.h>
#define XXH_STATIC_LINKING_ONLY
#include "common/xxhash.h"
#include "zstd_seekable.h"

/* ---------------------------------------------------------------- writer: the seek table */

typedef struct {
    ZSTD_frameLog *log;
    int checksum;
    XXH64_state_t xxh; /* of the data of the open frame */
} seek_table_writer;

#define WRITER(ptr) ((seek_table_writer *)(intptr_t)(ptr))

JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_ZstdSeekableOutputStream_createTable
  (JNIEnv *env, jclass cls, jboolean checksum) {
    seek_table_writer *w = malloc(sizeof(*w));
    if (w == NULL) return 0;
    w->checksum = checksum == JNI_TRUE;
    w->log = ZSTD_seekable_createFrameLog(w->checksum);
    if (w->log == NULL) {
        free(w);
        return 0;
    }
    XXH64_reset(&w->xxh, 0);
    return (jlong)(intptr_t) w;
}

JNIEXPORT void JNICALL Java_com_esamtrade_zstd_ZstdSeekableOutputStream_freeTable
  (JNIEnv *env, jclass cls, jlong ptr) {
    ZSTD_seekable_freeFrameLog(WRITER(ptr)->log);
    free(WRITER(ptr));
}

JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_ZstdSeekableOutputStream_configure
  (JNIEnv *env, jclass cls, jlong cctx, jint blockSize, jint frameSize) {
    ZSTD_CCtx *ctx = (ZSTD_CCtx *)(intptr_t) cctx;
    size_t result = ZSTD_CCtx_setParameter(ctx, ZSTD_c_maxBlockSize, blockSize);
    if (ZSTD_isError(result)) return (jlong) result;
    /* As Meta's seekable compressor does: no window larger than a frame. */
    return (jlong) ZSTD_CCtx_setParameter(ctx, ZSTD_c_srcSizeHint, frameSize);
}

/* Adds data of the open frame to its checksum. */
JNIEXPORT void JNICALL Java_com_esamtrade_zstd_ZstdSeekableOutputStream_hash
  (JNIEnv *env, jclass cls, jlong ptr, jobject data, jint size) {
    XXH64_update(&WRITER(ptr)->xxh, (*env)->GetDirectBufferAddress(env, data), (size_t) size);
}

JNIEXPORT void JNICALL Java_com_esamtrade_zstd_ZstdSeekableOutputStream_resetHash
  (JNIEnv *env, jclass cls, jlong ptr) {
    XXH64_reset(&WRITER(ptr)->xxh, 0);
}

JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_ZstdSeekableOutputStream_logFrame
  (JNIEnv *env, jclass cls, jlong ptr, jint compressedSize, jint dataSize) {
    seek_table_writer *w = WRITER(ptr);
    unsigned checksum = w->checksum ? (unsigned)(XXH64_digest(&w->xxh) & 0xFFFFFFFFU) : 0;
    XXH64_reset(&w->xxh, 0);
    return (jlong) ZSTD_seekable_logFrame(w->log, (unsigned) compressedSize, (unsigned) dataSize, checksum);
}

/* Returns the number of bytes put in dst, 0 when the whole table was already written. */
JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_ZstdSeekableOutputStream_writeTable
  (JNIEnv *env, jclass cls, jlong ptr, jobject dst, jint capacity) {
    ZSTD_outBuffer out;
    size_t result;
    out.dst = (*env)->GetDirectBufferAddress(env, dst);
    out.size = (size_t) capacity;
    out.pos = 0;
    result = ZSTD_seekable_writeSeekTable(WRITER(ptr)->log, &out);
    return (jlong)(ZSTD_isError(result) ? result : out.pos);
}

/* ---------------------------------------------------------------- reader */

typedef struct {
    ZSTD_seekable *seekable;
    /* Valid only during a call from Java: the callbacks run inside it, on the same thread. */
    JNIEnv *env;
    jobject self;
    jbyteArray buffer;
    jint bufferSize;
    jmethodID readSource;
    jmethodID seekSource;
} seekable_reader;

#define READER(ptr) ((seekable_reader *)(intptr_t)(ptr))

/* Both callbacks leave a Java exception pending; zstd then unwinds without calling them again. */
static int read_source(void *opaque, void *dst, size_t n) {
    seekable_reader *r = opaque;
    JNIEnv *env = r->env;
    jbyte *to = dst;
    while (n > 0) {
        jint size = n < (size_t) r->bufferSize ? (jint) n : r->bufferSize;
        (*env)->CallVoidMethod(env, r->self, r->readSource, size);
        if ((*env)->ExceptionCheck(env)) return -1;
        (*env)->GetByteArrayRegion(env, r->buffer, 0, size, to);
        to += size;
        n -= (size_t) size;
    }
    return 0;
}

static int seek_source(void *opaque, long long offset, int origin) {
    seekable_reader *r = opaque;
    JNIEnv *env = r->env;
    jboolean found = (*env)->CallBooleanMethod(env, r->self, r->seekSource, (jlong) offset,
                                               (jboolean)(origin == SEEK_END));
    return (*env)->ExceptionCheck(env) || !found ? -1 : 0;
}

JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_ZstdSeekableInputStream_create
  (JNIEnv *env, jclass cls) {
    seekable_reader *r = calloc(1, sizeof(*r));
    if (r == NULL) return 0;
    r->seekable = ZSTD_seekable_create();
    r->readSource = (*env)->GetMethodID(env, cls, "readSource", "(I)V");
    if (r->readSource != NULL) r->seekSource = (*env)->GetMethodID(env, cls, "seekSource", "(JZ)Z");
    if (r->seekable == NULL || r->seekSource == NULL) {
        ZSTD_seekable_free(r->seekable);
        free(r);
        return 0;
    }
    return (jlong)(intptr_t) r;
}

JNIEXPORT void JNICALL Java_com_esamtrade_zstd_ZstdSeekableInputStream_free
  (JNIEnv *env, jclass cls, jlong ptr) {
    ZSTD_seekable_free(READER(ptr)->seekable);
    free(READER(ptr));
}

static void enter(seekable_reader *r, JNIEnv *env, jobject self, jbyteArray buffer) {
    r->env = env;
    r->self = self;
    r->buffer = buffer;
    r->bufferSize = (*env)->GetArrayLength(env, buffer);
}

JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_ZstdSeekableInputStream_loadTable
  (JNIEnv *env, jobject self, jlong ptr, jbyteArray buffer) {
    seekable_reader *r = READER(ptr);
    ZSTD_seekable_customFile file;
    file.opaque = r;
    file.read = read_source;
    file.seek = seek_source;
    enter(r, env, self, buffer);
    return (jlong) ZSTD_seekable_initAdvanced(r->seekable, file);
}

JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_ZstdSeekableInputStream_decompress
  (JNIEnv *env, jobject self, jlong ptr, jbyteArray buffer, jobject dst, jint size, jlong offset) {
    seekable_reader *r = READER(ptr);
    enter(r, env, self, buffer);
    return (jlong) ZSTD_seekable_decompress(r->seekable, (*env)->GetDirectBufferAddress(env, dst),
                                            (size_t) size, (unsigned long long) offset);
}

JNIEXPORT jint JNICALL Java_com_esamtrade_zstd_ZstdSeekableInputStream_frameCount
  (JNIEnv *env, jclass cls, jlong ptr) {
    return (jint) ZSTD_seekable_getNumFrames(READER(ptr)->seekable);
}

JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_ZstdSeekableInputStream_frameStart
  (JNIEnv *env, jclass cls, jlong ptr, jint frame) {
    return (jlong) ZSTD_seekable_getFrameDecompressedOffset(READER(ptr)->seekable, (unsigned) frame);
}

JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_ZstdSeekableInputStream_frameDataSize
  (JNIEnv *env, jclass cls, jlong ptr, jint frame) {
    return (jlong) ZSTD_seekable_getFrameDecompressedSize(READER(ptr)->seekable, (unsigned) frame);
}

JNIEXPORT jint JNICALL Java_com_esamtrade_zstd_ZstdSeekableInputStream_frameAt
  (JNIEnv *env, jclass cls, jlong ptr, jlong offset) {
    return (jint) ZSTD_seekable_offsetToFrameIndex(READER(ptr)->seekable, (unsigned long long) offset);
}
