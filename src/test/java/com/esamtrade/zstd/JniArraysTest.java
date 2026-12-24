package com.esamtrade.zstd;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.Buffer;
import java.nio.ByteBuffer;

import static com.esamtrade.zstd.CodecFixtures.SMALL_JSON;
import static com.esamtrade.zstd.CodecFixtures.bytes;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;

class JniArraysTest {

    private static final int ARRAY_OFFSET = 3;
    private static final int POSITION = 5;

    /** A buffer whose remaining bytes start at an offset in its array and, further, at its position. A direct one only has the position. */
    private static ByteBuffer buffer(byte [] content, boolean direct) {
        int size = ARRAY_OFFSET + POSITION + content.length;
        ByteBuffer whole = direct ? ByteBuffer.allocateDirect(size) : ByteBuffer.allocate(size);
        ((Buffer) whole).position(ARRAY_OFFSET);
        ByteBuffer part = whole.slice();
        ((Buffer) part).position(POSITION);
        part.put(content);
        ((Buffer) part).position(POSITION);
        return part;
    }

    /** Scenario: each pair of kinds of buffers of which at least one has an array. Expected: exactly what remains is read, and written at the position. */
    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2})
    void whatRemainsInABufferWithAnOffsetIsCompressedAndDecompressed(int kinds) {
        boolean isDirectDst = kinds == 1;
        boolean isDirectSrc = kinds == 2;
        ByteBuffer compressed = buffer(new byte[1000], isDirectDst);
        ByteBuffer restored = buffer(new byte[SMALL_JSON.length], isDirectDst);
        long cctx = CompressionNative.createCCtx();
        long dctx = DecompressionNative.createDCtx();
        try {
            ByteBuffer src = buffer(SMALL_JSON, isDirectSrc);
            long written = JniArrays.compressStream(cctx, compressed, src, EndDirective.END.getValue(), null);
            ((Buffer) compressed).limit(compressed.position() + StreamResult.getProduced(written));
            ByteBuffer frame = buffer(bytes(compressed), isDirectSrc);

            long read = JniArrays.decompressStream(dctx, restored, frame);

            ((Buffer) restored).limit(restored.position() + StreamResult.getProduced(read));
            assertArrayEquals(SMALL_JSON, bytes(restored));
        } finally {
            CompressionNative.freeCCtx(cctx);
            DecompressionNative.freeDCtx(dctx);
        }
    }
}
