package com.esamtrade.zstd;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.ByteBuffer;

import static com.esamtrade.zstd.CodecFixtures.SHORT_JSON;
import static com.esamtrade.zstd.CodecFixtures.bufferStream;
import static com.esamtrade.zstd.CodecFixtures.readBuffers;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ZstdBufferDecompressingStreamNoFinalizerTest {

    /** The source was stored again after a refill that closed the stream, so the documented loop went on, into an exception. */
    @ParameterizedTest
    @ValueSource(ints = {0, 10})
    void nothingRemainsInAStreamThatRefillClosed(int missing) throws IOException {
        byte[] compressed = Zstd.compress(SHORT_JSON);
        ZstdBufferDecompressingStreamNoFinalizer in =
            new ZstdBufferDecompressingStreamNoFinalizer(ByteBuffer.wrap(compressed, 0, compressed.length - missing)) {
                @Override
                protected ByteBuffer refill(ByteBuffer toRefill) {
                    close();
                    return toRefill;
                }
            };
        assertTrue(in.hasRemaining());
        assertEquals(missing == 0 ? SHORT_JSON.length : 0, in.read(ByteBuffer.allocate(5000)));
        assertFalse(in.hasRemaining());
        assertThrows(IOException.class, () -> in.read(ByteBuffer.allocate(5000)));
    }

    /** The native code looked for its fields in the class of the object, so a subclass with a field of the same name got the numbers instead. */
    @Test
    void aSubclassCanHaveFieldsWithTheNamesOfOurs() throws IOException {
        byte[] compressed = Zstd.compress(SHORT_JSON);

        byte[] result = readBuffers(new ZstdBufferDecompressingStreamNoFinalizer(ByteBuffer.wrap(compressed)) {
            int consumed;
            int produced;
        }, false);

        assertArrayEquals(SHORT_JSON, result);
        assertArrayEquals(SHORT_JSON, readBuffers(bufferStream(compressed, false), false), "a plain stream still works");
    }
}
