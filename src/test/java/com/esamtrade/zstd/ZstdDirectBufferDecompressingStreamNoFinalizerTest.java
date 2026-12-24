package com.esamtrade.zstd;

import org.junit.jupiter.api.Test;

import java.io.IOException;

import static com.esamtrade.zstd.CodecFixtures.SHORT_JSON;
import static com.esamtrade.zstd.CodecFixtures.bufferStream;
import static com.esamtrade.zstd.CodecFixtures.direct;
import static com.esamtrade.zstd.CodecFixtures.readBuffers;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;

class ZstdDirectBufferDecompressingStreamNoFinalizerTest {

    /** The native code looked for its fields in the class of the object, so a subclass with a field of the same name got the numbers instead. */
    @Test
    void aSubclassCanHaveFieldsWithTheNamesOfOurs() throws IOException {
        byte[] compressed = Zstd.compress(SHORT_JSON);

        byte[] result = readBuffers(new ZstdDirectBufferDecompressingStreamNoFinalizer(direct(compressed)) {
            int consumed;
            int produced;
        }, true);

        assertArrayEquals(SHORT_JSON, result);
        assertArrayEquals(SHORT_JSON, readBuffers(bufferStream(compressed, true), true), "a plain stream still works");
    }
}
