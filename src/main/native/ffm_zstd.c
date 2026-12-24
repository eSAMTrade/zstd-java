/* What FFM calls. The functions that zstd_java.h declares are shared with the JNI code. */
#ifndef ZDICT_STATIC_LINKING_ONLY
#define ZDICT_STATIC_LINKING_ONLY
#endif
#include "zstd_java.h"
#include "zdict.h"
#include <string.h>

/* The size of the data of a frame, or ZSTD_CONTENTSIZE_UNKNOWN or _ERROR.
 * The frame header lives on the C stack, so FFM needs no struct layout or
 * buffer. Not size_t: that would cut sizes from 4 GiB up on 32-bit platforms. */
ZSTD_JAVA_API unsigned long long zstd_java_decompressedSize(const void* buf, size_t bufSize, int magicless) {
    if (magicless) {
        ZSTD_frameHeader frameHeader;
        if (ZSTD_getFrameHeader_advanced(&frameHeader, buf, bufSize, ZSTD_f_zstd1_magicless) != 0) {
            return ZSTD_CONTENTSIZE_ERROR;
        }
        // note that skippable frames must have a magic number, so we don't need to consider that here
        return frameHeader.frameContentSize;
    }

    return ZSTD_getFrameContentSize(buf, bufSize);
}

/* Dictionary creation with a ZSTD_dictContentType_e. byReference selects ZSTD_dlm_byRef. */

static int zstd_java_startsWithDictMagic(const void* dict, size_t dictSize) {
    const unsigned char* const p = (const unsigned char*) dict;
    if (dict == NULL || dictSize < 8) return 0; /* libzstd loads shorter dicts as raw content */
    return ((unsigned) p[0] | ((unsigned) p[1] << 8) | ((unsigned) p[2] << 16) | ((unsigned) p[3] << 24))
            == ZSTD_MAGIC_DICTIONARY;
}

/* ZSTD_createCDict_advanced* mark the CDict as created by the advanced API, so it
 * keeps the parameters chosen at creation for every input size, while
 * ZSTD_createCDict records the level and re-derives them for large inputs. To stay
 * identical to ZSTD_createCDict wherever the content type changes nothing, only a
 * raw-content dict that starts with the magic number takes the advanced path. */
ZSTD_JAVA_API ZSTD_CDict* zstd_java_createCDict(const void* dict, size_t dictSize,
                                                int byReference, int dictContentType, int level) {
    int const magic = zstd_java_startsWithDictMagic(dict, dictSize);
    if (dictContentType == ZSTD_dct_rawContent && magic) {
        ZSTD_CDict* cdict = NULL;
        ZSTD_CCtx_params* const params = ZSTD_createCCtxParams();
        if (params == NULL) return NULL;
        if (!ZSTD_isError(ZSTD_CCtxParams_init(params, level))) {
            cdict = ZSTD_createCDict_advanced2(dict, dictSize,
                    byReference ? ZSTD_dlm_byRef : ZSTD_dlm_byCopy, ZSTD_dct_rawContent,
                    params, ZSTD_defaultCMem);
        }
        ZSTD_freeCCtxParams(params);
        return cdict;
    }
    if (dictContentType == ZSTD_dct_fullDict && !magic) return NULL;
    return byReference ? ZSTD_createCDict_byReference(dict, dictSize, level)
                       : ZSTD_createCDict(dict, dictSize, level);
}

ZSTD_JAVA_API ZSTD_DDict* zstd_java_createDDict(const void* dict, size_t dictSize,
                                                int byReference, int dictContentType) {
    return ZSTD_createDDict_advanced(dict, dictSize,
            byReference ? ZSTD_dlm_byRef : ZSTD_dlm_byCopy,
            (ZSTD_dictContentType_e) dictContentType, ZSTD_defaultCMem);
}


/* Compression with a context made for one call. */
ZSTD_JAVA_API size_t zstd_java_compress(void* dst, size_t dstCapacity, const void* src, size_t srcSize, int level, int checksum) {
    ZSTD_CCtx* const cctx = ZSTD_createCCtx();
    size_t size;
    if (cctx == NULL) return -ZSTD_error_memory_allocation;
    ZSTD_CCtx_setParameter(cctx, ZSTD_c_compressionLevel, level);
    ZSTD_CCtx_setParameter(cctx, ZSTD_c_checksumFlag, checksum);
    size = ZSTD_compress2(cctx, dst, dstCapacity, src, srcSize);
    ZSTD_freeCCtx(cctx);
    return size;
}

/* One frame, without what the session had before. An error leaves the context inside a frame, where it refuses most
 * settings: hence the second reset. */
ZSTD_JAVA_API size_t zstd_java_compressCCtx(ZSTD_CCtx* cctx, void* dst, size_t dstCapacity, const void* src, size_t srcSize) {
    size_t size;
    ZSTD_CCtx_reset(cctx, ZSTD_reset_session_only);
    size = ZSTD_compress2(cctx, dst, dstCapacity, src, srcSize);
    if (ZSTD_isError(size)) ZSTD_CCtx_reset(cctx, ZSTD_reset_session_only);
    return size;
}

ZSTD_JAVA_API size_t zstd_java_decompressDCtx(ZSTD_DCtx* dctx, void* dst, size_t dstCapacity, const void* src, size_t srcSize) {
    ZSTD_DCtx_reset(dctx, ZSTD_reset_session_only);
    return ZSTD_decompressDCtx(dctx, dst, dstCapacity, src, srcSize);
}

/* The results of the two functions for streams are packed as StreamResult.java describes, so that they need no memory
 * for the positions. */

static unsigned long long zstd_java_streamResult(size_t result, size_t produced, size_t consumed) {
    if (ZSTD_isError(result)) return ZSTD_JAVA_STREAM_ERROR(ZSTD_getErrorCode(result));
    return ((unsigned long long) (result == 0) << 63) | ((unsigned long long) produced << 32) | consumed;
}

ZSTD_JAVA_API unsigned long long zstd_java_compressStream(ZSTD_CCtx* cctx, void* dst, int dstCapacity, const void* src, int srcSize, int endOp) {
    ZSTD_outBuffer output = { dst, (size_t) dstCapacity, 0 };
    ZSTD_inBuffer input = { src, (size_t) srcSize, 0 };
    size_t const result = ZSTD_compressStream2(cctx, &output, &input, (ZSTD_EndDirective) endOp);
    return zstd_java_streamResult(result, output.pos, input.pos);
}

/* An error leaves zstd inside the frame, in a state where the next call can give wrong data, or a value that means
 * nothing: hence the reset, so that the next call starts a frame. The two errors about calls that had nothing to do
 * change nothing. */
ZSTD_JAVA_API unsigned long long zstd_java_decompressStream(ZSTD_DCtx* dctx, void* dst, int dstCapacity, const void* src, int srcSize) {
    ZSTD_outBuffer output = { dst, (size_t) dstCapacity, 0 };
    ZSTD_inBuffer input = { src, (size_t) srcSize, 0 };
    size_t const result = ZSTD_decompressStream(dctx, &output, &input);
    ZSTD_ErrorCode const code = ZSTD_getErrorCode(result);
    if (code != ZSTD_error_no_error && code != ZSTD_error_noForwardProgress_destFull
            && code != ZSTD_error_noForwardProgress_inputEmpty) {
        ZSTD_DCtx_reset(dctx, ZSTD_reset_session_only);
    }
    return zstd_java_streamResult(result, output.pos, input.pos);
}

/* ZDICT_trainFromBuffer() or its legacy variant, with a caller-chosen compression level (0 means default). The first
 * has the same d=8, steps=4 fastCover setup as upstream, which hardcodes ZSTD_CLEVEL_DEFAULT. */
ZSTD_JAVA_API size_t zstd_java_trainFromBuffer(void* dictBuffer, size_t dictBufferCapacity, const void* samplesBuffer,
                                               const size_t* samplesSizes, unsigned nbSamples, int legacy, int compressionLevel) {
    if (legacy) {
        ZDICT_legacy_params_t params;
        memset(&params, 0, sizeof(params));
        params.zParams.compressionLevel = compressionLevel;
        return ZDICT_trainFromBuffer_legacy(dictBuffer, dictBufferCapacity, samplesBuffer, samplesSizes, nbSamples, params);
    } else {
        ZDICT_fastCover_params_t params;
        memset(&params, 0, sizeof(params));
        params.d = 8;
        params.steps = 4;
        params.zParams.compressionLevel = compressionLevel;
        return ZDICT_optimizeTrainFromBuffer_fastCover(dictBuffer, dictBufferCapacity, samplesBuffer, samplesSizes, nbSamples, &params);
    }
}


/* Trampolines for the libzstd functions the FFM bindings call. Each has the signature of the function it forwards to,
 * under the zstd_java_ prefix, except that the resets are only for the session. */

ZSTD_JAVA_API size_t zstd_java_CCtx_refCDict(ZSTD_CCtx* cctx, const ZSTD_CDict* cdict) {
    return ZSTD_CCtx_refCDict(cctx, cdict);
}

ZSTD_JAVA_API size_t zstd_java_CCtx_resetSession(ZSTD_CCtx* cctx) {
    return ZSTD_CCtx_reset(cctx, ZSTD_reset_session_only);
}

ZSTD_JAVA_API size_t zstd_java_CCtx_setParameter(ZSTD_CCtx* cctx, ZSTD_cParameter param, int value) {
    return ZSTD_CCtx_setParameter(cctx, param, value);
}

ZSTD_JAVA_API size_t zstd_java_CCtx_setPledgedSrcSize(ZSTD_CCtx* cctx, unsigned long long pledgedSrcSize) {
    return ZSTD_CCtx_setPledgedSrcSize(cctx, pledgedSrcSize);
}

ZSTD_JAVA_API size_t zstd_java_compressBound(size_t srcSize) {
    return ZSTD_compressBound(srcSize);
}

ZSTD_JAVA_API ZSTD_CCtx* zstd_java_createCCtx(void) {
    return ZSTD_createCCtx();
}

ZSTD_JAVA_API ZSTD_DCtx* zstd_java_createDCtx(void) {
    return ZSTD_createDCtx();
}

ZSTD_JAVA_API size_t zstd_java_DCtx_refDDict(ZSTD_DCtx* dctx, const ZSTD_DDict* ddict) {
    return ZSTD_DCtx_refDDict(dctx, ddict);
}

ZSTD_JAVA_API size_t zstd_java_DCtx_resetSession(ZSTD_DCtx* dctx) {
    return ZSTD_DCtx_reset(dctx, ZSTD_reset_session_only);
}

ZSTD_JAVA_API size_t zstd_java_DCtx_setParameter(ZSTD_DCtx* dctx, ZSTD_dParameter param, int value) {
    return ZSTD_DCtx_setParameter(dctx, param, value);
}

ZSTD_JAVA_API size_t zstd_java_decompress(void* dst, size_t dstCapacity, const void* src, size_t compressedSize) {
    return ZSTD_decompress(dst, dstCapacity, src, compressedSize);
}

ZSTD_JAVA_API size_t zstd_java_findFrameCompressedSize(const void* src, size_t srcSize) {
    return ZSTD_findFrameCompressedSize(src, srcSize);
}

ZSTD_JAVA_API size_t zstd_java_freeCCtx(ZSTD_CCtx* cctx) {
    return ZSTD_freeCCtx(cctx);
}

ZSTD_JAVA_API size_t zstd_java_freeCDict(ZSTD_CDict* CDict) {
    return ZSTD_freeCDict(CDict);
}

ZSTD_JAVA_API size_t zstd_java_freeDCtx(ZSTD_DCtx* dctx) {
    return ZSTD_freeDCtx(dctx);
}

ZSTD_JAVA_API size_t zstd_java_freeDDict(ZSTD_DDict* ddict) {
    return ZSTD_freeDDict(ddict);
}

ZSTD_JAVA_API unsigned zstd_java_getDictID_fromDict(const void* dict, size_t dictSize) {
    return ZSTD_getDictID_fromDict(dict, dictSize);
}

ZSTD_JAVA_API unsigned zstd_java_getDictID_fromFrame(const void* src, size_t srcSize) {
    return ZSTD_getDictID_fromFrame(src, srcSize);
}

ZSTD_JAVA_API ZSTD_ErrorCode zstd_java_getErrorCode(size_t functionResult) {
    return ZSTD_getErrorCode(functionResult);
}

ZSTD_JAVA_API const char* zstd_java_getErrorName(size_t result) {
    return ZSTD_getErrorName(result);
}

ZSTD_JAVA_API ZSTD_frameProgression zstd_java_getFrameProgression(const ZSTD_CCtx* cctx) {
    return ZSTD_getFrameProgression(cctx);
}

ZSTD_JAVA_API unsigned zstd_java_isError(size_t result) {
    return ZSTD_isError(result);
}

ZSTD_JAVA_API void zstd_java_registerSequenceProducer(ZSTD_CCtx* cctx, void* sequenceProducerState, ZSTD_sequenceProducer_F sequenceProducer) {
    ZSTD_registerSequenceProducer(cctx, sequenceProducerState, sequenceProducer);
}
