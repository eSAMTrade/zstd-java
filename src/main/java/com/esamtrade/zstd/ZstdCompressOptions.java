package com.esamtrade.zstd;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Objects;

/**
 * The settings of everything that compresses. They cannot change, so many contexts and streams, in many threads, can use the same object:
 * <pre>{@code
 * ZstdCompressOptions options = ZstdCompressOptions.builder().level(9).workers(4).build();
 * try (ZstdOutputStream out = new ZstdOutputStream(file, options)) {
 *     out.write(data);
 * }
 * }</pre>
 * The constructor that is given a value which zstd does not accept refuses it: with a {@link ZstdException} for a {@link ZstdCompressCtx}, and with a {@link ZstdIOException} for a
 * stream.
 */
public final class ZstdCompressOptions {

    private static final @NotNull ZstdCompressOptions DEFAULTS = builder().build();

    /** By the C_* values of {@link ZstdConstants}. */
    private final @NotNull Parameters parameters;
    private final byte @Nullable [] dictBytes;
    private final @NotNull ZstdDictContentType dictType;
    private final @Nullable ZstdDictCompress preparedDict;
    private final @Nullable SequenceProducer sequenceProducer;

    private ZstdCompressOptions(@NotNull Builder builder) {
        parameters = builder.parameters;
        dictBytes = builder.dictBytes;
        dictType = builder.dictType;
        preparedDict = builder.preparedDict;
        sequenceProducer = builder.sequenceProducer;
    }

    public static @NotNull Builder builder() {
        return new Builder();
    }

    static @NotNull ZstdCompressOptions getDefaults() {
        return DEFAULTS;
    }

    /** Who uses it must hold its shared lock. */
    @Nullable ZstdDictCompress getPreparedDict() {
        return preparedDict;
    }

    @Nullable SequenceProducer getSequenceProducer() {
        return sequenceProducer;
    }

    /** Puts these settings in a new context, except the sequence producer, which needs a state for each context. */
    void applyTo(long cctx) {
        parameters.applyTo(cctx, CompressionNative::setParameter);
        if (dictBytes != null) {
            int contentType = dictType.getValue();
            ZstdException.check(JniArrays.loadCDict(cctx, dictBytes, contentType));
        }
        if (preparedDict != null) {
            long cdict = preparedDict.getNativePtr();
            ZstdException.check(CompressionNative.refCDict(cctx, cdict));
        }
    }

    /** What is not set has the default of zstd, except the checksum. The last call of a method counts. */
    public static final class Builder {

        private static final @NotNull Parameters DEFAULT_PARAMETERS = Parameters.NONE.copyWith(ZstdConstants.C_CHECKSUM_FLAG, 1);

        private @NotNull Parameters parameters = DEFAULT_PARAMETERS;
        private byte @Nullable [] dictBytes;
        private @NotNull ZstdDictContentType dictType = ZstdDictContentType.AUTO;
        private @Nullable ZstdDictCompress preparedDict;
        private @Nullable SequenceProducer sequenceProducer;

        private Builder() {
        }

        private @NotNull Builder setParameter(int parameter, int value) {
            parameters = parameters.copyWith(parameter, value);
            return this;
        }

        private @NotNull Builder setFlag(int parameter, boolean enabled) {
            return setParameter(parameter, enabled ? 1 : 0);
        }

        private @NotNull Builder setSwitch(int parameter, @NotNull Zstd.ParamSwitch mode) {
            int value = mode.getValue();
            return setParameter(parameter, value);
        }

        /** The most data in a block, or 0 for the default. */
        @NotNull Builder maxBlockSize(int bytes) {
            return setParameter(ZstdConstants.C_MAX_BLOCK_SIZE, bytes);
        }

        /** How much data a frame is expected to have, if that is not known when it is started: zstd makes no window larger than that. */
        @NotNull Builder srcSizeHint(int bytes) {
            return setParameter(ZstdConstants.C_SRC_SIZE_HINT, bytes);
        }

        /** From {@link Zstd#minCompressionLevel()} to {@link Zstd#maxCompressionLevel()}. A prepared dictionary has its own, which wins. */
        public @NotNull Builder level(int level) {
            return setParameter(ZstdConstants.C_COMPRESSION_LEVEL, level);
        }

        /** Whether a frame ends with a checksum of its data, which every decompressor verifies. Default: true. */
        public @NotNull Builder checksum(boolean enabled) {
            return setFlag(ZstdConstants.C_CHECKSUM_FLAG, enabled);
        }

        /** Whether a frame header has the size of the data, when that is known. Default: true. */
        public @NotNull Builder contentSize(boolean enabled) {
            return setFlag(ZstdConstants.C_CONTENT_SIZE_FLAG, enabled);
        }

        /** Whether a frame header has the ID of the dictionary, if that has one. Default: true. */
        public @NotNull Builder dictID(boolean enabled) {
            return setFlag(ZstdConstants.C_DICT_ID_FLAG, enabled);
        }

        /** Whether frames are without the 4 bytes that identify them: only {@link ZstdDecompressOptions.Builder#magicless} reads these. */
        public @NotNull Builder magicless(boolean enabled) {
            return setParameter(ZstdConstants.C_FORMAT, enabled ? ZstdConstants.F_ZSTD1_MAGICLESS : ZstdConstants.F_ZSTD1);
        }

        /** Threads that compress in the background. Default: 0, which compresses in the calling thread. */
        public @NotNull Builder workers(int count) {
            return setParameter(ZstdConstants.C_NB_WORKERS, count);
        }

        /** How much of the previous job a worker sees, from 0 for the default, and 1 for nothing, to 9 for a whole window. */
        public @NotNull Builder overlapLog(int overlapLog) {
            return setParameter(ZstdConstants.C_OVERLAP_LOG, overlapLog);
        }

        /** The bytes that a worker compresses at a time. */
        public @NotNull Builder jobSize(int bytes) {
            return setParameter(ZstdConstants.C_JOB_SIZE, bytes);
        }

        /** See {@code ZSTD_c_targetLength} in the zstd manual: its effect depends on the strategy. */
        public @NotNull Builder targetLength(int targetLength) {
            return setParameter(ZstdConstants.C_TARGET_LENGTH, targetLength);
        }

        /** The shortest match that is searched for. */
        public @NotNull Builder minMatch(int bytes) {
            return setParameter(ZstdConstants.C_MIN_MATCH, bytes);
        }

        /** The number of search attempts, as a power of 2. */
        public @NotNull Builder searchLog(int searchLog) {
            return setParameter(ZstdConstants.C_SEARCH_LOG, searchLog);
        }

        /** The size of the multi-probe search table, as a power of 2. */
        public @NotNull Builder chainLog(int chainLog) {
            return setParameter(ZstdConstants.C_CHAIN_LOG, chainLog);
        }

        /** The size of the initial probe table, as a power of 2. */
        public @NotNull Builder hashLog(int hashLog) {
            return setParameter(ZstdConstants.C_HASH_LOG, hashLog);
        }

        /**
         * How far back a match can be, as a power of 2. Decompressing a stream needs that much memory, and more than 27 is refused there without
         * {@link ZstdDecompressOptions.Builder#windowLogMax}.
         */
        public @NotNull Builder windowLog(int windowLog) {
            return setParameter(ZstdConstants.C_WINDOW_LOG, windowLog);
        }

        /** From 1, ZSTD_fast, to 9, ZSTD_btultra2. Default: 0, for that of the level. */
        public @NotNull Builder strategy(int strategy) {
            return setParameter(ZstdConstants.C_STRATEGY, strategy);
        }

        /**
         * Sets {@link #windowLog} and turns on {@link #longDistanceMatching}. Below {@link Zstd#windowLogMin()} it does the opposite: the window is that of the level, and
         * long-distance matching is off.
         */
        public @NotNull Builder longDistance(int windowLog) {
            return windowLog >= ZstdConstants.WINDOWLOG_MIN
                ? windowLog(windowLog).longDistanceMatching(Zstd.ParamSwitch.ENABLE) : windowLog(0).longDistanceMatching(Zstd.ParamSwitch.DISABLE);
        }

        /** Whether to search for matches in all of a large window. */
        public @NotNull Builder longDistanceMatching(@NotNull Zstd.ParamSwitch mode) {
            return setSwitch(ZstdConstants.C_ENABLE_LONG_DISTANCE_MATCHING, mode);
        }

        /** Every context and stream makes a state of its own with it, and frees that when it is closed. */
        public @NotNull Builder sequenceProducer(@NotNull SequenceProducer producer) {
            sequenceProducer = Objects.requireNonNull(producer, "producer");
            return this;
        }

        /** Whether zstd compresses by itself a block for which the sequence producer fails. Default: false, for an error. */
        public @NotNull Builder sequenceProducerFallback(boolean enabled) {
            return setFlag(ZstdConstants.C_ENABLE_SEQ_PRODUCER_FALLBACK, enabled);
        }

        /** Whether to search the sequences of the sequence producer for repeated offsets. */
        public @NotNull Builder searchForExternalRepcodes(@NotNull Zstd.ParamSwitch mode) {
            return setSwitch(ZstdConstants.C_SEARCH_FOR_EXTERNAL_REPCODES, mode);
        }

        /** Whether to check the sequences of the sequence producer. */
        public @NotNull Builder validateSequences(@NotNull Zstd.ParamSwitch mode) {
            return setSwitch(ZstdConstants.C_VALIDATE_SEQUENCES, mode);
        }

        /** A dictionary whose {@link ZstdDictContentType} is {@link ZstdDictContentType#AUTO}. It is copied, and prepared by every context and stream. */
        public @NotNull Builder dict(byte @NotNull [] dict) {
            return dict(dict, ZstdDictContentType.AUTO);
        }

        /** Copies the dictionary. Every context and stream prepares it again: {@link #dict(ZstdDictCompress)} avoids that. */
        public @NotNull Builder dict(byte @NotNull [] dict, @NotNull ZstdDictContentType type) {
            dictBytes = dict.clone();
            dictType = Objects.requireNonNull(type, "type");
            return this;
        }

        /**
         * The dictionary must not be closed before the contexts and the streams that use it: closing it fails until then. If it is already closed, their constructors throw an
         * {@link IllegalStateException}.
         */
        public @NotNull Builder dict(@NotNull ZstdDictCompress dict) {
            preparedDict = Objects.requireNonNull(dict, "dict");
            return this;
        }

        /** @throws IllegalStateException if it has both the bytes of a dictionary and a prepared one */
        public @NotNull ZstdCompressOptions build() {
            if (dictBytes != null && preparedDict != null) {
                throw new IllegalStateException("There can be only one dictionary: either its bytes or a prepared one");
            }
            return new ZstdCompressOptions(this);
        }
    }
}
