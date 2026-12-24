package com.esamtrade.zstd;

/**
 * What a streaming compression call has to write before it returns.
 *
 * @see ZstdCompressCtx#compressByteBufferStream
 * @see ZstdCompressCtx#compressDirectByteBufferStream
 */
public enum EndDirective {
    CONTINUE(0),
    FLUSH(1),
    END(2);

    private final int value;

    EndDirective(int value) {
        this.value = value;
    }

    int getValue() {
        return value;
    }
}
