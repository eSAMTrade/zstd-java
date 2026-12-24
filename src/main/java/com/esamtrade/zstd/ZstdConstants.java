package com.esamtrade.zstd;

import com.esamtrade.zstd.util.Native;

import org.jetbrains.annotations.NotNull;

/** Constants of zstd, read from the native code, so that they are always those of the bundled zstd. */
final class ZstdConstants {

    static {
        Native.load();
    }

    private ZstdConstants() {
    }

    static final int MAGICNUMBER = read("ZSTD_MAGICNUMBER");
    static final int WINDOWLOG_MIN = read("ZSTD_WINDOWLOG_MIN");
    static final int WINDOWLOG_MAX = read("ZSTD_WINDOWLOG_MAX");
    static final int CHAINLOG_MIN = read("ZSTD_CHAINLOG_MIN");
    static final int CHAINLOG_MAX = read("ZSTD_CHAINLOG_MAX");
    static final int HASHLOG_MIN = read("ZSTD_HASHLOG_MIN");
    static final int HASHLOG_MAX = read("ZSTD_HASHLOG_MAX");
    static final int SEARCHLOG_MIN = read("ZSTD_SEARCHLOG_MIN");
    static final int SEARCHLOG_MAX = read("ZSTD_SEARCHLOG_MAX");
    static final int MINMATCH_MIN = read("ZSTD_MINMATCH_MIN");
    static final int MINMATCH_MAX = read("ZSTD_MINMATCH_MAX");
    static final int BLOCKSIZE_MAX = read("ZSTD_BLOCKSIZE_MAX");
    static final int CLEVEL_DEFAULT = read("ZSTD_CLEVEL_DEFAULT");
    static final int MIN_CLEVEL = read("ZSTD_minCLevel()");
    static final int MAX_CLEVEL = read("ZSTD_maxCLevel()");
    static final int CSTREAM_OUT_SIZE = read("ZSTD_CStreamOutSize()");
    static final int DSTREAM_IN_SIZE = read("ZSTD_DStreamInSize()");
    static final int DSTREAM_OUT_SIZE = read("ZSTD_DStreamOutSize()");

    static final int F_ZSTD1 = read("ZSTD_f_zstd1");
    static final int F_ZSTD1_MAGICLESS = read("ZSTD_f_zstd1_magicless");
    static final int RMD_REF_MULTIPLE_DDICTS = read("ZSTD_rmd_refMultipleDDicts");

    static final int C_FORMAT = read("ZSTD_c_format");
    static final int C_COMPRESSION_LEVEL = read("ZSTD_c_compressionLevel");
    static final int C_WINDOW_LOG = read("ZSTD_c_windowLog");
    static final int C_HASH_LOG = read("ZSTD_c_hashLog");
    static final int C_CHAIN_LOG = read("ZSTD_c_chainLog");
    static final int C_SEARCH_LOG = read("ZSTD_c_searchLog");
    static final int C_MIN_MATCH = read("ZSTD_c_minMatch");
    static final int C_TARGET_LENGTH = read("ZSTD_c_targetLength");
    static final int C_STRATEGY = read("ZSTD_c_strategy");
    static final int C_ENABLE_LONG_DISTANCE_MATCHING = read("ZSTD_c_enableLongDistanceMatching");
    static final int C_CONTENT_SIZE_FLAG = read("ZSTD_c_contentSizeFlag");
    static final int C_CHECKSUM_FLAG = read("ZSTD_c_checksumFlag");
    static final int C_DICT_ID_FLAG = read("ZSTD_c_dictIDFlag");
    static final int C_NB_WORKERS = read("ZSTD_c_nbWorkers");
    static final int C_JOB_SIZE = read("ZSTD_c_jobSize");
    static final int C_OVERLAP_LOG = read("ZSTD_c_overlapLog");
    static final int C_VALIDATE_SEQUENCES = read("ZSTD_c_validateSequences");
    static final int C_ENABLE_SEQ_PRODUCER_FALLBACK = read("ZSTD_c_enableSeqProducerFallback");
    static final int C_MAX_BLOCK_SIZE = read("ZSTD_c_maxBlockSize");
    static final int C_SRC_SIZE_HINT = read("ZSTD_c_srcSizeHint");
    static final int C_SEARCH_FOR_EXTERNAL_REPCODES = read("ZSTD_c_searchForExternalRepcodes");
    static final int D_FORMAT = read("ZSTD_d_format");
    static final int D_WINDOW_LOG_MAX = read("ZSTD_d_windowLogMax");
    static final int D_REF_MULTIPLE_DDICTS = read("ZSTD_d_refMultipleDDicts");

    static final int ERROR_NO_ERROR = read("ZSTD_error_no_error");
    static final int ERROR_GENERIC = read("ZSTD_error_GENERIC");
    static final int ERROR_PREFIX_UNKNOWN = read("ZSTD_error_prefix_unknown");
    static final int ERROR_VERSION_UNSUPPORTED = read("ZSTD_error_version_unsupported");
    static final int ERROR_FRAME_PARAMETER_UNSUPPORTED = read("ZSTD_error_frameParameter_unsupported");
    static final int ERROR_FRAME_PARAMETER_WINDOW_TOO_LARGE = read("ZSTD_error_frameParameter_windowTooLarge");
    static final int ERROR_CORRUPTION_DETECTED = read("ZSTD_error_corruption_detected");
    static final int ERROR_CHECKSUM_WRONG = read("ZSTD_error_checksum_wrong");
    static final int ERROR_DICTIONARY_CORRUPTED = read("ZSTD_error_dictionary_corrupted");
    static final int ERROR_DICTIONARY_WRONG = read("ZSTD_error_dictionary_wrong");
    static final int ERROR_DICTIONARY_CREATION_FAILED = read("ZSTD_error_dictionaryCreation_failed");
    static final int ERROR_PARAMETER_UNSUPPORTED = read("ZSTD_error_parameter_unsupported");
    static final int ERROR_PARAMETER_OUT_OF_BOUND = read("ZSTD_error_parameter_outOfBound");
    static final int ERROR_TABLE_LOG_TOO_LARGE = read("ZSTD_error_tableLog_tooLarge");
    static final int ERROR_MAX_SYMBOL_VALUE_TOO_LARGE = read("ZSTD_error_maxSymbolValue_tooLarge");
    static final int ERROR_MAX_SYMBOL_VALUE_TOO_SMALL = read("ZSTD_error_maxSymbolValue_tooSmall");
    static final int ERROR_STAGE_WRONG = read("ZSTD_error_stage_wrong");
    static final int ERROR_INIT_MISSING = read("ZSTD_error_init_missing");
    static final int ERROR_MEMORY_ALLOCATION = read("ZSTD_error_memory_allocation");
    static final int ERROR_WORK_SPACE_TOO_SMALL = read("ZSTD_error_workSpace_tooSmall");
    static final int ERROR_DST_SIZE_TOO_SMALL = read("ZSTD_error_dstSize_tooSmall");
    static final int ERROR_SRC_SIZE_WRONG = read("ZSTD_error_srcSize_wrong");
    static final int ERROR_DST_BUFFER_NULL = read("ZSTD_error_dstBuffer_null");
    /** This one and the next are for calls that had nothing to do. The stream can go on after them. */
    static final int ERROR_NO_FORWARD_PROGRESS_DEST_FULL = read("ZSTD_error_noForwardProgress_destFull");
    static final int ERROR_NO_FORWARD_PROGRESS_INPUT_EMPTY = read("ZSTD_error_noForwardProgress_inputEmpty");

    /** @throws NoSuchFieldError if the native code does not have it, by the name it has in the headers */
    private static native int read(@NotNull String name);
}
