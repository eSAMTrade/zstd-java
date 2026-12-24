package com.esamtrade.zstd;

import org.jetbrains.annotations.NotNull;

import java.nio.ByteBuffer;

/** A dictionary prepared for compression at one level, which many contexts and streams can use at the same time. It cannot be closed before them. */
public class ZstdDictCompress extends SharedDictBase {

    public ZstdDictCompress(byte @NotNull [] dict, int level) {
        this(dict, 0, dict.length, level);
    }

    public ZstdDictCompress(byte @NotNull [] dict, int level, @NotNull ZstdDictContentType type) {
        this(dict, 0, dict.length, level, type);
    }

    /** From a part of an array, with {@link ZstdDictContentType#AUTO} content. */
    public ZstdDictCompress(byte @NotNull [] dict, int offset, int length, int level) {
        this(dict, offset, length, level, ZstdDictContentType.AUTO);
    }

    /**
     * From a part of an array. A {@link ZstdDictContentType#RAW_CONTENT} dictionary that starts with the dictionary magic number is created with zstd's advanced API, which fixes
     * the compression parameters for the level when the dictionary is created, instead of adjusting them to the size of each input.
     */
    public ZstdDictCompress(byte @NotNull [] dict, int offset, int length, int level, @NotNull ZstdDictContentType type) {
        super(createFromArray(dict, offset, length, level, type), null);
    }

    /** From a copy of what remains in a direct buffer, with {@link ZstdDictContentType#AUTO} content. */
    public ZstdDictCompress(@NotNull ByteBuffer dict, int level) {
        this(dict, level, false);
    }

    /**
     * From what remains in a direct buffer, with {@link ZstdDictContentType#AUTO} content.
     *
     * @param byReference if true, zstd does not copy the dictionary but refers to the buffer, which must then not be modified before this dictionary is closed
     */
    public ZstdDictCompress(@NotNull ByteBuffer dict, int level, boolean byReference) {
        this(dict, level, byReference, ZstdDictContentType.AUTO);
    }

    /**
     * From what remains in a direct buffer. A {@link ZstdDictContentType#RAW_CONTENT} dictionary that starts with the dictionary magic number is created with zstd's advanced API,
     * which fixes the compression parameters for the level when the dictionary is created, instead of adjusting them to the size of each input.
     *
     * @param byReference if true, zstd does not copy the dictionary but refers to the buffer, which must then not be modified before this dictionary is closed
     */
    public ZstdDictCompress(@NotNull ByteBuffer dict, int level, boolean byReference, @NotNull ZstdDictContentType type) {
        super(createFromBuffer(dict, level, byReference, type), byReference ? dict : null);
    }

    private static long createFromArray(byte @NotNull [] dict, int offset, int length, int level, @NotNull ZstdDictContentType type) {
        checkPart(dict, offset, length);
        int contentType = type.getValue();
        long nativePtr = JniArrays.createCDict(dict, offset, length, level, contentType);
        return Checks.requireCreated(nativePtr, "ZSTD_createCDict");
    }

    private static long createFromBuffer(@NotNull ByteBuffer dict, int level, boolean byReference, @NotNull ZstdDictContentType type) {
        checkBuffer(dict);
        int offset = dict.position();
        int length = dict.remaining();
        int contentType = type.getValue();
        long nativePtr = CompressionNative.createCDictDirect(dict, offset, length, byReference, level, contentType);
        return Checks.requireCreated(nativePtr, "ZSTD_createCDict");
    }

    @Override
    void free(long nativePtr) {
        CompressionNative.freeCDict(nativePtr);
    }
}
