package com.esamtrade.zstd;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * The settings of everything that decompresses. They cannot change, so many contexts and streams, in many threads, can use the same object:
 * <pre>{@code
 * ZstdDecompressOptions options = ZstdDecompressOptions.builder().windowLogMax(31).build();
 * try (ZstdInputStream in = new ZstdInputStream(file, options)) {
 *     in.read(data);
 * }
 * }</pre>
 * The constructor that is given a value which zstd does not accept refuses it: with a {@link ZstdException} for a {@link ZstdDecompressCtx}, and with a {@link ZstdIOException} for
 * a stream.
 */
public final class ZstdDecompressOptions {

    private static final @NotNull ZstdDecompressOptions DEFAULTS = builder().build();

    /** By the D_* values of {@link ZstdConstants}. */
    private final @NotNull Parameters parameters;
    private final byte @Nullable [] dictBytes;
    private final @NotNull ZstdDictContentType dictType;
    private final @NotNull List<ZstdDictDecompress> preparedDicts;

    private ZstdDecompressOptions(@NotNull Builder builder) {
        parameters = builder.parameters;
        dictBytes = builder.dictBytes;
        dictType = builder.dictType;
        preparedDicts = builder.preparedDicts;
    }

    public static @NotNull Builder builder() {
        return new Builder();
    }

    static @NotNull ZstdDecompressOptions getDefaults() {
        return DEFAULTS;
    }

    /** Who uses them must hold their shared locks. */
    @NotNull List<ZstdDictDecompress> getPreparedDicts() {
        return preparedDicts;
    }

    /** Puts these settings in a new context. */
    void applyTo(long dctx) {
        parameters.applyTo(dctx, DecompressionNative::setParameter);
        if (dictBytes != null) {
            int contentType = dictType.getValue();
            ZstdException.check(JniArrays.loadDDict(dctx, dictBytes, contentType));
        }
        if (preparedDicts.size() > 1) { // before the dictionaries: otherwise each replaces the previous one
            ZstdException.check(DecompressionNative.setParameter(dctx, ZstdConstants.D_REF_MULTIPLE_DDICTS, ZstdConstants.RMD_REF_MULTIPLE_DDICTS));
        }
        for (ZstdDictDecompress dict : preparedDicts) {
            long ddict = dict.getNativePtr();
            ZstdException.check(DecompressionNative.refDDict(dctx, ddict));
        }
    }

    /** What is not set has the default of zstd. The last call of a method counts. */
    public static final class Builder {

        private @NotNull Parameters parameters = Parameters.NONE;
        private byte @Nullable [] dictBytes;
        private @NotNull ZstdDictContentType dictType = ZstdDictContentType.AUTO;
        private @NotNull List<ZstdDictDecompress> preparedDicts = Collections.emptyList();

        private Builder() {
        }

        /** Whether frames are without the 4 bytes that identify them, as {@link ZstdCompressOptions.Builder#magicless} writes them. */
        public @NotNull Builder magicless(boolean enabled) {
            parameters = parameters.copyWith(ZstdConstants.D_FORMAT, enabled ? ZstdConstants.F_ZSTD1_MAGICLESS : ZstdConstants.F_ZSTD1);
            return this;
        }

        /**
         * The largest window that is accepted, as a power of 2, which limits the memory that a frame header can make zstd allocate. Default: 0, for 27, which is 128 MiB.
         * <p>
         * Only streaming needs memory for a window, and not even that if one call has all of the frame and room for all of its data. So a frame with a larger window is not refused
         * by the methods that decompress a whole frame at once.
         */
        public @NotNull Builder windowLogMax(int windowLogMax) {
            parameters = parameters.copyWith(ZstdConstants.D_WINDOW_LOG_MAX, windowLogMax);
            return this;
        }

        /** A dictionary whose {@link ZstdDictContentType} is {@link ZstdDictContentType#AUTO}. It is copied, and prepared by every context and stream. */
        public @NotNull Builder dict(byte @NotNull [] dict) {
            return dict(dict, ZstdDictContentType.AUTO);
        }

        /** Copies the dictionary. Every context and stream prepares it again: {@link #dicts} avoids that. */
        public @NotNull Builder dict(byte @NotNull [] dict, @NotNull ZstdDictContentType type) {
            dictBytes = dict.clone();
            dictType = Objects.requireNonNull(type, "type");
            return this;
        }

        /**
         * If there is only one it is used for all the frames. Of several, a frame is decompressed with the one whose ID is in its header.
         * <p>
         * A dictionary must not be closed before the contexts and the streams that use it: closing it fails until then. If one is already closed, their constructors throw an
         * {@link IllegalStateException}.
         *
         * @throws IllegalArgumentException if there is none, or if two have the same ID, so that a frame cannot tell which one it needs. The ID of raw content is 0.
         */
        public @NotNull Builder dicts(ZstdDictDecompress @NotNull ... dicts) {
            if (dicts.length == 0) {
                throw new IllegalArgumentException("There is no dictionary");
            }
            long differentIds = Arrays.stream(dicts).mapToLong(ZstdDictDecompress::getId).distinct().count();
            if (differentIds < dicts.length) {
                throw new IllegalArgumentException("Two dictionaries have the same ID");
            }
            List<ZstdDictDecompress> copy = Arrays.asList(dicts.clone());
            preparedDicts = Collections.unmodifiableList(copy);
            return this;
        }

        /** @throws IllegalStateException if it has both the bytes of a dictionary and prepared ones */
        public @NotNull ZstdDecompressOptions build() {
            if (dictBytes != null && !preparedDicts.isEmpty()) {
                throw new IllegalStateException("There can be either the bytes of a dictionary or prepared ones");
            }
            return new ZstdDecompressOptions(this);
        }
    }
}
