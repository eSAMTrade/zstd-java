package com.esamtrade.zstd;

import org.jetbrains.annotations.NotNull;

import java.nio.ByteBuffer;

/** A dictionary prepared for decompression, which many contexts and streams can use at the same time. It cannot be closed before them. */
public class ZstdDictDecompress extends SharedDictBase {

    private final long id;

    public ZstdDictDecompress(byte @NotNull [] dict) {
        this(dict, 0, dict.length);
    }

    public ZstdDictDecompress(byte @NotNull [] dict, @NotNull ZstdDictContentType type) {
        this(dict, 0, dict.length, type);
    }

    /** From a part of an array, with {@link ZstdDictContentType#AUTO} content. */
    public ZstdDictDecompress(byte @NotNull [] dict, int offset, int length) {
        this(dict, offset, length, ZstdDictContentType.AUTO);
    }

    public ZstdDictDecompress(byte @NotNull [] dict, int offset, int length, @NotNull ZstdDictContentType type) {
        super(createFromArray(dict, offset, length, type), null);
        id = findId(dict, offset, length, type);
    }

    /** From a copy of what remains in a direct buffer, with {@link ZstdDictContentType#AUTO} content. */
    public ZstdDictDecompress(@NotNull ByteBuffer dict) {
        this(dict, false);
    }

    /**
     * From what remains in a direct buffer, with {@link ZstdDictContentType#AUTO} content.
     *
     * @param byReference if true, zstd does not copy the dictionary but refers to the buffer, which must then not be modified before this dictionary is closed
     */
    public ZstdDictDecompress(@NotNull ByteBuffer dict, boolean byReference) {
        this(dict, byReference, ZstdDictContentType.AUTO);
    }

    /**
     * From what remains in a direct buffer.
     *
     * @param byReference if true, zstd does not copy the dictionary but refers to the buffer, which must then not be modified before this dictionary is closed
     */
    public ZstdDictDecompress(@NotNull ByteBuffer dict, boolean byReference, @NotNull ZstdDictContentType type) {
        super(createFromBuffer(dict, byReference, type), byReference ? dict : null);
        id = findId(dict, type);
    }

    private static long createFromArray(byte @NotNull [] dict, int offset, int length, @NotNull ZstdDictContentType type) {
        checkPart(dict, offset, length);
        int contentType = type.getValue();
        long nativePtr = JniArrays.createDDict(dict, offset, length, contentType);
        return Checks.requireCreated(nativePtr, "ZSTD_createDDict");
    }

    private static long createFromBuffer(@NotNull ByteBuffer dict, boolean byReference, @NotNull ZstdDictContentType type) {
        checkBuffer(dict);
        int offset = dict.position();
        int length = dict.remaining();
        int contentType = type.getValue();
        long nativePtr = DecompressionNative.createDDictDirect(dict, offset, length, byReference, contentType);
        return Checks.requireCreated(nativePtr, "ZSTD_createDDict");
    }

    private static long findId(byte @NotNull [] dict, int offset, int length, @NotNull ZstdDictContentType type) {
        return type == ZstdDictContentType.RAW_CONTENT ? 0 : ZstdNative.getDictIdFromDict(dict, offset, length);
    }

    private static long findId(@NotNull ByteBuffer dict, @NotNull ZstdDictContentType type) {
        return type == ZstdDictContentType.RAW_CONTENT ? 0 : Zstd.getDictIdFromDictDirect(dict);
    }

    /** What a frame header has to have for this dictionary, or 0 for raw content, which has no ID. */
    long getId() {
        return id;
    }

    @Override
    void free(long nativePtr) {
        DecompressionNative.freeDDict(nativePtr);
    }
}
