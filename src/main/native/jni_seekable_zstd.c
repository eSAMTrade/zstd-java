/* The source itself, not only its header: finish_frame needs the state of the decompressor. It is compiled only
 * here, and must come first, because it chooses the size of file offsets for the system headers. */
#include "zstdseek_decompress.c"

#include <jni.h>
#include <stdint.h>

#undef ERROR /* windows.h, which is part of jni.h there, has one too */
#define ERROR(name) ((size_t)-ZSTD_error_##name)

static jlong out_of_memory(JNIEnv *env) {
    (*env)->ThrowNew(env, (*env)->FindClass(env, "java/lang/OutOfMemoryError"), "Cannot allocate native memory");
    return 0;
}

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
    if (w == NULL) return out_of_memory(env);
    w->checksum = checksum == JNI_TRUE;
    w->log = ZSTD_seekable_createFrameLog(w->checksum);
    if (w->log == NULL) {
        free(w);
        return out_of_memory(env);
    }
    XXH64_reset(&w->xxh, 0);
    return (jlong)(intptr_t) w;
}

JNIEXPORT void JNICALL Java_com_esamtrade_zstd_ZstdSeekableOutputStream_freeTable
  (JNIEnv *env, jclass cls, jlong ptr) {
    ZSTD_seekable_freeFrameLog(WRITER(ptr)->log);
    free(WRITER(ptr));
}

/* The arguments are in range, so nothing here fails. */
JNIEXPORT void JNICALL Java_com_esamtrade_zstd_ZstdSeekableOutputStream_configure
  (JNIEnv *env, jclass cls, jlong cctx, jint blockSize, jint frameSize) {
    ZSTD_CCtx *ctx = (ZSTD_CCtx *)(intptr_t) cctx;
    ZSTD_CCtx_setParameter(ctx, ZSTD_c_maxBlockSize, blockSize);
    /* As Meta's seekable compressor does: no window larger than a frame. */
    ZSTD_CCtx_setParameter(ctx, ZSTD_c_srcSizeHint, frameSize);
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
    if (r == NULL) return out_of_memory(env);
    r->seekable = ZSTD_seekable_create();
    r->readSource = (*env)->GetMethodID(env, cls, "readSource", "(I)V");
    if (r->readSource != NULL) r->seekSource = (*env)->GetMethodID(env, cls, "seekSource", "(JZ)Z");
    if (r->seekable == NULL || r->seekSource == NULL) {
        ZSTD_seekable_free(r->seekable);
        free(r);
        /* A method that is not found already threw. */
        return (*env)->ExceptionCheck(env) ? 0 : out_of_memory(env);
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

/* Where the last frame ends, according to the seek table. */
JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_ZstdSeekableInputStream_compressedSize
  (JNIEnv *env, jclass cls, jlong ptr) {
    const ZSTD_seekTable *table = &READER(ptr)->seekable->seekTable;
    return (jlong) table->entries[table->tableLen].cOffset;
}

/* Goes on to the end of the current frame, which must have no more data. */
static size_t expect_end(seekable_reader *r) {
    ZSTD_seekable *zs = r->seekable;
    size_t left = 0;
    do {
        ZSTD_outBuffer none = {zs->outBuff, sizeof(zs->outBuff), 0};
        if (zs->in.pos == zs->in.size) {
            CHECK_IO(read_source(r, zs->inBuff, left));
            zs->in.size = left;
            zs->in.pos = 0;
        }
        left = ZSTD_decompressStream(zs->dstream, &none, &zs->in);
        if (ZSTD_isError(left)) return left;
        if (none.pos != 0) return ERROR(corruption_detected); /* more data than the seek table says */
        left = MIN(left, SEEKABLE_BUFF_SIZE);
    } while (left != 0);
    return 0;
}

/* ZSTD_seekable_decompress stops as soon as it has the data. If that is the last data of a frame, an empty last
 * block or zstd's own checksum can still follow, and then it did not verify the frame either. This does the rest. */
static size_t finish_frame(seekable_reader *r) {
    ZSTD_seekable *zs = r->seekable;
    const seekEntry_t *frame = &zs->seekTable.entries[zs->curFrame];
    size_t end;
    /* Input that is not used yet: it reads no further than the frame, so the frame is not complete. */
    if (zs->decompressedOffset != frame[1].dOffset || zs->in.pos == zs->in.size) return 0;
    end = expect_end(r);
    if (ZSTD_isError(end)) return end;
    if (zs->seekTable.checksumFlag && (XXH64_digest(&zs->xxhState) & 0xFFFFFFFFU) != frame->checksum)
        return ERROR(corruption_detected);
    return 0;
}

/* The seek table says that this frame has no data, as skippable and empty frames do. If it is wrong, reading
 * would go on after the frame, without its data. */
static size_t check_no_data(seekable_reader *r, const seekEntry_t *frame) {
    ZSTD_seekable *zs = r->seekable;
    size_t start = ZSTD_initDStream(zs->dstream); /* what it needs first, less than the smallest frame */
    zs->curFrame = (U32)-1;
    CHECK_IO(seek_source(r, (long long) frame->cOffset, SEEK_SET));
    CHECK_IO(read_source(r, zs->inBuff, start));
    zs->in.size = start;
    zs->in.pos = 0;
    if ((MEM_readLE32(zs->inBuff) & ZSTD_MAGIC_SKIPPABLE_MASK) == ZSTD_MAGIC_SKIPPABLE_START) return 0;
    return expect_end(r);
}

/* Gives data of one frame only, so that every frame is verified at its end, and is not affected by the next one.
 * Returns 0 at the end of the data. */
JNIEXPORT jlong JNICALL Java_com_esamtrade_zstd_ZstdSeekableInputStream_decompress
  (JNIEnv *env, jobject self, jlong ptr, jbyteArray buffer, jobject dst, jint size, jlong offset) {
    seekable_reader *r = READER(ptr);
    const ZSTD_seekTable *table = &r->seekable->seekTable;
    const U64 from = (U64) offset;
    const U32 target = ZSTD_seekTable_offsetToFrameIndex(table, from);
    size_t result, end;
    enter(r, env, self, buffer);
    if (from == 0 || from == r->seekable->decompressedOffset) { /* not after a seek */
        U32 passed = target;
        while (passed > 0 && table->entries[passed - 1].dOffset == from) passed--;
        for (; passed < target; passed++) {
            const seekEntry_t *frame = &table->entries[passed];
            if (frame[0].cOffset == frame[1].cOffset) continue; /* nothing there at all */
            result = check_no_data(r, frame);
            if (ZSTD_isError(result)) return (jlong) result;
        }
    }
    if (target == table->tableLen) return 0;
    result = ZSTD_seekable_decompress(r->seekable, (*env)->GetDirectBufferAddress(env, dst),
                                      MIN((size_t) size, table->entries[target + 1].dOffset - from), from);
    if (ZSTD_isError(result)) return (jlong) result;
    end = finish_frame(r);
    if (ZSTD_isError(end)) {
        r->seekable->curFrame = (U32)-1; /* as after an error in ZSTD_seekable_decompress: start the frame again */
        return (jlong) end;
    }
    return (jlong) result;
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
